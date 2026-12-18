#!/usr/bin/env python3
"""Probe: does committing to DIFFERENT boxes concurrently cause spurious 409s?

Every /api/cells/commit rewrites manifest.json + boxes_index.json and bumps a
GLOBAL manifest revision.  Two commits racing on different boxes therefore
contend on that revision even though their per-box expectedBoxRev is correct.

This decides whether the Android client needs to auto-retry 409 or just show a
conflict dialog.
"""
from __future__ import annotations

import json
import pathlib
import shutil
import sys
import tempfile
import threading
import urllib.error
import urllib.request

try:
    sys.stdout.reconfigure(encoding="utf-8")
except Exception:
    pass

ROOT = pathlib.Path(__file__).resolve().parent.parent
DEPLOY = ROOT / "deploy-package"
sys.path.insert(0, str(DEPLOY))
import freezer_app as fa  # noqa: E402

LOCK = threading.Lock()
RESULTS: list[tuple[str, int, str]] = []


def call(url, token=None, body=None):
    data = json.dumps(body).encode() if body is not None else None
    req = urllib.request.Request(url, data=data, method="POST" if data else "GET")
    req.add_header("Content-Type", "application/json")
    if token:
        req.add_header("Authorization", f"Bearer {token}")
    try:
        with urllib.request.urlopen(req, timeout=30) as r:
            return r.status, json.loads(r.read().decode() or "{}")
    except urllib.error.HTTPError as e:
        return e.code, json.loads(e.read().decode() or "{}")


def main() -> int:
    work = pathlib.Path(tempfile.mkdtemp(prefix="freezer-conc-"))
    data_root = work / "data"
    data_root.mkdir(parents=True)
    perms = {k: True for k in (
        "userCanCreateBox", "userCanRenameBox", "userCanMoveBox", "userCanDeleteBox",
        "userCanCreateFolder", "userCanRenameFolder", "userCanMoveFolder",
        "userCanDeleteFolder", "userCanChangeFolderVisibility", "userCanChangeBoxVisibility")}
    users = {"tokenTtlHours": 168, "permissions": perms,
             "users": [{"username": "u", "passwordSha256": fa.hashlib.sha256(b"p").hexdigest(),
                        "displayName": "U", "role": "admin"}]}
    (data_root / "users.json").write_text(json.dumps(users), encoding="utf-8")
    cfg = {"dataRoot": str(data_root), "listenHost": "127.0.0.1", "listenPort": 0,
           "tokenTtlHours": 168, "usersFile": str(data_root / "users.json"), "logLevel": "ERROR"}
    cp = work / "server_config.json"
    cp.write_text(json.dumps(cfg), encoding="utf-8")
    ui = fa.UiStaticService(html_path=DEPLOY / "freezer-mobile.html", host="127.0.0.1",
                            port=0, server_config_path=cp)
    ui.start()
    base = f"http://127.0.0.1:{ui.port}"
    try:
        _, r = call(f"{base}/api/auth/login", body={"username": "u", "password": "p"})
        tok = r["token"]

        N = 10
        boxes = {f"b{i}": {"id": f"b{i}", "name": f"Box{i}", "folderId": "f",
                           "rows": 4, "cols": 4, "visibility": "public", "vials": {}}
                 for i in range(N)}
        st, _ = call(f"{base}/api/state/save", tok, {
            "folders": {"f": {"id": "f", "name": "F", "parentId": None,
                              "visibility": "public", "sortOrder": 1}},
            "boxes": boxes})
        print(f"seed: {st} ({N} boxes)\n")

        # learn each box's rev/hash up front, so EVERY worker starts from a correct
        # per-box expectation; any 409 is therefore manifest-level contention,
        # not a stale box snapshot.
        def rev_hash(bid):
            _, b = call(f"{base}/api/boxes/{bid}", tok)
            m = b.get("boxMeta") or {}
            return int(m.get("boxRev") or 0), str(m.get("contentHash") or "")

        exp = {bid: rev_hash(bid) for bid in boxes}

        def worker(bid: str, pos: str, name: str) -> None:
            rev, h = exp[bid]
            st, body = call(f"{base}/api/cells/commit", tok, {
                "boxId": bid, "pos": pos, "expectedBoxRev": rev,
                "expectedContentHash": h, "includeFullBox": False,
                "record": {"type": "cell", "name": name}})
            reason = str(body.get("reason") or "")
            with LOCK:
                RESULTS.append((bid, st, reason))

        # 10 distinct boxes, all committing at the same instant, different cells
        threads = [threading.Thread(target=worker, args=(bid, "1-1", f"S_{bid}"))
                   for bid in boxes]
        print("=== 10 concurrent commits, 10 DIFFERENT boxes (distinct cells) ===")
        for t in threads:
            t.start()
        for t in threads:
            t.join()

        ok = sum(1 for _b, s, _r in RESULTS if s == 200)
        conflicts = [(b, s, r) for b, s, r in RESULTS if s != 200]
        print(f"  200 OK        : {ok}/{len(RESULTS)}")
        print(f"  non-200       : {len(conflicts)}")
        for b, s, rr in conflicts:
            print(f"      {b}: HTTP {s} reason={rr!r}")

        # retry pass: does a plain retry succeed (i.e. the 409 was spurious)?
        if conflicts:
            print("\n=== retrying the failures once, with refreshed per-box expectations ===")
            healed = 0
            for bid, _s, _r in conflicts:
                rev, h = rev_hash(bid)
                st, body = call(f"{base}/api/cells/commit", tok, {
                    "boxId": bid, "pos": "1-1", "expectedBoxRev": rev,
                    "expectedContentHash": h, "includeFullBox": False,
                    "record": {"type": "cell", "name": f"S_{bid}"}})
                if st == 200:
                    healed += 1
                else:
                    print(f"      {bid} retry -> {st} {body.get('reason')!r}")
            print(f"  healed on retry: {healed}/{len(conflicts)}")

        # did every cell actually land?
        landed = 0
        for bid in boxes:
            _, b = call(f"{base}/api/boxes/{bid}", tok)
            if "S_" + bid in json.dumps(b, ensure_ascii=False):
                landed += 1
        print(f"\n  cells actually persisted: {landed}/{N}")

        print("\n=== verdict ===")
        if conflicts:
            print("  CONCURRENT CROSS-BOX COMMITS CAN 409 -> client should auto-retry 409")
            print("  when its own box rev/hash is unchanged (spurious manifest contention).")
        else:
            print("  no cross-box 409 observed in this run; retry still worth having as safety.")
        return 0
    finally:
        try:
            ui.stop()
        except Exception:
            pass
        shutil.rmtree(work, ignore_errors=True)


if __name__ == "__main__":
    raise SystemExit(main())
