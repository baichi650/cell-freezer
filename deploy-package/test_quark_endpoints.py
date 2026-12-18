#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""HTTP contract test for the hardened Quark/backup endpoints.

Starts a real UiStaticService against a throwaway temp data root on an
ephemeral port (never 8362, so it cannot hit a live container), with fake
users/credentials and a fully mocked Quark API. Nothing real is touched.

Run:  python test_quark_endpoints.py
"""
from __future__ import annotations

import json
import pathlib
import shutil
import sys
import tempfile
import urllib.error
import urllib.parse
import urllib.request

HERE = pathlib.Path(__file__).resolve().parent
# Import the entry point that CONTAINS this file. Adding the sibling ``docker/``
# directory unconditionally would silently test the Docker entry instead.
sys.path.insert(0, str(HERE))
if not (HERE / "freezer_app.py").is_file() and (HERE / "docker" / "freezer_app.py").is_file():
    sys.path.insert(0, str(HERE / "docker"))

import mock_quark  # noqa: E402
import quark_drive  # noqa: E402
import freezer_app  # noqa: E402

_ENTRY = "docker" if (HERE / "docker" / "freezer_app.py").is_file() else "local"

PASSED = 0
FAILED = 0
COOKIE = mock_quark.FAKE_COOKIE


def check(name: str, cond: bool, detail: str = "") -> None:
    global PASSED, FAILED
    if cond:
        PASSED += 1
        print("[PASS] %s" % name)
    else:
        FAILED += 1
        print("[FAIL] %s %s" % (name, detail))


def call(base: str, method: str, path: str, body: dict | None = None,
         token: str | None = None) -> tuple[int, dict]:
    data = json.dumps(body).encode("utf-8") if body is not None else None
    req = urllib.request.Request(base + path, data=data, method=method)
    req.add_header("Content-Type", "application/json")
    if token:
        req.add_header("Authorization", "Bearer " + token)
    try:
        with urllib.request.urlopen(req, timeout=20) as resp:
            return resp.status, json.loads(resp.read().decode("utf-8") or "{}")
    except urllib.error.HTTPError as exc:
        raw = exc.read().decode("utf-8", "replace")
        try:
            return exc.code, json.loads(raw)
        except Exception:
            return exc.code, {"raw": raw}


def _fresh_root(prefix: str) -> pathlib.Path:
    base = HERE / "endpoint-run"
    base.mkdir(parents=True, exist_ok=True)
    for attempt in range(500):
        candidate = base / ("%s-%03d" % (prefix, attempt))
        if not candidate.exists():
            candidate.mkdir(parents=True)
            return candidate
    raise RuntimeError("cannot allocate test root")


def main() -> int:
    root = _fresh_root("quark-http")
    try:
        data_root = root / "data"
        data_root.mkdir()
        users_file = data_root / "users.json"
        users_file.write_text(json.dumps({
            "tokenTtlHours": 168,
            "users": [
                {"username": "admin",
                 "passwordSha256": freezer_app.hashlib.sha256(b"admin123").hexdigest(),
                 "displayName": "Admin", "role": "admin"},
                {"username": "viewer",
                 "passwordSha256": freezer_app.hashlib.sha256(b"viewer123").hexdigest(),
                 "displayName": "Viewer", "role": "user"},
            ],
        }), encoding="utf-8")

        config_path = root / "server_config.json"
        config_path.write_text(json.dumps({
            "dataRoot": str(data_root),
            "usersFile": str(users_file),
            "listenHost": "127.0.0.1",
            "listenPort": 0,
            "tokenTtlHours": 168,
        }), encoding="utf-8")

        html = root / "freezer-mobile.html"
        html.write_text("<!doctype html><title>freezer</title>", encoding="utf-8")

        service = freezer_app.UiStaticService(html_path=html, host="127.0.0.1", port=0,
                                              server_config_path=config_path)
        service.start()
        _SERVICE_HOLDER.service = service
        base = "http://127.0.0.1:%d" % service.port
        with mock_quark.MockQuarkServer(quark_drive):
            try:
                _run(base, data_root)
            finally:
                service.stop()
    finally:
        shutil.rmtree(root, ignore_errors=True)

    print("\n================ SUMMARY ================")
    print("%d passed, %d failed" % (PASSED, FAILED))
    return 0 if FAILED == 0 else 1


def _run(base: str, data_root: pathlib.Path) -> None:
    status, payload = call(base, "POST", "/api/auth/login",
                           {"username": "admin", "password": "admin123"})
    token = payload.get("token") or (payload.get("session") or {}).get("token")
    check("admin login", status == 200 and bool(token), str(payload)[:200])

    status, payload = call(base, "POST", "/api/auth/login",
                           {"username": "viewer", "password": "viewer123"})
    viewer_token = payload.get("token") or (payload.get("session") or {}).get("token")
    check("viewer login", status == 200 and bool(viewer_token), str(payload)[:200])

    # ---- configuration surface -----------------------------------------
    status, payload = call(base, "POST", "/api/admin/quark/config",
                           {"cookie": COOKIE, "rootDir": "FreezerBackup",
                            "autoUpload": True}, token)
    check("admin saves cookie", status == 200 and payload.get("ok"), str(payload)[:200])
    cfg = payload.get("config") or {}
    check("save response has no cookie", "cookie" not in cfg, str(sorted(cfg)))
    check("structure only -> not verified", cfg.get("connectionVerified") is False,
          str(cfg.get("connectionVerified")))
    check("structure only -> configured", cfg.get("configured") is True,
          str(cfg.get("configured")))

    status, payload = call(base, "GET", "/api/admin/quark/config", None, token)
    cfg = (payload.get("config") or {})
    check("get config omits cookie", "cookie" not in cfg, str(sorted(cfg)))
    check("get config reports configured-not-verified",
          cfg.get("configured") is True and cfg.get("connectionVerified") is False, str(cfg))

    status, payload = call(base, "POST", "/api/admin/quark/probe", {}, token)
    check("probe succeeds against the mock", status == 200 and payload.get("ok"),
          str(payload)[:200])
    status, payload = call(base, "GET", "/api/admin/quark/config", None, token)
    check("probe marks connection verified",
          (payload.get("config") or {}).get("connectionVerified") is True, str(payload)[:200])

    # ---- a full upload over HTTP ---------------------------------------
    backup_dir = data_root / "backups"
    backup_dir.mkdir(exist_ok=True)
    status, payload = call(base, "POST", "/api/admin/database-backups/config",
                           {"backupDir": str(backup_dir), "enabled": False}, token)
    check("backup dir configured", status == 200 and payload.get("ok"), str(payload)[:200])
    status, payload = call(base, "POST", "/api/admin/database-backups/run", {}, token)
    name = payload.get("name") or payload.get("filename") or ""
    check("backup created", status == 200 and payload.get("ok") and bool(name),
          str(payload)[:200])

    status, payload = call(base, "POST", "/api/admin/quark/upload", {"name": name}, token)
    check("upload accepted", status == 200 and payload.get("ok"), str(payload)[:200])
    state = payload.get("uploadState") or {}
    check("upload state is a known state",
          state.get("state") in freezer_app.QuarkRuntimeState.STATES, str(state))

    final = _poll(base, token, timeout=30)
    check("upload finishes in done", final.get("state") == "done", str(final)[:300])
    check("done reports verified files",
          int(final.get("verified") or 0) >= 1, str(final)[:200])
    check("done reports a verify level",
          final.get("verifyLevel") in ("size", "hash", "mixed"),
          str(final.get("verifyLevel")))
    # "hash" may only appear when every member was actually hash-matched.
    check("hash level implies all selected members verified",
          final.get("verifyLevel") != "hash"
          or int(final.get("verified") or 0) == int(final.get("files") or 0),
          str(final)[:200])
    check("status exposes autoNotice slot", "autoNotice" in final, str(sorted(final)))
    blob = json.dumps(final, ensure_ascii=False)
    check("status leaks no cookie", "fake-pus-value" not in blob, blob[:200])

    # ---- busy arbitration ----------------------------------------------
    # The previous upload already finished, so a fresh request for the same
    # backup must genuinely start again rather than claiming `merged`.
    status, payload = call(base, "POST", "/api/admin/quark/upload", {"name": name}, token)
    check("request after completion starts a real new job",
          status == 200 and payload.get("started") and not payload.get("merged"),
          str(payload)[:200])
    _poll(base, token, timeout=30)

    # ---- QR ticket is single-use ---------------------------------------
    status, payload = call(base, "POST", "/api/admin/quark/login-ticket", {}, token)
    ticket = payload.get("ticket") or ""
    check("ticket minted", status == 200 and bool(ticket), str(payload)[:120])
    if ticket:
        status, payload = call(base, "POST", "/api/admin/quark/login-cookie",
                               {"ticket": ticket, "cookie": COOKIE})
        check("ticket redeems once", status == 200 and payload.get("ok"), str(payload)[:150])
        status, payload = call(base, "POST", "/api/admin/quark/login-cookie",
                               {"ticket": ticket, "cookie": COOKIE})
        check("ticket cannot be redeemed twice", status == 409, str(payload)[:150])
        status, payload = call(base, "GET",
                               "/api/admin/quark/login-ticket?ticket=" + ticket)
        check("redeemed ticket reports done",
              status == 200 and payload.get("state") == "done", str(payload)[:120])

    # ---- admin-only surface --------------------------------------------
    for method, path, body in [
        ("GET", "/api/admin/quark/config", None),
        ("GET", "/api/admin/quark/status", None),
        ("POST", "/api/admin/quark/upload", {"name": name}),
        ("POST", "/api/admin/quark/probe", {}),
        ("POST", "/api/admin/quark/login-ticket", {}),
        ("GET", "/api/admin/database-backups/list", None),
        ("POST", "/api/admin/database-backups/run", {}),
        ("POST", "/api/admin/database-backups/delete", {"name": name}),
    ]:
        status, payload = call(base, method, path, body, viewer_token)
        check("non-admin blocked: %s %s" % (method, path), status == 403,
              "status=%s %s" % (status, str(payload)[:120]))

    # ---- delete is refused while the backup is held by an upload -------
    manager = service_manager = None
    # reach the live manager through the service object
    manager = getattr(_SERVICE_HOLDER, "service", None)
    if manager is not None and manager.backup_manager is not None:
        manager.backup_manager.reserve_upload(name)
        try:
            status, payload = call(base, "POST", "/api/admin/database-backups/delete",
                                   {"name": name}, token)
            check("delete refused during upload", status >= 400 and not payload.get("ok"),
                  str(payload)[:200])
        finally:
            manager.backup_manager.release_upload(name)


_SERVICE_HOLDER = type("H", (), {"service": None})


def _poll(base: str, token: str, timeout: float = 20.0) -> dict:
    import time
    deadline = time.time() + timeout
    last = {}
    while time.time() < deadline:
        status, payload = call(base, "GET", "/api/admin/quark/status", None, token)
        last = payload.get("uploadState") or {}
        if last.get("state") in ("done", "error", "paused"):
            return last
        time.sleep(0.05)
    return last


if __name__ == "__main__":
    raise SystemExit(main())
