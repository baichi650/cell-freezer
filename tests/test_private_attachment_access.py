#!/usr/bin/env python3
"""Regression tests: private attachments and repair tasks need authorisation.

Two audit findings, one suite:

  * ``GET /api/attachments/open`` used to stream any file under ``attachments/``
    to anyone who could guess the path - the only check was the prefix.
  * ``GET /api/repair-tasks`` (plus ``POST .../retry`` and ``POST .../ignore``)
    used to answer anonymously and leaked other users' boxId/pos/residual paths.

Both are now closed: reading an attachment requires a valid Bearer *and* a
container that is visible to that session (404 otherwise, so the answer never
distinguishes "hidden" from "absent"), and the repair-task endpoints are
``_require_admin``.

Every test boots a real ``UiStaticService`` on port 0 over its own throw-away
data root - nothing in the repository is touched, no fixed port (8362) is used.

Run either way::

    python tests/test_private_attachment_access.py
    python -m pytest tests/test_private_attachment_access.py -q

``FREEZER_APP_DIR`` selects the backend copy under test (defaults to
``deploy-package``), so the docker/windows copies are checked without edits::

    $env:FREEZER_APP_DIR = "deploy-package/docker"
    $env:FREEZER_APP_DIR = "deploy-package/windows/source"
    $env:FREEZER_APP_DIR = "."           # repository-root copy
"""
from __future__ import annotations

import importlib.util
import json
import os
import pathlib
import shutil
import sys
import tempfile
import time
import urllib.error
import urllib.parse
import urllib.request

try:  # console output is UTF-8 on every platform
    sys.stdout.reconfigure(encoding="utf-8")
    sys.stderr.reconfigure(encoding="utf-8")
except Exception:
    pass

ROOT = pathlib.Path(__file__).resolve().parent.parent
APP_DIR = pathlib.Path(os.environ.get("FREEZER_APP_DIR") or (ROOT / "deploy-package")).resolve()
SCRATCH = ROOT / ".tmp-attachment-access"


def _load_backend(app_dir: pathlib.Path):
    """Import the backend from an EXPLICIT path.

    ``sys.path.insert(0, ...)`` + ``__import__("freezer_app")`` leaves whichever
    copy was imported first in ``sys.modules`` (the repository root has one), so
    the suite could silently test the wrong backend.  Loading by file location
    pins the copy under test and keeps the module private to this file.
    """
    path = app_dir / "freezer_app.py"
    assert path.is_file(), f"backend not found: {path}"
    name = "_freezer_app_attachment_under_test_" + str(abs(hash(str(app_dir))))
    spec = importlib.util.spec_from_file_location(name, path)
    module = importlib.util.module_from_spec(spec)
    sys.modules[name] = module
    sys.path.insert(0, str(app_dir))
    try:
        spec.loader.exec_module(module)
    finally:
        sys.path.pop(0)
    return module


def _plain_mkdtemp(suffix: str = "", prefix: str = "tmp", dir: str | None = None) -> str:
    """``tempfile.mkdtemp`` without the 0700 DACL.

    On Windows ``mkdtemp`` asks for mode 0700, which under a restricted sandbox
    produces a directory whose DACL blocks the *next* ``mkdir`` inside it
    (``PermissionError: [WinError 5]``).  A plain ``mkdir`` inherits normally, so
    the suite still works there without needing ``run_server_regressions.py``.
    """
    base = pathlib.Path(dir) if dir else SCRATCH
    base.mkdir(parents=True, exist_ok=True)
    target = base / f"{prefix}{os.urandom(6).hex()}{suffix}"
    target.mkdir(exist_ok=False)
    return str(target)


fa = _load_backend(APP_DIR)

# alice's private data - none of it may reach bob
PRIVATE_FOLDER = "f_alice_priv"
PRIVATE_BOX = "box_alice_priv"
PRIVATE_SAMPLE = "SECRET_HELA"
PRIVATE_POS = "1-1"
PRIVATE_BODY = b"PRIVATE-ATTACHMENT-CONTENT-SECRET"

# a private box that lives directly under a PUBLIC folder (sticky privacy)
PRIVATE_BOX_IN_PUBLIC = "box_alice_priv_in_public"
PRIVATE_BODY_2 = b"PRIVATE-ATTACHMENT-CONTENT-UNDER-PUBLIC"

# public data - bob must keep reading it
PUBLIC_FOLDER = "f_public"
PUBLIC_BOX = "box_public"
PUBLIC_SAMPLE = "PUBLIC_HELA"
PUBLIC_POS = "2-2"
PUBLIC_BODY = b"PUBLIC-ATTACHMENT-CONTENT"


def _attachment_path(box_id: str, pos: str, name: str) -> str:
    """The path the write side would have produced for this box/pos/name."""
    return (f"{fa.ATTACHMENTS_DIR}/{fa.sanitize_box_file_token(box_id)}"
            f"/{fa.sanitize_box_file_token(pos)}/{name}")


PRIVATE_PATH = _attachment_path(PRIVATE_BOX, PRIVATE_POS, "secret.fasta")
PRIVATE_PATH_2 = _attachment_path(PRIVATE_BOX_IN_PUBLIC, "1-2", "secret2.fasta")
PUBLIC_PATH = _attachment_path(PUBLIC_BOX, PUBLIC_POS, "public.fasta")


def _call(url: str, token: str | None = None, body: dict | None = None):
    data = json.dumps(body).encode() if body is not None else None
    req = urllib.request.Request(url, data=data, method="POST" if data else "GET")
    req.add_header("Content-Type", "application/json")
    if token:
        req.add_header("Authorization", f"Bearer {token}")
    try:
        with urllib.request.urlopen(req, timeout=20) as r:
            return r.status, r.read(), r.headers.get("Content-Type", "")
    except urllib.error.HTTPError as e:
        return e.code, e.read(), e.headers.get("Content-Type", "")


def _json(raw: bytes):
    try:
        return json.loads(raw.decode("utf-8", "replace") or "{}")
    except json.JSONDecodeError:
        return {"raw": raw.decode("utf-8", "replace")}


def _users_doc() -> dict:
    perms = {
        "userCanCreateBox": True, "userCanRenameBox": True, "userCanMoveBox": True,
        "userCanDeleteBox": True, "userCanCreateFolder": True, "userCanRenameFolder": True,
        "userCanMoveFolder": True, "userCanDeleteFolder": True, "userCanImportData": False,
        "userCanExportData": False, "userCanManageLogs": False, "userCanViewAllLogs": False,
        "userCanManageBackup": False,
        # needed to create/keep private containers in the first place
        "userCanChangeFolderVisibility": True, "userCanChangeBoxVisibility": True,
    }
    users = [
        {"username": "alice", "passwordSha256": fa.hashlib.sha256(b"alicepw").hexdigest(),
         "displayName": "Alice", "role": "user"},
        {"username": "bob", "passwordSha256": fa.hashlib.sha256(b"bobpw").hexdigest(),
         "displayName": "Bob", "role": "user"},
        {"username": "root", "passwordSha256": fa.hashlib.sha256(b"rootpw").hexdigest(),
         "displayName": "Root", "role": "admin"},
    ]
    return {"tokenTtlHours": 168, "permissions": perms, "users": users}


SEED_FOLDERS = {
    PRIVATE_FOLDER: {"id": PRIVATE_FOLDER, "name": "Alice私有柜", "nameEn": "Alice Private",
                     "parentId": None, "visibility": "private", "ownerUsername": "alice",
                     "sortOrder": 1},
    PUBLIC_FOLDER: {"id": PUBLIC_FOLDER, "name": "公开柜", "nameEn": "Public Cabinet",
                    "parentId": None, "visibility": "public", "sortOrder": 2},
}

SEED_BOXES = {
    PRIVATE_BOX: {
        "id": PRIVATE_BOX, "name": "Alice私有盒", "folderId": PRIVATE_FOLDER,
        "rows": 2, "cols": 2, "visibility": "private", "ownerUsername": "alice",
        "vials": {PRIVATE_POS: {"type": "cell", "name": PRIVATE_SAMPLE,
                                "attachments": [{"path": PRIVATE_PATH, "name": "secret.fasta",
                                                 "size": len(PRIVATE_BODY),
                                                 "mimeType": "text/plain"}]}},
    },
    PRIVATE_BOX_IN_PUBLIC: {
        "id": PRIVATE_BOX_IN_PUBLIC, "name": "Alice公开柜里的私有盒",
        "folderId": PUBLIC_FOLDER, "rows": 2, "cols": 2,
        "visibility": "private", "ownerUsername": "alice",
        "vials": {"1-2": {"type": "cell", "name": "SECRET_UNDER_PUBLIC",
                          "attachments": [{"path": PRIVATE_PATH_2, "name": "secret2.fasta",
                                           "size": len(PRIVATE_BODY_2),
                                           "mimeType": "text/plain"}]}},
    },
    PUBLIC_BOX: {
        "id": PUBLIC_BOX, "name": "公开盒", "folderId": PUBLIC_FOLDER,
        "rows": 2, "cols": 2, "visibility": "public", "ownerUsername": "",
        "vials": {PUBLIC_POS: {"type": "cell", "name": PUBLIC_SAMPLE,
                               "attachments": [{"path": PUBLIC_PATH, "name": "public.fasta",
                                                "size": len(PUBLIC_BODY),
                                                "mimeType": "text/plain"}]}},
    },
}

SEED_REPAIR_TASK = {
    "boxId": PRIVATE_BOX,
    "pos": PRIVATE_POS,
    "phase": "upload_new_cleanup",
    "error": "simulated upload failure",
    "residualPaths": [PRIVATE_PATH],
    "repairPlan": {"deletePaths": [PRIVATE_PATH]},
}


class Instance:
    """A real backend on port 0 with a temporary data root."""

    def __init__(self) -> None:
        self.work = pathlib.Path(_plain_mkdtemp(prefix="freezer-attach-", dir=str(SCRATCH)))
        self.ui = None
        self.data_root = self.work / "data"
        self.data_root.mkdir(parents=True, exist_ok=True)
        users_path = self.data_root / "users.json"
        users_path.write_text(json.dumps(_users_doc()), encoding="utf-8")
        cfg = {
            "dataRoot": str(self.data_root),
            "listenHost": "127.0.0.1",
            "listenPort": 0,            # never the production 8362
            "tokenTtlHours": 168,
            "usersFile": str(users_path),
            "logLevel": "ERROR",
        }
        cfg_path = self.work / "server_config.json"
        cfg_path.write_text(json.dumps(cfg), encoding="utf-8")
        html = APP_DIR / "freezer-mobile.html"
        assert html.is_file(), f"UI asset not found next to the backend: {html}"
        self.ui = fa.UiStaticService(html_path=html, host="127.0.0.1", port=0,
                                     server_config_path=cfg_path)
        self.ui.start()
        self.base = f"http://127.0.0.1:{self.ui.port}"

    def close(self) -> None:
        if self.ui is not None:
            try:
                self.ui.stop()
            except Exception:
                pass
        shutil.rmtree(self.work, ignore_errors=True)

    def __enter__(self) -> "Instance":
        return self

    def __exit__(self, *exc) -> None:
        self.close()

    # ---- helpers -----------------------------------------------------
    def token(self, username: str, password: str) -> str:
        status, raw, _ctype = _call(f"{self.base}/api/auth/login",
                                    body={"username": username, "password": password})
        payload = _json(raw)
        token = payload.get("token")
        assert status == 200 and token, f"login {username} failed: {status} {raw[:300]!r}"
        return token

    def open_attachment(self, path: str, token: str | None = None):
        """GET /api/attachments/open for ``path``; returns (status, body_bytes)."""
        query = urllib.parse.quote(path, safe="")
        status, raw, _ctype = _call(f"{self.base}/api/attachments/open?path={query}", token)
        return status, raw

    def seed(self) -> str:
        """Seed alice's private + public data and the attachment bytes; return alice's token."""
        alice = self.token("alice", "alicepw")
        status, raw, _ctype = _call(
            f"{self.base}/api/state/save", token=alice,
            body={"folders": SEED_FOLDERS, "boxes": SEED_BOXES})
        assert status == 200, f"seeding failed: {status} {raw[:400]!r}"
        # Write the bytes the way the server would (the commit endpoint is not the
        # subject of this suite); the paths match _build_attachment_path exactly.
        for path, body in (
            (PRIVATE_PATH, PRIVATE_BODY),
            (PRIVATE_PATH_2, PRIVATE_BODY_2),
            (PUBLIC_PATH, PUBLIC_BODY),
        ):
            target = self.data_root / path
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_bytes(body)
        return alice

    def seed_repair_task(self) -> dict:
        """Create one repair task through the store the server itself uses."""
        store = getattr(self.ui, "repair_task_store", None)
        assert store is not None, "repair task store not initialised"
        return store.create_task(dict(SEED_REPAIR_TASK))


def _not_found_shape(status: int, raw: bytes) -> None:
    """Every refusal must look like the plain "no such attachment" answer."""
    assert status == 404, status
    payload = _json(raw)
    assert payload.get("ok") is False, payload
    assert "PRIVATE-ATTACHMENT" not in raw.decode("utf-8", "replace")


# ---------------------------------------------------------------------
# 1. anonymous cannot read attachments at all
# ---------------------------------------------------------------------
def test_anonymous_attachment_is_404() -> None:
    with Instance() as inst:
        inst.seed()
        for path in (PRIVATE_PATH, PUBLIC_PATH):
            status, raw = inst.open_attachment(path)
            _not_found_shape(status, raw)

        # a bogus/expired token is the same answer - no existence oracle
        status, raw = inst.open_attachment(PRIVATE_PATH, "not-a-real-token")
        _not_found_shape(status, raw)


# ---------------------------------------------------------------------
# 2. bob cannot read alice's private attachment
# ---------------------------------------------------------------------
def test_user_cannot_read_other_users_private_attachment() -> None:
    with Instance() as inst:
        inst.seed()
        bob = inst.token("bob", "bobpw")

        status, raw = inst.open_attachment(PRIVATE_PATH, bob)
        _not_found_shape(status, raw)

        # a private box under a public folder is sticky-private as well
        status, raw = inst.open_attachment(PRIVATE_PATH_2, bob)
        _not_found_shape(status, raw)


# ---------------------------------------------------------------------
# 3. the owner still reads their own private attachment (bytes intact)
# ---------------------------------------------------------------------
def test_owner_reads_own_private_attachment() -> None:
    with Instance() as inst:
        alice = inst.seed()

        status, raw = inst.open_attachment(PRIVATE_PATH, alice)
        assert status == 200, f"owner must read own attachment, got {status}: {raw[:300]!r}"
        assert raw == PRIVATE_BODY, raw[:120]

        status, raw = inst.open_attachment(PRIVATE_PATH_2, alice)
        assert status == 200, status
        assert raw == PRIVATE_BODY_2


# ---------------------------------------------------------------------
# 4. admin reads everything that exists
# ---------------------------------------------------------------------
def test_admin_reads_any_attachment() -> None:
    with Instance() as inst:
        inst.seed()
        admin = inst.token("root", "rootpw")

        for path, body in ((PRIVATE_PATH, PRIVATE_BODY),
                           (PRIVATE_PATH_2, PRIVATE_BODY_2),
                           (PUBLIC_PATH, PUBLIC_BODY)):
            status, raw = inst.open_attachment(path, admin)
            assert status == 200, f"admin blocked on {path}: {status} {raw[:200]!r}"
            assert raw == body, (path, raw[:120])


# ---------------------------------------------------------------------
# 5. public data stays readable for every logged-in user
# ---------------------------------------------------------------------
def test_public_attachment_readable_by_any_user() -> None:
    with Instance() as inst:
        inst.seed()
        bob = inst.token("bob", "bobpw")

        status, raw = inst.open_attachment(PUBLIC_PATH, bob)
        assert status == 200, f"public attachment must stay readable, got {status}"
        assert raw == PUBLIC_BODY


# ---------------------------------------------------------------------
# 6. hidden and absent answers are byte-identical, and structures are strict
# ---------------------------------------------------------------------
def test_invisible_paths_do_not_leak_existence() -> None:
    with Instance() as inst:
        inst.seed()
        bob = inst.token("bob", "bobpw")
        alice = inst.token("alice", "alicepw")

        status_priv, raw_priv = inst.open_attachment(PRIVATE_PATH, bob)
        status_missing, raw_missing = inst.open_attachment(
            _attachment_path("box_does_not_exist", "1-1", "nope.bin"), bob)
        assert (status_priv, raw_priv) == (status_missing, raw_missing), (
            "a hidden attachment must be indistinguishable from a missing one",
            status_priv, raw_priv[:200], status_missing, raw_missing[:200])

        # strictly attachments/{box}/{pos}/{file}: no bare prefix, no extra segment
        for bad in (
            "attachments",
            "attachments/",
            f"{fa.ATTACHMENTS_DIR}/{fa.sanitize_box_file_token(PUBLIC_BOX)}/{PUBLIC_POS}",
            f"{PUBLIC_PATH}/../{PRIVATE_PATH.split('/')[-1]}",
            f"{PUBLIC_PATH}/extra/segment",
            f"boxes/{PUBLIC_BOX}.json",
            PRIVATE_PATH.replace(fa.ATTACHMENTS_DIR, "attachments2"),
            "",
        ):
            status, raw = inst.open_attachment(bad, alice)
            assert status == 404, f"{bad!r} must be rejected with 404, got {status}: {raw[:200]!r}"

        # an authorised user still cannot escape through a normalised traversal
        status, raw = inst.open_attachment(
            f"{fa.ATTACHMENTS_DIR}/{fa.sanitize_box_file_token(PUBLIC_BOX)}"
            f"/{fa.sanitize_box_file_token(PUBLIC_POS)}/../../{fa.sanitize_box_file_token(PRIVATE_BOX)}"
            f"/{fa.sanitize_box_file_token(PRIVATE_POS)}/secret.fasta", alice)
        assert status == 404, (status, raw[:200])


# ---------------------------------------------------------------------
# 7. attachment of an existing file whose box is not in the index
# ---------------------------------------------------------------------
def test_attachment_for_unknown_box_is_404() -> None:
    with Instance() as inst:
        alice = inst.seed()
        # bytes on disk, but no container in the index refers to them
        orphan = _attachment_path("box_orphan_never_created", "1-1", "orphan.fasta")
        target = inst.data_root / orphan
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_bytes(b"ORPHAN-BYTES")

        status, raw = inst.open_attachment(orphan, alice)
        assert status == 404, f"orphan attachment must 404 even for alice: {status} {raw[:200]!r}"
        assert b"ORPHAN-BYTES" not in raw


# ---------------------------------------------------------------------
# 8. /api/repair-tasks is admin-only
# ---------------------------------------------------------------------
def test_repair_tasks_require_admin() -> None:
    with Instance() as inst:
        inst.seed()
        task = inst.seed_repair_task()
        task_id = str(task["id"])

        status, raw, _ctype = _call(f"{inst.base}/api/repair-tasks")
        assert status == 401, f"anonymous repair-tasks must be 401, got {status}: {raw[:200]!r}"
        assert PRIVATE_BOX.encode() not in raw
        assert PRIVATE_SAMPLE.encode() not in raw

        bob = inst.token("bob", "bobpw")
        status, raw, _ctype = _call(f"{inst.base}/api/repair-tasks", bob)
        assert status == 403, f"plain user repair-tasks must be 403, got {status}: {raw[:200]!r}"
        assert PRIVATE_BOX.encode() not in raw

        admin = inst.token("root", "rootpw")
        status, raw, _ctype = _call(f"{inst.base}/api/repair-tasks", admin)
        assert status == 200, f"admin must list repair tasks, got {status}: {raw[:300]!r}"
        payload = _json(raw)
        assert payload.get("ok") is True, payload
        ids = {str(t.get("id") or "") for t in payload.get("tasks") or []}
        assert task_id in ids, ids

    # ---- retry / ignore: anonymous and plain user are refused ----
    with Instance() as inst:
        inst.seed()
        task = inst.seed_repair_task()
        task_id = str(task["id"])
        bob = inst.token("bob", "bobpw")
        admin = inst.token("root", "rootpw")

        for suffix in ("retry", "ignore"):
            status, raw, _ctype = _call(
                f"{inst.base}/api/repair-tasks/{task_id}/{suffix}", body={})
            assert status == 401, f"anonymous {suffix} must be 401, got {status}: {raw[:200]!r}"
            status, raw, _ctype = _call(
                f"{inst.base}/api/repair-tasks/{task_id}/{suffix}", bob, body={})
            assert status == 403, f"plain user {suffix} must be 403, got {status}: {raw[:200]!r}"

        # the task must be untouched by the refused calls
        store = inst.ui.repair_task_store
        current = store.get_task(task_id) or {}
        assert str(current.get("status") or "") == "open", current.get("status")

        status, raw, _ctype = _call(
            f"{inst.base}/api/repair-tasks/{task_id}/ignore", admin, body={})
        assert status == 200, f"admin ignore must pass, got {status}: {raw[:300]!r}"
        current = store.get_task(task_id) or {}
        assert str(current.get("status") or "") == "ignored", current.get("status")

        status, raw, _ctype = _call(
            f"{inst.base}/api/repair-tasks/{task_id}/retry", admin, body={})
        assert status in (200, 502), f"admin retry must reach the repair logic, got {status}: {raw[:300]!r}"


TESTS = [
    test_anonymous_attachment_is_404,
    test_user_cannot_read_other_users_private_attachment,
    test_owner_reads_own_private_attachment,
    test_admin_reads_any_attachment,
    test_public_attachment_readable_by_any_user,
    test_invisible_paths_do_not_leak_existence,
    test_attachment_for_unknown_box_is_404,
    test_repair_tasks_require_admin,
]


def main() -> int:
    failures = 0
    started = time.time()
    for case in TESTS:
        t0 = time.time()
        try:
            case()
        except AssertionError as exc:
            failures += 1
            print(f"FAIL {case.__name__}: {exc}")
        except Exception as exc:  # noqa: BLE001 - surface startup errors too
            failures += 1
            print(f"ERROR {case.__name__}: {type(exc).__name__}: {exc}")
        else:
            print(f"ok   {case.__name__}  ({(time.time() - t0) * 1000:.0f} ms)")
    total = time.time() - started
    print(f"\n{len(TESTS) - failures}/{len(TESTS)} passed in {total:.1f}s "
          f"(backend: {APP_DIR})")
    return 1 if failures else 0


if __name__ == "__main__":
    raise SystemExit(main())
