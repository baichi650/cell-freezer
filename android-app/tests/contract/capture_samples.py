#!/usr/bin/env python3
"""Capture real server responses so docs/ANDROID_CONTRACT_TEST.md shows actual bodies.

Boots ``deploy-package/freezer_app.py`` on port 0 over a throw-away data root,
performs exactly the requests the APK makes, and prints one section per endpoint
with the trimmed JSON the server returned.

Usage::

    python android-app/tests/contract/capture_samples.py
"""
from __future__ import annotations

import json
import pathlib
import sys
import tempfile
import urllib.error
import urllib.request
import uuid

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))
from test_server_contract import (  # noqa: E402  (path is set up just above)
    APP_DIR,
    BIG_BOX_REMARK,
    Server,
)

try:
    sys.stdout.reconfigure(encoding="utf-8")
except Exception:  # noqa: BLE001
    pass


def trim(value, depth: int = 0, max_items: int = 4):
    """Keep bodies readable: cap arrays and long strings."""
    if isinstance(value, dict):
        return {k: trim(v, depth + 1, max_items) for k, v in list(value.items())[:24]}
    if isinstance(value, list):
        return [trim(v, depth + 1, max_items) for v in value[:max_items]]
    if isinstance(value, str) and len(value) > 120:
        return value[:117] + "..."
    return value


def show(title: str, status: int, payload) -> None:
    print(f"\n### {title}")
    print(f"`HTTP {status}`")
    print("```json")
    print(json.dumps(trim(payload), ensure_ascii=False, indent=2))
    print("```")


def main() -> int:
    with Server() as srv:
        print(f"<!-- backend: {APP_DIR} -->")

        status, payload, _ = srv.get("/api/health")
        show("GET /api/health（无需认证）", status, payload)

        status, payload, _ = srv.post("/api/auth/login", {"username": "alice", "password": "alicepw"})
        show("POST /api/auth/login → 200", status, payload)
        alice = payload["token"]

        status, payload, _ = srv.post("/api/auth/login", {"username": "alice", "password": "wrong"})
        show("POST /api/auth/login → 401", status, payload)

        srv.seed()

        status, payload, _ = srv.get("/api/bootstrap", alice)
        show("GET /api/bootstrap（owner）", status, payload)

        bob = srv.token("bob", "bobpw")
        status, payload, _ = srv.get("/api/bootstrap", bob)
        bob_folders = [f for f in payload["folders"] if f.get("_placeholder")]
        bob_boxes = {k: v for k, v in payload["boxesFull"].items() if v.get("_placeholder")}
        show(
            "GET /api/bootstrap（他人私有 → 占位）",
            status,
            {"folders": bob_folders, "boxesFull": bob_boxes},
        )

        status, payload, _ = srv.get("/api/boxes/box_pub", alice)
        show("GET /api/boxes/box_pub（200）", status, payload)

        status, payload, raw = srv.get("/api/boxes/box_priv", bob)
        status2, payload2, raw2 = srv.get("/api/boxes/does_not_exist", bob)
        show(
            "GET /api/boxes/{id} 私有容器（与“不存在”逐字节相同）",
            status,
            {"body": payload, "identical_to_missing": raw == raw2, "missing_status": status2},
        )

        status, payload, _ = srv.get("/api/search?q=HEPG2", alice)
        show("GET /api/search?q=HEPG2", status, payload)

        rev, h = srv.box_meta("box_pub", alice)
        status, payload, _ = srv.post("/api/cells/commit", {
            "boxId": "box_pub", "pos": "2-2",
            "expectedBoxRev": rev, "expectedContentHash": h,
            "includeFullBox": True,
            "record": {"type": "cell", "name": "HepG2", "p": "P3", "date": "2026-03-01"},
        }, alice)
        show("POST /api/cells/commit → 200 full_box", status, payload)

        status, payload, _ = srv.post("/api/cells/commit", {
            "boxId": "box_pub", "pos": "2-3",
            "expectedBoxRev": rev + 99, "expectedContentHash": "stale",
            "includeFullBox": False,
            "record": {"type": "cell", "name": "X"},
        }, alice)
        show("POST /api/cells/commit → 409（box revision）", status, payload)

        rev, h = srv.box_meta(BIG_BOX_ID := "box_big", alice)
        status, payload, _ = srv.post("/api/cells/commit", {
            "boxId": BIG_BOX_ID, "pos": "4-4",
            "expectedBoxRev": rev, "expectedContentHash": h,
            "includeFullBox": True,
            "record": {"type": "cell", "name": "BIG_NEW", "remark": BIG_BOX_REMARK},
        }, alice)
        show("POST /api/cells/commit → 200 summary_ref（>320KB 容器）", status, payload)

        rev, h = srv.box_meta("box_pub", alice)
        status, payload, _ = srv.post("/api/cells/clear", {
            "boxId": "box_pub", "pos": "1-1",
            "expectedBoxRev": rev, "expectedContentHash": h,
            "includeFullBox": True,
        }, alice)
        show("POST /api/cells/clear → 200", status, payload)

        status, payload, _ = srv.post("/api/logs", {
            "cellChangeLogs": [{
                "at": "2026-11-22T05:30:00.000Z", "action": "take",
                "boxId": "box_pub", "boxName": "公开盒", "folderId": "f_pub",
                "folderPath": "公开柜", "pos": "1-1",
                "before": {"type": "cell", "name": "HepG2_CONTRACT"}, "after": None,
            }],
        }, alice)
        show("POST /api/logs → 200", status, payload)

        status, payload, _ = srv.post("/api/cells/commit", {
            "pos": "1-1",
        }, alice)
        show("POST /api/cells/commit 缺字段 → 400", status, payload)

        status, payload, _ = srv.post("/api/cells/commit", {
            "boxId": "box_pub", "pos": "1-1",
            "expectedBoxRev": "abc", "expectedContentHash": "",
        }, alice)
        show("POST /api/cells/commit expectedBoxRev 非整数 → 400", status, payload)

    return 0


if __name__ == "__main__":
    raise SystemExit(main())
