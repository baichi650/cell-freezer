#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Fully mocked Quark Drive API + OSS endpoint for offline regression tests.

Nothing here talks to the real service: it is an in-process HTTP server that
speaks just enough of the protocol for ``quark_drive.QuarkUploader`` to run:

  GET  /1/clouddrive/file/sort?...          -> list a directory
  POST /1/clouddrive/file                  -> mkdir
  POST /1/clouddrive/file/upload/pre       -> begin upload (or dedup hit)
  POST /1/clouddrive/file/upload/auth      -> part/commit signature
  PUT  /oss/<bucket>/<obj_key>?partNumber= -> multipart part
  POST /oss/<bucket>/<obj_key>?uploadId=   -> complete multipart
  POST /1/clouddrive/file/upload/finish    -> publish the object
  GET  /1/clouddrive/member?...            -> capacity probe

Knobs let a test inject the exact defects: an object that becomes visible late,
a stable size mismatch, a 401, or a missing manifest ordering.
"""
from __future__ import annotations

import json
import threading
import urllib.parse
import xml.etree.ElementTree as ET
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from typing import Any, Dict, List, Optional

#: Fixed fake cookie; obviously synthetic so it can never be mistaken for real.
FAKE_COOKIE = "__pus=fake-pus-value; __puus=fake-puus-value; __kp=fake-kp; __kps=fake-kps"


class MockState:
    def __init__(self) -> None:
        self.lock = threading.RLock()
        self.nodes: Dict[str, Dict[str, Any]] = {}
        self._fid = 100
        #: obj_key -> {"path", "size", "md5", "sha1", "parts": int, "done": bool}
        self.pending: Dict[str, Dict[str, Any]] = {}
        #: published remote object names, in completion order
        self.uploaded: List[str] = []
        self.calls: List[Dict[str, Any]] = []
        # --- fault injection -------------------------------------------------
        #: withhold each new object from listings for this many polls
        self.visible_after_polls = 0
        self.polls_seen: Dict[str, int] = {}
        #: report this size for every object instead of the real one
        self.force_size: Optional[int] = None
        #: answer every API call with this HTTP status code
        self.fail_http: Optional[int] = None
        #: make upload/pre return finish=true (dedup / instant upload path)
        self.dedup = False
        #: whether listings expose md5/sha1 (used to test hash-level verify)
        self.expose_hashes = True
        self.finished_objects: List[str] = []
        self.part_count = 0
        #: multipart chunk size advertised by upload/pre (kept large: see handler)
        self.part_size = 1024 * 1024

    # -------------------------------------------------------------- storage
    def add_dir(self, path: str) -> str:
        parts = [p for p in path.split("/") if p]
        cur: List[str] = []
        fid = "0"
        for name in parts:
            cur.append(name)
            key = "/".join(cur)
            node = self.nodes.get(key)
            if not node:
                self._fid += 1
                node = {"fid": str(self._fid), "type": "dir", "name": name}
                self.nodes[key] = node
            fid = node["fid"]
        return fid

    def put_file(self, path: str, size: int, md5: str = "", sha1: str = "",
                 file_type: str = "file") -> None:
        parent = path.rsplit("/", 1)[0] if "/" in path else ""
        if parent:
            self.add_dir(parent)
        self._fid += 1
        self.nodes[path] = {
            "fid": str(self._fid), "type": file_type,
            "name": path.rsplit("/", 1)[-1], "size": size,
            "md5": md5, "sha1": sha1, "published": True,
        }

    def children(self, fid: str) -> List[Dict[str, Any]]:
        out = []
        for key, node in self.nodes.items():
            parent = key.rsplit("/", 1)[0] if "/" in key else ""
            parent_fid = "0"
            if parent:
                parent_node = self.nodes.get(parent)
                if not parent_node:
                    continue
                parent_fid = parent_node["fid"]
            if parent_fid == str(fid):
                out.append(dict(node, path=key))
        return out

    def path_of_fid(self, fid: str) -> str:
        if str(fid) == "0":
            return ""
        for key, node in self.nodes.items():
            if node.get("fid") == str(fid):
                return key
        return ""

    def resolve(self, path: str) -> Optional[str]:
        return self.nodes.get(path, {}).get("fid")


def make_handler(state: MockState):
    class Handler(BaseHTTPRequestHandler):
        # HTTP/1.0 + explicit close: the uploader opens a fresh connection per
        # call, and keep-alive here only leaks sockets into TIME_WAIT.
        protocol_version = "HTTP/1.0"

        def log_message(self, fmt, *args):
            pass

        def _json(self, payload: Any, status: int = 200) -> None:
            body = json.dumps(payload, ensure_ascii=False).encode("utf-8")
            self.send_response(status)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(body)))
            self.send_header("Connection", "close")
            self.end_headers()
            self.wfile.write(body)

        def _read_body(self) -> bytes:
            length = int(self.headers.get("Content-Length") or 0)
            return self.rfile.read(length) if length else b""

        def _record(self, method: str, path: str, body: Any = None) -> None:
            with state.lock:
                state.calls.append({"method": method, "path": path, "body": body})

        # ------------------------------------------------------------ GET
        def do_GET(self) -> None:
            parsed = urllib.parse.urlsplit(self.path)
            qs = urllib.parse.parse_qs(parsed.query)
            self._record("GET", parsed.path, None)
            if state.fail_http:
                self._json({"ok": False, "message": "injected"}, state.fail_http)
                return
            if parsed.path.endswith("/file/sort"):
                pdir = (qs.get("pdir_fid") or ["0"])[0]
                items = []
                with state.lock:
                    for node in state.children(pdir):
                        if node.get("type") == "file" and not node.get("published", True):
                            node.setdefault("polls", 0)
                            node["polls"] = int(node.get("polls", 0)) + 1
                            if node["polls"] <= state.visible_after_polls:
                                continue
                        item = {
                            "fid": node["fid"],
                            "file_name": node["name"],
                            "file_type": 0 if node["type"] == "dir" else 1,
                            "size": (state.force_size if state.force_size is not None
                                     else node.get("size")),
                        }
                        if state.expose_hashes:
                            item["md5"] = node.get("md5") or None
                            item["sha1"] = node.get("sha1") or None
                        items.append(item)
                self._json({"code": 0, "data": {"list": items,
                                                "_metadata": {"_total": len(items)}}})
                return
            if parsed.path.endswith("/member"):
                self._json({"code": 0, "data": {
                    "total_capacity": 10 * 1024 ** 3,
                    "use_capacity": 1024 ** 3,
                    "nickname": "mock-user",
                }})
                return
            self._json({"code": 0, "data": {}})

        # ----------------------------------------------------------- POST
        def do_POST(self) -> None:
            parsed = urllib.parse.urlsplit(self.path)
            raw = self._read_body()
            try:
                body = json.loads(raw.decode("utf-8")) if raw else None
            except Exception:
                body = None
            self._record("POST", parsed.path, body)
            if state.fail_http:
                self._json({"ok": False, "message": "injected"}, state.fail_http)
                return
            path = parsed.path
            if path.startswith("/oss/"):
                self._complete(parsed, raw)
                return
            if path.endswith("/file"):
                name = (body or {}).get("file_name") or ""
                pdir = str((body or {}).get("pdir_fid") or "0")
                with state.lock:
                    parent_path = state.path_of_fid(pdir)
                    full = f"{parent_path}/{name}" if parent_path else name
                    if full in state.nodes:
                        self._json({"code": 23008, "message": "dir exists"})
                        return
                    fid = state.add_dir(full)
                self._json({"code": 0, "data": {"fid": fid}})
                return
            if path.endswith("/upload/pre"):
                if state.dedup:
                    self._json({"code": 0, "data": {
                        "finish": True, "obj_key": "dedup-obj", "task_id": "dedup-task"}})
                    return
                obj = "obj-%d" % (len(state.pending) + 1)
                with state.lock:
                    state.pending[obj] = {
                        "name": (body or {}).get("file_name") or "",
                        "size": int((body or {}).get("size") or 0),
                        "pdir_fid": str((body or {}).get("pdir_fid") or "0"),
                        "md5": (body or {}).get("md5") or "",
                        "sha1": (body or {}).get("sha1") or "",
                        "parts": 0, "completed": False,
                    }
                self._json({"code": 0, "data": {
                    "upload_id": "up-" + obj, "obj_key": obj, "bucket": "mock-bucket",
                    "upload_url": "http://%s/oss/" % self.headers.get("Host"),
                    "auth_info": "mock-auth-info", "task_id": "task-" + obj,
                    "callback": "mock-callback",
                    # Large parts keep the number of short-lived local sockets low;
                    # Windows reuses ephemeral ports aggressively (WinError 10048).
                    "part_size": state.part_size,
                }})
                return
            if path.endswith("/upload/auth"):
                self._json({"code": 0, "data": {"auth_key": "mock-auth-key"}})
                return
            if path.endswith("/upload/finish"):
                obj = (body or {}).get("obj_key") or ""
                with state.lock:
                    state.finished_objects.append(obj)
                    pending = state.pending.get(obj)
                    if pending and pending.get("completed"):
                        parent_path = state.path_of_fid(pending["pdir_fid"])
                        full = ("%s/%s" % (parent_path, pending["name"])
                                if parent_path else pending["name"])
                        if full not in state.nodes:
                            state.put_file(full, int(pending["size"]),
                                           md5=pending.get("md5") or "",
                                           sha1=pending.get("sha1") or "")
                        state.uploaded.append(pending["name"])
                self._json({"code": 0, "data": {}})
                return
            self._json({"code": 0, "data": {}})

        # ------------------------------------------------------------ PUT
        def do_PUT(self) -> None:
            parsed = urllib.parse.urlsplit(self.path)
            qs = urllib.parse.parse_qs(parsed.query)
            raw = self._read_body()
            self._record("PUT", parsed.path, {"bytes": len(raw)})
            if state.fail_http:
                self._json({"ok": False, "message": "injected"}, state.fail_http)
                return
            obj = parsed.path.rsplit("/", 1)[-1]
            with state.lock:
                pending = state.pending.get(obj)
                if pending is not None:
                    pending["parts"] = int(pending.get("parts") or 0) + 1
                    state.part_count += 1
            self.send_response(200)
            self.send_header("ETag", '"%d"' % len(raw))
            self.send_header("Content-Length", "0")
            self.send_header("Connection", "close")
            self.end_headers()

        # -------------------------------------------------------- internals
        def _complete(self, parsed, raw: bytes) -> None:
            obj = parsed.path.rsplit("/", 1)[-1]
            with state.lock:
                pending = state.pending.get(obj)
                if pending is not None:
                    pending["completed"] = True
            self.send_response(200)
            body = b'{"Status":"OK"}'
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(body)))
            self.send_header("Connection", "close")
            self.end_headers()
            self.wfile.write(body)

    return Handler


class MockQuarkServer:
    """Context manager that points ``quark_drive.API`` at a local mock.

    The uploader always signs OSS requests against
    ``https://{bucket}.{upload_host}``; the mock rewrites only the *transport*
    (scheme + host) so the real signing/part-ordering/finish logic still runs.
    """

    def __init__(self, quark_drive_module) -> None:
        self.q = quark_drive_module
        self.state = MockState()
        self._server: Optional[ThreadingHTTPServer] = None
        self._thread: Optional[threading.Thread] = None
        self._saved_api = None
        self._saved_oss = None
        self.base = ""

    def __enter__(self) -> "MockQuarkServer":
        self._server = ThreadingHTTPServer(("127.0.0.1", 0), make_handler(self.state))
        self._thread = threading.Thread(target=self._server.serve_forever, daemon=True)
        self._thread.start()
        self.base = "http://127.0.0.1:%d" % self._server.server_port
        self._saved_api = self.q.API
        self.q.API = self.base + "/1/clouddrive"

        original_oss = self.q.QuarkUploader._oss_request
        base = self.base

        def rewritten(inner_self, method, url, data=None, headers=None, timeout=None):
            parsed = urllib.parse.urlsplit(url)
            target = base + parsed.path
            if parsed.query:
                target += "?" + parsed.query
            return original_oss(inner_self, method, target, data=data,
                                headers=headers, timeout=timeout)

        self._saved_oss = original_oss
        self.q.QuarkUploader._oss_request = rewritten
        return self

    def __exit__(self, *exc) -> None:
        if self._saved_api is not None:
            self.q.API = self._saved_api
        if self._saved_oss is not None:
            self.q.QuarkUploader._oss_request = self._saved_oss
        if self._server is not None:
            self._server.shutdown()
            self._server.server_close()
        if self._thread is not None:
            self._thread.join(timeout=2)
