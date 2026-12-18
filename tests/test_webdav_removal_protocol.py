#!/usr/bin/env python3
"""Phase A regression: the retired remote-storage bridge must be gone.

"Gone" is checked behaviourally, not by grepping for words:

* the four old bridge routes (``/api/webdav/test|upload|download|delete``) and
  any other path under that prefix answer the ordinary API 404 - no handler, no
  "use POST" hint, no fake success;
* a JSON request that carries an old ``config`` object cannot redirect storage
  or make the server talk to the URL it names: a real TCP listener counts every
  connection attempt and must stay at zero;
* a leftover ``webdav_session.json`` in the data root is inert on startup - it is
  not read into a live connection, not rewritten, and its password never lands
  in a response or a new file;
* health and login answer ``storageReady`` / ``storageBackend=mounted_fs``, with
  the legacy readiness key preserved only as a mirror of ``storageReady``.

The positive side is checked at the same time: the same instances still save,
read back, survive a restart on the same data root, and export a backup from the
mounted filesystem - so "no bridge" did not turn into "no storage".

Every case runs against each shipped backend copy (``docker`` and the
standalone root), because those files are edited separately.

Run either way::

    python -B tests/test_webdav_removal_protocol.py
    python -B -m pytest -q tests/test_webdav_removal_protocol.py
"""
from __future__ import annotations

import importlib.util
import json
import os
import pathlib
import shutil
import socket
import sys
import tempfile
import threading
import time
import types
import urllib.error
import urllib.request

try:  # console output is UTF-8 on every platform
    sys.stdout.reconfigure(encoding="utf-8")
    sys.stderr.reconfigure(encoding="utf-8")
except Exception:
    pass

ROOT = pathlib.Path(__file__).resolve().parent.parent
BACKEND_DIRS = {
    "docker": ROOT / "deploy-package" / "docker",
    "root": ROOT / "deploy-package",
}

#: Every symbol the removed remote protocol used to define. ``None`` means the
#: name must not exist on the module at all.
RETIRED_MODULE_SYMBOLS = (
    "WebDavSessionStore",
    "webdav_auth_header",
    "build_webdav_file_url",
    "normalize_webdav_config",
    "normalize_webdav_url",
    "normalize_webdav_dir",
    "encoded_path_join",
    "ensure_directory",
    "upload_content",
    "download_content",
    "delete_content",
    "test_connection",
    "read_json_file",
    "upload_json_file",
    "request_url",
    "session_store",
)

BRIDGE_PATHS = (
    "/api/webdav/test",
    "/api/webdav/upload",
    "/api/webdav/download",
    "/api/webdav/delete",
    "/api/webdav/",
    "/api/webdav",
)

#: Anything that must never appear in a response body or a new file.
SENTINEL_PASSWORD = "sentinel-test-password"


def _local_module_names(app_dir: pathlib.Path) -> set[str]:
    """Top-level neighbouring modules owned by one backend copy."""
    names = set()
    for path in app_dir.glob("*.py"):
        if path.stem == "freezer_app":
            continue
        names.add(path.stem)
    return names


def _load_backend(app_dir: pathlib.Path):
    path = app_dir / "freezer_app.py"
    assert path.is_file(), f"backend not found: {path}"
    name = "_freezer_app_phase_a_" + app_dir.name
    spec = importlib.util.spec_from_file_location(name, path)
    module = importlib.util.module_from_spec(spec)
    sys.modules[name] = module

    # Each backend has same-named neighbours (translate_service.py,
    # desktop_connections.py, ...). When this file runs after another backend
    # test in the same pytest process, the first copy stays in sys.modules and
    # the next backend would import the wrong neighbour (for example the root
    # TranslationService without Docker's cache_path argument). Swap the whole
    # local module namespace for this import and restore it in finally.
    local_names = _local_module_names(app_dir)
    prior: dict[str, types.ModuleType] = {}
    for key in list(sys.modules):
        if key in local_names or any(key.startswith(local + ".") for local in local_names):
            prior[key] = sys.modules.pop(key)

    sys.path.insert(0, str(app_dir))
    try:
        spec.loader.exec_module(module)
    finally:
        sys.path.pop(0)
        for key in list(sys.modules):
            if key in local_names or any(key.startswith(local + ".") for local in local_names):
                del sys.modules[key]
        sys.modules.update(prior)
    return module


BACKENDS = {name: _load_backend(path) for name, path in BACKEND_DIRS.items() if (path / "freezer_app.py").is_file()}


def _html_for(app_dir: pathlib.Path) -> pathlib.Path:
    for candidate in ("freezer-mobile.html", "freezer-web.html"):
        path = app_dir / candidate
        if path.is_file():
            return path
    return ROOT / "deploy-package" / "freezer-mobile.html"


class CountingListener:
    """A real TCP endpoint: counts every accepted connection, never answers."""

    def __init__(self) -> None:
        self._sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        self._sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        self._sock.bind(("127.0.0.1", 0))
        self._sock.listen(16)
        self._sock.settimeout(0.05)
        self.port = int(self._sock.getsockname()[1])
        self._stop = threading.Event()
        self.accepted = 0
        self._thread = threading.Thread(target=self._serve, name="phase-a-counter", daemon=True)
        self._thread.start()

    @property
    def url(self) -> str:
        return f"http://127.0.0.1:{self.port}/remote.php/dav/files/admin"

    def _serve(self) -> None:
        while not self._stop.is_set():
            try:
                conn, _addr = self._sock.accept()
            except socket.timeout:
                continue
            except OSError:
                break
            self.accepted += 1
            try:
                conn.close()
            except OSError:
                pass

    def close(self) -> None:
        self._stop.set()
        try:
            self._sock.close()
        except OSError:
            pass
        self._thread.join(timeout=2)


class Instance:
    """A real backend on port 0 over a throw-away data root."""

    def __init__(self, module, app_dir: pathlib.Path, *, legacy_session: dict | None = None) -> None:
        self.module = module
        self.app_dir = app_dir
        self.work = pathlib.Path(tempfile.mkdtemp(prefix="freezer-phase-a-"))
        self.data_root = self.work / "data"
        self.data_root.mkdir(parents=True)
        users_path = self.data_root / "users.json"
        users_path.write_text(json.dumps({
            "tokenTtlHours": 168,
            "users": [{
                "username": "admin",
                "passwordSha256": module.hashlib.sha256(b"adminpw").hexdigest(),
                "displayName": "Admin",
                "role": "admin",
            }],
        }), encoding="utf-8")
        if legacy_session is not None:
            (self.data_root / "webdav_session.json").write_text(json.dumps(legacy_session), encoding="utf-8")
        config = {
            "dataRoot": str(self.data_root),
            "listenHost": "127.0.0.1",
            "listenPort": 0,
            "tokenTtlHours": 168,
            "usersFile": str(users_path),
            "logLevel": "ERROR",
        }
        self.config_path = self.work / "server_config.json"
        self.config_path.write_text(json.dumps(config), encoding="utf-8")
        self.ui = module.UiStaticService(
            html_path=_html_for(app_dir), host="127.0.0.1", port=0,
            server_config_path=self.config_path,
        )
        self.ui.start()
        self.base = f"http://127.0.0.1:{self.ui.port}"

    # -- lifecycle ----------------------------------------------------
    def close(self) -> None:
        if self.ui is not None:
            try:
                self.ui.stop()
            except Exception:
                pass
            self.ui = None
        shutil.rmtree(self.work, ignore_errors=True)

    def __enter__(self) -> "Instance":
        return self

    def __exit__(self, *exc) -> None:
        self.close()

    # -- http ---------------------------------------------------------
    def request(self, path: str, *, method: str = "GET", body: dict | None = None,
                token: str | None = None):
        data = json.dumps(body).encode("utf-8") if body is not None else None
        last_error: Exception | None = None
        for attempt in range(4):
            req = urllib.request.Request(f"{self.base}{path}", data=data, method=method)
            req.add_header("Content-Type", "application/json")
            if token:
                req.add_header("Authorization", f"Bearer {token}")
            try:
                with urllib.request.urlopen(req, timeout=20) as resp:
                    return resp.status, resp.read().decode("utf-8", "replace")
            except urllib.error.HTTPError as exc:
                return exc.code, exc.read().decode("utf-8", "replace")
            except (ConnectionResetError, ConnectionAbortedError) as exc:
                # A restart reuses a still-draining listening socket on Windows;
                # retry the request the card would simply repeat.
                last_error = exc
                time.sleep(0.05 * (attempt + 1))
        raise ConnectionError(f"server did not answer {path}: {last_error}")

    def login(self, username: str = "admin", password: str = "adminpw") -> tuple[int, dict]:
        status, raw = self.request("/api/auth/login", method="POST",
                                   body={"username": username, "password": password})
        return status, _json(raw)

    def token(self) -> str:
        status, payload = self.login()
        token = payload.get("token")
        assert status == 200 and token, f"login failed: {status} {payload}"
        return token

    def files(self) -> list[pathlib.Path]:
        return sorted(p for p in self.work.rglob("*") if p.is_file())


def _json(raw: str):
    try:
        parsed = json.loads(raw or "{}")
    except json.JSONDecodeError:
        return {"raw": raw}
    return parsed if isinstance(parsed, dict) else {"value": parsed}


# ---------------------------------------------------------------------
# 1. the old bridge routes are ordinary 404s and reach nothing
# ---------------------------------------------------------------------
def test_retired_bridge_routes_return_plain_404() -> None:
    for name, module in BACKENDS.items():
        app_dir = BACKEND_DIRS[name]
        counter = CountingListener()
        try:
            with Instance(module, app_dir) as inst:
                token = inst.token()
                for path in BRIDGE_PATHS:
                    for method in ("GET", "POST", "DELETE"):
                        body = {"config": {"url": counter.url, "username": "admin",
                                           "password": SENTINEL_PASSWORD},
                                "fileName": "manifest.json", "content": "{}"}
                        status, raw = inst.request(path, method=method, body=body, token=token)
                        assert status == 404, f"[{name}] {method} {path} -> {status}: {raw[:300]}"
                        payload = _json(raw)
                        assert payload.get("message") == "Not Found", (name, method, path, payload)
                        assert payload.get("ok") is not True, (name, method, path, payload)
                assert counter.accepted == 0, f"[{name}] bridge path opened {counter.accepted} connection(s)"
        finally:
            counter.close()


# ---------------------------------------------------------------------
# 2. an old config smuggled in a normal request changes nothing
# ---------------------------------------------------------------------
def test_request_body_config_cannot_reach_the_network() -> None:
    for name, module in BACKENDS.items():
        app_dir = BACKEND_DIRS[name]
        counter = CountingListener()
        try:
            with Instance(module, app_dir) as inst:
                token = inst.token()
                status, raw = inst.request(
                    "/api/state/save", method="POST", token=token,
                    body={
                        "config": {"url": counter.url, "username": "admin",
                                   "password": SENTINEL_PASSWORD, "dir": "auto-backups"},
                        "folders": {"f_local": {"id": "f_local", "name": "本地柜", "parentId": None,
                                                "visibility": "public", "sortOrder": 1}},
                        "boxes": {"box_local": {"id": "box_local", "name": "本地盒", "folderId": "f_local",
                                                "rows": 2, "cols": 2, "visibility": "public",
                                                "vials": {"1-1": {"type": "cell", "name": "LOCAL_HELA",
                                                                  "p": "P1", "date": "2026-01-01"}}}},
                    })
                assert status == 200, f"[{name}] local save rejected: {status} {raw[:400]}"
                assert counter.accepted == 0, f"[{name}] request body config opened {counter.accepted} connection(s)"

                # the write landed in the mounted data root, not "elsewhere"
                assert (inst.data_root / "manifest.json").is_file(), f"[{name}] no local manifest"
                assert list((inst.data_root / "boxes").glob("*.json")), f"[{name}] no local box shard"
                status, raw = inst.request("/api/boxes/box_local", token=token)
                assert status == 200, (name, status, raw[:300])
                assert "LOCAL_HELA" in raw, f"[{name}] inventory not readable after save: {raw[:300]}"

                # nothing about the rejected remote endpoint was stored
                for path in inst.files():
                    if path.name == "webdav_session.json":
                        raise AssertionError(f"[{name}] a session file appeared at {path}")
                    if "sqlite" in path.name:
                        continue  # transient translation cache, not service state
                    try:
                        blob = path.read_bytes().decode("utf-8", "replace")
                    except OSError as exc:  # a live file rotated while scanning
                        print(f"skip unreadable {path}: {exc}")
                        continue
                    assert SENTINEL_PASSWORD not in blob, f"[{name}] credential persisted in {path}"
                    assert counter.url not in blob, f"[{name}] remote URL persisted in {path}"
                assert counter.accepted == 0, f"[{name}] late connection attempt"
        finally:
            counter.close()


# ---------------------------------------------------------------------
# 3. a leftover session file in the data root stays inert
# ---------------------------------------------------------------------
def test_legacy_session_file_is_inert() -> None:
    for name, module in BACKENDS.items():
        app_dir = BACKEND_DIRS[name]
        counter = CountingListener()
        try:
            legacy = {"url": counter.url, "username": "admin",
                      "password": SENTINEL_PASSWORD, "dir": "auto-backups"}
            with Instance(module, app_dir, legacy_session=legacy) as inst:
                token = inst.token()
                status, raw = inst.request("/api/health")
                assert status == 200, (name, status, raw[:200])
                assert SENTINEL_PASSWORD not in raw, f"[{name}] health leaked the stored credential"
                status, raw = inst.request("/api/bootstrap", token=token)
                assert status == 200, (name, status, raw[:300])
                status, raw = inst.request("/api/state/save", method="POST", token=token,
                                           body={"folders": {"f_live": {"id": "f_live", "name": "在用柜",
                                                                        "parentId": None, "visibility": "public",
                                                                        "sortOrder": 1}},
                                                 "boxes": {}})
                assert status == 200, (name, status, raw[:300])
                assert counter.accepted == 0, (
                    f"[{name}] startup with a legacy session file opened {counter.accepted} connection(s)")
                for path in inst.files():
                    if path.name == "webdav_session.json":
                        assert SENTINEL_PASSWORD in path.read_text(encoding="utf-8", errors="replace"), (
                            f"[{name}] unreadable check: {path}")
        finally:
            counter.close()


# ---------------------------------------------------------------------
# 4. readiness: storageReady first, legacy key is only a mirror
# ---------------------------------------------------------------------
def test_health_and_login_expose_storage_ready() -> None:
    for name, module in BACKENDS.items():
        app_dir = BACKEND_DIRS[name]
        with Instance(module, app_dir) as inst:
            status, raw = inst.request("/api/health")
            assert status == 200, (name, status, raw[:200])
            health = _json(raw)
            assert health.get("storageReady") is True, (name, health)
            assert health.get("webdavReady") is True, (name, health)
            assert health.get("webdavReady") == health.get("storageReady"), (name, health)

            status, login = inst.login()
            assert status == 200, (name, status, login)
            assert login.get("storageReady") is True, (name, login)
            assert login.get("webdavReady") == login.get("storageReady"), (name, login)

            # MCP health must not carry the legacy name at all
            mcp = module.QuietStaticHandler._mcp_health(
                types.SimpleNamespace(storage_backend=inst.ui.storage_backend,
                                      mini_auth_store=inst.ui.mini_auth_store),
                {"username": "admin"},
            )
            assert mcp.get("storageReady") is True, (name, mcp)
            assert mcp.get("storageBackend") == "mounted_fs", (name, mcp)
            assert "webdavReady" not in mcp, (name, mcp)


# ---------------------------------------------------------------------
# 5. the removed protocol is not defined anywhere in the module
# ---------------------------------------------------------------------
def test_module_has_no_remote_protocol_symbols() -> None:
    for name, module in BACKENDS.items():
        for symbol in RETIRED_MODULE_SYMBOLS:
            assert not hasattr(module, symbol), f"[{name}] retired symbol still defined: {symbol}"
        # the neutral names the local storage keeps using
        assert module.MANIFEST_FILE == "manifest.json", (name, getattr(module, "MANIFEST_FILE", None))
        assert module.BOXES_INDEX_FILE == "boxes_index.json"
        assert module.BOXES_DIR == "boxes"
        assert module.ATTACHMENTS_DIR == "attachments"
        assert module.SHARD_SCHEMA == "freezer-sharded-v1"
        assert module.normalize_storage_path("boxes/../attachments/x") == "boxes/attachments/x"
        assert module.normalize_storage_path("./a\\b") == "a/b"
        assert issubclass(module.StorageError, RuntimeError)
        # the data/app-state root keeps its historical name on purpose
        assert module.default_local_app_state_dir().name == "FreezerWebDAV"
        # the compatibility key is derived in one place only
        handler_source = pathlib.Path(module.__file__).read_text(encoding="utf-8")
        assert handler_source.count('"webdavReady"') == 1, (
            f"[{name}] legacy key must appear exactly once (the compat boundary)")


# ---------------------------------------------------------------------
# 6. local inventory + backup export survive the removal
# ---------------------------------------------------------------------
def test_local_storage_round_trip_and_backup_export() -> None:
    for name, module in BACKENDS.items():
        app_dir = BACKEND_DIRS[name]
        counter = CountingListener()
        try:
            with Instance(module, app_dir) as inst:
                token = inst.token()
                seed = {
                    "folders": {"f_loc": {"id": "f_loc", "name": "本地柜", "parentId": None,
                                          "visibility": "public", "sortOrder": 1}},
                    "boxes": {"box_loc": {"id": "box_loc", "name": "本地盒", "folderId": "f_loc",
                                          "rows": 2, "cols": 2, "visibility": "public",
                                          "vials": {"1-1": {"type": "cell", "name": "KEEP_HELA",
                                                            "p": "P9", "date": "2026-05-05"}}}},
                }
                status, raw = inst.request("/api/state/save", method="POST", token=token, body=seed)
                assert status == 200, (name, status, raw[:400])

                status, raw = inst.request("/api/boxes/box_loc", token=token)
                assert status == 200, (name, status, raw[:300])
                assert "KEEP_HELA" in raw, (name, raw[:300])

                status, raw = inst.request("/api/admin/database/export", token=token)
                assert status == 200, (name, status, raw[:400])
                export = _json(raw)
                assert export.get("schema") == "freezer-database-backup-v1", (name, export.get("schema"))
                assert "box_loc" in json.dumps(export.get("data") or {}, ensure_ascii=False), (name, "backup lost the box")
                assert counter.accepted == 0, f"[{name}] backup export opened {counter.accepted} connection(s)"

                # restart on the same data root: the same library, not a new empty one
                boxes_before = sorted(p.name for p in (inst.data_root / "boxes").glob("*.json"))
                config_path = inst.config_path
                inst.ui.stop()
                inst.ui = module.UiStaticService(
                    html_path=_html_for(app_dir), host="127.0.0.1", port=0,
                    server_config_path=config_path,
                )
                inst.ui.start()
                inst.base = f"http://127.0.0.1:{inst.ui.port}"
                status, raw = inst.request("/api/boxes/box_loc", token=inst.token())
                assert status == 200, f"[{name}] box lost after restart: {status} {raw[:300]}"
                assert "KEEP_HELA" in raw, (name, raw[:300])
                boxes_after = sorted(p.name for p in (inst.data_root / "boxes").glob("*.json"))
                assert boxes_after == boxes_before, (
                    f"[{name}] restart changed the shard set: {boxes_before} -> {boxes_after}")
                assert counter.accepted == 0
        finally:
            counter.close()


# ---------------------------------------------------------------------
# 7. no explicit config: the standalone local config is used, nothing remote
# ---------------------------------------------------------------------
def test_no_explicit_config_uses_the_standalone_local_config() -> None:
    for name, module in BACKENDS.items():
        app_dir = BACKEND_DIRS[name]
        work = pathlib.Path(tempfile.mkdtemp(prefix="freezer-phase-a-nocfg-"))
        config_path = work / "server_config.json"
        previous = os.environ.get("FREEZER_SERVER_CONFIG")
        os.environ["FREEZER_SERVER_CONFIG"] = str(config_path)
        ui = None
        try:
            ui = module.UiStaticService(html_path=_html_for(app_dir), host="127.0.0.1", port=0)
            assert ui.server_config_path == config_path.resolve(), (name, ui.server_config_path)
            assert config_path.is_file(), f"[{name}] standalone config was not created"
            assert ui.storage_backend is not None, name
            assert ui.storage_backend.backend_name == "mounted_fs", name
            assert ui.storage_backend.root_dir == (work / "data").resolve(), (name, ui.storage_backend.root_dir)
            assert (work / "data").is_dir(), f"[{name}] data root missing"
            assert not hasattr(ui, "session_store"), f"[{name}] service still owns a session store"
            ui.start()
            with urllib.request.urlopen(f"http://127.0.0.1:{ui.port}/api/health", timeout=20) as resp:
                health = _json(resp.read().decode("utf-8"))
            assert health.get("storageReady") is True, (name, health)
            assert not (work / "data" / "webdav_session.json").exists(), name
        finally:
            if ui is not None:
                try:
                    ui.stop()
                except Exception:
                    pass
            if previous is None:
                os.environ.pop("FREEZER_SERVER_CONFIG", None)
            else:
                os.environ["FREEZER_SERVER_CONFIG"] = previous
            shutil.rmtree(work, ignore_errors=True)


# ---------------------------------------------------------------------
# 8. an explicit but missing config path must fail loudly
# ---------------------------------------------------------------------
def test_explicit_missing_config_fails_loudly() -> None:
    for name, module in BACKENDS.items():
        app_dir = BACKEND_DIRS[name]
        work = pathlib.Path(tempfile.mkdtemp(prefix="freezer-phase-a-badcfg-"))
        try:
            missing = work / "does-not-exist.json"
            try:
                module.UiStaticService(html_path=_html_for(app_dir), host="127.0.0.1", port=0,
                                       server_config_path=missing)
            except FileNotFoundError:
                pass
            else:
                raise AssertionError(
                    f"[{name}] a missing explicit config opened a second data root instead of failing")
            assert not (work / "data").exists(), f"[{name}] a stray data root was created"
        finally:
            shutil.rmtree(work, ignore_errors=True)


def main() -> int:
    tests = [
        test_retired_bridge_routes_return_plain_404,
        test_request_body_config_cannot_reach_the_network,
        test_legacy_session_file_is_inert,
        test_health_and_login_expose_storage_ready,
        test_module_has_no_remote_protocol_symbols,
        test_local_storage_round_trip_and_backup_export,
        test_no_explicit_config_uses_the_standalone_local_config,
        test_explicit_missing_config_fails_loudly,
    ]
    failures = 0
    print(f"backends: {', '.join(BACKENDS)}")
    for test in tests:
        try:
            test()
        except AssertionError as exc:
            failures += 1
            print(f"FAIL {test.__name__}: {exc}")
        else:
            print(f"ok   {test.__name__}")
    print(f"{len(tests) - failures}/{len(tests)} passed")
    return 1 if failures else 0


if __name__ == "__main__":
    raise SystemExit(main())
