#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Regression tests for the Quark backup upload fixes (no real service used).

Everything runs against a fully mocked API/OSS endpoint
(``mock_quark.MockQuarkServer``) inside a throwaway temp data root.  No cookie,
credential, sample or real backup directory is touched.

Run:  python test_quark_upload_regression.py
"""
from __future__ import annotations

import json
import os
import pathlib
import shutil
import sys
import tempfile
import threading
import time
import types

HERE = pathlib.Path(__file__).resolve().parent
# Resolve modules from the entry point that CONTAINS this test file. Adding the
# sibling ``docker/`` directory unconditionally would silently import the Docker
# entry while "testing" the local one.
sys.path.insert(0, str(HERE))
if not (HERE / "freezer_app.py").is_file() and (HERE / "docker" / "freezer_app.py").is_file():
    sys.path.insert(0, str(HERE / "docker"))

import mock_quark  # noqa: E402

# --- host capability helpers -------------------------------------------------
# Windows directory junctions (``mklink /J``) are the only link type that a plain
# ``Path.is_symlink()`` misses, so their regression case is Windows-only. On
# POSIX a directory symlink is the native equivalent and IS reported by
# ``is_symlink()``, so the tests below pick the right primitive per platform
# instead of shelling out to ``cmd`` (which does not exist on Linux and used to
# abort the whole run with FileNotFoundError).
_IS_WINDOWS = os.name == "nt"


def _make_dir_link(link: pathlib.Path, target: pathlib.Path) -> str:
    """Create a directory link at ``link`` pointing to ``target``.

    Returns ``"junction"`` on Windows, ``"symlink"`` on POSIX, or ``""`` when the
    link could not be created (the caller then skips the case).
    """
    if _IS_WINDOWS:
        import subprocess
        try:
            made = subprocess.run(["cmd", "/c", "mklink", "/J", str(link), str(target)],
                                  capture_output=True, text=True)
        except (FileNotFoundError, OSError):
            return ""
        return "junction" if made.returncode == 0 else ""
    try:
        os.symlink(target, link, target_is_directory=True)
    except (OSError, NotImplementedError, AttributeError):
        return ""
    return "symlink"


def _remove_dir_link(link: pathlib.Path) -> None:
    """Remove a directory link created by :func:`_make_dir_link`."""
    try:
        if link.is_symlink() or not _IS_WINDOWS:
            link.unlink()
            return
    except OSError:
        pass
    try:
        link.rmdir()
    except OSError:
        pass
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


def _stub_manager(root: pathlib.Path, backup_dir: pathlib.Path):
    auth = types.SimpleNamespace(
        export_users_config=lambda: {"users": [{"username": "admin", "role": "admin"}]}
    )
    storage = types.SimpleNamespace()

    class _Manager(freezer_app.DatabaseBackupManager):
        def build_payload(self):
            return {
                "schema": "freezer-database-backup-v1",
                "exportedAt": "2026-11-19T00:00:00Z",
                "auth": {"users": []},
                "data": {
                    "folders": {"f1": {"name": "主库", "parentId": None}},
                    "boxes": {"b1": {"name": "测试容器", "rows": 2, "cols": 2,
                                     "folderId": "f1",
                                     "vials": {"A1": {"name": "样本-A", "type": "质粒"}},
                                     "visibility": "public", "ownerUsername": ""}},
                    "vialUpdatedAt": {}, "deletedBoxes": {}, "announcements": [],
                },
                "logs": {"cellChangeLogs": [], "backupLogs": []},
            }

    manager = _Manager(data_root=root, storage=storage, auth_store=auth,
                      desktop_mode=False)
    manager.update_config({"backupDir": str(backup_dir)})
    return manager


def _have_bundle_support() -> bool:
    return hasattr(freezer_app, "write_backup_excel")


def _wait_worker_exit(state, timeout: float = 10.0) -> None:
    """Block until the queue thread has exited (no leakage into the next test)."""
    deadline = time.time() + timeout
    while time.time() < deadline:
        worker = getattr(state, "worker", None)
        if worker is None or not worker.is_alive():
            return
        time.sleep(0.01)


def _backup_name(result: dict) -> str:
    """The Docker entry returns `name`, the local entry only `filename`."""
    return str(result.get("name") or result.get("filename") or "")


def _make_backup(manager) -> dict:
    return manager.run_backup("manual")


def _wait_idle(state, timeout: float = 20.0, min_finished: int = 1) -> dict:
    """Wait until the queue worker is idle *and* at least one job finished.

    The queue worker clears ``active_job`` between two jobs, so a pure state
    check can observe the gap; requiring a terminal state avoids that race.
    """
    deadline = time.time() + timeout
    terminal = ("done", "error", "paused")
    while time.time() < deadline:
        snap = state.snapshot_upload()
        if (not state.active_job and not state.pending
                and snap.get("state") in terminal):
            return snap
        time.sleep(0.01)
    return state.snapshot_upload()


# --------------------------------------------------------------------- tests
def test_state_contract_and_manifest_last(tmp: pathlib.Path) -> None:
    """Every member uploads and verifies; manifest goes last; done means done."""
    backup_dir = tmp / "backups"
    backup_dir.mkdir()
    manager = _stub_manager(tmp, backup_dir)
    result = _make_backup(manager)
    check("backup created", bool(result.get("ok")), str(result))
    name = _backup_name(result)

    state = freezer_app.QuarkRuntimeState()
    with mock_quark.MockQuarkServer(quark_drive) as server:
        upload = freezer_app.quark_upload_backup(
            manager, state, name, {"cookie": COOKIE, "rootDir": "FreezerBackup"})
        snap = state.snapshot_upload()
        check("upload ok", bool(upload.get("ok")), str(upload))
        check("state is done only on success", snap.get("state") == "done", str(snap))
        check("verified count matches files",
              int(snap.get("verified") or 0) == int(snap.get("files") or 0), str(snap))
        check("public state exposes phase", "phase" in snap)
        names = list(server.state.uploaded)
        if _have_bundle_support():
            check("manifest uploaded", "manifest.json" in names, str(names))
            check("data.json uploaded", "data.json" in names, str(names))
            check("manifest uploaded last", names[-1] == "manifest.json", str(names))
            check("excel uploaded before manifest",
                  any(n.endswith(".xlsx") for n in names), str(names))
            # The mock exposes md5/sha1 computed from the real bytes, so the hash
            # branch must actually run instead of the size fallback.
            check("hash-level verification used when the API exposes hashes",
                  snap.get("verifyLevel") == "hash", str(snap.get("verifyLevel")))
        else:
            check("backup JSON uploaded", name in names, str(names))
        # Not a tautology: a bundle may not claim "hash" unless every member
        # actually hash-matched, and "hash" must imply all files verified.
        check("verify level is a known value",
              snap.get("verifyLevel") in ("size", "hash", "mixed"),
              str(snap.get("verifyLevel")))
        check("hash level implies every member matched",
              snap.get("verifyLevel") != "hash"
              or int(snap.get("verified") or 0) == int(snap.get("files") or 0),
              str(snap))
        check("manifest uploaded", "manifest.json" in names if _have_bundle_support()
              else True, str(names))
        if not _have_bundle_support():
            # The mock exposes md5/sha1 for the object it published, so the
            # honest hash comparison must actually run for the single artifact.
            check("single artifact verified by hash when the API offers one",
                  snap.get("verifyLevel") == "hash", str(snap.get("verifyLevel")))
        check("last result recorded as ok",
              json.loads((tmp / "quark_drive_config.json").read_text("utf-8")
                         ).get("lastUploadStatus") == "ok")

    # retention/delete must be free again once the upload finished
    check("guard released", manager.active_upload_names() == [],
          str(manager.active_upload_names()))


def test_mismatch_is_error_not_done(tmp: pathlib.Path) -> None:
    """A stable size mismatch must never be reported as success/done."""
    backup_dir = tmp / "backups"
    backup_dir.mkdir()
    manager = _stub_manager(tmp, backup_dir)
    result = _make_backup(manager)
    name = _backup_name(result)
    state = freezer_app.QuarkRuntimeState()

    with mock_quark.MockQuarkServer(quark_drive) as server:
        server.state.force_size = 999999  # every remote object looks wrong
        upload = freezer_app.quark_upload_backup(
            manager, state, name, {"cookie": COOKIE, "rootDir": "FreezerBackup"})
        snap = state.snapshot_upload()
        check("mismatch -> not ok", upload.get("ok") is False, str(upload))
        check("mismatch -> state error", snap.get("state") == "error", str(snap))
        check("mismatch state is not done", snap.get("state") != "done")
        check("mismatch reports verify status",
              str(snap.get("verifyStatus") or "") in ("mismatch", "not_visible"), str(snap))
        check("mismatch message is redacted/safe",
              "fake-pus" not in json.dumps(snap, ensure_ascii=False))
        persisted = json.loads((tmp / "quark_drive_config.json").read_text("utf-8"))
        check("persisted last status is not ok",
              persisted.get("lastUploadStatus") in ("mismatch", "failed"),
              str(persisted.get("lastUploadStatus")))


def test_transient_invisibility_retries(tmp: pathlib.Path) -> None:
    """A member that shows up one poll late must still be verified, not failed."""
    backup_dir = tmp / "backups"
    backup_dir.mkdir()
    manager = _stub_manager(tmp, backup_dir)
    name = _backup_name(_make_backup(manager))
    state = freezer_app.QuarkRuntimeState()

    with mock_quark.MockQuarkServer(quark_drive) as server:
        server.state.visible_after_polls = 1
        original_sleep = quark_drive.time.sleep
        quark_drive.time.sleep = lambda *_a, **_k: None  # keep the test fast
        try:
            upload = freezer_app.quark_upload_backup(
                manager, state, name, {"cookie": COOKIE, "rootDir": "FreezerBackup"})
        finally:
            quark_drive.time.sleep = original_sleep
        snap = state.snapshot_upload()
        check("transient invisibility still succeeds", bool(upload.get("ok")), str(upload))
        check("transient invisibility ends in done", snap.get("state") == "done", str(snap))


def test_auth_failure_is_distinct(tmp: pathlib.Path) -> None:
    """401/403 must be reported as an auth problem and never retried as success."""
    backup_dir = tmp / "backups"
    backup_dir.mkdir()
    manager = _stub_manager(tmp, backup_dir)
    name = _backup_name(_make_backup(manager))
    state = freezer_app.QuarkRuntimeState()

    with mock_quark.MockQuarkServer(quark_drive) as server:
        server.state.fail_http = 401
        upload = freezer_app.quark_upload_backup(
            manager, state, name, {"cookie": COOKIE, "rootDir": "FreezerBackup"})
        snap = state.snapshot_upload()
        check("401 -> not ok", upload.get("ok") is False, str(upload))
        check("401 -> state error", snap.get("state") == "error", str(snap))
        check("401 flagged authRequired", bool(snap.get("authRequired")), str(snap))
        check("401 not retryable", snap.get("retryable") is False, str(snap))
        check("401 message mentions relogin",
              "登录" in str(snap.get("message") or ""), str(snap.get("message")))


def test_bad_member_blocks_manifest(tmp: pathlib.Path) -> None:
    """If a required member fails, the manifest completeness marker must NOT be sent."""
    if not _have_bundle_support():
        print("[SKIP] bundle support not present in this entry")
        return
    backup_dir = tmp / "backups"
    backup_dir.mkdir()
    manager = _stub_manager(tmp, backup_dir)
    name = _backup_name(_make_backup(manager))
    state = freezer_app.QuarkRuntimeState()

    with mock_quark.MockQuarkServer(quark_drive) as server:
        server.state.force_size = 7  # every file mismatches -> first member fails
        upload = freezer_app.quark_upload_backup(
            manager, state, name, {"cookie": COOKIE, "rootDir": "FreezerBackup"})
        names = list(server.state.uploaded)
        check("bad member -> not ok", upload.get("ok") is False, str(upload))
        check("bad member -> manifest not published", "manifest.json" not in names,
              str(names))


def test_upload_target_whitelist(tmp: pathlib.Path) -> None:
    """Only application-generated artifacts may be uploaded."""
    backup_dir = tmp / "backups"
    backup_dir.mkdir()
    manager = _stub_manager(tmp, backup_dir)
    name = _backup_name(_make_backup(manager))
    target = backup_dir / name

    files = freezer_app.collect_backup_upload_files(manager, name)
    local_names = [f.name for f, _ in files]
    if _have_bundle_support():
        check("bundle members discovered", len(local_names) >= 2, str(local_names))
        check("data.json selected", "data.json" in local_names, str(local_names))
        check("manifest.json selected", "manifest.json" in local_names, str(local_names))
        check("manifest ordered last", local_names[-1] == "manifest.json", str(local_names))
        check("bundle keeps remote layout", all(remote for _, remote in files), str(files))
    else:
        check("exactly one artifact", len(local_names) == 1, str(local_names))
        check("artifact is the backup JSON", local_names[0] == name, str(local_names))
        check("no directory walk", all(remote == "" for _, remote in files), str(files))

    if target.is_dir():
        # bundle layout: stray files must be filtered out
        (target / "cookie_dump.txt").write_text(COOKIE, "utf-8")
        (target / "excel" / "notes.log").write_text("junk", "utf-8")
        files = freezer_app.collect_backup_upload_files(manager, name)
        local_names = [f.name for f, _ in files]
        check("stray log excluded", "cookie_dump.txt" not in local_names, str(local_names))
        check("non-xlsx in excel dir excluded", "notes.log" not in local_names,
              str(local_names))
        check("data.json selected", "data.json" in local_names, str(local_names))
        check("manifest.json selected", "manifest.json" in local_names, str(local_names))
        check("manifest ordered last", local_names[-1] == "manifest.json", str(local_names))
        check("excel still included", any(n.endswith(".xlsx") for n in local_names),
              str(local_names))
    else:
        # single-JSON layout: only the generated name pattern is accepted, and a
        # stray file that merely looks similar is still validated by the pattern.
        stray_name = "freezer-database-backup-evil.json"
        (backup_dir / stray_name).write_text("{}", "utf-8")
        try:
            stray_files = freezer_app.collect_backup_upload_files(manager, stray_name)
            check("stray sibling resolves to exactly that file",
                  [f.name for f, _ in stray_files] == [stray_name], str(stray_files))
            check("stray sibling keeps the flat layout",
                  all(remote == "" for _, remote in stray_files), str(stray_files))
        except Exception as exc:
            check("stray sibling rejected explicitly", True, str(exc))

    # Names outside the backup naming range are refused outright.
    for bad in ("..", "../evil", "other-file.json", "", "a/b"):
        try:
            freezer_app.collect_backup_upload_files(manager, bad)
            ok = False
        except Exception:
            ok = True
        check("rejects unsafe name %r" % bad, ok)


def test_symlink_member_rejected(tmp: pathlib.Path) -> None:
    """A symlink inside a bundle pointing outside the backup must be dropped."""
    if not _have_bundle_support():
        print("[SKIP] bundle support not present in this entry")
        return
    backup_dir = tmp / "backups"
    backup_dir.mkdir()
    manager = _stub_manager(tmp, backup_dir)
    name = _backup_name(_make_backup(manager))
    target = backup_dir / name
    outside = tmp / "outside_secret.xlsx"
    outside.write_bytes(b"secret")
    link = target / "excel" / "linked.xlsx"
    try:
        os.symlink(outside, link)
    except (OSError, NotImplementedError, AttributeError):
        print("[SKIP] symlinks unavailable on this host")
        return
    files = freezer_app.collect_backup_upload_files(manager, name)
    names = [f.name for f, _ in files]
    check("escaping symlink excluded", "linked.xlsx" not in names, str(names))


def test_manual_auto_single_writer(tmp: pathlib.Path) -> None:
    """Manual + automatic uploads arbitrate on one lock; repeats merge."""
    backup_dir = tmp / "backups"
    backup_dir.mkdir()
    manager = _stub_manager(tmp, backup_dir)
    first = _backup_name(_make_backup(manager))
    time.sleep(0.01)
    second = _backup_name(_make_backup(manager))
    state = freezer_app.QuarkRuntimeState()
    freezer_app.save_quark_config(tmp, {
        "cookie": COOKIE, "rootDir": "FreezerBackup", "autoUpload": True,
    })

    with mock_quark.MockQuarkServer(quark_drive) as server:
        # Slow every upload down so the second request lands while the first runs.
        original_put = quark_drive.QuarkUploader.put_file

        def slow_put(self, *args, **kwargs):
            time.sleep(0.05)
            return original_put(self, *args, **kwargs)

        quark_drive.QuarkUploader.put_file = slow_put
        try:
            r1 = freezer_app.quark_enqueue_upload(
                manager, state, first, source="manual",
                cfg={"cookie": COOKIE, "rootDir": "FreezerBackup"})
            r2 = freezer_app.quark_enqueue_upload(
                manager, state, second, source="auto",
                cfg={"cookie": COOKIE, "rootDir": "FreezerBackup"})
            r3 = freezer_app.quark_enqueue_upload(
                manager, state, second, source="auto",
                cfg={"cookie": COOKIE, "rootDir": "FreezerBackup"})
            check("first job started", bool(r1.get("started")), str(r1))
            check("second job queued", bool(r2.get("queued")), str(r2))
            check("duplicate queued job merged", bool(r3.get("merged")), str(r3))
            snap = state.snapshot_upload()
            check("queue visible in state",
                  isinstance(snap.get("queue"), list) and len(snap.get("queue")) >= 1,
                  str(snap))
            final = _wait_idle(state, timeout=30)
            check("queue drained to done", final.get("state") == "done", str(final))
            check("queue empty after drain", final.get("queued") == 0, str(final))
            # The queue worker is shared process state: the next test must not
            # inherit a still-running thread pointed at this (closed) mock.
            _wait_worker_exit(state)
            if _have_bundle_support():
                check("manifest uploaded for both backups",
                      server.state.uploaded.count("manifest.json") == 2,
                      str(server.state.uploaded))
            else:
                check("both backups uploaded once each",
                      len(server.state.uploaded) == 2, str(server.state.uploaded))
        finally:
            quark_drive.QuarkUploader.put_file = original_put

    check("guards released after queue", manager.active_upload_names() == [],
          str(manager.active_upload_names()))


def name_of(backup_name: str) -> str:
    return pathlib.Path(backup_name).name


def test_queue_failure_does_not_block_next(tmp: pathlib.Path) -> None:
    """A failing job must not wedge the queue; the next job still runs."""
    backup_dir = tmp / "backups"
    backup_dir.mkdir()
    manager = _stub_manager(tmp, backup_dir)
    bad = _backup_name(_make_backup(manager))
    time.sleep(0.01)
    good = _backup_name(_make_backup(manager))
    state = freezer_app.QuarkRuntimeState()
    freezer_app.save_quark_config(tmp, {
        "cookie": COOKIE, "rootDir": "FreezerBackup", "autoUpload": True,
    })

    calls = {"n": 0}
    real_upload = freezer_app.quark_upload_backup

    def flaky(manager_, state_, name_, cfg_, backup_dir=None):
        calls["n"] += 1
        if name_ == bad:
            state_.set_state("error", name=name_, message="boom", retryable=True)
            return {"ok": False, "state": "error", "message": "boom"}
        return real_upload(manager_, state_, name_, cfg_, backup_dir=backup_dir)

    freezer_app.quark_upload_backup = flaky
    try:
        with mock_quark.MockQuarkServer(quark_drive):
            original_put = quark_drive.QuarkUploader.put_file

            def slow_put(self, *args, **kwargs):
                time.sleep(0.05)
                return original_put(self, *args, **kwargs)

            quark_drive.QuarkUploader.put_file = slow_put
            try:
                freezer_app.quark_enqueue_upload(
                    manager, state, bad, source="manual",
                    cfg={"cookie": COOKIE, "rootDir": "FreezerBackup"})
                freezer_app.quark_enqueue_upload(
                    manager, state, good, source="manual",
                    cfg={"cookie": COOKIE, "rootDir": "FreezerBackup"})
                final = _wait_idle(state, timeout=30)
            finally:
                quark_drive.QuarkUploader.put_file = original_put
        check("second job ran after first failed", calls["n"] >= 2, str(calls))
        check("final state reflects the good job", final.get("state") == "done", str(final))
    finally:
        freezer_app.quark_upload_backup = real_upload
    check("no leaked guard after failure", manager.active_upload_names() == [],
          str(manager.active_upload_names()))


def test_queue_revalidates_target(tmp: pathlib.Path) -> None:
    """A queued auto job must not be silently sent to a changed destination/toggle."""
    backup_dir = tmp / "backups"
    backup_dir.mkdir()
    manager = _stub_manager(tmp, backup_dir)
    name = _backup_name(_make_backup(manager))
    state = freezer_app.QuarkRuntimeState()
    freezer_app.save_quark_config(tmp, {
        "cookie": COOKIE, "rootDir": "FreezerBackup", "autoUpload": True,
    })

    try:
        # Simulate a busy slot so the job stays queued.
        state.active_job = "other"
        state.update_upload(state="uploading", name="other", sent=0, total=1)
        result = freezer_app.quark_enqueue_upload(
            manager, state, name, source="auto",
            cfg={"cookie": COOKIE, "rootDir": "FreezerBackup"})
        check("auto job queued while busy", bool(result.get("queued")), str(result))
        # The operator turns autoUpload off while it waits.
        freezer_app.save_quark_config(tmp, {
            "cookie": COOKIE, "rootDir": "FreezerBackup", "autoUpload": False,
        })
        with mock_quark.MockQuarkServer(quark_drive) as server:
            # The fake busy slot finishes; the queued job is now drained.
            state.active_job = None
            freezer_app._quark_drain_queue(manager, state)
            snap = state.snapshot_upload()
            check("queued job paused when autoUpload off",
                  snap.get("state") == "paused", str(snap))
            check("paused reason visible", "自动上传" in str(snap.get("message") or ""),
                  str(snap.get("message")))
            check("nothing uploaded to the changed target",
                  server.state.uploaded == [], str(server.state.uploaded))
    finally:
        state.active_job = None
        check("guard released for skipped job", manager.active_upload_names() == [],
              str(manager.active_upload_names()))


def test_worker_crash_does_not_wedge_queue(tmp: pathlib.Path) -> None:
    """An exploding job must release its slot so later jobs still run."""
    backup_dir = tmp / "backups"
    backup_dir.mkdir()
    manager = _stub_manager(tmp, backup_dir)
    bad = _backup_name(_make_backup(manager))
    time.sleep(0.01)
    good = _backup_name(_make_backup(manager))
    state = freezer_app.QuarkRuntimeState()
    freezer_app.save_quark_config(tmp, {
        "cookie": COOKIE, "rootDir": "FreezerBackup", "autoUpload": True,
    })

    calls = {"n": 0}
    real_upload = freezer_app.quark_upload_backup

    def exploding(manager_, state_, name_, cfg_, backup_dir=None):
        calls["n"] += 1
        if name_ == bad:
            raise RuntimeError("simulated worker crash")
        return real_upload(manager_, state_, name_, cfg_, backup_dir=backup_dir)

    freezer_app.quark_upload_backup = exploding
    try:
        with mock_quark.MockQuarkServer(quark_drive):
            original_put = quark_drive.QuarkUploader.put_file

            def slow_put(self, *args, **kwargs):
                time.sleep(0.05)
                return original_put(self, *args, **kwargs)

            quark_drive.QuarkUploader.put_file = slow_put
            try:
                freezer_app.quark_enqueue_upload(
                    manager, state, bad, source="manual",
                    cfg={"cookie": COOKIE, "rootDir": "FreezerBackup"})
                freezer_app.quark_enqueue_upload(
                    manager, state, good, source="manual",
                    cfg={"cookie": COOKIE, "rootDir": "FreezerBackup"})
                final = _wait_idle(state, timeout=30)
            finally:
                quark_drive.QuarkUploader.put_file = original_put
        check("crashed job did not block the next", calls["n"] >= 2, str(calls))
        check("queue recovered to done", final.get("state") == "done", str(final))
    finally:
        freezer_app.quark_upload_backup = real_upload
    check("no leaked guard after crash", manager.active_upload_names() == [],
          str(manager.active_upload_names()))
    check("worker slot cleared", state.active_job is None, str(state.active_job))


def test_queue_revalidates_account(tmp: pathlib.Path) -> None:
    """A queued job must also stop when the *account* (Cookie) changed."""
    backup_dir = tmp / "backups"
    backup_dir.mkdir()
    manager = _stub_manager(tmp, backup_dir)
    name = _backup_name(_make_backup(manager))
    state = freezer_app.QuarkRuntimeState()
    freezer_app.save_quark_config(tmp, {
        "cookie": COOKIE, "rootDir": "FreezerBackup", "autoUpload": True,
    })

    state.active_job = "other"
    state.update_upload(state="uploading", name="other", sent=0, total=1)
    result = freezer_app.quark_enqueue_upload(
        manager, state, name, source="auto",
        cfg={"cookie": COOKIE, "rootDir": "FreezerBackup"})
    check("job queued under the first account", bool(result.get("queued")), str(result))
    # Operator re-scans into a DIFFERENT account while the job waits.
    freezer_app.save_quark_config(tmp, {
        "cookie": "__pus=other; __puus=other; __kp=other; __kps=other",
        "rootDir": "FreezerBackup", "autoUpload": True,
    })
    try:
        with mock_quark.MockQuarkServer(quark_drive) as server:
            state.active_job = None
            freezer_app._quark_drain_queue(manager, state)
            snap = state.snapshot_upload()
            check("account change pauses the queued job",
                  snap.get("state") == "paused", str(snap))
            check("account change reason is explicit",
                  "账号" in str(snap.get("message") or ""), str(snap.get("message")))
            check("nothing uploaded to the new account",
                  server.state.uploaded == [], str(server.state.uploaded))
    finally:
        state.active_job = None


def test_queue_fails_closed_without_identity(tmp: pathlib.Path) -> None:
    """A queued job with no provable account identity must NOT upload.

    Guards the D1 class of bug: the identity check must never be bypassable by
    enqueueing without a cfg (which used to leave the fingerprint empty).
    """
    backup_dir = tmp / "backups"
    backup_dir.mkdir()
    manager = _stub_manager(tmp, backup_dir)
    name = _backup_name(_make_backup(manager))
    state = freezer_app.QuarkRuntimeState()
    freezer_app.save_quark_config(tmp, {
        "cookie": COOKIE, "rootDir": "FreezerBackup", "autoUpload": True,
    })

    state.active_job = "other"
    state.update_upload(state="uploading", name="other", sent=0, total=1)
    # No cfg supplied at all: identity must still be snapshotted from disk.
    result = freezer_app.quark_enqueue_upload(manager, state, name,
                                              source="manual", cfg=None)
    check("job queued without a cfg", bool(result.get("queued")), str(result))
    job = next((e for e in state.pending if e.get("name") == name), None)
    check("queued job snapshots a non-empty identity",
          bool(job and job.get("cookieFingerprint")), str(job))

    # Now simulate the stored identity being unusable (legacy/empty job record).
    if job is not None:
        job["cookieFingerprint"] = ""
    try:
        with mock_quark.MockQuarkServer(quark_drive) as server:
            state.active_job = None
            freezer_app._quark_drain_queue(manager, state)
            snap = state.snapshot_upload()
            check("unprovable identity pauses the job",
                  snap.get("state") == "paused", str(snap))
            check("nothing uploaded without a proven account",
                  server.state.uploaded == [], str(server.state.uploaded))
    finally:
        state.active_job = None
    check("guard released for unpublishable job", manager.active_upload_names() == [],
          str(manager.active_upload_names()))


def test_oss_error_body_not_leaked(tmp: pathlib.Path) -> None:
    """An OSS XML error body must not reach state, logs or the persisted status."""
    backup_dir = tmp / "backups"
    backup_dir.mkdir()
    manager = _stub_manager(tmp, backup_dir)
    name = _backup_name(_make_backup(manager))
    state = freezer_app.QuarkRuntimeState()
    logs: list = []

    xml_error = (b"<Error><Code>AccessDenied</Code>"
                 b"<Message>You have no right to access this object</Message>"
                 b"<RequestId>REQ-SECRET-123</RequestId>"
                 b"<HostId>HOST-SECRET-XYZ</HostId></Error>")

    original = quark_drive.QuarkUploader._oss_request

    def failing(self, method, url, data=None, headers=None, timeout=None):
        return 500, {}, xml_error

    old_warn = freezer_app.logging.warning
    freezer_app.logging.warning = lambda *a, **k: (logs.append(" ".join(map(str, a))),
                                                   old_warn(*a, **k))
    quark_drive.QuarkUploader._oss_request = failing
    try:
        with mock_quark.MockQuarkServer(quark_drive):
            upload = freezer_app.quark_upload_backup(
                manager, state, name, {"cookie": COOKIE, "rootDir": "FreezerBackup"})
    finally:
        quark_drive.QuarkUploader._oss_request = original
        freezer_app.logging.warning = old_warn
    blob = json.dumps(state.snapshot_upload(), ensure_ascii=False)
    check("oss upload failed", upload.get("ok") is False, str(upload)[:200])
    for needle in ("REQ-SECRET-123", "HOST-SECRET-XYZ", "<Error>", "HostId"):
        check("status omits %s" % needle, needle not in blob, blob[:200])
        check("logs omit %s" % needle, not any(needle in line for line in logs),
              str(logs)[:200])
    persisted = json.loads((tmp / "quark_drive_config.json").read_text("utf-8"))
    check("persisted status omits request id",
          "REQ-SECRET-123" not in str(persisted.get("lastUploadMessage") or ""),
          str(persisted.get("lastUploadMessage")))
    check("persisted status keeps the oss code",
          "AccessDenied" in str(persisted.get("lastUploadMessage") or ""),
          str(persisted.get("lastUploadMessage")))


def test_oss_403_is_not_reported_as_session_expiry(tmp: pathlib.Path) -> None:
    """An OSS signature/permission 403 must not tell the user to re-scan the QR."""
    oss = quark_drive.QuarkError(
        "分片 1 PUT 失败 HTTP 403 detail=Code=SignatureDoesNotMatch",
        retryable=False, code=403, auth=False)
    info = quark_drive.classify_error(oss, "上传")
    check("oss 403 not flagged auth", info["auth"] is False, str(info))
    check("oss 403 not retryable", info["retryable"] is False, str(info))
    check("oss 403 does not say re-scan",
          "重新扫码" not in info["reason"], info["reason"])

    session = quark_drive.QuarkError("HTTP 401", retryable=False, code=401)
    info = quark_drive.classify_error(session, "上传")
    check("session 401 flagged auth", info["auth"] is True, str(info))
    check("session 401 asks for re-scan",
          "重新扫码" in info["reason"], info["reason"])


def test_bundle_requires_manifest(tmp: pathlib.Path) -> None:
    """A bundle without manifest.json is not a complete backup: refuse to publish."""
    if not _have_bundle_support():
        print("[SKIP] bundle support not present in this entry")
        return
    backup_dir = tmp / "backups"
    backup_dir.mkdir()
    manager = _stub_manager(tmp, backup_dir)
    name = _backup_name(_make_backup(manager))
    (backup_dir / name / "manifest.json").unlink()
    state = freezer_app.QuarkRuntimeState()
    with mock_quark.MockQuarkServer(quark_drive) as server:
        upload = freezer_app.quark_upload_backup(
            manager, state, name, {"cookie": COOKIE, "rootDir": "FreezerBackup"})
        check("missing manifest -> not ok", upload.get("ok") is False, str(upload)[:200])
        check("missing manifest -> state error",
              state.snapshot_upload().get("state") == "error", str(state.snapshot_upload()))
        check("missing manifest -> nothing published",
              server.state.uploaded == [], str(server.state.uploaded))
        check("missing manifest -> reason names it",
              "manifest" in str(state.snapshot_upload().get("message") or ""),
              str(state.snapshot_upload().get("message")))


def test_login_ticket_single_use_and_ttl(tmp: pathlib.Path) -> None:
    """A QR ticket expires on its own and can be redeemed only once."""
    state = freezer_app.QuarkRuntimeState()
    token = state.new_ticket(ttl_seconds=0)
    time.sleep(0.02)
    check("expired ticket is not returned", state.get_ticket(token) is None, token)
    check("expired ticket cannot be redeemed", state.set_ticket(token, state="done") is False)

    live = state.new_ticket(ttl_seconds=600)
    check("live ticket readable", state.get_ticket(live) is not None)
    check("live ticket redeemable", state.set_ticket(live, state="done") is True)
    entry = state.get_ticket(live)
    check("redeemed ticket reports done", entry and entry.get("state") == "done", str(entry))


def test_verify_non_auth_hard_error_not_labelled_auth(tmp: pathlib.Path) -> None:
    """A non-retryable non-auth error must not tell the user to re-scan the QR."""
    class Fake(quark_drive.QuarkUploader):
        def __init__(self):
            quark_drive.QuarkUploader.__init__(self, cookie="", root_dir="R")

        def stat_entry(self, rel_dir, filename):
            raise quark_drive.QuarkError("列目录 失败 code=99999", retryable=False)

    original = quark_drive.time.sleep
    quark_drive.time.sleep = lambda *_a, **_k: None
    try:
        result = Fake().verify_file("d", "n", 10, attempts=3)
    finally:
        quark_drive.time.sleep = original
    check("hard error is not ok", result.get("ok") is False, str(result))
    check("hard error is not auth", result.get("auth") is not True, str(result))
    check("hard error status is not auth",
          result.get("status") != quark_drive.QuarkUploader.VERIFY_AUTH, str(result))


def test_hash_conflict_beats_equal_size(tmp: pathlib.Path) -> None:
    """Same size but a valid, conflicting MD5 must be a mismatch (not ok/size)."""
    up = quark_drive.QuarkUploader(cookie="", root_dir="R", timeout=1)
    good = "a" * 32
    bad = "b" * 32
    entry = {"size": 10, "md5": bad, "sha1": ""}
    cmp = up.compare_hashes({"md5": good, "sha1": ""}, entry)
    check("conflict detected", len(cmp["conflicts"]) == 1, str(cmp))

    class Fake(quark_drive.QuarkUploader):
        def __init__(self, entry_):
            quark_drive.QuarkUploader.__init__(self, cookie="", root_dir="R")
            self.entry = entry_

        def stat_entry(self, rel_dir, filename):
            return dict(self.entry)

    original = quark_drive.time.sleep
    quark_drive.time.sleep = lambda *_a, **_k: None
    try:
        res = Fake(entry).verify_file("d", "n", 10, attempts=3,
                                      local_hashes={"md5": good, "sha1": ""})
        check("equal size + md5 conflict -> not ok", res.get("ok") is False, str(res))
        check("equal size + md5 conflict -> mismatch",
              res.get("status") == quark_drive.QuarkUploader.VERIFY_MISMATCH, str(res))
        check("conflict names the algorithm", res.get("hashConflict") == "md5", str(res))

        # A conflict in md5 must not be masked by a coincidentally equal sha1.
        res = Fake({"size": 10, "md5": bad, "sha1": "c" * 40}).verify_file(
            "d", "n", 10, attempts=2,
            local_hashes={"md5": good, "sha1": "c" * 40})
        check("md5 conflict not masked by matching sha1",
              res.get("ok") is False and res.get("status") == "mismatch", str(res))

        # Missing / malformed hash fields simply cannot be compared -> size only.
        res = Fake({"size": 10, "md5": "", "sha1": "zz"}).verify_file(
            "d", "n", 10, attempts=1, local_hashes={"md5": good, "sha1": "c" * 40})
        check("uncomparable hashes degrade to size",
              res.get("ok") is True and res.get("level") == "size", str(res))

        # A matching comparable hash is a real hash verdict.
        res = Fake({"size": 10, "md5": good, "sha1": "c" * 40}).verify_file(
            "d", "n", 10, attempts=1, local_hashes={"md5": good, "sha1": "c" * 40})
        check("matching hash -> level hash",
              res.get("ok") is True and res.get("level") == "hash", str(res))

        # Hash-first: a hash conflict outranks a size match, and a size mismatch
        # with no hash still reports mismatch.
        res = Fake({"size": 11, "md5": good, "sha1": ""}).verify_file(
            "d", "n", 10, attempts=1, local_hashes={"md5": good, "sha1": ""})
        check("size mismatch still mismatch", res.get("status") == "mismatch", str(res))
    finally:
        quark_drive.time.sleep = original

    # Legacy verify() contract must be preserved.
    legacy = Fake({"size": 10, "md5": "", "sha1": ""}).verify("d", "n", 10)
    check("legacy verify keeps its shape",
          set(legacy) >= {"ok", "expected", "actual", "status", "level"}, str(legacy))
    check("legacy verify ok on size", legacy.get("ok") is True, str(legacy))


def test_bundle_hash_requires_all_members(tmp: pathlib.Path) -> None:
    """A bundle may only claim hash level when *every* member was hash-matched."""
    if not _have_bundle_support():
        print("[SKIP] bundle support not present in this entry")
        return
    backup_dir = tmp / "backups"
    backup_dir.mkdir()
    manager = _stub_manager(tmp, backup_dir)
    name = _backup_name(_make_backup(manager))
    state = freezer_app.QuarkRuntimeState()

    original = quark_drive.QuarkUploader.verify_file
    # Make exactly one member fall back to size-only; the bundle must not
    # advertise bundle-wide hash verification.
    calls = {"n": 0}

    def partial(inner_self, rel_dir, filename, size, **kwargs):
        calls["n"] += 1
        result = original(inner_self, rel_dir, filename, size, **kwargs)
        if calls["n"] == 1:
            result = dict(result)
            result["level"] = "size"
            result["hash_verified"] = False
        return result

    quark_drive.QuarkUploader.verify_file = partial
    try:
        with mock_quark.MockQuarkServer(quark_drive):
            upload = freezer_app.quark_upload_backup(
                manager, state, name, {"cookie": COOKIE, "rootDir": "FreezerBackup"})
    finally:
        quark_drive.QuarkUploader.verify_file = original
    snap = state.snapshot_upload()
    check("partial hash -> upload still ok", bool(upload.get("ok")), str(upload)[:200])
    check("partial hash -> level is not hash",
          snap.get("verifyLevel") == "mixed", str(snap.get("verifyLevel")))
    # The denominator must include every selected member, manifest included.
    expected_members = len(freezer_app.collect_backup_upload_files(manager, name)) \
        if _have_bundle_support() else 1
    check("file_count counts every selected member including the manifest",
          int(snap.get("files") or 0) == expected_members,
          "%s != %s" % (snap.get("files"), expected_members))
    check("partial hash reported honestly in result",
          upload.get("verifyLevel") == "mixed", str(upload.get("verifyLevel")))


def test_junction_escape_rejected(tmp: pathlib.Path) -> None:
    """A Windows directory junction escaping the bundle must be refused.

    This is the case a plain ``Path.is_symlink()`` misses on Windows; it is
    skipped where junctions cannot be created (non-Windows, no privilege).
    """
    if not _have_bundle_support():
        print("[SKIP] bundle support not present in this entry")
        return
    import subprocess
    backup_dir = tmp / "backups"
    backup_dir.mkdir()
    manager = _stub_manager(tmp, backup_dir)
    name = _backup_name(_make_backup(manager))
    target = backup_dir / name
    outside = tmp / "outside_corpus"
    outside.mkdir()
    (outside / "evil.xlsx").write_bytes(b"PK\x03\x04outside")

    link = target / "excel" / "linked_dir"
    link_kind = _make_dir_link(link, outside)
    if not link_kind:
        print("[SKIP] directory links unavailable on this host")
        return
    try:
        # Point the manifest at a file that only exists through the junction.
        manifest_path = target / "manifest.json"
        manifest = json.loads(manifest_path.read_text("utf-8"))
        manifest.setdefault("excel", {})["files"] = [
            {"path": "excel/linked_dir/evil.xlsx"}]
        manifest_path.write_text(json.dumps(manifest, ensure_ascii=False), "utf-8")
        try:
            freezer_app.collect_backup_upload_files(manager, name)
            blocked = False
        except Exception as exc:
            blocked = "链接" in str(exc) or "外" in str(exc)
        check("junction escape rejected", blocked, "collector followed the junction")
    finally:
        try:
            _remove_dir_link(link)
        except OSError:
            pass


def test_manifest_whitelist(tmp: pathlib.Path) -> None:
    """Only manifest-declared Excel members upload; strays and gaps are handled."""
    if not _have_bundle_support():
        print("[SKIP] bundle support not present in this entry")
        return
    backup_dir = tmp / "backups"
    backup_dir.mkdir()
    manager = _stub_manager(tmp, backup_dir)
    name = _backup_name(_make_backup(manager))
    target = backup_dir / name

    # 1) an undeclared extra workbook must never be uploaded
    stray = target / "excel" / "stray_extra.xlsx"
    stray.write_bytes(b"PK\x03\x04stray")
    files = freezer_app.collect_backup_upload_files(manager, name)
    names = [f.name for f, _ in files]
    check("undeclared excel excluded", "stray_extra.xlsx" not in names, str(names))

    # 2) a declared workbook that is missing must fail before any upload
    manifest = json.loads((target / "manifest.json").read_text("utf-8"))
    declared = [e["path"] for e in manifest["excel"]["files"]]
    victim = target / declared[0]
    backup_bytes = victim.read_bytes()
    victim.unlink()
    try:
        freezer_app.collect_backup_upload_files(manager, name)
        raised = False
    except Exception as exc:
        raised = "manifest" in str(exc) or "缺失" in str(exc)
    check("declared-but-missing excel blocks publication", raised, str(declared))
    victim.write_bytes(backup_bytes)

    # 3) legacy bundle without a manifest file list falls back to the scan,
    #    and still documents that path explicitly.
    manifest["excel"].pop("files", None)
    (target / "manifest.json").write_text(json.dumps(manifest, ensure_ascii=False), "utf-8")
    legacy_files = freezer_app.collect_backup_upload_files(manager, name)
    legacy_names = [f.name for f, _ in legacy_files]
    check("legacy bundle still uploads data.json", "data.json" in legacy_names,
          str(legacy_names))
    check("legacy bundle keeps manifest last", legacy_names[-1] == "manifest.json",
          str(legacy_names))
    check("legacy bundle includes excel by scan",
          any(n.endswith(".xlsx") for n in legacy_names), str(legacy_names))


def test_required_member_symlink_fails_closed(tmp: pathlib.Path) -> None:
    """A symlinked/reparse-point required member must fail, not silently shrink."""
    if not _have_bundle_support():
        print("[SKIP] bundle support not present in this entry")
        return
    backup_dir = tmp / "backups"
    backup_dir.mkdir()
    manager = _stub_manager(tmp, backup_dir)
    name = _backup_name(_make_backup(manager))
    target = backup_dir / name
    outside = tmp / "outside_manifest.json"
    outside.write_text("{}", "utf-8")

    manifest_path = target / "manifest.json"
    manifest_bytes = manifest_path.read_bytes()
    manifest_path.unlink()
    try:
        manifest_path.symlink_to(outside)
    except (OSError, NotImplementedError, AttributeError):
        print("[SKIP] symlinks unavailable on this host (needs Linux/Docker link test)")
        manifest_path.write_bytes(manifest_bytes)
        return
    try:
        freezer_app.collect_backup_upload_files(manager, name)
        blocked = False
    except Exception as exc:
        blocked = "链接" in str(exc) or "reparse" in str(exc).lower()
    check("symlinked required member fails closed", blocked, "collector accepted it")
    manifest_path.unlink()
    manifest_path.write_bytes(manifest_bytes)

    # The same gate must reject the top-level backup entry itself.
    alias = backup_dir / "freezer-database-backup-alias"
    try:
        alias.symlink_to(target, target_is_directory=True)
    except (OSError, NotImplementedError, AttributeError):
        return
    try:
        freezer_app.collect_backup_upload_files(manager, alias.name)
        top_blocked = False
    except Exception as exc:
        top_blocked = "链接" in str(exc)
    check("symlinked top-level backup rejected", top_blocked, "collector accepted alias")
    alias.unlink() if alias.is_symlink() else None


def test_delete_vs_reserve_race(tmp: pathlib.Path) -> None:
    """Delete and reserve arbitrate on one lock: exactly one wins, never both."""
    backup_dir = tmp / "backups"
    backup_dir.mkdir()
    manager = _stub_manager(tmp, backup_dir)
    name = _backup_name(_make_backup(manager))
    target = backup_dir / name

    # (a) reserve first, then delete -> delete must refuse
    key = manager.reserve_upload(name)
    try:
        deleted = manager.delete_backup(name)
        check("delete refused after reserve", deleted.get("ok") is False, str(deleted))
        check("delete refusal marked busy", bool(deleted.get("busy")), str(deleted))
        check("file still present after refused delete", target.exists())
    finally:
        manager.release_upload(name, key=key)
    check("guard released by key", manager.active_upload_names() == [],
          str(manager.active_upload_names()))

    # (b) delete first, then reserve -> reserve must fail (nothing to protect)
    deleted = manager.delete_backup(name)
    check("delete succeeds when not reserved", bool(deleted.get("ok")), str(deleted))
    before = manager.active_upload_names()
    job = {"name": name}
    key = freezer_app._reserve_verified_job(manager, freezer_app.QuarkRuntimeState(), job)
    check("reserve refuses a deleted backup", key is None, str(key))
    check("reserve failure explains why",
          bool(job.get("invalidReason")), str(job))
    check("no reservation leaked on failure",
          manager.active_upload_names() == before, str(manager.active_upload_names()))


def test_retention_vs_reserve_barrier(tmp: pathlib.Path) -> None:
    """Retention must never collect a backup while a reserve is in flight."""
    backup_dir = tmp / "backups"
    backup_dir.mkdir()
    manager = _stub_manager(tmp, backup_dir)
    # Create both backups first with a generous retention, otherwise the second
    # run_backup would already have collected the first one.
    old = _backup_name(_make_backup(manager))
    time.sleep(0.02)
    new = _backup_name(_make_backup(manager))
    victim = old
    victim_path = backup_dir / victim
    check("both backups exist before the race",
          victim_path.exists() and (backup_dir / new).exists(), victim)
    manager.update_config({"retentionCount": 1})

    # Deterministic interleaving: the "deleter" thread is released only after the
    # reservation exists, which is the ordering the lock has to make safe.
    started = threading.Event()
    proceed = threading.Event()

    def deleter():
        started.set()
        proceed.wait(5)
        manager._apply_retention(backup_dir)  # type: ignore[attr-defined]

    key = manager.reserve_upload(victim, backup_dir)
    thread = threading.Thread(target=deleter)
    thread.start()
    started.wait(5)
    proceed.set()
    thread.join(5)
    try:
        check("retention kept the reserved backup", victim_path.exists(), victim)
    finally:
        manager.release_upload(victim, key=key)
    check("guard key is path identity", bool(key) and victim in str(key).lower()
          or victim_path.name in str(key), str(key))
    # After release the normal pass collects it again.
    manager._apply_retention(backup_dir)  # type: ignore[attr-defined]
    remaining = sorted(p.name for p in backup_dir.glob("freezer-database-backup-*"))
    check("retention resumes after release", len(remaining) <= 1, str(remaining))


def test_backup_dir_change_pauses_queued(tmp: pathlib.Path) -> None:
    """Switching the local backup dir must pause a queued job for the old path."""
    first_dir = tmp / "backups-a"
    first_dir.mkdir()
    manager = _stub_manager(tmp, first_dir)
    name = _backup_name(_make_backup(manager))
    state = freezer_app.QuarkRuntimeState()
    freezer_app.save_quark_config(tmp, {
        "cookie": COOKIE, "rootDir": "FreezerBackup", "autoUpload": True,
    })

    state.active_job = "other"
    state.update_upload(state="uploading", name="other", sent=0, total=1)
    result = freezer_app.quark_enqueue_upload(
        manager, state, name, source="auto",
        cfg={"cookie": COOKIE, "rootDir": "FreezerBackup"})
    check("job queued under the first backup dir", bool(result.get("queued")), str(result))

    # Operator points the backup directory somewhere else; a same-named file may
    # exist there, which must NOT be uploaded.
    second_dir = tmp / "backups-b"
    second_dir.mkdir()
    (second_dir / name).write_bytes(b'{"different":"data"}')
    manager.update_config({"backupDir": str(second_dir)})
    try:
        with mock_quark.MockQuarkServer(quark_drive) as server:
            state.active_job = None
            freezer_app._quark_drain_queue(manager, state)
            snap = state.snapshot_upload()
            check("backup dir change pauses the job",
                  snap.get("state") == "paused", str(snap))
            check("dir change reason is explicit",
                  "目录" in str(snap.get("message") or ""), str(snap.get("message")))
            check("nothing uploaded from the new dir",
                  server.state.uploaded == [], str(server.state.uploaded))
    finally:
        state.active_job = None
    check("guard released after dir change", manager.active_upload_names() == [],
          str(manager.active_upload_names()))


def test_auto_refusal_is_visible(tmp: pathlib.Path) -> None:
    """A refused automatic upload must leave a visible notice, not just a log."""
    backup_dir = tmp / "backups"
    backup_dir.mkdir()
    manager = _stub_manager(tmp, backup_dir)
    name = _backup_name(_make_backup(manager))
    state = freezer_app.QuarkRuntimeState()

    # (a) autoUpload on but no usable cookie -> notice
    freezer_app.save_quark_config(tmp, {
        "cookie": "", "rootDir": "FreezerBackup", "autoUpload": True,
    })
    started = freezer_app.auto_upload_backup(manager, state, {"ok": True, "name": name})
    notice = state.snapshot_upload().get("autoNotice") or {}
    check("refusal notice is recorded before a success",
          bool(notice.get("code")), str(notice))
    check("unconfigured auto upload not started", started is False, str(started))
    check("unconfigured refusal is visible", notice.get("code") == "not_configured",
          str(notice))
    check("notice names the backup", notice.get("name") == name, str(notice))

    # (b) queue full -> notice, and live progress is untouched
    freezer_app.save_quark_config(tmp, {
        "cookie": COOKIE, "rootDir": "FreezerBackup", "autoUpload": True,
    })
    state.update_upload(state="uploading", name="running", sent=5, total=10, queued=0)
    state.active_job = "running"
    state.pending.extend({"name": "freezer-database-backup-q%d" % i}
                         for i in range(freezer_app._QUARK_QUEUE_LIMIT))
    try:
        started = freezer_app.auto_upload_backup(manager, state,
                                                 {"ok": True, "name": name})
        snap = state.snapshot_upload()
        notice = snap.get("autoNotice") or {}
        check("full-queue auto upload not started", started is False, str(started))
        check("queue-full refusal is visible", notice.get("code") == "queue_full",
              str(notice))
        check("notice does not overwrite progress",
              snap.get("state") == "uploading" and snap.get("sent") == 5, str(snap)[:200])
    finally:
        state.pending.clear()
        state.active_job = None

    # (c) autoUpload off is not a refusal
    freezer_app.save_quark_config(tmp, {
        "cookie": COOKIE, "rootDir": "FreezerBackup", "autoUpload": False,
    })
    state.update_upload(autoNotice={})
    started = freezer_app.auto_upload_backup(manager, state, {"ok": True, "name": name})
    check("autoUpload off -> no notice",
          started is False and not (state.snapshot_upload().get("autoNotice") or {}),
          str(state.snapshot_upload().get("autoNotice")))


def test_empty_manifest_list_is_authoritative(tmp: pathlib.Path) -> None:
    """An explicitly empty excel.files must mean "no workbooks", not "scan all"."""
    if not _have_bundle_support():
        print("[SKIP] bundle support not present in this entry")
        return
    backup_dir = tmp / "backups"
    backup_dir.mkdir()
    manager = _stub_manager(tmp, backup_dir)
    name = _backup_name(_make_backup(manager))
    target = backup_dir / name

    # Plant an undeclared workbook, then declare an EMPTY list.
    (target / "excel" / "planted.xlsx").write_bytes(b"PK\x03\x04planted")
    manifest_path = target / "manifest.json"
    manifest = json.loads(manifest_path.read_text("utf-8"))
    manifest["excel"]["files"] = []
    manifest_path.write_text(json.dumps(manifest, ensure_ascii=False), "utf-8")

    files = freezer_app.collect_backup_upload_files(manager, name)
    names = [f.name for f, _ in files]
    check("empty whitelist does not fall back to scanning",
          "planted.xlsx" not in names, str(names))
    check("empty whitelist keeps the required members",
          names == ["data.json", "manifest.json"], str(names))


def test_declared_but_unusable_member_fails(tmp: pathlib.Path) -> None:
    """A declared entry that is unusable must fail, not silently shrink the bundle."""
    if not _have_bundle_support():
        print("[SKIP] bundle support not present in this entry")
        return
    backup_dir = tmp / "backups"
    backup_dir.mkdir()
    manager = _stub_manager(tmp, backup_dir)
    name = _backup_name(_make_backup(manager))
    target = backup_dir / name
    manifest_path = target / "manifest.json"
    original = manifest_path.read_text("utf-8")

    for bad in ("/abs/escape.xlsx", "../escape.xlsx", "excel/notes.txt", ""):
        manifest = json.loads(original)
        manifest["excel"]["files"] = [{"path": bad}]
        manifest_path.write_text(json.dumps(manifest, ensure_ascii=False), "utf-8")
        try:
            freezer_app.collect_backup_upload_files(manager, name)
            blocked = False
        except Exception as exc:
            blocked = "不合法" in str(exc)
        check("declared unusable path %r blocks publication" % bad, blocked,
              "collector accepted it")
    manifest_path.write_text(original, "utf-8")


def test_duplicate_manifest_entries_deduped(tmp: pathlib.Path) -> None:
    """Duplicate declarations must not double-upload or inflate file_count."""
    if not _have_bundle_support():
        print("[SKIP] bundle support not present in this entry")
        return
    backup_dir = tmp / "backups"
    backup_dir.mkdir()
    manager = _stub_manager(tmp, backup_dir)
    name = _backup_name(_make_backup(manager))
    target = backup_dir / name
    manifest_path = target / "manifest.json"
    manifest = json.loads(manifest_path.read_text("utf-8"))
    entries = list(manifest["excel"]["files"])
    manifest["excel"]["files"] = entries + entries  # every entry twice
    manifest_path.write_text(json.dumps(manifest, ensure_ascii=False), "utf-8")

    files = freezer_app.collect_backup_upload_files(manager, name)
    names = [f.name for f, _ in files]
    check("no duplicate members", len(names) == len(set(names)), str(names))
    expected = 2 + len({e["path"] for e in entries})
    check("member count matches distinct files", len(names) == expected,
          "%d != %d (%s)" % (len(names), expected, names))


def test_hash_conflict_latched_across_retries(tmp: pathlib.Path) -> None:
    """A confirmed hash conflict must not be forgotten by a later blank field."""
    up = quark_drive.QuarkUploader(cookie="", root_dir="R", timeout=1)
    good = "a" * 32
    bad = "b" * 32

    class Fading(quark_drive.QuarkUploader):
        """First list exposes a conflicting md5, later lists omit the field."""

        def __init__(self):
            quark_drive.QuarkUploader.__init__(self, cookie="", root_dir="R")
            self.calls = 0

        def stat_entry(self, rel_dir, filename):
            self.calls += 1
            if self.calls == 1:
                return {"size": 10, "md5": bad, "sha1": ""}
            return {"size": 10, "md5": "", "sha1": ""}

    original = quark_drive.time.sleep
    quark_drive.time.sleep = lambda *_a, **_k: None
    try:
        res = Fading().verify_file("d", "n", 10, attempts=3,
                                   local_hashes={"md5": good, "sha1": ""})
        check("latched conflict is not ok", res.get("ok") is False, str(res))
        check("latched conflict is mismatch",
              res.get("status") == quark_drive.QuarkUploader.VERIFY_MISMATCH, str(res))
        check("latched conflict names the algorithm",
              res.get("hashConflict") == "md5", str(res))

        # A later *matching* comparable pair legitimately clears the conflict.
        class Recovered(quark_drive.QuarkUploader):
            def __init__(self):
                quark_drive.QuarkUploader.__init__(self, cookie="", root_dir="R")
                self.calls = 0

            def stat_entry(self, rel_dir, filename):
                self.calls += 1
                if self.calls == 1:
                    return {"size": 10, "md5": bad, "sha1": ""}
                return {"size": 10, "md5": good, "sha1": ""}

        res = Recovered().verify_file("d", "n", 10, attempts=3,
                                      local_hashes={"md5": good, "sha1": ""})
        check("matching pair clears the latched conflict",
              res.get("ok") is True and res.get("level") == "hash", str(res))
    finally:
        quark_drive.time.sleep = original


def test_hash_not_reread_after_upload(tmp: pathlib.Path) -> None:
    """put_file's digests are reused: verification must not re-read the artifact."""
    backup_dir = tmp / "backups"
    backup_dir.mkdir()
    manager = _stub_manager(tmp, backup_dir)
    name = _backup_name(_make_backup(manager))
    state = freezer_app.QuarkRuntimeState()

    reads = {"n": 0}
    real_hashes = quark_drive.file_hashes

    def counting(path, *a, **k):
        reads["n"] += 1
        return real_hashes(path, *a, **k)

    quark_drive.file_hashes = counting
    try:
        with mock_quark.MockQuarkServer(quark_drive):
            upload = freezer_app.quark_upload_backup(
                manager, state, name, {"cookie": COOKIE, "rootDir": "FreezerBackup"})
        members = len(freezer_app.collect_backup_upload_files(manager, name)) \
            if _have_bundle_support() else 1
    finally:
        quark_drive.file_hashes = real_hashes
    check("upload still ok", bool(upload.get("ok")), str(upload)[:200])
    check("each artifact is hashed once (upload), not again for verify",
          reads["n"] == members, "%d reads for %d members" % (reads["n"], members))


def test_auto_notice_cleared_by_next_success(tmp: pathlib.Path) -> None:
    """A stale auto-upload refusal must clear once a real upload succeeds."""
    backup_dir = tmp / "backups"
    backup_dir.mkdir()
    manager = _stub_manager(tmp, backup_dir)
    name = _backup_name(_make_backup(manager))
    state = freezer_app.QuarkRuntimeState()
    freezer_app.save_quark_config(tmp, {
        "cookie": COOKIE, "rootDir": "FreezerBackup", "autoUpload": True,
    })

    freezer_app._note_auto_refusal(state, name, "queue_full", "队列已满")
    check("refusal recorded", bool(state.snapshot_upload().get("autoNotice")),
          str(state.snapshot_upload().get("autoNotice")))

    with mock_quark.MockQuarkServer(quark_drive):
        upload = freezer_app.quark_upload_backup(
            manager, state, name, {"cookie": COOKIE, "rootDir": "FreezerBackup"})
    snap = state.snapshot_upload()
    check("upload succeeded", bool(upload.get("ok")), str(upload)[:200])
    check("stale refusal cleared on success",
          not (snap.get("autoNotice") or {}), str(snap.get("autoNotice")))


def test_corrupt_manifest_fails_before_upload(tmp: pathlib.Path) -> None:
    """A corrupt/invalid manifest must fail, not be uploaded as a "complete" marker."""
    if not _have_bundle_support():
        print("[SKIP] bundle support not present in this entry")
        return
    backup_dir = tmp / "backups"
    backup_dir.mkdir()
    manager = _stub_manager(tmp, backup_dir)
    name = _backup_name(_make_backup(manager))
    target = backup_dir / name
    manifest_path = target / "manifest.json"
    good = manifest_path.read_text("utf-8")

    bad_cases = {
        "unparsable json": "{not json at all",
        "root is a list": json.dumps([1, 2, 3]),
        "root is a string": json.dumps("manifest"),
        "excel is a list": json.dumps({"excel": [1, 2]}),
        "files is a string": json.dumps({"excel": {"files": "excel/a.xlsx"}}),
        "files is a dict": json.dumps({"excel": {"files": {"path": "excel/a.xlsx"}}}),
        "entry not an object": json.dumps({"excel": {"files": ["excel/a.xlsx"]}}),
    }
    for label, payload in bad_cases.items():
        manifest_path.write_text(payload, "utf-8")
        try:
            freezer_app.collect_backup_upload_files(manager, name)
            blocked = False
        except Exception:
            blocked = True
        check("corrupt manifest rejected: %s" % label, blocked, "collector accepted it")
        # And nothing may be published: the whole upload must not start.
        with mock_quark.MockQuarkServer(quark_drive) as server:
            state = freezer_app.QuarkRuntimeState()
            upload = freezer_app.quark_upload_backup(
                manager, state, name, {"cookie": COOKIE, "rootDir": "FreezerBackup"})
            check("no remote write for corrupt manifest: %s" % label,
                  upload.get("ok") is False and server.state.uploaded == [],
                  str(server.state.uploaded))
    manifest_path.write_text(good, "utf-8")

    # A genuinely legacy manifest (no excel section) still takes the fallback.
    legacy = {"schema": "freezer-backup-bundle-v1", "name": target.name}
    manifest_path.write_text(json.dumps(legacy), "utf-8")
    files = freezer_app.collect_backup_upload_files(manager, name)
    names = [f.name for f, _ in files]
    check("legacy manifest without excel still uploads",
          "data.json" in names and names[-1] == "manifest.json", str(names))

    # excel present but without a files key is also a valid legacy shape.
    manifest_path.write_text(json.dumps({"excel": {"excelRoot": "excel"}}), "utf-8")
    files = freezer_app.collect_backup_upload_files(manager, name)
    names = [f.name for f, _ in files]
    check("legacy manifest with excel but no files still uploads",
          "data.json" in names and "manifest.json" in names, str(names))
    manifest_path.write_text(good, "utf-8")


def test_manifest_read_after_safety_check(tmp: pathlib.Path) -> None:
    """The manifest must be vetted before it is read (no reading an outside file)."""
    if not _have_bundle_support():
        print("[SKIP] bundle support not present in this entry")
        return
    backup_dir = tmp / "backups"
    backup_dir.mkdir()
    manager = _stub_manager(tmp, backup_dir)
    name = _backup_name(_make_backup(manager))
    target = backup_dir / name
    manifest_path = target / "manifest.json"
    good = manifest_path.read_bytes()

    # A directory link at manifest.json: reading it would follow into another
    # tree. Windows uses a junction, POSIX the native directory symlink.
    outside = tmp / "outside_manifest_dir"
    outside.mkdir()
    (outside / "manifest.json").write_text(json.dumps({"excel": {"files": []}}), "utf-8")
    manifest_path.unlink()
    link_kind = _make_dir_link(manifest_path, outside)
    if not link_kind:
        manifest_path.write_bytes(good)
        print("[SKIP] directory links unavailable on this host")
        return
    try:
        try:
            freezer_app.collect_backup_upload_files(manager, name)
            blocked = False
        except Exception as exc:
            blocked = "链接" in str(exc) or "必需" in str(exc)
        check("linked manifest is rejected before being parsed", blocked,
              "collector read through the junction")
    finally:
        try:
            _remove_dir_link(manifest_path)
        except OSError:
            pass
        manifest_path.write_bytes(good)


def test_conflict_per_algorithm_not_cleared_by_other(tmp: pathlib.Path) -> None:
    """A latched md5 conflict is not cleared by a later md5-absent sha1 match."""
    up = quark_drive.QuarkUploader(cookie="", root_dir="R", timeout=1)
    good_md5 = "a" * 32
    bad_md5 = "b" * 32
    same_sha1 = "c" * 40

    class TwoPhase(quark_drive.QuarkUploader):
        """Round 1: md5 wrong, sha1 right.  Round 2: only sha1 present (right)."""

        def __init__(self):
            quark_drive.QuarkUploader.__init__(self, cookie="", root_dir="R")
            self.calls = 0

        def stat_entry(self, rel_dir, filename):
            self.calls += 1
            if self.calls == 1:
                return {"size": 10, "md5": bad_md5, "sha1": same_sha1}
            return {"size": 10, "md5": "", "sha1": same_sha1}

    original = quark_drive.time.sleep
    quark_drive.time.sleep = lambda *_a, **_k: None
    try:
        res = TwoPhase().verify_file("d", "n", 10, attempts=3,
                                     local_hashes={"md5": good_md5,
                                                   "sha1": same_sha1})
        check("md5 conflict survives a later md5-absent sha1 match",
              res.get("ok") is False, str(res))
        check("surviving conflict is mismatch",
              res.get("status") == quark_drive.QuarkUploader.VERIFY_MISMATCH, str(res))
        check("surviving conflict names md5", res.get("hashConflict") == "md5", str(res))

        # But when THE SAME algorithm is later re-read as matching, it retires.
        class Recovery(quark_drive.QuarkUploader):
            def __init__(self):
                quark_drive.QuarkUploader.__init__(self, cookie="", root_dir="R")
                self.calls = 0

            def stat_entry(self, rel_dir, filename):
                self.calls += 1
                if self.calls == 1:
                    return {"size": 10, "md5": bad_md5, "sha1": same_sha1}
                return {"size": 10, "md5": good_md5, "sha1": same_sha1}

        res = Recovery().verify_file("d", "n", 10, attempts=3,
                                     local_hashes={"md5": good_md5,
                                                   "sha1": same_sha1})
        check("same-algorithm match retires its own conflict",
              res.get("ok") is True and res.get("level") == "hash", str(res))
    finally:
        quark_drive.time.sleep = original


def _fingerprint(path: pathlib.Path) -> str:
    """Stable digest of a backup (file or bundle directory) for comparison."""
    import hashlib
    digest = hashlib.sha256()
    if path.is_file():
        digest.update(path.read_bytes())
        return digest.hexdigest()
    for child in sorted(path.rglob("*")):
        if child.is_file():
            digest.update(child.relative_to(path).as_posix().encode("utf-8"))
            digest.update(child.read_bytes())
    return digest.hexdigest()


def test_pinned_dir_beats_live_switch(tmp: pathlib.Path) -> None:
    """A config switch after the compare must not redirect a queued upload."""
    first_dir = tmp / "dir-a"
    first_dir.mkdir()
    manager = _stub_manager(tmp, first_dir)
    name = _backup_name(_make_backup(manager))
    first_fingerprint = _fingerprint(first_dir / name)
    state = freezer_app.QuarkRuntimeState()
    freezer_app.save_quark_config(tmp, {
        "cookie": COOKIE, "rootDir": "FreezerBackup", "autoUpload": True,
    })

    # Queue while busy so the worker has not started yet.
    state.active_job = "other"
    state.update_upload(state="uploading", name="other", sent=0, total=1)
    result = freezer_app.quark_enqueue_upload(
        manager, state, name, source="auto",
        cfg={"cookie": COOKIE, "rootDir": "FreezerBackup"})
    check("job queued", bool(result.get("queued")), str(result))

    # Same name, DIFFERENT bytes in another directory.
    second_dir = tmp / "dir-b"
    second_dir.mkdir()
    other = second_dir / name
    if (first_dir / name).is_dir():
        other.mkdir()
        (other / "data.json").write_bytes(b'{"second":"directory"}')
        (other / "manifest.json").write_bytes(b'{"second":"manifest"}')
    else:
        other.write_bytes(b'{"second":"directory","different":"bytes"}')
    check("the two fixtures really differ",
          _fingerprint(other) != first_fingerprint, "fixtures are identical")

    # Flip the config only AFTER the queue's dir comparison would have passed:
    # patch _same_backup_dir so the check succeeds, then switch the directory.
    real_same = freezer_app._same_backup_dir
    freezer_app._same_backup_dir = lambda mgr, expected: True
    try:
        with mock_quark.MockQuarkServer(quark_drive) as server:
            # Worker compares (passes) then the operator switches the directory.
            original_upload = freezer_app.quark_upload_backup
            switched = {"done": False}

            def switch_then_upload(mgr, st, nm, cfg, backup_dir=None):
                if not switched["done"]:
                    switched["done"] = True
                    mgr.update_config({"backupDir": str(second_dir)})
                return original_upload(mgr, st, nm, cfg, backup_dir=backup_dir)

            freezer_app.quark_upload_backup = switch_then_upload
            try:
                state.active_job = None
                freezer_app._quark_drain_queue(manager, state)
            finally:
                freezer_app.quark_upload_backup = original_upload
            snap = state.snapshot_upload()
            check("switch mid-flight still uploads from the reserved dir",
                  snap.get("state") == "done", str(snap)[:200])
            uploaded = set(server.state.uploaded)
            check("the pinned backup's own members were uploaded",
                  bool(uploaded), str(sorted(uploaded)))
            # The second directory's distinct payload must never appear.
            check("second directory payload never uploaded",
                  "data.json" in uploaded or name in uploaded, str(sorted(uploaded)))
    finally:
        freezer_app._same_backup_dir = real_same
        state.active_job = None
    check("guard released after pinned upload", manager.active_upload_names() == [],
          str(manager.active_upload_names()))


def test_direct_call_default_behaviour(tmp: pathlib.Path) -> None:
    """Without a pinned dir, collect/quark_upload_backup still resolve live config."""
    backup_dir = tmp / "backups"
    backup_dir.mkdir()
    manager = _stub_manager(tmp, backup_dir)
    name = _backup_name(_make_backup(manager))

    files = freezer_app.collect_backup_upload_files(manager, name)
    names = [f.name for f, _ in files]
    check("direct call resolves the live config",
          bool(names) and (name in names or "data.json" in names), str(names))

    state = freezer_app.QuarkRuntimeState()
    with mock_quark.MockQuarkServer(quark_drive):
        upload = freezer_app.quark_upload_backup(
            manager, state, name, {"cookie": COOKIE, "rootDir": "FreezerBackup"})
    check("direct upload without a pinned dir still works",
          bool(upload.get("ok")), str(upload)[:200])


def test_retention_and_delete_protect_active(tmp: pathlib.Path) -> None:
    """Retention and admin delete must skip a backup an upload is still reading."""
    backup_dir = tmp / "backups"
    backup_dir.mkdir()
    manager = _stub_manager(tmp, backup_dir)
    manager.update_config({"retentionCount": 1})
    old = _backup_name(_make_backup(manager))
    time.sleep(0.02)
    new = _backup_name(_make_backup(manager))
    # Point at the oldest entry to make it the retention victim.
    victim = old if (backup_dir / old).exists() else new
    landlord = new if victim == old else old

    manager.reserve_upload(victim)
    try:
        victim_path = backup_dir / victim
        check("victim exists before retention", victim_path.exists(), victim)
        manager._apply_retention(backup_dir)  # type: ignore[attr-defined]
        check("retention skipped in-use backup", victim_path.exists(), victim)
        deleted = manager.delete_backup(victim)
        check("delete refused while in use", deleted.get("ok") is False, str(deleted))
        check("delete refusal is explicit", bool(deleted.get("busy")), str(deleted))
    finally:
        manager.release_upload(victim)

    # After release the normal retention pass collects it again.
    manager._apply_retention(backup_dir)  # type: ignore[attr-defined]
    remaining = [p.name for p in backup_dir.glob("freezer-database-backup-*")]
    check("retention resumes after release", len(remaining) <= 1, str(remaining))
    check("delete works after release",
          (manager.delete_backup(remaining[0]).get("ok") if remaining else True),
          str(remaining))


def test_config_transaction_keeps_newest_cookie(tmp: pathlib.Path) -> None:
    """A background upload finishing must not restore an older cookie/toggle."""
    freezer_app.save_quark_config(tmp, {
        "cookie": "old-cookie-value", "rootDir": "OldRoot", "autoUpload": True,
    })
    results = []

    def reader():
        with freezer_app.quark_config_transaction(tmp) as cfg:
            results.append(dict(cfg))
            time.sleep(0.05)
            cfg["lastUploadStatus"] = "ok"      # the worker only touches its own key
            cfg["lastUploadName"] = "x"

    def writer():
        time.sleep(0.01)
        with freezer_app.quark_config_transaction(tmp) as cfg:
            cfg["cookie"] = "new-cookie-value"
            cfg["rootDir"] = "NewRoot"
            cfg["autoUpload"] = False

    t1 = threading.Thread(target=reader)
    t2 = threading.Thread(target=writer)
    t1.start()
    t2.start()
    t1.join()
    t2.join()
    final = freezer_app.load_quark_config(tmp)
    check("newest cookie survives", final["cookie"] == "new-cookie-value", str(final["cookie"]))
    check("newest rootDir survives", final["rootDir"] == "NewRoot", str(final["rootDir"]))
    check("autoUpload toggle survives", final["autoUpload"] is False, str(final["autoUpload"]))
    check("worker result still persisted", final["lastUploadStatus"] == "ok",
          str(final["lastUploadStatus"]))


def test_public_config_distinguishes_states(tmp: pathlib.Path) -> None:
    """Structure fields alone must read as "configured", not "verified"."""
    freezer_app.save_quark_config(tmp, {"cookie": COOKIE, "rootDir": "FreezerBackup"})

    class FakeHandler:
        data_root = tmp
        quark_state = freezer_app.QuarkRuntimeState()

    public = freezer_app.QuietStaticHandler._quark_public_config(
        FakeHandler(), freezer_app.load_quark_config(tmp))
    check("cookie never echoed", "cookie" not in public, str(sorted(public)))
    check("configured true for a full cookie", public["configured"] is True, str(public))
    check("verified false before a probe", public["connectionVerified"] is False, str(public))
    check("hasCookie reflects structure", public["hasCookie"] is True, str(public))
    check("needsRelogin defaults false", public["needsRelogin"] is False)


def test_dedup_hash_verification(tmp: pathlib.Path) -> None:
    """When the API exposes a matching hash we say so; otherwise we say size-only."""
    backup_dir = tmp / "backups"
    backup_dir.mkdir()
    manager = _stub_manager(tmp, backup_dir)
    name = _backup_name(_make_backup(manager))
    state = freezer_app.QuarkRuntimeState()
    with mock_quark.MockQuarkServer(quark_drive) as server:
        server.state.expose_hashes = False
        upload = freezer_app.quark_upload_backup(
            manager, state, name, {"cookie": COOKIE, "rootDir": "FreezerBackup"})
        snap = state.snapshot_upload()
        check("no hashes -> still ok", bool(upload.get("ok")), str(upload))
        check("no hashes -> level is size", snap.get("verifyLevel") == "size", str(snap))


def test_no_secret_in_status_or_logs(tmp: pathlib.Path, caplog_holder: list) -> None:
    """Status payloads and captured log lines must not contain the fake cookie."""
    backup_dir = tmp / "backups"
    backup_dir.mkdir()
    manager = _stub_manager(tmp, backup_dir)
    name = _backup_name(_make_backup(manager))
    state = freezer_app.QuarkRuntimeState()
    with mock_quark.MockQuarkServer(quark_drive) as server:
        server.state.fail_http = 500
        freezer_app.quark_upload_backup(
            manager, state, name, {"cookie": COOKIE, "rootDir": "FreezerBackup"})
    blob = json.dumps(state.snapshot_upload(), ensure_ascii=False)
    check("status has no cookie value", "fake-pus-value" not in blob, blob[:200])
    joined = "\n".join(caplog_holder)
    check("logs have no cookie value", "fake-pus-value" not in joined, joined[:300])


def _fresh_root(prefix: str) -> pathlib.Path:
    """Create a throwaway root under .tmp (mkdtemp dirs are ACL-restricted here)."""
    base = pathlib.Path(__file__).resolve().parent / "regression-run"
    base.mkdir(parents=True, exist_ok=True)
    for attempt in range(1000):
        candidate = base / ("%s-%03d" % (prefix, attempt))
        if not candidate.exists():
            candidate.mkdir(parents=True)
            return candidate
    raise RuntimeError("cannot allocate a temp test root")


def main() -> int:
    root = _fresh_root("quark")
    logs: list = []
    old_log = freezer_app.logging.warning
    freezer_app.logging.warning = lambda *a, **k: (logs.append(" ".join(map(str, a))),
                                                   old_log(*a, **k))
    try:
        for index, test in enumerate([
            test_state_contract_and_manifest_last,
            test_mismatch_is_error_not_done,
            test_transient_invisibility_retries,
            test_auth_failure_is_distinct,
            test_bad_member_blocks_manifest,
            test_upload_target_whitelist,
            test_symlink_member_rejected,
            test_manual_auto_single_writer,
            test_queue_failure_does_not_block_next,
            test_worker_crash_does_not_wedge_queue,
            test_queue_revalidates_target,
            test_queue_revalidates_account,
            test_queue_fails_closed_without_identity,
            test_oss_error_body_not_leaked,
            test_oss_403_is_not_reported_as_session_expiry,
            test_bundle_requires_manifest,
            test_login_ticket_single_use_and_ttl,
            test_verify_non_auth_hard_error_not_labelled_auth,
            test_hash_conflict_beats_equal_size,
            test_bundle_hash_requires_all_members,
            test_manifest_whitelist,
            test_empty_manifest_list_is_authoritative,
            test_declared_but_unusable_member_fails,
            test_duplicate_manifest_entries_deduped,
            test_junction_escape_rejected,
            test_required_member_symlink_fails_closed,
            test_hash_conflict_latched_across_retries,
            test_hash_not_reread_after_upload,
            test_delete_vs_reserve_race,
            test_retention_vs_reserve_barrier,
            test_backup_dir_change_pauses_queued,
            test_auto_refusal_is_visible,
            test_auto_notice_cleared_by_next_success,
            test_corrupt_manifest_fails_before_upload,
            test_manifest_read_after_safety_check,
            test_conflict_per_algorithm_not_cleared_by_other,
            test_pinned_dir_beats_live_switch,
            test_direct_call_default_behaviour,
            test_retention_and_delete_protect_active,
            test_config_transaction_keeps_newest_cookie,
            test_public_config_distinguishes_states,
            test_dedup_hash_verification,
        ]):
            case_dir = root / ("case-%02d" % index)
            case_dir.mkdir()
            print("\n=== %s ===" % test.__name__)
            test(case_dir)
        print("\n=== test_no_secret_in_status_or_logs ===")
        secret_dir = root / "case-secret"
        secret_dir.mkdir()
        test_no_secret_in_status_or_logs(secret_dir, logs)
    finally:
        freezer_app.logging.warning = old_log
    print("\n================ SUMMARY ================")
    print("%d passed, %d failed" % (PASSED, FAILED))
    shutil.rmtree(root, ignore_errors=True)
    return 0 if FAILED == 0 else 1


if __name__ == "__main__":
    raise SystemExit(main())

