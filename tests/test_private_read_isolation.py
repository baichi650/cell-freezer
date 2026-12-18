#!/usr/bin/env python3
"""Regression tests: cross-user private data must not leak through read endpoints.

Covers ``GET /api/folders``, ``GET /api/boxes``, ``GET /api/boxes/{id}`` and
``GET /api/search`` - the four endpoints that used to hand out another user's
private folders/boxes/samples raw, while ``GET /api/bootstrap`` already hid
them behind ``_noAccess`` placeholders.

Every test boots a real ``UiStaticService`` on port 0 over its own throw-away
data root, seeds alice's private cabinet plus a public cabinet, and then reads
the data back as alice, bob and admin.  Nothing in the repository is touched.

Run either way::

    python tests/test_private_read_isolation.py     # direct
    python -m pytest tests/test_private_read_isolation.py -q

``FREEZER_APP_DIR`` selects the backend copy under test (defaults to
``deploy-package``); the docker/windows copies can be checked without editing
anything::

    $env:FREEZER_APP_DIR = "deploy-package/docker"
"""
from __future__ import annotations

import importlib.util
import json
import os
import pathlib
import shutil
import sys
import tempfile
import urllib.error
import urllib.request

try:  # console output is UTF-8 on every platform
    sys.stdout.reconfigure(encoding="utf-8")
    sys.stderr.reconfigure(encoding="utf-8")
except Exception:
    pass

ROOT = pathlib.Path(__file__).resolve().parent.parent
APP_DIR = pathlib.Path(os.environ.get("FREEZER_APP_DIR") or (ROOT / "deploy-package")).resolve()


def _load_backend(app_dir: pathlib.Path):
    """Import the backend from an EXPLICIT path.

    Other suites in this repository do ``sys.path.insert(0, ...)`` and
    ``__import__("freezer_app")``, which leaves a *different* copy of the module
    in ``sys.modules`` (and the repository root has a stale one).  Loading by
    file location pins the copy under test and keeps the module private to this
    file, so the result never depends on collection order.
    """
    path = app_dir / "freezer_app.py"
    assert path.is_file(), f"backend not found: {path}"
    name = "_freezer_app_under_test_" + str(abs(hash(str(app_dir))))
    spec = importlib.util.spec_from_file_location(name, path)
    module = importlib.util.module_from_spec(spec)
    sys.modules[name] = module
    sys.path.insert(0, str(app_dir))
    try:
        spec.loader.exec_module(module)
    finally:
        sys.path.pop(0)
    return module


fa = _load_backend(APP_DIR)

# alice's private data - none of these strings may reach bob
SECRET_FOLDER = "Alice私有柜"
SECRET_BOX = "Alice私有盒"
SECRET_SAMPLE = "SECRET_HELA"
SECRET_POS = "1-1"
SECRET_BOX_IN_PUBLIC = "Alice公开柜里的私有盒"
SECRET_SAMPLE_2 = "SECRET_BOX_UNDER_PUBLIC"

# public data - bob must keep seeing it
PUBLIC_FOLDER = "公开柜"
PUBLIC_BOX = "公开盒"
PUBLIC_SAMPLE = "PUBLIC_HELA"

# endpoints that answer 200 but must not mention alice's private data; the
# per-box detail endpoint is checked separately because it answers 404 to bob.
LEAK_ENDPOINTS = ("/api/folders", "/api/boxes?folderId=all", "/api/search?q=SECRET")


def _call(url: str, token: str | None = None, body: dict | None = None):
    data = json.dumps(body).encode() if body is not None else None
    req = urllib.request.Request(url, data=data, method="POST" if data else "GET")
    req.add_header("Content-Type", "application/json")
    if token:
        req.add_header("Authorization", f"Bearer {token}")
    try:
        with urllib.request.urlopen(req, timeout=20) as r:
            return r.status, r.read().decode(), r.headers.get("Content-Type", "")
    except urllib.error.HTTPError as e:
        return e.code, e.read().decode(), e.headers.get("Content-Type", "")


def _json(raw: str):
    try:
        return json.loads(raw or "{}")
    except json.JSONDecodeError:
        return {"raw": raw}


def _users_doc() -> dict:
    perms = {
        "userCanCreateBox": True, "userCanRenameBox": True, "userCanMoveBox": True,
        "userCanDeleteBox": True, "userCanCreateFolder": True, "userCanRenameFolder": True,
        "userCanMoveFolder": True, "userCanDeleteFolder": True, "userCanImportData": False,
        "userCanExportData": False, "userCanManageLogs": False, "userCanViewAllLogs": False,
        "userCanManageBackup": False,
        # needed to *create* a private item in the first place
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
    "f_priv": {"id": "f_priv", "name": SECRET_FOLDER, "nameEn": "Alice Private Cabinet",
               "parentId": None, "visibility": "private", "ownerUsername": "alice",
               "sortOrder": 1},
    "f_pub": {"id": "f_pub", "name": PUBLIC_FOLDER, "nameEn": "Public Cabinet",
              "parentId": None, "visibility": "public", "sortOrder": 2},
}

SEED_BOXES = {
    "box_priv": {
        "id": "box_priv", "name": SECRET_BOX, "nameEn": "Alice Private Box",
        "folderId": "f_priv", "rows": 2, "cols": 2,
        "visibility": "private", "ownerUsername": "alice",
        "vials": {"1-1": {"type": "cell", "name": SECRET_SAMPLE, "p": "P7",
                          "date": "2026-01-01", "remark": "topsecret"}},
    },
    "box_pub": {
        "id": "box_pub", "name": PUBLIC_BOX, "nameEn": "Public Box",
        "folderId": "f_pub", "rows": 2, "cols": 2,
        "visibility": "public", "ownerUsername": "", "sortOrder": 1,
        "vials": {"2-2": {"type": "cell", "name": PUBLIC_SAMPLE, "p": "P1",
                          "date": "2026-02-02"}},
    },
    # private container living directly under a PUBLIC folder
    "box_priv_pub_parent": {
        "id": "box_priv_pub_parent", "name": SECRET_BOX_IN_PUBLIC,
        "nameEn": "Private Box In Public Cabinet",
        "folderId": "f_pub", "rows": 2, "cols": 2,
        "visibility": "private", "ownerUsername": "alice",
        "vials": {"1-2": {"type": "cell", "name": SECRET_SAMPLE_2, "p": "P2",
                          "date": "2026-03-03"}},
    },
}


class Instance:
    """A real backend on port 0 with a temporary data root."""

    def __init__(self) -> None:
        self.work = pathlib.Path(tempfile.mkdtemp(prefix="freezer-isolation-"))
        self.ui = None
        data_root = self.work / "data"
        data_root.mkdir(parents=True)
        users_path = data_root / "users.json"
        users_path.write_text(json.dumps(_users_doc()), encoding="utf-8")
        cfg = {
            "dataRoot": str(data_root),
            "listenHost": "127.0.0.1",
            "listenPort": 0,
            "tokenTtlHours": 168,
            "usersFile": str(users_path),
            "logLevel": "ERROR",
        }
        cfg_path = self.work / "server_config.json"
        cfg_path.write_text(json.dumps(cfg), encoding="utf-8")
        self.ui = fa.UiStaticService(html_path=APP_DIR / "freezer-mobile.html",
                                     host="127.0.0.1", port=0,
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
    def get(self, path: str, token: str):
        status, raw, _ctype = _call(f"{self.base}{path}", token)
        return status, _json(raw), raw

    def token(self, username: str, password: str) -> str:
        status, raw, _ctype = _call(
            f"{self.base}/api/auth/login",
            body={"username": username, "password": password})
        payload = _json(raw)
        token = payload.get("token")
        assert status == 200 and token, f"login {username} failed: {status} {raw}"
        return token

    def seed(self) -> str:
        alice = self.token("alice", "alicepw")
        status, raw, _ctype = _call(
            f"{self.base}/api/state/save", token=alice,
            body={"folders": SEED_FOLDERS, "boxes": SEED_BOXES})
        assert status == 200, f"seeding failed: {status} {raw}"
        return alice


# ---------------------------------------------------------------------
# 1. bob must not see anything of alice's private data
# ---------------------------------------------------------------------
def test_bob_cannot_read_alice_private_data() -> None:
    with Instance() as inst:
        inst.seed()
        bob = inst.token("bob", "bobpw")

        for path in LEAK_ENDPOINTS:
            status, payload, raw = inst.get(path, bob)
            assert status == 200, f"{path} -> {status} (expected 200 for bob)"
            text = json.dumps(payload, ensure_ascii=False)
            for secret in (SECRET_SAMPLE, SECRET_SAMPLE_2, SECRET_BOX,
                           SECRET_BOX_IN_PUBLIC, SECRET_FOLDER):
                assert secret not in text, f"{path} leaked {secret!r}: {text[:400]}"

        # /api/folders keeps a placeholder node, but nothing descriptive on it
        status, folders_payload, _raw = inst.get("/api/folders", bob)
        rows = {f.get("id"): f for f in folders_payload.get("folders") or []}
        placeholder = rows.get("f_priv")
        assert placeholder is not None, "inaccessible folder must stay as a tree placeholder"
        assert placeholder.get("name") == "私人文件夹", placeholder
        assert placeholder.get("nameZh") == "私人文件夹", placeholder
        assert placeholder.get("nameEn") == "Private Folder", placeholder
        assert placeholder.get("ownerUsername") == "", placeholder
        assert placeholder.get("visibility") == "private", placeholder
        assert placeholder.get("totalBoxes") == 0, placeholder
        assert placeholder.get("totalCapacity") == 0, placeholder
        assert placeholder.get("totalSamples") == 0, placeholder
        assert placeholder.get("_noAccess") is True, placeholder
        assert placeholder.get("_placeholder") is True, placeholder
        assert placeholder.get("parentId") is None, placeholder
        # a private box directly under the placeholder must not inflate its stats
        assert placeholder.get("totalSamples") == 0, placeholder
        for stripped in ("displayType", "fridgeSpec", "fridgeZones", "tierCount",
                         "rackSlots", "ln2SlotCount", "rackPosition"):
            assert stripped not in placeholder, f"placeholder still carries {stripped}"

        # /api/boxes drops the row outright - no sampleCount/boxRev/contentHash
        status, boxes_payload, _raw = inst.get("/api/boxes?folderId=all", bob)
        ids = {b.get("id") for b in boxes_payload.get("boxes") or []}
        assert "box_priv" not in ids, ids
        assert "box_priv_pub_parent" not in ids, ids

        # /api/boxes/{id} answers exactly like a missing box (no existence oracle)
        status, missing_payload, missing_raw = inst.get("/api/boxes/does_not_exist", bob)
        assert status == 404, status
        status, private_payload, private_raw = inst.get("/api/boxes/box_priv", bob)
        assert status == 404, f"private box must 404 for bob, got {status}: {private_raw[:300]}"
        assert private_raw == missing_raw, "private box must be indistinguishable from a missing box"

        status, search_payload, _raw = inst.get("/api/search?q=SECRET", bob)
        assert (search_payload.get("items") or []) == [], search_payload


# ---------------------------------------------------------------------
# 2. alice still reads her own data everywhere (no over-filtering)
# ---------------------------------------------------------------------
def test_alice_reads_her_own_private_data() -> None:
    with Instance() as inst:
        alice = inst.seed()

        status, payload, _raw = inst.get("/api/folders", alice)
        assert status == 200
        rows = {f.get("id"): f for f in payload.get("folders") or []}
        assert rows["f_priv"]["name"] == SECRET_FOLDER, rows.get("f_priv")
        assert rows["f_priv"]["ownerUsername"] == "alice", rows.get("f_priv")
        assert not rows["f_priv"].get("_noAccess"), rows.get("f_priv")
        assert rows["f_priv"]["totalBoxes"] == 1, rows.get("f_priv")  # box_priv

        status, payload, _raw = inst.get("/api/boxes?folderId=all", alice)
        assert status == 200
        rows = {b.get("id"): b for b in payload.get("boxes") or []}
        assert rows["box_priv"]["name"] == SECRET_BOX, rows.get("box_priv")
        assert rows["box_priv"]["sampleCount"] == 1, rows.get("box_priv")
        assert rows["box_priv"]["visibility"] == "private", rows.get("box_priv")

        status, payload, _raw = inst.get("/api/boxes/box_priv", alice)
        assert status == 200, status
        assert SECRET_SAMPLE in json.dumps(payload, ensure_ascii=False)

        status, payload, _raw = inst.get("/api/search?q=SECRET", alice)
        assert status == 200
        names = {i.get("name") for i in payload.get("items") or []}
        assert names == {SECRET_SAMPLE, SECRET_SAMPLE_2}, names


# ---------------------------------------------------------------------
# 3. admin bypasses the filter
# ---------------------------------------------------------------------
def test_admin_sees_all_data() -> None:
    with Instance() as inst:
        inst.seed()
        admin = inst.token("root", "rootpw")

        status, payload, _raw = inst.get("/api/folders", admin)
        assert status == 200
        rows = {f.get("id"): f for f in payload.get("folders") or []}
        assert rows["f_priv"]["name"] == SECRET_FOLDER, rows.get("f_priv")
        assert rows["f_priv"]["ownerUsername"] == "alice", rows.get("f_priv")
        assert rows["f_priv"]["totalBoxes"] == 1, rows.get("f_priv")

        status, payload, _raw = inst.get("/api/boxes?folderId=all", admin)
        ids = {b.get("id") for b in payload.get("boxes") or []}
        assert {"box_priv", "box_pub", "box_priv_pub_parent"} <= ids, ids

        status, payload, _raw = inst.get("/api/boxes/box_priv", admin)
        assert status == 200, status
        assert SECRET_SAMPLE in json.dumps(payload, ensure_ascii=False)

        status, payload, _raw = inst.get("/api/search?q=SECRET", admin)
        names = {i.get("name") for i in payload.get("items") or []}
        assert names == {SECRET_SAMPLE, SECRET_SAMPLE_2}, names


# ---------------------------------------------------------------------
# 4. public data stays readable for bob (no over-filtering)
# ---------------------------------------------------------------------
def test_bob_still_reads_public_data() -> None:
    with Instance() as inst:
        inst.seed()
        bob = inst.token("bob", "bobpw")

        status, payload, _raw = inst.get("/api/folders", bob)
        rows = {f.get("id"): f for f in payload.get("folders") or []}
        assert rows["f_pub"]["name"] == PUBLIC_FOLDER, rows.get("f_pub")
        assert not rows["f_pub"].get("_noAccess"), rows.get("f_pub")
        assert rows["f_pub"]["totalBoxes"] >= 1, rows.get("f_pub")

        status, payload, _raw = inst.get("/api/boxes?folderId=all", bob)
        ids = {b.get("id") for b in payload.get("boxes") or []}
        assert ids == {"box_pub"}, ids
        assert payload["boxes"][0]["name"] == PUBLIC_BOX
        assert payload["boxes"][0]["sampleCount"] == 1

        status, payload, _raw = inst.get("/api/boxes/box_pub", bob)
        assert status == 200, status
        assert PUBLIC_SAMPLE in json.dumps(payload, ensure_ascii=False)

        status, payload, _raw = inst.get("/api/search?q=PUBLIC", bob)
        names = {i.get("name") for i in payload.get("items") or []}
        assert names == {PUBLIC_SAMPLE}, names

        # the folderId filter keeps working on top of the visibility filter
        status, payload, _raw = inst.get("/api/boxes?folderId=f_priv", bob)
        assert status == 200
        assert (payload.get("boxes") or []) == [], payload


# ---------------------------------------------------------------------
# 5. private box under a public folder stays hidden from bob
# ---------------------------------------------------------------------
def test_private_box_in_public_folder_is_hidden() -> None:
    with Instance() as inst:
        alice = inst.seed()
        bob = inst.token("bob", "bobpw")

        status, payload, raw = inst.get("/api/boxes/box_priv_pub_parent", bob)
        assert status == 404, f"private box under public folder leaked ({status}): {raw[:300]}"
        assert SECRET_SAMPLE_2 not in raw

        status, payload, _raw = inst.get("/api/boxes?folderId=f_pub", bob)
        ids = {b.get("id") for b in payload.get("boxes") or []}
        assert ids == {"box_pub"}, ids

        status, payload, _raw = inst.get("/api/search?q=PUBLIC", bob)
        text = json.dumps(payload, ensure_ascii=False)
        assert SECRET_BOX_IN_PUBLIC not in text
        assert SECRET_SAMPLE_2 not in text
        # searching by the private box's own name must find nothing either
        status, payload, _raw = inst.get("/api/search?q=" + urllib.parse.quote(SECRET_BOX_IN_PUBLIC), bob)
        assert (payload.get("items") or []) == [], payload

        # ... but its owner and an admin still see it
        status, payload, _raw = inst.get("/api/boxes/box_priv_pub_parent", alice)
        assert status == 200, status
        assert SECRET_SAMPLE_2 in json.dumps(payload, ensure_ascii=False)


TESTS = [
    test_bob_cannot_read_alice_private_data,
    test_alice_reads_her_own_private_data,
    test_admin_sees_all_data,
    test_bob_still_reads_public_data,
    test_private_box_in_public_folder_is_hidden,
]


def main() -> int:
    import time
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
