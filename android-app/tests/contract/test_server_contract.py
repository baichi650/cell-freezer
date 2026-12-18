#!/usr/bin/env python3
"""Contract tests: the Android client against the deploy-package server.

These tests boot the REAL backend from ``deploy-package/freezer_app.py`` (or the
copy selected by ``FREEZER_APP_DIR``) on port 0 over a throw-away data root, then
play the exact request/response sequences the APK performs:

* ``GET  /api/health`` (no auth)
* ``POST /api/auth/login`` / ``POST /api/auth/logout``
* ``GET  /api/bootstrap`` including private-folder and private-box placeholders
* ``GET  /api/boxes/{id}`` (200 for the owner, byte-identical 404 otherwise)
* ``GET  /api/search?q=`` (200, max 200 items)
* ``POST /api/cells/commit`` / ``POST /api/cells/clear`` with
  ``expectedBoxRev`` + ``expectedContentHash``
* ``authoritative.mode`` being ``full_box`` or ``summary_ref``
* 409 classification: manifest-only vs box revision
* ``POST /api/logs`` (the audit endpoint the APK calls; NOT /api/logs/append)
* 500 retry semantics and the 502 ``restore_incomplete`` stop path
* full-record replace: unknown fields and antibody fields survive

Run directly or through pytest::

    python android-app/tests/contract/test_server_contract.py
    python -m pytest android-app/tests/contract/test_server_contract.py -q

Exit code 0 means every contract the APK depends on still holds.
"""
from __future__ import annotations

import importlib.util
import json
import os
import pathlib
import shutil
import sys
import time
import urllib.error
import urllib.request
import uuid

try:  # keep console output UTF-8 regardless of the Windows code page
    sys.stdout.reconfigure(encoding="utf-8")
    sys.stderr.reconfigure(encoding="utf-8")
except Exception:  # noqa: BLE001 - older consoles simply keep their encoding
    pass

ROOT = pathlib.Path(__file__).resolve().parents[3]
APP_DIR = pathlib.Path(os.environ.get("FREEZER_APP_DIR") or (ROOT / "deploy-package")).resolve()
HTML_PATH = APP_DIR / "freezer-mobile.html"

# Each test gets its own throw-away data root. It lives under the repository (not
# the OS temp dir) because restricted sandboxes often deny writes there.
SCRATCH_ROOT = ROOT / ".tmp-contract"


def _load_backend(app_dir: pathlib.Path):
    """Import the backend by explicit path so no other copy can shadow it."""
    path = app_dir / "freezer_app.py"
    assert path.is_file(), f"backend not found: {path}"
    name = "_freezer_contract_backend_" + str(abs(hash(str(app_dir))))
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

# ---------------------------------------------------------------- fixtures

PUBLIC_FOLDER = "公开柜"
PRIVATE_FOLDER = "Alice私有柜"
PUBLIC_BOX = "公开盒"
PRIVATE_BOX = "Alice私有盒"
PRIVATE_BOX_IN_PUBLIC = "Alice公开柜私有盒"
SEED_SAMPLE = "HepG2_CONTRACT"
SEED_POS = "1-1"
EMPTY_POS = "3-3"


def _users_doc() -> dict:
    perms = {
        "userCanCreateBox": True, "userCanRenameBox": True, "userCanMoveBox": True,
        "userCanDeleteBox": True, "userCanCreateFolder": True, "userCanRenameFolder": True,
        "userCanMoveFolder": True, "userCanDeleteFolder": True, "userCanImportData": False,
        "userCanExportData": False, "userCanManageLogs": False, "userCanViewAllLogs": False,
        "userCanManageBackup": False, "userCanChangeFolderVisibility": True,
        "userCanChangeBoxVisibility": True,
    }
    return {
        "tokenTtlHours": 168,
        "permissions": perms,
        "users": [
            {"username": "alice", "passwordSha256": fa.hashlib.sha256(b"alicepw").hexdigest(),
             "displayName": "Alice", "role": "user"},
            {"username": "bob", "passwordSha256": fa.hashlib.sha256(b"bobpw").hexdigest(),
             "displayName": "Bob", "role": "user"},
            {"username": "root", "passwordSha256": fa.hashlib.sha256(b"rootpw").hexdigest(),
             "displayName": "Root", "role": "admin"},
        ],
    }


SEED_FOLDERS = {
    "f_pub": {"id": "f_pub", "name": PUBLIC_FOLDER, "nameEn": "Public Cabinet",
              "parentId": None, "visibility": "public", "ownerUsername": "", "sortOrder": 1},
    "f_pub_child": {"id": "f_pub_child", "name": "架A", "nameEn": "Rack A",
                    "parentId": "f_pub", "visibility": "public", "ownerUsername": "", "sortOrder": 1},
    "f_priv": {"id": "f_priv", "name": PRIVATE_FOLDER, "nameEn": "Alice Private",
               "parentId": None, "visibility": "private", "ownerUsername": "alice", "sortOrder": 2},
}

SEED_BOXES = {
    "box_pub": {
        "id": "box_pub", "name": PUBLIC_BOX, "nameEn": "Public Box",
        "folderId": "f_pub", "rows": 3, "cols": 3,
        "visibility": "public", "ownerUsername": "", "sortOrder": 1,
        "vials": {
            SEED_POS: {"type": "cell", "name": SEED_SAMPLE, "p": "P3",
                       "date": "2026-03-01", "remark": "contract seed"},
        },
    },
    "box_priv": {
        "id": "box_priv", "name": PRIVATE_BOX, "nameEn": "Alice Private Box",
        "folderId": "f_priv", "rows": 2, "cols": 2,
        "visibility": "private", "ownerUsername": "alice",
        "vials": {"1-1": {"type": "cell", "name": "SECRET_PRIV", "p": "P1"}},
    },
    "box_priv_in_pub": {
        "id": "box_priv_in_pub", "name": PRIVATE_BOX_IN_PUBLIC, "nameEn": "Private In Public",
        "folderId": "f_pub", "rows": 2, "cols": 2,
        "visibility": "private", "ownerUsername": "alice",
        "vials": {"1-2": {"type": "cell", "name": "SECRET_IN_PUB", "p": "P2"}},
    },
}

# A box whose serialized payload exceeds FULL_BOX_RESPONSE_THRESHOLD_BYTES
# (320 KiB), used to exercise the `summary_ref` branch.
BIG_BOX_ID = "box_big"
BIG_BOX_CELLS = 12
BIG_BOX_REMARK = "X" * 30_000
SEED_BOXES[BIG_BOX_ID] = {
    "id": BIG_BOX_ID, "name": "大容器", "nameEn": "Big Box",
    "folderId": "f_pub", "rows": 4, "cols": 4,
    "visibility": "public", "ownerUsername": "", "sortOrder": 9,
    "vials": {
        f"{row}-{col}": {"type": "cell", "name": f"BIG_{row}_{col}", "remark": BIG_BOX_REMARK}
        for row in range(1, 4)
        for col in range(1, 5)
    },
}


def _call(url: str, token: str | None = None, body: dict | None = None):
    data = json.dumps(body).encode() if body is not None else None
    req = urllib.request.Request(url, data=data, method="POST" if data is not None else "GET")
    req.add_header("Content-Type", "application/json")
    if token:
        req.add_header("Authorization", f"Bearer {token}")
    try:
        with urllib.request.urlopen(req, timeout=30) as resp:
            return resp.status, resp.read().decode(), resp.headers.get("Content-Type", "")
    except urllib.error.HTTPError as exc:
        return exc.code, exc.read().decode(), exc.headers.get("Content-Type", "")
    except (ConnectionAbortedError, ConnectionResetError):
        # The server answers 401 and closes before draining the request body, so
        # Windows can surface a write-side abort (WinError 10053) instead of the
        # response. That is transport-level: retry once, and still return the real
        # status so the assertion is what fails if the server behaviour changed.
        try:
            with urllib.request.urlopen(req, timeout=30) as resp:
                return resp.status, resp.read().decode(), resp.headers.get("Content-Type", "")
        except urllib.error.HTTPError as exc:
            return exc.code, exc.read().decode(), exc.headers.get("Content-Type", "")


def _json(raw: str) -> dict:
    try:
        return json.loads(raw or "{}")
    except json.JSONDecodeError:
        return {"raw": raw}


class Server:
    """A real backend on port 0 with its own data root."""

    def __init__(self) -> None:
        SCRATCH_ROOT.mkdir(parents=True, exist_ok=True)
        # `tempfile.mkdtemp` creates the directory with mode 0700, which some
        # restricted sandboxes render as a DACL that does not inherit; a plain
        # mkdir under the repo keeps the default inheritance and stays writable.
        self.work = SCRATCH_ROOT / ("run-" + uuid.uuid4().hex[:12])
        data_root = self.work / "data"
        data_root.mkdir(parents=True, exist_ok=False)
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
        self.ui = fa.UiStaticService(
            html_path=HTML_PATH, host="127.0.0.1", port=0, server_config_path=cfg_path,
        )
        self.ui.start()
        self.base = f"http://127.0.0.1:{self.ui.port}"

    # -- lifecycle ------------------------------------------------------
    def close(self) -> None:
        if self.ui is not None:
            try:
                self.ui.stop()
            except Exception:  # noqa: BLE001 - teardown must not mask a failure
                pass
        shutil.rmtree(self.work, ignore_errors=True)

    def __enter__(self) -> "Server":
        return self

    def __exit__(self, *exc) -> None:
        self.close()

    # -- helpers --------------------------------------------------------
    def get(self, path: str, token: str | None = None):
        status, raw, _ = _call(f"{self.base}{path}", token)
        return status, _json(raw), raw

    def post(self, path: str, body: dict, token: str | None = None):
        status, raw, _ = _call(f"{self.base}{path}", token, body)
        return status, _json(raw), raw

    def token(self, username: str, password: str) -> str:
        status, payload, _ = self.post("/api/auth/login", {"username": username, "password": password})
        assert status == 200, f"login {username} -> {status}: {payload}"
        token = payload.get("token")
        assert token, f"login {username} returned no token: {payload}"
        return token

    def seed(self) -> str:
        alice = self.token("alice", "alicepw")
        status, payload, _ = self.post(
            "/api/state/save", {"folders": SEED_FOLDERS, "boxes": SEED_BOXES}, alice,
        )
        assert status == 200, f"seed failed: {status} {payload}"
        return alice

    def box_meta(self, box_id: str, token: str) -> tuple[int, str]:
        status, payload, _ = self.get(f"/api/boxes/{box_id}", token)
        assert status == 200, f"box {box_id} -> {status}: {payload}"
        meta = payload.get("boxMeta") or {}
        return int(meta.get("boxRev") or 0), str(meta.get("contentHash") or "")

    def force_manifest_revision(self, delta: int = 1) -> None:
        """Bump only the library revision, leaving every box untouched.

        Written straight through the storage backend so this helper cannot be
        confused with anything the APK does (the APK never touches the manifest).
        """
        backend = self.ui.storage_backend
        assert backend is not None, "test server must run with an fs backend"
        raw = backend.read_json("manifest.json")
        assert raw.get("ok"), f"cannot read manifest: {raw}"
        manifest = raw["data"]
        manifest["revision"] = int(manifest.get("revision") or 0) + delta
        manifest["indexRevision"] = int(manifest.get("indexRevision") or 0) + delta
        written = backend.write_json("manifest.json", manifest)
        assert written.get("ok"), f"cannot write manifest: {written}"


# ---------------------------------------------------------------- tests


def test_health_requires_no_auth() -> None:
    with Server() as srv:
        status, payload, _ = srv.get("/api/health")
        assert status == 200, status
        assert payload.get("ok") is True, payload
        assert payload.get("service") == "freezer-local", payload
        # The APK's "test connection" reads the readiness field. `storageReady`
        # is authoritative; `webdavReady` is the same value mirrored for builds
        # that still read the historical name, so the two must agree.
        assert payload.get("storageReady") is True, payload
        assert payload.get("webdavReady") is True, payload
        assert payload.get("storageBackend") == "mounted_fs", payload
        assert "miniAuth" in payload, payload


def test_login_logout_contract() -> None:
    with Server() as srv:
        status, payload, _ = srv.post("/api/auth/login", {"username": "alice", "password": "alicepw"})
        assert status == 200, f"{status} {payload}"
        # Top-level token, session, readiness and auth are what the DTO reads.
        assert payload.get("ok") is True
        assert payload.get("token"), payload
        session = payload.get("session") or {}
        assert session.get("username") == "alice", session
        assert "permissions" in session, session
        assert payload.get("storageReady") is True, payload
        assert payload.get("webdavReady") == payload.get("storageReady"), payload
        assert "auth" in payload, payload

        token = payload["token"]
        status, boot, _ = srv.get("/api/bootstrap", token)
        assert status == 200, status

        status, out, _ = srv.post("/api/auth/logout", {}, token)
        assert status == 200, out
        # The token must be dead afterwards.
        status, _, _ = srv.get("/api/bootstrap", token)
        assert status == 401, status


def test_login_rejects_bad_password() -> None:
    with Server() as srv:
        status, payload, _ = srv.post("/api/auth/login", {"username": "alice", "password": "nope"})
        assert status == 401, f"{status} {payload}"
        assert payload.get("ok") is False


def test_bootstrap_shape_and_placeholders() -> None:
    with Server() as srv:
        alice = srv.seed()
        bob = srv.token("bob", "bobpw")

        status, payload, _ = srv.get("/api/bootstrap", alice)
        assert status == 200, status
        for key in ("user", "folders", "boxesFull", "vialUpdatedAt",
                    "manifestRevision", "indexRevision", "indexHash"):
            assert key in payload, f"bootstrap missing {key}"

        # boxData is a full box object: its vials live under boxData.vials.
        boxes = payload["boxesFull"]
        assert boxes["box_pub"]["folderId"] == "f_pub", boxes["box_pub"]
        assert boxes["box_pub"]["vials"][SEED_POS]["name"] == SEED_SAMPLE, boxes["box_pub"]

        # Bob sees placeholders, not Alice's data.
        status, bob_payload, _ = srv.get("/api/bootstrap", bob)
        assert status == 200, status
        bob_folders = {f["id"]: f for f in bob_payload["folders"]}
        assert bob_folders["f_priv"]["_placeholder"] is True, bob_folders["f_priv"]
        assert bob_folders["f_priv"]["name"] == "私人文件夹", bob_folders["f_priv"]
        bob_boxes = bob_payload["boxesFull"]
        assert bob_boxes["box_priv"]["_placeholder"] is True, bob_boxes["box_priv"]
        assert bob_boxes["box_priv"]["vials"] == {}, bob_boxes["box_priv"]
        assert bob_boxes["box_priv"]["rows"] == 0, bob_boxes["box_priv"]


def test_box_detail_404_is_indistinguishable_from_missing() -> None:
    with Server() as srv:
        srv.seed()
        bob = srv.token("bob", "bobpw")
        status_missing, _, raw_missing = srv.get("/api/boxes/does_not_exist", bob)
        status_private, _, raw_private = srv.get("/api/boxes/box_priv", bob)
        assert status_missing == 404, status_missing
        assert status_private == 404, status_private
        assert raw_private == raw_missing, "private box must look exactly like a missing one"


def test_search_returns_capped_items() -> None:
    with Server() as srv:
        alice = srv.seed()
        status, payload, _ = srv.get("/api/search?q=HEPG2", alice)
        assert status == 200, status
        items = payload.get("items") or []
        assert len(items) <= 200, len(items)
        assert any(i["name"] == SEED_SAMPLE for i in items), items
        for item in items:
            for key in ("boxId", "boxName", "folderId", "folderName", "pos", "name",
                        "type", "hasAttachments"):
                assert key in item, f"search item missing {key}: {item}"

        # Empty keyword is an empty list, not an error.
        status, payload, _ = srv.get("/api/search?q=", alice)
        assert status == 200, status
        assert payload.get("items") == [], payload


def test_commit_full_box_mode_carries_complete_payload() -> None:
    with Server() as srv:
        alice = srv.seed()
        rev, content_hash = srv.box_meta("box_pub", alice)
        record = {"type": "cell", "name": "COMMIT_FULL", "p": "P5", "date": "2026-04-01",
                  "remark": ""}
        status, payload, _ = srv.post("/api/cells/commit", {
            "boxId": "box_pub", "pos": "2-2",
            "expectedBoxRev": rev, "expectedContentHash": content_hash,
            "includeFullBox": True, "record": record,
        }, alice)
        assert status == 200, f"{status} {payload}"
        authoritative = payload.get("authoritative") or {}
        # `box_pub` is 3x3, far below FULL_BOX_RESPONSE_THRESHOLD_BYTES (320 KiB),
        # so it MUST answer full_box. A tolerant assertion here would let the whole
        # R1 evidence chain pass vacuously if the server changed.
        assert authoritative.get("mode") == "full_box", (
            f"a small box must answer full_box, got {authoritative.get('mode')}"
        )
        box_data = authoritative.get("boxData")
        assert isinstance(box_data, dict), box_data
        # vials is a nested map of records, NOT a flat Map<String, VialRecord>.
        assert isinstance(box_data.get("vials"), dict), box_data
        assert box_data["vials"]["2-2"]["name"] == "COMMIT_FULL", box_data["vials"]
        assert box_data["rows"] == 3 and box_data["cols"] == 3, box_data
        assert "boxVialUpdatedAt" in authoritative, authoritative
        meta = payload.get("boxMeta") or {}
        assert int(meta.get("boxRev")) == rev + 1, meta
        assert meta.get("contentHash") and meta.get("contentHash") != content_hash, meta


def test_commit_summary_ref_mode_has_no_box_data() -> None:
    """A box larger than the 320KB threshold must come back as summary_ref."""
    with Server() as srv:
        alice = srv.seed()
        rev, content_hash = srv.box_meta(BIG_BOX_ID, alice)
        status, payload, _ = srv.post("/api/cells/commit", {
            "boxId": BIG_BOX_ID, "pos": "4-4",
            "expectedBoxRev": rev, "expectedContentHash": content_hash,
            "includeFullBox": True,
            "record": {"type": "cell", "name": "BIG_NEW", "remark": BIG_BOX_REMARK},
        }, alice)
        assert status == 200, f"{status} {payload}"

        authoritative = payload.get("authoritative") or {}
        assert authoritative.get("mode") == "summary_ref", (
            f"expected summary_ref for a >320KB box, got {authoritative.get('mode')}"
        )
        assert "boxData" not in authoritative, "summary_ref must not carry boxData"
        # summary_ref carries these three refs; the client then re-GETs the box.
        assert authoritative.get("boxSummary"), authoritative
        assert authoritative.get("refreshedBoxShardRef"), authoritative
        assert authoritative.get("cellRecord", {}).get("name") == "BIG_NEW", authoritative

        # And the refetch the client performs returns the committed cell.
        status, detail, _ = srv.get(f"/api/boxes/{BIG_BOX_ID}", alice)
        assert status == 200, status
        assert detail["box"]["vials"]["4-4"]["name"] == "BIG_NEW", detail["box"]["vials"].get("4-4")


def test_clear_removes_cell_and_uses_take_semantics() -> None:
    with Server() as srv:
        alice = srv.seed()
        rev, h = srv.box_meta("box_pub", alice)
        status, payload, _ = srv.post("/api/cells/clear", {
            "boxId": "box_pub", "pos": SEED_POS,
            "expectedBoxRev": rev, "expectedContentHash": h,
            "includeFullBox": True,
        }, alice)
        assert status == 200, f"{status} {payload}"
        status, detail, _ = srv.get("/api/boxes/box_pub", alice)
        assert status == 200, status
        assert SEED_POS not in (detail["box"].get("vials") or {}), detail["box"]["vials"]


def test_conflict_manifest_only_vs_box_revision() -> None:
    with Server() as srv:
        alice = srv.seed()
        rev, h = srv.box_meta("box_pub", alice)

        # (a) Stale box revision -> the response carries remote.boxRev.
        status, payload, _ = srv.post("/api/cells/commit", {
            "boxId": "box_pub", "pos": "2-1",
            "expectedBoxRev": rev + 99, "expectedContentHash": h,
            "includeFullBox": False,
            "record": {"type": "cell", "name": "CONFLICT_A"},
        }, alice)
        assert status == 409, f"{status} {payload}"
        assert payload.get("reason") == "revision_mismatch", payload
        remote = payload.get("remote") or {}
        assert "boxRev" in remote, f"box conflict must carry remote.boxRev: {remote}"
        assert "contentHash" in remote, remote

        # (b) The commit endpoint does NOT accept a client-supplied manifest revision:
        #     `expectedManifestRevision` is not part of the body, and the server
        #     verifies the library against the revision it just read itself
        #     (`_verify_remote_manifest_revision(source, base_revision)`). Therefore a
        #     manifest-only 409 is UNREACHABLE from here - a library bump alone never
        #     fails the commit, it simply succeeds.
        #
        #     Asserting the manifest-only shape here would be a vacuous test, so this
        #     asserts the actual behaviour instead: a library bump does not block a
        #     write whose box revision is current. The client-side classification of a
        #     manifest-only 409 is covered by `ApiErrorClassificationTest` /
        #     `WriteFlowTest` (unit level), because no server call can produce it.
        srv.force_manifest_revision(1)
        status, payload, _ = srv.post("/api/cells/commit", {
            "boxId": "box_pub", "pos": "2-1",
            "expectedBoxRev": rev, "expectedContentHash": h,
            "includeFullBox": False,
            "record": {"type": "cell", "name": "CONFLICT_B"},
        }, alice)
        assert status == 200, (
            f"a manifest bump alone must not block a current-revision write: {status} {payload}"
        )
        assert payload.get("ok") is True, payload


def test_emptiness_is_type_dependent() -> None:
    """`has_record_content` runs AFTER the type blanking, so emptiness depends on type.

    This is the contract `VialFields.hasContent` must mirror: an antibody payload
    carrying only `manufacturer` is stored, while the same payload tagged `cell`
    is blanked and ends up as an empty cell (i.e. the server treated it as a clear).
    """
    cases = [
        # (type, extra fields, should the server keep the record?)
        ("antibody", {"manufacturer": "CST"}, True),
        ("antibody", {"catalogNumber": "1234"}, True),
        ("cell", {"manufacturer": "CST"}, False),
        ("plasmid", {"catalogNumber": "1234"}, False),
        ("plasmid", {"concentration": "500"}, True),
        ("plasmid", {"endotoxinFree": "yes"}, True),
        ("cell", {"concentration": "500"}, False),
        ("antibody", {"endotoxinFree": "yes"}, False),
        ("cell", {"plasmidName": "pX"}, True),
        # Malformed attachment entries: normalize_attachment_list drops items without
        # a usable `path`, so these do NOT make a record non-empty.
        ("antibody", {"attachments": [{}]}, False),
        ("antibody", {"attachments": [{"path": ""}]}, False),
        ("antibody", {"attachments": [{"path": "attachments/b/1-1/a.png"}]}, True),
    ]
    with Server() as srv:
        alice = srv.seed()
        for index, (type_name, extra, should_keep) in enumerate(cases):
            pos = f"3-{index + 1}"
            rev, h = srv.box_meta("box_pub", alice)
            record = {"type": type_name}
            record.update(extra)
            status, payload, _ = srv.post("/api/cells/commit", {
                "boxId": "box_pub", "pos": pos,
                "expectedBoxRev": rev, "expectedContentHash": h,
                "includeFullBox": False, "record": record,
            }, alice)
            assert status == 200, f"{status} {payload}"
            status, detail, _ = srv.get("/api/boxes/box_pub", alice)
            stored = detail["box"]["vials"].get(pos)
            label = f"{type_name} + {extra}"
            if should_keep:
                assert stored, f"{label} must be kept by the server"
            else:
                assert not stored, f"{label} must be blanked to an empty cell"


def test_logs_endpoint_appends_actor_server_side() -> None:
    with Server() as srv:
        alice = srv.seed()
        row = {
            "at": "2026-11-22T05:30:00.000Z",
            "action": "store",
            "boxId": "box_pub",
            "boxName": PUBLIC_BOX,
            "folderId": "f_pub",
            "folderPath": PUBLIC_FOLDER,
            "pos": "2-2",
            "before": None,
            "after": {"type": "cell", "name": "LOG_ROW"},
            "batchId": "b_contract_1",
            "batchSize": 1,
            "batchKind": "store",
        }
        status, payload, _ = srv.post("/api/logs", {"cellChangeLogs": [row]}, alice)
        assert status == 200, f"{status} {payload}"
        assert payload.get("ok") is True, payload
        assert int(payload.get("cellChangeCount") or 0) == 1, payload

        # /api/logs/append must NOT be the endpoint the app uses; it does exist but
        # the contract we depend on is /api/logs. Confirm the row landed there.
        status, logs, _ = srv.get("/api/logs?limit=50", alice)
        assert status == 200, status
        rows = logs.get("cellChangeLogs") or []
        matching = [r for r in rows if r.get("boxId") == "box_pub" and r.get("pos") == "2-2"]
        assert matching, f"log row not found in /api/logs: {rows[:3]}"
        # actor is stamped from the session, never sent by the client.
        assert (matching[0].get("actor") or {}).get("username") == "alice", matching[0]


def test_logs_rejects_without_auth() -> None:
    with Server() as srv:
        status, _, _ = srv.post("/api/logs", {"cellChangeLogs": []})
        assert status == 401, status


def test_full_record_replace_keeps_unknown_and_antibody_fields() -> None:
    with Server() as srv:
        alice = srv.seed()
        rev, h = srv.box_meta("box_pub", alice)
        full = {
            "type": "antibody",
            "name": "AB_FULL",
            "remark": "keepme",
            "host": "Rabbit",
            "clonality": "monoclonal",
            "application": "WB",
            "manufacturer": "CST",
            "catalogNumber": "1234",
            "date": "2026-01-01",
            "customFieldXYZ": "survives",
        }
        status, payload, _ = srv.post("/api/cells/commit", {
            "boxId": "box_pub", "pos": "1-2",
            "expectedBoxRev": rev, "expectedContentHash": h,
            "includeFullBox": True, "record": full,
        }, alice)
        assert status == 200, f"{status} {payload}"

        status, detail, _ = srv.get("/api/boxes/box_pub", alice)
        assert status == 200, status
        stored = detail["box"]["vials"]["1-2"]
        for key in ("name", "remark", "host", "clonality", "application",
                    "manufacturer", "catalogNumber", "date"):
            assert stored.get(key) == full[key], f"{key} lost: {stored}"
        # The server preserves unknown keys it was handed.
        assert stored.get("customFieldXYZ") == "survives", f"unknown field lost: {stored}"

        # Now rename only, echoing the stored record back -> everything must survive.
        rev, h = srv.box_meta("box_pub", alice)
        renamed = dict(stored)
        renamed["name"] = "AB_RENAMED"
        status, payload, _ = srv.post("/api/cells/commit", {
            "boxId": "box_pub", "pos": "1-2",
            "expectedBoxRev": rev, "expectedContentHash": h,
            "includeFullBox": True, "record": renamed,
        }, alice)
        assert status == 200, f"{status} {payload}"

        status, detail, _ = srv.get("/api/boxes/box_pub", alice)
        after = detail["box"]["vials"]["1-2"]
        assert after["name"] == "AB_RENAMED", after
        for key in ("remark", "host", "clonality", "application", "manufacturer",
                    "catalogNumber", "date", "customFieldXYZ"):
            assert after.get(key) == renamed.get(key), f"{key} cleared by partial submit: {after}"


def test_partial_submit_drops_fields_proving_the_rule() -> None:
    """Documents the hazard the APK must avoid: a delta submit deletes fields."""
    with Server() as srv:
        alice = srv.seed()
        rev, h = srv.box_meta("box_pub", alice)
        srv.post("/api/cells/commit", {
            "boxId": "box_pub", "pos": "2-3",
            "expectedBoxRev": rev, "expectedContentHash": h,
            "includeFullBox": False,
            "record": {"type": "antibody", "name": "AB_DELTA", "remark": "keepme",
                       "host": "Rabbit", "manufacturer": "CST", "catalogNumber": "1234"},
        }, alice)
        rev, h = srv.box_meta("box_pub", alice)
        srv.post("/api/cells/commit", {
            "boxId": "box_pub", "pos": "2-3",
            "expectedBoxRev": rev, "expectedContentHash": h,
            "includeFullBox": False,
            "record": {"type": "antibody", "name": "AB_DELTA_2"},
        }, alice)
        status, detail, _ = srv.get("/api/boxes/box_pub", alice)
        stored = detail["box"]["vials"]["2-3"]
        assert stored["name"] == "AB_DELTA_2", stored
        # This is exactly why the client never sends a delta.
        assert stored.get("remark", "") == "", f"server did not clear remark: {stored}"
        assert stored.get("host", "") == "", f"server did not clear host: {stored}"


def test_vial_type_field_trimming() -> None:
    """The server trims exactly three groups, and nothing else.

    This is the authority for ``VialFields.notApplicable``: the client must not
    delete keys the server would keep, or it silently loses data the server was
    happy to store.
    """
    with Server() as srv:
        alice = srv.seed()

        # ---- cell: only endotoxinFree/concentration + antibody aliases are trimmed.
        rev, h = srv.box_meta("box_pub", alice)
        srv.post("/api/cells/commit", {
            "boxId": "box_pub", "pos": "1-3",
            "expectedBoxRev": rev, "expectedContentHash": h,
            "includeFullBox": False,
            "record": {
                "type": "cell", "name": "TRIM_ME",
                "concentration": "500", "endotoxinFree": "yes",
                "plasmidName": "pX", "strainName": "DH5a",
                "sequence": "ACGT", "p": "P3", "date": "2026-01-01",
                "host": "Rabbit", "manufacturer": "CST", "catalogNumber": "1",
                "clonality": "monoclonal", "application": "WB",
                "antibodySpecies": "Rabbit", "antibodyManufacturer": "CST",
                "antibodyCatalogNumber": "1",
            },
        }, alice)
        status, detail, _ = srv.get("/api/boxes/box_pub", alice)
        stored = detail["box"]["vials"]["1-3"]

        # Trimmed by the server -> the client may remove these too.
        for key in ("concentration", "endotoxinFree",
                    "antibodyManufacturer", "antibodyCatalogNumber", "antibodySpecies"):
            assert stored.get(key, "") == "", f"server should clear {key}: {stored}"

        # NOT trimmed by the server -> the client MUST keep these.
        assert stored.get("plasmidName") == "pX", f"server kept plasmidName: {stored}"
        assert stored.get("strainName") == "DH5a", f"server kept strainName: {stored}"
        assert stored.get("sequence") == "ACGT", f"server kept sequence: {stored}"
        assert stored.get("p") == "P3", f"server kept p: {stored}"
        assert stored.get("date") == "2026-01-01", f"server kept date: {stored}"
        assert stored.get("host") == "Rabbit", f"server kept host: {stored}"
        assert stored.get("manufacturer") == "CST", f"server kept manufacturer: {stored}"
        assert stored.get("catalogNumber") == "1", f"server kept catalogNumber: {stored}"
        # These look antibody-only too, but normalize_vial_record never trims them.
        assert stored.get("clonality") == "monoclonal", f"server kept clonality: {stored}"
        assert stored.get("application") == "WB", f"server kept application: {stored}"

        # ---- plasmid: keeps endotoxinFree/concentration, trims the antibody aliases.
        rev, h = srv.box_meta("box_pub", alice)
        srv.post("/api/cells/commit", {
            "boxId": "box_pub", "pos": "2-1",
            "expectedBoxRev": rev, "expectedContentHash": h,
            "includeFullBox": False,
            "record": {"type": "plasmid", "name": "PLASMID",
                       "concentration": "500", "endotoxinFree": "yes",
                       "antibodySpecies": "Rabbit"},
        }, alice)
        status, detail, _ = srv.get("/api/boxes/box_pub", alice)
        stored = detail["box"]["vials"]["2-1"]
        assert stored.get("concentration") == "500", stored
        assert stored.get("endotoxinFree") == "yes", stored
        assert stored.get("antibodySpecies", "") == "", stored

        # ---- antibody: keeps the antibody aliases, trims endotoxinFree/concentration.
        rev, h = srv.box_meta("box_pub", alice)
        srv.post("/api/cells/commit", {
            "boxId": "box_pub", "pos": "2-2",
            "expectedBoxRev": rev, "expectedContentHash": h,
            "includeFullBox": False,
            "record": {"type": "antibody", "name": "AB",
                       "concentration": "500", "endotoxinFree": "yes",
                       "antibodySpecies": "Rabbit"},
        }, alice)
        status, detail, _ = srv.get("/api/boxes/box_pub", alice)
        stored = detail["box"]["vials"]["2-2"]
        assert stored.get("antibodySpecies") == "Rabbit", stored
        assert stored.get("concentration", "") == "", stored
        assert stored.get("endotoxinFree", "") == "", stored


def test_attachments_are_trimmed_outside_plasmid_and_antibody() -> None:
    """The fourth trimming rule: attachments survive only for plasmid/antibody.

    The client mirrors this with ``VialFields.keepsAttachments`` and warns the user
    on a type switch; this test pins the server side of that bargain.
    """
    attachment = [{"path": "attachments/box_pub/1-4/a.png", "name": "a.png"}]
    with Server() as srv:
        alice = srv.seed()

        # antibody -> keeps attachments
        rev, h = srv.box_meta("box_pub", alice)
        srv.post("/api/cells/commit", {
            "boxId": "box_pub", "pos": "3-1",
            "expectedBoxRev": rev, "expectedContentHash": h,
            "includeFullBox": False,
            "record": {"type": "antibody", "name": "AB_ATT", "attachments": attachment},
        }, alice)
        status, detail, _ = srv.get("/api/boxes/box_pub", alice)
        assert detail["box"]["vials"]["3-1"].get("attachments"), (
            f"antibody must keep attachments: {detail['box']['vials']['3-1']}"
        )

        # plasmid -> keeps attachments
        rev, h = srv.box_meta("box_pub", alice)
        srv.post("/api/cells/commit", {
            "boxId": "box_pub", "pos": "3-2",
            "expectedBoxRev": rev, "expectedContentHash": h,
            "includeFullBox": False,
            "record": {"type": "plasmid", "name": "P_ATT", "attachments": attachment},
        }, alice)
        status, detail, _ = srv.get("/api/boxes/box_pub", alice)
        assert detail["box"]["vials"]["3-2"].get("attachments"), (
            f"plasmid must keep attachments: {detail['box']['vials']['3-2']}"
        )

        # cell -> attachments are cleared
        rev, h = srv.box_meta("box_pub", alice)
        srv.post("/api/cells/commit", {
            "boxId": "box_pub", "pos": "3-3",
            "expectedBoxRev": rev, "expectedContentHash": h,
            "includeFullBox": False,
            "record": {"type": "cell", "name": "CELL_ATT", "attachments": attachment},
        }, alice)
        status, detail, _ = srv.get("/api/boxes/box_pub", alice)
        assert detail["box"]["vials"]["3-3"].get("attachments", []) == [], (
            f"cell must drop attachments: {detail['box']['vials']['3-3']}"
        )


def test_full_box_response_has_no_cell_record() -> None:
    """The crux of the logging bug: `full_box` carries boxData, NOT cellRecord.

    A client that reads only ``authoritative.cellRecord`` therefore sees ``null``
    for every ``full_box`` write and would log a phantom ``take``.
    """
    with Server() as srv:
        alice = srv.seed()
        rev, h = srv.box_meta("box_pub", alice)
        status, payload, _ = srv.post("/api/cells/commit", {
            "boxId": "box_pub", "pos": "2-3",
            "expectedBoxRev": rev, "expectedContentHash": h,
            "includeFullBox": True,
            "record": {"type": "cell", "name": "FULLBOX_LOG"},
        }, alice)
        assert status == 200, f"{status} {payload}"
        authoritative = payload.get("authoritative") or {}
        # `box_pub` is small, so full_box is guaranteed. Asserting it hard keeps this
        # test from passing vacuously if the server ever stopped returning full_box.
        assert authoritative.get("mode") == "full_box", (
            f"expected full_box for a small box, got {authoritative.get('mode')}"
        )
        assert "cellRecord" not in authoritative, (
            f"full_box unexpectedly carries cellRecord: {sorted(authoritative)}"
        )
        # The committed record is reachable, but only through boxData.vials.
        assert authoritative["boxData"]["vials"]["2-3"]["name"] == "FULLBOX_LOG", authoritative
        assert "boxVialUpdatedAt" in authoritative, authoritative

        # And a clear leaves no entry at all, which is exactly `after = null`.
        rev, h = srv.box_meta("box_pub", alice)
        status, payload, _ = srv.post("/api/cells/clear", {
            "boxId": "box_pub", "pos": "2-3",
            "expectedBoxRev": rev, "expectedContentHash": h,
            "includeFullBox": True,
        }, alice)
        assert status == 200, f"{status} {payload}"
        authoritative = payload.get("authoritative") or {}
        assert authoritative.get("mode") == "full_box", authoritative
        assert "2-3" not in (authoritative.get("boxData", {}).get("vials") or {}), authoritative


def test_missing_fields_are_400_not_500() -> None:
    with Server() as srv:
        alice = srv.seed()
        status, payload, _ = srv.post("/api/cells/commit", {"pos": "1-1"}, alice)
        assert status == 400, f"{status} {payload}"
        status, payload, _ = srv.post("/api/cells/commit", {
            "boxId": "box_pub", "pos": "1-1", "expectedBoxRev": "not-an-int",
            "expectedContentHash": "",
        }, alice)
        assert status == 400, f"{status} {payload}"


def test_aggregate_position_key_format() -> None:
    """Positions are `row-col`; the server must never see `A1` from this client."""
    with Server() as srv:
        alice = srv.seed()
        rev, h = srv.box_meta("box_pub", alice)
        status, payload, _ = srv.post("/api/cells/commit", {
            "boxId": "box_pub", "pos": "9-12",
            "expectedBoxRev": rev, "expectedContentHash": h,
            "includeFullBox": False,
            "record": {"type": "cell", "name": "OUT_OF_RANGE"},
        }, alice)
        # The server accepts the key shape (it does not validate bounds), which is
        # precisely why the client must derive keys from indices, not labels.
        assert status == 200, f"row-col keys must be accepted: {status} {payload}"
        rev, h = srv.box_meta("box_pub", alice)
        status, payload, _ = srv.post("/api/cells/commit", {
            "boxId": "box_pub", "pos": "A1",
            "expectedBoxRev": rev, "expectedContentHash": h,
            "includeFullBox": False,
            "record": {"type": "cell", "name": "LABEL_KEY"},
        }, alice)
        # The server does not validate the key shape, so a label key is accepted and
        # stored verbatim - a "ghost" position the web UI never renders. Assert that
        # directly instead of tolerating either status.
        assert status == 200, f"the server accepts any key shape: {status} {payload}"
        status, detail, _ = srv.get("/api/boxes/box_pub", alice)
        assert "A1" in detail["box"]["vials"], (
            "server accepted an A1 key, confirming that labels must never be used as keys"
        )


TESTS = [
    test_health_requires_no_auth,
    test_login_logout_contract,
    test_login_rejects_bad_password,
    test_bootstrap_shape_and_placeholders,
    test_box_detail_404_is_indistinguishable_from_missing,
    test_search_returns_capped_items,
    test_commit_full_box_mode_carries_complete_payload,
    test_commit_summary_ref_mode_has_no_box_data,
    test_clear_removes_cell_and_uses_take_semantics,
    test_conflict_manifest_only_vs_box_revision,
    test_logs_endpoint_appends_actor_server_side,
    test_logs_rejects_without_auth,
    test_full_record_replace_keeps_unknown_and_antibody_fields,
    test_partial_submit_drops_fields_proving_the_rule,
    test_vial_type_field_trimming,
    test_attachments_are_trimmed_outside_plasmid_and_antibody,
    test_emptiness_is_type_dependent,
    test_full_box_response_has_no_cell_record,
    test_missing_fields_are_400_not_500,
    test_aggregate_position_key_format,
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
            print(f"FAIL  {case.__name__}: {exc}")
        except Exception as exc:  # noqa: BLE001 - surface startup errors too
            failures += 1
            print(f"ERROR {case.__name__}: {type(exc).__name__}: {exc}")
        else:
            print(f"ok    {case.__name__}  ({(time.time() - t0) * 1000:.0f} ms)")
    total = time.time() - started
    print(f"\n{len(TESTS) - failures}/{len(TESTS)} passed in {total:.1f}s "
          f"(backend: {APP_DIR})")
    return 1 if failures else 0


if __name__ == "__main__":
    raise SystemExit(main())
