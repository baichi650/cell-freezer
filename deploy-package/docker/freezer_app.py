#!/usr/bin/env python3
"""
Freezer desktop launcher with WebView2Window.dll.

- Starts one local HTTP service for the static UI and the inventory API.
- Serves HTML from a local HTTP server.
- Creates a standard WebView2Window.dll top-level window.
"""

from __future__ import annotations

import argparse
import base64
import contextlib
_HAS_WIN32 = False
try:
    import ctypes
    from ctypes import wintypes
    _HAS_WIN32 = True
except (ImportError, AttributeError):
    ctypes = None
    wintypes = None
import functools
import hashlib
import hmac
import json
import logging
import os
import pathlib
import random
import re
import secrets
import shutil
import subprocess
import sys
import tempfile
import threading
import time
import urllib.error
import urllib.parse
import urllib.request

try:
    import quark_drive
except Exception:  # pragma: no cover - module is optional at import time
    quark_drive = None

# Server-side zh->en translation for dynamic labels (folder/box/sample names). The module
# itself imports onnxruntime/tokenizers lazily, so a host without them keeps working and the
# endpoint simply reports "unavailable".
try:
    import translate_service
except Exception:  # pragma: no cover
    translate_service = None
import uuid
from datetime import datetime
from http.cookies import CookieError, SimpleCookie
from http.server import SimpleHTTPRequestHandler, ThreadingHTTPServer
from typing import Any, Dict, Iterable, List, Optional, Tuple

_HAS_WIN32 = bool(_HAS_WIN32 and os.name == "nt")

# Short-lived APK download signatures. The secret lives only in this process;
# restarting the server invalidates outstanding links. A link is only a
# capability to fetch one public APK, never a session credential.
DOWNLOAD_SIGNING_SECRET = os.environ.get("FREEZER_DOWNLOAD_SECRET") or secrets.token_urlsafe(32)
DOWNLOAD_LINK_TTL_SECONDS = 3600


def _load_download_signing_secret(data_root: pathlib.Path) -> str:
    """Load one persistent signing key shared by workers and restarts.

    The environment override wins; otherwise the key lives in the data volume
    with mode 0600. The key is never logged or exposed through the static tree.
    """
    override = str(os.environ.get("FREEZER_DOWNLOAD_SECRET") or "").strip()
    if override:
        return override
    path = pathlib.Path(data_root) / "download_signing_secret"
    try:
        if path.is_file():
            existing = path.read_text(encoding="utf-8").strip()
            if len(existing) >= 32:
                return existing
        path.parent.mkdir(parents=True, exist_ok=True)
        candidate = secrets.token_urlsafe(48)
        try:
            fd = os.open(str(path), os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
        except FileExistsError:
            # Another worker won the race; read its key.
            existing = path.read_text(encoding="utf-8").strip()
            if len(existing) >= 32:
                return existing
            raise
        with os.fdopen(fd, "w", encoding="utf-8") as handle:
            handle.write(candidate + "\n")
        try:
            os.chmod(path, 0o600)
        except OSError:
            pass
        return candidate
    except Exception as exc:
        logging.warning("Cannot persist download signing key, using process-local key: %s", exc)
        return secrets.token_urlsafe(48)

APP_USER_MODEL_ID = "Freezer.WebView2.Desktop"
DEFAULT_HOST = "127.0.0.1"
DEFAULT_UI_PORT = 8362
MAX_BODY_SIZE = 20 * 1024 * 1024
WM_QUIT = 0x0012
WM_CLOSE = 0x0010
WM_APP = 0x8000
WM_TRAYICON = WM_APP + 1
WM_LBUTTONDBLCLK = 0x0203
WM_RBUTTONUP = 0x0205
WM_NULL = 0x0000
WM_NCCALCSIZE = 0x0083
WM_NCHITTEST = 0x0084
WM_NCPAINT = 0x0085
WM_NCACTIVATE = 0x0086
WM_SETICON = 0x0080
ICON_SMALL = 0
ICON_BIG = 1
IMAGE_ICON = 1
LR_LOADFROMFILE = 0x0010
SM_CXICON = 11
SM_CYICON = 12
SM_CXSMICON = 49
SM_CYSMICON = 50
GWLP_WNDPROC = -4
SWP_NOSIZE = 0x0001
SWP_NOMOVE = 0x0002
SWP_NOZORDER = 0x0004
SWP_NOACTIVATE = 0x0010
SWP_FRAMECHANGED = 0x0020
SW_MAXIMIZE = 3
SW_HIDE = 0
SW_SHOWNORMAL = 1
SW_RESTORE = 9
MB_OK = 0x00000000
MB_ICONERROR = 0x00000010
MB_ICONINFORMATION = 0x00000040
MB_TOPMOST = 0x00040000
NIM_ADD = 0x00000000
NIM_DELETE = 0x00000002
NIF_MESSAGE = 0x00000001
NIF_ICON = 0x00000002
NIF_TIP = 0x00000004
MF_STRING = 0x00000000
MF_SEPARATOR = 0x00000800
TPM_LEFTALIGN = 0x0000
TPM_BOTTOMALIGN = 0x0020
TPM_NONOTIFY = 0x0080
TPM_RETURNCMD = 0x0100
TPM_RIGHTBUTTON = 0x0002
CREATE_NO_WINDOW = 0x08000000
STARTF_USESHOWWINDOW = 0x00000001
SW_HIDE_SHOWWINDOW = 0
MANIFEST_FILE = "manifest.json"
BOXES_INDEX_FILE = "boxes_index.json"
BOXES_DIR = "boxes"
ATTACHMENTS_DIR = "attachments"
SHARD_SCHEMA = "freezer-sharded-v1"
FULL_BOX_RESPONSE_THRESHOLD_BYTES = 320 * 1024
ATTACHMENT_SAMPLE_TYPES = {"plasmid", "antibody"}
MCP_PROTOCOL_VERSION = "2025-06-18"
MCP_SESSION_TTL_SECONDS = 30 * 60
MCP_DEFAULT_TOKEN_TTL_DAYS = 0  # MCP tokens never expire; revoke to disable
MCP_SESSIONS: Dict[str, Dict[str, Any]] = {}
MCP_SESSIONS_LOCK = threading.RLock()
#: Serialises the read-validate-write section of the two state write entry
#: points. The server is a ThreadingHTTPServer, so without this two concurrent
#: saves could both validate against the same persisted snapshot. Reused, not a
#: new storage layer: it only narrows the window between check and write.
STATE_WRITE_LOCK = threading.RLock()
MCP_SERVER_NAME = "Freezer Inventory"
MCP_SERVER_VERSION = "2.3.1"
MCP_SAMPLE_FIELDS = (
    "type",
    "name",
    "p",
    "date",
    "sequence",
    "endotoxinFree",
    "concentration",
    "plasmidName",
    "strainName",
    "antibodyManufacturer",
    "antibodyCatalogNumber",
    "antibodySpecies",
    "remark",
)
MCP_LOCATION_FIELDS = (
    "rackPosition",
    "lowtempPosition",
    "h80Position",
    "ln2Position",
)


def utc_now_iso() -> str:
    return time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime())


def datetime_to_timestamp(value: object) -> float:
    text = str(value or "").strip()
    if not text:
        raise ValueError("empty datetime")
    if text.endswith("Z"):
        text = text[:-1] + "+00:00"
    return datetime.fromisoformat(text).timestamp()


def default_local_app_state_dir() -> pathlib.Path:
    local = os.getenv("LOCALAPPDATA")
    base = pathlib.Path(local) if local else (pathlib.Path.home() / "AppData" / "Local")
    return base / "FreezerWebDAV"


def default_server_config_path() -> pathlib.Path:
    env_path = str(os.getenv("FREEZER_SERVER_CONFIG") or "").strip()
    if env_path:
        return pathlib.Path(env_path).expanduser()
    return default_local_app_state_dir() / "server_config.json"


DEFAULT_STANDALONE_ADMIN_PASSWORD_SHA256 = "240be518fabd2724ddb6f04eeb1da5967448d7e831c08c8fa822809f74c720a9"


def ensure_standalone_server_config() -> pathlib.Path:
    """Create the per-user local-server configuration on first desktop launch."""
    config_path = default_server_config_path().expanduser()
    app_dir = config_path.parent.resolve()
    data_root = (app_dir / "data").resolve()
    if not config_path.is_file():
        atomic_write_json(
            config_path,
            {
                "dataRoot": str(data_root),
                "listenHost": "127.0.0.1",
                "listenPort": DEFAULT_UI_PORT,
                "tokenTtlHours": 168,
                "usersFile": str(data_root / "users.json"),
                "logLevel": "INFO",
            },
        )

    normalized = load_server_config(config_path)
    resolved_data_root = pathlib.Path(normalized["dataRoot"]).resolve()
    resolved_data_root.mkdir(parents=True, exist_ok=True)
    users_file = resolved_data_root / "users.json"
    if not users_file.is_file():
        atomic_write_json(
            users_file,
            {
                "tokenTtlHours": 168,
                "users": [
                    {
                        "username": "admin",
                        "passwordSha256": DEFAULT_STANDALONE_ADMIN_PASSWORD_SHA256,
                        "displayName": "Freezer Admin",
                        "role": "admin",
                    }
                ],
            },
        )
    return config_path.resolve()


def atomic_write_json(path: pathlib.Path, payload: object) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    temp_path = path.with_suffix(path.suffix + ".tmp")
    try:
        temp_path.write_text(json.dumps(payload, ensure_ascii=False, indent=2), encoding="utf-8")
        os.replace(temp_path, path)
    finally:
        with contextlib.suppress(Exception):
            if temp_path.exists():
                temp_path.unlink()


def atomic_write_bytes(path: pathlib.Path, payload: bytes) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    temp_path = path.with_suffix(path.suffix + ".tmp")
    try:
        with open(temp_path, "wb") as fh:
            fh.write(payload)
            fh.flush()
            os.fsync(fh.fileno())
        os.replace(temp_path, path)
    finally:
        with contextlib.suppress(Exception):
            if temp_path.exists():
                temp_path.unlink()


def stable_json_text(value: object) -> str:
    return json.dumps(value, ensure_ascii=False, sort_keys=True, separators=(",", ":"))


def fast_hash_text(value: object) -> str:
    text = str(value or "")
    h = 0x811C9DC5
    for char in text:
        h ^= ord(char)
        h = (h * 0x01000193) & 0xFFFFFFFF
    return f"{h:08x}"


def is_auth_failed_status(status: object) -> bool:
    code = int(status or 0)
    return code in (401, 403)


def build_restore_upload_entry(path: str, payload: object, mime_type: str = "application/json; charset=utf-8") -> Dict[str, str]:
    raw = stable_json_text(payload).encode("utf-8")
    return {
        "path": normalize_storage_path(path),
        "mimeType": str(mime_type or "application/octet-stream"),
        "contentBase64": base64.b64encode(raw).decode("ascii"),
    }


class StorageError(RuntimeError):
    """Raised for local storage request handling errors."""


def normalize_storage_path(path: object) -> str:
    """Normalise a relative storage path and drop traversal segments.

    ``.``/``..`` segments never reach the filesystem, and
    ``MountedFsStorage.resolve_path`` still refuses anything that escapes the
    data root, so this is only the first of the two guards.
    """
    text = str(path or "").strip().replace("\\", "/")
    parts = [p for p in text.split("/") if p not in ("", ".", "..")]
    return "/".join(parts)


def normalize_server_config(raw: object, base_dir: Optional[pathlib.Path] = None) -> Dict[str, Any]:
    cfg = raw if isinstance(raw, dict) else {}
    root_text = str(cfg.get("dataRoot") or "").strip()
    if root_text:
        data_root = pathlib.Path(root_text).expanduser()
        if not data_root.is_absolute() and base_dir is not None:
            data_root = (base_dir / data_root).resolve()
    else:
        data_root = pathlib.Path(tempfile.gettempdir()) / "freezer-data"
    users_file = data_root / "users.json"
    return {
        "dataRoot": data_root.resolve(),
        "listenHost": str(cfg.get("listenHost") or cfg.get("host") or DEFAULT_HOST).strip() or DEFAULT_HOST,
        "listenPort": max(0, int(cfg.get("listenPort") or cfg.get("port") or 8362)),
        "tokenTtlHours": max(1, int(cfg.get("tokenTtlHours") or 24 * 7)),
        "usersFile": users_file.resolve(),
        "logLevel": str(cfg.get("logLevel") or "INFO").strip() or "INFO",
    }


def load_server_config(config_path: pathlib.Path) -> Dict[str, Any]:
    path = pathlib.Path(config_path).expanduser()
    if not path.is_file():
        raise FileNotFoundError(f"Server config not found: {path}")
    try:
        raw = json.loads(path.read_text(encoding="utf-8"))
    except json.JSONDecodeError as exc:
        raise ValueError(f"Invalid server config JSON: {path}") from exc
    return normalize_server_config(raw, path.parent.resolve())


class MountedFsStorage:
    backend_name = "mounted_fs"

    def __init__(self, root_dir: pathlib.Path) -> None:
        self.root_dir = pathlib.Path(root_dir).expanduser().resolve()
        # Session-scoped, bounded metadata only. All access uses STATE_WRITE_LOCK.
        self.write_receipts = {}

    def ensure_layout(self) -> None:
        self.root_dir.mkdir(parents=True, exist_ok=True)
        for relative in (BOXES_DIR, ATTACHMENTS_DIR, "logs", "logs/archive", "locks"):
            (self.root_dir / relative).mkdir(parents=True, exist_ok=True)

    def resolve_path(self, relative_path: object) -> pathlib.Path:
        normalized = normalize_storage_path(relative_path)
        if not normalized:
            raise ValueError("Empty storage path")
        target = (self.root_dir / normalized).resolve()
        try:
            target.relative_to(self.root_dir)
        except ValueError as exc:
            raise ValueError(f"Path escapes storage root: {relative_path}") from exc
        return target

    def exists(self, relative_path: object) -> bool:
        try:
            return self.resolve_path(relative_path).exists()
        except Exception:
            return False

    def read_bytes(self, relative_path: object) -> Dict[str, Any]:
        try:
            path = self.resolve_path(relative_path)
        except ValueError as exc:
            return {"ok": False, "status": 400, "message": str(exc)}
        if not path.is_file():
            return {"ok": False, "status": 404, "message": "File not found", "path": str(path)}
        try:
            payload = path.read_bytes()
        except OSError as exc:
            return {"ok": False, "status": 500, "message": f"Read failed: {exc}", "path": str(path)}
        return {"ok": True, "status": 200, "raw": payload, "path": str(path)}

    def read_text(self, relative_path: object) -> Dict[str, Any]:
        result = self.read_bytes(relative_path)
        if not result.get("ok"):
            return result
        try:
            result["content"] = bytes(result.get("raw") or b"").decode("utf-8")
        except UnicodeDecodeError as exc:
            return {"ok": False, "status": 500, "message": f"Decode failed: {exc}", "path": result.get("path")}
        return result

    def read_json(self, relative_path: object) -> Dict[str, Any]:
        result = self.read_text(relative_path)
        if not result.get("ok"):
            return result
        try:
            data = json.loads(str(result.get("content") or ""))
        except json.JSONDecodeError:
            return {"ok": False, "status": 500, "message": "Invalid JSON payload", "path": result.get("path")}
        return {"ok": True, "status": 200, "data": data, "path": result.get("path")}

    def write_bytes(self, relative_path: object, payload: bytes) -> Dict[str, Any]:
        try:
            path = self.resolve_path(relative_path)
            atomic_write_bytes(path, payload)
        except Exception as exc:
            return {"ok": False, "status": 500, "message": f"Write failed: {exc}"}
        return {"ok": True, "status": 200, "path": str(path)}

    def write_text(self, relative_path: object, payload: str) -> Dict[str, Any]:
        return self.write_bytes(relative_path, str(payload or "").encode("utf-8"))

    def write_json(self, relative_path: object, payload: Dict[str, Any]) -> Dict[str, Any]:
        try:
            path = self.resolve_path(relative_path)
            atomic_write_json(path, payload)
        except Exception as exc:
            return {"ok": False, "status": 500, "message": f"Write failed: {exc}"}
        return {"ok": True, "status": 200, "path": str(path)}

    def delete(self, relative_path: object) -> Dict[str, Any]:
        try:
            path = self.resolve_path(relative_path)
        except ValueError as exc:
            return {"ok": False, "status": 400, "message": str(exc)}
        if not path.exists():
            return {"ok": True, "status": 404, "message": "File not found", "path": str(path)}
        try:
            if path.is_dir():
                shutil.rmtree(path)
            else:
                path.unlink()
        except OSError as exc:
            return {"ok": False, "status": 500, "message": f"Delete failed: {exc}", "path": str(path)}
        return {"ok": True, "status": 200, "path": str(path)}


def sanitize_box_file_token(token: object) -> str:
    text = str(token or "").strip()
    if not text:
        return "box"
    parts: List[str] = []
    for ch in text:
        if ch.isalnum() or ch in "._-":
            parts.append(ch)
        else:
            parts.append(f"_{ord(ch):x}_")
    return "".join(parts)


def sanitize_attachment_name(name: object) -> str:
    text = str(name or "").strip()
    if not text:
        return "file.bin"
    text = text.replace("\\", "/")
    text = text.split("/")[-1]
    cleaned = []
    for ch in text:
        if ch.isalnum() or ch in "._-()[]{} ":
            cleaned.append(ch)
        else:
            cleaned.append("_")
    safe = "".join(cleaned).strip(" .")
    return safe or "file.bin"


def build_box_shard_file_name(box_id: object) -> str:
    return f"{BOXES_DIR}/{sanitize_box_file_token(box_id)}.json"


def normalize_box_meta_map(raw: object) -> Dict[str, Dict[str, Any]]:
    out: Dict[str, Dict[str, Any]] = {}
    if not isinstance(raw, dict):
        return out
    for box_id, value in raw.items():
        box_key = str(box_id or "").strip()
        if not box_key or not isinstance(value, dict):
            continue
        box_rev = max(0, int(value.get("boxRev") or value.get("rev") or 0))
        content_hash = str(value.get("contentHash") or "").strip()
        updated_at = str(value.get("updatedAt") or value.get("at") or "").strip()
        file_name = normalize_storage_path(value.get("file") or build_box_shard_file_name(box_key))
        out[box_key] = {
            "boxRev": box_rev,
            "contentHash": content_hash,
            "updatedAt": updated_at,
            "file": file_name or build_box_shard_file_name(box_key),
        }
    return out


def normalize_deleted_boxes_map(raw: object) -> Dict[str, Dict[str, Any]]:
    out: Dict[str, Dict[str, Any]] = {}
    if not isinstance(raw, dict):
        return out
    for box_id, value in raw.items():
        box_key = str(box_id or "").strip()
        if not box_key or not isinstance(value, dict):
            continue
        deleted_at = str(value.get("deletedAt") or value.get("at") or "").strip()
        delete_rev = max(0, int(value.get("deleteRev") or value.get("rev") or 0))
        if not deleted_at or delete_rev < 1:
            continue
        out[box_key] = {"deletedAt": deleted_at, "deleteRev": delete_rev}
    return out


def create_empty_remote_index() -> Dict[str, Any]:
    return {
        "schema": SHARD_SCHEMA,
        "revision": 0,
        "updatedAt": "",
        "folders": {},
        "boxMeta": {},
        "deletedBoxes": {},
        "announcements": [],
    }


def normalize_announcements_list(raw: object) -> List[Dict[str, Any]]:
    if not isinstance(raw, list):
        return []
    out: List[Dict[str, Any]] = []
    for item in raw:
        if not isinstance(item, dict):
            continue
        ann_id = str(item.get("id") or "").strip()
        if not ann_id:
            continue
        level = str(item.get("level") or "info").strip().lower()
        if level not in ("info", "warning", "urgent"):
            level = "info"
        out.append({
            "id": ann_id,
            "title": str(item.get("title") or "未命名公告").strip(),
            "content": str(item.get("content") or "").strip(),
            "level": level,
            "enabled": bool(item.get("enabled", True)),
            "pinned": bool(item.get("pinned", False)),
            "createdAt": str(item.get("createdAt") or "").strip(),
            "updatedAt": str(item.get("updatedAt") or "").strip(),
            "authorUsername": str(item.get("authorUsername") or "").strip(),
        })
    return out


def normalize_remote_manifest(raw: object) -> Optional[Dict[str, Any]]:
    if not isinstance(raw, dict):
        return None
    schema = str(raw.get("schema") or "").strip()
    if schema != SHARD_SCHEMA:
        return None
    revision = max(0, int(raw.get("revision") or 0))
    index_revision = max(0, int(raw.get("indexRevision") or revision))
    index_hash = str(raw.get("indexHash") or "").strip()
    boxes_index_file = normalize_storage_path(raw.get("boxesIndexFile") or BOXES_INDEX_FILE) or BOXES_INDEX_FILE
    updated_at = str(raw.get("updatedAt") or raw.get("at") or "").strip()
    logs = raw.get("logsFiles") if isinstance(raw.get("logsFiles"), dict) else {}
    return {
        "schema": schema,
        "revision": revision,
        "indexRevision": index_revision,
        "indexHash": index_hash,
        "boxesIndexFile": boxes_index_file,
        "updatedAt": updated_at,
        "logsFiles": {
            "cellChange": normalize_storage_path(logs.get("cellChange") or "logs/cell_change_tail.json") or "logs/cell_change_tail.json",
            "sync": normalize_storage_path(logs.get("sync") or "logs/sync_tail.json") or "logs/sync_tail.json",
        },
    }


def normalize_remote_index(raw: object) -> Optional[Dict[str, Any]]:
    if not isinstance(raw, dict):
        return None
    schema = str(raw.get("schema") or "").strip()
    if schema != SHARD_SCHEMA:
        return None
    return {
        "schema": schema,
        "revision": max(0, int(raw.get("revision") or 0)),
        "updatedAt": str(raw.get("updatedAt") or raw.get("at") or "").strip(),
        "folders": raw.get("folders") if isinstance(raw.get("folders"), dict) else {},
        "boxMeta": normalize_box_meta_map(raw.get("boxMeta")),
        "deletedBoxes": normalize_deleted_boxes_map(raw.get("deletedBoxes")),
        "announcements": normalize_announcements_list(raw.get("announcements")),
    }


def normalize_attachment_entry(raw: object) -> Optional[Dict[str, Any]]:
    if not isinstance(raw, dict):
        return None
    path = normalize_storage_path(raw.get("path") or "")
    if not path:
        return None
    name = sanitize_attachment_name(raw.get("name") or pathlib.Path(path).name)
    size = raw.get("size")
    size_int = int(size) if isinstance(size, (int, float)) else None
    mime = str(raw.get("mimeType") or raw.get("contentType") or "application/octet-stream").strip()
    uploaded_at = str(raw.get("uploadedAt") or "").strip() or utc_now_iso()
    return {
        "path": path,
        "name": name,
        "size": max(0, size_int or 0),
        "mimeType": mime or "application/octet-stream",
        "uploadedAt": uploaded_at,
    }


def normalize_attachment_list(raw: object) -> List[Dict[str, Any]]:
    if not isinstance(raw, list):
        return []
    out: List[Dict[str, Any]] = []
    seen: set[str] = set()
    for item in raw:
        normalized = normalize_attachment_entry(item)
        if not normalized:
            continue
        path = normalized["path"]
        if path in seen:
            continue
        seen.add(path)
        out.append(normalized)
    return out


def has_record_content(record: object) -> bool:
    if not isinstance(record, dict):
        return False
    for key in (
        "name",
        "p",
        "date",
        "sequence",
        "endotoxinFree",
        "concentration",
        "antibodyManufacturer",
        "antibodyCatalogNumber",
        "antibodySpecies",
        "plasmidName",
        "strainName",
        "remark",
    ):
        if str(record.get(key) or "").strip():
            return True
    return bool(normalize_attachment_list(record.get("attachments")))


def normalize_vial_record(raw: object) -> Dict[str, Any]:
    record = dict(raw) if isinstance(raw, dict) else {}
    record["type"] = str(record.get("type") or "cell").strip().lower() or "cell"
    record["name"] = str(record.get("name") or "").strip()
    record["p"] = str(record.get("p") or "").strip()
    record["date"] = str(record.get("date") or "").strip()
    record["sequence"] = str(record.get("sequence") or "").strip()
    record["endotoxinFree"] = str(record.get("endotoxinFree") or "").strip()
    record["concentration"] = str(record.get("concentration") or "").strip()
    record["antibodyManufacturer"] = str(
        record.get("antibodyManufacturer")
        or record.get("manufacturer")
        or record.get("company")
        or record.get("companyName")
        or ""
    ).strip()
    record["antibodyCatalogNumber"] = str(
        record.get("antibodyCatalogNumber")
        or record.get("catalogNumber")
        or record.get("catalogNo")
        or record.get("catNo")
        or record.get("sku")
        or ""
    ).strip()
    record["antibodySpecies"] = str(
        record.get("antibodySpecies")
        or record.get("species")
        or record.get("antibodySource")
        or record.get("source")
        or record.get("antibodyStorageTemp")
        or record.get("storageTemp")
        or ""
    ).strip()
    record["plasmidName"] = str(record.get("plasmidName") or "").strip()
    record["strainName"] = str(record.get("strainName") or "").strip()
    record["remark"] = str(record.get("remark") or "").strip()
    record["attachments"] = normalize_attachment_list(record.get("attachments"))
    if record["type"] not in ATTACHMENT_SAMPLE_TYPES:
        record["attachments"] = []
    if record["type"] != "plasmid":
        record["endotoxinFree"] = ""
        record["concentration"] = ""
    if record["type"] != "antibody":
        record["antibodyManufacturer"] = ""
        record["antibodyCatalogNumber"] = ""
        record["antibodySpecies"] = ""
    return record


def normalize_name_text(value: object) -> str:
    return str(value or "").strip()


def ensure_bilingual_name(entity: object, fallback: object = "") -> Dict[str, str]:
    if not isinstance(entity, dict):
        text = normalize_name_text(fallback)
        return {"zh": text, "en": text, "legacy": text}
    legacy = normalize_name_text(entity.get("name") or fallback)
    zh = normalize_name_text(entity.get("nameZh"))
    en = normalize_name_text(entity.get("nameEn"))
    if not zh and legacy:
        zh = legacy
    if not en and legacy:
        en = legacy
    if not zh and en:
        zh = en
    if not en and zh:
        en = zh
    entity["nameZh"] = zh
    entity["nameEn"] = en
    entity["name"] = zh or en or legacy
    return {"zh": zh, "en": en, "legacy": str(entity.get("name") or "")}


def get_display_name(entity: object, lang: str = "zh", fallback: object = "") -> str:
    names = ensure_bilingual_name(entity, fallback)
    if str(lang or "").lower() == "en":
        return names["en"] or names["zh"] or names["legacy"] or normalize_name_text(fallback)
    return names["zh"] or names["en"] or names["legacy"] or normalize_name_text(fallback)


FRIDGE_ALLOWED_TEMPERATURES = (-40, -20, 0, 4)
FRIDGE_LEGACY_TEMPERATURES = {"m40": -40, "m20": -20, "c4": 4}


def _looks_like_h80_label(folder: object) -> bool:
    if not isinstance(folder, dict):
        return False
    text = " ".join(str(folder.get(key) or "") for key in ("name", "nameZh", "nameEn")).casefold()
    return any(token in text for token in ("h80", "卧式", "horizontal", "chest"))


def _normalize_fridge_integer(value: object, minimum: int, maximum: int, fallback: int) -> int:
    if isinstance(value, bool):
        return fallback
    if isinstance(value, float) and not value.is_integer():
        return fallback
    try:
        number = int(value)
    except (TypeError, ValueError):
        return fallback
    return max(minimum, min(maximum, number))


def _normalize_fridge_temperature(value: object, fallback: int = -20) -> int:
    if isinstance(value, bool):
        return fallback if fallback in FRIDGE_ALLOWED_TEMPERATURES else -20
    if isinstance(value, float) and not value.is_integer():
        return fallback if fallback in FRIDGE_ALLOWED_TEMPERATURES else -20
    try:
        number = int(value)
    except (TypeError, ValueError):
        number = fallback
    return number if number in FRIDGE_ALLOWED_TEMPERATURES else (fallback if fallback in FRIDGE_ALLOWED_TEMPERATURES else -20)


def normalize_fridge_folder_metadata(folder: object, folder_id: object = None) -> Dict[str, Any]:
    """Canonicalize refrigerator metadata while leaving ordinary folders intact."""
    current = dict(folder) if isinstance(folder, dict) else {}
    raw_spec = str(current.get("fridgeSpec") or "").strip().lower()
    display_type = str(current.get("displayType") or "").strip().lower()
    if str(folder_id or "").strip() == "default" and not raw_spec:
        display_type = "fridge"
        current["displayType"] = "fridge"
    explicit_spec = raw_spec in {"m80", "h80", "lowtemp", "ln2", "m40", "m20", "c4"}
    if display_type not in ("", "fridge") and explicit_spec:
        raw_spec = ""
    legacy_temperature = FRIDGE_LEGACY_TEMPERATURES.get(raw_spec)
    if raw_spec == "m80":
        canonical_spec = "h80" if _looks_like_h80_label(current) else "m80"
    elif raw_spec == "h80":
        canonical_spec = "h80"
    elif raw_spec == "lowtemp" or legacy_temperature is not None:
        canonical_spec = "lowtemp"
    elif raw_spec == "ln2":
        canonical_spec = "ln2"
    elif display_type == "fridge":
        canonical_spec = "h80" if _looks_like_h80_label(current) else "m80"
    else:
        canonical_spec = None

    if canonical_spec is not None:
        current["displayType"] = "fridge"
        current["fridgeSpec"] = canonical_spec
        tier_count = _normalize_fridge_integer(current.get("tierCount"), 1, 12, 4)
        if canonical_spec == "m80":
            current["tierCount"] = tier_count
            current.pop("fridgeTemperature", None)
            current.pop("fridgeZones", None)
        elif canonical_spec == "h80":
            current.pop("fridgeTemperature", None)
            current.pop("fridgeZones", None)
            drawers = _normalize_fridge_integer(current.get("h80Drawers"), 1, 20, 6)
            current["h80Drawers"] = drawers
            current["tierCount"] = drawers
            default_slots = _normalize_fridge_integer(current.get("h80SlotCount"), 1, 40, 10)
            current["h80SlotCount"] = default_slots
            raw_slots = current.get("h80DrawerSlots")
            if isinstance(raw_slots, list):
                cleaned_slots = [
                    _normalize_fridge_integer(slot, 1, 40, default_slots)
                    for slot in raw_slots
                    if not isinstance(slot, bool)
                ][:20]
                if cleaned_slots:
                    current["h80DrawerSlots"] = cleaned_slots
                else:
                    current.pop("h80DrawerSlots", None)
            else:
                current.pop("h80DrawerSlots", None)
        elif canonical_spec == "ln2":
            current.pop("fridgeTemperature", None)
            current.pop("fridgeZones", None)
            current.pop("tierCount", None)
        else:
            fallback_temperature = legacy_temperature if legacy_temperature is not None else -20
            temperature = _normalize_fridge_temperature(current.get("fridgeTemperature"), fallback_temperature)
            current["fridgeTemperature"] = temperature
            zones = normalize_fridge_zones(current.get("fridgeZones"))
            if not zones:
                zones = [{
                    "id": "zone-main",
                    "name": "冷冻区",
                    "temperature": temperature,
                    "tierCount": tier_count,
                    "split": False,
                }]
            current["fridgeZones"] = zones
            current["tierCount"] = _normalize_fridge_integer(
                sum(int(zone.get("tierCount") or 1) for zone in zones), 1, 12, tier_count
            )

    if "fridgeZoneId" in current:
        zone_id = str(current.get("fridgeZoneId") or "").strip()
        if zone_id:
            current["fridgeZoneId"] = zone_id
        else:
            current.pop("fridgeZoneId", None)
    if "tierIndex" in current:
        tier_index = current.get("tierIndex")
        if isinstance(tier_index, bool) or (isinstance(tier_index, float) and not tier_index.is_integer()):
            current.pop("tierIndex", None)
        else:
            try:
                tier_index = int(tier_index)
            except (TypeError, ValueError):
                current.pop("tierIndex", None)
            else:
                if not 1 <= tier_index <= 12:
                    current.pop("tierIndex", None)
                else:
                    current["tierIndex"] = tier_index
    if "ln2SlotCount" in current:
        current["ln2SlotCount"] = _normalize_fridge_integer(current.get("ln2SlotCount"), 1, 40, 6)
    return current


def normalize_folder_map(raw: object) -> Dict[str, Dict[str, Any]]:
    out: Dict[str, Dict[str, Any]] = {}
    if not isinstance(raw, dict):
        raw = {}
    for folder_id, folder in raw.items():
        key = str(folder_id or "").strip()
        if not key:
            continue
        current = dict(folder) if isinstance(folder, dict) else {"name": key}
        current["parentId"] = str(current.get("parentId") or "").strip() or None
        current["visibility"] = str(current.get("visibility") or "public").strip()
        current["ownerUsername"] = str(current.get("ownerUsername") or "").strip()
        so_val = current.get("sortOrder")
        if isinstance(so_val, (int, float)) and not isinstance(so_val, bool):
            current["sortOrder"] = int(so_val)
        elif "sortOrder" in current:
            del current["sortOrder"]
        if "rackPosition" in current:
            rack_position = normalize_drawer_rack_position(current.get("rackPosition"))
            if rack_position is None:
                current.pop("rackPosition", None)
            else:
                current["rackPosition"] = rack_position
        if "h80DrawerPosition" in current:
            h80_drawer_position = normalize_h80_drawer_position(current.get("h80DrawerPosition"))
            if h80_drawer_position is None:
                current.pop("h80DrawerPosition", None)
            else:
                current["h80DrawerPosition"] = h80_drawer_position
        current = normalize_fridge_folder_metadata(current, key)
        ensure_bilingual_name(current, key)
        out[key] = current
    if "default" not in out:
        out["default"] = {
            "name": "默认位置", "nameZh": "默认位置", "nameEn": "Default",
            "parentId": None, "visibility": "public", "ownerUsername": "",
            "displayType": "fridge", "fridgeSpec": "m80", "tierCount": 4,
        }
    ensure_bilingual_name(out["default"], "default")
    out["default"]["parentId"] = None
    return out


def normalize_h80_position(raw: object) -> Optional[Dict[str, Any]]:
    if not isinstance(raw, dict):
        return None
    fridge_id = str(raw.get("fridgeId") or "").strip()
    drawer_index = raw.get("drawerIndex")
    slot_index = raw.get("slotIndex")
    if not fridge_id or isinstance(drawer_index, bool) or isinstance(slot_index, bool):
        return None
    if isinstance(drawer_index, float) and not drawer_index.is_integer():
        return None
    if isinstance(slot_index, float) and not slot_index.is_integer():
        return None
    try:
        di = int(drawer_index)
        si = int(slot_index)
    except (TypeError, ValueError):
        return None
    if di < 0 or si < 0:
        return None
    return {"fridgeId": fridge_id, "drawerIndex": di, "slotIndex": si}


def normalize_h80_drawer_position(raw: object) -> Optional[Dict[str, Any]]:
    if not isinstance(raw, dict):
        return None
    fridge_id = str(raw.get("fridgeId") or "").strip()
    drawer_index = raw.get("drawerIndex")
    if not fridge_id or isinstance(drawer_index, bool):
        return None
    if isinstance(drawer_index, float) and not drawer_index.is_integer():
        return None
    try:
        drawer_index = int(drawer_index)
    except (TypeError, ValueError):
        return None
    if drawer_index < 0:
        return None
    return {"fridgeId": fridge_id, "drawerIndex": drawer_index}


def normalize_rack_position(raw: object) -> Optional[Dict[str, Any]]:
    if not isinstance(raw, dict):
        return None
    fridge_id = raw.get("fridgeId")
    drawer_id = raw.get("drawerId")
    rack_id = raw.get("rackId")
    drawer_index = raw.get("drawerIndex")
    slot_index = raw.get("slotIndex")
    if fridge_id and drawer_id and rack_id and drawer_index is not None:
        try:
            di = int(drawer_index)
            si = int(slot_index)
        except (TypeError, ValueError):
            return None
        if di < 0 or si < 0:
            return None
        return {"fridgeId": str(fridge_id), "drawerId": str(drawer_id), "rackId": str(rack_id), "drawerIndex": di, "slotIndex": si}
    if slot_index is not None and (rack_index := raw.get("rackIndex")) is not None:
        try:
            ri = int(rack_index)
            si = int(slot_index)
        except (TypeError, ValueError):
            return None
        if ri < 0 or si < 0:
            return None
        return {"rackIndex": ri, "slotIndex": si}
    return None


def normalize_lowtemp_position(raw: object) -> Optional[Dict[str, Any]]:
    if not isinstance(raw, dict):
        return None
    fridge_id = str(raw.get("fridgeId") or "").strip()
    zone_id = str(raw.get("zoneId") or "").strip()
    layer_id = str(raw.get("layerId") or "").strip()
    drawer_index = raw.get("drawerIndex")
    order = raw.get("order")
    if not fridge_id or not zone_id or not layer_id:
        return None
    if isinstance(drawer_index, bool) or isinstance(order, bool):
        return None
    if isinstance(drawer_index, float) and not drawer_index.is_integer():
        return None
    if isinstance(order, float) and not order.is_integer():
        return None
    try:
        drawer_index = int(drawer_index)
        order = int(order)
    except (TypeError, ValueError):
        return None
    if drawer_index < 0 or order < 0:
        return None
    return {
        "fridgeId": fridge_id,
        "zoneId": zone_id,
        "layerId": layer_id,
        "drawerIndex": drawer_index,
        "order": order,
    }


def normalize_ln2_position(raw: object) -> Optional[Dict[str, Any]]:
    if not isinstance(raw, dict):
        return None
    fridge_id = str(raw.get("fridgeId") or "").strip()
    rack_id = str(raw.get("rackId") or "").strip()
    slot_index = raw.get("slotIndex")
    if not fridge_id or not rack_id or isinstance(slot_index, bool):
        return None
    if isinstance(slot_index, float) and not slot_index.is_integer():
        return None
    try:
        slot_index = int(slot_index)
    except (TypeError, ValueError):
        return None
    if slot_index < 0:
        return None
    return {"fridgeId": fridge_id, "rackId": rack_id, "slotIndex": slot_index}


def normalize_fridge_zones(raw: object) -> List[Dict[str, Any]]:
    if not isinstance(raw, list):
        return []
    zones: List[Dict[str, Any]] = []
    used_ids = set()
    remaining_tiers = 12
    for index, item in enumerate(raw[:12]):
        if remaining_tiers <= 0:
            break
        if not isinstance(item, dict):
            continue
        zone_id = str(item.get("id") or f"zone-{index + 1}").strip() or f"zone-{index + 1}"
        if zone_id in used_ids:
            zone_id = f"{zone_id}-{index + 1}"
        used_ids.add(zone_id)
        name = str(item.get("name") or f"温区 {index + 1}").strip() or f"温区 {index + 1}"
        raw_temperature = item.get("temperature")
        if isinstance(raw_temperature, bool) or (isinstance(raw_temperature, float) and not raw_temperature.is_integer()):
            temperature = -20
        else:
            try:
                temperature = int(raw_temperature)
            except (TypeError, ValueError):
                temperature = -20
        if temperature not in (-40, -20, 0, 4):
            temperature = -20
        raw_tier_count = item.get("tierCount") or 1
        if isinstance(raw_tier_count, bool) or (isinstance(raw_tier_count, float) and not raw_tier_count.is_integer()):
            tier_count = 1
        else:
            try:
                tier_count = int(raw_tier_count)
            except (TypeError, ValueError):
                tier_count = 1
        tier_count = max(1, min(remaining_tiers, tier_count))
        zones.append({
            "id": zone_id,
            "name": name,
            "temperature": temperature,
            "tierCount": tier_count,
            "split": bool(item.get("split") is True or item.get("split") == "true"),
        })
        remaining_tiers -= tier_count
    return zones


def normalize_drawer_rack_position(raw: object) -> Optional[Dict[str, Any]]:
    if not isinstance(raw, dict):
        return None
    fridge_id = raw.get("fridgeId")
    drawer_id = raw.get("drawerId")
    rack_id = raw.get("rackId")
    drawer_index = raw.get("drawerIndex")
    if not fridge_id or not drawer_id or not rack_id:
        return None
    try:
        di = int(drawer_index)
    except (TypeError, ValueError):
        return None
    if di < 0 or raw.get("slotIndex") is not None:
        return None
    return {"fridgeId": str(fridge_id), "drawerId": str(drawer_id), "rackId": str(rack_id), "drawerIndex": di}


def summarize_box_payload(box_id: str, box_payload: Dict[str, Any], meta: Optional[Dict[str, Any]] = None) -> Dict[str, Any]:
    box = dict(box_payload or {})
    ensure_bilingual_name(box, box_id)
    rows = max(1, int(box.get("rows") or 8))
    cols = max(1, int(box.get("cols") or 12))
    vials = box.get("vials") if isinstance(box.get("vials"), dict) else {}
    sample_count = 0
    attachment_count = 0
    for vial in vials.values():
        record = normalize_vial_record(vial)
        if record.get("name"):
            sample_count += 1
        attachment_count += len(normalize_attachment_list(record.get("attachments")))
    capacity = rows * cols
    empty_count = max(0, capacity - sample_count)
    row_labels = box.get("rowLabels") if isinstance(box.get("rowLabels"), list) else None
    col_labels = box.get("colLabels") if isinstance(box.get("colLabels"), list) else None
    rack_position = normalize_rack_position(box.get("rackPosition"))
    meta_row = meta if isinstance(meta, dict) else {}
    row = {
        "id": str(box_id or "").strip(),
        "name": str(box.get("name") or box_id),
        "nameZh": str(box.get("nameZh") or box.get("name") or box_id),
        "nameEn": str(box.get("nameEn") or box.get("name") or box_id),
        "folderId": str(box.get("folderId") or "default"),
        "rows": rows,
        "cols": cols,
        "sampleCount": sample_count,
        "emptyCount": empty_count,
        "capacity": capacity,
        "attachmentCount": attachment_count,
        "updatedAt": str(meta_row.get("updatedAt") or ""),
        "boxRev": max(0, int(meta_row.get("boxRev") or 0)),
        "contentHash": str(meta_row.get("contentHash") or ""),
        "file": str(meta_row.get("file") or build_box_shard_file_name(box_id)),
        "rowLabels": row_labels,
        "colLabels": col_labels,
        "visibility": str(box.get("visibility") or "public").strip(),
        "ownerUsername": str(box.get("ownerUsername") or "").strip(),
    }
    if rack_position is not None:
        row["rackPosition"] = rack_position
    lowtemp_position = normalize_lowtemp_position(box.get("lowtempPosition"))
    if lowtemp_position is not None:
        row["lowtempPosition"] = lowtemp_position
    h80_position = normalize_h80_position(box.get("h80Position"))
    if h80_position is not None:
        row["h80Position"] = h80_position
    ln2_position = normalize_ln2_position(box.get("ln2Position"))
    if ln2_position is not None:
        row["ln2Position"] = ln2_position
    return row


def build_folder_summaries(folder_map: Dict[str, Dict[str, Any]], box_summaries: List[Dict[str, Any]]) -> List[Dict[str, Any]]:
    normalized = normalize_folder_map(folder_map)
    stats: Dict[str, Dict[str, int]] = {fid: {"totalBoxes": 0, "totalCapacity": 0, "totalSamples": 0} for fid in normalized}
    children: Dict[Optional[str], List[str]] = {}
    for fid, folder in normalized.items():
        parent_id = folder.get("parentId") if isinstance(folder.get("parentId"), str) else None
        children.setdefault(parent_id, []).append(fid)
    for box in box_summaries:
        fid = str(box.get("folderId") or "default")
        if fid not in stats:
            stats[fid] = {"totalBoxes": 0, "totalCapacity": 0, "totalSamples": 0}
        stats[fid]["totalBoxes"] += 1
        stats[fid]["totalCapacity"] += max(0, int(box.get("capacity") or 0))
        stats[fid]["totalSamples"] += max(0, int(box.get("sampleCount") or 0))

    aggregated: Dict[str, Dict[str, int]] = {}

    def walk(folder_id: str) -> Dict[str, int]:
        total = dict(stats.get(folder_id, {"totalBoxes": 0, "totalCapacity": 0, "totalSamples": 0}))
        for child_id in children.get(folder_id, []):
            child_total = walk(child_id)
            total["totalBoxes"] += child_total["totalBoxes"]
            total["totalCapacity"] += child_total["totalCapacity"]
            total["totalSamples"] += child_total["totalSamples"]
        aggregated[folder_id] = total
        return total

    for root_id in children.get(None, []):
        walk(root_id)
    if "default" in normalized and "default" not in aggregated:
        walk("default")

    rows: List[Dict[str, Any]] = []
    for fid, folder in normalized.items():
        info = aggregated.get(fid) or stats.get(fid) or {"totalBoxes": 0, "totalCapacity": 0, "totalSamples": 0}
        row = {
            "id": fid,
            "name": str(folder.get("name") or fid),
            "nameZh": str(folder.get("nameZh") or folder.get("name") or fid),
            "nameEn": str(folder.get("nameEn") or folder.get("name") or fid),
            "parentId": folder.get("parentId"),
            "totalBoxes": int(info.get("totalBoxes") or 0),
            "totalCapacity": int(info.get("totalCapacity") or 0),
            "totalSamples": int(info.get("totalSamples") or 0),
            "visibility": folder.get("visibility", "public"),
            "ownerUsername": folder.get("ownerUsername", ""),
        }
        sort_val = folder.get("sortOrder")
        if sort_val is not None:
            row["sortOrder"] = sort_val
        for custom_key in (
            "displayType",
            "fridgeSpec",
            "fridgeTemperature",
            "fridgeZones",
            "fridgeZoneId",
            "tierCount",
            "tierIndex",
            "h80Drawers",
            "h80SlotCount",
            "h80DrawerSlots",
            "h80DrawerPosition",
            "rackSlots",
            "rackDrawerRows",
            "rackDrawerCols",
            "rackDrawerBoxCount",
            "rackDrawerColCounts",
            "ln2SlotCount",
        ):
            if folder.get(custom_key) is not None:
                row[custom_key] = folder.get(custom_key)
        rack_position = normalize_drawer_rack_position(folder.get("rackPosition"))
        if rack_position is not None:
            row["rackPosition"] = rack_position
        rows.append(row)
    rows.sort(key=lambda item: (0 if str(item.get("id")) == "default" else 1, get_display_name(item, "zh", item.get("id"))))
    return rows


def build_box_detail_dict(box_id: str, summary: Dict[str, Any], box_payload: Dict[str, Any]) -> Dict[str, Any]:
    row = {
        "id": box_id,
        "name": summary.get("name"),
        "nameZh": summary.get("nameZh"),
        "nameEn": summary.get("nameEn"),
        "folderId": summary.get("folderId"),
        "rows": summary.get("rows"),
        "cols": summary.get("cols"),
        "rowLabels": summary.get("rowLabels"),
        "colLabels": summary.get("colLabels"),
        "vials": box_payload.get("vials") if isinstance(box_payload.get("vials"), dict) else {},
        "visibility": str(box_payload.get("visibility") or "public").strip(),
        "ownerUsername": str(box_payload.get("ownerUsername") or "").strip(),
    }
    rack_position = normalize_rack_position(box_payload.get("rackPosition"))
    if rack_position is not None:
        row["rackPosition"] = rack_position
    lowtemp_position = normalize_lowtemp_position(box_payload.get("lowtempPosition"))
    if lowtemp_position is not None:
        row["lowtempPosition"] = lowtemp_position
    h80_position = normalize_h80_position(box_payload.get("h80Position"))
    if h80_position is not None:
        row["h80Position"] = h80_position
    ln2_position = normalize_ln2_position(box_payload.get("ln2Position"))
    if ln2_position is not None:
        row["ln2Position"] = ln2_position
    sort_val = box_payload.get("sortOrder")
    if isinstance(sort_val, (int, float)) and not isinstance(sort_val, bool):
        row["sortOrder"] = int(sort_val)
    return row


def build_index_hash(index_payload: Dict[str, Any]) -> str:
    normalized = {
        "schema": str(index_payload.get("schema") or ""),
        "folders": index_payload.get("folders") if isinstance(index_payload.get("folders"), dict) else {},
        "boxMeta": normalize_box_meta_map(index_payload.get("boxMeta")),
        "deletedBoxes": normalize_deleted_boxes_map(index_payload.get("deletedBoxes")),
        "announcements": index_payload.get("announcements") if isinstance(index_payload.get("announcements"), list) else [],
    }
    return fast_hash_text(stable_json_text(normalized))


def compute_box_content_hash(box_id: str, box_payload: Dict[str, Any], vial_updated_at: Dict[str, str]) -> str:
    value = {
        "boxId": str(box_id or ""),
        "box": box_payload if isinstance(box_payload, dict) else {},
        "vialUpdatedAt": vial_updated_at if isinstance(vial_updated_at, dict) else {},
    }
    return fast_hash_text(stable_json_text(value))



DEFAULT_PERMISSIONS = {
    "userCanCreateBox": True,
    "userCanRenameBox": True,
    "userCanMoveBox": True,
    "userCanDeleteBox": True,
    "userCanCreateFolder": False,
    "userCanRenameFolder": False,
    "userCanDeleteFolder": False,
    "userCanImportData": False,
    "userCanExportData": False,
    "userCanManageLogs": False,
    "userCanViewAllLogs": False,
    "userCanManageBackup": False,
    "userCanMakePrivateFolder": False,
    "userCanMakePrivateBox": False,
    "userCanMoveFolder": False,
}

# --- folder/box visibility: public -> private is the only gated direction ---
#: Converting a public item to private (or creating a new private item) needs
#: this switch.  Publishing one's OWN private item back to public is always
#: allowed, so that direction carries no permission key at all.
VIS_MAKE_PRIVATE_FOLDER = "userCanMakePrivateFolder"
VIS_MAKE_PRIVATE_BOX = "userCanMakePrivateBox"
#: Older switch names -> the new make-private switch they granted.  A stored
#: grant under any of these names is folded into the make-private switch of the
#: same kind when the config is loaded, so an existing legal workflow keeps
#: working.  Publishing is now always allowed, so no name maps to a publish
#: switch.
VIS_LEGACY_ALIASES = {
    "userCanCreatePrivateFolder": VIS_MAKE_PRIVATE_FOLDER,
    "userCanCreatePrivateBox": VIS_MAKE_PRIVATE_BOX,
    "userCanChangeFolderVisibility": VIS_MAKE_PRIVATE_FOLDER,
    "userCanChangeBoxVisibility": VIS_MAKE_PRIVATE_BOX,
}
_VIS_KINDS = {
    "folder": (VIS_MAKE_PRIVATE_FOLDER,),
    "box": (VIS_MAKE_PRIVATE_BOX,),
}
#: The ancestor field that determines a record's parent, by explicit kind.  Never
#: inferred from whether the payload happens to contain ``folderId``.
_VIS_PARENT_KEY = {"folder": "parentId", "box": "folderId"}


def coerce_permission_flag(raw: object) -> Optional[bool]:
    """Canonical permission value: a real boolean, or nothing.

    Strings (including "false"/"true") are rejected so a client cannot smuggle a
    grant through a text form field; callers drop the None entries.
    """
    if isinstance(raw, bool):
        return raw
    return None


def normalize_visibility_value(raw: object) -> str:
    """Any stored value other than "private" is public."""
    return "private" if str(raw or "").strip().lower() == "private" else "public"


def effective_visibility(visibility: object, owner: object, parents: object) -> tuple:
    """Effective (visibility, owner) of an item given its persisted parent chain.

    ``parents`` is the ordered ancestor list, nearest parent first.  The
    effective privacy is sticky: an item inside a private subtree stays private
    even if its own record says public, so "move under a private parent" cannot
    be used to hide something, and it can never be *read* as public either.
    """
    vis = normalize_visibility_value(visibility)
    own = str(owner or "").strip()
    if vis == "private":
        return "private", own
    for parent in parents or ():
        if not isinstance(parent, dict):
            continue
        if normalize_visibility_value(parent.get("visibility")) != "private":
            continue
        return "private", str(parent.get("ownerUsername") or "").strip()
    return "public", ""


def vis_kind_permissions(permissions: object, kind: str) -> bool:
    """Resolve the make-private switch for ``kind`` ("folder" or "box").

    Only the public -> private direction is gated.  Publishing one's own
    private item is always permitted, so it is not represented here.  Legacy
    switch names are folded into the new key when the config is loaded.
    """
    make_key = _VIS_KINDS[kind][0]
    perms = permissions if isinstance(permissions, dict) else {}
    return bool(perms.get(make_key))


def permission_can(permissions: object, key: str) -> bool:
    """True when ``permissions`` grants ``key``."""
    perms = permissions if isinstance(permissions, dict) else {}
    for kind in ("folder", "box"):
        if key == _VIS_KINDS[kind][0]:
            return vis_kind_permissions(perms, kind)
    return perms.get(key) is True


class MiniProgramAuthStore:
    def __init__(self, config_path: pathlib.Path, session_path: pathlib.Path, default_ttl_hours: int = 24 * 7) -> None:
        self._config_path = config_path
        self._session_path = session_path
        self._lock = threading.RLock()
        self._token_ttl_hours = max(1, int(default_ttl_hours or 24 * 7))
        self._users: List[Dict[str, Any]] = []
        self._sessions: Dict[str, Dict[str, Any]] = {}
        self._browser_sessions: Dict[str, Dict[str, Any]] = {}
        self._permissions: Dict[str, bool] = {}
        #: Permission keys the stored config (or an explicit admin update)
        #: actually set.  ``_permissions`` is merged with DEFAULT_PERMISSIONS, so
        #: membership alone cannot tell "configured false" from "defaulted".
        self._explicit_permission_keys: set = set()
        self._load_config()
        self._load_sessions()

    def _load_config(self) -> None:
        payload: Optional[Dict[str, Any]] = None
        env_json = str(os.getenv("FREEZER_MINI_USERS_JSON") or "").strip()
        if env_json:
            logging.info("FREEZER_MINI_USERS_JSON is set, %s will be ignored", self._config_path)
            try:
                raw = json.loads(env_json)
                payload = raw if isinstance(raw, dict) else {"users": raw}
            except Exception:
                logging.warning("Invalid FREEZER_MINI_USERS_JSON")
        elif self._config_path.is_file():
            try:
                raw = json.loads(self._config_path.read_text(encoding="utf-8"))
                payload = raw if isinstance(raw, dict) else {}
            except Exception:
                logging.warning("Cannot read mini program auth config: %s", self._config_path)
        else:
            env_user = str(os.getenv("FREEZER_MINI_USERNAME") or "").strip()
            env_pass = str(os.getenv("FREEZER_MINI_PASSWORD") or "")
            if env_user and env_pass:
                payload = {"users": [{"username": env_user, "password": env_pass, "displayName": env_user, "role": "admin"}]}

        rows = payload.get("users") if isinstance(payload, dict) else []
        parsed: List[Dict[str, Any]] = []
        if isinstance(rows, list):
            for item in rows:
                if not isinstance(item, dict):
                    continue
                username = str(item.get("username") or "").strip()
                if not username:
                    continue
                parsed.append(
                    {
                        "username": username,
                        "password": str(item.get("password") or ""),
                        "passwordSha256": str(item.get("passwordSha256") or "").strip().lower(),
                        "displayName": str(item.get("displayName") or username).strip() or username,
                        "disabled": bool(item.get("disabled", False)),
                        "role": str(item.get("role") or "user").strip().lower(),
                    }
                )
        self._users = parsed
        loaded: Dict[str, bool] = {}
        if isinstance(payload, dict):
            try:
                self._token_ttl_hours = max(1, int(payload.get("tokenTtlHours") or self._token_ttl_hours))
            except Exception:
                self._token_ttl_hours = 24 * 7
            perms_raw = payload.get("permissions")
            if isinstance(perms_raw, dict):
                for key, val in perms_raw.items():
                    if key in DEFAULT_PERMISSIONS:
                        loaded[key] = bool(val)
                # Fold a stored legacy grant into the make-private switch;
                # an explicit new key in the same file always wins.
                for old_key, new_key in VIS_LEGACY_ALIASES.items():
                    if bool(perms_raw.get(old_key)) and new_key not in loaded:
                        loaded[new_key] = True
        self._permissions = {**DEFAULT_PERMISSIONS, **loaded}
        self._explicit_permission_keys = set(loaded.keys())

    def _load_sessions(self) -> None:
        if not self._session_path.is_file():
            return
        try:
            raw = json.loads(self._session_path.read_text(encoding="utf-8"))
        except Exception:
            logging.warning("Cannot read mini program session store: %s", self._session_path)
            return
        rows = raw.get("sessions") if isinstance(raw, dict) else []
        if not isinstance(rows, list):
            return
        now = time.time()
        for item in rows:
            if not isinstance(item, dict):
                continue
            token = str(item.get("token") or "").strip()
            username = str(item.get("username") or "").strip()
            expires_at = str(item.get("expiresAt") or "").strip()
            if not token or not username or not expires_at:
                continue
            try:
                expires_ts = datetime_to_timestamp(expires_at)
            except Exception:
                continue
            if expires_ts <= now:
                continue
            self._sessions[token] = {
                "token": token,
                "username": username,
                "displayName": str(item.get("displayName") or username).strip() or username,
                "role": str(item.get("role") or "user").strip().lower(),
                "createdAt": str(item.get("createdAt") or "").strip() or utc_now_iso(),
                "expiresAt": expires_at,
            }
            browser_key = item.get("browserSession")
            if isinstance(browser_key, str):
                self._sessions[token]["browserSession"] = browser_key
        browser_rows = raw.get("browserSessions")
        if isinstance(browser_rows, dict):
            for key, item in browser_rows.items():
                if not isinstance(item, dict) or not re.fullmatch(r"[0-9a-f]{64}", key):
                    continue
                try:
                    valid = datetime_to_timestamp(str(item.get("expiresAt") or "")) > now
                except (TypeError, ValueError):
                    valid = False
                if valid and item.get("username"):
                    self._browser_sessions[key] = item

    def _persist_sessions_locked(self) -> None:
        now = time.time()
        self._browser_sessions = {key: item for key, item in self._browser_sessions.items()
                                  if datetime_to_timestamp(item["expiresAt"]) > now}
        atomic_write_json(self._session_path, {"sessions": list(self._sessions.values()),
                                              "browserSessions": self._browser_sessions})

    def is_configured(self) -> bool:
        with self._lock:
            return bool(self._users)

    def auth_summary(self) -> Dict[str, Any]:
        with self._lock:
            return {
                "configured": bool(self._users),
                "userCount": len(self._users),
                "tokenTtlHours": int(self._token_ttl_hours),
                "adminCount": sum(1 for u in self._users if u.get("role") == "admin"),
            }

    def _save_config_locked(self) -> None:
        payload = {
            "tokenTtlHours": self._token_ttl_hours,
            # Persist only what the config actually configured (plus explicit
            # admin updates): writing the merged defaults would turn an
            # unconfigured legacy grant into a permanent false.
            "permissions": self.persisted_permissions(),
            "users": [
                {
                    "username": u["username"],
                    "passwordSha256": u["passwordSha256"],
                    "displayName": u["displayName"],
                    "disabled": u.get("disabled", False),
                    "role": u.get("role", "user"),
                }
                for u in self._users
            ],
        }
        atomic_write_json(self._config_path, payload)

    def list_users(self) -> List[Dict[str, Any]]:
        with self._lock:
            return [
                {
                    "username": u["username"],
                    "displayName": u["displayName"],
                    "disabled": u.get("disabled", False),
                    "role": u.get("role", "user"),
                    "hasPassword": bool(u["passwordSha256"]),
                }
                for u in self._users
            ]

    def create_user(self, username: str, password: str, display_name: str = "", role: str = "user") -> Dict[str, Any]:
        uname = str(username or "").strip()
        if not uname:
            return {"ok": False, "message": "Username is required"}
        pwd = str(password or "")
        if len(pwd) < 4:
            return {"ok": False, "message": "Password must be at least 4 characters"}
        with self._lock:
            for u in self._users:
                if u["username"] == uname:
                    return {"ok": False, "message": "Username already exists"}
            self._users.append({
                "username": uname,
                "password": "",
                "passwordSha256": hashlib.sha256(pwd.encode("utf-8")).hexdigest().lower(),
                "displayName": str(display_name or "").strip() or uname,
                "disabled": False,
                "role": str(role or "user").strip().lower() or "user",
            })
            self._save_config_locked()
        return {"ok": True, "message": f"User {uname} created"}

    def update_user(self, username: str, updates: Dict[str, Any]) -> Dict[str, Any]:
        uname = str(username or "").strip()
        if not uname:
            return {"ok": False, "message": "Username is required"}
        # Validate the role up front so an invalid value never half-applies.
        role_update = None
        if "role" in updates:
            role_update = str(updates.get("role") or "").strip().lower()
            if role_update not in ("admin", "user"):
                return {"ok": False, "message": "Role must be 'admin' or 'user'"}
        with self._lock:
            admin_count = sum(1 for u in self._users if u.get("role") == "admin" and not u.get("disabled"))
            for u in self._users:
                if u["username"] != uname:
                    continue
                if "displayName" in updates:
                    u["displayName"] = str(updates["displayName"] or "").strip() or uname
                if "disabled" in updates:
                    if bool(updates["disabled"]) and u.get("role") == "admin" and admin_count <= 1:
                        return {"ok": False, "message": "Cannot disable the last admin"}
                    u["disabled"] = bool(updates["disabled"])
                    if u["disabled"]:
                        self._revoke_user_sessions_locked(uname)
                if role_update is not None and role_update != str(u.get("role") or "user"):
                    # Never leave the system without an enabled admin.
                    if role_update != "admin" and u.get("role") == "admin" and admin_count <= 1:
                        return {"ok": False, "message": "Cannot remove admin role from the last admin"}
                    u["role"] = role_update
                self._save_config_locked()
                return {"ok": True, "message": f"User {uname} updated"}
        return {"ok": False, "message": "User not found"}

    def reset_password(self, username: str, new_password: str) -> Dict[str, Any]:
        uname = str(username or "").strip()
        pwd = str(new_password or "")
        if len(pwd) < 4:
            return {"ok": False, "message": "Password must be at least 4 characters"}
        with self._lock:
            for u in self._users:
                if u["username"] == uname:
                    u["passwordSha256"] = hashlib.sha256(pwd.encode("utf-8")).hexdigest().lower()
                    u["password"] = ""
                    self._save_config_locked()
                    self._revoke_user_sessions_locked(uname)
                    return {"ok": True, "message": f"Password reset for {uname}"}
        return {"ok": False, "message": "User not found"}

    def change_password(self, username: str, old_password: str, new_password: str) -> Dict[str, Any]:
        uname = str(username or "").strip()
        old = str(old_password or "")
        new_ = str(new_password or "")
        if len(new_) < 4:
            return {"ok": False, "message": "Password must be at least 4 characters"}
        with self._lock:
            for u in self._users:
                if u["username"] == uname:
                    if not self._password_matches(u, old):
                        return {"ok": False, "message": "Old password is incorrect"}
                    u["passwordSha256"] = hashlib.sha256(new_.encode("utf-8")).hexdigest().lower()
                    u["password"] = ""
                    self._save_config_locked()
                    self._revoke_user_sessions_locked(uname)
                    return {"ok": True, "message": "Password changed"}
        return {"ok": False, "message": "User not found"}

    def delete_user(self, username: str) -> Dict[str, Any]:
        uname = str(username or "").strip()
        if not uname:
            return {"ok": False, "message": "Username is required"}
        with self._lock:
            admin_count = sum(1 for u in self._users if u.get("role") == "admin" and not u.get("disabled"))
            for i, u in enumerate(self._users):
                if u["username"] != uname:
                    continue
                if u.get("role") == "admin" and admin_count <= 1:
                    return {"ok": False, "message": "Cannot delete the last admin"}
                self._users.pop(i)
                self._save_config_locked()
                self._revoke_user_sessions_locked(uname)
                return {"ok": True, "message": f"User {uname} deleted"}
        return {"ok": False, "message": "User not found"}

    def export_users_config(self) -> Dict[str, Any]:
        with self._lock:
            return {
                "tokenTtlHours": self._token_ttl_hours,
                "permissions": dict(self._permissions),
                "users": [
                    {
                        "username": u["username"],
                        "passwordSha256": u["passwordSha256"],
                        "displayName": u["displayName"],
                        "disabled": u.get("disabled", False),
                        "role": u.get("role", "user"),
                    }
                    for u in self._users
                ],
            }

    def import_users_config(self, payload: Dict[str, Any]) -> Dict[str, Any]:
        with self._lock:
            users_raw = payload.get("users") if isinstance(payload, dict) else []
            if not isinstance(users_raw, list) or not users_raw:
                return {"ok": False, "message": "users list is empty or invalid"}
            parsed = []
            for item in users_raw:
                if not isinstance(item, dict):
                    continue
                username = str(item.get("username") or "").strip()
                if not username:
                    continue
                pwd = str(item.get("password") or "")
                pwd_sha = str(item.get("passwordSha256") or "").strip().lower()
                if not pwd and not pwd_sha:
                    continue
                parsed.append({
                    "username": username,
                    "password": pwd,
                    "passwordSha256": pwd_sha,
                    "displayName": str(item.get("displayName") or username).strip() or username,
                    "disabled": bool(item.get("disabled", False)),
                    "role": str(item.get("role") or "user").strip().lower(),
                })
            if not parsed:
                return {"ok": False, "message": "no valid users found"}
            admin_count = sum(1 for u in parsed if u.get("role") == "admin" and not u.get("disabled"))
            if admin_count < 1:
                return {"ok": False, "message": "import must include at least one enabled admin user"}
            self._users = parsed
            self._token_ttl_hours = max(1, int(payload.get("tokenTtlHours") or self._token_ttl_hours))
            perms_raw = payload.get("permissions")
            if isinstance(perms_raw, dict):
                loaded = {}
                for key, val in perms_raw.items():
                    if key in DEFAULT_PERMISSIONS:
                        loaded[key] = bool(val)
                for old_key, new_key in VIS_LEGACY_ALIASES.items():
                    if bool(perms_raw.get(old_key)) and new_key not in loaded:
                        loaded[new_key] = True
                self._permissions = {**DEFAULT_PERMISSIONS, **loaded}
                self._explicit_permission_keys = set(loaded.keys())
            self._save_config_locked()
            self._sessions.clear()
            self._browser_sessions.clear()
            self._persist_sessions_locked()
            return {"ok": True, "userCount": len(parsed), "adminCount": admin_count}

    @staticmethod
    def _password_matches(row: Dict[str, Any], password: str) -> bool:
        expected_hash = str(row.get("passwordSha256") or "").strip().lower()
        if expected_hash:
            actual = hashlib.sha256(str(password or "").encode("utf-8")).hexdigest().lower()
            return hmac.compare_digest(actual, expected_hash)
        return hmac.compare_digest(str(row.get("password") or ""), str(password or ""))

    def _new_session_locked(self, user: Dict[str, Any], expires_at: str,
                            browser_key: str = "") -> Dict[str, Any]:
        username = str(user["username"])
        session = {
            "token": secrets.token_urlsafe(32),
            "username": username,
            "displayName": str(user.get("displayName") or username),
            "role": str(user.get("role") or "user"),
            "createdAt": utc_now_iso(),
            "expiresAt": expires_at,
            "permissions": self.effective_permissions(user),
        }
        if browser_key:
            session["browserSession"] = browser_key
        self._sessions[session["token"]] = session
        return {key: val for key, val in session.items() if key != "browserSession"}

    @staticmethod
    def _browser_session_key(credential: str) -> str:
        return hashlib.sha256(credential.encode("ascii")).hexdigest()

    def resume_browser_session(self, credential: str, *, remembered_username: Optional[str] = None) -> Optional[Dict[str, Any]]:
        if not credential:
            return None
        key = self._browser_session_key(credential)
        with self._lock:
            entry = self._browser_sessions.get(key)
            if not entry:
                return None
            if remembered_username is not None and (
                entry.get("rememberPassword") is not True or entry["username"] != remembered_username
            ):
                return None
            user = next((row for row in self._users
                         if row["username"] == entry["username"] and not row.get("disabled")), None)
            if not user or datetime_to_timestamp(entry["expiresAt"]) <= time.time():
                self.forget_browser_session(credential)
                return None
            session = self._new_session_locked(user, entry["expiresAt"], key)
            self._persist_sessions_locked()
            return session

    def forget_browser_session(self, credential: str) -> bool:
        if not credential:
            return False
        key = self._browser_session_key(credential)
        with self._lock:
            if self._browser_sessions.pop(key, None) is None:
                return False
            self._sessions = {token: item for token, item in self._sessions.items()
                              if item.get("browserSession") != key}
            self._persist_sessions_locked()
            return True

    def logout_browser_session(self, credential: str, token: str, *, keep_remembered: bool = False) -> bool:
        with self._lock:
            key = self._browser_session_key(credential) if credential else ""
            entry = self._browser_sessions.get(key)
            session = self._sessions.get(token)
            if (keep_remembered and entry and entry.get("rememberPassword") is True
                    and session and session.get("browserSession") == key):
                self._sessions = {value: row for value, row in self._sessions.items()
                                  if row.get("browserSession") != key}
                self._persist_sessions_locked()
                return True
            self.forget_browser_session(credential)
            self.logout(token)
            return False

    def _revoke_user_sessions_locked(self, username: str) -> None:
        self._sessions = {key: item for key, item in self._sessions.items()
                          if item.get("username") != username}
        self._browser_sessions = {key: item for key, item in self._browser_sessions.items()
                                  if item.get("username") != username}
        self._persist_sessions_locked()

    def login(self, username: object, password: object, *, remember_browser: bool = False,
              remember_password: bool = False) -> Dict[str, Any]:
        user_name = str(username or "").strip()
        pwd = str(password or "")
        with self._lock:
            if not self._users:
                return {"ok": False, "reason": "auth_not_configured", "message": "Mini program auth users not configured"}
            matched = None
            for row in self._users:
                if bool(row.get("disabled")):
                    continue
                if str(row.get("username") or "").strip() != user_name:
                    continue
                if self._password_matches(row, pwd):
                    matched = row
                    break
            if not matched:
                return {"ok": False, "reason": "invalid_credentials", "message": "Invalid username or password"}
            lifetime = self._token_ttl_hours * 3600
            expires_at = time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime(time.time() + lifetime))
            credential = secrets.token_urlsafe(32) if remember_browser else ""
            browser_key = self._browser_session_key(credential) if credential else ""
            if browser_key:
                self._browser_sessions[browser_key] = {
                    "username": user_name, "expiresAt": expires_at, "rememberPassword": remember_password,
                }
            session = self._new_session_locked(matched, expires_at, browser_key)
            try:
                self._persist_sessions_locked()
            except OSError as exc:
                logging.warning("Persist mini program session failed: %s", exc)
                if browser_key:
                    self._browser_sessions.pop(browser_key, None)
                    self._sessions[session["token"]].pop("browserSession", None)
                    credential = ""
            result = {"ok": True, "session": session}
            if credential:
                result.update(browserCookie=credential, browserMaxAge=lifetime)
            return result

    def get_session(self, token: object) -> Optional[Dict[str, Any]]:
        token_text = str(token or "").strip()
        if not token_text:
            return None
        with self._lock:
            session = self._sessions.get(token_text)
            if not session:
                return None
            try:
                if datetime_to_timestamp(str(session.get("expiresAt") or "")) <= time.time():
                    self._sessions.pop(token_text, None)
                    self._persist_sessions_locked()
                    return None
            except Exception:
                self._sessions.pop(token_text, None)
                self._persist_sessions_locked()
                return None
            # Re-resolve role/permissions from the account record so a role
            # change (or disable) applies to live sessions immediately instead
            # of waiting for the token to expire.
            live = self._active_user_locked(str(session.get("username") or ""))
            if live is None:
                # Account was disabled or deleted: drop the session.
                self._sessions.pop(token_text, None)
                try:
                    self._persist_sessions_locked()
                except Exception:
                    pass
                return None
            if str(session.get("role") or "") != live["role"] or session.get("permissions") != live["permissions"]:
                session["role"] = live["role"]
                session["permissions"] = live["permissions"]
                session["displayName"] = live["displayName"]
                session["roleRefreshedAt"] = time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime())
                try:
                    self._persist_sessions_locked()
                except Exception as exc:
                    logging.warning("Persist refreshed session failed: %s", exc)
            return {key: val for key, val in session.items() if key != "browserSession"}

    def _active_user_locked(self, username: str) -> Optional[Dict[str, Any]]:
        """Resolve the current public account state. Caller must hold the lock."""
        user_name = str(username or "").strip()
        if not user_name:
            return None
        for row in self._users:
            if str(row.get("username") or "").strip() != user_name:
                continue
            if bool(row.get("disabled")):
                return None
            role = str(row.get("role") or "user").strip().lower() or "user"
            return {
                "username": user_name,
                "displayName": str(row.get("displayName") or user_name).strip() or user_name,
                "role": role,
                "permissions": self.effective_permissions({"role": role}),
            }
        return None

    def get_active_user(self, username: object) -> Optional[Dict[str, Any]]:
        """Return the current public account state for a username.

        MCP credentials must not rely on the role or disabled flag captured in
        an old browser session.  Looking the account up for every MCP request
        makes disable/delete changes take effect immediately.
        """
        user_name = str(username or "").strip()
        if not user_name:
            return None
        with self._lock:
            for row in self._users:
                if str(row.get("username") or "").strip() != user_name:
                    continue
                if bool(row.get("disabled")):
                    return None
                role = str(row.get("role") or "user").strip().lower() or "user"
                return {
                    "username": user_name,
                    "displayName": str(row.get("displayName") or user_name).strip() or user_name,
                    "role": role,
                    "permissions": self.effective_permissions({"role": role}),
                }
        return None

    def get_permissions(self) -> Dict[str, bool]:
        """The effective permission view - identical to what sessions receive.

        Legacy switch names were already folded into the make-private switches
        when the config was loaded, so this is a plain read of the resolved
        permissions.
        """
        with self._lock:
            return dict(self._permissions)

    def update_permissions(self, updates: Dict[str, Any]) -> Dict[str, bool]:
        with self._lock:
            # Only canonical booleans are grants; a string like "false" is never
            # coerced into authority.
            known = {k: coerce_permission_flag(v) for k, v in updates.items() if k in DEFAULT_PERMISSIONS}
            known = {k: v for k, v in known.items() if v is not None}
            self._permissions.update(known)
            # The admin SUBMITTED these keys, so they are explicit even when the
            # value is False.
            self._explicit_permission_keys |= set(known.keys())
            resolved = dict(self._permissions)
            self._permissions = resolved
            self._save_config_locked()
            # Refresh permissions in all existing non-admin sessions
            for sess in self._sessions.values():
                if str(sess.get("role") or "").strip().lower() != "admin":
                    sess["permissions"] = dict(resolved)
            return dict(resolved)

    def persisted_permissions(self) -> Dict[str, bool]:
        """The permissions to WRITE: explicit keys only, canonical booleans."""
        explicit = getattr(self, "_explicit_permission_keys", set())
        out: Dict[str, bool] = {}
        for key, val in self._permissions.items():
            if key in explicit and key in DEFAULT_PERMISSIONS and isinstance(val, bool):
                out[key] = val
        return out

    def effective_permissions(self, session: Optional[Dict[str, Any]]) -> Dict[str, bool]:
        if not isinstance(session, dict):
            return {}
        if str(session.get("role") or "").strip().lower() == "admin":
            return {k: True for k in DEFAULT_PERMISSIONS}
        return dict(self._permissions)

    def logout(self, token: object) -> bool:
        token_text = str(token or "").strip()
        if not token_text:
            return False
        with self._lock:
            existed = token_text in self._sessions
            if existed:
                self._sessions.pop(token_text, None)
                try:
                    self._persist_sessions_locked()
                except Exception as exc:
                    logging.warning("Persist mini program session removal failed: %s", exc)
            return existed


class McpTokenStore:
    """Persistent, per-user MCP credential store.

    Only the SHA-256 digest is written to disk.  The cleartext credential is
    returned by ``create`` and is intentionally never recoverable afterwards.
    """

    def __init__(self, path: pathlib.Path, ttl_days: Optional[int] = None) -> None:
        self._path = pathlib.Path(path).expanduser().resolve()
        self._lock = threading.RLock()
        # MCP credentials are permanent by design: only an explicit revoke
        # disables one. Keep the constructor argument for older callers, but do
        # not let an environment variable reintroduce time-based expiry.
        self._ttl_days = 0
        self._tokens: Dict[str, Dict[str, Any]] = {}
        self._load()

    @staticmethod
    def _token_hash(raw_token: str) -> str:
        return hashlib.sha256(str(raw_token or "").encode("utf-8")).hexdigest().lower()

    @staticmethod
    def _is_expired(expires_at: object) -> bool:
        # Legacy rows may still carry an expiresAt until migration rewrites
        # them; time never invalidates an MCP token.
        return False

    def _load(self) -> None:
        if not self._path.is_file():
            return
        try:
            raw = json.loads(self._path.read_text(encoding="utf-8"))
        except Exception:
            logging.warning("Cannot read MCP token store: %s", self._path)
            return
        rows = raw.get("tokens") if isinstance(raw, dict) else []
        if not isinstance(rows, list):
            return
        migrated = False
        for item in rows:
            if not isinstance(item, dict):
                continue
            token_id = str(item.get("id") or "").strip()
            username = str(item.get("username") or "").strip()
            token_hash = str(item.get("tokenHash") or "").strip().lower()
            if not token_id or not username or len(token_hash) != 64:
                continue
            if str(item.get("expiresAt") or "").strip():
                migrated = True
            self._tokens[token_id] = {
                "id": token_id,
                "username": username,
                "label": str(item.get("label") or "MCP Client").strip()[:80] or "MCP Client",
                "tokenHash": token_hash,
                "createdAt": str(item.get("createdAt") or "").strip() or utc_now_iso(),
                "lastUsedAt": str(item.get("lastUsedAt") or "").strip(),
                # Existing credentials become permanent too. RevokedAt is kept
                # so a previously revoked token never comes back.
                "expiresAt": "",
                "revokedAt": str(item.get("revokedAt") or "").strip(),
            }
        if migrated:
            try:
                self._persist_locked()
                logging.info("Migrated MCP tokens to non-expiring credentials")
            except Exception as exc:
                logging.warning("Persist MCP token expiry migration failed: %s", exc)

    def _persist_locked(self) -> None:
        atomic_write_json(self._path, {"schema": "freezer-mcp-tokens-v1", "tokens": list(self._tokens.values())})

    def create(self, username: object, label: object = "") -> Dict[str, Any]:
        user_name = str(username or "").strip()
        if not user_name:
            raise ValueError("username is required")
        clean_label = str(label or "MCP Client").strip()[:80] or "MCP Client"
        raw_token = "rmmcp_" + secrets.token_urlsafe(32)
        now = time.time()
        expires_at = ""
        metadata = {
            "id": "mcp_tok_" + secrets.token_urlsafe(12),
            "username": user_name,
            "label": clean_label,
            "tokenHash": self._token_hash(raw_token),
            "createdAt": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime(now)),
            "lastUsedAt": "",
            "expiresAt": expires_at,
            "revokedAt": "",
        }
        with self._lock:
            while metadata["id"] in self._tokens:
                metadata["id"] = "mcp_tok_" + secrets.token_urlsafe(12)
            self._tokens[metadata["id"]] = metadata
            self._persist_locked()
        return {"id": metadata["id"], "label": clean_label, "token": raw_token, "createdAt": metadata["createdAt"], "expiresAt": expires_at}

    def list_for_user(self, username: object) -> List[Dict[str, Any]]:
        user_name = str(username or "").strip()
        with self._lock:
            rows = []
            for item in self._tokens.values():
                if item.get("username") != user_name:
                    continue
                row = {
                    "id": item.get("id"),
                    "label": item.get("label"),
                    "createdAt": item.get("createdAt"),
                    "lastUsedAt": item.get("lastUsedAt") or "",
                    "expiresAt": "",
                    "expired": False,
                    "revoked": bool(item.get("revokedAt")),
                    "revokedAt": item.get("revokedAt") or "",
                }
                rows.append(row)
            rows.sort(key=lambda row: str(row.get("createdAt") or ""), reverse=True)
            return rows

    def authenticate(self, raw_token: object, auth_store: Optional[MiniProgramAuthStore]) -> Optional[Dict[str, Any]]:
        credential = str(raw_token or "").strip()
        if not credential.startswith("rmmcp_") or auth_store is None:
            return None
        digest = self._token_hash(credential)
        with self._lock:
            match = next((item for item in self._tokens.values() if secrets.compare_digest(str(item.get("tokenHash") or ""), digest)), None)
            if not match or match.get("revokedAt"):
                return None
            user = auth_store.get_active_user(match.get("username"))
            if not user:
                return None
            match["lastUsedAt"] = utc_now_iso()
            try:
                self._persist_locked()
            except Exception as exc:
                logging.warning("Persist MCP token last-used time failed: %s", exc)
            return {
                "tokenId": match.get("id"),
                "username": user.get("username"),
                "displayName": user.get("displayName"),
                "role": user.get("role"),
                "permissions": user.get("permissions") if isinstance(user.get("permissions"), dict) else {},
                "createdAt": match.get("createdAt"),
                "expiresAt": "",
            }

    def revoke(self, username: object, token_id: object) -> bool:
        user_name = str(username or "").strip()
        target_id = str(token_id or "").strip()
        with self._lock:
            item = self._tokens.get(target_id)
            if not item or item.get("username") != user_name or item.get("revokedAt"):
                return False
            item["revokedAt"] = utc_now_iso()
            self._persist_locked()
            return True

    def path(self) -> pathlib.Path:
        return self._path


class McpToolError(ValueError):
    """A user-safe MCP tool failure."""


class BoxCommitLock:
    def __init__(self, lock_dir: Optional[pathlib.Path] = None, stale_seconds: int = 300) -> None:
        self._map_lock = threading.Lock()
        self._locks: Dict[str, threading.Lock] = {}
        self.lock_dir = pathlib.Path(lock_dir).resolve() if lock_dir else None
        self.stale_seconds = max(30, int(stale_seconds or 300))
        if self.lock_dir is not None:
            self.lock_dir.mkdir(parents=True, exist_ok=True)

    def _acquire_file_lock(self, key: str) -> Optional[pathlib.Path]:
        if self.lock_dir is None:
            return None
        lock_path = self.lock_dir / f"box_{sanitize_box_file_token(key)}.lock"
        while True:
            try:
                fd = os.open(str(lock_path), os.O_CREAT | os.O_EXCL | os.O_WRONLY)
                with os.fdopen(fd, "w", encoding="utf-8") as fh:
                    fh.write(f"{os.getpid()} {utc_now_iso()}")
                return lock_path
            except FileExistsError:
                try:
                    stat = lock_path.stat()
                    if (time.time() - stat.st_mtime) > self.stale_seconds:
                        lock_path.unlink(missing_ok=True)
                        continue
                except OSError:
                    pass
                time.sleep(0.05)

    def _release_file_lock(self, lock_path: Optional[pathlib.Path]) -> None:
        if lock_path is None:
            return
        with contextlib.suppress(OSError):
            lock_path.unlink()

    @contextlib.contextmanager
    def acquire(self, box_id: str) -> Iterable[None]:
        key = str(box_id or "").strip() or "__default__"
        with self._map_lock:
            lock = self._locks.get(key)
            if lock is None:
                lock = threading.Lock()
                self._locks[key] = lock
        lock.acquire()
        file_lock_path: Optional[pathlib.Path] = None
        try:
            file_lock_path = self._acquire_file_lock(key)
            yield
        finally:
            self._release_file_lock(file_lock_path)
            lock.release()


class RepairTaskStore:
    def __init__(self, store_path: pathlib.Path) -> None:
        self._path = store_path
        self._lock = threading.Lock()
        self._tasks: Dict[str, Dict[str, Any]] = {}
        self._load()

    def _load(self) -> None:
        if not self._path.is_file():
            return
        try:
            payload = json.loads(self._path.read_text(encoding="utf-8"))
            rows = payload.get("tasks") if isinstance(payload, dict) else []
        except Exception:
            logging.warning("Cannot load repair tasks: %s", self._path)
            return
        if not isinstance(rows, list):
            return
        for item in rows:
            if not isinstance(item, dict):
                continue
            task_id = str(item.get("id") or "").strip()
            if not task_id:
                continue
            self._tasks[task_id] = item

    def _persist_locked(self) -> None:
        rows = sorted(self._tasks.values(), key=lambda x: str(x.get("createdAt") or ""), reverse=True)
        atomic_write_json(self._path, {"tasks": rows})

    def create_task(self, payload: Dict[str, Any]) -> Dict[str, Any]:
        with self._lock:
            task_id = f"repair-{int(time.time() * 1000)}-{uuid.uuid4().hex[:8]}"
            now = utc_now_iso()
            task = {
                "id": task_id,
                "status": "open",
                "createdAt": now,
                "updatedAt": now,
                "boxId": str(payload.get("boxId") or "").strip(),
                "pos": str(payload.get("pos") or "").strip(),
                "phase": str(payload.get("phase") or "unknown"),
                "error": str(payload.get("error") or "").strip(),
                "residualPaths": [normalize_storage_path(x) for x in (payload.get("residualPaths") or []) if normalize_storage_path(x)],
                "repairPlan": payload.get("repairPlan") if isinstance(payload.get("repairPlan"), dict) else {},
                "attemptHistory": [],
                "activeAttempt": None,
                "lastAttempt": None,
            }
            self._tasks[task_id] = task
            self._persist_locked()
            return json.loads(json.dumps(task))

    def list_tasks(self) -> List[Dict[str, Any]]:
        with self._lock:
            rows = sorted(self._tasks.values(), key=lambda x: str(x.get("createdAt") or ""), reverse=True)
            return json.loads(json.dumps(rows))

    def get_task(self, task_id: str) -> Optional[Dict[str, Any]]:
        key = str(task_id or "").strip()
        if not key:
            return None
        with self._lock:
            task = self._tasks.get(key)
            return json.loads(json.dumps(task)) if task else None

    def begin_retry(self, task_id: str, idempotency_key: str) -> Dict[str, Any]:
        key = str(task_id or "").strip()
        idem = str(idempotency_key or "").strip() or f"idem-{uuid.uuid4().hex}"
        with self._lock:
            task = self._tasks.get(key)
            if not task:
                return {"ok": False, "reason": "not-found"}

            active = task.get("activeAttempt")
            if isinstance(active, dict):
                active_key = str(active.get("idempotencyKey") or "")
                active_attempt_id = str(active.get("attemptId") or "")
                if active_key == idem:
                    return {
                        "ok": True,
                        "mode": "replay",
                        "attemptId": active_attempt_id,
                        "task": json.loads(json.dumps(task)),
                    }
                return {
                    "ok": True,
                    "mode": "busy",
                    "attemptId": active_attempt_id,
                    "task": json.loads(json.dumps(task)),
                }

            last_attempt = task.get("lastAttempt")
            if isinstance(last_attempt, dict) and str(last_attempt.get("idempotencyKey") or "") == idem:
                return {
                    "ok": True,
                    "mode": "replay",
                    "attemptId": str(last_attempt.get("attemptId") or ""),
                    "task": json.loads(json.dumps(task)),
                }

            attempt_id = f"attempt-{int(time.time() * 1000)}-{uuid.uuid4().hex[:6]}"
            now = utc_now_iso()
            task["status"] = "retrying"
            task["updatedAt"] = now
            task["activeAttempt"] = {
                "attemptId": attempt_id,
                "idempotencyKey": idem,
                "startedAt": now,
            }
            self._persist_locked()
            return {
                "ok": True,
                "mode": "started",
                "attemptId": attempt_id,
                "task": json.loads(json.dumps(task)),
            }

    def finish_retry(self, task_id: str, attempt_id: str, success: bool, note: str = "") -> Optional[Dict[str, Any]]:
        key = str(task_id or "").strip()
        aid = str(attempt_id or "").strip()
        with self._lock:
            task = self._tasks.get(key)
            if not task:
                return None
            active = task.get("activeAttempt")
            if not isinstance(active, dict) or str(active.get("attemptId") or "") != aid:
                return json.loads(json.dumps(task))
            now = utc_now_iso()
            record = {
                "attemptId": aid,
                "idempotencyKey": str(active.get("idempotencyKey") or ""),
                "startedAt": str(active.get("startedAt") or now),
                "finishedAt": now,
                "success": bool(success),
                "note": str(note or "").strip(),
            }
            history = task.get("attemptHistory")
            if not isinstance(history, list):
                history = []
            history.insert(0, record)
            task["attemptHistory"] = history[:20]
            task["lastAttempt"] = record
            task["activeAttempt"] = None
            task["status"] = "resolved" if success else "open"
            task["updatedAt"] = now
            self._persist_locked()
            return json.loads(json.dumps(task))

    def set_status(self, task_id: str, status: str) -> Optional[Dict[str, Any]]:
        target_status = str(status or "").strip().lower()
        if target_status not in {"open", "retrying", "resolved", "ignored"}:
            return None
        key = str(task_id or "").strip()
        with self._lock:
            task = self._tasks.get(key)
            if not task:
                return None
            task["status"] = target_status
            task["updatedAt"] = utc_now_iso()
            if target_status != "retrying":
                task["activeAttempt"] = None
            self._persist_locked()
            return json.loads(json.dumps(task))

class ClientSyncStateStore:
    def __init__(self) -> None:
        now_utc = time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime())
        self._lock = threading.Lock()
        self._state = {
            "dirty": False,
            "pushTimerActive": False,
            "pushInFlight": False,
            "pullInFlight": False,
            "initialSyncPending": False,
            "lastMutationAt": None,
            "lastPushOkAt": None,
            "lastPushFailAt": None,
            "updatedAt": now_utc,
        }

    @staticmethod
    def _normalize_timestamp(value: object) -> Optional[str]:
        if value is None:
            return None
        text = str(value).strip()
        return text or None

    def update(self, payload: object) -> dict:
        if not isinstance(payload, dict):
            return self.snapshot()
        with self._lock:
            self._state["dirty"] = bool(payload.get("dirty", False))
            self._state["pushTimerActive"] = bool(payload.get("pushTimerActive", False))
            self._state["pushInFlight"] = bool(payload.get("pushInFlight", False))
            self._state["pullInFlight"] = bool(payload.get("pullInFlight", False))
            self._state["initialSyncPending"] = bool(
                payload.get("initialSyncPending", self._state.get("initialSyncPending", False))
            )
            self._state["lastMutationAt"] = self._normalize_timestamp(payload.get("lastMutationAt"))
            self._state["lastPushOkAt"] = self._normalize_timestamp(payload.get("lastPushOkAt"))
            self._state["lastPushFailAt"] = self._normalize_timestamp(payload.get("lastPushFailAt"))
            self._state["updatedAt"] = time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime())
            return dict(self._state)

    def snapshot(self) -> dict:
        with self._lock:
            return dict(self._state)


class ServiceThread:
    def __init__(self, server: ThreadingHTTPServer, name: str) -> None:
        self.server = server
        self.name = name
        self._thread: Optional[threading.Thread] = None

    def start(self) -> None:
        self._thread = threading.Thread(target=self.server.serve_forever, name=self.name, daemon=True)
        self._thread.start()

    def stop(self) -> None:
        self.server.shutdown()
        self.server.server_close()
        if self._thread is not None:
            self._thread.join(timeout=2)
            self._thread = None


if _HAS_WIN32:
    class _DesktopDataBlob(ctypes.Structure):
        _fields_ = [
            ("cbData", wintypes.DWORD),
            ("pbData", ctypes.POINTER(ctypes.c_byte)),
        ]

    class _NotifyIconDataW(ctypes.Structure):
        _fields_ = [
            ("cbSize", wintypes.DWORD),
            ("hWnd", wintypes.HWND),
            ("uID", wintypes.UINT),
            ("uFlags", wintypes.UINT),
            ("uCallbackMessage", wintypes.UINT),
            ("hIcon", ctypes.c_void_p),
            ("szTip", wintypes.WCHAR * 128),
            ("dwState", wintypes.DWORD),
            ("dwStateMask", wintypes.DWORD),
            ("szInfo", wintypes.WCHAR * 256),
            ("uTimeoutOrVersion", wintypes.UINT),
            ("szInfoTitle", wintypes.WCHAR * 64),
            ("dwInfoFlags", wintypes.DWORD),
            ("guidItem", ctypes.c_byte * 16),
            ("hBalloonIcon", ctypes.c_void_p),
        ]
else:
    _DesktopDataBlob = None
    _NotifyIconDataW = None


def _dpapi_protect_text(value: str) -> str:
    """Protect a connector secret with the current Windows user profile."""
    if not _HAS_WIN32 or _DesktopDataBlob is None:
        raise RuntimeError("Windows DPAPI is unavailable")
    raw = str(value or "").encode("utf-8")
    if not raw:
        raise ValueError("secret is empty")
    crypt32 = ctypes.windll.crypt32
    kernel32 = ctypes.windll.kernel32
    crypt32.CryptProtectData.argtypes = [
        ctypes.POINTER(_DesktopDataBlob),
        ctypes.c_wchar_p,
        ctypes.POINTER(_DesktopDataBlob),
        ctypes.c_void_p,
        ctypes.c_void_p,
        wintypes.DWORD,
        ctypes.POINTER(_DesktopDataBlob),
    ]
    crypt32.CryptProtectData.restype = wintypes.BOOL
    kernel32.LocalFree.argtypes = [ctypes.c_void_p]
    kernel32.LocalFree.restype = ctypes.c_void_p
    source_buffer = ctypes.create_string_buffer(raw)
    source = _DesktopDataBlob(len(raw), ctypes.cast(source_buffer, ctypes.POINTER(ctypes.c_byte)))
    result = _DesktopDataBlob()
    if not crypt32.CryptProtectData(
        ctypes.byref(source),
        "Freezer connector secret",
        None,
        None,
        None,
        0x1,
        ctypes.byref(result),
    ):
        raise OSError(ctypes.get_last_error(), "CryptProtectData failed")
    try:
        protected = ctypes.string_at(result.pbData, result.cbData)
    finally:
        kernel32.LocalFree(result.pbData)
    return base64.b64encode(protected).decode("ascii")


def _dpapi_unprotect_text(value: str) -> str:
    if not _HAS_WIN32 or _DesktopDataBlob is None:
        return ""
    try:
        raw = base64.b64decode(str(value or ""), validate=True)
    except Exception:
        return ""
    if not raw:
        return ""
    crypt32 = ctypes.windll.crypt32
    kernel32 = ctypes.windll.kernel32
    crypt32.CryptUnprotectData.argtypes = [
        ctypes.POINTER(_DesktopDataBlob),
        ctypes.POINTER(ctypes.c_wchar_p),
        ctypes.POINTER(_DesktopDataBlob),
        ctypes.c_void_p,
        ctypes.c_void_p,
        wintypes.DWORD,
        ctypes.POINTER(_DesktopDataBlob),
    ]
    crypt32.CryptUnprotectData.restype = wintypes.BOOL
    kernel32.LocalFree.argtypes = [ctypes.c_void_p]
    kernel32.LocalFree.restype = ctypes.c_void_p
    source_buffer = ctypes.create_string_buffer(raw)
    source = _DesktopDataBlob(len(raw), ctypes.cast(source_buffer, ctypes.POINTER(ctypes.c_byte)))
    result = _DesktopDataBlob()
    description = ctypes.c_wchar_p()
    if not crypt32.CryptUnprotectData(
        ctypes.byref(source),
        ctypes.byref(description),
        None,
        None,
        None,
        0x1,
        ctypes.byref(result),
    ):
        return ""
    try:
        return ctypes.string_at(result.pbData, result.cbData).decode("utf-8")
    finally:
        if description:
            kernel32.LocalFree(description)
        kernel32.LocalFree(result.pbData)


def _normalize_public_url(value: object) -> str:
    text = str(value or "").strip().rstrip("/")
    if not text or any(ord(char) < 32 for char in text):
        return ""
    parsed = urllib.parse.urlsplit(text)
    if parsed.scheme.lower() not in {"http", "https"} or not parsed.hostname:
        return ""
    if parsed.username or parsed.password:
        return ""
    try:
        parsed.port
    except ValueError:
        return ""
    return text


class DesktopAccessManager:
    """Own the optional desktop connectors without exposing their secrets."""

    MODES = ("cloudflare", "relay")
    STATES = ("not_configured", "stopped", "connecting", "connected", "reconnecting", "disconnected", "configuration_error", "paused")

    def __init__(self, runtime_dir: pathlib.Path, state_dir: pathlib.Path, local_port: int = DEFAULT_UI_PORT) -> None:
        self.runtime_dir = pathlib.Path(runtime_dir).expanduser().resolve()
        self.state_dir = pathlib.Path(state_dir).expanduser().resolve()
        self.local_port = int(local_port or DEFAULT_UI_PORT)
        self.path = self.state_dir / "access.json"
        self._lock = threading.RLock()
        self._closing = False
        self._paused = False
        self._generation = {mode: 0 for mode in self.MODES}
        self._processes: Dict[str, Any] = {}
        self._runtime_configs: Dict[str, pathlib.Path] = {}
        self._wake_events = {mode: threading.Event() for mode in self.MODES}
        self._runtime: Dict[str, Dict[str, Any]] = {
            mode: {
                "state": "not_configured",
                "startedAt": "",
                "lastError": "",
                "pid": None,
                "reconnectCount": 0,
                "updatedAt": utc_now_iso(),
            }
            for mode in self.MODES
        }
        self._config = self._empty_config()
        self._load()
        self._cleanup_runtime_configs()

    @staticmethod
    def _empty_config() -> Dict[str, Any]:
        return {
            "schema": "freezer-desktop-access-v1",
            "cloudflare": {
                "publicUrl": "",
                "tokenProtected": "",
                "enabled": False,
                "updatedAt": "",
            },
            "relay": {
                "serverUrl": "",
                "publicUrl": "",
                "deviceId": "",
                "proxyName": "",
                "serverAddr": "",
                "serverPort": 0,
                "authTokenProtected": "",
                "enabled": False,
                "updatedAt": "",
            },
        }

    def _load(self) -> None:
        if self.path.is_file():
            try:
                raw = json.loads(self.path.read_text(encoding="utf-8"))
            except Exception:
                logging.warning("Cannot read desktop access configuration: %s", self.path)
                raw = {}
            if isinstance(raw, dict):
                for mode in self.MODES:
                    source = raw.get(mode)
                    if isinstance(source, dict):
                        self._config[mode].update({
                            key: value for key, value in source.items()
                            if key in self._config[mode] and key not in {"token", "authToken"}
                        })
        self._config["cloudflare"]["publicUrl"] = _normalize_public_url(self._config["cloudflare"].get("publicUrl"))
        self._config["relay"]["serverUrl"] = _normalize_public_url(self._config["relay"].get("serverUrl"))
        self._config["relay"]["publicUrl"] = _normalize_public_url(self._config["relay"].get("publicUrl"))
        try:
            self._config["relay"]["serverPort"] = max(1, int(self._config["relay"].get("serverPort") or 7000))
        except (TypeError, ValueError):
            self._config["relay"]["serverPort"] = 7000
        for mode in self.MODES:
            if not self._has_secret(mode):
                self._runtime[mode]["state"] = "not_configured"

    def _persist_locked(self) -> None:
        self.state_dir.mkdir(parents=True, exist_ok=True)
        # Only DPAPI ciphertext is serialized. Never add cleartext connector keys here.
        payload = json.loads(json.dumps(self._config))
        atomic_write_json(self.path, payload)

    def _has_secret(self, mode: str) -> bool:
        cfg = self._config.get(mode) or {}
        key = "tokenProtected" if mode == "cloudflare" else "authTokenProtected"
        return bool(str(cfg.get(key) or "").strip())

    def _secret(self, mode: str) -> str:
        cfg = self._config.get(mode) or {}
        key = "tokenProtected" if mode == "cloudflare" else "authTokenProtected"
        return _dpapi_unprotect_text(str(cfg.get(key) or ""))

    def _binary(self, name: str) -> Optional[pathlib.Path]:
        candidates = (
            self.runtime_dir / name,
            self.runtime_dir / "windows" / "vendor" / name,
            self.runtime_dir / "vendor" / name,
        )
        for candidate in candidates:
            if candidate.is_file():
                return candidate.resolve()
        return None

    def _cleanup_runtime_configs(self) -> None:
        try:
            for path in self.state_dir.glob("frpc-*.toml"):
                path.unlink(missing_ok=True)
        except OSError:
            logging.debug("Cannot clean old frpc runtime configuration", exc_info=True)

    def _set_runtime_locked(self, mode: str, state: str, error: str = "") -> None:
        row = self._runtime[mode]
        row["state"] = state if state in self.STATES else "disconnected"
        row["lastError"] = str(error or "")[:500]
        row["pid"] = int(self._processes[mode].pid) if mode in self._processes else None
        row["updatedAt"] = utc_now_iso()

    def _safe_connector_line(self, line: object, mode: str) -> str:
        text = str(line or "").strip()
        secret = self._secret(mode)
        if secret:
            text = text.replace(secret, "[redacted]")
        text = re.sub(r"(?i)(--token[= ]+)\S+", r"\1[redacted]", text)
        text = re.sub(r"(?i)(auth\.token\s*=\s*)\S+", r"\1[redacted]", text)
        return text[:1000]

    @staticmethod
    def _looks_like_auth_error(text: str) -> bool:
        lowered = str(text or "").lower()
        return any(marker in lowered for marker in (
            "invalid token", "invalid credentials", "authentication failed", "unauthorized", "token is not valid", "failed to authenticate",
        ))

    @staticmethod
    def _hidden_popen_kwargs() -> Dict[str, Any]:
        kwargs: Dict[str, Any] = {
            "stdin": subprocess.DEVNULL,
            "stdout": subprocess.PIPE,
            "stderr": subprocess.STDOUT,
            "text": True,
            "encoding": "utf-8",
            "errors": "replace",
            "close_fds": True,
        }
        if _HAS_WIN32:
            startup = subprocess.STARTUPINFO()
            startup.dwFlags |= STARTF_USESHOWWINDOW
            startup.wShowWindow = SW_HIDE_SHOWWINDOW
            kwargs["startupinfo"] = startup
            kwargs["creationflags"] = CREATE_NO_WINDOW
        return kwargs

    @staticmethod
    def _terminate_process(process: Any) -> None:
        if process is None:
            return
        try:
            if process.poll() is None:
                process.terminate()
                process.wait(timeout=4)
        except Exception:
            with contextlib.suppress(Exception):
                if process.poll() is None:
                    process.kill()
            with contextlib.suppress(Exception):
                process.wait(timeout=2)

    def _write_frpc_config(self) -> Optional[pathlib.Path]:
        with self._lock:
            cfg = self._config["relay"]
            token = self._secret("relay")
            if not token or not cfg.get("serverAddr") or not cfg.get("deviceId"):
                return None
            path = self.state_dir / ("frpc-" + str(cfg.get("deviceId") or "device") + ".toml")
            proxy_name = str(cfg.get("proxyName") or cfg.get("deviceId") or "freezer-device")
            public_url = str(cfg.get("publicUrl") or "")
            parsed = urllib.parse.urlsplit(public_url)
            custom_domain = parsed.hostname or public_url
            lines = [
                f"serverAddr = {json.dumps(str(cfg.get('serverAddr') or ''))}",
                f"serverPort = {max(1, int(cfg.get('serverPort') or 7000))}",
                "", "[auth]", "method = \"token\"", f"token = {json.dumps(token)}", "",
                "[[proxies]]",
                f"name = {json.dumps(proxy_name)}",
                "type = \"http\"",
                "localIP = \"127.0.0.1\"",
                f"localPort = {self.local_port}",
                f"customDomains = [{json.dumps(custom_domain)}]",
                "",
            ]
            try:
                atomic_write_bytes(path, "\n".join(lines).encode("utf-8"))
            except OSError as exc:
                logging.warning("Cannot write frpc runtime configuration: %s", exc)
                return None
            self._runtime_configs["relay"] = path
            return path

    def _launch(self, mode: str, generation: int) -> bool:
        if mode not in self.MODES:
            return False
        with self._lock:
            if self._closing or self._paused or generation != self._generation[mode]:
                return False
            cfg = self._config[mode]
            if not bool(cfg.get("enabled")):
                return False
            if not self._has_secret(mode):
                self._set_runtime_locked(mode, "not_configured", "尚未配置连接凭据")
                return False
            binary = self._binary("cloudflared.exe" if mode == "cloudflare" else "frpc.exe")
            if binary is None:
                self._set_runtime_locked(mode, "configuration_error", "安装包缺少连接组件")
                return False
            secret = self._secret(mode)
            if not secret:
                self._set_runtime_locked(mode, "configuration_error", "连接凭据无法解密，请重新配置")
                return False
            if mode == "cloudflare":
                command = [str(binary), "tunnel", "run", "--token", secret]
            else:
                config_path = self._write_frpc_config()
                if config_path is None:
                    self._set_runtime_locked(mode, "configuration_error", "中转配置不完整，请重新配对")
                    return False
                command = [str(binary), "-c", str(config_path)]
            try:
                process = subprocess.Popen(command, **self._hidden_popen_kwargs())
            except OSError as exc:
                self._set_runtime_locked(mode, "configuration_error", f"连接组件启动失败：{exc}")
                return False
            self._processes[mode] = process
            self._runtime[mode]["startedAt"] = utc_now_iso()
            self._runtime[mode]["reconnectCount"] = int(self._runtime[mode].get("reconnectCount") or 0)
            self._set_runtime_locked(mode, "connecting")
            self._wake_events[mode].clear()
        threading.Thread(target=self._watch_process, args=(mode, process, generation), name=f"freezer-{mode}", daemon=True).start()
        threading.Thread(target=self._mark_connected, args=(mode, process, generation), name=f"freezer-{mode}-state", daemon=True).start()
        return True

    def _mark_connected(self, mode: str, process: Any, generation: int) -> None:
        time.sleep(1.5)
        with self._lock:
            if self._processes.get(mode) is process and generation == self._generation[mode] and process.poll() is None:
                if self._runtime[mode].get("state") == "connecting":
                    self._set_runtime_locked(mode, "connected")

    def _watch_process(self, mode: str, process: Any, generation: int) -> None:
        auth_error = False
        try:
            if process.stdout is not None:
                for raw_line in process.stdout:
                    line = self._safe_connector_line(raw_line, mode)
                    if line:
                        logging.info("%s: %s", mode, line)
                    if self._looks_like_auth_error(line):
                        auth_error = True
                        with self._lock:
                            if self._processes.get(mode) is process:
                                self._set_runtime_locked(mode, "configuration_error", "连接凭据无效，请重新配置")
                        self._terminate_process(process)
                        break
        except Exception:
            logging.debug("Connector output reader stopped: %s", mode, exc_info=True)
        return_code = process.poll()
        if return_code is None:
            with contextlib.suppress(Exception):
                return_code = process.wait(timeout=2)
        with self._lock:
            if self._processes.get(mode) is not process:
                return
            self._processes.pop(mode, None)
            self._runtime[mode]["pid"] = None
            if self._closing or generation != self._generation[mode] or not self._config[mode].get("enabled"):
                self._set_runtime_locked(mode, "stopped")
                return
            if auth_error:
                self._config[mode]["enabled"] = False
                self._set_runtime_locked(mode, "configuration_error", "连接凭据无效，请重新配置")
                with contextlib.suppress(Exception):
                    self._persist_locked()
                return
            retry_count = int(self._runtime[mode].get("reconnectCount") or 0) + 1
            self._runtime[mode]["reconnectCount"] = retry_count
            self._set_runtime_locked(mode, "reconnecting", f"连接已断开，正在第 {retry_count} 次重连")
            wake = self._wake_events[mode]
        delay = min(60, max(2, 2 ** min(retry_count - 1, 5)))
        if wake.wait(delay):
            return
        with self._lock:
            should_retry = (
                not self._closing and not self._paused and generation == self._generation[mode] and bool(self._config[mode].get("enabled"))
            )
        if should_retry:
            self._launch(mode, generation)

    def configure_cloudflare(self, public_url: object, token: object, auto_start: bool = True) -> Dict[str, Any]:
        clean_url = _normalize_public_url(public_url)
        clean_token = str(token or "").strip()
        if not clean_url:
            return {"ok": False, "status": 400, "message": "请输入有效的公网地址"}
        with self._lock:
            if not clean_token and not self._has_secret("cloudflare"):
                return {"ok": False, "status": 400, "message": "请输入 Tunnel Token"}
        if clean_token:
            try:
                protected = _dpapi_protect_text(clean_token)
            except Exception as exc:
                logging.warning("Cannot protect Cloudflare connector secret: %s", exc)
                return {"ok": False, "status": 500, "message": "无法安全保存 Tunnel Token"}
        else:
            protected = None
        self.stop_mode("cloudflare", disable=False)
        with self._lock:
            cfg = self._config["cloudflare"]
            cfg["publicUrl"] = clean_url
            if protected is not None:
                cfg["tokenProtected"] = protected
            cfg["enabled"] = bool(auto_start)
            cfg["updatedAt"] = utc_now_iso()
            self._runtime["cloudflare"]["reconnectCount"] = 0
            self._persist_locked()
        result = self.start_mode("cloudflare") if auto_start else {"ok": True}
        result["status"] = self.status()
        return result

    def _exchange_relay_pairing(self, server_url: str, pairing_code: str, public_url: str) -> Dict[str, Any]:
        endpoint = server_url.rstrip("/") + "/api/pair"
        body = {"pairingCode": pairing_code, "publicUrl": public_url, "localPort": self.local_port}
        request = urllib.request.Request(
            endpoint,
            data=json.dumps(body, ensure_ascii=False).encode("utf-8"),
            headers={"Content-Type": "application/json", "Accept": "application/json"},
            method="POST",
        )
        try:
            with urllib.request.urlopen(request, timeout=15) as response:
                raw = response.read().decode("utf-8", errors="replace")
                payload = json.loads(raw) if raw else {}
        except urllib.error.HTTPError as exc:
            return {"ok": False, "status": int(exc.code or 502), "message": "服务器中转配对失败"}
        except Exception:
            return {"ok": False, "status": 502, "message": "无法连接服务器中转服务"}
        if not isinstance(payload, dict) or payload.get("ok") is False:
            return {"ok": False, "status": 400, "message": str(payload.get("message") or "配对码无效") if isinstance(payload, dict) else "配对码无效"}
        client = payload.get("clientConfig") if isinstance(payload.get("clientConfig"), dict) else payload
        required = ("authToken", "serverAddr")
        if any(not str(client.get(key) or "").strip() for key in required):
            return {"ok": False, "status": 502, "message": "中转服务返回的客户端配置不完整"}
        return {"ok": True, "client": client}

    def configure_relay(self, server_url: object, pairing_code: object, public_url: object, auto_start: bool = True) -> Dict[str, Any]:
        clean_server = _normalize_public_url(server_url)
        clean_public = _normalize_public_url(public_url)
        clean_code = str(pairing_code or "").strip()
        if not clean_server or not clean_code:
            return {"ok": False, "status": 400, "message": "请输入服务器地址和一次性配对码"}
        exchanged = self._exchange_relay_pairing(clean_server, clean_code, clean_public)
        if not exchanged.get("ok"):
            return exchanged
        client = exchanged["client"]
        target_public = _normalize_public_url(client.get("publicUrl") or clean_public)
        if not target_public:
            return {"ok": False, "status": 400, "message": "请输入有效的中转公网地址"}
        try:
            server_port = max(1, int(client.get("serverPort") or 7000))
        except (TypeError, ValueError):
            server_port = 7000
        try:
            protected = _dpapi_protect_text(str(client.get("authToken") or "").strip())
        except Exception as exc:
            logging.warning("Cannot protect relay connector secret: %s", exc)
            return {"ok": False, "status": 500, "message": "无法安全保存中转凭据"}
        self.stop_mode("relay", disable=False)
        with self._lock:
            self._config["relay"].update({
                "serverUrl": clean_server,
                "publicUrl": target_public,
                "deviceId": str(client.get("deviceId") or "").strip()[:120],
                "proxyName": str(client.get("proxyName") or client.get("deviceId") or "freezer-device").strip()[:120],
                "serverAddr": str(client.get("serverAddr") or "").strip(),
                "serverPort": server_port,
                "authTokenProtected": protected,
                "enabled": bool(auto_start),
                "updatedAt": utc_now_iso(),
            })
            self._runtime["relay"]["reconnectCount"] = 0
            self._persist_locked()
        result = self.start_mode("relay") if auto_start else {"ok": True}
        result["status"] = self.status()
        return result

    def start_mode(self, mode: str) -> Dict[str, Any]:
        if mode not in self.MODES:
            return {"ok": False, "status": 400, "message": "未知连接方式"}
        with self._lock:
            if self._closing:
                return {"ok": False, "status": 503, "message": "Freezer 正在退出"}
            if not self._has_secret(mode):
                self._set_runtime_locked(mode, "not_configured", "尚未配置连接凭据")
                return {"ok": False, "status": 400, "message": "请先完成连接配置"}
            self._paused = False
            self._config[mode]["enabled"] = True
            self._generation[mode] += 1
            generation = self._generation[mode]
            self._wake_events[mode].set()
            old_process = self._processes.pop(mode, None)
            self._wake_events[mode].clear()
            with contextlib.suppress(Exception):
                self._persist_locked()
            self._set_runtime_locked(mode, "connecting")
        self._terminate_process(old_process)
        ok = self._launch(mode, generation)
        with self._lock:
            if not ok and self._runtime[mode].get("state") == "connecting":
                self._set_runtime_locked(mode, "configuration_error", "连接组件未能启动")
            return {"ok": ok, "status": self.status(), "message": "连接已启动" if ok else self._runtime[mode].get("lastError") or "连接启动失败"}

    def stop_mode(self, mode: str, disable: bool = True) -> Dict[str, Any]:
        if mode not in self.MODES:
            return {"ok": False, "status": 400, "message": "未知连接方式"}
        with self._lock:
            self._generation[mode] += 1
            self._wake_events[mode].set()
            process = self._processes.pop(mode, None)
            if disable:
                self._config[mode]["enabled"] = False
                with contextlib.suppress(Exception):
                    self._persist_locked()
            self._set_runtime_locked(mode, "stopped" if self._has_secret(mode) else "not_configured")
            runtime_config = self._runtime_configs.pop(mode, None)
        self._terminate_process(process)
        if runtime_config is not None:
            with contextlib.suppress(OSError):
                runtime_config.unlink(missing_ok=True)
        return {"ok": True, "status": self.status()}

    def pause_all(self) -> None:
        with self._lock:
            self._paused = True
        for mode in self.MODES:
            self.stop_mode(mode, disable=False)
            with self._lock:
                if self._has_secret(mode):
                    self._set_runtime_locked(mode, "paused")

    def resume_all(self) -> None:
        with self._lock:
            self._paused = False
            enabled = [mode for mode in self.MODES if self._config[mode].get("enabled")]
        for mode in enabled:
            self.start_mode(mode)

    def start_enabled(self) -> None:
        with self._lock:
            enabled = [mode for mode in self.MODES if self._config[mode].get("enabled")]
        for mode in enabled:
            self.start_mode(mode)

    def set_local_port(self, port: int) -> None:
        with self._lock:
            self.local_port = max(1, int(port or DEFAULT_UI_PORT))

    def stop_all(self) -> None:
        with self._lock:
            self._closing = True
        for mode in self.MODES:
            self.stop_mode(mode, disable=False)

    def clear_credentials(self, mode: str) -> Dict[str, Any]:
        if mode not in self.MODES:
            return {"ok": False, "status": 400, "message": "未知连接方式"}
        self.stop_mode(mode, disable=True)
        with self._lock:
            self._config[mode] = self._empty_config()[mode]
            self._persist_locked()
            self._set_runtime_locked(mode, "not_configured")
            return {"ok": True, "status": self.status()}

    def status(self) -> Dict[str, Any]:
        with self._lock:
            providers: Dict[str, Any] = {}
            for mode in self.MODES:
                cfg = self._config[mode]
                runtime = self._runtime[mode]
                providers[mode] = {
                    "configured": self._has_secret(mode),
                    "enabled": bool(cfg.get("enabled")),
                    "state": str(runtime.get("state") or "not_configured"),
                    "publicUrl": str(cfg.get("publicUrl") or ""),
                    "serverUrl": str(cfg.get("serverUrl") or "") if mode == "relay" else "",
                    "deviceId": str(cfg.get("deviceId") or "") if mode == "relay" else "",
                    "startedAt": str(runtime.get("startedAt") or ""),
                    "lastError": str(runtime.get("lastError") or ""),
                    "pid": runtime.get("pid"),
                    "reconnectCount": int(runtime.get("reconnectCount") or 0),
                    "updatedAt": str(runtime.get("updatedAt") or ""),
                }
            active = next((mode for mode in self.MODES if providers[mode]["state"] in {"connecting", "connected", "reconnecting"}), "")
            return {"available": _HAS_WIN32, "activeMode": active, "paused": bool(self._paused), "providers": providers}


_DEFAULT_BACKUP_CONFIG: Dict[str, Any] = {
    "enabled": False,
    "intervalHours": 24,
    "retentionCount": 14,
    "backupDir": "database-backups",
    "lastRunAt": "",
    "lastStatus": "",
    "lastMessage": "",
}

_BACKUP_CONFIG_FILENAME = "database_backup_config.json"
_QUARK_CONFIG_FILENAME = "quark_drive_config.json"
_QUARK_DEFAULT_CONFIG: Dict[str, Any] = {
    "enabled": False,
    "cookie": "",
    "rootDir": "FreezerBackup",
    "autoUpload": False,
    "connectionVerifiedAt": "",
    "needsRelogin": False,
    "lastUploadAt": "",
    "lastUploadName": "",
    "lastUploadStatus": "",
    "lastUploadMessage": "",
}

_QUARK_CONFIG_LOCK = threading.RLock()
_QUARK_QUEUE_LIMIT = 8
_BACKUP_STEM_PREFIX = "freezer-database-backup-"


def quark_cookie_fingerprint(cookie: object) -> str:
    """Stable, non-reversible identity for the configured Quark session.

    A queued job remembers which account it was queued for without keeping the
    credential itself in the in-memory job record (which reaches the status API).
    """
    text = str(cookie or "").strip()
    if not text:
        return ""
    return hashlib.sha256(text.encode("utf-8")).hexdigest()[:16]


def _new_upload_job(clean: str, source: str, data_root: pathlib.Path) -> Dict[str, Any]:
    """Snapshot the *live* destination identity a queued job was accepted for.

    Always derived from the persisted config, never a caller-supplied dict: a
    caller that passed no cfg must not be able to disable the re-check that
    stops a queued backup from landing on a different account.
    """
    live = load_quark_config(data_root)
    return {
        "name": clean,
        "source": source,
        "enqueuedAt": utc_now_iso(),
        "rootDir": str(live.get("rootDir") or ""),
        "cookieFingerprint": quark_cookie_fingerprint(live.get("cookie")),
    }



class _QuarkQrManagerHolder:
    """Lazily binds the QR manager to the process data_root + cookie sink."""

    def __init__(self) -> None:
        self._manager = None
        self._lock = threading.Lock()

    def get(self, data_root):
        with self._lock:
            if self._manager is None:
                def _store(cookie: str) -> bool:
                    ok, _why = quark_drive.cookie_has_login(cookie)
                    if not ok:
                        return False
                    # Same read-modify-write lock as the upload worker; existing
                    # unrelated config fields are preserved by the transaction.
                    with quark_config_transaction(pathlib.Path(data_root)) as cfg:
                        cfg["cookie"] = cookie
                        cfg["enabled"] = True
                        cfg["needsRelogin"] = False
                        cfg["connectionVerifiedAt"] = ""
                    return True

                try:
                    from quark_qr_login import QrLoginManager
                except Exception:
                    logging.warning("quark_qr_login unavailable", exc_info=True)
                    return None
                self._manager = QrLoginManager(_store)
            return self._manager

    # Proxy the three entry points so the handler can call them directly.
    def start(self, session_key):
        manager = self._manager
        if manager is None:
            raise RuntimeError("unavailable")
        return manager.start(session_key)

    def status(self, session_key, job_id):
        manager = self._manager
        if manager is None:
            raise RuntimeError("unavailable")
        return manager.status(session_key, job_id)

    def cancel(self, session_key, job_id):
        manager = self._manager
        if manager is None:
            raise RuntimeError("unavailable")
        return manager.cancel(session_key, job_id)


_QUARK_QR_MANAGER = _QuarkQrManagerHolder()

class QuarkRuntimeState:
    """Process-wide upload/login state shared by all request handler instances.

    ``QuietStaticHandler`` is built per request, so an upload started by one
    request would otherwise be invisible to the status endpoint polled by the
    next one.  The public state contract is identical to the Docker entry:

    ``idle | queued | preparing | uploading | verifying | done | error | paused``
    and only ``done`` means "every member uploaded and verified".
    """

    STATES = ("idle", "queued", "preparing", "uploading", "verifying",
              "done", "error", "paused")

    def __init__(self) -> None:
        self.lock = threading.RLock()
        self.upload: Dict[str, Any] = {
            "state": "idle", "sent": 0, "total": 0, "name": "", "message": "",
            "phase": "", "files": 0, "done": 0, "verified": 0, "queued": 0,
            "queue": [], "startedAt": "", "finishedAt": "",
            "verifyLevel": "", "verifyStatus": "", "retryable": False,
            "authRequired": False, "lastResult": {},
            # Last auto upload that was refused, so the UI can show it.
            "autoNotice": {},
        }
        #: single-writer arbitration between manual and automatic uploads
        self.worker_lock = threading.Lock()
        self.worker: Optional[threading.Thread] = None
        #: Name of the job the worker owns right now, set synchronously under
        #: ``worker_lock`` so a second request cannot race the first status write.
        self.active_job: Optional[str] = None
        self.pending: List[Dict[str, Any]] = []
        self.tickets: Dict[str, Dict[str, Any]] = {}

    def snapshot_upload(self) -> Dict[str, Any]:
        with self.lock:
            return dict(self.upload)

    def update_upload(self, **changes: Any) -> Dict[str, Any]:
        with self.lock:
            self.upload.update(changes)
            return dict(self.upload)

    def set_state(self, state: str, **changes: Any) -> Dict[str, Any]:
        assert state in self.STATES, state
        with self.lock:
            self.upload.update(changes)
            self.upload["state"] = state
            if state in ("preparing", "uploading", "verifying"):
                self.upload["finishedAt"] = ""
            return dict(self.upload)

    @staticmethod
    def _ticket_ttl(entry: Dict[str, Any], default: int = 600) -> int:
        raw = entry.get("ttl")
        try:
            return max(0, int(default if raw is None else raw))
        except (TypeError, ValueError):
            return int(default)

    def new_ticket(self, ttl_seconds: int = 600) -> str:
        token = secrets.token_urlsafe(24)
        now = time.time()
        ttl = max(0, int(ttl_seconds))
        with self.lock:
            for key in [k for k, v in self.tickets.items()
                        if now - v.get("created", 0) > self._ticket_ttl(v)]:
                self.tickets.pop(key, None)
            self.tickets[token] = {"created": now, "ttl": ttl,
                                   "state": "pending", "cookie": ""}
        return token

    def get_ticket(self, token: str) -> Optional[Dict[str, Any]]:
        """Return a live ticket, enforcing its own TTL on every read."""
        key = str(token or "")
        now = time.time()
        with self.lock:
            entry = self.tickets.get(key)
            if not entry:
                return None
            if now - float(entry.get("created") or 0) > self._ticket_ttl(entry):
                self.tickets.pop(key, None)
                return None
            return dict(entry)

    def set_ticket(self, token: str, **changes: Any) -> bool:
        with self.lock:
            entry = self.tickets.get(str(token or ""))
            if not entry:
                return False
            entry.update(changes)
            return True


def load_quark_config(data_root: pathlib.Path) -> Dict[str, Any]:
    cfg = dict(_QUARK_DEFAULT_CONFIG)
    try:
        path = pathlib.Path(data_root) / _QUARK_CONFIG_FILENAME
        if path.is_file():
            loaded = json.loads(path.read_text("utf-8"))
            if isinstance(loaded, dict):
                cfg.update({k: loaded[k] for k in loaded if k in cfg})
    except Exception:
        logging.warning("quark config unreadable, using defaults", exc_info=True)
    return cfg


def save_quark_config(data_root: pathlib.Path, cfg: Dict[str, Any]) -> None:
    payload = {k: cfg.get(k, _QUARK_DEFAULT_CONFIG[k]) for k in _QUARK_DEFAULT_CONFIG}
    target = pathlib.Path(data_root) / _QUARK_CONFIG_FILENAME
    target.parent.mkdir(parents=True, exist_ok=True)
    tmp = target.with_suffix(".json.tmp")
    tmp.write_text(json.dumps(payload, ensure_ascii=False, indent=2), "utf-8")
    os.replace(tmp, target)


@contextlib.contextmanager
def quark_config_transaction(data_root: pathlib.Path):
    """Read-modify-write the Quark config under one shared lock.

    Yields the freshly loaded config; only the keys the caller actually changed
    are written back, so an upload finishing in the background cannot resurrect
    an older cookie/rootDir or re-enable a toggle the admin just changed.
    """
    with _QUARK_CONFIG_LOCK:
        current = load_quark_config(data_root)
        working = dict(current)
        yield working
        changed = {k: v for k, v in working.items() if current.get(k) != v}
        if changed:
            merged = dict(current)
            merged.update(changed)
            save_quark_config(data_root, merged)


def _record_upload_outcome(data_root: pathlib.Path, name: str, status: str,
                           info: Dict[str, Any]) -> None:
    try:
        with quark_config_transaction(data_root) as cfg:
            cfg["lastUploadAt"] = datetime.now().strftime("%Y-%m-%d %H:%M:%S")
            cfg["lastUploadName"] = name
            cfg["lastUploadStatus"] = status
            cfg["lastUploadMessage"] = "" if status == "ok" else quark_drive.redact_text(
                info.get("message") or info.get("reason") or "", 200
            )
    except Exception:
        logging.warning("cannot persist quark upload outcome", exc_info=True)


def _safe_backup_name(name: object) -> str:
    clean = str(name or "").strip()
    if not clean or ".." in clean or "/" in clean or "\\" in clean:
        raise RuntimeError("备份名称无效")
    if not clean.startswith(_BACKUP_STEM_PREFIX):
        raise RuntimeError("备份名称不在备份目录的命名范围内")
    return clean


def _is_link_like(path: pathlib.Path) -> bool:
    """True for a symlink, junction or any other reparse point."""
    try:
        if path.is_symlink():
            return True
        st = path.lstat()
    except OSError:
        return True
    attrs = getattr(st, "st_file_attributes", 0) or 0
    if attrs & getattr(st, "FILE_ATTRIBUTE_REPARSE_POINT", 0x400):
        return True
    return False


def collect_backup_upload_files(manager: "DatabaseBackupManager",
                                name: str,
                                backup_dir: Optional[pathlib.Path] = None
                                ) -> List[Tuple[pathlib.Path, str]]:
    """Return ``[(absolute_path, remote_relative_dir), ...]`` for one backup.

    The local entry keeps the legacy single-JSON layout, so a valid backup is
    exactly one ``freezer-database-backup-*.json`` file at the top of the backup
    directory.  Nothing else is ever uploaded: no directory walks, no
    symlinks/junctions, no stray logs or sample files.

    ``backup_dir`` pins the root that was validated/reserved by the queue; when
    given it is used instead of re-reading the live config, so a settings switch
    mid-flight cannot redirect the upload to a same-named file elsewhere.
    Direct callers omit it and keep the original behaviour.
    """
    if backup_dir is None:
        directory = manager.backup_directory_status()
        if not directory.get("ok"):
            raise RuntimeError(str(directory.get("message") or "备份目录不可用"))
        backup_dir = pathlib.Path(directory["path"])
    backup_dir = pathlib.Path(backup_dir).resolve()
    clean = _safe_backup_name(name)
    candidate = backup_dir / clean
    if _is_link_like(candidate):
        raise RuntimeError("拒绝上传指向备份目录之外的链接: %s" % clean)
    target = candidate.resolve()
    try:
        target.relative_to(backup_dir)
    except ValueError:
        raise RuntimeError("备份名称无效")
    if target.suffix.lower() != ".json":
        raise RuntimeError("只允许上传备份 JSON")
    if not target.is_file():
        raise RuntimeError("备份文件不存在: %s" % clean)
    return [(target, "")]


def quark_upload_backup(
    manager: "DatabaseBackupManager",
    state: "QuarkRuntimeState",
    name: str,
    cfg: Dict[str, Any],
    backup_dir: Optional[pathlib.Path] = None,
) -> Dict[str, Any]:
    """Upload one backup. Safe to call from a worker thread.

    Public state contract (identical to the Docker entry): ``preparing`` →
    ``uploading`` → ``verifying`` → ``done``/``error``.  A verification
    failure or an exception is always an ``error``, never ``done``.
    """
    if quark_drive is None:
        state.set_state("error", message="quark_drive 模块未加载", name=name,
                        retryable=False)
        return {"ok": False, "state": "error", "message": "quark_drive 模块未加载"}
    data_root = manager.data_root
    try:
        # Keep the live queue visible while preparing (see the Docker entry).
        pending_now = [str(e.get("name") or "") for e in list(state.pending)]
        state.set_state("preparing", name=name, sent=0, total=0, done=0, files=0,
                        verified=0, message="", phase="准备", retryable=False,
                        authRequired=False, verifyLevel="", verifyStatus="",
                        queue=pending_now, queued=len(pending_now),
                        startedAt=utc_now_iso(), lastResult={})
        files = collect_backup_upload_files(manager, name, backup_dir)
        sized: List[Tuple[pathlib.Path, str, int]] = []
        total = 0
        for local_path, remote_dir in files:
            size = local_path.stat().st_size
            sized.append((local_path, remote_dir, size))
            total += size
    except Exception as exc:
        info = quark_drive.classify_error(exc, "准备")
        logging.warning("quark upload prepare failed for %s: %s", name, info["reason"])
        _record_upload_outcome(data_root, name, "failed", info)
        state.set_state("error", name=name, message=info["reason"], phase="准备",
                        retryable=bool(info["retryable"]),
                        authRequired=bool(info["auth"]),
                        finishedAt=utc_now_iso(),
                        lastResult={"ok": False, "state": "error",
                                    "phase": "准备", "message": info["reason"]})
        return {"ok": False, "state": "error", "message": info["reason"],
                "phase": "准备", "authRequired": bool(info["auth"]),
                "retryable": bool(info["retryable"])}

    file_count = len(sized)
    state.update_upload(state="uploading", sent=0, total=int(total), name=name,
                        message="", files=file_count, done=0, verified=0,
                        phase="上传")

    sent_total = 0
    done = 0

    def on_progress(sent: int, whole: int) -> None:
        state.update_upload(state="uploading", sent=int(sent_total + sent),
                            total=int(total), name=name, done=done,
                            files=file_count, phase="上传")

    try:
        uploader = quark_drive.QuarkUploader(
            cookie=str(cfg.get("cookie") or ""),
            root_dir=cfg.get("rootDir") or "FreezerBackup",
            progress=on_progress,
        )
        verified_files = 0
        problems: List[Dict[str, Any]] = []
        # "hash" is only claimed when every mandatory member was hash-matched;
        # this entry has exactly one member, so a single match is the whole set.
        hash_matched = 0

        def verify_level() -> str:
            if file_count and hash_matched == file_count:
                return "hash"
            if hash_matched:
                return "mixed"
            return "size"

        for local_path, remote_dir, size in sized:
            try:
                uploader.put_file(local_path, remote_dir, local_path.name)
            except Exception as exc:
                info = quark_drive.classify_error(exc, "上传")
                problems.append({"file": local_path.name, "phase": "上传",
                                 "reason": info["reason"],
                                 "auth": bool(info["auth"]),
                                 "retryable": bool(info["retryable"])})
                logging.warning("quark upload failed for %s: %s",
                                local_path.name, info["reason"])
                break
            sent_total += size
            done += 1
            state.update_upload(state="verifying", sent=int(sent_total),
                                total=int(total), name=name, done=done,
                                files=file_count, phase="校验")
            try:
                check = uploader.verify_file(
                    remote_dir, local_path.name, size,
                    local_hashes=uploader.local_hashes_for(local_path))
            except Exception as exc:
                info = quark_drive.classify_error(exc, "校验")
                check = {"ok": False, "status": "not_visible",
                         "reason": info["reason"], "auth": bool(info["auth"])}
            if check.get("ok"):
                verified_files += 1
                if check.get("level") == "hash":
                    hash_matched += 1
            else:
                problems.append({
                    "file": local_path.name, "phase": "校验",
                    "status": check.get("status"),
                    "reason": quark_drive.redact_text(check.get("reason") or "校验未通过", 160),
                    "expected": check.get("expected"), "actual": check.get("actual"),
                    "auth": bool(check.get("auth")),
                    "retryable": check.get("status") in ("not_visible", "mismatch"),
                })
                break
            state.update_upload(verifyLevel=verify_level())

        ok = not problems
        level = verify_level()
        if ok:
            _record_upload_outcome(data_root, name, "ok", {"ok": True})
            state.set_state("done", name=name, sent=int(total), total=int(total),
                            done=file_count, files=file_count,
                            verified=verified_files, message="", phase="完成",
                            verifyLevel=level, verifyStatus="ok",
                            retryable=False, authRequired=False,
                            finishedAt=utc_now_iso(),
                            # A successful publish clears any stale refusal.
                            autoNotice={},
                            lastResult={"ok": True, "state": "done",
                                        "files": file_count,
                                        "verified": verified_files,
                                        "bytes": int(total),
                                        "level": level})
            return {"ok": True, "state": "done", "name": name, "bytes": total,
                    "files": file_count, "verifiedFiles": verified_files,
                    "verifyLevel": level}

        first = problems[0]
        auth_required = bool(first.get("auth"))
        retryable = bool(first.get("retryable"))
        message = "%s失败：%s" % (first.get("phase") or "上传",
                                 first.get("reason") or "")
        message = quark_drive.redact_text(message, 200)
        _record_upload_outcome(
            data_root, name,
            "mismatch" if first.get("status") == "mismatch" else "failed",
            {"message": message})
        state.set_state("error", name=name, message=message,
                        phase=str(first.get("phase") or "上传"),
                        retryable=retryable, authRequired=auth_required,
                        verifyStatus=str(first.get("status") or ""),
                        verifyLevel=level, finishedAt=utc_now_iso(),
                        lastResult={"ok": False, "state": "error",
                                    "phase": first.get("phase"),
                                    "message": message,
                                    "file": first.get("file")})
        return {"ok": False, "state": "error", "name": name, "message": message,
                "problems": problems, "authRequired": auth_required,
                "retryable": retryable}
    except Exception as exc:
        info = quark_drive.classify_error(exc, "上传")
        logging.warning("quark upload failed for %s: %s", name, info["reason"])
        _record_upload_outcome(data_root, name, "failed", info)
        state.set_state("error", name=name, message=info["reason"],
                        phase=info["phase"], retryable=bool(info["retryable"]),
                        authRequired=bool(info["auth"]),
                        finishedAt=utc_now_iso(),
                        lastResult={"ok": False, "state": "error",
                                    "message": info["reason"]})
        return {"ok": False, "state": "error", "message": info["reason"],
                "phase": info["phase"], "authRequired": bool(info["auth"]),
                "retryable": bool(info["retryable"])}


def quark_enqueue_upload(
    manager: "DatabaseBackupManager",
    state: "QuarkRuntimeState",
    name: str,
    source: str = "manual",
    cfg: Optional[Dict[str, Any]] = None,
) -> Dict[str, Any]:
    """Reserve the single upload slot, or queue the job, before returning."""
    clean = str(name or "").strip()
    if not clean:
        return {"ok": False, "started": False, "state": "error",
                "message": "name required"}
    with state.worker_lock:
        snapshot = state.snapshot_upload()
        busy = bool(state.active_job)
        if busy and state.active_job == clean:
            return {"ok": True, "started": False, "merged": True,
                    "state": str(snapshot.get("state")), "name": clean,
                    "uploadState": snapshot}
        for entry in state.pending:
            if entry.get("name") == clean:
                return {"ok": True, "started": False, "merged": True,
                        "queued": True, "state": "queued", "name": clean,
                        "position": state.pending.index(entry) + 1,
                        "uploadState": snapshot}
        job = _new_upload_job(clean, source, manager.data_root)
        if busy:
            if len(state.pending) >= _QUARK_QUEUE_LIMIT:
                return {"ok": False, "started": False, "state": "queue_full",
                        "message": "上传队列已满，请稍后再试",
                        "uploadState": snapshot}
            # Validate + reserve atomically: retention/delete cannot collect the
            # backup between "queued" and the worker starting.
            key = _reserve_verified_job(manager, state, job)
            if key is None:
                return {"ok": False, "started": False, "state": "not_found",
                        "message": str(job.get("invalidReason") or "备份不存在或不可上传"),
                        "uploadState": state.snapshot_upload()}
            job["guardKey"] = key
            state.pending.append(job)
            queue = [str(e.get("name") or "") for e in state.pending]
            state.update_upload(queue=queue, queued=len(queue))
            return {"ok": True, "started": False, "queued": True,
                    "state": "queued", "name": clean,
                    "position": len(state.pending),
                    "uploadState": state.snapshot_upload()}
        key = _reserve_verified_job(manager, state, job)
        if key is None:
            return {"ok": False, "started": False, "state": "not_found",
                    "message": str(job.get("invalidReason") or "备份不存在或不可上传"),
                    "uploadState": state.snapshot_upload()}
        job["guardKey"] = key
        state.pending.append(job)
        state.active_job = clean
        queue = [str(e.get("name") or "") for e in state.pending]
        state.set_state("queued", name=clean, queue=queue, queued=len(queue))
        worker = threading.Thread(target=_quark_drain_queue,
                                  args=(manager, state), daemon=True,
                                  name="quark-upload")
        state.worker = worker
        try:
            worker.start()
        except Exception as exc:
            state.pending.pop()
            state.active_job = None
            manager.release_upload(clean, key=key)
            state.update_upload(queue=[], queued=0, state="idle")
            return {"ok": False, "started": False, "state": "error",
                    "message": "无法启动上传线程: %s" % type(exc).__name__}
    return {"ok": True, "started": True, "state": "queued", "name": clean,
            "uploadState": state.snapshot_upload()}


def _reserve_verified_job(manager: "DatabaseBackupManager",
                          state: "QuarkRuntimeState",
                          job: Dict[str, Any]) -> Optional[str]:
    """Validate the job's backup and reserve it under one guard-lock hold."""
    name = str(job.get("name") or "")
    try:
        directory = manager.backup_directory_status()
        if not directory.get("ok"):
            job["invalidReason"] = str(directory.get("message") or "备份目录不可用")
            return None
        backup_dir = pathlib.Path(directory["path"]).resolve()
        with manager.upload_guard_lock:
            target = (backup_dir / name)
            if _is_link_like(target) or not target.exists():
                job["invalidReason"] = "备份不存在或不可上传: %s" % name
                return None
            key = manager.reserve_upload(name, backup_dir)
            if not key:
                job["invalidReason"] = "无法确定备份路径: %s" % name
                return None
            job["backupDir"] = str(backup_dir)
            return key
    except Exception as exc:
        job["invalidReason"] = (quark_drive.redact_text(exc, 160)
                                if quark_drive else str(exc))
        return None


def _same_backup_dir(manager: "DatabaseBackupManager", expected: str) -> bool:
    """True when the live backup directory is still the one the job was queued in."""
    try:
        directory = manager.backup_directory_status()
        if not directory.get("ok"):
            return False
        live = str(pathlib.Path(directory["path"]).resolve())
        return live == str(pathlib.Path(expected).resolve())
    except (OSError, RuntimeError, ValueError, TypeError):
        return False


def _quark_drain_queue(manager: "DatabaseBackupManager",
                       state: "QuarkRuntimeState") -> None:
    """Run queued uploads in order; re-validate each target right before it runs."""
    while True:
        with state.worker_lock:
            if not state.pending:
                state.worker = None
                state.active_job = None
                state.update_upload(queue=[], queued=0)
                return
            job = state.pending.pop(0)
            state.active_job = str(job.get("name") or "")
            queue = [str(e.get("name") or "") for e in state.pending]
        try:
            _run_one_queued_upload(manager, state, job, queue)
        except Exception:
            # Last line of defence: the queue must never wedge.
            logging.exception("quark queue worker: unhandled job error")


def _run_one_queued_upload(manager: "DatabaseBackupManager",
                           state: "QuarkRuntimeState",
                           job: Dict[str, Any],
                           queue: List[str]) -> None:
    """Run one queued job, always releasing its retention guard."""
    name = str(job.get("name") or "")
    source = str(job.get("source") or "manual")
    guard_key = job.get("guardKey") or None
    job_dir = job.get("backupDir") or None
    released = False
    try:
        if quark_drive is None:
            manager.release_upload(name, key=guard_key)
            released = True
            state.set_state("error", name=name, message="quark_drive 模块未加载",
                            retryable=False, queue=queue, queued=len(queue))
            return
        cfg = load_quark_config(manager.data_root)
        problem = ""
        if source != "manual" and not cfg.get("autoUpload"):
            problem = "自动上传已关闭，已跳过排队任务"
        elif not str(cfg.get("cookie") or "").strip():
            problem = "网盘登录已失效，已跳过排队任务"
        elif job.get("rootDir") and str(cfg.get("rootDir") or "") != job["rootDir"]:
            problem = "网盘目录已变更，已跳过排队任务"
        elif (quark_cookie_fingerprint(str(cfg.get("cookie") or ""))
              != str(job.get("cookieFingerprint") or "")):
            # Fail closed: an empty/stale fingerprint means we cannot prove this
            # is still the account the job was queued for.
            problem = ("网盘账号或登录状态已变更，已跳过排队任务"
                       if job.get("cookieFingerprint")
                       else "无法确认排队任务的目标账号，已跳过排队任务")
        elif not job_dir:
            # Without a pinned directory we cannot prove which bytes this job
            # refers to, so refuse instead of resolving the live config later.
            problem = "排队任务缺少已绑定的备份目录，已跳过"
        else:
            # The local backup directory moved: the same name is now different
            # data, so never upload it (nor keep it locked).
            if not _same_backup_dir(manager, job_dir):
                problem = "本地备份目录已变更，已跳过排队任务"
            else:
                ok, _why = quark_drive.cookie_has_login(str(cfg.get("cookie") or ""))
                if not ok:
                    problem = "网盘凭据不完整，已跳过排队任务"
        if problem:
            manager.release_upload(name, key=guard_key)
            released = True
            logging.info("quark queued upload %s skipped: %s", name, problem)
            state.set_state("paused", name=name, message=problem,
                            retryable=False, authRequired=False,
                            queue=queue, queued=len(queue),
                            finishedAt=utc_now_iso(),
                            lastResult={"ok": False, "state": "paused",
                                        "message": problem})
            return
        state.update_upload(queue=queue, queued=len(queue), name=name)
        try:
            # Upload from the pinned directory, not from a later re-resolution.
            quark_upload_backup(manager, state, name, cfg,
                                backup_dir=pathlib.Path(job_dir))
        finally:
            manager.release_upload(name, key=guard_key)
            released = True
    except Exception:
        logging.exception("quark queued upload crashed for %s", name)
        state.set_state("error", name=name, message="上传任务异常终止",
                        retryable=True, queue=queue, queued=len(queue))
    finally:
        if not released:
            manager.release_upload(name, key=guard_key)


def auto_upload_backup(manager: "DatabaseBackupManager", state: "QuarkRuntimeState",
                       run_result: Any) -> bool:
    """Queue an upload for a freshly created backup (manual or scheduled).

    A refusal is recorded in ``autoNotice`` so the UI can show it instead of the
    accept being silently skipped.
    """
    if quark_drive is None or manager is None:
        return False
    name = ""
    try:
        if not isinstance(run_result, dict) or not run_result.get("ok"):
            return False
        name = str(run_result.get("name") or run_result.get("filename") or "").strip()
        cfg = load_quark_config(manager.data_root)
        if not cfg.get("autoUpload"):
            return False
        ok, why = quark_drive.cookie_has_login(str(cfg.get("cookie") or ""))
        if not ok:
            logging.info("quark auto-upload skipped: cookie is not logged in")
            _note_auto_refusal(state, name, "not_configured",
                               "自动上传已开启，但网盘登录不可用：%s" % why)
            return False
        if not name:
            return False
        accepted = quark_enqueue_upload(manager, state, name, source="auto", cfg=cfg)
        ok = bool(accepted.get("started") or accepted.get("queued")
                  or accepted.get("merged"))
        if ok:
            logging.info("quark auto-upload accepted for %s (%s)", name,
                         "started" if accepted.get("started") else "queued")
            return True
        state_text = str(accepted.get("state") or "")
        reason = str(accepted.get("message") or "")
        if state_text == "queue_full":
            _note_auto_refusal(state, name, "queue_full",
                               "自动上传排队已满，未能排队：%s" % name)
        elif state_text == "not_found":
            _note_auto_refusal(state, name, "not_found",
                               "自动上传找不到有效备份：%s" % (reason or name))
        else:
            _note_auto_refusal(state, name, state_text or "rejected",
                               "自动上传未被接受：%s" % (reason or name))
        logging.info("quark auto-upload rejected for %s: %s", name, state_text)
        return False
    except Exception:
        logging.warning("quark auto-upload hook failed", exc_info=True)
        try:
            _note_auto_refusal(state, name, "error", "自动上传钩子异常，未排队")
        except Exception:
            pass
        return False


def _note_auto_refusal(state: "QuarkRuntimeState", name: str, code: str,
                       message: str) -> None:
    """Record the most recent automatic-upload refusal (never touches progress)."""
    if quark_drive is not None:
        message = quark_drive.redact_text(message, 160)
    state.update_upload(autoNotice={
        "code": code,
        "name": str(name or ""),
        "message": str(message or ""),
        "at": utc_now_iso(),
    })


def _path_is_within(path: pathlib.Path, root: pathlib.Path) -> bool:
    try:
        path.resolve().relative_to(root.resolve())
        return True
    except ValueError:
        return False


def _parse_backup_roots(raw: object) -> List[pathlib.Path]:
    """Parse explicitly mounted backup roots without granting broad filesystem access."""
    text = str(raw or "").strip()
    if not text:
        return []
    parts = text.split(os.pathsep)
    # Docker/Linux commonly uses ':', while compose files edited on Windows
    # sometimes still use ';'.  Never split Windows drive letters on Windows.
    if os.pathsep != ";":
        expanded: List[str] = []
        for part in parts:
            expanded.extend(part.split(";"))
        parts = expanded
    roots: List[pathlib.Path] = []
    seen: set[str] = set()
    for part in parts:
        value = part.strip()
        if not value:
            continue
        try:
            path = pathlib.Path(value).expanduser().resolve()
        except (OSError, RuntimeError):
            continue
        key = str(path).casefold() if os.name == "nt" else str(path)
        if path.is_absolute() and key not in seen:
            roots.append(path)
            seen.add(key)
    return roots


def _native_windows_folder_picker(title: str = "选择备份文件夹") -> Dict[str, Any]:
    """Open the Windows Shell folder picker without adding a GUI dependency."""
    if not _HAS_WIN32:
        return {"ok": False, "message": "Windows 原生目录选择器仅适用于桌面版"}
    ole_initialized = False
    try:
        ole32 = ctypes.windll.ole32
        ole32.OleInitialize.argtypes = [ctypes.c_void_p]
        ole32.OleInitialize.restype = ctypes.c_long
        ole32.OleUninitialize.argtypes = []
        ole32.OleUninitialize.restype = None
        ole_result = ole32.OleInitialize(None)
        ole_initialized = ole_result in (0, 1)

        class BrowseInfo(ctypes.Structure):
            _fields_ = [
                ("hwndOwner", wintypes.HWND),
                ("pidlRoot", ctypes.c_void_p),
                ("pszDisplayName", wintypes.LPWSTR),
                ("lpszTitle", ctypes.c_wchar_p),
                ("ulFlags", wintypes.UINT),
                ("lpfn", ctypes.c_void_p),
                ("lParam", wintypes.LPARAM),
                ("iImage", ctypes.c_int),
            ]

        shell32 = ctypes.windll.shell32
        ole32 = ctypes.windll.ole32
        shell32.SHBrowseForFolderW.argtypes = [ctypes.POINTER(BrowseInfo)]
        shell32.SHBrowseForFolderW.restype = ctypes.c_void_p
        shell32.SHGetPathFromIDListW.argtypes = [ctypes.c_void_p, wintypes.LPWSTR]
        shell32.SHGetPathFromIDListW.restype = wintypes.BOOL
        ole32.CoTaskMemFree.argtypes = [ctypes.c_void_p]
        ole32.CoTaskMemFree.restype = None

        display_name = ctypes.create_unicode_buffer(32768)
        browse_info = BrowseInfo(
            hwndOwner=None,
            pidlRoot=None,
            pszDisplayName=display_name,
            lpszTitle=title,
            ulFlags=0x0001 | 0x0040,  # BIF_RETURNONLYFSDIRS | BIF_NEWDIALOGSTYLE
            lpfn=None,
            lParam=0,
            iImage=0,
        )
        item_id_list = shell32.SHBrowseForFolderW(ctypes.byref(browse_info))
        if not item_id_list:
            return {"ok": True, "cancelled": True}
        try:
            selected_path = ctypes.create_unicode_buffer(32768)
            if not shell32.SHGetPathFromIDListW(item_id_list, selected_path):
                return {"ok": False, "message": "所选位置不是可用的文件夹"}
            path = str(selected_path.value or "").strip()
            if not path:
                return {"ok": False, "message": "未能读取所选文件夹"}
            return {"ok": True, "cancelled": False, "path": path}
        finally:
            ole32.CoTaskMemFree(item_id_list)
    except Exception as exc:
        logging.exception("Windows folder picker failed")
        return {"ok": False, "message": f"无法打开原生目录选择器: {exc}"}
    finally:
        if ole_initialized:
            with contextlib.suppress(Exception):
                ctypes.windll.ole32.OleUninitialize()


def atomic_write_json_existing_parent(path: pathlib.Path, payload: object) -> None:
    """Atomically write a backup without recreating a deleted external directory."""
    parent = path.parent
    if not parent.is_dir():
        raise OSError(f"备份目录不存在: {parent}")
    temp_path = path.with_suffix(path.suffix + ".tmp")
    try:
        temp_path.write_text(json.dumps(payload, ensure_ascii=False, indent=2), encoding="utf-8")
        os.replace(temp_path, path)
    finally:
        with contextlib.suppress(Exception):
            if temp_path.exists():
                temp_path.unlink()


def build_database_backup_payload(
    storage: MountedFsStorage,
    auth_store: MiniProgramAuthStore,
) -> Dict[str, Any]:
    manifest_res = storage.read_json(MANIFEST_FILE)
    manifest = None
    if manifest_res.get("ok"):
        manifest = normalize_remote_manifest(manifest_res.get("data"))
        if manifest is None:
            raise RuntimeError("Invalid manifest.json schema: normalize_remote_manifest returned None")
    else:
        mstatus = int(manifest_res.get("status") or 0)
        if mstatus not in (0, 404, 204):
            raise RuntimeError(f"Failed to read manifest.json: {manifest_res.get('message')} (status {mstatus})")
    index = None
    if manifest:
        index_file = normalize_storage_path(manifest.get("boxesIndexFile") or BOXES_INDEX_FILE) or BOXES_INDEX_FILE
        index_res = storage.read_json(index_file)
        if index_res.get("ok"):
            index = normalize_remote_index(index_res.get("data"))
            if index is None:
                raise RuntimeError(f"Invalid {index_file} schema: normalize_remote_index returned None")
        else:
            istatus = int(index_res.get("status") or 0)
            if istatus not in (0, 404, 204):
                raise RuntimeError(f"Failed to read {index_file}: {index_res.get('message')} (status {istatus})")
    if index is None:
        index = create_empty_remote_index()
    if manifest is None:
        manifest = {}
    boxes = {}
    vial_updated_at = {}
    failed_boxes = []
    deleted = normalize_deleted_boxes_map(index.get("deletedBoxes"))
    meta_map = normalize_box_meta_map(index.get("boxMeta"))
    for box_id, meta in meta_map.items():
        if box_id in deleted:
            continue
        box_file = normalize_storage_path(meta.get("file") or build_box_shard_file_name(box_id)) or build_box_shard_file_name(box_id)
        box_res = storage.read_json(box_file)
        if not box_res.get("ok"):
            failed_boxes.append({"boxId": box_id, "file": box_file, "message": str(box_res.get("message") or "read failed")})
            continue
        raw = box_res.get("data") or {}
        box_payload = raw.get("box") or {}
        if not isinstance(box_payload.get("vials"), dict):
            box_payload["vials"] = {}
        boxes[box_id] = box_payload
        vua = raw.get("vialUpdatedAt")
        if isinstance(vua, dict):
            vial_updated_at[box_id] = {str(k): str(v) for k, v in vua.items()}
    if failed_boxes:
        raise RuntimeError(f"Failed to load box shards: {json.dumps(failed_boxes, ensure_ascii=False)}")
    log_files = {}
    if isinstance(manifest.get("logsFiles"), dict):
        log_files = manifest["logsFiles"]
    cell_logs = []
    backup_logs = []
    cell_file = normalize_storage_path(log_files.get("cellChange") or "logs/cell_change_tail.json") or "logs/cell_change_tail.json"
    cell_res = storage.read_json(cell_file)
    if cell_res.get("ok"):
        cell_data = cell_res.get("data")
        if isinstance(cell_data, list):
            cell_logs = cell_data
        elif isinstance(cell_data, dict) and isinstance(cell_data.get("logs"), list):
            cell_logs = cell_data.get("logs") or []
    sync_file = normalize_storage_path(log_files.get("sync") or "logs/sync_tail.json") or "logs/sync_tail.json"
    sync_res = storage.read_json(sync_file)
    if sync_res.get("ok"):
        sync_data = sync_res.get("data")
        if isinstance(sync_data, list):
            backup_logs = sync_data
        elif isinstance(sync_data, dict) and isinstance(sync_data.get("logs"), list):
            backup_logs = sync_data.get("logs") or []
    auth = auth_store.export_users_config() if auth_store else {}
    return {
        "schema": "freezer-database-backup-v1",
        "exportedAt": utc_now_iso(),
        "auth": auth,
        "data": {
            "folders": index.get("folders") or {},
            "boxes": boxes,
            "vialUpdatedAt": vial_updated_at,
            "deletedBoxes": index.get("deletedBoxes") or {},
            "announcements": index.get("announcements") or [],
        },
        "logs": {
            "cellChangeLogs": cell_logs,
            "backupLogs": backup_logs,
        },
    }


class DatabaseBackupManager:
    def __init__(
        self,
        data_root: pathlib.Path,
        storage: MountedFsStorage,
        auth_store: MiniProgramAuthStore,
        desktop_mode: bool = False,
        allowed_external_roots: Optional[Iterable[pathlib.Path]] = None,
    ) -> None:
        self.data_root = data_root.resolve()
        self.storage = storage
        self.auth_store = auth_store
        self.desktop_mode = bool(desktop_mode and _HAS_WIN32)
        self.allowed_external_roots: List[pathlib.Path] = []
        seen_roots: set[str] = set()
        for root in allowed_external_roots or []:
            try:
                resolved_root = pathlib.Path(root).expanduser().resolve()
            except (OSError, RuntimeError):
                continue
            key = str(resolved_root).casefold() if os.name == "nt" else str(resolved_root)
            if resolved_root.is_absolute() and key not in seen_roots:
                self.allowed_external_roots.append(resolved_root)
                seen_roots.add(key)
        self.config_path = self.data_root / _BACKUP_CONFIG_FILENAME
        self._config: Dict[str, Any] = dict(_DEFAULT_BACKUP_CONFIG)
        self._lock = threading.Lock()
        self._running = False
        #: Names an upload worker currently holds open (retention/delete guard).
        self._upload_guards: Dict[str, int] = {}
        self.upload_guard_lock = threading.RLock()
        self._load_config()
        self._ensure_default_directory()

    # ------------------------------------------------------- upload guards
    def _guard_key(self, name: str, backup_dir: Optional[pathlib.Path] = None) -> str:
        """Identity of a backup: its *actual* absolute path, not just the name."""
        clean = str(name or "").strip()
        if not clean:
            return ""
        try:
            root = pathlib.Path(backup_dir) if backup_dir is not None \
                else pathlib.Path(self._backup_directory())
            root = root.resolve()
        except (OSError, RuntimeError, ValueError):
            root = None
        if root is None:
            return clean
        try:
            return str((root / clean).resolve()).casefold()
        except (OSError, RuntimeError, ValueError):
            return str(root / clean).casefold()

    def reserve_upload(self, name: str,
                       backup_dir: Optional[pathlib.Path] = None) -> str:
        """Mark a backup in-use. Returns the reservation key for release."""
        key = self._guard_key(name, backup_dir)
        if not key:
            return ""
        with self.upload_guard_lock:
            self._upload_guards[key] = int(self._upload_guards.get(key, 0)) + 1
        return key

    def release_upload(self, name: str,
                       backup_dir: Optional[pathlib.Path] = None,
                       key: Optional[str] = None) -> None:
        """Release *this* reservation only (never someone else's slot)."""
        target = key or self._guard_key(name, backup_dir)
        if not target:
            return
        with self.upload_guard_lock:
            remaining = int(self._upload_guards.get(target, 0)) - 1
            if remaining > 0:
                self._upload_guards[target] = remaining
            else:
                self._upload_guards.pop(target, None)

    def is_upload_active(self, name: str,
                         backup_dir: Optional[pathlib.Path] = None) -> bool:
        key = self._guard_key(name, backup_dir)
        if not key:
            return False
        with self.upload_guard_lock:
            return int(self._upload_guards.get(key, 0)) > 0

    def active_upload_names(self) -> List[str]:
        with self.upload_guard_lock:
            return sorted(self._upload_guards)

    def is_upload_active_path(self, path: pathlib.Path) -> bool:
        try:
            key = str(pathlib.Path(path).resolve()).casefold()
        except (OSError, RuntimeError, ValueError):
            return False
        with self.upload_guard_lock:
            return int(self._upload_guards.get(key, 0)) > 0

    def _load_config(self) -> Dict[str, Any]:
        try:
            cfg = dict(_DEFAULT_BACKUP_CONFIG)
            if self.config_path.is_file():
                raw = json.loads(self.config_path.read_text(encoding="utf-8"))
                if isinstance(raw, dict):
                    cfg.update(raw)
            migrated = False
            if self.desktop_mode:
                raw_dir = str(cfg.get("backupDir") or "").strip()
                if raw_dir:
                    try:
                        candidate = pathlib.Path(raw_dir).expanduser()
                        if not candidate.is_absolute():
                            absolute_dir = (self.data_root / candidate).resolve()
                            if _path_is_within(absolute_dir, self.data_root):
                                cfg["backupDir"] = str(absolute_dir)
                                migrated = True
                    except (OSError, RuntimeError, ValueError):
                        pass
            self._config = cfg
            if migrated:
                atomic_write_json(self.config_path, self._config)
        except Exception as exc:
            logging.warning("Failed to load backup config: %s", exc)
        return dict(self._config)

    def _save_config(self, updates: Optional[Dict[str, Any]] = None) -> Dict[str, Any]:
        with self._lock:
            if updates:
                self._config.update(updates)
            atomic_write_json(self.config_path, self._config)
            return dict(self._config)

    def _config_snapshot(self) -> Dict[str, Any]:
        with self._lock:
            return dict(self._config)

    def _ensure_default_directory(self) -> None:
        raw = str(self._config_snapshot().get("backupDir") or "").strip().replace("\\", "/")
        default_path = (self.data_root / "database-backups").resolve()
        try:
            configured_path = pathlib.Path(raw).expanduser()
            if not configured_path.is_absolute():
                configured_path = (self.data_root / configured_path).resolve()
            is_default = configured_path.resolve() == default_path
        except (OSError, RuntimeError, ValueError):
            is_default = raw in ("", "database-backups")
        if raw not in ("", "database-backups") and not is_default:
            return
        try:
            default_path.mkdir(parents=True, exist_ok=True)
        except OSError as exc:
            logging.warning("Cannot create default database backup directory: %s", exc)
        if self.desktop_mode:
            try:
                configured_path = pathlib.Path(raw).expanduser()
                if not configured_path.is_absolute() or configured_path.resolve() == default_path:
                    self._save_config({"backupDir": str(default_path)})
            except (OSError, RuntimeError, ValueError):
                pass

    def _resolve_backup_directory(self, raw: object = None) -> Dict[str, Any]:
        text = str(
            self._config_snapshot().get("backupDir") if raw is None else raw
        ).strip()
        if not text:
            text = "database-backups"
        if "\x00" in text:
            return {"ok": False, "message": "备份目录包含无效字符"}
        if any(part == ".." for part in re.split(r"[\\/]", text)):
            return {"ok": False, "message": "备份目录不能包含上级路径"}
        try:
            candidate = pathlib.Path(text).expanduser()
            if not candidate.is_absolute():
                candidate = self.data_root / candidate
            resolved = candidate.resolve()
        except (OSError, RuntimeError, ValueError) as exc:
            return {"ok": False, "message": f"备份目录无效: {exc}"}

        if _path_is_within(resolved, self.data_root):
            mode = "data"
        elif self.desktop_mode:
            mode = "external"
        else:
            matching_root = next(
                (root for root in self.allowed_external_roots if _path_is_within(resolved, root)),
                None,
            )
            if matching_root is None:
                return {
                    "ok": False,
                    "message": "服务器只允许 /app/data 或 FREEZER_BACKUP_ROOTS 声明的挂载目录",
                }
            mode = "external"
        return {"ok": True, "path": resolved, "mode": mode}

    def _directory_status(self, resolution: Dict[str, Any]) -> Dict[str, Any]:
        if not resolution.get("ok"):
            return {"ok": False, "message": str(resolution.get("message") or "备份目录无效")}
        path = pathlib.Path(resolution["path"])
        if not path.exists():
            return {"ok": False, "message": f"备份目录不存在: {path}"}
        if not path.is_dir():
            return {"ok": False, "message": f"备份路径不是文件夹: {path}"}
        if not os.access(path, os.W_OK):
            return {"ok": False, "message": f"备份目录不可写: {path}"}
        probe = path / f".freezer-backup-write-test-{secrets.token_hex(8)}"
        try:
            with probe.open("x", encoding="utf-8") as fh:
                fh.write("ok")
                fh.flush()
            probe.unlink(missing_ok=True)
        except OSError as exc:
            with contextlib.suppress(OSError):
                probe.unlink()
            return {"ok": False, "message": f"备份目录不可写: {path} ({exc})"}
        return {"ok": True, "message": ""}

    def _resolve_and_validate(self, raw: object = None) -> Dict[str, Any]:
        resolution = self._resolve_backup_directory(raw)
        status = self._directory_status(resolution)
        result = dict(resolution)
        result.update(status)
        return result

    def _display_path(self, path: pathlib.Path) -> str:
        if _path_is_within(path, self.data_root):
            relative = path.resolve().relative_to(self.data_root)
            return "" if str(relative) == "." else relative.as_posix()
        return str(path)

    def _stored_path(self, path: pathlib.Path, mode: str) -> str:
        if self.desktop_mode or mode == "external":
            return str(path)
        relative = path.resolve().relative_to(self.data_root)
        return relative.as_posix() or "."

    def _external_root_for(self, path: pathlib.Path) -> Optional[pathlib.Path]:
        matches = [root for root in self.allowed_external_roots if _path_is_within(path, root)]
        return max(matches, key=lambda root: len(root.parts), default=None)

    def _parent_path(self, path: pathlib.Path) -> str:
        resolved = path.resolve()
        if _path_is_within(resolved, self.data_root):
            relative = resolved.relative_to(self.data_root)
            if len(relative.parts) <= 1:
                return ""
            return pathlib.PurePosixPath(*relative.parts[:-1]).as_posix()
        root = self._external_root_for(resolved)
        if root is None or resolved == root:
            return ""
        parent = resolved.parent
        return str(parent) if _path_is_within(parent, root) else str(root)

    def get_config(self) -> Dict[str, Any]:
        cfg = self._config_snapshot()
        resolution = self._resolve_backup_directory(cfg.get("backupDir"))
        if resolution.get("ok"):
            path = pathlib.Path(resolution["path"])
            directory_status = self._directory_status(resolution)
            cfg["backupDirAbsolute"] = str(path)
            cfg["backupDirMode"] = resolution.get("mode") or "data"
            cfg["backupDirAvailable"] = bool(directory_status.get("ok"))
            cfg["backupDirError"] = str(directory_status.get("message") or "")
        else:
            cfg["backupDirAbsolute"] = str(cfg.get("backupDir") or "")
            cfg["backupDirMode"] = "invalid"
            cfg["backupDirAvailable"] = False
            cfg["backupDirError"] = str(resolution.get("message") or "备份目录无效")
        cfg["nativeFolderPicker"] = self.desktop_mode
        cfg["allowedBackupRoots"] = [str(root) for root in self.allowed_external_roots]
        return cfg

    def update_config(self, updates: Dict[str, Any]) -> Dict[str, Any]:
        allowed_keys = {"enabled", "intervalHours", "retentionCount", "backupDir"}
        filtered = {}
        for k in allowed_keys:
            if k in updates:
                filtered[k] = updates[k]
        if "enabled" in filtered and not isinstance(filtered["enabled"], bool):
            return {"ok": False, "message": "enabled must be boolean"}
        if "intervalHours" in filtered:
            try:
                v = int(filtered["intervalHours"])
            except (TypeError, ValueError):
                return {"ok": False, "message": "intervalHours must be a number"}
            if v < 1 or v > 720:
                return {"ok": False, "message": "intervalHours must be 1-720"}
            filtered["intervalHours"] = v
        if "retentionCount" in filtered:
            try:
                v = int(filtered["retentionCount"])
            except (TypeError, ValueError):
                return {"ok": False, "message": "retentionCount must be a number"}
            if v < 1 or v > 100:
                return {"ok": False, "message": "retentionCount must be 1-100"}
            filtered["retentionCount"] = v
        if "backupDir" in filtered:
            resolution = self._resolve_and_validate(filtered["backupDir"])
            if not resolution.get("ok"):
                return {"ok": False, "message": str(resolution.get("message") or "备份目录不可用")}
            filtered["backupDir"] = self._stored_path(pathlib.Path(resolution["path"]), str(resolution["mode"]))
        elif filtered.get("enabled"):
            resolution = self._resolve_and_validate()
            if not resolution.get("ok"):
                return {"ok": False, "message": str(resolution.get("message") or "备份目录不可用")}
        self._save_config(filtered)
        return {"ok": True, "config": self.get_config()}

    def _backup_directory(self) -> pathlib.Path:
        resolution = self._resolve_and_validate()
        if not resolution.get("ok"):
            raise OSError(str(resolution.get("message") or "备份目录不可用"))
        return pathlib.Path(resolution["path"])

    def backup_directory_status(self) -> Dict[str, Any]:
        return self._resolve_and_validate()

    def build_payload(self) -> Dict[str, Any]:
        return build_database_backup_payload(self.storage, self.auth_store)

    def run_backup(self, reason: str = "manual") -> Dict[str, Any]:
        with self._lock:
            if self._running:
                return {"ok": False, "message": "Backup already in progress"}
            self._running = True
        try:
            directory = self._resolve_and_validate()
            if not directory.get("ok"):
                message = str(directory.get("message") or "备份目录不可用")
                self._save_config({"lastRunAt": utc_now_iso(), "lastStatus": "failed", "lastMessage": message})
                return {"ok": False, "message": message}
            backup_dir = pathlib.Path(directory["path"])
            payload = self.build_payload()
            now = time.time()
            ts = time.strftime("%Y%m%d-%H%M%S", time.gmtime(now)) + f"-{int(now * 1000) % 1000:03d}"
            filename = f"freezer-database-backup-{ts}.json"
            filepath = backup_dir / filename
            atomic_write_json_existing_parent(filepath, payload)
            file_size = filepath.stat().st_size
            self._apply_retention(backup_dir)
            result = {
                "ok": True,
                "filename": filename,
                "path": str(filepath),
                "size": file_size,
                "createdAt": utc_now_iso(),
            }
            self._save_config({"lastRunAt": utc_now_iso(), "lastStatus": "ok", "lastMessage": f"{reason} backup ok"})
            return result
        except Exception as exc:
            logging.exception("Backup failed")
            self._save_config({"lastRunAt": utc_now_iso(), "lastStatus": "failed", "lastMessage": str(exc)})
            return {"ok": False, "message": str(exc)}
        finally:
            with self._lock:
                self._running = False

    def _apply_retention(self, backup_dir: pathlib.Path) -> None:
        cfg = self.get_config()
        max_count = int(cfg.get("retentionCount") or 14)
        if max_count < 1:
            return
        pattern = "freezer-database-backup-*.json"
        files = sorted(backup_dir.glob(pattern), key=lambda p: p.stat().st_mtime, reverse=True)
        for old in files[max_count:]:
            # Check-and-delete is atomic vs. reserve_upload(): a reservation
            # landing in between must not lose a backup an upload is reading.
            with self.upload_guard_lock:
                try:
                    key = str(old.resolve()).casefold()
                except (OSError, RuntimeError, ValueError):
                    continue
                if int(self._upload_guards.get(key, 0)) > 0:
                    logging.info("Keeping in-use backup %s during retention", old.name)
                    continue
                try:
                    old.unlink()
                except Exception as exc:
                    logging.warning("Failed to remove old backup %s: %s", old.name, exc)

    def list_backups(self) -> Dict[str, Any]:
        directory = self._resolve_and_validate()
        if not directory.get("ok"):
            return {"ok": False, "message": str(directory.get("message") or "备份目录不可用"), "backups": []}
        backup_dir = pathlib.Path(directory["path"])
        results = []
        for p in sorted(backup_dir.glob("freezer-database-backup-*.json"), key=lambda x: x.stat().st_mtime, reverse=True):
            stat = p.stat()
            created = time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime(stat.st_mtime))
            results.append({
                "name": p.name,
                "path": str(p),
                "size": stat.st_size,
                "createdAt": created,
            })
        return {"ok": True, "backups": results, "directory": str(backup_dir)}

    def backup_file_path(self, name: str) -> Optional[pathlib.Path]:
        directory = self._resolve_and_validate()
        if not directory.get("ok"):
            return None
        backup_dir = pathlib.Path(directory["path"])
        if not name or ".." in name or "/" in name or "\\" in name:
            return None
        if not name.startswith("freezer-database-backup-") or not name.endswith(".json"):
            return None
        target = (backup_dir / name).resolve()
        try:
            target.relative_to(backup_dir.resolve())
        except ValueError:
            return None
        if not target.is_file():
            return None
        return target

    def delete_backup(self, name: str) -> Dict[str, Any]:
        directory = self._resolve_and_validate()
        if not directory.get("ok"):
            return {"ok": False, "message": str(directory.get("message") or "备份目录不可用")}
        fp = self.backup_file_path(name)
        if fp is None:
            return {"ok": False, "message": "Backup file not found or invalid"}
        # Atomic "not reserved, therefore delete", under the same lock the queue
        # uses for "exists, therefore reserve".
        with self.upload_guard_lock:
            try:
                key = str(pathlib.Path(fp).resolve()).casefold()
            except (OSError, RuntimeError, ValueError):
                return {"ok": False, "message": "Backup file not found or invalid"}
            if int(self._upload_guards.get(key, 0)) > 0:
                return {"ok": False, "busy": True,
                        "message": "该备份正在上传，请等待上传结束后再删除"}
            try:
                pathlib.Path(fp).unlink()
                return {"ok": True, "message": f"Deleted {name}"}
            except Exception as exc:
                return {"ok": False, "message": str(exc)}

    def list_folders(self, rel_path: str = "") -> Dict[str, Any]:
        raw = str(rel_path or "").strip()
        if not raw:
            target = self.data_root
        else:
            resolution = self._resolve_backup_directory(raw)
            if not resolution.get("ok"):
                return {"ok": False, "message": str(resolution.get("message") or "目录路径无效")}
            target = pathlib.Path(resolution["path"])
        if not target.exists():
            return {"ok": False, "message": f"目录不存在: {target}"}
        if not target.is_dir():
            return {"ok": False, "message": f"路径不是文件夹: {target}"}
        current_path = self._display_path(target)
        folders = []
        try:
            entries = sorted(target.iterdir(), key=lambda x: x.name.lower())
        except OSError as exc:
            return {"ok": False, "message": f"无法读取目录: {target} ({exc})"}
        for entry in entries:
            try:
                if entry.is_dir():
                    resolved_entry = entry.resolve()
                    allowed = self._resolve_backup_directory(str(resolved_entry))
                    if allowed.get("ok"):
                        folders.append({
                            "name": entry.name,
                            "path": self._display_path(resolved_entry),
                        })
            except (OSError, RuntimeError):
                continue
        if target == self.data_root:
            for root in self.allowed_external_roots:
                if root == self.data_root or not root.is_dir() or _path_is_within(root, self.data_root):
                    continue
                folders.append({
                    "name": root.name or str(root),
                    "path": str(root),
                    "external": True,
                })
        folders.sort(key=lambda item: str(item.get("name") or "").lower())
        directory_status = self._directory_status(self._resolve_backup_directory(str(target)))
        return {
            "ok": True,
            "rootPath": str(self.data_root),
            "currentPath": current_path,
            "parentPath": self._parent_path(target),
            "folders": folders,
            "directoryAvailable": bool(directory_status.get("ok")),
            "directoryError": str(directory_status.get("message") or ""),
        }

    def create_folder(self, rel_path: str) -> Dict[str, Any]:
        resolution = self._resolve_backup_directory(rel_path)
        if not resolution.get("ok"):
            return {"ok": False, "message": str(resolution.get("message") or "目录路径无效")}
        target = pathlib.Path(resolution["path"])
        parent_resolution = self._resolve_and_validate(str(target.parent))
        if not parent_resolution.get("ok"):
            return {"ok": False, "message": str(parent_resolution.get("message") or "父目录不可写")}
        try:
            if target.exists():
                if not target.is_dir():
                    return {"ok": False, "message": f"路径不是文件夹: {target}"}
                return {"ok": True, "path": self._stored_path(target, str(resolution["mode"]))}
            target.mkdir()
            return {"ok": True, "path": self._stored_path(target, str(resolution["mode"]))}
        except Exception as exc:
            return {"ok": False, "message": f"创建备份目录失败: {exc}"}

    def pick_folder(self) -> Dict[str, Any]:
        if not self.desktop_mode:
            return {"ok": False, "message": "Windows 原生目录选择器仅适用于桌面版"}
        result = _native_windows_folder_picker()
        if not result.get("ok") or result.get("cancelled"):
            return result
        resolution = self._resolve_and_validate(result.get("path"))
        if not resolution.get("ok"):
            return {"ok": False, "message": str(resolution.get("message") or "所选目录不可用")}
        return {
            "ok": True,
            "cancelled": False,
            "path": str(resolution["path"]),
            "backupDirMode": str(resolution.get("mode") or "external"),
            "backupDirAvailable": True,
        }


def _after_scheduled_backup_hook(manager: "DatabaseBackupManager",
                                 state: "QuarkRuntimeState", result: Any) -> None:
    """Auto-upload hook for timer-triggered backups (same path as manual ones)."""
    if not isinstance(result, dict) or not result.get("ok"):
        return
    auto_upload_backup(manager, state, result)


class DatabaseBackupScheduler:
    def __init__(self, manager: DatabaseBackupManager, after_backup=None) -> None:
        self.manager = manager
        self._after_backup = after_backup
        self._thread: Optional[threading.Thread] = None
        self._stop = threading.Event()

    def start(self) -> None:
        if self._thread is not None:
            return
        self._stop.clear()
        self._thread = threading.Thread(target=self._run_loop, name="backup-scheduler", daemon=True)
        self._thread.start()

    def stop(self) -> None:
        self._stop.set()
        if self._thread is not None:
            self._thread.join(timeout=3)
            self._thread = None

    def _run_loop(self) -> None:
        while not self._stop.wait(60):
            try:
                cfg = self.manager.get_config()
                if not cfg.get("enabled"):
                    continue
                last_run = str(cfg.get("lastRunAt") or "")
                interval_h = int(cfg.get("intervalHours") or 24)
                if last_run:
                    try:
                        last_dt = datetime.strptime(last_run, "%Y-%m-%dT%H:%M:%SZ")
                    except ValueError:
                        last_dt = None
                    if last_dt:
                        elapsed = time.time() - last_dt.timestamp()
                        if elapsed < interval_h * 3600:
                            continue
                result = self.manager.run_backup("scheduled")
                if self._after_backup is not None:
                    try:
                        self._after_backup(result)
                    except Exception:
                        logging.warning("Post-scheduled-backup hook failed", exc_info=True)
            except Exception as exc:
                logging.exception("Backup scheduler error: %s", exc)


class ClientPresenceStore:
    def __init__(self, ttl_seconds: int = 20) -> None:
        self._lock = threading.Lock()
        self._ttl = max(5, int(ttl_seconds))
        self._presences: Dict[str, dict] = {}

    def _purge_expired(self) -> None:
        now = time.time()
        expired = [k for k, v in self._presences.items() if v.get("expiresAt", 0) <= now]
        for k in expired:
            del self._presences[k]

    def upsert(self, client_id: str, username: str, display_name: str, box_id: str, positions: list) -> None:
        now = time.time()
        with self._lock:
            self._purge_expired()
            self._presences[client_id] = {
                "clientId": client_id,
                "username": username,
                "displayName": display_name,
                "boxId": box_id,
                "positions": positions[:200],
                "updatedAt": utc_now_iso(),
                "expiresAt": now + self._ttl,
            }

    def remove_client(self, client_id: str) -> None:
        with self._lock:
            self._presences.pop(client_id, None)

    def get_all(self, own_client_id: str) -> list:
        now = time.time()
        with self._lock:
            self._purge_expired()
            result = []
            for p in self._presences.values():
                if p.get("clientId") == own_client_id:
                    continue
                result.append(dict(p))
            return result


class UserPreferenceStore:
    def __init__(self, store_path: pathlib.Path, recent_limit: int = 10) -> None:
        self._path = store_path
        self._limit = max(1, int(recent_limit or 10))
        self._lock = threading.Lock()
        self._users: Dict[str, Dict[str, Any]] = {}
        self._load()

    THEMES = ('notion-light', 'notion-dark', 'glass-light', 'glass-dark')

    @classmethod
    def normalize_theme(cls, value: object) -> str:
        """Return a valid theme id, or '' when unset/unknown."""
        text = str(value or "").strip()
        return text if text in cls.THEMES else ""

    @staticmethod
    def _normalize_box_ids(value: object, limit: int) -> List[str]:
        rows = value if isinstance(value, list) else []
        result: List[str] = []
        seen = set()
        for item in rows:
            box_id = str(item or "").strip()
            if not box_id or box_id in seen:
                continue
            seen.add(box_id)
            result.append(box_id)
            if len(result) >= limit:
                break
        return result

    def _load(self) -> None:
        if not self._path.is_file():
            return
        try:
            payload = json.loads(self._path.read_text(encoding="utf-8"))
        except Exception:
            logging.warning("Cannot load user preferences: %s", self._path)
            return
        raw_users = payload.get("users") if isinstance(payload, dict) else {}
        if not isinstance(raw_users, dict):
            return
        for username, prefs in raw_users.items():
            uname = str(username or "").strip()
            if not uname or not isinstance(prefs, dict):
                continue
            self._users[uname] = {
                "recentBoxIds": self._normalize_box_ids(prefs.get("recentBoxIds"), self._limit),
                "theme": self.normalize_theme(prefs.get("theme")),
                "updatedAt": str(prefs.get("updatedAt") or "").strip(),
            }

    def _persist_locked(self) -> None:
        atomic_write_json(
            self._path,
            {
                "schema": "freezer-user-preferences-v1",
                "updatedAt": utc_now_iso(),
                "users": self._users,
            },
        )

    def snapshot_for_user(self, username: object, visible_box_ids: Optional[set] = None) -> Dict[str, Any]:
        uname = str(username or "").strip()
        if not uname:
            return {"recentBoxIds": [], "theme": ""}
        with self._lock:
            prefs = self._users.get(uname) or {}
            recent = self._normalize_box_ids(prefs.get("recentBoxIds"), self._limit)
            if visible_box_ids is not None:
                recent = [box_id for box_id in recent if box_id in visible_box_ids]
            return {"recentBoxIds": recent, "theme": self.normalize_theme(prefs.get("theme"))}

    def touch_recent_box(self, username: object, box_id: object, visible_box_ids: Optional[set] = None) -> Dict[str, Any]:
        uname = str(username or "").strip()
        bid = str(box_id or "").strip()
        if not uname or not bid:
            return {"recentBoxIds": []}
        with self._lock:
            prefs = self._users.get(uname) or {}
            recent = self._normalize_box_ids(prefs.get("recentBoxIds"), self._limit)
            if visible_box_ids is not None:
                recent = [item for item in recent if item in visible_box_ids]
            recent = [item for item in recent if item != bid]
            recent.insert(0, bid)
            recent = recent[: self._limit]
            self._users[uname] = {
                "recentBoxIds": recent,
                "theme": self.normalize_theme(prefs.get("theme")),
                "updatedAt": utc_now_iso(),
            }
            self._persist_locked()
            return {"recentBoxIds": recent, "theme": self._users[uname]["theme"]}

    def set_theme(self, username: object, theme: object) -> Dict[str, Any]:
        """Persist the account's preferred theme. Invalid values are ignored."""
        uname = str(username or "").strip()
        normalized = self.normalize_theme(theme)
        if not uname or not normalized:
            return {"ok": False, "message": "invalid theme", "theme": ""}
        with self._lock:
            prefs = self._users.get(uname) or {}
            self._users[uname] = {
                "recentBoxIds": self._normalize_box_ids(prefs.get("recentBoxIds"), self._limit),
                "theme": normalized,
                "updatedAt": utc_now_iso(),
            }
            self._persist_locked()
            return {"ok": True, "theme": normalized}


class _InventoryWrite:
    """Undo completed file replacements if a mounted-store operation fails.

    Used under STATE_WRITE_LOCK for multi-file saves. This covers reported I/O
    failures, not process crashes. Never roll back a commit on a lost HTTP reply.
    """

    def __init__(self, source: MountedFsStorage):
        self.source = source
        self.receipt = None
        self.before: Dict[str, Optional[bytes]] = {}

    def read_json(self, path):
        result = self.source.read_json(path)
        if not result.get("ok") and result.get("status") != 404:
            raise StorageError(result.get("message") or "Inventory read failed")
        return result

    def _replace(self, path, operation, *args):
        if path not in self.before:
            old = self.source.read_bytes(path)
            if not old.get("ok") and old.get("status") != 404:
                raise StorageError(old.get("message") or "Cannot back up inventory file")
        result = operation(path, *args)
        if not result.get("ok"):
            raise StorageError(result.get("message") or "Inventory write failed")
        if path not in self.before:
            self.before[path] = old.get("raw")
        return result

    def write_json(self, path, payload):
        return self._replace(path, self.source.write_json, payload)

    def delete(self, path):
        return self._replace(path, self.source.delete)

    def rollback(self):
        failed = []
        for path, previous in reversed(self.before.items()):
            restored = (self.source.delete(path) if previous is None
                        else self.source.write_bytes(path, previous))
            if not restored.get("ok"):
                failed.append(path)
        return failed


class QuietStaticHandler(SimpleHTTPRequestHandler):
    server_version = "Freezer"
    sys_version = ""
    DOWNLOAD_FILES = {"Freezer.apk", "Freezer-release.apk", "apk.json", "apk-release.json", "README.txt"}

    # Match the Docker-served translator assets: .mjs must be JavaScript for the
    # module Worker, .wasm must be application/wasm for ONNX Runtime, and .onnx
    # is opaque weight data.
    extensions_map = {
        **SimpleHTTPRequestHandler.extensions_map,
        ".js": "text/javascript",
        ".mjs": "text/javascript",
        ".wasm": "application/wasm",
        ".onnx": "application/octet-stream",
        ".json": "application/json",
    }

    def __init__(
        self,
        *args: object,
        directory: Optional[str] = None,
        sync_state_store: Optional[ClientSyncStateStore] = None,
        storage_backend: Optional[MountedFsStorage] = None,
        mini_auth_store: Optional[MiniProgramAuthStore] = None,
        repair_task_store: Optional[RepairTaskStore] = None,
        box_commit_lock: Optional[BoxCommitLock] = None,
        backup_manager: Optional[DatabaseBackupManager] = None,
        presence_store: Optional[ClientPresenceStore] = None,
        user_preference_store: Optional[UserPreferenceStore] = None,
        mcp_token_store: Optional[McpTokenStore] = None,
        desktop_access_manager: Optional[DesktopAccessManager] = None,
        quark_state: Optional["QuarkRuntimeState"] = None,
    quark_qr_manager: Optional[Any] = None,
        data_root: Optional[pathlib.Path] = None,
        # Server-side zh->en translator (see translate_service.py). None when the module or its
        # runtime is missing; the endpoint then reports "unavailable" instead of failing.
        translation_service: Optional[Any] = None,
        **kwargs: object,
    ) -> None:
        self.sync_state_store = sync_state_store
        self.translation_service = translation_service
        self.storage_backend = storage_backend
        self.mini_auth_store = mini_auth_store
        self.repair_task_store = repair_task_store
        self.box_commit_lock = box_commit_lock
        self.backup_manager = backup_manager
        self.presence_store = presence_store or ClientPresenceStore()
        self.user_preference_store = user_preference_store
        self.mcp_token_store = mcp_token_store
        self.desktop_access_manager = desktop_access_manager
        # This handler is constructed per request: upload progress, QR tickets
        # and the Quark config root must live in the service-wide object.
        self.quark_state = quark_state or QuarkRuntimeState()
        # Native deployment-side QR login: one manager per process, reused by every
        # request handler so single-flight and session binding actually hold.
        self.quark_qr_manager = (quark_qr_manager if quark_qr_manager is not None
                                 else _QUARK_QR_MANAGER)
        if data_root is not None:
            self.data_root = pathlib.Path(data_root).resolve()
        elif backup_manager is not None:
            self.data_root = pathlib.Path(backup_manager.data_root).resolve()
        elif storage_backend is not None:
            self.data_root = pathlib.Path(getattr(storage_backend, "root_dir", ".")).resolve()
        else:
            self.data_root = pathlib.Path(".").resolve()
        # The root source tree keeps the newer JSON i18n module, while the web
        # entry still needs the legacy FreezerI18n contract. Docker/i18n is the
        # canonical legacy bundle, so source runs fall back to it as a whole
        # namespace; packaged Docker keeps its own local i18n because messages.js
        # is present there. No model directory is copied.
        base_dir = pathlib.Path(directory if directory is not None else os.getcwd()).resolve()
        local_i18n = base_dir / "i18n"
        docker_i18n = base_dir / "docker" / "i18n"
        self.i18n_root = (
            local_i18n
            if (local_i18n / "messages.js").is_file()
            else docker_i18n
            if (docker_i18n / "messages.js").is_file()
            else local_i18n
        ).resolve()
        super().__init__(*args, directory=directory, **kwargs)

    def log_message(self, fmt: str, *args: object) -> None:
        logging.debug("ui-static: " + fmt, *args)

    def _path_only(self) -> str:
        return urllib.parse.urlsplit(self.path).path

    def translate_path(self, path: str) -> str:
        path_only = urllib.parse.urlsplit(path).path
        if path_only == "/i18n" or path_only.startswith("/i18n/"):
            decoded = urllib.parse.unquote(path_only[len("/i18n"):])
            if decoded.startswith("//"):
                return str(self.i18n_root / "__invalid_i18n_path__")
            decoded = decoded.lstrip("/")
            parts = decoded.split("/") if decoded else []
            if (not parts
                    or any(part in (".", "..") or "\\" in part or "\x00" in part for part in parts)):
                return str(self.i18n_root / "__invalid_i18n_path__")
            candidate = self.i18n_root.joinpath(*parts)
            try:
                candidate.resolve().relative_to(self.i18n_root)
            except (OSError, ValueError):
                return str(self.i18n_root / "__invalid_i18n_path__")
            return str(candidate)
        return super().translate_path(path)

    def send_head(self):
        # Static root is /app, which also contains data/ and Python sources.
        # Only browser assets are public; everything else (data, users, auth
        # sessions, MCP tokens, server_config.json, *.py) must never be served.
        path_only = self._path_only()
        path = pathlib.Path(self.translate_path(self.path)).resolve()
        root = pathlib.Path(self.directory).resolve()
        if path_only == "/i18n" or path_only.startswith("/i18n/"):
            # A source checkout may intentionally serve the canonical i18n
            # bundle from docker/i18n, which sits outside the static root.
            try:
                i18n_relative = path.relative_to(self.i18n_root).as_posix()
            except ValueError:
                self.send_error(404)
                return None
            relative = "i18n/" + i18n_relative
        else:
            try:
                relative = path.relative_to(root).as_posix()
            except ValueError:
                self.send_error(404)
                return None
        public_files = {
            "index.html",
            "freezer-web.html",
            "freezer-mobile.html",
            "xlsx.full.min.js",
            "desktop-login-cryostorage.jpg",
        }
        public_prefixes = ("mobile", "pwa", "downloads", "i18n")
        allowed = (
            (relative == "." and (path / "index.html").is_file())
            or relative in public_files
            or any(relative == prefix or relative.startswith(prefix + "/") for prefix in public_prefixes)
        )
        if not allowed:
            self.send_error(404)
            return None
        # Never expose a directory listing; directories must have an index page.
        if path.is_dir() and not (path / "index.html").is_file():
            self.send_error(404)
            return None
        # Never expose an i18n directory listing or a directory path.
        if path_only == "/i18n" or path_only.startswith("/i18n/"):
            if path.is_dir():
                self.send_error(404)
                return None
        if relative.startswith("downloads/"):
            name = relative.split("/", 1)[1]
            if "/" in name or name not in self.DOWNLOAD_FILES:
                self.send_error(404)
                return None
            if not self._static_download_authorized() and not self._static_download_signature_valid(name):
                self._write_json(401, {"ok": False, "message": "Unauthorized"})
                return None
        # The mobile source tree also contains the Android build project.
        # Serve only its browser assets when running directly from the checkout.
        mobile_root = root / "mobile"
        if path.is_relative_to(mobile_root):
            parts = path.relative_to(mobile_root).parts
            entry = len(parts) == 1 and parts[0] in {"index.html", "manifest.webmanifest", "sw.js"}
            asset = len(parts) > 1 and parts[0] in {"css", "js", "icons", "assets"} and path.is_file()
            if parts and not (entry or asset):
                self.send_error(404)
                return None
        return super().send_head()

    def end_headers(self) -> None:
        if hasattr(self, 'path'):
            path_only = self._path_only()
            self.send_header("X-Content-Type-Options", "nosniff")
            self.send_header("Referrer-Policy", "same-origin")
            if path_only.startswith("/downloads/"):
                name = pathlib.Path(path_only).name
                self.send_header("Content-Disposition", f'attachment; filename="{name}"')
            if not path_only.startswith("/api/"):
                # A worker in /pwa/ may control the app shell at the parent scope.
                if path_only == "/pwa/sw.js":
                    self.send_header("Service-Worker-Allowed", "/")
                    self.send_header("Cache-Control", "no-cache, must-revalidate")
                elif path_only.startswith("/pwa/") or path_only in ("/xlsx.full.min.js", "/desktop-login-cryostorage.jpg") or path_only.startswith("/i18n/"):
                    self.send_header("Cache-Control", "public, max-age=3600, must-revalidate")
                else:
                    self.send_header("Cache-Control", "no-store, no-cache, must-revalidate, max-age=0")
                self.send_header("Pragma", "no-cache")
                self.send_header("Expires", "0")
            else:
                self.send_header("Cache-Control", "no-store, no-cache, must-revalidate, max-age=0")
                self.send_header("Pragma", "no-cache")
                origin = str(self.headers.get("Origin") or "").strip()
                if origin:
                    self.send_header("Access-Control-Allow-Origin", origin)
                    self.send_header("Vary", "Origin")
                    self.send_header("Access-Control-Expose-Headers", "X-Request-ID")
        super().end_headers()

    def _read_json_body(self) -> object:
        length_raw = self.headers.get("Content-Length", "0")
        try:
            length = int(length_raw)
        except ValueError as exc:
            raise StorageError("Invalid Content-Length") from exc
        if length < 0 or length > MAX_BODY_SIZE:
            raise StorageError("Request body is too large")
        raw = self.rfile.read(length) if length > 0 else b"{}"
        try:
            return json.loads(raw.decode("utf-8"))
        except json.JSONDecodeError as exc:
            raise StorageError("Invalid JSON body") from exc

    def _write_json(self, status: int, payload: dict, extra_headers=()) -> None:
        data = json.dumps(payload, ensure_ascii=False).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(data)))
        request_id = str(getattr(self, "_request_id", "") or "")
        if request_id:
            self.send_header("X-Request-ID", request_id)
        for name, value in extra_headers:
            self.send_header(name, value)
        self.end_headers()
        if self.command != "HEAD":
            self.wfile.write(data)

    def _write_binary(
        self,
        status: int,
        payload: bytes,
        content_type: str,
        file_name: Optional[str] = None,
    ) -> None:
        data = payload if isinstance(payload, (bytes, bytearray)) else bytes(payload or b"")
        self.send_response(status)
        self.send_header("Content-Type", content_type or "application/octet-stream")
        self.send_header("Content-Length", str(len(data)))
        if file_name:
            quoted = urllib.parse.quote(file_name)
            self.send_header("Content-Disposition", f"inline; filename*=UTF-8''{quoted}")
        self.end_headers()
        if self.command != "HEAD":
            self.wfile.write(data)

    #: Only compatibility shim left from the retired remote-storage client.
    #: Already-installed clients read this key to decide whether the backend is
    #: usable; it is derived from ``storageReady`` right here and never feeds
    #: back into storage selection, routing or network access.
    LEGACY_READY_KEY = "webdavReady"

    def _with_legacy_ready_alias(self, payload: Dict[str, Any]) -> Dict[str, Any]:
        """Serialisation boundary: mirror ``storageReady`` for old clients."""
        payload[self.LEGACY_READY_KEY] = bool(payload.get("storageReady"))
        return payload

    def _resolve_active_source(self) -> Optional[object]:
        """The single inventory source: the mounted local data root.

        There is deliberately no fallback path. A request body, a cached
        session or a persisted connection profile cannot point this at another
        location or at the network; when the service has no storage the API
        answers 503 rather than inventing a store.
        """
        return self.storage_backend

    def _read_json_from_source(self, source: object, file_name: str) -> Dict[str, Any]:
        return source.read_json(file_name)

    def _write_json_to_source(self, source: object, file_name: str, payload: Dict[str, Any]) -> Dict[str, Any]:
        return source.write_json(file_name, payload)

    def _read_binary_from_source(self, source: object, file_name: str) -> Dict[str, Any]:
        result = source.read_bytes(file_name)
        if not result.get("ok"):
            return result
        return {
            "ok": True,
            "status": int(result.get("status") or 200),
            "raw": bytes(result.get("raw") or b""),
            "headers": {},
        }

    def _write_binary_to_source(self, source: object, file_name: str, payload: bytes, mime_type: str) -> Dict[str, Any]:
        return source.write_bytes(file_name, payload)

    def _delete_from_source(self, source: object, file_name: str) -> Dict[str, Any]:
        return source.delete(file_name)

    def _handle_client_sync_state_post(self) -> None:
        session = self._require_mini_auth()
        if not session:
            return
        payload = self._read_json_body()
        if self.sync_state_store is None:
            self._write_json(503, {"ok": False, "message": "sync state store unavailable"})
            return
        state = self.sync_state_store.update(payload)
        self._write_json(200, {"ok": True, "state": state})

    def _handle_client_sync_state_get(self) -> None:
        if self.sync_state_store is None:
            self._write_json(503, {"ok": False, "message": "sync state store unavailable"})
            return
        self._write_json(200, {"ok": True, "state": self.sync_state_store.snapshot()})

    # ---------------------------------------------------------------- translation
    #
    # Dynamic labels (folder / box / sample names) are stored once, in whatever language the
    # user typed. The web and desktop clients translate them in the browser with a packaged
    # ONNX model; a native Android client cannot run that worker, so the SAME model runs here
    # and the phone asks over the LAN. Nothing leaves the machine.

    def _translate_service(self):
        """The translator injected into this handler, or None when the runtime is absent."""
        return getattr(self, "translation_service", None)

    def _handle_translate_status_get(self) -> None:
        session = self._require_mini_auth()
        if not session:
            return
        service = self._translate_service()
        if service is None:
            self._write_json(200, {"ok": True, "available": False,
                                   "message": "翻译模块未加载"})
            return
        status = service.status()
        self._write_json(200, {"ok": True, **status})

    def _handle_translate_post(self) -> None:
        """`POST /api/translate` - body `{"texts": [...], "target": "en"}`.

        Batched on purpose: the phone renders 10-40 labels at once, and one request per label
        would add a round trip (and a model call) to every list render.
        """
        session = self._require_mini_auth()
        if not session:
            return
        service = self._translate_service()
        if service is None:
            self._write_json(503, {"ok": False, "message": "翻译模块未加载", "results": []})
            return
        body = self._read_json_body()
        if not isinstance(body, dict):
            self._write_json(400, {"ok": False, "message": "JSON body required"})
            return

        raw_texts = body.get("texts")
        if raw_texts is None and isinstance(body.get("text"), str):
            raw_texts = [body.get("text")]
        if not isinstance(raw_texts, list):
            self._write_json(400, {"ok": False, "message": "texts must be an array"})
            return
        # Cap the batch: each miss is a full decoder run, and an unbounded list would let one
        # caller pin the CPU.
        texts = [str(t) for t in raw_texts[:64]]
        target = str(body.get("target") or "en")

        results = []
        for text in texts:
            results.append(service.translate(text, target))
        self._write_json(200, {"ok": True, "target": target, "results": results})

    def _handle_presence_post(self) -> None:
        session = self._require_mini_auth()
        if not session:
            return
        body = self._read_json_body()
        if not isinstance(body, dict):
            self._write_json(400, {"ok": False, "message": "invalid body"})
            return
        client_id = str(body.get("clientId") or "").strip()
        if not client_id:
            self._write_json(400, {"ok": False, "message": "clientId required"})
            return
        if body.get("logout"):
            self.presence_store.remove_client(client_id)
            self._write_json(200, {"ok": True})
            return
        box_id = str(body.get("boxId") or "").strip()
        raw_positions = body.get("positions")
        positions = list(raw_positions) if isinstance(raw_positions, (list, tuple)) else []
        if positions:
            visible_box_ids = self._visible_box_ids_for_session(session)
            if visible_box_ids is None:
                return
            if box_id not in visible_box_ids:
                self._write_json(403, {"ok": False, "message": "Box is not visible for current user"})
                return
        username = str(session.get("username") or "")
        display_name = str(session.get("displayName") or username)
        self.presence_store.upsert(client_id, username, display_name, box_id, positions)
        self._write_json(200, {"ok": True})

    def _visible_box_ids_for_session(self, session: Dict[str, Any]) -> Optional[set]:
        remote = self._load_business_remote_state()
        if not remote:
            return None
        box_bundle = self._load_remote_box_bundle(remote["source"], remote["index"])
        if not box_bundle.get("ok"):
            status = int(box_bundle.get("status") or 502)
            self._write_json(status if 400 <= status < 600 else 502, {"ok": False, "message": box_bundle.get("message") or "Failed to load boxes"})
            return None

        username = str(session.get("username") or "").strip()
        is_admin = str(session.get("role") or "").strip() == "admin"
        if is_admin:
            return set(box_bundle.get("boxMap", {}).keys())

        folders = build_folder_summaries(remote["index"].get("folders"), box_bundle["boxes"])
        visible_fids = set()
        for f in folders:
            vis = str(f.get("visibility") or "public").strip()
            owner = str(f.get("ownerUsername") or "").strip()
            if vis == "public" or (vis == "private" and owner == username):
                visible_fids.add(str(f.get("id") or ""))

        visible_box_ids = set()
        for bid, detail in (box_bundle.get("boxMap") or {}).items():
            box_payload = detail.get("box") if isinstance(detail.get("box"), dict) else {}
            summary = detail.get("summary") if isinstance(detail.get("summary"), dict) else {}
            box_row = build_box_detail_dict(str(bid), summary, box_payload)
            vis = str(box_row.get("visibility") or "public").strip()
            owner = str(box_row.get("ownerUsername") or "").strip()
            folder_id = str(box_row.get("folderId") or "")
            if vis == "private" and owner == username:
                visible_box_ids.add(str(bid))
            elif vis == "public" and folder_id in visible_fids:
                visible_box_ids.add(str(bid))
        return visible_box_ids

    def _handle_presence_get(self) -> None:
        session = self._require_mini_auth()
        if not session:
            return
        own_client_id = str(self._query_params().get("clientId", [""])[0] or "").strip()
        visible_box_ids = self._visible_box_ids_for_session(session)
        if visible_box_ids is None:
            return
        all_presences = self.presence_store.get_all(own_client_id)
        presences = [p for p in all_presences if p.get("boxId") in visible_box_ids]
        online_users = [{"username": p["username"], "displayName": p["displayName"], "updatedAt": p["updatedAt"]} for p in all_presences]
        self._write_json(200, {"ok": True, "presences": presences, "onlineUsers": online_users})

    def _handle_user_theme_post(self) -> None:
        session = self._require_mini_auth()
        if not session:
            return
        if self.user_preference_store is None:
            self._write_json(503, {"ok": False, "message": "user preference store unavailable"})
            return
        body = self._read_json_body()
        if not isinstance(body, dict):
            self._write_json(400, {"ok": False, "message": "invalid body"})
            return
        result = self.user_preference_store.set_theme(
            session.get("username"), body.get("theme"))
        self._write_json(200 if result.get("ok") else 400, result)

    def _handle_user_recent_boxes_post(self) -> None:
        session = self._require_mini_auth()
        if not session:
            return
        if self.user_preference_store is None:
            self._write_json(503, {"ok": False, "message": "user preference store unavailable"})
            return
        body = self._read_json_body()
        if not isinstance(body, dict):
            self._write_json(400, {"ok": False, "message": "invalid body"})
            return
        box_id = str(body.get("boxId") or "").strip()
        if not box_id:
            self._write_json(400, {"ok": False, "message": "boxId required"})
            return
        visible_box_ids = self._visible_box_ids_for_session(session)
        if visible_box_ids is None:
            return
        if box_id not in visible_box_ids:
            self._write_json(403, {"ok": False, "message": "Box is not visible for current user"})
            return
        username = str(session.get("username") or "").strip()
        prefs = self.user_preference_store.touch_recent_box(username, box_id, visible_box_ids)
        self._write_json(200, {"ok": True, "preferences": prefs})

    def _query_params(self) -> Dict[str, List[str]]:
        parsed = urllib.parse.urlsplit(self.path)
        return urllib.parse.parse_qs(parsed.query, keep_blank_values=True)

    def _read_bearer_token(self) -> str:
        raw = str(self.headers.get("Authorization") or self.headers.get("authorization") or "").strip()
        if raw.lower().startswith("bearer "):
            return raw[7:].strip()
        return str(self.headers.get("X-Auth-Token") or "").strip()

    def _require_mini_auth(self, missing_status: Optional[int] = None) -> Optional[Dict[str, Any]]:
        """Return the session for this request's Bearer token, or write an error and None.

        ``missing_status`` hides an authentication failure behind another status
        (``/api/attachments/open`` answers 404 so an anonymous probe cannot tell the
        endpoint - or the file - exists).  ``None`` keeps the historical 401 so no
        other caller changes behaviour.
        """
        if self.mini_auth_store is None:
            self._write_json(503, {"ok": False, "message": "mini program auth unavailable"})
            return None
        token = self._read_bearer_token()
        session = self.mini_auth_store.get_session(token)
        if not session:
            if missing_status:
                self._write_json(int(missing_status), {"ok": False, "message": "Not Found"})
            else:
                self._write_json(401, {"ok": False, "message": "Unauthorized"})
            return None
        return session

    def _write_mcp_json(
        self,
        status: int,
        payload: Dict[str, Any],
        session_id: str = "",
        extra_headers: Optional[List[Tuple[str, str]]] = None,
    ) -> None:
        data = json.dumps(payload, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(data)))
        self.send_header("Cache-Control", "no-store")
        self.send_header("MCP-Protocol-Version", MCP_PROTOCOL_VERSION)
        if session_id:
            self.send_header("Mcp-Session-Id", session_id)
        for key, value in extra_headers or []:
            self.send_header(str(key), str(value))
        self.end_headers()
        if self.command != "HEAD":
            self.wfile.write(data)

    def _write_mcp_empty(self, status: int = 202, session_id: str = "") -> None:
        self.send_response(status)
        self.send_header("Content-Length", "0")
        self.send_header("Cache-Control", "no-store")
        self.send_header("MCP-Protocol-Version", MCP_PROTOCOL_VERSION)
        if session_id:
            self.send_header("Mcp-Session-Id", session_id)
        self.end_headers()

    def _mcp_jsonrpc_error(
        self,
        request_id: object,
        code: int,
        message: str,
        session_id: str = "",
        status: int = 200,
    ) -> None:
        self._write_mcp_json(
            status,
            {
                "jsonrpc": "2.0",
                "id": request_id,
                "error": {"code": int(code), "message": str(message or "MCP request failed")},
            },
            session_id=session_id,
        )

    def _mcp_authenticate(self) -> Optional[Dict[str, Any]]:
        if self.mcp_token_store is None or self.mini_auth_store is None:
            self._write_mcp_json(
                503,
                {
                    "jsonrpc": "2.0",
                    "id": None,
                    "error": {"code": -32000, "message": "MCP authentication is unavailable"},
                },
            )
            return None
        raw_header = str(self.headers.get("Authorization") or "").strip()
        if not raw_header.lower().startswith("bearer "):
            self._write_mcp_json(
                401,
                {
                    "jsonrpc": "2.0",
                    "id": None,
                    "error": {"code": -32001, "message": "MCP Bearer token required"},
                },
                extra_headers=[("WWW-Authenticate", "Bearer")],
            )
            return None
        token = raw_header[7:].strip()
        identity = self.mcp_token_store.authenticate(token, self.mini_auth_store)
        if not identity:
            self._write_mcp_json(
                401,
                {
                    "jsonrpc": "2.0",
                    "id": None,
                    "error": {"code": -32001, "message": "Invalid or revoked MCP token"},
                },
                extra_headers=[("WWW-Authenticate", "Bearer")],
            )
            return None
        return identity

    @staticmethod
    def _mcp_prune_sessions() -> None:
        now = time.time()
        with MCP_SESSIONS_LOCK:
            expired = [
                session_id
                for session_id, session in MCP_SESSIONS.items()
                if float(session.get("expiresTs") or 0) <= now
            ]
            for session_id in expired:
                MCP_SESSIONS.pop(session_id, None)

    def _mcp_start_session(self, identity: Dict[str, Any]) -> str:
        self._mcp_prune_sessions()
        now = time.time()
        session_id = "mcp_sess_" + secrets.token_urlsafe(24)
        with MCP_SESSIONS_LOCK:
            while session_id in MCP_SESSIONS:
                session_id = "mcp_sess_" + secrets.token_urlsafe(24)
            MCP_SESSIONS[session_id] = {
                "tokenId": str(identity.get("tokenId") or ""),
                "username": str(identity.get("username") or ""),
                "createdAt": utc_now_iso(),
                "lastUsedAt": utc_now_iso(),
                "expiresTs": now + MCP_SESSION_TTL_SECONDS,
            }
        return session_id

    def _mcp_validate_session(self, identity: Dict[str, Any], request_id: object) -> Optional[str]:
        self._mcp_prune_sessions()
        session_id = str(self.headers.get("Mcp-Session-Id") or self.headers.get("MCP-Session-Id") or "").strip()
        if not session_id:
            self._mcp_jsonrpc_error(request_id, -32000, "MCP-Session-Id header is required", status=400)
            return None
        now = time.time()
        with MCP_SESSIONS_LOCK:
            session = MCP_SESSIONS.get(session_id)
            if not session:
                self._mcp_jsonrpc_error(request_id, -32000, "MCP session not found or expired", status=404)
                return None
            if str(session.get("tokenId") or "") != str(identity.get("tokenId") or ""):
                self._mcp_jsonrpc_error(request_id, -32001, "MCP session does not match this token", status=404)
                return None
            if str(session.get("username") or "") != str(identity.get("username") or ""):
                self._mcp_jsonrpc_error(request_id, -32001, "MCP session does not match this user", status=404)
                return None
            session["lastUsedAt"] = utc_now_iso()
            session["expiresTs"] = now + MCP_SESSION_TTL_SECONDS
        return session_id

    @staticmethod
    def _mcp_tool_definitions() -> List[Dict[str, Any]]:
        string_schema = {"type": "string"}
        integer_schema = {"type": "integer", "minimum": 1}
        return [
            {
                "name": "freezer_health",
                "description": "Check Freezer storage and authentication readiness.",
                "inputSchema": {"type": "object", "properties": {}, "additionalProperties": False},
            },
            {
                "name": "freezer_session_info",
                "description": "Return the Freezer user bound to this MCP token without exposing credentials.",
                "inputSchema": {"type": "object", "properties": {}, "additionalProperties": False},
            },
            {
                "name": "freezer_list_folders",
                "description": "List folders visible to the current Freezer user with visible counts.",
                "inputSchema": {"type": "object", "properties": {}, "additionalProperties": False},
            },
            {
                "name": "freezer_list_boxes",
                "description": "List visible container summaries, optionally filtered by folder ID.",
                "inputSchema": {
                    "type": "object",
                    "properties": {"folder_id": string_schema},
                    "additionalProperties": False,
                },
            },
            {
                "name": "freezer_get_box",
                "description": "Return a visible container and its occupied sample records by position.",
                "inputSchema": {
                    "type": "object",
                    "properties": {"box_id": {"type": "string", "minLength": 1}},
                    "required": ["box_id"],
                    "additionalProperties": False,
                },
            },
            {
                "name": "freezer_get_sample",
                "description": "Return the sample at an exact visible container position.",
                "inputSchema": {
                    "type": "object",
                    "properties": {
                        "box_id": {"type": "string", "minLength": 1},
                        "position": {"type": "string", "minLength": 1},
                    },
                    "required": ["box_id", "position"],
                    "additionalProperties": False,
                },
            },
            {
                "name": "freezer_search_samples",
                "description": "Search visible samples by name, type, metadata, folder, container, or position.",
                "inputSchema": {
                    "type": "object",
                    "properties": {
                        "query": {"type": "string", "minLength": 1},
                        "limit": {"type": "integer", "minimum": 1, "maximum": 200},
                    },
                    "required": ["query"],
                    "additionalProperties": False,
                },
            },
            {
                "name": "freezer_sample_delta",
                "description": "Report visible sample additions, removals, and net change over a time window.",
                "inputSchema": {
                    "type": "object",
                    "properties": {"days": integer_schema, "folder_id": string_schema},
                    "additionalProperties": False,
                },
            },
            {
                "name": "freezer_query_logs",
                "description": "Query inventory activity logs visible to the current user.",
                "inputSchema": {
                    "type": "object",
                    "properties": {
                        "limit": {"type": "integer", "minimum": 1, "maximum": 1000},
                        "offset": {"type": "integer", "minimum": 0},
                        "box_id": string_schema,
                        "action": string_schema,
                        "actor": string_schema,
                        "sample_type": string_schema,
                        "folder_id": string_schema,
                        "box_keyword": string_schema,
                        "keyword": string_schema,
                        "position": string_schema,
                        "date_from": string_schema,
                        "date_to": string_schema,
                        "log_type": {"type": "string", "enum": ["cellChange", "sync"]},
                        "scope": {"type": "string", "enum": ["tail", "archive"]},
                        "month": {"type": "string", "pattern": "^[0-9]{4}-[0-9]{2}$"},
                    },
                    "additionalProperties": False,
                },
            },
        ]

    @staticmethod
    def _mcp_int_arg(args: Dict[str, Any], key: str, default: int, minimum: int, maximum: int) -> int:
        value = args.get(key, default)
        if isinstance(value, bool):
            raise McpToolError(f"{key} must be an integer")
        try:
            number = int(value)
        except (TypeError, ValueError) as exc:
            raise McpToolError(f"{key} must be an integer") from exc
        return max(minimum, min(maximum, number))

    @staticmethod
    def _mcp_text_arg(args: Dict[str, Any], key: str, default: str = "") -> str:
        value = args.get(key, default)
        if isinstance(value, (dict, list, tuple, set)):
            raise McpToolError(f"{key} must be a string")
        return str(value or "").strip()

    def _mcp_load_remote_state(self) -> Dict[str, Any]:
        source = self._resolve_active_source()
        if not source:
            raise McpToolError("Freezer storage backend is not ready")
        manifest_index = self._load_manifest_and_index(source)
        if not manifest_index.get("ok"):
            raise McpToolError(str(manifest_index.get("message") or "Failed to load Freezer storage"))
        return {
            "source": source,
            "manifest": manifest_index.get("manifest") or {},
            "index": manifest_index.get("index") or create_empty_remote_index(),
        }

    @staticmethod
    def _mcp_folder_visible(folder_map: Dict[str, Dict[str, Any]], folder_id: str, username: str, is_admin: bool) -> bool:
        if is_admin:
            return True
        current_id = str(folder_id or "default").strip() or "default"
        seen: set = set()
        while current_id and current_id not in seen:
            seen.add(current_id)
            folder = folder_map.get(current_id)
            if not isinstance(folder, dict):
                return current_id == "default"
            visibility = str(folder.get("visibility") or "public").strip().lower()
            owner = str(folder.get("ownerUsername") or "").strip()
            if visibility == "private" and owner != username:
                return False
            current_id = str(folder.get("parentId") or "").strip()
        return not current_id or current_id in seen and current_id == "default"

    @staticmethod
    def _mcp_safe_sample(raw: object) -> Dict[str, Any]:
        normalized = normalize_vial_record(raw)
        result: Dict[str, Any] = {
            "type": str(normalized.get("type") or "cell"),
            "name": str(normalized.get("name") or ""),
        }
        for key in MCP_SAMPLE_FIELDS:
            if key in ("type", "name"):
                continue
            value = normalized.get(key)
            if value is not None and str(value).strip():
                result[key] = str(value).strip()
        attachments = normalize_attachment_list(normalized.get("attachments"))
        result["hasAttachments"] = bool(attachments)
        result["attachmentCount"] = len(attachments)
        return result

    @staticmethod
    def _mcp_safe_location(row: Dict[str, Any]) -> Dict[str, Any]:
        result: Dict[str, Any] = {}
        for key in MCP_LOCATION_FIELDS:
            value = row.get(key)
            if isinstance(value, dict):
                result[key] = json.loads(json.dumps(value, ensure_ascii=False))
        return result

    @classmethod
    def _mcp_safe_folder(cls, row: Dict[str, Any]) -> Dict[str, Any]:
        fields = (
            "id",
            "name",
            "nameZh",
            "nameEn",
            "parentId",
            "totalBoxes",
            "totalCapacity",
            "totalSamples",
            "visibility",
            "ownerUsername",
            "sortOrder",
            "displayType",
            "fridgeSpec",
            "fridgeTemperature",
            "fridgeZones",
            "fridgeZoneId",
            "tierCount",
            "tierIndex",
            "h80Drawers",
            "h80SlotCount",
            "h80DrawerSlots",
            "h80DrawerPosition",
            "rackSlots",
            "rackDrawerRows",
            "rackDrawerCols",
            "rackDrawerBoxCount",
            "rackDrawerColCounts",
            "ln2SlotCount",
        )
        result = {key: row.get(key) for key in fields if key in row}
        result.update(cls._mcp_safe_location(row))
        return result

    @classmethod
    def _mcp_safe_box_summary(cls, row: Dict[str, Any]) -> Dict[str, Any]:
        fields = (
            "id",
            "name",
            "nameZh",
            "nameEn",
            "folderId",
            "rows",
            "cols",
            "rowLabels",
            "colLabels",
            "sampleCount",
            "emptyCount",
            "capacity",
            "attachmentCount",
            "updatedAt",
            "visibility",
            "ownerUsername",
            "sortOrder",
        )
        result = {key: row.get(key) for key in fields if key in row}
        result.update(cls._mcp_safe_location(row))
        return result

    @classmethod
    def _mcp_safe_box_detail(
        cls,
        box_id: str,
        summary: Dict[str, Any],
        box_payload: Dict[str, Any],
    ) -> Dict[str, Any]:
        result = cls._mcp_safe_box_summary(summary)
        result["id"] = str(result.get("id") or box_id)
        vials = box_payload.get("vials") if isinstance(box_payload.get("vials"), dict) else {}
        safe_vials: Dict[str, Dict[str, Any]] = {}
        for position, vial in vials.items():
            if not isinstance(vial, dict):
                continue
            normalized = normalize_vial_record(vial)
            if not has_record_content(normalized):
                continue
            safe_vials[str(position)] = cls._mcp_safe_sample(normalized)
        result["vials"] = safe_vials
        return result

    def _mcp_inventory(self, identity: Dict[str, Any]) -> Dict[str, Any]:
        remote = self._mcp_load_remote_state()
        box_bundle = self._load_remote_box_bundle(remote["source"], remote["index"])
        if not box_bundle.get("ok"):
            raise McpToolError(str(box_bundle.get("message") or "Failed to load Freezer boxes"))
        folder_map = normalize_folder_map(remote["index"].get("folders"))
        username = str(identity.get("username") or "").strip()
        is_admin = str(identity.get("role") or "").strip().lower() == "admin"
        visible_folder_ids = {
            folder_id
            for folder_id in folder_map
            if self._mcp_folder_visible(folder_map, folder_id, username, is_admin)
        }
        visible_boxes: Dict[str, Dict[str, Any]] = {}
        visible_summaries: List[Dict[str, Any]] = []
        for box_id, detail in (box_bundle.get("boxMap") or {}).items():
            if not isinstance(detail, dict):
                continue
            summary = detail.get("summary") if isinstance(detail.get("summary"), dict) else {}
            box_payload = detail.get("box") if isinstance(detail.get("box"), dict) else {}
            folder_id = str(summary.get("folderId") or box_payload.get("folderId") or "default").strip() or "default"
            folder_visible = folder_id in visible_folder_ids
            visibility = str(box_payload.get("visibility") or summary.get("visibility") or "public").strip().lower()
            owner = str(box_payload.get("ownerUsername") or summary.get("ownerUsername") or "").strip()
            box_visible = folder_visible and (is_admin or visibility != "private" or owner == username)
            if not box_visible:
                continue
            visible_boxes[str(box_id)] = {
                "summary": summary,
                "box": box_payload,
                "vialUpdatedAt": detail.get("vialUpdatedAt") if isinstance(detail.get("vialUpdatedAt"), dict) else {},
                "folder": folder_map.get(folder_id) or folder_map.get("default") or {},
            }
            visible_summaries.append(summary)
        visible_folder_map = {fid: folder for fid, folder in folder_map.items() if fid in visible_folder_ids}
        folder_summaries = build_folder_summaries(visible_folder_map, visible_summaries)
        return {
            "source": remote["source"],
            "manifest": remote["manifest"],
            "index": remote["index"],
            "folders": folder_summaries,
            "boxes": visible_boxes,
            "visibleBoxIds": set(visible_boxes),
        }

    def _mcp_read_log_rows(
        self,
        source: object,
        manifest: Dict[str, Any],
        log_type: str,
        scope: str,
        month: str,
    ) -> List[Dict[str, Any]]:
        if log_type not in {"cellChange", "sync"}:
            raise McpToolError("log_type must be 'cellChange' or 'sync'")
        if scope not in {"tail", "archive"}:
            raise McpToolError("scope must be 'tail' or 'archive'")
        if scope == "archive":
            if len(month) != 7 or month[4] != "-" or not month[:4].isdigit() or not month[5:].isdigit():
                raise McpToolError("month must use YYYY-MM format")
            prefix = "cell_change" if log_type == "cellChange" else "sync"
            path = f"logs/archive/{prefix}_{month}.json"
        else:
            path = self._log_files_from_manifest(manifest)[log_type]
        return self._read_log_list_from_source(source, path)

    @classmethod
    def _mcp_safe_log(cls, row: Dict[str, Any]) -> Dict[str, Any]:
        result: Dict[str, Any] = {}
        for key in (
            "at",
            "action",
            "boxId",
            "boxName",
            "folderId",
            "folderPath",
            "pos",
            "batchId",
            "batchSize",
            "batchKind",
            "status",
            "useAmount",
            "usePurpose",
        ):
            value = row.get(key)
            if value is None or isinstance(value, (dict, list, tuple, set)):
                continue
            if str(value) != "":
                result[key] = value
        actor = row.get("actor")
        if isinstance(actor, dict):
            result["actor"] = {
                key: str(actor.get(key) or "")
                for key in ("username", "displayName", "role")
                if str(actor.get(key) or "")
            }
        for key in ("before", "after"):
            if isinstance(row.get(key), dict):
                result[key] = cls._mcp_safe_sample(row[key])
        return result

    def _mcp_health(self, identity: Dict[str, Any]) -> Dict[str, Any]:
        storage = self.storage_backend
        return {
            "ok": True,
            "service": "freezer",
            "storageReady": storage is not None,
            "storageBackend": storage.backend_name if storage is not None else "unavailable",
            "authConfigured": bool(self.mini_auth_store and self.mini_auth_store.is_configured()),
            "user": str(identity.get("username") or ""),
        }

    def _mcp_session_info(self, identity: Dict[str, Any], session_id: str) -> Dict[str, Any]:
        session_expires_at = ""
        with MCP_SESSIONS_LOCK:
            session = MCP_SESSIONS.get(session_id) or {}
            expires_ts = float(session.get("expiresTs") or 0)
            if expires_ts:
                session_expires_at = time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime(expires_ts))
        return {
            "authenticated": True,
            "user": {
                "username": str(identity.get("username") or ""),
                "displayName": str(identity.get("displayName") or ""),
                "role": str(identity.get("role") or "user"),
            },
            "tokenExpiresAt": str(identity.get("expiresAt") or ""),
            "sessionExpiresAt": session_expires_at,
        }

    def _mcp_list_folders(self, identity: Dict[str, Any]) -> Dict[str, Any]:
        inventory = self._mcp_inventory(identity)
        rows = [self._mcp_safe_folder(row) for row in inventory["folders"]]
        return {"folders": rows, "count": len(rows)}

    def _mcp_list_boxes(self, identity: Dict[str, Any], folder_id: str) -> Dict[str, Any]:
        inventory = self._mcp_inventory(identity)
        clean_folder = folder_id or "all"
        rows = []
        for box_id, detail in inventory["boxes"].items():
            summary = detail.get("summary") if isinstance(detail.get("summary"), dict) else {}
            if clean_folder != "all" and str(summary.get("folderId") or "default") != clean_folder:
                continue
            rows.append(self._mcp_safe_box_summary(summary))
        return {"boxes": rows, "count": len(rows), "folderId": clean_folder}

    def _mcp_get_box(self, identity: Dict[str, Any], box_id: str) -> Dict[str, Any]:
        inventory = self._mcp_inventory(identity)
        detail = inventory["boxes"].get(box_id)
        if not detail:
            raise McpToolError("Box not found or not visible for the current user")
        summary = detail.get("summary") if isinstance(detail.get("summary"), dict) else {}
        box_payload = detail.get("box") if isinstance(detail.get("box"), dict) else {}
        folder = detail.get("folder") if isinstance(detail.get("folder"), dict) else {}
        return {
            "box": self._mcp_safe_box_detail(box_id, summary, box_payload),
            "folder": self._mcp_safe_folder(folder),
        }

    def _mcp_get_sample(self, identity: Dict[str, Any], box_id: str, position: str) -> Dict[str, Any]:
        inventory = self._mcp_inventory(identity)
        detail = inventory["boxes"].get(box_id)
        if not detail:
            raise McpToolError("Box not found or not visible for the current user")
        summary = detail.get("summary") if isinstance(detail.get("summary"), dict) else {}
        box_payload = detail.get("box") if isinstance(detail.get("box"), dict) else {}
        vials = box_payload.get("vials") if isinstance(box_payload.get("vials"), dict) else {}
        record = vials.get(position)
        return {
            "boxId": str(summary.get("id") or box_id),
            "position": position,
            "sample": self._mcp_safe_sample(record) if isinstance(record, dict) and has_record_content(record) else None,
            "box": self._mcp_safe_box_summary(summary),
            "folder": self._mcp_safe_folder(detail.get("folder") if isinstance(detail.get("folder"), dict) else {}),
        }

    def _mcp_search_samples(self, identity: Dict[str, Any], query: str, limit: int) -> Dict[str, Any]:
        inventory = self._mcp_inventory(identity)
        keyword = query.casefold()
        items: List[Dict[str, Any]] = []
        folder_names = {
            str(row.get("id") or ""): get_display_name(row, "zh", row.get("id"))
            for row in inventory["folders"]
        }
        for box_id, detail in inventory["boxes"].items():
            summary = detail.get("summary") if isinstance(detail.get("summary"), dict) else {}
            box_payload = detail.get("box") if isinstance(detail.get("box"), dict) else {}
            box_name = get_display_name(summary, "zh", box_id)
            folder_id = str(summary.get("folderId") or "default")
            folder_name = folder_names.get(folder_id, folder_id)
            vials = box_payload.get("vials") if isinstance(box_payload.get("vials"), dict) else {}
            for position, raw in vials.items():
                if not isinstance(raw, dict) or not has_record_content(raw):
                    continue
                sample = self._mcp_safe_sample(raw)
                searchable = " ".join(
                    str(sample.get(key) or "")
                    for key in MCP_SAMPLE_FIELDS
                ) + f" {folder_name} {box_name} {position}"
                if keyword not in searchable.casefold():
                    continue
                items.append(
                    {
                        "boxId": box_id,
                        "boxName": box_name,
                        "folderId": folder_id,
                        "folderName": folder_name,
                        "position": str(position),
                        "sample": sample,
                    }
                )
                if len(items) >= limit:
                    return {"items": items, "count": len(items), "query": query}
        return {"items": items, "count": len(items), "query": query}

    def _mcp_sample_delta(self, identity: Dict[str, Any], days: int, folder_id: str) -> Dict[str, Any]:
        inventory = self._mcp_inventory(identity)
        visible_box_ids = set(inventory["visibleBoxIds"])
        folder_ids = {item.strip() for item in str(folder_id or "").split(",") if item.strip()}
        if folder_ids and "all" not in folder_ids:
            visible_box_ids = {
                box_id
                for box_id in visible_box_ids
                if str((inventory["boxes"].get(box_id, {}).get("summary") or {}).get("folderId") or "default") in folder_ids
            }
        current_cells: Dict[str, Dict[str, Any]] = {}
        for box_id in visible_box_ids:
            detail = inventory["boxes"].get(box_id) or {}
            box_payload = detail.get("box") if isinstance(detail.get("box"), dict) else {}
            vials = box_payload.get("vials") if isinstance(box_payload.get("vials"), dict) else {}
            for position, raw in vials.items():
                if isinstance(raw, dict) and str(raw.get("name") or "").strip():
                    current_cells[f"{box_id}::{position}"] = normalize_vial_record(raw)
        if not visible_box_ids:
            return {"days": days, "currentTotal": 0, "previousTotal": 0, "net": 0, "added": 0, "removed": 0, "folderId": folder_id}
        manifest = inventory["manifest"] if isinstance(inventory.get("manifest"), dict) else {}
        all_rows = self._mcp_read_log_rows(inventory["source"], manifest, "cellChange", "tail", "")
        archive_index = self._read_log_list_from_source(inventory["source"], "logs/archive/_index.json")
        for entry in archive_index:
            if not isinstance(entry, dict) or not str(entry.get("month") or ""):
                continue
            month = str(entry.get("month") or "")
            log_type = str(entry.get("type") or "cellChange")
            if log_type != "cellChange":
                continue
            all_rows.extend(self._mcp_read_log_rows(inventory["source"], manifest, "cellChange", "archive", month))
        since_ts = time.time() - days * 86400
        grouped: Dict[str, List[Dict[str, Any]]] = {}
        for row in all_rows:
            if not isinstance(row, dict) or row.get("action") not in self.SAMPLE_DELTA_ACTIONS:
                continue
            box_id = str(row.get("boxId") or "")
            position = str(row.get("pos") or "")
            if box_id not in visible_box_ids or not position:
                continue
            raw_at = str(row.get("at") or "")
            try:
                row_ts = datetime_to_timestamp(raw_at)
            except Exception:
                continue
            if row_ts < since_ts:
                continue
            row_copy = dict(row)
            row_copy["_ts"] = row_ts
            grouped.setdefault(f"{box_id}::{position}", []).append(row_copy)
        past_cells: Dict[str, Dict[str, Any]] = dict(current_cells)
        for key, rows in grouped.items():
            rows.sort(key=lambda row: float(row.get("_ts") or 0))
            before = rows[0].get("before")
            if isinstance(before, dict) and str(before.get("name") or "").strip():
                past_cells[key] = normalize_vial_record(before)
            else:
                past_cells.pop(key, None)
        current_total = len(current_cells)
        previous_total = 0
        added = 0
        removed = 0
        for key in set(current_cells) | set(past_cells):
            current = current_cells.get(key)
            previous = past_cells.get(key)
            if previous:
                previous_total += 1
            if current and not previous:
                added += 1
            elif previous and not current:
                removed += 1
            elif current and previous and self._normalize_sample_identity(current) != self._normalize_sample_identity(previous):
                added += 1
                removed += 1
        return {
            "days": days,
            "currentTotal": current_total,
            "previousTotal": previous_total,
            "net": current_total - previous_total,
            "added": added,
            "removed": removed,
            "folderId": folder_id,
        }

    def _mcp_query_logs(self, identity: Dict[str, Any], args: Dict[str, Any]) -> Dict[str, Any]:
        inventory = self._mcp_inventory(identity)
        limit = self._mcp_int_arg(args, "limit", 100, 1, 1000)
        offset = self._mcp_int_arg(args, "offset", 0, 0, 1000000000)
        log_type = self._mcp_text_arg(args, "log_type", "cellChange") or "cellChange"
        scope = self._mcp_text_arg(args, "scope", "tail") or "tail"
        month = self._mcp_text_arg(args, "month")
        rows = self._mcp_read_log_rows(inventory["source"], inventory["manifest"], log_type, scope, month)
        visible_ids = set(inventory["visibleBoxIds"])
        username = str(identity.get("username") or "")
        can_view_all = self._check_permission(identity, "userCanViewAllLogs")
        visible_rows = []
        for row in rows:
            box_id = str(row.get("boxId") or "").strip()
            actor = row.get("actor") if isinstance(row.get("actor"), dict) else {}
            actor_username = str(actor.get("username") or "").strip()
            if box_id:
                if box_id not in visible_ids:
                    continue
                if not can_view_all and actor_username != username:
                    continue
            elif not can_view_all and actor_username != username:
                continue
            visible_rows.append(row)
        query_params: Dict[str, List[str]] = {}
        arg_map = {
            "action": "action",
            "actor": "actor",
            "sample_type": "sampleType",
            "folder_id": "folderId",
            "box_keyword": "boxKeyword",
            "keyword": "keyword",
            "position": "position",
            "date_from": "dateFrom",
            "date_to": "dateTo",
        }
        for arg_key, query_key in arg_map.items():
            value = self._mcp_text_arg(args, arg_key)
            if value:
                query_params[query_key] = [value]
        filtered = self._filter_log_entries(visible_rows, query_params)
        page = filtered[offset:offset + limit]
        return {
            "logs": [self._mcp_safe_log(row) for row in page],
            "total": len(filtered),
            "offset": offset,
            "limit": limit,
            "hasMore": offset + limit < len(filtered),
            "logType": log_type,
            "scope": scope,
        }

    def _mcp_call_tool(self, identity: Dict[str, Any], session_id: str, name: str, arguments: object) -> Dict[str, Any]:
        if arguments is None:
            args: Dict[str, Any] = {}
        elif isinstance(arguments, dict):
            args = arguments
        else:
            raise McpToolError("tools/call arguments must be an object")
        if name == "freezer_health":
            return self._mcp_health(identity)
        if name == "freezer_session_info":
            return self._mcp_session_info(identity, session_id)
        if name == "freezer_list_folders":
            return self._mcp_list_folders(identity)
        if name == "freezer_list_boxes":
            return self._mcp_list_boxes(identity, self._mcp_text_arg(args, "folder_id") or "all")
        if name == "freezer_get_box":
            box_id = self._mcp_text_arg(args, "box_id")
            if not box_id:
                raise McpToolError("box_id is required")
            return self._mcp_get_box(identity, box_id)
        if name == "freezer_get_sample":
            box_id = self._mcp_text_arg(args, "box_id")
            position = self._mcp_text_arg(args, "position")
            if not box_id or not position:
                raise McpToolError("box_id and position are required")
            return self._mcp_get_sample(identity, box_id, position)
        if name == "freezer_search_samples":
            query = self._mcp_text_arg(args, "query")
            if not query:
                raise McpToolError("query is required")
            return self._mcp_search_samples(identity, query, self._mcp_int_arg(args, "limit", 100, 1, 200))
        if name == "freezer_sample_delta":
            return self._mcp_sample_delta(
                identity,
                self._mcp_int_arg(args, "days", 7, 1, 365),
                self._mcp_text_arg(args, "folder_id"),
            )
        if name == "freezer_query_logs":
            return self._mcp_query_logs(identity, args)
        raise McpToolError(f"Unknown MCP tool: {name}")

    def _handle_mcp_post(self) -> None:
        identity = self._mcp_authenticate()
        if not identity:
            return
        try:
            message = self._read_json_body()
        except StorageError as exc:
            self._mcp_jsonrpc_error(None, -32700, str(exc), status=400)
            return
        if not isinstance(message, dict) or message.get("jsonrpc") != "2.0" or not isinstance(message.get("method"), str):
            self._mcp_jsonrpc_error(None, -32600, "Invalid JSON-RPC request", status=400)
            return
        request_id = message.get("id") if "id" in message else None
        is_notification = "id" not in message
        method = str(message.get("method") or "").strip()
        if method == "initialize":
            session_id = self._mcp_start_session(identity)
        else:
            session_id = self._mcp_validate_session(identity, request_id)
            if not session_id:
                return
        if method == "notifications/initialized":
            if is_notification:
                self._write_mcp_empty(202, session_id=session_id)
            else:
                self._write_mcp_json(200, {"jsonrpc": "2.0", "id": request_id, "result": {}}, session_id=session_id)
            return
        if method == "initialize":
            result = {
                "protocolVersion": MCP_PROTOCOL_VERSION,
                "capabilities": {"tools": {"listChanged": False}},
                "serverInfo": {"name": MCP_SERVER_NAME, "version": MCP_SERVER_VERSION},
                "instructions": "Read-only Freezer inventory tools. Results are filtered by the user bound to this MCP token.",
            }
            if is_notification:
                self._write_mcp_empty(202, session_id=session_id)
            else:
                self._write_mcp_json(200, {"jsonrpc": "2.0", "id": request_id, "result": result}, session_id=session_id)
            return
        if method == "ping":
            if is_notification:
                self._write_mcp_empty(202, session_id=session_id)
            else:
                self._write_mcp_json(200, {"jsonrpc": "2.0", "id": request_id, "result": {}}, session_id=session_id)
            return
        if method == "tools/list":
            if is_notification:
                self._write_mcp_empty(202, session_id=session_id)
            else:
                self._write_mcp_json(
                    200,
                    {"jsonrpc": "2.0", "id": request_id, "result": {"tools": self._mcp_tool_definitions()}},
                    session_id=session_id,
                )
            return
        if method != "tools/call":
            if is_notification:
                self._write_mcp_empty(202, session_id=session_id)
            else:
                self._mcp_jsonrpc_error(request_id, -32601, "Method not found", session_id=session_id)
            return
        params = message.get("params")
        if not isinstance(params, dict):
            self._mcp_jsonrpc_error(request_id, -32602, "tools/call params must be an object", session_id=session_id)
            return
        name = str(params.get("name") or "").strip()
        if not name:
            self._mcp_jsonrpc_error(request_id, -32602, "Tool name is required", session_id=session_id)
            return
        try:
            result = self._mcp_call_tool(identity, session_id, name, params.get("arguments"))
            tool_result = {
                "content": [{"type": "text", "text": json.dumps(result, ensure_ascii=False)}],
                "structuredContent": result,
            }
        except McpToolError as exc:
            tool_result = {"content": [{"type": "text", "text": str(exc)}], "isError": True}
        except Exception:
            logging.exception("MCP tool execution failed: %s", name)
            tool_result = {"content": [{"type": "text", "text": "MCP tool execution failed"}], "isError": True}
        if is_notification:
            self._write_mcp_empty(202, session_id=session_id)
        else:
            self._write_mcp_json(200, {"jsonrpc": "2.0", "id": request_id, "result": tool_result}, session_id=session_id)

    def _require_mcp_management_auth(self) -> Optional[Dict[str, Any]]:
        """Session or a valid MCP token may manage this user's MCP tokens.

        MCP clients often run on a phone that is not logged into the app. The
        token is still a per-user bearer credential, never an anonymous grant.
        """
        token = self._read_bearer_token()
        if self.mini_auth_store is not None:
            session = self.mini_auth_store.get_session(token)
            if session:
                return session
        if self.mcp_token_store is not None and self.mini_auth_store is not None:
            identity = self.mcp_token_store.authenticate(token, self.mini_auth_store)
            if identity:
                return identity
        self._write_json(401, {"ok": False, "message": "Unauthorized"})
        return None

    def _handle_mcp_tokens_get(self) -> None:
        session = self._require_mcp_management_auth()
        if not session:
            return
        if self.mcp_token_store is None:
            self._write_json(503, {"ok": False, "message": "MCP token store unavailable"})
            return
        username = str(session.get("username") or "").strip()
        self._write_json(200, {"ok": True, "tokens": self.mcp_token_store.list_for_user(username)})

    def _handle_mcp_tokens_post(self) -> None:
        session = self._require_mcp_management_auth()
        if not session:
            return
        if self.mcp_token_store is None:
            self._write_json(503, {"ok": False, "message": "MCP token store unavailable"})
            return
        body = self._read_json_body()
        if not isinstance(body, dict):
            raise StorageError("JSON root must be an object")
        label = body.get("label", body.get("name", "MCP Client"))
        if isinstance(label, (dict, list, tuple, set)):
            self._write_json(400, {"ok": False, "message": "label must be a string"})
            return
        try:
            created = self.mcp_token_store.create(session.get("username"), label)
        except ValueError as exc:
            self._write_json(400, {"ok": False, "message": str(exc)})
            return
        self._write_json(201, {"ok": True, "token": created})

    def _handle_mcp_tokens_delete(self, token_id: str) -> None:
        session = self._require_mcp_management_auth()
        if not session:
            return
        if self.mcp_token_store is None:
            self._write_json(503, {"ok": False, "message": "MCP token store unavailable"})
            return
        clean_id = urllib.parse.unquote(str(token_id or "")).strip()
        if not clean_id or "/" in clean_id:
            self._write_json(404, {"ok": False, "message": "MCP token not found"})
            return
        revoked = self.mcp_token_store.revoke(session.get("username"), clean_id)
        if not revoked:
            self._write_json(404, {"ok": False, "message": "MCP token not found"})
            return
        with MCP_SESSIONS_LOCK:
            for session_id, mcp_session in list(MCP_SESSIONS.items()):
                if str(mcp_session.get("tokenId") or "") == clean_id:
                    MCP_SESSIONS.pop(session_id, None)
        self._write_json(200, {"ok": True, "id": clean_id})

    def _desktop_access_admin(self) -> Optional[Dict[str, Any]]:
        session = self._require_admin()
        if not session:
            return None
        if self.desktop_access_manager is None:
            self._write_json(503, {"ok": False, "message": "桌面外网访问组件仅在 Windows 独立版可用"})
            return None
        return session

    def _handle_desktop_access_status_get(self) -> None:
        if not self._desktop_access_admin():
            return
        self._write_json(200, {"ok": True, "status": self.desktop_access_manager.status()})

    def _handle_desktop_access_cloudflare_post(self, action: str = "configure") -> None:
        if not self._desktop_access_admin():
            return
        manager = self.desktop_access_manager
        if manager is None:
            return
        if action == "start":
            result = manager.start_mode("cloudflare")
        elif action == "stop":
            result = manager.stop_mode("cloudflare", disable=True)
        else:
            body = self._read_json_body()
            if not isinstance(body, dict):
                raise StorageError("JSON root must be an object")
            result = manager.configure_cloudflare(
                body.get("publicUrl"),
                body.get("token"),
                bool(body.get("autoStart", True)),
            )
        status = int(result.get("status") or (200 if result.get("ok") else 400))
        payload = {"ok": bool(result.get("ok")), "status": manager.status()}
        if result.get("message"):
            payload["message"] = result["message"]
        self._write_json(status if status >= 400 else 200, payload)

    def _handle_desktop_access_cloudflare_delete(self) -> None:
        if not self._desktop_access_admin():
            return
        manager = self.desktop_access_manager
        if manager is None:
            return
        result = manager.clear_credentials("cloudflare")
        self._write_json(200 if result.get("ok") else 400, {"ok": bool(result.get("ok")), "status": manager.status()})

    def _handle_desktop_access_relay_post(self, action: str = "configure") -> None:
        if not self._desktop_access_admin():
            return
        manager = self.desktop_access_manager
        if manager is None:
            return
        if action == "start":
            result = manager.start_mode("relay")
        elif action == "stop":
            result = manager.stop_mode("relay", disable=True)
        else:
            body = self._read_json_body()
            if not isinstance(body, dict):
                raise StorageError("JSON root must be an object")
            result = manager.configure_relay(
                body.get("serverUrl"),
                body.get("pairingCode"),
                body.get("publicUrl"),
                bool(body.get("autoStart", True)),
            )
        status = int(result.get("status") or (200 if result.get("ok") else 400))
        payload = {"ok": bool(result.get("ok")), "status": manager.status()}
        if result.get("message"):
            payload["message"] = result["message"]
        self._write_json(status if status >= 400 else 200, payload)

    def _handle_desktop_access_relay_delete(self) -> None:
        if not self._desktop_access_admin():
            return
        manager = self.desktop_access_manager
        if manager is None:
            return
        result = manager.clear_credentials("relay")
        self._write_json(200 if result.get("ok") else 400, {"ok": bool(result.get("ok")), "status": manager.status()})

    def _load_remote_box_bundle(
        self,
        source: object,
        index_payload: Dict[str, Any],
        target_box_id: Optional[str] = None,
    ) -> Dict[str, Any]:
        index = normalize_remote_index(index_payload) or create_empty_remote_index()
        box_rows: List[Dict[str, Any]] = []
        box_data_map: Dict[str, Dict[str, Any]] = {}
        deleted = normalize_deleted_boxes_map(index.get("deletedBoxes"))
        meta_map = normalize_box_meta_map(index.get("boxMeta"))
        for box_id, meta in meta_map.items():
            if box_id in deleted:
                continue
            if target_box_id and box_id != target_box_id:
                continue
            box_file = normalize_storage_path(meta.get("file") or build_box_shard_file_name(box_id)) or build_box_shard_file_name(box_id)
            box_state = self._load_box_shard(source, box_file, fallback_box={}, fallback_vial_updated={})
            if not box_state.get("ok"):
                return {
                    "ok": False,
                    "status": int(box_state.get("status") or 502),
                    "message": box_state.get("message") or f"Failed to load box shard: {box_id}",
                }
            box_payload = box_state.get("box") if isinstance(box_state.get("box"), dict) else {}
            if not isinstance(box_payload.get("vials"), dict):
                box_payload["vials"] = {}
            summary = summarize_box_payload(box_id, box_payload, meta)
            box_rows.append(summary)
            box_data_map[box_id] = {
                "summary": summary,
                "box": box_payload,
                "vialUpdatedAt": box_state.get("vialUpdatedAt") if isinstance(box_state.get("vialUpdatedAt"), dict) else {},
                "meta": meta,
            }
        return {"ok": True, "boxes": box_rows, "boxMap": box_data_map}

    def _load_manifest_and_index(self, source: object) -> Dict[str, Any]:
        manifest_download = self._read_json_from_source(source, MANIFEST_FILE)
        if not manifest_download.get("ok"):
            status = int(manifest_download.get("status") or 0)
            if status in (0, 404, 204):
                manifest = normalize_remote_manifest(
                    {
                        "schema": SHARD_SCHEMA,
                        "revision": 0,
                        "indexRevision": 0,
                        "indexHash": "",
                        "boxesIndexFile": BOXES_INDEX_FILE,
                        "updatedAt": "",
                    }
                )
                return {
                    "ok": True,
                    "manifest": manifest,
                    "index": create_empty_remote_index(),
                    "manifestMissing": True,
                    "indexMissing": True,
                }
            return manifest_download

        manifest = normalize_remote_manifest(manifest_download.get("data"))
        if not manifest:
            return {"ok": False, "status": 502, "message": "Invalid manifest schema"}

        index_file = normalize_storage_path(manifest.get("boxesIndexFile") or BOXES_INDEX_FILE) or BOXES_INDEX_FILE
        index_download = self._read_json_from_source(source, index_file)
        if not index_download.get("ok"):
            status = int(index_download.get("status") or 0)
            if status in (404, 204):
                index = create_empty_remote_index()
                index["revision"] = int(manifest.get("indexRevision") or manifest.get("revision") or 0)
                return {
                    "ok": True,
                    "manifest": manifest,
                    "index": index,
                    "manifestMissing": False,
                    "indexMissing": True,
                }
            return index_download

        index = normalize_remote_index(index_download.get("data"))
        if not index:
            return {"ok": False, "status": 502, "message": "Invalid boxes index schema"}
        return {
            "ok": True,
            "manifest": manifest,
            "index": index,
            "manifestMissing": False,
            "indexMissing": False,
        }

    def _load_box_shard(
        self,
        source: object,
        box_file: str,
        fallback_box: Optional[Dict[str, Any]] = None,
        fallback_vial_updated: Optional[Dict[str, Any]] = None,
    ) -> Dict[str, Any]:
        fallback_box_payload = fallback_box if isinstance(fallback_box, dict) else {}
        fallback_vial = fallback_vial_updated if isinstance(fallback_vial_updated, dict) else {}
        downloaded = self._read_json_from_source(source, box_file)
        if not downloaded.get("ok"):
            status = int(downloaded.get("status") or 0)
            if status in (404, 204):
                return {
                    "ok": True,
                    "missing": True,
                    "box": fallback_box_payload,
                    "vialUpdatedAt": fallback_vial,
                    "oldShard": None,
                }
            return downloaded

        raw = downloaded.get("data")
        if not isinstance(raw, dict):
            return {"ok": False, "status": 502, "message": "Invalid box shard payload"}
        box_payload = raw.get("box")
        if not isinstance(box_payload, dict):
            box_payload = fallback_box_payload
        vial_updated = raw.get("vialUpdatedAt")
        if not isinstance(vial_updated, dict):
            vial_updated = fallback_vial
        return {
            "ok": True,
            "missing": False,
            "box": box_payload,
            "vialUpdatedAt": {str(k): str(v) for k, v in vial_updated.items()},
            "oldShard": raw,
        }

    def _browser_session_allowed(self) -> bool:
        if self.headers.get("X-Freezer-Web-Session") != "1":
            return False
        try:
            origin = urllib.parse.urlsplit(self.headers.get("Origin") or "")
            target = urllib.parse.urlsplit(f"{origin.scheme}://{self.headers.get('Host') or ''}")
            if origin.path or origin.query or origin.fragment or origin.username is not None:
                return False
            if not origin.hostname or origin.hostname != target.hostname or target.username is not None:
                return False
            default_port = 443 if origin.scheme == "https" else 80
            if (origin.port or default_port) != (target.port or default_port):
                return False
            return origin.scheme == "https" or (
                origin.scheme == "http" and origin.hostname in ("127.0.0.1", "localhost", "::1")
            )
        except ValueError:
            return False

    def _read_browser_session_cookie(self) -> str:
        cookie = SimpleCookie()
        try:
            cookie.load(self.headers.get("Cookie") or "")
        except CookieError:
            return ""
        item = cookie.get("__Host-freezer_session")
        credential = item.value if item is not None else ""
        return credential if re.fullmatch(r"[A-Za-z0-9_-]{43}", credential) else ""

    def _static_download_authorized(self) -> bool:
        store = self.mini_auth_store
        if store is None:
            return False
        try:
            token = self._read_bearer_token()
            if token and store.get_session(token):
                return True
            credential = self._read_browser_session_cookie()
            if credential and store.resume_browser_session(credential):
                return True
        except Exception:
            logging.exception("Static download authorization failed")
        return False

    def _static_download_signature_valid(self, name: str) -> bool:
        params = self._query_params()
        try:
            expires = int((params.get("exp") or ["0"])[0])
        except (TypeError, ValueError):
            return False
        if expires < int(time.time()) or expires > int(time.time()) + 3600:
            return False
        supplied = str((params.get("sig") or [""])[0]).strip().lower()
        expected = hmac.new(
            DOWNLOAD_SIGNING_SECRET.encode("utf-8"),
            f"{name}\n{expires}".encode("utf-8"),
            hashlib.sha256,
        ).hexdigest()
        return bool(supplied) and hmac.compare_digest(supplied, expected)

    @staticmethod
    def _browser_session_header(credential: str = "", max_age: int = 0) -> Tuple[str, str]:
        return ("Set-Cookie", f"__Host-freezer_session={credential}; Path=/; Max-Age={max_age}; "
                              "HttpOnly; Secure; SameSite=Strict")

    def _handle_auth_login_post(self) -> None:
        body = self._read_json_body()
        if not isinstance(body, dict):
            raise StorageError("JSON root must be an object")
        if self.mini_auth_store is None:
            self._write_json(503, {"ok": False, "message": "mini program auth unavailable"})
            return
        allowed = self._browser_session_allowed()
        previous = self._read_browser_session_cookie() if allowed else ""
        headers = [("Cache-Control", "no-store")]
        browser_remembered = False
        password_remembered = False
        if body.get("resumeBrowserSession") is True:
            remembered_username = str(body.get("rememberedUsername") or "").strip() if "rememberedUsername" in body else None
            session = self.mini_auth_store.resume_browser_session(previous, remembered_username=remembered_username)
            if session is None:
                if allowed and remembered_username is None:
                    headers.append(self._browser_session_header())
                self._write_json(401, {"ok": False, "reason": "unauthorized", "message": "Session expired"}, headers)
                return
            browser_remembered = True
            password_remembered = remembered_username is not None
        else:
            remember = allowed and body.get("rememberBrowserSession") is True
            result = (self.mini_auth_store.login(body.get("username"), body.get("password"), remember_browser=True,
                                                remember_password=body.get("rememberPassword") is True)
                      if remember else self.mini_auth_store.login(body.get("username"), body.get("password")))
            if not result.get("ok"):
                status = 503 if result.get("reason") == "auth_not_configured" else 401
                self._write_json(status, {"ok": False, "reason": result.get("reason"), "message": result.get("message")}, headers)
                return
            session = result["session"]
            if previous:
                self.mini_auth_store.forget_browser_session(previous)
            if allowed:
                credential = result.get("browserCookie", "")
                browser_remembered = bool(credential)
                password_remembered = browser_remembered and body.get("rememberPassword") is True
                headers.append(self._browser_session_header(credential, result.get("browserMaxAge", 0)))
        source = self._resolve_active_source()
        self._write_json(200, self._with_legacy_ready_alias({
            "ok": True,
            "token": session["token"],
            "session": session,
            "browserSessionRemembered": browser_remembered,
            "passwordRemembered": password_remembered,
            "storageReady": bool(source),
            "auth": self.mini_auth_store.auth_summary(),
        }), headers)

    def _handle_auth_logout_post(self) -> None:
        allowed = self._browser_session_allowed()
        if not allowed:
            session = self._require_mini_auth()
            if not session:
                return
            self.mini_auth_store.logout(self._read_bearer_token())
            self._write_json(200, {"ok": True, "username": session.get("username")})
            return
        if self.mini_auth_store is None:
            self._write_json(503, {"ok": False, "message": "mini program auth unavailable"})
            return
        body = self._read_json_body()
        if not isinstance(body, dict):
            raise StorageError("JSON root must be an object")
        kept = self.mini_auth_store.logout_browser_session(
            self._read_browser_session_cookie(), self._read_bearer_token(),
            keep_remembered=body.get("keepRememberedPassword") is True,
        )
        headers = [("Cache-Control", "no-store")]
        if not kept:
            headers.append(self._browser_session_header())
        self._write_json(200, {"ok": True, "rememberedPasswordKept": kept}, headers)

    def _handle_auth_password_post(self) -> None:
        session = self._require_mini_auth()
        if not session:
            return
        body = self._read_json_body()
        if not isinstance(body, dict):
            raise StorageError("JSON root must be an object")
        username = str(session.get("username") or "").strip()
        old_pwd = str(body.get("oldPassword") or "")
        new_pwd = str(body.get("newPassword") or "")
        if self.mini_auth_store is None:
            self._write_json(503, {"ok": False, "message": "Auth store unavailable"})
            return
        result = self.mini_auth_store.change_password(username, old_pwd, new_pwd)
        headers = [("Cache-Control", "no-store")]
        if result.get("ok") and self._browser_session_allowed():
            headers.append(self._browser_session_header())
        self._write_json(200 if result.get("ok") else 400, result, headers)

    def _require_admin(self) -> Optional[Dict[str, Any]]:
        session = self._require_mini_auth()
        if not session:
            return None
        if str(session.get("role") or "").strip().lower() != "admin":
            self._write_json(403, {"ok": False, "message": "Admin access required"})
            return None
        return session

    def _check_permission(self, session: Optional[Dict[str, Any]], perm: str) -> bool:
        if not isinstance(session, dict):
            return False
        if str(session.get("role") or "").strip().lower() == "admin":
            return True
        return permission_can(session.get("permissions"), perm)

    def _require_permission(self, session: Optional[Dict[str, Any]], perm: str, message: str = "权限不足") -> bool:
        if self._check_permission(session, perm):
            return True
        self._write_json(403, {"ok": False, "message": message})
        return False

    def _handle_admin_users_list(self) -> None:
        if not self._require_admin():
            return
        users = self.mini_auth_store.list_users() if self.mini_auth_store else []
        self._write_json(200, {"ok": True, "users": users})

    def _handle_admin_users_create_post(self) -> None:
        if not self._require_admin():
            return
        body = self._read_json_body()
        if not isinstance(body, dict):
            raise StorageError("JSON root must be an object")
        result = self.mini_auth_store.create_user(
            body.get("username", ""),
            body.get("password", ""),
            body.get("displayName", ""),
            body.get("role", "user"),
        ) if self.mini_auth_store else {"ok": False, "message": "Auth store unavailable"}
        self._write_json(200 if result.get("ok") else 400, result)

    def _handle_admin_users_patch(self, username: str) -> None:
        if not self._require_admin():
            return
        body = self._read_json_body()
        if not isinstance(body, dict):
            raise StorageError("JSON root must be an object")
        result = self.mini_auth_store.update_user(username, body) if self.mini_auth_store else {"ok": False, "message": "Auth store unavailable"}
        self._write_json(200 if result.get("ok") else 400, result)

    def _handle_admin_users_password_post(self, username: str) -> None:
        if not self._require_admin():
            return
        body = self._read_json_body()
        if not isinstance(body, dict):
            raise StorageError("JSON root must be an object")
        new_password = str(body.get("newPassword") or "").strip()
        result = self.mini_auth_store.reset_password(username, new_password) if self.mini_auth_store else {"ok": False, "message": "Auth store unavailable"}
        self._write_json(200 if result.get("ok") else 400, result)

    def _count_private_assets(self, username: str) -> Dict[str, int]:
        source = self._resolve_active_source()
        if not source:
            return {"folders": 0, "boxes": 0, "samples": 0}
        mi = self._load_manifest_and_index(source)
        index = mi.get("index") if mi.get("ok") else {}
        folders_raw = index.get("folders") or {}
        folder_ids = set()
        private_folders = 0
        for fid, fdata in dict(folders_raw).items():
            vis = str(fdata.get("visibility") or "public").strip()
            owner = str(fdata.get("ownerUsername") or "").strip()
            if vis == "private" and owner == username:
                private_folders += 1
                folder_ids.add(fid)
        meta_map = normalize_box_meta_map(index.get("boxMeta"))
        private_boxes = 0
        private_samples = 0
        for bid, meta in meta_map.items():
            shard_result = self._read_json_from_source(source, meta.get("file", ""))
            if not shard_result.get("ok"):
                continue
            box = (shard_result.get("data") or {}).get("box") or {}
            vis = str(box.get("visibility") or "public").strip()
            owner = str(box.get("ownerUsername") or "").strip()
            if vis == "private" and owner == username:
                private_boxes += 1
                vials = box.get("vials") if isinstance(box.get("vials"), dict) else {}
                for vial in vials.values():
                    if isinstance(vial, dict) and vial.get("name"):
                        private_samples += 1
        return {"folders": private_folders, "boxes": private_boxes, "samples": private_samples}

    def _handle_admin_users_private_assets_get(self, username: str) -> None:
        if not self._require_admin():
            return
        assets = self._count_private_assets(username)
        self._write_json(200, {"ok": True, "username": username, **assets})

    def _handle_admin_users_transfer_private_post(self, username: str) -> None:
        admin_session = self._require_admin()
        if not admin_session:
            return
        body = self._read_json_body()
        target = str(body.get("target") or "public").strip() if isinstance(body, dict) else "public"
        target_user = str(body.get("username") or "").strip() if isinstance(body, dict) else ""
        if target not in ("public", "user"):
            self._write_json(400, {"ok": False, "message": "target must be 'public' or 'user'"})
            return
        if target == "user" and not target_user:
            self._write_json(400, {"ok": False, "message": "target username required when target is 'user'"})
            return
        if target == "user":
            all_users = self.mini_auth_store.list_users() if self.mini_auth_store else []
            target_row = next((u for u in all_users if str(u.get("username") or "") == target_user), None)
            if not target_row or bool(target_row.get("disabled")):
                self._write_json(400, {"ok": False, "message": "目标用户不存在或已禁用"})
                return
        source = self._resolve_active_source()
        if not source:
            self._write_json(503, {"ok": False, "message": "Storage backend not ready"})
            return
        mi = self._load_manifest_and_index(source)
        index = mi.get("index") if mi.get("ok") else {}
        if not index:
            self._write_json(502, {"ok": False, "message": "Failed to load index"})
            return
        now_iso = utc_now_iso()
        changed_folders = 0
        changed_boxes = 0
        folders_raw = index.get("folders") or {}
        for fid, fdata in dict(folders_raw).items():
            vis = str(fdata.get("visibility") or "public").strip()
            owner = str(fdata.get("ownerUsername") or "").strip()
            if vis == "private" and owner == username:
                if target == "public":
                    fdata["visibility"] = "public"
                    fdata["ownerUsername"] = ""
                else:
                    fdata["ownerUsername"] = target_user
                changed_folders += 1
        meta_map = normalize_box_meta_map(index.get("boxMeta"))
        for bid, meta in meta_map.items():
            shard_result = self._read_json_from_source(source, meta.get("file", ""))
            if not shard_result.get("ok"):
                continue
            box = (shard_result.get("data") or {}).get("box") or {}
            vis = str(box.get("visibility") or "public").strip()
            owner = str(box.get("ownerUsername") or "").strip()
            if vis == "private" and owner == username:
                if target == "public":
                    box["visibility"] = "public"
                    box["ownerUsername"] = ""
                else:
                    box["ownerUsername"] = target_user
                changed_boxes += 1
                content_hash = compute_box_content_hash(bid, box, {})
                shard = {"schema": SHARD_SCHEMA, "boxId": bid, "boxRev": meta.get("boxRev", 0) + 1, "contentHash": content_hash, "updatedAt": now_iso, "box": box, "vialUpdatedAt": {}}
                self._write_json_to_source(source, meta.get("file", ""), shard)
        index["revision"] = max(0, int(index.get("revision") or 0)) + 1
        index["updatedAt"] = now_iso
        index_file = BOXES_INDEX_FILE
        self._write_json_to_source(source, index_file, index)
        admin_actor = self._actor_from_session(admin_session or {})
        self._append_audit_log(source, "private_transfer", {"actor": admin_actor, "from": username, "target": target, "targetUser": target_user, "folders": changed_folders, "boxes": changed_boxes})
        self._write_json(200, {"ok": True, "message": f"Transferred {changed_folders} folders and {changed_boxes} boxes", "foldersTransferred": changed_folders, "boxesTransferred": changed_boxes})

    def _append_audit_log(self, source, action, data):
        try:
            log_entry = {"at": utc_now_iso(), "action": action, "data": data}
            mi = self._load_manifest_and_index(source)
            manifest = mi.get("manifest") if mi.get("ok") else {}
            log_files = self._log_files_from_manifest(manifest)
            self._append_log_rows_to_source(source, log_files["cellChange"], [log_entry], limit=1000)
        except Exception:
            pass

    def _handle_admin_users_delete(self, username: str) -> None:
        if not self._require_admin():
            return
        assets = self._count_private_assets(username)
        total = assets["folders"] + assets["boxes"]
        if total > 0:
            self._write_json(409, {"ok": False, "message": f"用户仍有私人资产：{assets['folders']} 个文件夹、{assets['boxes']} 个容器、{assets['samples']} 个样本。请先转移或转为公共。",
                "privateAssets": assets})
            return
        result = self.mini_auth_store.delete_user(username) if self.mini_auth_store else {"ok": False, "message": "Auth store unavailable"}
        self._write_json(200 if result.get("ok") else 400, result)

    def _handle_admin_users_export_get(self) -> None:
        if not self._require_admin():
            return
        if self.mini_auth_store is None:
            self._write_json(503, {"ok": False, "message": "Auth store unavailable"})
            return
        data = self.mini_auth_store.export_users_config()
        self._write_json(200, {"ok": True, **data})

    def _handle_admin_users_import_post(self) -> None:
        if not self._require_admin():
            return
        if self.mini_auth_store is None:
            self._write_json(503, {"ok": False, "message": "Auth store unavailable"})
            return
        body = self._read_json_body()
        if not isinstance(body, dict):
            self._write_json(400, {"ok": False, "message": "invalid JSON body"})
            return
        result = self.mini_auth_store.import_users_config(body)
        if not result.get("ok"):
            self._write_json(400, result)
            return
        self._write_json(200, result)

    def _handle_admin_database_export_get(self) -> None:
        session = self._require_admin()
        if not session:
            return
        if self.mini_auth_store is None:
            self._write_json(503, {"ok": False, "message": "Auth store unavailable"})
            return
        remote = self._load_business_remote_state()
        if not remote:
            return
        source = remote["source"]
        index = remote.get("index") or create_empty_remote_index()
        manifest = remote.get("manifest") or {}
        box_bundle = self._load_remote_box_bundle(source, index)
        if not box_bundle.get("ok"):
            self._write_json(502, {"ok": False, "message": box_bundle.get("message") or "Failed to load boxes"})
            return
        boxes = {}
        vial_updated_at = {}
        for bid, entry in box_bundle.get("boxMap", {}).items():
            box_payload = entry.get("box") or {}
            if isinstance(box_payload, dict):
                boxes[bid] = box_payload
                vua = entry.get("vialUpdatedAt") or {}
                if isinstance(vua, dict):
                    vial_updated_at[bid] = vua
        log_files = self._log_files_from_manifest(manifest)
        cell_logs = self._read_log_list_from_source(source, log_files["cellChange"])
        backup_logs = self._read_log_list_from_source(source, log_files["sync"])
        auth = self.mini_auth_store.export_users_config()
        payload = {
            "schema": "freezer-database-backup-v1",
            "exportedAt": utc_now_iso(),
            "auth": auth,
            "data": {
                "folders": index.get("folders") or {},
                "boxes": boxes,
                "vialUpdatedAt": vial_updated_at,
                "deletedBoxes": index.get("deletedBoxes") or {},
                "announcements": index.get("announcements") or [],
            },
            "logs": {
                "cellChangeLogs": cell_logs,
                "backupLogs": backup_logs,
            },
        }
        self._write_json(200, {"ok": True, **payload})

    def _handle_admin_database_import_post(self) -> None:
        session = self._require_admin()
        if not session:
            return
        current_admin = str(session.get("username") or "").strip()
        body = self._read_json_body()
        with STATE_WRITE_LOCK:
            self.storage_backend.write_receipts.clear()
            self._import_database_locked(current_admin, body)

    def _import_database_locked(self, current_admin, body):
        if not isinstance(body, dict):
            self._write_json(400, {"ok": False, "message": "invalid JSON body"})
            return
        if body.get("schema") != "freezer-database-backup-v1":
            self._write_json(400, {"ok": False, "message": "invalid schema, expected freezer-database-backup-v1"})
            return
        auth_payload = body.get("auth")
        if not isinstance(auth_payload, dict):
            self._write_json(400, {"ok": False, "message": "auth section missing"})
            return
        data_payload = body.get("data")
        if not isinstance(data_payload, dict):
            self._write_json(400, {"ok": False, "message": "data section missing"})
            return
        logs_payload = body.get("logs")
        if not isinstance(logs_payload, dict):
            logs_payload = {}
        # --- Validate source availability BEFORE any writes ---
        source = self._resolve_active_source()
        if not source:
            self._write_json(401, {"ok": False, "message": "Storage backend not ready"})
            return
        # --- Pre-validate auth has at least 1 enabled admin ---
        users_raw = auth_payload.get("users") if isinstance(auth_payload, dict) else []
        pre_admin_count = 0
        if isinstance(users_raw, list):
            for u in users_raw:
                if str(u.get("role") or "user").strip().lower() == "admin" and not u.get("disabled"):
                    pre_admin_count += 1
        if pre_admin_count < 1:
            self._write_json(400, {"ok": False, "message": "backup must include at least one enabled admin user"})
            return
        # --- Pre-validate data_payload has valid folders/boxes structure ---
        folders_in = data_payload.get("folders") or {}
        boxes_in = data_payload.get("boxes") or {}
        if not isinstance(folders_in, dict) or not isinstance(boxes_in, dict):
            self._write_json(400, {"ok": False, "message": "data.folders and data.boxes must be objects"})
            return
        # --- Build valid usernames from backup payload (no auth import yet) ---
        fresh_usernames = set()
        if isinstance(users_raw, list):
            for u in users_raw:
                uname = str(u.get("username") or "").strip()
                if uname:
                    fresh_usernames.add(uname)
        if not fresh_usernames:
            self._write_json(400, {"ok": False, "message": "backup must include at least one user"})
            return
        if current_admin:
            fresh_usernames.add(current_admin)
        now_iso = utc_now_iso()
        # --- Pre-read current state for rollback ---
        mi = self._load_manifest_and_index(source)
        old_manifest = json.loads(json.dumps(mi.get("manifest"))) if mi.get("ok") else {}
        old_index = json.loads(json.dumps(mi.get("index"))) if mi.get("ok") else {}
        if not old_manifest:
            old_manifest = {
                "schema": SHARD_SCHEMA, "revision": 0, "updatedAt": "",
                "boxesIndexFile": BOXES_INDEX_FILE,
                "logsFiles": {"cellChange": "logs/cell_change_tail.json", "sync": "logs/sync_tail.json"},
            }
        if not old_index:
            old_index = dict(create_empty_remote_index())
        old_index_file = normalize_storage_path(old_manifest.get("boxesIndexFile") or BOXES_INDEX_FILE) or BOXES_INDEX_FILE
        # Read old box shards for each box about to be written
        old_shards: Dict[str, object] = {}
        for bid in boxes_in:
            if not isinstance(bid, str) or not bid:
                continue
            box_file = build_box_shard_file_name(bid)
            shard_result = self._read_json_from_source(source, box_file)
            if shard_result.get("ok") and isinstance(shard_result.get("data"), dict):
                old_shards[bid] = shard_result["data"]
            else:
                old_shards[bid] = None  # new box, no old shard
        # Read old log files
        log_files = self._log_files_from_manifest(old_manifest)
        old_cell_logs = self._read_log_list_from_source(source, log_files["cellChange"])
        old_sync_logs = self._read_log_list_from_source(source, log_files["sync"])
        old_cell_payload = {"schema": "freezer-log-tail-v1", "updatedAt": now_iso, "logs": old_cell_logs}
        old_sync_payload = {"schema": "freezer-log-tail-v1", "updatedAt": now_iso, "logs": old_sync_logs}
        # --- Fix folder ownerUsername ---
        folders_out = {}
        for fid, fdata in folders_in.items():
            if not isinstance(fdata, dict):
                continue
            fdata = normalize_fridge_folder_metadata(fdata, fid)
            vis = str(fdata.get("visibility") or "public").strip()
            owner = str(fdata.get("ownerUsername") or "").strip()
            if vis == "private":
                if not owner or owner not in fresh_usernames:
                    fdata["ownerUsername"] = current_admin
                fdata["visibility"] = "private"
            else:
                fdata["visibility"] = "public"
                fdata["ownerUsername"] = ""
            folders_out[fid] = fdata
        # --- Build new index ---
        index = json.loads(json.dumps(old_index)) if old_index else dict(create_empty_remote_index())
        index_revision = max(0, int(index.get("revision") or 0)) + 1
        index["folders"] = folders_out
        # --- Rollback tracking ---
        uploaded_boxes: List[str] = []
        uploaded_index = False
        uploaded_manifest = False
        uploaded_cell_log = False
        uploaded_sync_log = False
        rollback_failed_paths: List[str] = []
        # --- Write box shards ---
        vial_updated_at = data_payload.get("vialUpdatedAt") or {}
        deleted_boxes_in = data_payload.get("deletedBoxes") or {}
        meta_map = {}
        try:
            for bid, box_payload in boxes_in.items():
                if not isinstance(box_payload, dict):
                    continue
                box_payload = dict(box_payload)
                so_val = box_payload.get("sortOrder")
                if isinstance(so_val, (int, float)) and not isinstance(so_val, bool):
                    box_payload["sortOrder"] = int(so_val)
                elif "sortOrder" in box_payload:
                    del box_payload["sortOrder"]
                rack_position = normalize_rack_position(box_payload.get("rackPosition"))
                if rack_position is None:
                    box_payload.pop("rackPosition", None)
                else:
                    box_payload["rackPosition"] = rack_position
                lowtemp_position = normalize_lowtemp_position(box_payload.get("lowtempPosition"))
                if lowtemp_position is None:
                    box_payload.pop("lowtempPosition", None)
                else:
                    box_payload["lowtempPosition"] = lowtemp_position
                h80_position = normalize_h80_position(box_payload.get("h80Position"))
                if h80_position is None:
                    box_payload.pop("h80Position", None)
                else:
                    box_payload["h80Position"] = h80_position
                ln2_position = normalize_ln2_position(box_payload.get("ln2Position"))
                if ln2_position is None:
                    box_payload.pop("ln2Position", None)
                else:
                    box_payload["ln2Position"] = ln2_position
                vis = str(box_payload.get("visibility") or "public").strip()
                owner = str(box_payload.get("ownerUsername") or "").strip()
                if vis == "private":
                    if not owner or owner not in fresh_usernames:
                        box_payload["ownerUsername"] = current_admin
                    box_payload["visibility"] = "private"
                else:
                    box_payload["visibility"] = "public"
                    box_payload["ownerUsername"] = ""
                box_file = build_box_shard_file_name(bid)
                vua = {}
                if isinstance(vial_updated_at, dict):
                    bid_vua = vial_updated_at.get(bid)
                    if isinstance(bid_vua, dict):
                        vua = {str(k): str(v) for k, v in bid_vua.items()}
                content_hash = compute_box_content_hash(bid, box_payload, vua)
                shard = {
                    "schema": SHARD_SCHEMA,
                    "boxId": bid, "boxRev": 1, "contentHash": content_hash,
                    "updatedAt": now_iso, "box": box_payload, "vialUpdatedAt": vua,
                }
                put_box = self._write_json_to_source(source, box_file, shard)
                if not put_box.get("ok"):
                    raise StorageError(put_box.get("message") or f"Write box shard failed: {bid}")
                uploaded_boxes.append(bid)
                meta_map[bid] = {"boxRev": 1, "contentHash": content_hash, "updatedAt": now_iso, "file": box_file}
            index["schema"] = SHARD_SCHEMA
            index["revision"] = index_revision
            index["updatedAt"] = now_iso
            index["boxMeta"] = meta_map
            index["deletedBoxes"] = dict(deleted_boxes_in) if isinstance(deleted_boxes_in, dict) else {}
            put_index = self._write_json_to_source(source, old_index_file, index)
            if not put_index.get("ok"):
                raise StorageError(put_index.get("message") or "Write index file failed")
            uploaded_index = True
            next_manifest = json.loads(json.dumps(old_manifest)) if isinstance(old_manifest, dict) else {}
            next_manifest["schema"] = SHARD_SCHEMA
            next_manifest["revision"] = index_revision
            next_manifest["indexRevision"] = index_revision
            next_manifest["updatedAt"] = now_iso
            next_manifest["indexHash"] = build_index_hash(index)
            next_manifest["boxesIndexFile"] = old_index_file
            put_manifest = self._write_json_to_source(source, MANIFEST_FILE, next_manifest)
            if not put_manifest.get("ok"):
                raise StorageError(put_manifest.get("message") or "Write manifest file failed")
            uploaded_manifest = True
            # --- Write logs (overwrite) ---
            cell_logs = logs_payload.get("cellChangeLogs")
            if isinstance(cell_logs, list):
                log_payload = {"schema": "freezer-log-tail-v1", "updatedAt": now_iso, "logs": cell_logs}
                put_cell = self._write_json_to_source(source, log_files["cellChange"], log_payload)
                if not put_cell.get("ok"):
                    raise StorageError(put_cell.get("message") or "Write cellChange log failed")
                uploaded_cell_log = True
            backup_logs = logs_payload.get("backupLogs")
            if isinstance(backup_logs, list):
                log_payload = {"schema": "freezer-log-tail-v1", "updatedAt": now_iso, "logs": backup_logs}
                put_sync = self._write_json_to_source(source, log_files["sync"], log_payload)
                if not put_sync.get("ok"):
                    raise StorageError(put_sync.get("message") or "Write backup log failed")
                uploaded_sync_log = True
        except Exception as exc:
            # --- Rollback: restore old state in reverse order ---
            if uploaded_sync_log:
                r = self._write_json_to_source(source, log_files["sync"], old_sync_payload)
                if not r.get("ok"):
                    rollback_failed_paths.append(log_files["sync"])
            if uploaded_cell_log:
                r = self._write_json_to_source(source, log_files["cellChange"], old_cell_payload)
                if not r.get("ok"):
                    rollback_failed_paths.append(log_files["cellChange"])
            if uploaded_manifest:
                r = self._write_json_to_source(source, MANIFEST_FILE, old_manifest)
                if not r.get("ok"):
                    rollback_failed_paths.append(MANIFEST_FILE)
            if uploaded_index:
                r = self._write_json_to_source(source, old_index_file, old_index)
                if not r.get("ok"):
                    rollback_failed_paths.append(old_index_file)
            for bid in reversed(uploaded_boxes):
                old_data = old_shards.get(bid)
                box_file = build_box_shard_file_name(bid)
                if isinstance(old_data, dict):
                    r = self._write_json_to_source(source, box_file, old_data)
                    if not r.get("ok"):
                        rollback_failed_paths.append(box_file)
                else:
                    r = self._delete_from_source(source, box_file)
                    if not r.get("ok"):
                        rollback_failed_paths.append(box_file)
            if rollback_failed_paths:
                payload = {
                    "ok": False, "reason": "import_failed_rollback_incomplete",
                    "message": f"Database import failed and rollback incomplete: {exc}",
                    "rollback": "incomplete",
                    "residualPaths": sorted(set(rollback_failed_paths)),
                }
            else:
                payload = {
                    "ok": False, "reason": "import_failed_rolled_back",
                    "message": f"Database import failed and rolled back: {exc}",
                    "rollback": "complete",
                }
            self._write_json(502, payload)
            return
        # --- All business data + logs written successfully → now import auth ---
        if self.mini_auth_store is None:
            self._write_json(503, {"ok": False, "message": "Auth store unavailable"})
            return
        auth_result = self.mini_auth_store.import_users_config(auth_payload)
        if not auth_result.get("ok"):
            self._write_json(500, {"ok": False, "message": "Business data restored but auth import failed"})
            return
        # Clean up orphan box shards (boxes in old index but not in the imported backup)
        orphan_ids = set()
        old_box_meta = old_index.get("boxMeta") if isinstance(old_index.get("boxMeta"), dict) else {}
        for bid, old_meta in old_box_meta.items():
            if bid not in boxes_in and isinstance(old_meta, dict):
                orphan_ids.add(bid)
        for bid in orphan_ids:
            old_meta = old_box_meta.get(bid)
            if isinstance(old_meta, dict):
                orphan_file = normalize_storage_path(old_meta.get("file") or build_box_shard_file_name(bid)) or build_box_shard_file_name(bid)
                self._delete_from_source(source, orphan_file)
        self._write_json(200, {"ok": True, "message": "Database import complete", "auth": auth_result})

    # ------------------------------------------------------------ Quark Drive
    def _quark_config_path(self) -> pathlib.Path:
        return self.data_root / _QUARK_CONFIG_FILENAME

    def _quark_load_config(self) -> Dict[str, Any]:
        return load_quark_config(self.data_root)

    def _quark_save_config(self, cfg: Dict[str, Any]) -> None:
        save_quark_config(self.data_root, cfg)

    def _quark_public_config(self, cfg: Dict[str, Any]) -> Dict[str, Any]:
        """Never leak the cookie; distinguish "configured" from "verified"."""
        cookie = str(cfg.get("cookie") or "")
        has_cookie = False
        fields = 0
        if quark_drive is not None:
            has_cookie, _ = quark_drive.cookie_has_login(cookie)
            fields = sum(1 for k in quark_drive.LOGIN_KEYS if k in cookie)
        verified_at = str(cfg.get("connectionVerifiedAt") or "")
        return {
            "enabled": bool(cfg.get("enabled")),
            "rootDir": cfg.get("rootDir") or "FreezerBackup",
            "autoUpload": bool(cfg.get("autoUpload")),
            "hasCookie": has_cookie,
            "cookieFields": fields,
            "cookieFieldsTotal": len(quark_drive.LOGIN_KEYS) if quark_drive else 4,
            "configured": has_cookie,
            "connectionVerified": bool(verified_at),
            "connectionVerifiedAt": verified_at,
            "needsRelogin": bool(cfg.get("needsRelogin")),
            "lastUploadAt": cfg.get("lastUploadAt") or "",
            "lastUploadName": cfg.get("lastUploadName") or "",
            "lastUploadStatus": cfg.get("lastUploadStatus") or "",
            "lastUploadMessage": cfg.get("lastUploadMessage") or "",
        }

    def _quark_upload_state(self) -> Dict[str, Any]:
        return self.quark_state.snapshot_upload()

    def _quark_set_state(self, **kw: Any) -> None:
        self.quark_state.update_upload(**kw)

    def _maybe_auto_upload_backup(self, run_result: Any) -> None:
        """Enqueue an upload after a successful scheduled/manual backup."""
        auto_upload_backup(self.backup_manager, self.quark_state, run_result)

    def _handle_quark_config_get(self) -> None:
        if not self._require_admin():
            return
        cfg = self._quark_load_config()
        self._write_json(200, {"ok": True, "config": self._quark_public_config(cfg),
                               "available": quark_drive is not None,
                               "uploadState": self._quark_upload_state()})

    def _handle_quark_config_post(self) -> None:
        if not self._require_admin():
            return
        if quark_drive is None:
            self._write_json(503, {"ok": False, "message": "quark_drive 模块未加载"})
            return
        body = self._read_json_body()
        if not isinstance(body, dict):
            self._write_json(400, {"ok": False, "message": "JSON body required"})
            return
        new_cookie: Optional[str] = None
        if "cookie" in body:
            candidate = str(body.get("cookie") or "").strip()
            if candidate:
                ok, why = quark_drive.cookie_has_login(candidate)
                if not ok:
                    self._write_json(400, {"ok": False, "message": why})
                    return
            new_cookie = candidate
        with quark_config_transaction(self.data_root) as cfg:
            if new_cookie is not None:
                if cfg.get("cookie") != new_cookie:
                    cfg["connectionVerifiedAt"] = ""
                    cfg["needsRelogin"] = False
                cfg["cookie"] = new_cookie
            if "rootDir" in body:
                cfg["rootDir"] = str(body.get("rootDir") or "FreezerBackup").strip() or "FreezerBackup"
            if "enabled" in body:
                cfg["enabled"] = bool(body.get("enabled"))
            if "autoUpload" in body:
                cfg["autoUpload"] = bool(body.get("autoUpload"))
            if "clearCookie" in body and body.get("clearCookie"):
                cfg["cookie"] = ""
                cfg["connectionVerifiedAt"] = ""
                cfg["needsRelogin"] = False
            saved = dict(cfg)
        self._write_json(200, {"ok": True, "config": self._quark_public_config(saved)})

    def _handle_quark_probe_post(self) -> None:
        if not self._require_admin():
            return
        if quark_drive is None:
            self._write_json(503, {"ok": False, "message": "quark_drive 模块未加载"})
            return
        cfg = self._quark_load_config()
        result = quark_drive.probe(str(cfg.get("cookie") or ""), cfg.get("rootDir") or "FreezerBackup")
        try:
            with quark_config_transaction(self.data_root) as live:
                if result.get("ok"):
                    live["connectionVerifiedAt"] = utc_now_iso()
                    live["needsRelogin"] = False
                elif result.get("needsRelogin"):
                    live["needsRelogin"] = True
                    live["connectionVerifiedAt"] = ""
                else:
                    live["connectionVerifiedAt"] = ""
        except Exception:
            logging.warning("cannot persist quark probe result", exc_info=True)
        result["config"] = self._quark_public_config(self._quark_load_config())
        self._write_json(200 if result.get("ok") else 400, result)

    def _handle_quark_status_get(self) -> None:
        if not self._require_admin():
            return
        self._write_json(200, {"ok": True, "uploadState": self._quark_upload_state()})

    def _handle_quark_upload_post(self) -> None:
        if not self._require_admin():
            return
        if quark_drive is None:
            self._write_json(503, {"ok": False, "message": "quark_drive 模块未加载"})
            return
        if self.backup_manager is None:
            self._write_json(503, {"ok": False, "message": "备份管理器不可用"})
            return
        body = self._read_json_body()
        if not isinstance(body, dict):
            self._write_json(400, {"ok": False, "message": "JSON body required"})
            return
        cfg = self._quark_load_config()
        ok, why = quark_drive.cookie_has_login(str(cfg.get("cookie") or ""))
        if not ok:
            self._write_json(400, {"ok": False, "message": why, "needCookie": True})
            return
        name = str(body.get("name") or "").strip()
        if not name:
            self._write_json(400, {"ok": False, "message": "name required"})
            return
        result = quark_enqueue_upload(self.backup_manager, self.quark_state,
                                      name, source="manual", cfg=cfg)
        if not (result.get("started") or result.get("queued") or result.get("merged")):
            status = 400 if result.get("state") == "error" else 409
            self._write_json(status, {"ok": False,
                                      "message": result.get("message") or "上传任务被拒绝",
                                      "state": result.get("state"),
                                      "uploadState": self._quark_upload_state()})
            return
        self._write_json(200, {"ok": True, "started": bool(result.get("started")),
                               "queued": bool(result.get("queued")),
                               "merged": bool(result.get("merged")),
                               "position": result.get("position"),
                               "file": name,
                               "uploadState": self._quark_upload_state()})

    # ---- deployment-side native QR login (no host bridge, no CLI) ----
    def _quark_qr_session_key(self) -> str:
        """Stable identifier for the calling admin session.

        A login job is bound to the admin that started it, so no other session
        (admin or not) can read its QR, its state, or cancel it.
        """
        token = self._read_bearer_token()
        return "s:" + hashlib.sha256(str(token or "").encode("utf-8")).hexdigest()[:32]

    def _quark_qr_manager(self):
        holder = getattr(self, "quark_qr_manager", None)
        if holder is None:
            return None
        binder = getattr(holder, "get", None)
        if callable(binder):
            return binder(self.data_root)
        return holder

    def _quark_qr_write_json(self, status: int, payload: dict) -> None:
        """JSON reply for QR endpoints: never cacheable anywhere."""
        data = json.dumps(payload, ensure_ascii=False).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(data)))
        self.send_header("Cache-Control", "no-store, no-cache, must-revalidate, private")
        self.send_header("Pragma", "no-cache")
        self.send_header("Expires", "0")
        self.send_header("X-Content-Type-Options", "nosniff")
        self.end_headers()
        if getattr(self, "command", "") != "HEAD":
            self.wfile.write(data)

    def _quark_qr_error(self, exc) -> None:
        code = getattr(exc, "code", "internal_error")
        status = {"busy": 409, "forbidden": 403, "unknown_job": 404,
                  "no_browser": 503, "sandbox_unavailable": 503,
                  "untrusted_origin": 502, "qr_unavailable": 502}.get(code, 500)
        payload = {"ok": False, "code": code}
        if code == "no_browser":
            payload["missing"] = getattr(exc, "detail", "")
        elif code == "sandbox_unavailable":
            payload["hint"] = ("本机 Chromium 沙箱不可用；为保护数据，已拒绝以无沙箱方式运行浏览器。")
        self._quark_qr_write_json(status, payload)

    def _quark_qr_job_from_body(self):
        body = self._read_json_body()
        if not isinstance(body, dict):
            return ""
        job = body.get("job")
        return job if isinstance(job, str) and len(job) <= 64 else ""

    def _handle_quark_qr_start_post(self) -> None:
        session = self._require_admin()
        if not session:
            return
        manager = self._quark_qr_manager()
        if manager is None:
            self._quark_qr_write_json(503, {"ok": False, "code": "unavailable"})
            return
        try:
            result = manager.start(self._quark_qr_session_key())
        except Exception as exc:
            self._quark_qr_error(exc)
            return
        self._quark_qr_write_json(200, result)

    def _handle_quark_qr_status_post(self) -> None:
        session = self._require_admin()
        if not session:
            return
        manager = self._quark_qr_manager()
        if manager is None:
            self._quark_qr_write_json(503, {"ok": False, "code": "unavailable"})
            return
        job_id = self._quark_qr_job_from_body()
        try:
            result = manager.status(self._quark_qr_session_key(), job_id)
        except Exception as exc:
            self._quark_qr_error(exc)
            return
        self._quark_qr_write_json(200, result)

    def _handle_quark_qr_cancel_post(self) -> None:
        session = self._require_admin()
        if not session:
            return
        manager = self._quark_qr_manager()
        if manager is None:
            self._quark_qr_write_json(503, {"ok": False, "code": "unavailable"})
            return
        job_id = self._quark_qr_job_from_body()
        try:
            result = manager.cancel(self._quark_qr_session_key(), job_id)
        except Exception as exc:
            self._quark_qr_error(exc)
            return
        self._quark_qr_write_json(200, result)

    # ---- one-time ticket so the HOST-side QR helper can deliver a cookie ----
    def _quark_new_ticket(self) -> str:
        return self.quark_state.new_ticket(600)

    def _handle_quark_login_ticket_post(self) -> None:
        if not self._require_admin():
            return
        token = self._quark_new_ticket()
        host = self.headers.get("Host") or "127.0.0.1:8362"
        self._write_json(200, {"ok": True, "ticket": token, "expiresIn": 600,
                               "host": host})

    def _handle_quark_login_ticket_get(self) -> None:
        """Helper polls this with the ticket (no admin session needed: the ticket
        itself is the capability, single-use and short-lived)."""
        parsed = urllib.parse.urlsplit(self.path)
        qs = urllib.parse.parse_qs(parsed.query)
        token = (qs.get("ticket") or [""])[0]
        entry = self.quark_state.get_ticket(token)
        if not entry:
            self._write_json(404, {"ok": False, "message": "ticket 无效或已过期"})
            return
        self._write_json(200, {"ok": True, "state": entry["state"],
                               "hasCookie": bool(entry.get("cookie"))})

    def _handle_quark_login_cookie_post(self) -> None:
        if quark_drive is None:
            self._write_json(503, {"ok": False, "message": "quark_drive 模块未加载"})
            return
        body = self._read_json_body()
        if not isinstance(body, dict):
            self._write_json(400, {"ok": False, "message": "JSON body required"})
            return
        token = str(body.get("ticket") or "")
        cookie = str(body.get("cookie") or "").strip()
        entry = self.quark_state.get_ticket(token)
        if not entry:
            self._write_json(404, {"ok": False, "message": "ticket 无效或已过期"})
            return
        if str(entry.get("state") or "") == "done":
            # Tickets are single-use: a second redemption must not overwrite the
            # cookie the first successful scan delivered.
            self._write_json(409, {"ok": False, "message": "ticket 已被使用"})
            return
        ok, why = quark_drive.cookie_has_login(cookie)
        if not ok:
            self._write_json(400, {"ok": False, "message": why})
            return
        with quark_config_transaction(self.data_root) as cfg:
            cfg["cookie"] = cookie
            cfg["enabled"] = True
            cfg["needsRelogin"] = False
            cfg["connectionVerifiedAt"] = ""
            saved = dict(cfg)
        if not self.quark_state.set_ticket(token, state="done", cookie=cookie):
            self._write_json(404, {"ok": False, "message": "ticket 无效或已过期"})
            return
        self._write_json(200, {"ok": True,
                               "config": self._quark_public_config(saved)})

    def _handle_database_backups_config_get(self) -> None:
        if not self._require_admin():
            return
        if self.backup_manager is None:
            self._write_json(503, {"ok": False, "message": "Backup manager unavailable"})
            return
        cfg = self.backup_manager.get_config()
        self._write_json(200, {"ok": True, "config": cfg})

    def _handle_database_backups_config_post(self) -> None:
        if not self._require_admin():
            return
        if self.backup_manager is None:
            self._write_json(503, {"ok": False, "message": "Backup manager unavailable"})
            return
        body = self._read_json_body()
        if not isinstance(body, dict):
            self._write_json(400, {"ok": False, "message": "JSON body required"})
            return
        result = self.backup_manager.update_config(body)
        self._write_json(200 if result.get("ok") else 400, result)

    def _run_backup_with_auto_upload(self, trigger: str = "manual") -> Dict[str, Any]:
        result = self.backup_manager.run_backup(trigger)
        self._maybe_auto_upload_backup(result)
        return result

    def _handle_database_backups_run_post(self) -> None:
        if not self._require_admin():
            return
        if self.backup_manager is None:
            self._write_json(503, {"ok": False, "message": "Backup manager unavailable"})
            return
        result = self._run_backup_with_auto_upload("manual")
        self._write_json(200 if result.get("ok") else 500, result)

    def _handle_database_backups_list_get(self) -> None:
        if not self._require_admin():
            return
        if self.backup_manager is None:
            self._write_json(503, {"ok": False, "message": "Backup manager unavailable"})
            return
        result = self.backup_manager.list_backups()
        self._write_json(200 if result.get("ok") else 400, result)

    def _handle_database_backups_download_get(self) -> None:
        if not self._require_admin():
            return
        if self.backup_manager is None:
            self._write_json(503, {"ok": False, "message": "Backup manager unavailable"})
            return
        parsed = urllib.parse.urlsplit(self.path)
        qs = urllib.parse.parse_qs(parsed.query)
        name = (qs.get("name") or [None])[0]
        if not name:
            self._write_json(400, {"ok": False, "message": "name parameter required"})
            return
        directory = self.backup_manager.backup_directory_status()
        if not directory.get("ok"):
            self._write_json(400, {"ok": False, "message": str(directory.get("message") or "备份目录不可用")})
            return
        fp = self.backup_manager.backup_file_path(name)
        if fp is None:
            self._write_json(404, {"ok": False, "message": "Backup file not found"})
            return
        try:
            data = fp.read_bytes()
            self.send_response(200)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Disposition", f'attachment; filename="{name}"')
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            self.wfile.write(data)
        except Exception as exc:
            self._write_json(500, {"ok": False, "message": str(exc)})

    def _handle_database_backups_delete_post(self) -> None:
        if not self._require_admin():
            return
        if self.backup_manager is None:
            self._write_json(503, {"ok": False, "message": "Backup manager unavailable"})
            return
        body = self._read_json_body()
        if not isinstance(body, dict):
            self._write_json(400, {"ok": False, "message": "JSON body required"})
            return
        name = str(body.get("name") or "").strip()
        if not name:
            self._write_json(400, {"ok": False, "message": "name required"})
            return
        result = self.backup_manager.delete_backup(name)
        self._write_json(200 if result.get("ok") else 404, result)

    def _handle_database_backups_folders_get(self) -> None:
        if not self._require_admin():
            return
        if self.backup_manager is None:
            self._write_json(503, {"ok": False, "message": "Backup manager unavailable"})
            return
        parsed = urllib.parse.urlsplit(self.path)
        qs = urllib.parse.parse_qs(parsed.query)
        path_param = (qs.get("path") or [""])[0]
        result = self.backup_manager.list_folders(path_param)
        self._write_json(200 if result.get("ok") else 400, result)

    def _handle_database_backups_folders_post(self) -> None:
        if not self._require_admin():
            return
        if self.backup_manager is None:
            self._write_json(503, {"ok": False, "message": "Backup manager unavailable"})
            return
        body = self._read_json_body()
        if not isinstance(body, dict):
            self._write_json(400, {"ok": False, "message": "JSON body required"})
            return
        path_param = str(body.get("path") or "").strip()
        result = self.backup_manager.create_folder(path_param)
        self._write_json(200 if result.get("ok") else 400, result)

    def _handle_database_backups_pick_folder_post(self) -> None:
        if not self._require_admin():
            return
        if self.backup_manager is None:
            self._write_json(503, {"ok": False, "message": "Backup manager unavailable"})
            return
        result = self.backup_manager.pick_folder()
        if result.get("cancelled"):
            self._write_json(200, result)
        else:
            self._write_json(200 if result.get("ok") else 503, result)

    def _handle_admin_permissions_get(self) -> None:
        if not self._require_admin():
            return
        perms = self.mini_auth_store.get_permissions() if self.mini_auth_store else {}
        self._write_json(200, {"ok": True, "permissions": perms})

    def _handle_admin_permissions_post(self) -> None:
        if not self._require_admin():
            return
        body = self._read_json_body()
        if not isinstance(body, dict):
            raise StorageError("JSON root must be an object")
        if self.mini_auth_store is None:
            self._write_json(503, {"ok": False, "message": "Auth store unavailable"})
            return
        unknown = [k for k in body if k not in DEFAULT_PERMISSIONS]
        if unknown:
            self._write_json(400, {"ok": False, "message": f"Unknown permission keys: {', '.join(unknown)}"})
            return
        perms = self.mini_auth_store.update_permissions(body)
        self._write_json(200, {"ok": True, "permissions": perms})

    def _load_business_remote_state(self) -> Optional[Dict[str, Any]]:
        source = self._resolve_active_source()
        if not source:
            self._write_json(503, {"ok": False, "message": "Storage backend not ready"})
            return None
        with STATE_WRITE_LOCK:
            manifest_index = self._load_manifest_and_index(source)
        if not manifest_index.get("ok"):
            status = int(manifest_index.get("status") or 502)
            self._write_json(status if 400 <= status < 600 else 502, {"ok": False, "message": manifest_index.get("message") or "Failed to load remote state"})
            return None
        return {"source": source, "manifest": manifest_index.get("manifest") or {}, "index": manifest_index.get("index") or create_empty_remote_index()}

    def _visible_scope(
        self,
        session: Dict[str, Any],
        index: object,
        box_details: object = None,
    ) -> Tuple[Optional[set], Optional[set]]:
        """(visible folder ids, visible box ids) for ``session``; (None, None) for an admin.

        Single source of truth for every read endpoint, applying exactly the
        rules ``_handle_bootstrap_get`` already uses: privacy is sticky down the
        ancestor chain, so a child whose own flag says public stays private while
        any ancestor is somebody else's private folder.

        ``box_details`` is a ``{"boxId": {"summary": ..., "box": ...}}`` map (the
        ``boxMap`` of ``_load_remote_box_bundle``), because a box's own
        visibility/owner lives in its shard, not in the index.
        """
        username = str(session.get("username") or "").strip()
        if str(session.get("role") or "").strip() == "admin":
            return None, None
        index_payload = index if isinstance(index, dict) else {}
        raw_folders = index_payload.get("folders")
        folder_by_id = dict(raw_folders) if isinstance(raw_folders, dict) else {}
        visible_fids = set()
        for fid, folder in normalize_folder_map(raw_folders).items():
            eff, eff_owner = self._vis_effective(
                {"id": fid, "parentId": folder.get("parentId"),
                 "visibility": folder.get("visibility"),
                 "ownerUsername": folder.get("ownerUsername")},
                folder_by_id, "folder")
            if eff == "public" or (eff == "private" and eff_owner == username):
                visible_fids.add(fid)
        visible_bids = set()
        details = box_details if isinstance(box_details, dict) else {}
        for raw_bid, detail in details.items():
            bid = str(raw_bid or "").strip()
            if not bid or not isinstance(detail, dict):
                continue
            summary = detail.get("summary") if isinstance(detail.get("summary"), dict) else {}
            box_payload = detail.get("box") if isinstance(detail.get("box"), dict) else {}
            bfid = str(summary.get("folderId") or box_payload.get("folderId") or "default").strip() or "default"
            eff, eff_owner = self._vis_effective(
                {"folderId": bfid, "visibility": summary.get("visibility"),
                 "ownerUsername": summary.get("ownerUsername")},
                folder_by_id, "box")
            if eff == "private" and eff_owner == username:
                visible_bids.add(bid)
            elif eff == "public" and bfid in visible_fids:
                visible_bids.add(bid)
        return visible_fids, visible_bids

    def _handle_state_version_get(self) -> None:
        """Cheap manifest heartbeat used by the mobile poll and write preflight.

        The mobile client asks for this endpoint on every poll; returning 404 made
        it mark the whole session offline, which then blocked every write (this is
        why drag-to-sort stopped working after the first poll).
        """
        session = self._require_mini_auth()
        if not session:
            return
        remote = self._load_business_remote_state()
        if not remote:
            return
        manifest = remote.get("manifest") if isinstance(remote.get("manifest"), dict) else {}
        index = remote.get("index") if isinstance(remote.get("index"), dict) else {}
        operation = self._query_params().get("operationId", [""])[0]
        receipt = {}
        if operation:
            with STATE_WRITE_LOCK:
                cached = remote["source"].write_receipts.get(self._receipt_key(operation))
                receipt = {"receipt": cached[1] if cached else None}
        self._write_json(
            200,
            {
                "ok": True,
                "capabilities": {"accountScope": False, "sampleReceipts": True},
                **receipt,
                "revision": int(manifest.get("revision") or 0),
                "indexRevision": int(manifest.get("indexRevision") or index.get("revision") or 0),
                "indexHash": str(manifest.get("indexHash") or ""),
                "remoteUpdatedAt": str(manifest.get("updatedAt") or index.get("updatedAt") or ""),
            },
        )

    def _handle_bootstrap_get(self) -> None:
        session = self._require_mini_auth()
        if not session:
            return
        with STATE_WRITE_LOCK:
            remote = self._load_business_remote_state()
            if not remote:
                return
            box_bundle = self._load_remote_box_bundle(remote["source"], remote["index"])
        if not box_bundle.get("ok"):
            status = int(box_bundle.get("status") or 502)
            self._write_json(status if 400 <= status < 600 else 502, {"ok": False, "message": box_bundle.get("message") or "Failed to load boxes"})
            return
        folders = build_folder_summaries(remote["index"].get("folders"), box_bundle["boxes"])
        boxes_full = {}
        all_vial_updated = {}
        for box_id, detail in box_bundle.get("boxMap", {}).items():
            box_payload = detail.get("box") if isinstance(detail.get("box"), dict) else {}
            summary = detail.get("summary") if isinstance(detail.get("summary"), dict) else {}
            boxes_full[box_id] = build_box_detail_dict(box_id, summary, box_payload)
        username = str(session.get("username") or "").strip()
        is_admin = str(session.get("role") or "").strip() == "admin"
        if not is_admin:
            # A folder is readable only when its WHOLE ancestor chain is public or
            # owned by the caller; a child whose own flag says public but whose
            # parent is somebody else's private folder must not leak.
            raw_folders = remote["index"].get("folders")
            folder_by_id = dict(raw_folders) if isinstance(raw_folders, dict) else {}
            visible_fids = set()
            for f in folders:
                fid = str(f.get("id") or "")
                eff, eff_owner = self._vis_effective(
                    {"id": fid, "parentId": f.get("parentId"),
                     "visibility": f.get("visibility"), "ownerUsername": f.get("ownerUsername")},
                    folder_by_id, "folder")
                if eff == "public" or (eff == "private" and eff_owner == username):
                    visible_fids.add(fid)
            for f in folders:
                fid = str(f.get("id") or "")
                if fid not in visible_fids:
                    f["_noAccess"] = True
                    f["_placeholder"] = True
                    f["name"] = "\u79c1\u4eba\u6587\u4ef6\u5939"
                    f["nameZh"] = "\u79c1\u4eba\u6587\u4ef6\u5939"
                    f["nameEn"] = "Private Folder"
                    f["totalBoxes"] = 0
                    f["totalCapacity"] = 0
                    f["totalSamples"] = 0
            for bid in list(boxes_full.keys()):
                b = boxes_full[bid]
                bfid = str(b.get("folderId") or "")
                eff, eff_owner = self._vis_effective(
                    {"folderId": bfid, "visibility": b.get("visibility"),
                     "ownerUsername": b.get("ownerUsername")},
                    folder_by_id, "box")
                vis = eff
                owner = eff_owner
                if vis == "private" and owner != username:
                    b["_noAccess"] = True
                    b["_placeholder"] = True
                    b["name"] = "\u79c1\u4eba\u5bb9\u5668"
                    b["rows"] = 0
                    b["cols"] = 0
                    b["vials"] = {}
                elif vis == "public" and bfid not in visible_fids:
                    del boxes_full[bid]
        visible_preference_box_ids = {
            str(bid)
            for bid, box in boxes_full.items()
            if isinstance(box, dict) and not box.get("_noAccess") and not box.get("_placeholder")
        }
        # Older full saves copied every timestamp into every shard. A later
        # untouched shard must not replace the timestamp of a committed cell.
        for bid in visible_preference_box_ids:
            times = box_bundle["boxMap"][bid].get("vialUpdatedAt") or {}
            for key, value in times.items():
                if key.startswith(bid + "::"):
                    all_vial_updated[key] = value
                elif re.fullmatch(r"[0-9]+-[0-9]+", key):
                    all_vial_updated.setdefault(bid + "::" + key, value)
        preferences = (
            self.user_preference_store.snapshot_for_user(username, visible_preference_box_ids)
            if self.user_preference_store is not None
            else {"recentBoxIds": []}
        )
        meta = normalize_box_meta_map(remote["index"].get("boxMeta"))
        self._write_json(
            200,
            {
                "ok": True,
                "user": {"username": username, "displayName": session.get("displayName"), "permissions": session.get("permissions", {}), "role": session.get("role")},
                "folders": folders,
                "boxesFull": boxes_full,
                "capabilities": {"accountScope": False, "sampleReceipts": True},
                "boxMeta": {bid: {"boxRev": meta[bid]["boxRev"], "contentHash": meta[bid]["contentHash"]}
                            for bid in visible_preference_box_ids if bid in meta},
                "vialUpdatedAt": all_vial_updated,
                "manifestRevision": int(remote["manifest"].get("revision") or 0),
                "indexRevision": int(remote["manifest"].get("indexRevision") or remote["index"].get("revision") or 0),
                "remoteUpdatedAt": str(remote["manifest"].get("updatedAt") or remote["index"].get("updatedAt") or ""),
                "indexHash": str(remote["manifest"].get("indexHash") or ""),
                "announcements": remote["index"].get("announcements") or [],
                "preferences": preferences,
            },
        )

    def _handle_folders_get(self) -> None:
        session = self._require_mini_auth()
        if not session:
            return
        remote = self._load_business_remote_state()
        if not remote:
            return
        box_bundle = self._load_remote_box_bundle(remote["source"], remote["index"])
        if not box_bundle.get("ok"):
            status = int(box_bundle.get("status") or 502)
            self._write_json(status if 400 <= status < 600 else 502, {"ok": False, "message": box_bundle.get("message") or "Failed to load boxes"})
            return
        folders = build_folder_summaries(remote["index"].get("folders"), box_bundle["boxes"])
        visible_fids, _visible_bids = self._visible_scope(session, remote["index"], box_bundle.get("boxMap"))
        if visible_fids is not None:
            # An invisible folder stays in the answer as a placeholder so the
            # tree and its parent chain do not break, but it keeps no name,
            # owner, stats or location metadata.
            for f in folders:
                if str(f.get("id") or "") in visible_fids:
                    continue
                kept = {
                    "id": f.get("id"),
                    "parentId": f.get("parentId"),
                    "sortOrder": f.get("sortOrder"),
                    "name": "私人文件夹",
                    "nameZh": "私人文件夹",
                    "nameEn": "Private Folder",
                    "totalBoxes": 0,
                    "totalCapacity": 0,
                    "totalSamples": 0,
                    "visibility": "private",
                    "ownerUsername": "",
                    "_noAccess": True,
                    "_placeholder": True,
                }
                f.clear()
                f.update(kept)
        self._write_json(200, {"ok": True, "folders": folders})

    def _handle_boxes_get(self) -> None:
        session = self._require_mini_auth()
        if not session:
            return
        remote = self._load_business_remote_state()
        if not remote:
            return
        folder_id = str(self._query_params().get("folderId", ["all"])[0] or "all").strip() or "all"
        box_bundle = self._load_remote_box_bundle(remote["source"], remote["index"])
        if not box_bundle.get("ok"):
            status = int(box_bundle.get("status") or 502)
            self._write_json(status if 400 <= status < 600 else 502, {"ok": False, "message": box_bundle.get("message") or "Failed to load boxes"})
            return
        rows = list(box_bundle["boxes"])
        if folder_id != "all":
            rows = [row for row in rows if str(row.get("folderId") or "") == folder_id]
        _visible_fids, visible_bids = self._visible_scope(session, remote["index"], box_bundle.get("boxMap"))
        if visible_bids is not None:
            # A box is a leaf: drop the invisible ones outright instead of
            # serving a placeholder, so sampleCount/boxRev/contentHash and
            # friends never leave the server.
            rows = [row for row in rows if str(row.get("id") or "") in visible_bids]
        self._write_json(200, {"ok": True, "boxes": rows})

    def _handle_box_get(self, box_id: str) -> None:
        session = self._require_mini_auth()
        if not session:
            return
        target_id = str(box_id or "").strip()
        if not target_id:
            self._write_json(400, {"ok": False, "message": "Missing boxId"})
            return
        with STATE_WRITE_LOCK:
            remote = self._load_business_remote_state()
            if not remote:
                return
            meta = normalize_box_meta_map(remote["index"].get("boxMeta")).get(target_id)
            if not meta:
                self._write_json(404, {"ok": False, "message": "Box not found"})
                return
            box_bundle = self._load_remote_box_bundle(remote["source"], remote["index"], target_box_id=target_id)
        if not box_bundle.get("ok"):
            status = int(box_bundle.get("status") or 502)
            self._write_json(status if 400 <= status < 600 else 502, {"ok": False, "message": box_bundle.get("message") or "Failed to load box"})
            return
        # Authorise before building the answer, with the very same 404 body a
        # missing box gets: a 403 would confirm that the box exists.
        _visible_fids, visible_bids = self._visible_scope(session, remote["index"], box_bundle.get("boxMap"))
        if visible_bids is not None and target_id not in visible_bids:
            self._write_json(404, {"ok": False, "message": "Box not found"})
            return
        detail = box_bundle["boxMap"].get(target_id) or {}
        box_payload = detail.get("box") if isinstance(detail.get("box"), dict) else {}
        summary = detail.get("summary") if isinstance(detail.get("summary"), dict) else summarize_box_payload(target_id, box_payload, meta)
        folders = normalize_folder_map(remote["index"].get("folders"))
        folder = folders.get(str(summary.get("folderId") or "default"), folders.get("default", {"id": "default", "name": "默认位置"}))
        self._write_json(
            200,
            {
                "ok": True,
                "box": build_box_detail_dict(target_id, summary, box_payload),
                "folder": folder,
                "summary": summary,
                "boxMeta": detail.get("meta") or meta,
                "boxVialUpdatedAt": detail.get("vialUpdatedAt") if isinstance(detail.get("vialUpdatedAt"), dict) else {},
                "manifest": remote["manifest"],
            },
        )

    def _handle_search_get(self) -> None:
        session = self._require_mini_auth()
        if not session:
            return
        remote = self._load_business_remote_state()
        if not remote:
            return
        keyword = str(self._query_params().get("q", [""])[0] or "").strip().lower()
        if not keyword:
            self._write_json(200, {"ok": True, "items": []})
            return
        box_bundle = self._load_remote_box_bundle(remote["source"], remote["index"])
        if not box_bundle.get("ok"):
            status = int(box_bundle.get("status") or 502)
            self._write_json(status if 400 <= status < 600 else 502, {"ok": False, "message": box_bundle.get("message") or "Failed to load boxes"})
            return
        folders = normalize_folder_map(remote["index"].get("folders"))
        items: List[Dict[str, Any]] = []
        visible_fids, visible_bids = self._visible_scope(session, remote["index"], box_bundle.get("boxMap"))
        for box_id, detail in (box_bundle.get("boxMap") or {}).items():
            if visible_bids is not None and str(box_id) not in visible_bids:
                continue
            box_payload = detail.get("box") if isinstance(detail.get("box"), dict) else {}
            summary = detail.get("summary") if isinstance(detail.get("summary"), dict) else {}
            if visible_fids is not None and str(summary.get("folderId") or "default") not in visible_fids:
                # public box under a private ancestor chain
                continue
            folder = folders.get(str(summary.get("folderId") or "default"), {})
            folder_name = get_display_name(folder, "zh", folder.get("name") if isinstance(folder, dict) else "")
            box_name = get_display_name(summary, "zh", box_id)
            vials = box_payload.get("vials") if isinstance(box_payload.get("vials"), dict) else {}
            for pos, vial in vials.items():
                record = normalize_vial_record(vial)
                text = " ".join(
                    [
                        record.get("type", ""),
                        record.get("name", ""),
                        record.get("p", ""),
                        record.get("date", ""),
                        record.get("sequence", ""),
                        record.get("concentration", ""),
                        record.get("plasmidName", ""),
                        record.get("strainName", ""),
                        record.get("remark", ""),
                        record.get("antibodyManufacturer", ""),
                        record.get("antibodyCatalogNumber", ""),
                        record.get("antibodySpecies", ""),
                        folder_name,
                        box_name,
                        str(pos),
                    ]
                ).lower()
                if not record.get("name") or keyword not in text:
                    continue
                items.append(
                    {
                        "boxId": box_id,
                        "boxName": box_name,
                        "folderId": str(summary.get("folderId") or "default"),
                        "folderName": folder_name,
                        "pos": str(pos),
                        "name": record.get("name"),
                        "type": record.get("type"),
                        "hasAttachments": bool(normalize_attachment_list(record.get("attachments"))),
                    }
                )
        self._write_json(200, {"ok": True, "items": items[:200]})

    def _execute_simple_record_commit(self, body: Dict[str, Any]) -> Tuple[int, Dict[str, Any]]:
        source = self._resolve_active_source()
        if not source:
            return 401, {"ok": False, "message": "Storage backend not ready"}

        box_id = str(body.get("boxId") or "").strip()
        pos = str(body.get("pos") or "").strip()
        if not box_id or not pos:
            return 400, {"ok": False, "message": "Missing boxId or pos"}
        try:
            expected_box_rev = max(0, int(body.get("expectedBoxRev") or 0))
        except (TypeError, ValueError):
            return 400, {"ok": False, "message": "expectedBoxRev must be an integer"}
        expected_content_hash = str(body.get("expectedContentHash") or "").strip()
        include_full_box = bool(body.get("includeFullBox", True))
        fallback_box = body.get("boxFallback") if isinstance(body.get("boxFallback"), dict) else {}
        fallback_vial = body.get("boxVialUpdatedAt") if isinstance(body.get("boxVialUpdatedAt"), dict) else {}
        incoming_record = normalize_vial_record(body.get("record") if isinstance(body.get("record"), dict) else body.get("finalRecord"))

        lock = self.box_commit_lock or BoxCommitLock()
        with STATE_WRITE_LOCK, lock.acquire(box_id):
            manifest_index = self._load_manifest_and_index(source)
            if not manifest_index.get("ok"):
                status = int(manifest_index.get("status") or 502)
                return status if 400 <= status < 600 else 502, {"ok": False, "message": manifest_index.get("message") or "Failed to load remote state"}

            manifest = manifest_index.get("manifest") or {}
            index = manifest_index.get("index") or create_empty_remote_index()
            base_revision = max(0, int(manifest.get("revision") or 0))
            manifest_revision_check = self._verify_remote_manifest_revision(source, base_revision)
            if not manifest_revision_check.get("ok"):
                status = int(manifest_revision_check.get("status") or 502)
                if manifest_revision_check.get("conflict"):
                    return 409, {
                        "ok": False,
                        "reason": "revision_mismatch",
                        "message": manifest_revision_check.get("message") or "Remote manifest revision changed",
                        "remote": {"manifestRevision": int(manifest_revision_check.get("remoteRevision") or 0)},
                    }
                return status if 400 <= status < 600 else 502, {
                    "ok": False,
                    "reason": "verify_manifest_failed",
                    "message": manifest_revision_check.get("message") or "Cannot verify remote manifest revision",
                }

            box_meta = normalize_box_meta_map(index.get("boxMeta")).get(box_id, {})
            remote_box_rev = max(0, int(box_meta.get("boxRev") or 0))
            remote_content_hash = str(box_meta.get("contentHash") or "").strip()
            if expected_box_rev != remote_box_rev or expected_content_hash != remote_content_hash:
                return 409, {
                    "ok": False,
                    "reason": "revision_mismatch",
                    "message": "Remote box revision/contentHash mismatch",
                    "remote": {
                        "boxRev": remote_box_rev,
                        "contentHash": remote_content_hash,
                        "file": str(box_meta.get("file") or build_box_shard_file_name(box_id)),
                    },
                }

            box_file = normalize_storage_path(box_meta.get("file") or build_box_shard_file_name(box_id)) or build_box_shard_file_name(box_id)
            box_state = self._load_box_shard(source, box_file, fallback_box=fallback_box, fallback_vial_updated=fallback_vial)
            if not box_state.get("ok"):
                status = int(box_state.get("status") or 502)
                return status if 400 <= status < 600 else 502, {"ok": False, "message": box_state.get("message") or "Failed to load box shard"}

            box_payload = box_state.get("box") if isinstance(box_state.get("box"), dict) else {}
            if not isinstance(box_payload.get("vials"), dict):
                box_payload["vials"] = {}
            vial_updated_at = {str(k): str(v) for k, v in (box_state.get("vialUpdatedAt") or {}).items() if str(k).strip()}

            if has_record_content(incoming_record):
                box_payload["vials"][pos] = incoming_record
                vial_updated_at[pos] = utc_now_iso()
            else:
                box_payload["vials"].pop(pos, None)
                vial_updated_at.pop(pos, None)

            next_box_rev = remote_box_rev + 1
            now_iso = utc_now_iso()
            next_content_hash = compute_box_content_hash(box_id, box_payload, vial_updated_at)
            next_revision = max(base_revision, int(index.get("revision") or 0)) + 1

            old_manifest = json.loads(json.dumps(manifest))
            old_index = json.loads(json.dumps(index))
            old_box_shard = box_state.get("oldShard")
            old_index_file = normalize_storage_path(old_manifest.get("boxesIndexFile") or BOXES_INDEX_FILE) or BOXES_INDEX_FILE
            rollback_restore_uploads: List[Dict[str, str]] = [
                build_restore_upload_entry(MANIFEST_FILE, old_manifest),
                build_restore_upload_entry(old_index_file, old_index),
            ]
            rollback_delete_paths: List[str] = []
            if isinstance(old_box_shard, dict):
                rollback_restore_uploads.append(build_restore_upload_entry(box_file, old_box_shard))
            else:
                rollback_delete_paths.append(box_file)

            next_index = json.loads(json.dumps(index))
            next_index["schema"] = SHARD_SCHEMA
            next_index["revision"] = next_revision
            next_index["updatedAt"] = now_iso
            box_meta_map = normalize_box_meta_map(next_index.get("boxMeta"))
            box_meta_map[box_id] = {
                "boxRev": next_box_rev,
                "contentHash": next_content_hash,
                "updatedAt": now_iso,
                "file": box_file,
            }
            next_index["boxMeta"] = box_meta_map
            next_index["deletedBoxes"] = normalize_deleted_boxes_map(next_index.get("deletedBoxes"))
            if box_id in next_index["deletedBoxes"]:
                del next_index["deletedBoxes"][box_id]

            next_manifest = json.loads(json.dumps(manifest))
            next_manifest["schema"] = SHARD_SCHEMA
            next_manifest["revision"] = next_revision
            next_manifest["indexRevision"] = next_revision
            next_manifest["updatedAt"] = now_iso
            next_manifest["boxesIndexFile"] = normalize_storage_path(next_manifest.get("boxesIndexFile") or BOXES_INDEX_FILE) or BOXES_INDEX_FILE
            next_manifest["indexHash"] = build_index_hash(next_index)
            next_box_shard = {
                "schema": SHARD_SCHEMA,
                "boxId": box_id,
                "boxRev": next_box_rev,
                "contentHash": next_content_hash,
                "updatedAt": now_iso,
                "box": box_payload,
                "vialUpdatedAt": vial_updated_at,
            }

            uploaded_box = False
            uploaded_index = False
            failed_status = 502
            failed_reason = "transaction_failed"
            failed_message = ""
            try:
                put_box = self._write_json_to_source(source, box_file, next_box_shard)
                if not put_box.get("ok"):
                    failed_status = int(put_box.get("status") or 502)
                    failed_reason = "upload_box_failed"
                    failed_message = str(put_box.get("message") or "Upload box shard failed")
                    raise StorageError(failed_message)
                uploaded_box = True

                verify_before_index = self._verify_remote_manifest_revision(source, base_revision)
                if not verify_before_index.get("ok"):
                    failed_status = int(verify_before_index.get("status") or 409)
                    failed_reason = "revision_mismatch" if verify_before_index.get("conflict") else "verify_manifest_failed"
                    failed_message = str(verify_before_index.get("message") or "Remote manifest revision changed before index upload")
                    raise StorageError(failed_message)

                put_index = self._write_json_to_source(source, next_manifest["boxesIndexFile"], next_index)
                if not put_index.get("ok"):
                    failed_status = int(put_index.get("status") or 502)
                    failed_reason = "upload_index_failed"
                    failed_message = str(put_index.get("message") or "Upload boxes_index failed")
                    raise StorageError(failed_message)
                uploaded_index = True

                verify_before_manifest = self._verify_remote_manifest_revision(source, base_revision)
                if not verify_before_manifest.get("ok"):
                    failed_status = int(verify_before_manifest.get("status") or 409)
                    failed_reason = "revision_mismatch" if verify_before_manifest.get("conflict") else "verify_manifest_failed"
                    failed_message = str(verify_before_manifest.get("message") or "Remote manifest revision changed before manifest upload")
                    raise StorageError(failed_message)

                put_manifest = self._write_json_to_source(source, MANIFEST_FILE, next_manifest)
                if not put_manifest.get("ok"):
                    failed_status = int(put_manifest.get("status") or 502)
                    failed_reason = "upload_manifest_failed"
                    failed_message = str(put_manifest.get("message") or "Upload manifest failed")
                    raise StorageError(failed_message)
            except Exception as exc:
                restore_failed_paths: List[str] = []
                if uploaded_box:
                    if isinstance(old_box_shard, dict):
                        rollback_box = self._write_json_to_source(source, box_file, old_box_shard)
                        if not rollback_box.get("ok"):
                            restore_failed_paths.append(box_file)
                    else:
                        rollback_box_delete = self._delete_from_source(source, box_file)
                        if not rollback_box_delete.get("ok"):
                            restore_failed_paths.append(box_file)
                if uploaded_index:
                    rollback_index = self._write_json_to_source(source, next_manifest["boxesIndexFile"], old_index)
                    if not rollback_index.get("ok"):
                        restore_failed_paths.append(next_manifest["boxesIndexFile"])
                rollback_manifest = self._write_json_to_source(source, MANIFEST_FILE, old_manifest)
                if not rollback_manifest.get("ok"):
                    restore_failed_paths.append(MANIFEST_FILE)
                if restore_failed_paths:
                    repair_task = None
                    if self.repair_task_store is not None:
                        residual_paths = sorted(set(restore_failed_paths + rollback_delete_paths))
                        repair_task = self.repair_task_store.create_task(
                            {
                                "boxId": box_id,
                                "pos": pos,
                                "phase": "restore_incomplete",
                                "error": str(exc),
                                "residualPaths": residual_paths,
                                "repairPlan": {
                                    "restoreUploads": rollback_restore_uploads,
                                    "deletePaths": rollback_delete_paths,
                                },
                            }
                        )
                    return 502, {
                        "ok": False,
                        "reason": "restore_incomplete",
                        "message": f"Commit failed and rollback incomplete: {exc}",
                        "rollback": "restore_incomplete",
                        "repairTask": repair_task,
                    }
                return failed_status if 400 <= failed_status < 600 else 502, {
                    "ok": False,
                    "reason": failed_reason if failed_reason else "transaction_failed_rolled_back",
                    "message": failed_message or f"Commit failed and rolled back: {exc}",
                    "rollback": "complete",
                    "status": failed_status,
                    "authFailed": is_auth_failed_status(failed_status),
                }

            box_data_size = len(stable_json_text(box_payload).encode("utf-8"))
            response_mode = "full_box" if include_full_box and box_data_size <= FULL_BOX_RESPONSE_THRESHOLD_BYTES else "summary_ref"
            if response_mode == "full_box":
                authoritative: Dict[str, Any] = {
                    "mode": "full_box",
                    "boxData": box_payload,
                    "boxVialUpdatedAt": vial_updated_at,
                }
            else:
                authoritative = {
                    "mode": "summary_ref",
                    "refreshedBoxShardRef": {
                        "file": box_file,
                        "boxRev": next_box_rev,
                        "contentHash": next_content_hash,
                        "updatedAt": now_iso,
                    },
                    "boxSummary": {
                        "boxId": box_id,
                        "boxRev": next_box_rev,
                        "contentHash": next_content_hash,
                        "updatedAt": now_iso,
                    },
                    "cellRecord": box_payload.get("vials", {}).get(pos),
                }
            return 200, {
                "ok": True,
                "boxId": box_id,
                "pos": pos,
                "manifestRevision": next_revision,
                "indexRevision": next_revision,
                "indexHash": next_manifest["indexHash"],
                "boxMeta": {
                    "boxRev": next_box_rev,
                    "contentHash": next_content_hash,
                    "updatedAt": now_iso,
                    "file": box_file,
                },
                "authoritative": authoritative,
                "repairTask": None,
            }

    def _handle_cell_commit_post(self, clear_mode: bool = False) -> None:
        session = self._require_mini_auth()
        if not session:
            return
        body = self._read_json_body()
        if not isinstance(body, dict):
            raise StorageError("JSON root must be an object")
        if self._is_sample_write(body):
            self._save_sample_edits(session, body, "take" if clear_mode else "store")
            return
        if clear_mode:
            body["record"] = {}
        status, payload = self._execute_simple_record_commit(body)
        self._write_json(status, payload)
    # --- folder/box visibility split: shared guard -----------------------
    @staticmethod
    def _vis_parent_chain(folder_id: object, folder_map: object) -> List[Dict[str, Any]]:
        """Ancestors of ``folder_id``, nearest parent first (cycle safe)."""
        chain: List[Dict[str, Any]] = []
        if not isinstance(folder_map, dict):
            return chain
        seen = set()
        cur = str(folder_id or "").strip()
        while cur and cur not in seen:
            seen.add(cur)
            row = folder_map.get(cur)
            if not isinstance(row, dict):
                break
            chain.append(row)
            cur = str(row.get("parentId") or "").strip()
        return chain

    def _vis_item_chain(self, item: object, folder_map: object, kind: str) -> List[Dict[str, Any]]:
        """Ancestors of a folder or box record, nearest parent first.

        ``kind`` decides which field is the parent link; a box payload that also
        carries a ``folderId`` must never make a folder be read as a box.
        """
        if not isinstance(item, dict):
            return []
        parent_key = _VIS_PARENT_KEY.get(kind)
        if not parent_key:
            return []
        if kind == "box":
            owner_folder = str(item.get("folderId") or "").strip()
            row = folder_map.get(owner_folder) if isinstance(folder_map, dict) else None
            if not isinstance(row, dict):
                return []
            return [row] + self._vis_parent_chain(row.get("parentId"), folder_map)
        return self._vis_parent_chain(item.get("parentId"), folder_map)

    def _vis_effective(self, item: object, folder_map: object, kind: str) -> Tuple[str, str]:
        """Effective (visibility, owner) of ``item`` under ``folder_map``."""
        if not isinstance(item, dict):
            return "", ""
        return effective_visibility(
            item.get("visibility"),
            item.get("ownerUsername"),
            self._vis_item_chain(item, folder_map, kind),
        )

    @staticmethod
    def _vis_record_unchanged(old_item: Dict[str, Any], new_item: Dict[str, Any]) -> bool:
        """True when ``new_item`` echoes the persisted record's business fields.

        Used to decide whether a read-only private record may pass the no-op
        fast path: an identical visibility/owner/parent is not enough, because the
        rest of the payload (name, vials, position) could still be rewritten.
        """
        if not isinstance(old_item, dict) or not isinstance(new_item, dict):
            return False
        for key, old_val in old_item.items():
            if key in ("at", "updatedAt"):
                continue
            if key not in new_item:
                return False
            try:
                if json.dumps(old_val, sort_keys=True, ensure_ascii=False) != \
                        json.dumps(new_item.get(key), sort_keys=True, ensure_ascii=False):
                    return False
            except Exception:
                if old_val != new_item.get(key):
                    return False
        return True

    def _vis_check_transition(
        self,
        session: Optional[Dict[str, Any]],
        kind: str,
        old_item: Optional[Dict[str, Any]],
        new_item: Optional[Dict[str, Any]],
        old_folder_map: object,
        new_folder_map: object,
    ) -> Optional[Tuple[int, Dict[str, Any]]]:
        """Authorise one folder/box visibility transition.

        ``kind`` is "folder" or "box" (it alone selects the parent field).
        ``old_item`` is the persisted record (None when new) and ``new_item`` the
        record that will actually be written (None when removed).
        ``old_folder_map`` is the SAVED folder tree; ``new_folder_map`` is the
        tree as it will be persisted by this request.  Reading the saved item
        through the new tree (or vice versa) would mis-report an ancestor's
        effective privacy whenever a parent is published, created, moved or
        deleted in the same request, so the two views are always kept apart.
        """
        if str(session.get("role") or "").strip().lower() == "admin":
            return None
        if new_item is None:
            return None  # deletion is authorised by the delete permission
        username = str(session.get("username") or "").strip()
        perms = session.get("permissions")
        can_make = vis_kind_permissions(perms, kind)
        label = "文件夹" if kind == "folder" else "容器"
        parent_key = _VIS_PARENT_KEY.get(kind) or "parentId"

        # Normalise the two flags ONCE, exactly the way the writer persists them,
        # so the decision and the stored bytes cannot drift apart.
        old_flag = normalize_visibility_value(old_item.get("visibility")) if isinstance(old_item, dict) else ""
        new_flag = normalize_visibility_value(new_item.get("visibility"))
        old_eff, old_owner = self._vis_effective(old_item, old_folder_map, kind) if isinstance(old_item, dict) else ("", "")
        new_eff, new_owner = self._vis_effective(new_item, new_folder_map, kind)
        old_parent = str((old_item or {}).get(parent_key) or "").strip() if isinstance(old_item, dict) else ""
        new_parent = str(new_item.get(parent_key) or "").strip()

        # Only a transition whose effective privacy, effective owner AND parent
        # all really match the persisted record is a no-op.  Deciding this before
        # comparing ancestors is what let a published/moved ancestor slip past.
        if isinstance(old_item, dict):
            same_eff = old_eff == new_eff
            same_owner = old_owner == new_owner
            same_parent = old_parent == new_parent
            same_flag = old_flag == new_flag
            if same_eff and same_owner and same_parent and same_flag:
                # Unchanged visibility is NOT permission to rewrite the record.
                # Foreign/ownerless private data stays read-only: the caller must
                # send back the persisted object verbatim (name, vials, ...).
                if old_eff == "private" and old_owner != username:
                    if not self._vis_record_unchanged(old_item, new_item):
                        return 403, {"ok": False,
                                     "reason": "cross_user_private" if old_owner else "ownerless_private",
                                     "message": (f"不能修改其他用户的私人{label}" if old_owner
                                                 else f"该私密{label}没有归属账号，普通用户不能修改，请联系管理员")}
                return None

        # EVERY private ancestor of the final parent chain must belong to the
        # caller - for new items AND for an existing item being moved.  Checking
        # this only in the "new item" branch let a private box be re-parented
        # under a foreign private grandparent.
        for parent in self._vis_item_chain(new_item, new_folder_map, kind):
            if normalize_visibility_value(parent.get("visibility")) != "private":
                continue
            parent_owner = str(parent.get("ownerUsername") or "").strip()
            if parent_owner != username:
                return 403, {"ok": False, "reason": "cross_user_private",
                             "message": f"不能将{label}放入其他用户或无主的私密上级下"}

        if old_item is None:
            if new_eff == "private":
                # A new private item lives inside the caller's own private
                # subtree (already verified above); it also needs the switch.
                if new_owner and new_owner != username:
                    return 403, {"ok": False, "reason": "cross_user_private",
                                 "message": f"不能将资产归属到其他用户"}
                if not can_make:
                    return 403, {"ok": False, "reason": "no_make_private_perm",
                                 "message": f"将{label}设为私密需要授权"}
                # Make the persisted record explicit: private + the acting owner,
                # even when the payload only said "public".
                new_item["visibility"] = "private"
                new_item["ownerUsername"] = username
                return None
            return None

        if old_eff == "private" and old_owner != username:
            # Foreign OR ownerless private data is read-only for a normal user:
            # no field may be rewritten (name/vials/etc.), not just visibility.
            return 403, {"ok": False,
                         "reason": "cross_user_private" if old_owner else "ownerless_private",
                         "message": (f"不能修改其他用户的私人{label}" if old_owner
                                     else f"该私密{label}没有归属账号，普通用户不能修改，请联系管理员")}

        if old_eff != "private":
            # Public -> private is the only gated direction: the caller needs the
            # make-private switch, and the resulting private record must belong
            # to them.  This covers an explicit flag change and an item that
            # only becomes private by moving under a private ancestor in this
            # very request.
            if new_flag == "private" or new_eff == "private":
                if not can_make:
                    return 403, {"ok": False, "reason": "no_make_private_perm",
                                 "message": f"将{label}改为私密需要授权"}
                if new_owner and new_owner != username:
                    return 403, {"ok": False, "reason": "cross_user_private",
                                 "message": f"不能将资产归属到其他用户"}
                # An explicitly requested private record is persisted as such,
                # with the acting owner.
                if new_flag == "private":
                    new_item["visibility"] = "private"
                    new_item["ownerUsername"] = username
                return None
            return None

        # old item was effectively private
        if new_flag == "public":
            # Publishing intent: the owner may always publish their own private
            # item - no permission switch - and only when the final result
            # really is public (a selected item still sitting under a private
            # ancestor is refused in place).
            if not old_owner or old_owner != username:
                return 403, {"ok": False, "reason": "not_private_owner",
                             "message": f"只能公开自己的私密{label}"}
            if old_flag != "private":
                # Legacy: effective privacy inherited from an ancestor while the
                # record itself says public. Publishing that would expose a row
                # whose own flag was never explicitly private, so refuse rather
                # than guess (it stays private, and nothing is written).
                return 403, {"ok": False, "reason": "inherited_private_needs_parent",
                             "message": f"该{label}的私密来自上级，请先公开上级{label}"}
            if new_eff != "public":
                return 403, {"ok": False, "reason": "private_ancestor",
                             "message": f"该{label}仍在私密上级下，请先移动到公开位置或依序公开上级{label}"}
            return None
        # Still private: the persisted owner must not change.  An ownerless
        # legacy private item therefore stays ownerless (never claimable) and a
        # foreign one stays foreign.
        if new_owner != old_owner:
            if not old_owner:
                return 403, {"ok": False, "reason": "ownerless_private",
                             "message": f"该私密{label}没有归属账号，普通用户不能接管，请联系管理员"}
            return 403, {"ok": False, "reason": "cross_user_private",
                         "message": f"不能将资产归属到其他用户"}
        return None

    @contextlib.contextmanager
    def _inventory_write(self, source):
        with STATE_WRITE_LOCK:
            batch = _InventoryWrite(source)
            try:
                yield batch
            except StorageError as exc:
                failed = batch.rollback()
                if failed:
                    logging.error("Inventory rollback incomplete: %s", failed)
                self._write_json(502, {
                    "ok": False,
                    "reason": "restore_incomplete" if failed else "storage_error",
                    "message": "Inventory rollback incomplete" if failed else str(exc),
                })

    def _receipt_key(self, operation):
        session_id = hashlib.sha256(self._read_bearer_token().encode()).digest()
        return session_id, operation

    @staticmethod
    def _is_sample_write(body):
        return str(body.get("operationId") or "").startswith("sample-op-")

    def _replay_inventory_write(self, batch, body):
        """Check the exact request under the same lock that commits the files."""
        if not self._is_sample_write(body):
            return False
        operation = body["operationId"]
        if not isinstance(operation, str) or not re.fullmatch(r"sample-[a-zA-Z0-9_-]{1,100}", operation):
            self._write_json(400, {"ok": False, "reason": "invalid_operation"})
            return True
        key = self._receipt_key(operation)
        digest = hashlib.sha256((self._path_only() + stable_json_text(body)).encode()).digest()
        previous = batch.source.write_receipts.get(key)
        if previous:
            if digest != previous[0]:
                self._write_json(409, {"ok": False, "reason": "operation_mismatch"})
            else:
                self._write_json(200, previous[1])
            return True
        batch.receipt = key, digest
        return False

    def _finish_inventory_write(self, batch, payload):
        if batch.receipt:
            key, digest = batch.receipt
            payload["operationId"] = key[1]
            receipts = batch.source.write_receipts
            if len(receipts) >= 2048:
                del receipts[next(iter(receipts))]
            # Full saves can cover thousands of boxes. Cache only their cursor.
            saved = dict(payload)
            if "boxesSaved" in saved:
                saved.pop("boxMeta", None)
            receipts[key] = digest, saved
        self._write_json(200, payload)

    def _save_sample_edits(self, session, body, action):
        """Apply one immutable batch to one authorized shard and its audit trail."""
        source = self._resolve_active_source()
        if not source:
            self._write_json(503, {"ok": False, "message": "Storage unavailable"})
            return
        bid = str(body.get("boxId") or "").strip()
        rows = body.get("cellChangeLogs")
        if not bid or not isinstance(rows, list) or not rows or (action and len(rows) != 1):
            self._write_json(400, {"ok": False, "reason": "invalid_batch"})
            return
        with self._inventory_write(source) as batch:
            if self._replay_inventory_write(batch, body):
                return
            mi = self._load_manifest_and_index(batch)
            index = mi.get("index") or {}
            meta = normalize_box_meta_map(index.get("boxMeta")).get(bid)
            if not meta or bid in normalize_deleted_boxes_map(index.get("deletedBoxes")):
                self._write_json(409, {"ok": False, "reason": "revision_mismatch"})
                return
            shard = batch.read_json(meta["file"]).get("data") or {}
            box = shard.get("box")
            _, visible = self._visible_scope(session, index, {bid: {"box": box}})
            if not isinstance(box, dict) or not box or (visible is not None and bid not in visible):
                self._write_json(404, {"ok": False, "reason": "box_unavailable"})
                return
            if (body.get("expectedBoxRev") != meta["boxRev"]
                    or body.get("expectedContentHash") != meta["contentHash"]):
                self._write_json(409, {"ok": False, "reason": "revision_mismatch"})
                return
            vials = box.setdefault("vials", {})
            times = dict(shard.get("vialUpdatedAt") or {})
            supplied = body.get("boxPayload")
            records = supplied.get("vials") if isinstance(supplied, dict) else {}
            if not isinstance(records, dict) or not isinstance(vials, dict):
                self._write_json(400, {"ok": False, "reason": "invalid_batch"})
                return
            seen = set()
            audit = []
            for row in rows:
                pos = row.get("pos") if isinstance(row, dict) else None
                match = re.fullmatch(r"([1-9][0-9]{0,5})-([1-9][0-9]{0,5})", str(pos))
                if (not match or pos in seen or row.get("boxId") != bid
                        or row.get("action") not in ("take", "store")
                        or (action and (row["action"] != action or pos != body.get("pos")))
                        or int(match[1]) > int(box.get("rows") or 0)
                        or int(match[2]) > int(box.get("cols") or 0)):
                    self._write_json(400, {"ok": False, "reason": "invalid_edit"})
                    return
                seen.add(pos)
                before = vials.get(pos)
                after = None
                if row["action"] == "store":
                    after = body.get("record") if action else records.get(pos)
                    if not isinstance(after, dict) or not str(after.get("name") or "").strip():
                        self._write_json(400, {"ok": False, "reason": "empty_record"})
                        return
                    vials[pos] = after
                elif before is not None:
                    del vials[pos]
                else:
                    self._write_json(409, {"ok": False, "reason": "revision_mismatch"})
                    return
                times[bid + "::" + pos] = utc_now_iso()
                audit.append({**row, "before": self._audit_vial(before), "after": self._audit_vial(after),
                              "actor": self._actor_from_session(session)})
            self._box_save_locked(session, batch, bid, box, times, session["username"],
                                  session.get("role") == "admin", audit)

    @staticmethod
    def _audit_vial(record):
        """Keep attachment payloads and private extensions out of the log."""
        if not isinstance(record, dict):
            return None
        fields = ("type", "name", "remark", "p", "date", "sequence", "endotoxinFree",
                  "concentration", "plasmidName", "strainName", "host", "clonality",
                  "application", "manufacturer", "catalogNumber")
        return {field: record[field] for field in fields if field in record}

    def _handle_box_save_post(self) -> None:
        session = self._require_mini_auth()
        if not session:
            return
        body = self._read_json_body()
        if not isinstance(body, dict):
            raise StorageError("JSON root must be an object")
        if self._is_sample_write(body):
            self._save_sample_edits(session, body, None)
            return
        box_id = str(body.get("boxId") or "").strip()
        if not box_id:
            self._write_json(400, {"ok": False, "message": "Missing boxId"})
            return
        box_payload = body.get("boxPayload") if isinstance(body.get("boxPayload"), dict) else {}
        vial_updated_at = body.get("vialUpdatedAt") if isinstance(body.get("vialUpdatedAt"), dict) else {}
        username = str(session.get("username") or "").strip()
        is_admin = str(session.get("role") or "").strip() == "admin"
        source = self._resolve_active_source()
        if not source:
            self._write_json(401, {"ok": False, "message": "Storage backend not ready"})
            return
        # Everything below only reads: a rejection must leave no shard, index or
        # log behind, so every check runs before the first write.  The lock makes
        # that read-validate-write section atomic against other saves.
        with self._inventory_write(source) as source:
            self._box_save_locked(session, source, box_id, box_payload, vial_updated_at, username, is_admin)

    def _box_save_locked(self, session, source, box_id, box_payload, vial_updated_at, username, is_admin, audit=None) -> None:
        mi_check = self._load_manifest_and_index(source)
        if not mi_check.get("ok") or (mi_check.get("indexMissing") and not mi_check.get("manifestMissing")):
            raise StorageError("Cannot save box without a readable inventory index")
        index_check = mi_check["index"]
        current_meta = normalize_box_meta_map(index_check.get("boxMeta"))
        persisted_folders = index_check.get("folders") if isinstance(index_check.get("folders"), dict) else {}
        current_box: Dict[str, Any] = {}
        if box_id in current_meta:
            meta_entry = current_meta.get(box_id) or {}
            shard_result = self._read_json_from_source(source, meta_entry.get("file", ""))
            if shard_result.get("ok"):
                current_box = (shard_result.get("data") or {}).get("box") or {}
            if not current_box:
                # Existing box with an unreadable/empty shard: never fall back to
                # an empty reference, which would launder the transition check.
                self._write_json(409, {"ok": False, "reason": "unreadable_shard",
                                       "message": f"容器 {box_id} 的数据无法读取，已中止本次保存，未写入任何内容"})
                return
            if box_payload.get("name") != current_box.get("name"):
                if not self._require_permission(session, "userCanRenameBox", "重命名容器需要管理员授权"):
                    return
            if str(box_payload.get("folderId", "")) != str(current_box.get("folderId", "")):
                if not self._require_permission(session, "userCanMoveBox", "移动容器需要管理员授权"):
                    return
        elif not self._require_permission(session, "userCanCreateBox", "新建容器需要管理员授权"):
            return
        # The persisted owner is authoritative; the client's ownerUsername is
        # only ever echoed back after the server decides.
        if not is_admin:
            parent_id = str(box_payload.get("folderId") or "").strip()
            parent = persisted_folders.get(parent_id) if parent_id else None
            parent_owner = str((parent or {}).get("ownerUsername") or "").strip() if isinstance(parent, dict) else ""
            parent_private = isinstance(parent, dict) and normalize_visibility_value(parent.get("visibility")) == "private"
            if normalize_visibility_value(box_payload.get("visibility")) == "private":
                if parent_private and parent_owner and parent_owner != username:
                    self._write_json(403, {"ok": False, "message": "不能在其他用户的私人文件夹下创建或移动容器"})
                    return
                if current_box and normalize_visibility_value(current_box.get("visibility")) == "private":
                    # Keep the persisted owner verbatim (even when empty).
                    box_payload["ownerUsername"] = str(current_box.get("ownerUsername") or "").strip()
                else:
                    box_payload["ownerUsername"] = username
            else:
                box_payload["ownerUsername"] = ""
        # The saved box is read through the SAVED tree; the record about to be
        # written is read through the tree this request persists.
        guard = self._vis_check_transition(
            session,
            "box",
            current_box if box_id in current_meta else None,
            box_payload,
            persisted_folders,
            persisted_folders,
        )
        if guard is not None:
            self._write_json(*guard)
            return
        box_file = build_box_shard_file_name(box_id)
        now_iso = utc_now_iso()
        content_hash = compute_box_content_hash(box_id, box_payload, {str(k): str(v) for k, v in vial_updated_at.items()})
        box_rev = int(current_meta.get(box_id, {}).get("boxRev") or 0) + 1
        shard = {"schema": SHARD_SCHEMA, "boxId": box_id, "boxRev": box_rev, "contentHash": content_hash, "updatedAt": now_iso, "box": box_payload, "vialUpdatedAt": dict(vial_updated_at)}
        put_box = self._write_json_to_source(source, box_file, shard)
        if not put_box.get("ok"):
            self._write_json(502, {"ok": False, "message": put_box.get("message") or "Write box shard failed"})
            return
        index = index_check
        manifest = mi_check["manifest"]
        index_revision = max(0, int(index.get("revision") or 0)) + 1
        index["schema"] = SHARD_SCHEMA
        index["revision"] = index_revision
        index["updatedAt"] = now_iso
        meta_map = normalize_box_meta_map(index.get("boxMeta"))
        meta_map[box_id] = {"boxRev": box_rev, "contentHash": content_hash, "updatedAt": now_iso, "file": box_file}
        index["boxMeta"] = meta_map
        deleted = normalize_deleted_boxes_map(index.get("deletedBoxes"))
        if box_id in deleted:
            del deleted[box_id]
        index["deletedBoxes"] = deleted
        index_file = normalize_storage_path(manifest.get("boxesIndexFile") or BOXES_INDEX_FILE) or BOXES_INDEX_FILE
        self._write_json_to_source(source, index_file, index)
        next_manifest = json.loads(json.dumps(manifest)) if manifest else {}
        next_manifest["schema"] = SHARD_SCHEMA
        next_manifest["revision"] = index_revision
        next_manifest["indexRevision"] = index_revision
        next_manifest["updatedAt"] = now_iso
        next_manifest["indexHash"] = build_index_hash(index)
        next_manifest["boxesIndexFile"] = index_file
        self._write_json_to_source(source, MANIFEST_FILE, next_manifest)
        result = {"ok": True, "boxId": box_id, "file": box_file, "contentHash": content_hash}
        if audit:
            log_file = self._log_files_from_manifest(manifest)["cellChange"]
            ok, message, _ = self._append_log_rows_to_source(source, log_file, audit)
            if not ok:
                raise StorageError(message)
            result.update(boxMeta=meta_map[box_id], manifestRevision=index_revision,
                          indexRevision=index_revision, indexHash=next_manifest["indexHash"])
        self._finish_inventory_write(source, result)

    def _vis_retained_old_ids(self, kind: str, saved_map: object, incoming: object,
                              username: str, folder_map: object = None) -> set:
        """Old records the writer keeps WITHOUT any delete permission.

        A non-admin payload only contains what the caller can see.  Every record
        the caller cannot see (a foreign private item, an ownerless legacy item,
        a private descendant inherited from such an ancestor, or a read-only
        placeholder) is therefore ABSENT from the payload while remaining on the
        server.  Those must never be read as a deletion, so the actual deletion
        set is ``present_in_payload ? omitted : retained``.
        """
        saved = saved_map if isinstance(saved_map, dict) else {}
        present = set(incoming.keys()) if isinstance(incoming, dict) else set()
        retained: set = set()
        for rid, row in saved.items():
            if rid in present:
                continue
            if not isinstance(row, dict):
                # Unknown shape: keep it on the server rather than guessing.
                retained.add(str(rid))
                continue
            if row.get("_placeholder") or row.get("_noAccess"):
                retained.add(str(rid))
                continue
            # Resolve the ancestor chain against the FOLDER tree; passing the
            # record map here silently lost every inherited-private item.
            chain_source = folder_map if isinstance(folder_map, dict) else saved
            eff, eff_owner = self._vis_effective(row, chain_source, kind)
            if eff == "private" and eff_owner != username:
                retained.add(str(rid))
        return retained

    def _vis_deleted_ids(self, kind: str, saved_map: object, incoming: object,
                         username: str, folder_map: object = None) -> set:
        """Ids the request really deletes: omitted AND not retained."""
        saved = saved_map if isinstance(saved_map, dict) else {}
        present = set(incoming.keys()) if isinstance(incoming, dict) else set()
        retained = self._vis_retained_old_ids(kind, saved, incoming, username, folder_map)
        return {str(rid) for rid in saved.keys() if str(rid) not in present
                and str(rid) not in retained}

    def _handle_state_save_post(self) -> None:
        session = self._require_mini_auth()
        if not session:
            return
        body = self._read_json_body()
        if not isinstance(body, dict):
            raise StorageError("JSON root must be an object")
        source = self._resolve_active_source()
        if not source:
            self._write_json(401, {"ok": False, "message": "Storage backend not ready"})
            return
        folders_raw = body.get("folders")
        folders = dict(folders_raw) if isinstance(folders_raw, dict) else {}
        folders = {
            fid: normalize_fridge_folder_metadata(fdata, fid) if isinstance(fdata, dict) else fdata
            for fid, fdata in folders.items()
        }
        boxes_raw = body.get("boxes")
        boxes = dict(boxes_raw) if isinstance(boxes_raw, dict) else {}
        vial_updated_at = body.get("vialUpdatedAt") if isinstance(body.get("vialUpdatedAt"), dict) else {}
        cell_logs_raw = body.get("cellChangeLogs")
        backup_logs_raw = body.get("backupLogs")
        has_cell_logs = isinstance(cell_logs_raw, list) and len(cell_logs_raw) > 0
        has_backup_logs = isinstance(backup_logs_raw, list) and len(backup_logs_raw) > 0
        limit = max(1, min(20000, int(body.get("limit") or 3000)))
        announcements_raw = body.get("announcements")
        has_announcements = isinstance(announcements_raw, list)
        if not boxes and not folders and not has_cell_logs and not has_backup_logs and not has_announcements:
            self._write_json(400, {"ok": False, "message": "No data to save"})
            return
        now_iso = utc_now_iso()
        username = str(session.get("username") or "").strip()
        is_admin = str(session.get("role") or "").strip() == "admin"
        if not is_admin:
            folders = {k: v for k, v in folders.items() if not isinstance(v, dict) or not v.get('_placeholder')}
            boxes = {k: v for k, v in boxes.items() if not isinstance(v, dict) or not v.get('_placeholder')}
        # Read-validate-write is atomic against other saves (ThreadingHTTPServer).
        with self._inventory_write(source) as source:
            if self._replay_inventory_write(source, body):
                return
            self._state_save_locked(
                session, source, folders, boxes, vial_updated_at,
                has_cell_logs, cell_logs_raw, has_backup_logs, backup_logs_raw,
                limit, has_announcements, announcements_raw, username, is_admin,
                body.get("expectedManifestRevision"), body.get("expectedIndexHash"),
            )

    def _state_save_locked(
        self, session, source, folders, boxes, vial_updated_at,
        has_cell_logs, cell_logs_raw, has_backup_logs, backup_logs_raw,
        limit, has_announcements, announcements_raw, username, is_admin,
        expected_rev, expected_hash,
    ) -> None:
        now_iso = utc_now_iso()
        mi = self._load_manifest_and_index(source)
        if not mi.get("ok") or (mi.get("indexMissing") and not mi.get("manifestMissing")):
            raise StorageError("Cannot save without a readable inventory index")
        index = mi["index"]
        # Conflict check: reject if expected version doesn't match current remote
        if expected_rev is not None and expected_hash is not None and mi.get("ok"):
            cur_manifest = mi["manifest"]
            cur_rev = int(cur_manifest.get("revision") or 0)
            cur_hash = str(cur_manifest.get("indexHash") or "")
            if int(expected_rev) != cur_rev or str(expected_hash) != cur_hash:
                self._write_json(409, {
                    "ok": False, "reason": "revision_mismatch",
                    "message": "远端数据已被其他用户修改，请刷新页面后重试",
                    "remote": {
                        "manifestRevision": cur_rev,
                        "indexHash": cur_hash,
                        "remoteUpdatedAt": str(cur_manifest.get("updatedAt") or "")
                    }
                })
                return
        # Permission check: diff incoming state vs current state
        if not self._check_permission(session, "userCanDeleteBox") or not self._check_permission(session, "userCanCreateBox"):
            current_box_meta = normalize_box_meta_map(index.get("boxMeta"))
            incoming_box_ids = set(boxes.keys())
            current_box_ids = set(current_box_meta.keys())
            # Only boxes the caller can actually see may count as deletions; the
            # ones behind a private ancestor are retained verbatim.
            box_saved_view: Dict[str, Any] = {}
            for _bid in current_box_ids:
                _meta = current_box_meta.get(_bid) or {}
                _shard = self._read_json_from_source(source, _meta.get("file", ""))
                if _shard.get("ok"):
                    box_saved_view[_bid] = (_shard.get("data") or {}).get("box") or {}
            deleted_box_ids = self._vis_deleted_ids(
                "box", box_saved_view, {k: v for k, v in boxes.items()}, username,
                index.get("folders") if isinstance(index.get("folders"), dict) else {})
            for bid in deleted_box_ids:
                if not self._require_permission(session, "userCanDeleteBox", "删除容器需要管理员授权"):
                    return
            for bid in incoming_box_ids - current_box_ids:
                if not self._require_permission(session, "userCanCreateBox", "新建容器需要管理员授权"):
                    return
        if not self._check_permission(session, "userCanCreateFolder") or not self._check_permission(session, "userCanDeleteFolder"):
            current_folders_raw = index.get("folders") or {}
            current_folder_ids = set(f for f in current_folders_raw) if isinstance(current_folders_raw, dict) else set()
            incoming_folder_ids = set(folders.keys())
            # Same rule as boxes: an invisible folder is retained, not deleted.
            deleted_folder_ids = self._vis_deleted_ids(
                "folder", current_folders_raw if isinstance(current_folders_raw, dict) else {},
                folders, username)
            for fid in deleted_folder_ids:
                if not self._require_permission(session, "userCanDeleteFolder", "删除文件夹需要管理员授权"):
                    return
            for fid in incoming_folder_ids - current_folder_ids:
                if not self._require_permission(session, "userCanCreateFolder", "新建文件夹需要管理员授权"):
                    return
        # Check folder rename for folders in both states
        if not self._check_permission(session, "userCanRenameFolder"):
            current_folders_raw = index.get("folders") or {}
            for fid, fdata in folders.items():
                if not isinstance(fdata, dict) or fid not in current_folders_raw:
                    continue
                old_name = ""
                if isinstance(current_folders_raw, dict):
                    old_name = (current_folders_raw.get(fid) or {}).get("name", "")
                elif isinstance(current_folders_raw, list):
                    for f in current_folders_raw:
                        if isinstance(f, dict) and f.get("id") == fid:
                            old_name = f.get("name", "")
                            break
                if fdata.get("name") != old_name:
                    if not self._require_permission(session, "userCanRenameFolder", "重命名文件夹需要管理员授权"):
                        return
        # Check folder move (parentId change)
        current_folders_raw = index.get("folders") or {}
        for fid, fdata in folders.items():
            if not isinstance(fdata, dict) or fid not in current_folders_raw:
                continue
            old_parent = str((current_folders_raw.get(fid) or {}).get("parentId") or "").strip()
            new_parent = str(fdata.get("parentId") or "").strip()
            if old_parent != new_parent:
                if not self._require_permission(session, "userCanMoveFolder", "移动文件夹需要管理员授权"):
                    return
                if fid == "default":
                    self._write_json(400, {"ok": False, "message": "不能移动默认位置"})
                    return
                if not new_parent:
                    continue  # moving to root is always valid
                if new_parent == fid:
                    self._write_json(400, {"ok": False, "message": "不能将文件夹移动到自身"})
                    return
                target_folder = current_folders_raw.get(new_parent) if isinstance(current_folders_raw, dict) else None
                if not target_folder:
                    self._write_json(400, {"ok": False, "message": "目标父文件夹不存在"})
                    return
                # Check circular: target is not a descendant of source
                def is_descendant_of(desc_id, anc_id):
                    cur = current_folders_raw.get(desc_id) if isinstance(current_folders_raw, dict) else None
                    seen = set()
                    while cur and cur.get("parentId"):
                        pid = str(cur["parentId"]).strip()
                        if pid == anc_id:
                            return True
                        if pid in seen:
                            break
                        seen.add(pid)
                        cur = current_folders_raw.get(pid) if isinstance(current_folders_raw, dict) else None
                    return False
                if is_descendant_of(new_parent, fid):
                    self._write_json(400, {"ok": False, "message": "不能将文件夹移动到子文件夹内"})
                    return
                # Non-admin cannot move to another user's private folder
                if not is_admin and str(target_folder.get("visibility") or "").strip() == "private":
                    target_owner = str(target_folder.get("ownerUsername") or "").strip()
                    if target_owner and target_owner != username:
                        self._write_json(403, {"ok": False, "message": "不能将文件夹移动到其他用户的私人文件夹"})
                        return
        # Check folder visibility/owner change (ownership protection is unconditional).
        # The transition guard reads the persisted folders overlaid with the
        # incoming ones, so a forged parent cannot launder public -> private and
        # an ancestor's inheritance cannot hide an existing public item.
        current_folders_raw = index.get("folders") or {}
        saved_folder_map: Dict[str, Any] = dict(current_folders_raw) if isinstance(current_folders_raw, dict) else {}
        # The FINAL tree must be the map that will actually be PERSISTED, not the
        # saved tree with the payload overlaid: the writer replaces the folder map
        # wholesale, so an omitted folder is a deletion.  Build it with exactly
        # the writer's rule (normalize_folder_map + the non-admin carry-over of
        # foreign private folders and read-only placeholders).
        final_folder_map: Dict[str, Any] = dict(normalize_folder_map(folders))
        if not is_admin:
            # Keep every old folder the caller cannot see, using ONE rule shared
            # with the delete-permission diff and the writer (full ancestor chain,
            # foreign OR ownerless private, placeholders).
            retained_folder_ids = self._vis_retained_old_ids(
                "folder", saved_folder_map, folders, username)
            for fid in retained_folder_ids:
                fdata = saved_folder_map.get(fid)
                if isinstance(fdata, dict) and fid not in final_folder_map:
                    final_folder_map[fid] = dict(fdata)
        # Publishing an ancestor must never silently publish the descendants that
        # were only private because of inheritance (their own flag says public).
        # Normalise each such record to an EXPLICIT private record carrying the
        # old effective owner, so the transaction keeps it private.  When that
        # owner cannot be established the request is refused before any write.
        current_box_cache: Dict[str, Dict[str, Any]] = {}
        current_box_meta = normalize_box_meta_map(index.get("boxMeta"))
        if not is_admin:
            # Box shards must be loaded BEFORE the normalisation below reads them.
            for bid_pre in list(boxes.keys()):
                if bid_pre not in current_box_meta or bid_pre in current_box_cache:
                    continue
                meta_pre = current_box_meta.get(bid_pre) or {}
                shard_pre = self._read_json_from_source(source, meta_pre.get("file", ""))
                if shard_pre.get("ok"):
                    current_box_cache[bid_pre] = (shard_pre.get("data") or {}).get("box") or {}
            for fid, fdata in list(folders.items()):
                if not isinstance(fdata, dict):
                    continue
                saved = saved_folder_map.get(fid)
                if not isinstance(saved, dict):
                    continue
                saved_flag = normalize_visibility_value(saved.get("visibility"))
                saved_eff, saved_owner = self._vis_effective(saved, saved_folder_map, "folder")
                new_flag_now = normalize_visibility_value(fdata.get("visibility"))
                new_eff_now, _new_owner_now = self._vis_effective(fdata, final_folder_map, "folder")
                # The ancestor must have become public; an already-public chain
                # leaves the record exactly as it was.
                inherited_relaxed = saved_eff == "private" and new_eff_now == "public"
                if inherited_relaxed and saved_flag == "public" and new_flag_now == "public":
                    if not saved_owner:
                        self._write_json(403, {"ok": False, "reason": "unverifiable_inherited_private",
                                               "message": "该文件夹的私密来自上级且无法确认归属，已拒绝本次保存"})
                        return
                    fdata["visibility"] = "private"
                    fdata["ownerUsername"] = saved_owner
                    if isinstance(final_folder_map.get(fid), dict):
                        final_folder_map[fid] = dict(fdata)
            for bid, box_data in list(boxes.items()):
                if not isinstance(box_data, dict):
                    continue
                if bid not in current_box_meta:
                    continue
                saved_box = current_box_cache.get(bid)
                if not isinstance(saved_box, dict) or not saved_box:
                    continue
                saved_flag = normalize_visibility_value(saved_box.get("visibility"))
                saved_eff, saved_owner = self._vis_effective(saved_box, saved_folder_map, "box")
                new_flag_now = normalize_visibility_value(box_data.get("visibility"))
                new_eff_now, _new_owner_now = self._vis_effective(box_data, final_folder_map, "box")
                inherited_relaxed = saved_eff == "private" and new_eff_now == "public"
                if inherited_relaxed and saved_flag == "public" and new_flag_now == "public":
                    if not saved_owner:
                        self._write_json(403, {"ok": False, "reason": "unverifiable_inherited_private",
                                               "message": "该容器的私密来自上级且无法确认归属，已拒绝本次保存"})
                        return
                    box_data["visibility"] = "private"
                    box_data["ownerUsername"] = saved_owner

        for fid, fdata in folders.items():
            if not isinstance(fdata, dict):
                continue
            guard = self._vis_check_transition(
                session,
                "folder",
                saved_folder_map.get(fid) if fid in saved_folder_map else None,
                fdata,
                saved_folder_map,
                final_folder_map,
            )
            if guard is not None:
                self._write_json(*guard)
                return
            # The guard may have stamped the payload (explicit private + owner).
            # final_folder_map holds a COPY, so carry the decision across; this is
            # what actually gets persisted.
            final_folder_map[fid] = dict(fdata)
        # Check rename/move for boxes in both states
        if not self._check_permission(session, "userCanRenameBox") or not self._check_permission(session, "userCanMoveBox"):
            current_box_meta = normalize_box_meta_map(index.get("boxMeta"))
            for bid, box_data in boxes.items():
                if not isinstance(box_data, dict) or bid not in current_box_meta:
                    continue
                meta = current_box_meta.get(bid) or {}
                shard_result = self._read_json_from_source(source, meta.get("file", ""))
                if not shard_result.get("ok"):
                    continue
                current_box = (shard_result.get("data") or {}).get("box") or {}
                if box_data.get("name") != current_box.get("name"):
                    if not self._require_permission(session, "userCanRenameBox", "重命名容器需要管理员授权"):
                        return
                if str(box_data.get("folderId", "")) != str(current_box.get("folderId", "")):
                    if not self._require_permission(session, "userCanMoveBox", "移动容器需要管理员授权"):
                        return
        # Check box visibility/owner change (ownership protection is unconditional).
        for bid, box_data in boxes.items():
            if not isinstance(box_data, dict):
                continue
            if bid not in current_box_meta:
                # A brand-new container: the create permission was checked
                # above; the private-creation rules are the guard's job.  The
                # guard sees the *client's* owner claim, so a forged owner is
                # rejected before it can be normalised away.
                guard = self._vis_check_transition(
                    session,
                    "box",
                    None,
                    box_data,
                    saved_folder_map,
                    final_folder_map,
                )
                if guard is not None:
                    self._write_json(*guard)
                    return
                if not is_admin and normalize_visibility_value(box_data.get("visibility")) == "private":
                    box_data["ownerUsername"] = username
                continue
            if bid not in current_box_cache:
                meta = current_box_meta.get(bid) or {}
                shard_result = self._read_json_from_source(source, meta.get("file", ""))
                if shard_result.get("ok"):
                    current_box_cache[bid] = (shard_result.get("data") or {}).get("box") or {}
            if bid not in current_box_cache or not current_box_cache.get(bid):
                # An EXISTING box whose shard is unreadable (or empty) has no
                # persisted reference to validate against.  Writing now would
                # overwrite a record we could not inspect, so refuse the whole
                # request before any business write.
                self._write_json(409, {"ok": False, "reason": "unreadable_shard",
                                       "message": f"容器 {bid} 的数据无法读取，已中止本次保存，未写入任何内容"})
                return
            current_box = current_box_cache[bid]
            if not is_admin:
                box_vis = normalize_visibility_value(box_data.get("visibility"))
                if box_vis == "private":
                    # Never stamp the acting account over a persisted owner: a
                    # legacy ownerless private box stays ownerless, a foreign one
                    # was already rejected above.
                    box_data["ownerUsername"] = (
                        str(current_box.get("ownerUsername") or "").strip()
                        if normalize_visibility_value(current_box.get("visibility")) == "private"
                        else username
                    )
                else:
                    box_data["ownerUsername"] = ""
            guard = self._vis_check_transition(
                session,
                "box",
                current_box,
                box_data,
                saved_folder_map,
                final_folder_map,
            )
            if guard is not None:
                self._write_json(*guard)
                return
        manifest = mi.get("manifest") if mi.get("ok") else {}
        index_revision = max(0, int(index.get("revision") or 0))

        # Handle announcements: admin writes, non-admin preserves existing
        if has_announcements:
            if is_admin:
                index["announcements"] = normalize_announcements_list(announcements_raw)
            else:
                # Non-admin: preserve current announcements from remote index
                existing_ann = index.get("announcements")
                if isinstance(existing_ann, list) and len(existing_ann) > 0:
                    index["announcements"] = existing_ann
            # Announcements-only save: write index + manifest, skip full state save
            if not boxes and not folders and not has_cell_logs and not has_backup_logs:
                index_revision += 1
                index["schema"] = SHARD_SCHEMA
                index["revision"] = index_revision
                index["updatedAt"] = now_iso
                index_file = normalize_storage_path(manifest.get("boxesIndexFile") or BOXES_INDEX_FILE) or BOXES_INDEX_FILE
                self._write_json_to_source(source, index_file, index)
                next_manifest = json.loads(json.dumps(manifest)) if manifest else {}
                next_manifest["schema"] = SHARD_SCHEMA
                next_manifest["revision"] = index_revision
                next_manifest["indexRevision"] = index_revision
                next_manifest["updatedAt"] = now_iso
                next_manifest["indexHash"] = build_index_hash(index)
                next_manifest["boxesIndexFile"] = index_file
                self._write_json_to_source(source, MANIFEST_FILE, next_manifest)
                self._write_json(200, {"ok": True, "boxesSaved": 0, "foldersSaved": 0, "cellChangeLogsSaved": 0, "backupLogsSaved": 0, "manifestRevision": index_revision, "indexRevision": index_revision, "remoteUpdatedAt": now_iso, "indexHash": next_manifest.get("indexHash", "")})
                return
        if folders:
            # Reuse the map the guards validated: it already applies the writer's
            # own rules (wholesale replacement + carry-over of foreign/private and
            # read-only placeholder folders).
            merged = {fid: dict(fdata) for fid, fdata in final_folder_map.items() if isinstance(fdata, dict)}
            for fid, fdata in merged.items():
                if not isinstance(fdata, dict):
                    continue
                # Trust the value the guard already normalised for this record:
                # both the flag and the owner were settled against the final tree,
                # so re-deriving them here could flip an inherited-private create
                # back to public.
                eff = normalize_visibility_value(fdata.get("visibility"))
                eff_owner = str(fdata.get("ownerUsername") or "").strip()
                if eff == "private":
                    fdata["visibility"] = "private"
                    if not is_admin:
                        existing = current_folders_raw.get(fid) if isinstance(current_folders_raw, dict) else None
                        existing_private = (isinstance(existing, dict)
                                            and normalize_visibility_value(existing.get("visibility")) == "private")
                        if existing_private:
                            # Never take over a persisted owner (incl. ownerless).
                            fdata["ownerUsername"] = str(existing.get("ownerUsername") or "").strip()
                        else:
                            # New private item (possibly only inherited from an
                            # ancestor): belong to the acting account.
                            fdata["ownerUsername"] = eff_owner if eff_owner == username else username
                    elif not fdata.get("ownerUsername"):
                        fdata["ownerUsername"] = eff_owner or username
                else:
                    fdata["visibility"] = "public"
                    fdata["ownerUsername"] = ""
            index["folders"] = merged
        # Build meta_map from incoming boxes only (old ones not in request are removed)
        meta_map = {}
        deleted_meta = normalize_box_meta_map(index.get("boxMeta"))
        if not is_admin:
            # Read every persisted box once, then keep exactly the ones the caller
            # cannot see (same rule as the folder map).  Judging by the record's own
            # flag alone dropped the inherited-private and ownerless cases.
            saved_box_view: Dict[str, Any] = {}
            for old_bid in list(deleted_meta.keys()):
                old_meta = deleted_meta[old_bid]
                shard_result = self._read_json_from_source(source, old_meta.get("file", ""))
                if shard_result.get("ok"):
                    saved_box_view[old_bid] = (shard_result.get("data") or {}).get("box") or {}
            retained_box_ids = self._vis_retained_old_ids(
                "box", saved_box_view, {k: v for k, v in boxes.items()}, username,
                index.get("folders") if isinstance(index.get("folders"), dict) else {})
            for old_bid in list(deleted_meta.keys()):
                if old_bid in retained_box_ids:
                    # Keep the server record byte-for-byte (and its shard file).
                    meta_map[old_bid] = deleted_meta[old_bid]
                    del deleted_meta[old_bid]
        for box_id, box_payload in boxes.items():
            if not isinstance(box_payload, dict):
                continue
            so_val = box_payload.get("sortOrder")
            if isinstance(so_val, (int, float)) and not isinstance(so_val, bool):
                box_payload["sortOrder"] = int(so_val)
            elif "sortOrder" in box_payload:
                del box_payload["sortOrder"]
            rack_position = normalize_rack_position(box_payload.get("rackPosition"))
            if rack_position is None:
                box_payload.pop("rackPosition", None)
            else:
                box_payload["rackPosition"] = rack_position
            lowtemp_position = normalize_lowtemp_position(box_payload.get("lowtempPosition"))
            if lowtemp_position is None:
                box_payload.pop("lowtempPosition", None)
            else:
                box_payload["lowtempPosition"] = lowtemp_position
            h80_position = normalize_h80_position(box_payload.get("h80Position"))
            if h80_position is None:
                box_payload.pop("h80Position", None)
            else:
                box_payload["h80Position"] = h80_position
            ln2_position = normalize_ln2_position(box_payload.get("ln2Position"))
            if ln2_position is None:
                box_payload.pop("ln2Position", None)
            else:
                box_payload["ln2Position"] = ln2_position
            vis = str(box_payload.get("visibility") or "public").strip()
            if vis == "private":
                box_payload["visibility"] = "private"
                is_new_box = box_id not in current_box_meta
                if is_new_box:
                    parent_id = str(box_payload.get("folderId") or "").strip()
                if not is_admin:
                    # Guard-authorised: a new private box belongs to the acting
                    # account; an existing one keeps its persisted owner.
                    if not is_new_box:
                        persisted_owner = ""
                        if box_id in current_box_meta:
                            persisted_owner = str(
                                (current_box_cache.get(box_id) or {}).get("ownerUsername") or ""
                            ).strip()
                        if normalize_visibility_value((current_box_cache.get(box_id) or {}).get("visibility")) == "private":
                            box_payload["ownerUsername"] = persisted_owner
                        else:
                            box_payload["ownerUsername"] = username
                    else:
                        box_payload["ownerUsername"] = username
                elif not box_payload.get("ownerUsername"):
                    box_payload["ownerUsername"] = username
            else:
                box_payload["visibility"] = "public"
                box_payload["ownerUsername"] = ""
            box_file = build_box_shard_file_name(box_id)
            content_hash = compute_box_content_hash(box_id, box_payload, {str(k): str(v) for k, v in vial_updated_at.items()})
            previous = current_box_meta.get(box_id, {})
            box_rev = max(1, int(previous.get("boxRev") or 0) + int(previous.get("contentHash") != content_hash))
            shard = {"schema": SHARD_SCHEMA, "boxId": box_id, "boxRev": box_rev, "contentHash": content_hash, "updatedAt": now_iso, "box": box_payload, "vialUpdatedAt": {str(k): str(v) for k, v in vial_updated_at.items()}}
            put_box = self._write_json_to_source(source, box_file, shard)
            if not put_box.get("ok"):
                self._write_json(502, {"ok": False, "message": put_box.get("message") or f"Write box shard failed: {box_id}"})
                return
            meta_map[box_id] = {"boxRev": box_rev, "contentHash": content_hash, "updatedAt": now_iso, "file": box_file}
            if box_id in deleted_meta:
                del deleted_meta[box_id]
        # Delete box shard files for boxes no longer in the state
        for old_bid in deleted_meta:
            if old_bid not in meta_map:
                old_file = deleted_meta[old_bid].get("file") or build_box_shard_file_name(old_bid)
                self._delete_from_source(source, old_file)
        index_revision += 1
        index["schema"] = SHARD_SCHEMA
        index["revision"] = index_revision
        index["updatedAt"] = now_iso
        index["boxMeta"] = meta_map
        index["deletedBoxes"] = {}
        index_file = normalize_storage_path(manifest.get("boxesIndexFile") or BOXES_INDEX_FILE) or BOXES_INDEX_FILE
        self._write_json_to_source(source, index_file, index)
        next_manifest = json.loads(json.dumps(manifest)) if manifest else {}
        next_manifest["schema"] = SHARD_SCHEMA
        next_manifest["revision"] = index_revision
        next_manifest["indexRevision"] = index_revision
        next_manifest["updatedAt"] = now_iso
        next_manifest["indexHash"] = build_index_hash(index)
        next_manifest["boxesIndexFile"] = index_file
        self._write_json_to_source(source, MANIFEST_FILE, next_manifest)
        # Write cellChangeLogs and backupLogs if provided (fallback path when /api/logs/append fails)
        log_files = self._log_files_from_manifest(manifest)
        cell_count = 0
        backup_count = 0
        if has_cell_logs:
            _, _, cell_count = self._append_log_rows_to_source(source, log_files["cellChange"], cell_logs_raw, limit=limit)
        if has_backup_logs:
            _, _, backup_count = self._append_log_rows_to_source(source, log_files["sync"], backup_logs_raw, limit=limit)
        metadata = {bid: {"boxRev": meta_map[bid]["boxRev"], "contentHash": meta_map[bid]["contentHash"]}
                    for bid in boxes if bid in meta_map} if source.receipt else {}
        self._finish_inventory_write(source, {"ok": True, "boxesSaved": len(boxes), "foldersSaved": len(folders),
            **({"boxMeta": metadata} if metadata else {}),
            "cellChangeLogsSaved": cell_count, "backupLogsSaved": backup_count,
            "manifestRevision": index_revision, "indexRevision": index_revision,
            "remoteUpdatedAt": now_iso, "indexHash": next_manifest.get("indexHash", "")})

    @staticmethod
    def _actor_from_session(session: Optional[Dict[str, Any]]) -> Dict[str, Any]:
        if not isinstance(session, dict):
            return {"username": "", "displayName": "", "role": ""}
        username = str(session.get("username") or "").strip()
        display_name = str(session.get("displayName") or username).strip() or username
        role = str(session.get("role") or "").strip().lower()
        return {"username": username, "displayName": display_name, "role": role}

    def _log_files_from_manifest(self, manifest: Optional[Dict[str, Any]]) -> Dict[str, str]:
        rows = manifest.get("logsFiles") if isinstance(manifest, dict) and isinstance(manifest.get("logsFiles"), dict) else {}
        return {
            "cellChange": normalize_storage_path(rows.get("cellChange") or "logs/cell_change_tail.json") or "logs/cell_change_tail.json",
            "sync": normalize_storage_path(rows.get("sync") or "logs/sync_tail.json") or "logs/sync_tail.json",
        }

    def _read_log_list_from_source(self, source: object, relative_path: str) -> List[Dict[str, Any]]:
        result = self._read_json_from_source(source, relative_path)
        if not result.get("ok"):
            status = int(result.get("status") or 0)
            if status in (0, 404, 204):
                return []
            return []
        data = result.get("data")
        if isinstance(data, list):
            rows = data
        elif isinstance(data, dict) and isinstance(data.get("logs"), list):
            rows = data.get("logs") or []
        else:
            rows = []
        return [row for row in rows if isinstance(row, dict)]

    HOT_LOG_LIMIT = 500

    def _append_log_rows_to_source(self, source: object, relative_path: str, rows: object, limit: int = 3000) -> Tuple[bool, str, int]:
        if not isinstance(rows, list):
            return False, "logs must be a list", 0
        clean_rows = [row for row in rows if isinstance(row, dict)]
        if not clean_rows:
            return True, "", 0
        existing = self._read_log_list_from_source(source, relative_path)
        merged = self._dedup_log_rows(clean_rows + existing)
        hot_limit = min(self.HOT_LOG_LIMIT, max(1, int(limit or 3000)))
        hot = merged[:hot_limit]
        overflow = merged[hot_limit:]
        payload = {"schema": "freezer-log-tail-v1", "updatedAt": utc_now_iso(), "logs": hot}
        written = self._write_json_to_source(source, relative_path, payload)
        if not written.get("ok"):
            return False, str(written.get("message") or "Write log file failed"), 0
        # Archive overflow entries by month
        if overflow:
            prefix = "cell_change" if "cell_change" in relative_path else "sync"
            archive_index = self._read_log_list_from_source(source, "logs/archive/_index.json")
            seen_entries = {(e.get("month"), e.get("type")) for e in archive_index if isinstance(e, dict)}
            by_month: Dict[str, list] = {}
            for row in overflow:
                month = str(row.get("at", "") or "")[:7]
                if month:
                    by_month.setdefault(month, []).append(row)
            for month, rows_to_archive in by_month.items():
                archive_path = f"logs/archive/{prefix}_{month}.json"
                existing_archive = self._read_log_list_from_source(source, archive_path)
                all_archive = self._dedup_log_rows(rows_to_archive + existing_archive)
                self._write_json_to_source(source, archive_path, {
                    "schema": "freezer-log-archive-v1", "month": month,
                    "updatedAt": utc_now_iso(), "logs": all_archive
                })
                entry_key = (month, "cellChange" if prefix == "cell_change" else "sync")
                if entry_key not in seen_entries:
                    seen_entries.add(entry_key)
                    archive_index.append({"month": month, "type": entry_key[1]})
            self._write_json_to_source(source, "logs/archive/_index.json", archive_index)
        return True, "", len(clean_rows)

    @staticmethod
    def _dedup_log_rows(rows: List[Dict]) -> List[Dict]:
        seen = set()
        result = []
        for r in rows:
            before = r.get('before') if isinstance(r.get('before'), dict) else {}
            after = r.get('after') if isinstance(r.get('after'), dict) else {}
            key = (r.get('at'), r.get('action'), r.get('boxId'), r.get('pos'), r.get('batchId'), before.get('name'), after.get('name'))
            if key not in seen:
                seen.add(key)
                result.append(r)
        return result

    def _handle_logs_get(self) -> None:
        session = self._require_mini_auth()
        if not session:
            return
        source = self._resolve_active_source()
        if not source:
            self._write_json(401, {"ok": False, "message": "Storage backend not ready"})
            return
        mi = self._load_manifest_and_index(source)
        manifest = mi.get("manifest") if mi.get("ok") else None
        files = self._log_files_from_manifest(manifest)
        qp = self._query_params()
        limit = max(1, min(500, int(qp.get("limit", ["300"])[0])))
        cell_logs = self._read_log_list_from_source(source, files["cellChange"])
        sync_logs = self._read_log_list_from_source(source, files["sync"])
        if not self._check_permission(session, "userCanViewAllLogs"):
            username = str(session.get("username") or "")
            cell_logs = [r for r in cell_logs if (r.get("actor") or {}).get("username") == username]
            sync_logs = [r for r in sync_logs if (r.get("actor") or {}).get("username") == username]
        self._write_json(
            200,
            {
                "ok": True,
                "cellChangeLogs": cell_logs[:limit],
                "backupLogs": sync_logs[:limit],
                "totalCellChange": len(cell_logs),
                "totalBackup": len(sync_logs),
                "files": files,
            },
        )

    SAMPLE_DELTA_ACTIONS = frozenset({"store", "take", "clear", "import_replace"})

    @staticmethod
    def _normalize_sample_identity(raw: dict) -> str:
        """Return a normalized key like 'cell::abc' for identity comparison."""
        t = str(raw.get("type") or raw.get("sampleType") or "cell").strip().lower()
        n = str(raw.get("name") or raw.get("cellName") or "").strip()
        # NFKC normalize, collapse whitespace
        import unicodedata
        n = unicodedata.normalize("NFKC", n)
        n = " ".join(n.split())
        n = n.lower()
        return f"{t}::{n}"

    def _handle_stats_sample_delta_get(self) -> None:
        session = self._require_mini_auth()
        if not session:
            return
        source = self._resolve_active_source()
        if not source:
            self._write_json(401, {"ok": False, "message": "Storage backend not ready"})
            return
        username = str(session.get("username") or "").strip()
        is_admin = str(session.get("role") or "").strip() == "admin"
        qp = self._query_params()
        try:
            days = max(1, min(365, int(qp.get("days", ["7"])[0])))
        except (ValueError, TypeError):
            days = 7
        folder_id = qp.get("folderId", [""])[0] or None
        folder_id_set: Optional[set] = None
        if folder_id:
            fids = [f.strip() for f in folder_id.split(",") if f.strip()]
            if fids:
                folder_id_set = set(fids)

        # Step 1: Load remote state + box bundle (all boxes with vials)
        remote = self._load_business_remote_state()
        if not remote:
            # Helper already wrote an error
            return
        manifest = remote.get("manifest") or {}
        index = remote.get("index") or create_empty_remote_index()
        box_bundle = self._load_remote_box_bundle(remote["source"], index)
        if not box_bundle.get("ok"):
            status = int(box_bundle.get("status") or 502)
            self._write_json(status if 400 <= status < 600 else 502,
                {"ok": False, "message": box_bundle.get("message") or "Failed to load boxes"})
            return
        box_map = box_bundle.get("boxMap") or {}

        # Step 2: Determine visible box IDs for non-admin
        if is_admin:
            visible_box_ids: Optional[set] = set(box_map.keys())
        else:
            visible_box_ids = set()
            folders = build_folder_summaries(index.get("folders"), box_bundle["boxes"])
            visible_fids = set()
            for f in folders:
                vis = str(f.get("visibility") or "public").strip()
                owner = str(f.get("ownerUsername") or "").strip()
                if vis == "public" or (vis == "private" and owner == username):
                    visible_fids.add(str(f.get("id") or ""))
            for bid, detail in box_map.items():
                box_payload = detail.get("box") if isinstance(detail.get("box"), dict) else {}
                summary = detail.get("summary") if isinstance(detail.get("summary"), dict) else {}
                box_row = build_box_detail_dict(str(bid), summary, box_payload)
                vis = str(box_row.get("visibility") or "public").strip()
                owner = str(box_row.get("ownerUsername") or "").strip()
                b_fid = str(box_row.get("folderId") or "")
                if vis == "private" and owner == username:
                    visible_box_ids.add(str(bid))
                elif vis == "public" and b_fid in visible_fids:
                    visible_box_ids.add(str(bid))
            if not visible_box_ids:
                self._write_json(200, {"ok": True, "days": days, "currentTotal": 0,
                    "previousTotal": 0, "net": 0, "added": 0, "removed": 0,
                    "folderId": folder_id or ""})
                return

        # Step 3: Apply folder scope filter on CURRENT box folderId
        if folder_id_set:
            scoped_box_ids = set()
            for bid in visible_box_ids:
                detail = box_map.get(bid)
                if not detail:
                    continue
                summary = detail.get("summary") if isinstance(detail.get("summary"), dict) else {}
                b_fid = str(summary.get("folderId") or "")
                if b_fid in folder_id_set:
                    scoped_box_ids.add(bid)
            visible_box_ids = scoped_box_ids
            if not visible_box_ids:
                self._write_json(200, {"ok": True, "days": days, "currentTotal": 0,
                    "previousTotal": 0, "net": 0, "added": 0, "removed": 0,
                    "folderId": folder_id or ""})
                return

        # Step 4: Build current state cell map (boxId::pos → vial dict)
        current_cells: Dict[str, dict] = {}
        for bid in visible_box_ids:
            detail = box_map.get(bid)
            if not detail:
                continue
            box_payload = detail.get("box") if isinstance(detail.get("box"), dict) else {}
            vials = box_payload.get("vials") if isinstance(box_payload.get("vials"), dict) else {}
            for pos, vial in vials.items():
                if isinstance(vial, dict) and vial.get("name"):
                    current_cells[f"{bid}::{pos}"] = vial

        # Step 5: Load logs (hot + archive) for the time window
        files = self._log_files_from_manifest(manifest)
        since_ts = time.time() - days * 86400
        all_rows = self._read_log_list_from_source(remote["source"], files["cellChange"])
        archive_index = self._read_log_list_from_source(remote["source"], "logs/archive/_index.json")
        for entry in archive_index:
            if not isinstance(entry, dict):
                continue
            month = entry.get("month", "")
            if not month:
                continue
            prefix = "cell_change" if entry.get("type") == "cellChange" else "sync"
            archive_path = f"logs/archive/{prefix}_{month}.json"
            archived = self._read_log_list_from_source(remote["source"], archive_path)
            all_rows.extend(archived)

        # Filter: visible box IDs, time window, sample-delta actions, dedup by (boxId, pos, at)
        logs_7d: List[dict] = []
        seen_log_keys: set = set()
        for row in all_rows:
            raw_at = row.get("at", "") or ""
            if not raw_at:
                continue
            try:
                row_ts = datetime.fromisoformat(raw_at.replace("Z", "+00:00")).timestamp()
                row["_ts"] = row_ts
            except (ValueError, TypeError):
                continue
            if row_ts < since_ts:
                continue
            action = row.get("action", "")
            if action not in self.SAMPLE_DELTA_ACTIONS:
                continue
            bid = row.get("boxId") or ""
            if bid not in visible_box_ids:
                continue
            pos = row.get("pos") or ""
            if not pos:
                continue
            # Dedup by (boxId, pos, numeric timestamp) — same cell + exact same time = duplicate
            lk = f"{bid}::{pos}::{row_ts}"
            if lk in seen_log_keys:
                continue
            seen_log_keys.add(lk)
            logs_7d.append(row)

        # Step 6: Group by boxId::pos, take earliest log's before as past state
        past_cells: Dict[str, Optional[dict]] = {}
        for key, vial in current_cells.items():
            past_cells[key] = vial

        # Group logs by cell key
        cell_groups: Dict[str, List[dict]] = {}
        for row in logs_7d:
            ck = f"{row.get('boxId','')}::{row.get('pos','')}"
            cell_groups.setdefault(ck, []).append(row)

        # For each cell with logs, determine state before the earliest change in the window
        for ck, group in cell_groups.items():
            group.sort(key=lambda r: r["_ts"])
            earliest = group[0]
            before = earliest.get("before") if isinstance(earliest.get("before"), dict) else {}
            if before and before.get("name"):
                past_cells[ck] = before
            else:
                past_cells.pop(ck, None)

        # Step 7: Compare per-cell — current vs reconstructed past
        currentTotal = len(current_cells)
        previousTotal = 0
        added = 0
        removed = 0
        all_keys = set(current_cells.keys()) | set(past_cells.keys())
        for key in all_keys:
            cur = current_cells.get(key)
            prv = past_cells.get(key)
            cur_occ = cur is not None
            prv_occ = prv is not None
            if prv_occ:
                previousTotal += 1
            if cur_occ and not prv_occ:
                added += 1
            elif prv_occ and not cur_occ:
                removed += 1
            elif cur_occ and prv_occ:
                cur_key = self._normalize_sample_identity(cur)
                prv_key = self._normalize_sample_identity(prv)
                if cur_key != prv_key:
                    added += 1
                    removed += 1

        net = currentTotal - previousTotal

        self._write_json(200, {
            "ok": True,
            "days": days,
            "currentTotal": currentTotal,
            "previousTotal": previousTotal,
            "net": net,
            "added": added,
            "removed": removed,
            "folderId": folder_id or "",
        })

    @staticmethod
    def _log_row_matches_keyword(row: dict, kw: str) -> bool:
        def text_of(obj):
            if not obj or not isinstance(obj, dict):
                return ''
            parts = [str(obj.get(k, '')) for k in ('name', 'p', 'date', 'sequence', 'endotoxinFree', 'concentration', 'plasmidName', 'strainName', 'remark')]
            return ' '.join(p.lower() for p in parts if p)
        loc = ' '.join(str(row.get(k, '')) for k in ('folderPath', 'boxName', 'boxId', 'pos')).lower()
        return kw in loc or kw in text_of(row.get('after')) or kw in text_of(row.get('before'))

    @staticmethod
    def _actor_matches(row: dict, kw: str) -> bool:
        actor = row.get('actor') or {}
        return kw in str(actor.get('username', '')).lower() or kw in str(actor.get('displayName', '')).lower()

    @staticmethod
    def _safe_int(val, default=0):
        if val is None:
            return default
        try:
            return int(val)
        except (ValueError, TypeError):
            return default

    def _filter_log_entries(self, entries: List[Dict[str, Any]], qp: Dict[str, List[str]]) -> List[Dict[str, Any]]:
        def first(key: str, default: str = '') -> str:
            vals = qp.get(key)
            return str(vals[0]) if vals else default

        result = list(entries)

        date_from = first('dateFrom')
        date_to = first('dateTo')
        if date_from:
            result = [r for r in result if (r.get('at') or '') >= date_from]
        if date_to:
            result = [r for r in result if (r.get('at') or '') <= date_to + 'T23:59:59']

        action_raw = first('action')
        if action_raw:
            actions = set(a.strip() for a in action_raw.split(',') if a.strip())
            if actions:
                result = [r for r in result if r.get('action') in actions]

        actor_kw = first('actor')
        if actor_kw:
            kw = actor_kw.lower()
            result = [r for r in result if self._actor_matches(r, kw)]

        sample_type = first('sampleType')
        if sample_type:
            result = [r for r in result if (r.get('before') if isinstance(r.get('before'), dict) else {}).get('type') == sample_type or (r.get('after') if isinstance(r.get('after'), dict) else {}).get('type') == sample_type]

        folder_ids_str = first('folderId')
        if folder_ids_str and folder_ids_str != 'all':
            fids = set(f.strip() for f in folder_ids_str.split(',') if f.strip())
            result = [r for r in result if r.get('folderId') in fids]

        box_id = first('boxId')
        if box_id:
            result = [r for r in result if r.get('boxId') == box_id]

        box_kw = first('boxKeyword')
        if box_kw:
            kw = box_kw.lower()
            result = [r for r in result if kw in (r.get('boxName') or '').lower() or kw in (r.get('boxId') or '').lower()]

        pos_kw = first('position')
        if pos_kw:
            kw = pos_kw.lower()
            result = [r for r in result if kw in (r.get('pos') or '').lower()]

        keyword = first('keyword')
        if keyword:
            kw = keyword.lower()
            result = [r for r in result if self._log_row_matches_keyword(r, kw)]

        if first('riskOnly') == '1':
            result = [r for r in result if r.get('action') in ('delete', 'clear', 'import_replace') or (r.get('action') == 'take' and (r.get('batchId') or self._safe_int(r.get('batchSize')) >= 3))]

        if first('batchOnly') == '1':
            result = [r for r in result if r.get('batchId') or self._safe_int(r.get('batchSize')) >= 3]

        if first('failedOnly') == '1':
            result = [r for r in result if r.get('status') in ('error', 'failed')]
        return result

    def _handle_logs_query_get(self) -> None:
        session = self._require_mini_auth()
        if not session:
            return
        source = self._resolve_active_source()
        if not source:
            self._write_json(401, {"ok": False, "message": "Storage backend not ready"})
            return
        mi = self._load_manifest_and_index(source)
        manifest = mi.get("manifest") if mi.get("ok") else None
        files = self._log_files_from_manifest(manifest)
        qp = self._query_params()

        scope = qp.get("scope", ["tail"])[0]
        log_type = qp.get("type", ["cellChange"])[0]
        file_key = "cellChange" if log_type == "cellChange" else "sync"

        if scope == "archive":
            month = qp.get("month", [""])[0]
            if not month:
                self._write_json(400, {"ok": False, "message": "month is required for archive scope"})
                return
            prefix = "cell_change" if file_key == "cellChange" else "sync"
            archive_path = f"logs/archive/{prefix}_{month}.json"
            all_rows = self._read_log_list_from_source(source, archive_path)
        else:
            all_rows = self._read_log_list_from_source(source, files[file_key])

        if not self._check_permission(session, "userCanViewAllLogs"):
            username = str(session.get("username") or "")
            all_rows = [r for r in all_rows if (r.get("actor") or {}).get("username") == username]

        filtered = self._filter_log_entries(all_rows, qp)
        total = len(filtered)
        limit = max(1, min(1000, int(qp.get("limit", ["100"])[0])))
        offset = max(0, int(qp.get("offset", ["0"])[0]))
        page = filtered[offset:offset + limit]
        self._write_json(200, {
            "ok": True, "logs": page, "total": total,
            "offset": offset, "limit": limit,
            "hasMore": offset + limit < total
        })

    def _handle_logs_archives_get(self) -> None:
        if not self._require_mini_auth():
            return
        source = self._resolve_active_source()
        if not source:
            self._write_json(401, {"ok": False, "message": "Storage backend not ready"})
            return
        # Use the archive index file written during auto-archive
        archives = self._read_log_list_from_source(source, "logs/archive/_index.json")
        self._write_json(200, {"ok": True, "archives": archives})

    def _handle_logs_actors_get(self) -> None:
        session = self._require_mini_auth()
        if not session:
            return
        source = self._resolve_active_source()
        if not source:
            self._write_json(401, {"ok": False, "message": "Storage backend not ready"})
            return
        mi = self._load_manifest_and_index(source)
        manifest = mi.get("manifest") if mi.get("ok") else None
        files = self._log_files_from_manifest(manifest)

        cell_logs = self._read_log_list_from_source(source, files["cellChange"])
        sync_logs = self._read_log_list_from_source(source, files["sync"])
        if not self._check_permission(session, "userCanViewAllLogs"):
            username = str(session.get("username") or "")
            cell_logs = [r for r in cell_logs if (r.get("actor") or {}).get("username") == username]
            sync_logs = [r for r in sync_logs if (r.get("actor") or {}).get("username") == username]
        seen = {}
        for row in cell_logs + sync_logs:
            actor = row.get("actor") or {}
            uname = str(actor.get("username") or "")
            if uname and uname not in seen:
                seen[uname] = {"username": uname, "displayName": str(actor.get("displayName") or uname)}
        self._write_json(200, {"ok": True, "actors": list(seen.values())})

    def _handle_logs_append_post(self) -> None:
        session = self._require_mini_auth()
        if not session:
            return
        body = self._read_json_body()
        if not isinstance(body, dict):
            raise StorageError("JSON root must be an object")
        source = self._resolve_active_source()
        if not source:
            self._write_json(401, {"ok": False, "message": "Storage backend not ready"})
            return
        with self._inventory_write(source) as batch:
            self._append_logs_locked(batch, body, session)

    def _append_logs_locked(self, source, body, session):
        mi = self._load_manifest_and_index(source)
        manifest = mi.get("manifest") if mi.get("ok") else None
        files = self._log_files_from_manifest(manifest)
        limit = max(1, min(20000, int(body.get("limit") or 3000)))
        actor = self._actor_from_session(session)

        def with_actor(rows: object) -> List[Dict[str, Any]]:
            if not isinstance(rows, list):
                return []
            out: List[Dict[str, Any]] = []
            for row in rows:
                if not isinstance(row, dict):
                    continue
                next_row = dict(row)
                if not isinstance(next_row.get("actor"), dict):
                    next_row["actor"] = actor
                out.append(next_row)
            return out

        cell_rows = with_actor(body.get("cellChangeLogs"))
        sync_rows = with_actor(body.get("backupLogs"))
        ok_cell, msg_cell, count_cell = self._append_log_rows_to_source(source, files["cellChange"], cell_rows, limit=limit) if cell_rows else (True, "", 0)
        ok_sync, msg_sync, count_sync = self._append_log_rows_to_source(source, files["sync"], sync_rows, limit=limit) if sync_rows else (True, "", 0)
        ok = ok_cell and ok_sync
        self._write_json(
            200 if ok else 502,
            {
                "ok": ok,
                "cellChangeCount": count_cell,
                "backupCount": count_sync,
                "message": "; ".join([m for m in (msg_cell, msg_sync) if m]),
                "files": files,
            },
        )

    def _handle_logs_save_post(self) -> None:
        session = self._require_mini_auth()
        if not session:
            return
        if not self._require_permission(session, "userCanManageLogs", "日志管理需要管理员授权"):
            return
        body = self._read_json_body()
        if not isinstance(body, dict):
            raise StorageError("JSON root must be an object")
        source = self._resolve_active_source()
        if not source:
            self._write_json(401, {"ok": False, "message": "Storage backend not ready"})
            return
        with self._inventory_write(source) as batch:
            self._save_logs_locked(batch, body)

    def _save_logs_locked(self, source, body):
        mi = self._load_manifest_and_index(source)
        manifest = mi.get("manifest") if mi.get("ok") else None
        files = self._log_files_from_manifest(manifest)
        limit = max(1, min(20000, int(body.get("limit") or 3000)))
        cell_logs = body.get("cellChangeLogs")
        backup_logs = body.get("backupLogs")
        ok = True
        if isinstance(cell_logs, list):
            ok_cell, _, _ = self._append_log_rows_to_source(source, files["cellChange"], cell_logs, limit=limit)
            if not ok_cell:
                ok = False
        if isinstance(backup_logs, list):
            ok_sync, _, _ = self._append_log_rows_to_source(source, files["sync"], backup_logs, limit=limit)
            if not ok_sync:
                ok = False
        self._write_json(
            200 if ok else 502,
            {
                "ok": ok,
                "files": files,
            },
        )

    def _build_attachment_path(self, box_id: str, pos: str, file_name: str) -> str:
        safe_name = sanitize_attachment_name(file_name)
        ts = int(time.time() * 1000)
        rand = random.randint(1000, 9999)
        box_token = sanitize_box_file_token(box_id)
        pos_token = sanitize_box_file_token(pos)
        return normalize_storage_path(f"{ATTACHMENTS_DIR}/{box_token}/{pos_token}/{ts}_{rand}_{safe_name}")

    def _decode_new_attachment_payload(self, payload: object) -> List[Dict[str, Any]]:
        if not isinstance(payload, list):
            return []
        out: List[Dict[str, Any]] = []
        for row in payload:
            if not isinstance(row, dict):
                continue
            file_name = sanitize_attachment_name(row.get("name") or row.get("fileName"))
            mime_type = str(row.get("mimeType") or row.get("contentType") or "application/octet-stream").strip()
            content_base64 = str(row.get("contentBase64") or "").strip()
            if not file_name or not content_base64:
                continue
            try:
                content = base64.b64decode(content_base64, validate=True)
            except Exception as exc:
                raise StorageError(f"Invalid base64 attachment: {file_name}") from exc
            out.append(
                {
                    "name": file_name,
                    "mimeType": mime_type or "application/octet-stream",
                    "size": len(content),
                    "content": content,
                }
            )
        return out

    def _cleanup_uploaded_paths(self, source: object, paths: List[str]) -> List[str]:
        failed: List[str] = []
        for path in paths:
            if not path:
                continue
            result = self._delete_from_source(source, path)
            if not result.get("ok"):
                failed.append(path)
        return failed

    def _run_repair_task_retry(self, source: object, task: Dict[str, Any]) -> Tuple[bool, str]:
        plan = task.get("repairPlan")
        if not isinstance(plan, dict):
            return False, "repair plan missing"
        restore_rows = plan.get("restoreUploads")
        delete_rows = plan.get("deletePaths")
        restore_failed: List[str] = []
        delete_failed: List[str] = []

        if isinstance(restore_rows, list):
            for row in restore_rows:
                if not isinstance(row, dict):
                    continue
                path = normalize_storage_path(row.get("path"))
                content_base64 = str(row.get("contentBase64") or "")
                mime = str(row.get("mimeType") or "application/octet-stream")
                if not path or not content_base64:
                    restore_failed.append(path or "<unknown>")
                    continue
                try:
                    blob = base64.b64decode(content_base64, validate=True)
                except Exception:
                    restore_failed.append(path)
                    continue
                uploaded = self._write_binary_to_source(source, path, blob, mime)
                if not uploaded.get("ok"):
                    restore_failed.append(path)

        if isinstance(delete_rows, list):
            for path_obj in delete_rows:
                path = normalize_storage_path(path_obj)
                if not path:
                    continue
                deleted = self._delete_from_source(source, path)
                if not deleted.get("ok"):
                    delete_failed.append(path)

        if restore_failed or delete_failed:
            reason = []
            if restore_failed:
                reason.append(f"restore_failed={','.join(restore_failed)}")
            if delete_failed:
                reason.append(f"delete_failed={','.join(delete_failed)}")
            return False, "; ".join(reason)
        return True, "repair completed"

    def _verify_remote_manifest_revision(self, source: object, expected_revision: int) -> Dict[str, Any]:
        expected = max(0, int(expected_revision or 0))
        checked = self._read_json_from_source(source, MANIFEST_FILE)
        if checked.get("ok"):
            manifest = normalize_remote_manifest(checked.get("data"))
            if not manifest:
                return {
                    "ok": False,
                    "status": 502,
                    "conflict": False,
                    "message": "Invalid manifest schema during revision verification",
                }
            remote_revision = max(0, int(manifest.get("revision") or 0))
            if remote_revision != expected:
                return {
                    "ok": False,
                    "status": 409,
                    "conflict": True,
                    "remoteRevision": remote_revision,
                    "message": "Remote manifest revision changed",
                }
            return {"ok": True, "remoteRevision": remote_revision}

        status = int(checked.get("status") or 0)
        if status in (404, 204, 0):
            if expected == 0:
                return {"ok": True, "remoteRevision": 0}
            return {
                "ok": False,
                "status": 409,
                "conflict": True,
                "remoteRevision": 0,
                "message": "Remote manifest missing after non-zero base revision",
            }
        return {
            "ok": False,
            "status": status if 400 <= status < 600 else 502,
            "conflict": False,
            "message": checked.get("message") or "Cannot verify remote manifest revision",
        }

    def _attachment_path_parts(self, attachment_path: object) -> Optional[Tuple[str, str, str]]:
        """Split a normalised attachment path into (boxToken, pos, filename).

        Only the EXACT shape ``attachments/{boxToken}/{pos}/{filename}`` is
        accepted: the write side (``_build_attachment_path``) creates exactly three
        segments under ``attachments/``, so anything else - a bare prefix, a
        nested extra directory, an empty segment - is not one of our attachments
        and must never be streamed.
        """
        text = normalize_storage_path(attachment_path)
        prefix = f"{ATTACHMENTS_DIR}/"
        if not text.startswith(prefix):
            return None
        parts = text[len(prefix):].split("/")
        if len(parts) != 3 or not all(parts):
            return None
        return parts[0], parts[1], parts[2]

    def _attachment_box_visible(self, session: Dict[str, Any], remote: Dict[str, Any], box_token: str) -> Optional[str]:
        """Box id owning ``box_token`` when ``session`` may read it, else None.

        ``box_token`` is whatever ``sanitize_box_file_token`` turned the submitter's
        ``boxId`` into, so it may stand for a real id (``box_123``) or a human code.
        The mapping is therefore resolved by sanitising every existing box id the
        same way - never by parsing the token back.  Authorisation reuses
        ``_visible_scope``, i.e. exactly the rules ``/api/boxes/{id}`` applies, so an
        owner always reads their own attachment and an admin every container that
        actually exists.

        Sanitising is not injective ("a b" and "a_b" both become "a_b"), so a token
        can name several boxes.  The path cannot tell which one wrote the bytes, so
        such an ambiguous token is only served when EVERY box it names is visible;
        otherwise it is treated as not found rather than risk streaming a hidden box.
        """
        index = remote.get("index") if isinstance(remote.get("index"), dict) else {}
        token = str(box_token or "").strip()
        if not token:
            return None
        matches = [
            str(raw_bid or "").strip()
            for raw_bid in normalize_box_meta_map(index.get("boxMeta")).keys()
            if str(raw_bid or "").strip()
            and sanitize_box_file_token(str(raw_bid or "").strip()) == token
        ]
        if not matches:
            return None
        if str(session.get("role") or "").strip() == "admin":
            # _visible_scope short-circuits for an admin, and an entry in boxMeta is
            # what "the container actually exists" means here.
            return matches[0]
        for box_id in matches:
            box_bundle = self._load_remote_box_bundle(remote["source"], index, target_box_id=box_id)
            if not box_bundle.get("ok"):
                return None
            _visible_fids, visible_bids = self._visible_scope(session, index, box_bundle.get("boxMap"))
            if visible_bids is not None and box_id not in visible_bids:
                return None
        return matches[0]

    def _handle_download_link_get(self) -> None:
        request_id = secrets.token_hex(8)
        self._request_id = request_id
        session = self._require_mini_auth()
        if not session:
            logging.info("download_link request_id=%s file=%s status=401", request_id, (self._query_params().get("file") or ["Freezer.apk"])[0])
            return
        name = str((self._query_params().get("file") or ["Freezer.apk"])[0] or "Freezer.apk")
        if name not in self.DOWNLOAD_FILES:
            logging.info("download_link request_id=%s file=%s status=404", request_id, name)
            self._write_json(404, {"ok": False, "message": "Not Found"})
            return
        expires = int(time.time()) + DOWNLOAD_LINK_TTL_SECONDS
        signature = hmac.new(
            DOWNLOAD_SIGNING_SECRET.encode("utf-8"),
            f"{name}\n{expires}".encode("utf-8"),
            hashlib.sha256,
        ).hexdigest()
        query = urllib.parse.urlencode({"exp": expires, "sig": signature})
        path = f"/downloads/{urllib.parse.quote(name)}?{query}"
        host = str(self.headers.get("Host") or "").split(",")[0].strip()
        proto = str(self.headers.get("X-Forwarded-Proto") or "").split(",")[0].strip().lower()
        if proto not in {"http", "https"}:
            proto = "https" if host and not host.startswith(
                ("127.", "localhost", "10.", "192.168.", "172.")
            ) else "http"
        url = f"{proto}://{host}{path}" if host else path
        logging.info("download_link request_id=%s file=%s status=200 user=%s", request_id, name, (session or {}).get("username", ""))
        self._write_json(200, {"ok": True, "url": url, "expiresIn": DOWNLOAD_LINK_TTL_SECONDS})

    def _handle_attachment_open_get(self) -> None:
        # 404 - not 401/403 - for a missing or invalid token: an anonymous probe must
        # not be able to tell that this endpoint (or a given attachment) exists.
        session = self._require_mini_auth(missing_status=404)
        if not session:
            return
        params = self._query_params()
        path_value = params.get("path", [""])[0] or params.get("id", [""])[0]
        attachment_path = normalize_storage_path(path_value)
        parts = self._attachment_path_parts(attachment_path)
        if not parts:
            self._write_json(404, {"ok": False, "message": "Attachment not found"})
            return
        source = self._resolve_active_source()
        if not source:
            self._write_json(401, {"ok": False, "message": "Storage backend not ready"})
            return
        remote = self._load_business_remote_state()
        if not remote:
            return
        # Authorise the container BEFORE touching the blob, and answer with the very
        # same body a missing file gets, so "hidden" and "absent" are indistinguishable.
        if not self._attachment_box_visible(session, remote, parts[0]):
            self._write_json(404, {"ok": False, "message": "Attachment not found"})
            return
        downloaded = self._read_binary_from_source(source, attachment_path)
        if not downloaded.get("ok"):
            status = int(downloaded.get("status") or 502)
            if status == 404:
                self._write_json(404, {"ok": False, "message": "Attachment not found"})
            else:
                self._write_json(502, {"ok": False, "message": downloaded.get("message") or "Download failed"})
            return
        headers = downloaded.get("headers") if isinstance(downloaded.get("headers"), dict) else {}
        content_type = str(headers.get("Content-Type") or headers.get("content-type") or "application/octet-stream")
        file_name = sanitize_attachment_name(pathlib.Path(attachment_path).name)
        self._write_binary(200, downloaded.get("raw") or b"", content_type, file_name=file_name)

    def _handle_repair_tasks_get(self) -> None:
        # Repair tasks name the exact box/pos/residual paths of a failed write, so the
        # whole list is admin-only: a plain user gets 403, anonymous gets 401.
        if not self._require_admin():
            return
        if self.repair_task_store is None:
            self._write_json(503, {"ok": False, "message": "repair task store unavailable"})
            return
        tasks = self.repair_task_store.list_tasks()
        self._write_json(200, {"ok": True, "tasks": tasks})

    def _handle_repair_task_retry(self, task_id: str) -> None:
        # Retrying replays/repairs storage writes for other people's boxes: admin only.
        if not self._require_admin():
            return
        if self.repair_task_store is None:
            self._write_json(503, {"ok": False, "message": "repair task store unavailable"})
            return
        body = self._read_json_body()
        if not isinstance(body, dict):
            raise StorageError("JSON root must be an object")
        idempotency_key = str(body.get("idempotencyKey") or "").strip() or f"retry-{uuid.uuid4().hex}"
        begin = self.repair_task_store.begin_retry(task_id, idempotency_key)
        if not begin.get("ok"):
            self._write_json(404, {"ok": False, "message": "Repair task not found"})
            return

        attempt_id = str(begin.get("attemptId") or "")
        mode = str(begin.get("mode") or "")
        task_snapshot = begin.get("task") if isinstance(begin.get("task"), dict) else {}
        task_status = str(task_snapshot.get("status") or "open")

        if mode == "busy":
            self._write_json(
                409,
                {
                    "ok": False,
                    "busy": True,
                    "attemptId": attempt_id,
                    "task": task_snapshot,
                    "status": task_status,
                },
            )
            return
        if mode == "replay":
            self._write_json(
                200,
                {
                    "ok": True,
                    "replayed": True,
                    "attemptId": attempt_id,
                    "task": task_snapshot,
                    "status": task_status,
                },
            )
            return

        source = self._resolve_active_source()
        if not source:
            finished = self.repair_task_store.finish_retry(task_id, attempt_id, False, "Storage backend not ready")
            status_text = str((finished or {}).get("status") or "open")
            self._write_json(
                401,
                {
                    "ok": False,
                    "attemptId": attempt_id,
                    "status": status_text,
                    "message": "Storage backend not ready",
                    "task": finished,
                },
            )
            return

        task = self.repair_task_store.get_task(task_id)
        if not task:
            self._write_json(404, {"ok": False, "message": "Repair task not found", "attemptId": attempt_id, "status": "open"})
            return

        success, note = self._run_repair_task_retry(source, task)
        finished = self.repair_task_store.finish_retry(task_id, attempt_id, success, note)
        self._write_json(
            200 if success else 502,
            {
                "ok": success,
                "attemptId": attempt_id,
                "status": str((finished or {}).get("status") or ("resolved" if success else "open")),
                "task": finished,
                "message": note,
            },
        )

    def _handle_attachments_commit_post(self) -> None:
        session = self._require_mini_auth()
        if not session:
            return
        body = self._read_json_body()
        if not isinstance(body, dict):
            raise StorageError("JSON root must be an object")

        source = self._resolve_active_source()
        if not source:
            self._write_json(401, {"ok": False, "message": "Storage backend not ready"})
            return

        box_id = str(body.get("boxId") or "").strip()
        pos = str(body.get("pos") or "").strip()
        if not box_id or not pos:
            self._write_json(400, {"ok": False, "message": "Missing boxId or pos"})
            return

        try:
            expected_box_rev = max(0, int(body.get("expectedBoxRev") or 0))
        except (TypeError, ValueError):
            self._write_json(400, {"ok": False, "message": "expectedBoxRev must be an integer"})
            return
        expected_content_hash = str(body.get("expectedContentHash") or "").strip()
        include_full_box = bool(body.get("includeFullBox", True))
        remove_paths = {
            normalize_storage_path(x)
            for x in (body.get("removePaths") or [])
            if normalize_storage_path(x).startswith(f"{ATTACHMENTS_DIR}/")
        }
        keep_paths = {
            normalize_storage_path(x)
            for x in (body.get("keepPaths") or [])
            if normalize_storage_path(x).startswith(f"{ATTACHMENTS_DIR}/")
        }
        fallback_box = body.get("boxFallback") if isinstance(body.get("boxFallback"), dict) else {}
        fallback_vial = body.get("boxVialUpdatedAt") if isinstance(body.get("boxVialUpdatedAt"), dict) else {}
        incoming_record = normalize_vial_record(body.get("finalRecord"))
        new_files = self._decode_new_attachment_payload(body.get("newFiles"))

        # REMOTE_SOT_INVARIANT: remote revision/contentHash is the only source of truth
        # BoxCommitLock only optimizes single-process serialization; it is not the final consistency contract.
        lock = self.box_commit_lock or BoxCommitLock()
        with STATE_WRITE_LOCK, lock.acquire(box_id):
            manifest_index = self._load_manifest_and_index(source)
            if not manifest_index.get("ok"):
                status = int(manifest_index.get("status") or 502)
                self._write_json(status if 400 <= status < 600 else 502, {"ok": False, "message": manifest_index.get("message") or "Failed to load remote state"})
                return

            manifest = manifest_index.get("manifest") or {}
            index = manifest_index.get("index") or create_empty_remote_index()
            base_revision = max(0, int(manifest.get("revision") or 0))
            manifest_revision_check = self._verify_remote_manifest_revision(source, base_revision)
            if not manifest_revision_check.get("ok"):
                status = int(manifest_revision_check.get("status") or 502)
                if manifest_revision_check.get("conflict"):
                    self._write_json(
                        409,
                        {
                            "ok": False,
                            "reason": "revision_mismatch",
                            "message": manifest_revision_check.get("message") or "Remote manifest revision changed",
                            "remote": {
                                "manifestRevision": int(manifest_revision_check.get("remoteRevision") or 0),
                            },
                        },
                    )
                    return
                self._write_json(
                    status if 400 <= status < 600 else 502,
                    {
                        "ok": False,
                        "reason": "verify_manifest_failed",
                        "message": manifest_revision_check.get("message") or "Cannot verify remote manifest revision",
                    },
                )
                return

            box_meta = normalize_box_meta_map(index.get("boxMeta")).get(box_id, {})
            remote_box_rev = max(0, int(box_meta.get("boxRev") or 0))
            remote_content_hash = str(box_meta.get("contentHash") or "").strip()
            if expected_box_rev != remote_box_rev or expected_content_hash != remote_content_hash:
                self._write_json(
                    409,
                    {
                        "ok": False,
                        "reason": "revision_mismatch",
                        "message": "Remote box revision/contentHash mismatch",
                        "remote": {
                            "boxRev": remote_box_rev,
                            "contentHash": remote_content_hash,
                            "file": str(box_meta.get("file") or build_box_shard_file_name(box_id)),
                        },
                    },
                )
                return

            box_file = normalize_storage_path(box_meta.get("file") or build_box_shard_file_name(box_id)) or build_box_shard_file_name(box_id)
            box_state = self._load_box_shard(source, box_file, fallback_box=fallback_box, fallback_vial_updated=fallback_vial)
            if not box_state.get("ok"):
                status = int(box_state.get("status") or 502)
                self._write_json(status if 400 <= status < 600 else 502, {"ok": False, "message": box_state.get("message") or "Failed to load box shard"})
                return

            box_payload = box_state.get("box") if isinstance(box_state.get("box"), dict) else {}
            if "vials" not in box_payload or not isinstance(box_payload.get("vials"), dict):
                box_payload["vials"] = {}
            vial_updated_at = {str(k): str(v) for k, v in (box_state.get("vialUpdatedAt") or {}).items() if str(k).strip()}

            previous_record = normalize_vial_record(box_payload.get("vials", {}).get(pos))
            previous_attachments = normalize_attachment_list(previous_record.get("attachments"))
            previous_by_path = {row["path"]: row for row in previous_attachments}

            uploaded_new_paths: List[str] = []
            new_attachment_rows: List[Dict[str, Any]] = []
            for row in new_files:
                target_path = self._build_attachment_path(box_id, pos, row["name"])
                uploaded = self._write_binary_to_source(source, target_path, row["content"], row["mimeType"])
                if not uploaded.get("ok"):
                    cleanup_failed = self._cleanup_uploaded_paths(source, uploaded_new_paths)
                    repair_task = None
                    if cleanup_failed and self.repair_task_store is not None:
                        repair_task = self.repair_task_store.create_task(
                            {
                                "boxId": box_id,
                                "pos": pos,
                                "phase": "upload_new_cleanup",
                                "error": uploaded.get("message") or "Upload attachment failed",
                                "residualPaths": cleanup_failed,
                                "repairPlan": {"deletePaths": cleanup_failed},
                            }
                        )
                    status = int(uploaded.get("status") or 502)
                    self._write_json(
                        status if 400 <= status < 600 else 502,
                        {
                            "ok": False,
                            "reason": "upload_new_failed",
                            "message": uploaded.get("message") or "Upload attachment failed",
                            "status": status,
                            "authFailed": is_auth_failed_status(status),
                            "repairTask": repair_task,
                        },
                    )
                    return
                uploaded_new_paths.append(target_path)
                new_attachment_rows.append(
                    {
                        "path": target_path,
                        "name": row["name"],
                        "size": int(row.get("size") or len(row["content"])),
                        "mimeType": row["mimeType"],
                        "uploadedAt": utc_now_iso(),
                    }
                )

            kept_rows: List[Dict[str, Any]] = []
            seen_paths: set[str] = set()
            for path in keep_paths:
                if path in remove_paths:
                    continue
                old = previous_by_path.get(path)
                current = old or {
                    "path": path,
                    "name": sanitize_attachment_name(pathlib.Path(path).name),
                    "size": 0,
                    "mimeType": "application/octet-stream",
                    "uploadedAt": utc_now_iso(),
                }
                kept_rows.append(current)
                seen_paths.add(path)

            for row in previous_attachments:
                row_path = row["path"]
                if row_path in remove_paths or row_path in seen_paths:
                    continue
                kept_rows.append(row)
                seen_paths.add(row_path)

            final_attachment_rows = normalize_attachment_list(kept_rows + new_attachment_rows)
            incoming_record["attachments"] = (
                final_attachment_rows if incoming_record.get("type") in ATTACHMENT_SAMPLE_TYPES else []
            )
            if has_record_content(incoming_record):
                box_payload["vials"][pos] = incoming_record
                vial_updated_at[pos] = utc_now_iso()
            else:
                box_payload["vials"].pop(pos, None)
                vial_updated_at.pop(pos, None)

            next_box_rev = remote_box_rev + 1
            now_iso = utc_now_iso()
            next_content_hash = compute_box_content_hash(box_id, box_payload, vial_updated_at)
            next_revision = max(base_revision, int(index.get("revision") or 0)) + 1

            old_manifest = json.loads(json.dumps(manifest))
            old_index = json.loads(json.dumps(index))
            old_box_shard = box_state.get("oldShard")
            old_index_file = normalize_storage_path(old_manifest.get("boxesIndexFile") or BOXES_INDEX_FILE) or BOXES_INDEX_FILE

            rollback_restore_uploads: List[Dict[str, str]] = [
                build_restore_upload_entry(MANIFEST_FILE, old_manifest),
                build_restore_upload_entry(old_index_file, old_index),
            ]
            rollback_delete_paths: List[str] = []
            if isinstance(old_box_shard, dict):
                rollback_restore_uploads.append(build_restore_upload_entry(box_file, old_box_shard))
            else:
                rollback_delete_paths.append(box_file)

            next_index = json.loads(json.dumps(index))
            next_index["schema"] = SHARD_SCHEMA
            next_index["revision"] = next_revision
            next_index["updatedAt"] = now_iso
            box_meta_map = normalize_box_meta_map(next_index.get("boxMeta"))
            box_meta_map[box_id] = {
                "boxRev": next_box_rev,
                "contentHash": next_content_hash,
                "updatedAt": now_iso,
                "file": box_file,
            }
            next_index["boxMeta"] = box_meta_map
            next_index["deletedBoxes"] = normalize_deleted_boxes_map(next_index.get("deletedBoxes"))
            if box_id in next_index["deletedBoxes"]:
                del next_index["deletedBoxes"][box_id]

            next_manifest = json.loads(json.dumps(manifest))
            next_manifest["schema"] = SHARD_SCHEMA
            next_manifest["revision"] = next_revision
            next_manifest["indexRevision"] = next_revision
            next_manifest["updatedAt"] = now_iso
            next_manifest["boxesIndexFile"] = normalize_storage_path(next_manifest.get("boxesIndexFile") or BOXES_INDEX_FILE) or BOXES_INDEX_FILE
            next_manifest["indexHash"] = build_index_hash(next_index)

            next_box_shard = {
                "schema": SHARD_SCHEMA,
                "boxId": box_id,
                "boxRev": next_box_rev,
                "contentHash": next_content_hash,
                "updatedAt": now_iso,
                "box": box_payload,
                "vialUpdatedAt": vial_updated_at,
            }

            uploaded_box = False
            uploaded_index = False
            failed_status = 502
            failed_reason = "transaction_failed"
            failed_message = ""
            try:
                put_box = self._write_json_to_source(source, box_file, next_box_shard)
                if not put_box.get("ok"):
                    failed_status = int(put_box.get("status") or 502)
                    failed_reason = "upload_box_failed"
                    failed_message = str(put_box.get("message") or "Upload box shard failed")
                    raise StorageError(failed_message)
                uploaded_box = True

                verify_before_index = self._verify_remote_manifest_revision(source, base_revision)
                if not verify_before_index.get("ok"):
                    failed_status = int(verify_before_index.get("status") or 409)
                    failed_reason = "revision_mismatch" if verify_before_index.get("conflict") else "verify_manifest_failed"
                    failed_message = str(verify_before_index.get("message") or "Remote manifest revision changed before index upload")
                    raise StorageError(failed_message)

                put_index = self._write_json_to_source(source, next_manifest["boxesIndexFile"], next_index)
                if not put_index.get("ok"):
                    failed_status = int(put_index.get("status") or 502)
                    failed_reason = "upload_index_failed"
                    failed_message = str(put_index.get("message") or "Upload boxes_index failed")
                    raise StorageError(failed_message)
                uploaded_index = True

                verify_before_manifest = self._verify_remote_manifest_revision(source, base_revision)
                if not verify_before_manifest.get("ok"):
                    failed_status = int(verify_before_manifest.get("status") or 409)
                    failed_reason = "revision_mismatch" if verify_before_manifest.get("conflict") else "verify_manifest_failed"
                    failed_message = str(verify_before_manifest.get("message") or "Remote manifest revision changed before manifest upload")
                    raise StorageError(failed_message)

                put_manifest = self._write_json_to_source(source, MANIFEST_FILE, next_manifest)
                if not put_manifest.get("ok"):
                    failed_status = int(put_manifest.get("status") or 502)
                    failed_reason = "upload_manifest_failed"
                    failed_message = str(put_manifest.get("message") or "Upload manifest failed")
                    raise StorageError(failed_message)
            except Exception as exc:
                restore_failed_paths: List[str] = []
                cleanup_failed_paths = self._cleanup_uploaded_paths(source, uploaded_new_paths)
                if uploaded_box:
                    if isinstance(old_box_shard, dict):
                        rollback_box = self._write_json_to_source(source, box_file, old_box_shard)
                        if not rollback_box.get("ok"):
                            restore_failed_paths.append(box_file)
                    else:
                        rollback_box_delete = self._delete_from_source(source, box_file)
                        if not rollback_box_delete.get("ok"):
                            restore_failed_paths.append(box_file)
                if uploaded_index:
                    rollback_index = self._write_json_to_source(source, next_manifest["boxesIndexFile"], old_index)
                    if not rollback_index.get("ok"):
                        restore_failed_paths.append(next_manifest["boxesIndexFile"])
                rollback_manifest = self._write_json_to_source(source, MANIFEST_FILE, old_manifest)
                if not rollback_manifest.get("ok"):
                    restore_failed_paths.append(MANIFEST_FILE)
                if restore_failed_paths:
                    repair_task = None
                    if self.repair_task_store is not None:
                        repair_delete_paths = sorted(set(cleanup_failed_paths + rollback_delete_paths))
                        residual_paths = sorted(set(restore_failed_paths + repair_delete_paths))
                        repair_task = self.repair_task_store.create_task(
                            {
                                "boxId": box_id,
                                "pos": pos,
                                "phase": "restore_incomplete",
                                "error": str(exc),
                                "residualPaths": residual_paths,
                                "repairPlan": {
                                    "restoreUploads": rollback_restore_uploads,
                                    "deletePaths": repair_delete_paths,
                                },
                            }
                        )
                    self._write_json(
                        502,
                        {
                            "ok": False,
                            "reason": "restore_incomplete",
                            "message": f"Commit failed and rollback incomplete: {exc}",
                            "rollback": "restore_incomplete",
                            "repairTask": repair_task,
                        },
                    )
                    return
                self._write_json(
                    failed_status if 400 <= failed_status < 600 else 502,
                    {
                        "ok": False,
                        "reason": failed_reason if failed_reason else "transaction_failed_rolled_back",
                        "message": failed_message or f"Commit failed and rolled back: {exc}",
                        "rollback": "complete",
                        "status": failed_status,
                        "authFailed": is_auth_failed_status(failed_status),
                    },
                )
                return

            delete_failures: List[str] = []
            for path in remove_paths:
                deleted = self._delete_from_source(source, path)
                if not deleted.get("ok"):
                    delete_failures.append(path)
            cleanup_task = None
            if delete_failures and self.repair_task_store is not None:
                cleanup_task = self.repair_task_store.create_task(
                    {
                        "boxId": box_id,
                        "pos": pos,
                        "phase": "delete_old_after_commit",
                        "error": "Delete old attachments failed",
                        "residualPaths": delete_failures,
                        "repairPlan": {"deletePaths": delete_failures},
                    }
                )

            box_data_size = len(stable_json_text(box_payload).encode("utf-8"))
            response_mode = "full_box" if include_full_box and box_data_size <= FULL_BOX_RESPONSE_THRESHOLD_BYTES else "summary_ref"
            if response_mode == "full_box":
                authoritative: Dict[str, Any] = {
                    "mode": "full_box",
                    "boxData": box_payload,
                    "boxVialUpdatedAt": vial_updated_at,
                }
            else:
                authoritative = {
                    # SUMMARY_REF_INVARIANT: summary_ref must never patch local box state
                    "mode": "summary_ref",
                    "refreshedBoxShardRef": {
                        "file": box_file,
                        "boxRev": next_box_rev,
                        "contentHash": next_content_hash,
                        "updatedAt": now_iso,
                    },
                    "boxSummary": {
                        "boxId": box_id,
                        "boxRev": next_box_rev,
                        "contentHash": next_content_hash,
                        "updatedAt": now_iso,
                    },
                    "cellRecord": box_payload.get("vials", {}).get(pos),
                }

            self._write_json(
                200,
                {
                    "ok": True,
                    "boxId": box_id,
                    "pos": pos,
                    "manifestRevision": next_revision,
                    "indexRevision": next_revision,
                    "indexHash": next_manifest["indexHash"],
                    "boxMeta": {
                        "boxRev": next_box_rev,
                        "contentHash": next_content_hash,
                        "updatedAt": now_iso,
                        "file": box_file,
                    },
                    "authoritative": authoritative,
                    "repairTask": cleanup_task,
                },
            )

    def do_OPTIONS(self) -> None:
        self.send_response(204)
        self.send_header("Allow", "GET, POST, DELETE, OPTIONS")
        origin = str(self.headers.get("Origin") or "").strip()
        if origin:
            self.send_header("Access-Control-Allow-Origin", origin)
            self.send_header("Vary", "Origin")
        self.send_header("Access-Control-Allow-Methods", "GET, POST, DELETE, OPTIONS")
        self.send_header("Access-Control-Allow-Headers", "Authorization, Content-Type, X-Freezer-Client")
        self.send_header("Access-Control-Expose-Headers", "X-Request-ID")
        self.send_header("Access-Control-Max-Age", "600")
        self.send_header("Content-Length", "0")
        self.end_headers()

    def do_GET(self) -> None:
        path = self._path_only()
        if path == "/api/health":
            storage = self.storage_backend
            self._write_json(
                200,
                self._with_legacy_ready_alias(
                    {
                        "ok": True,
                        "service": "freezer-local",
                        "storageReady": storage is not None,
                        "storageBackend": storage.backend_name if storage is not None else "unavailable",
                        self.LEGACY_READY_KEY: storage is not None,
                        "miniAuth": {
                            "configured": bool(
                                self.mini_auth_store.auth_summary().get("configured")
                                if self.mini_auth_store is not None else False
                            ),
                        },
                    }
                ),
            )
            return
        if path == "/api/downloads/link":
            self._handle_download_link_get()
            return
        if path == "/api/mcp":
            self._write_json(405, {"ok": False, "message": "Use POST for MCP JSON-RPC"})
            return
        if path == "/api/translate/status":
            self._handle_translate_status_get()
            return
        if path == "/api/desktop-access/status":
            self._handle_desktop_access_status_get()
            return
        if path == "/api/mcp/tokens":
            self._handle_mcp_tokens_get()
            return
        if path == "/api/client-sync-state":
            self._handle_client_sync_state_get()
            return
        if path == "/api/logs/query":
            self._handle_logs_query_get()
            return
        if path == "/api/logs/archives":
            self._handle_logs_archives_get()
            return
        if path == "/api/logs/actors":
            self._handle_logs_actors_get()
            return
        if path == "/api/logs":
            self._handle_logs_get()
            return
        if path == "/api/stats/sample-delta":
            self._handle_stats_sample_delta_get()
            return
        if path == "/api/admin/users":
            self._handle_admin_users_list()
            return
        if path == "/api/admin/permissions":
            self._handle_admin_permissions_get()
            return
        if path == "/api/admin/users/export":
            self._handle_admin_users_export_get()
            return
        if path == "/api/admin/database/export":
            self._handle_admin_database_export_get()
            return
        if path == "/api/bootstrap":
            self._handle_bootstrap_get()
            return
        if path == "/api/state/version":
            self._handle_state_version_get()
            return
        if path == "/api/folders":
            self._handle_folders_get()
            return
        if path == "/api/boxes":
            self._handle_boxes_get()
            return
        if path.startswith("/api/boxes/"):
            self._handle_box_get(path[len("/api/boxes/") :])
            return
        if path == "/api/search":
            self._handle_search_get()
            return
        if path == "/api/attachments/open":
            self._handle_attachment_open_get()
            return
        if path.startswith("/api/admin/users/") and path.endswith("/private-assets"):
            username = path[len("/api/admin/users/") : -len("/private-assets")]
            if username and "/" not in username:
                self._handle_admin_users_private_assets_get(username)
                return
        if path == "/api/repair-tasks":
            self._handle_repair_tasks_get()
            return
        if path == "/api/admin/quark/config":
            self._handle_quark_config_get()
            return
        if path == "/api/admin/quark/status":
            self._handle_quark_status_get()
            return
        if path == "/api/admin/quark/login-ticket":
            self._handle_quark_login_ticket_get()
            return
        if path == "/api/admin/database-backups/config":
            self._handle_database_backups_config_get()
            return
        if path == "/api/admin/database-backups/list":
            self._handle_database_backups_list_get()
            return
        if path == "/api/admin/database-backups/download":
            self._handle_database_backups_download_get()
            return
        if path == "/api/admin/database-backups/folders":
            self._handle_database_backups_folders_get()
            return
        if path == "/api/presence":
            self._handle_presence_get()
            return
        if path.startswith("/api/"):
            self._write_json(404, {"ok": False, "message": "Not Found"})
            return
        super().do_GET()

    def do_POST(self) -> None:
        try:
            path = self._path_only()
            if path == "/api/desktop-access/cloudflare":
                self._handle_desktop_access_cloudflare_post()
                return
            if path == "/api/desktop-access/cloudflare/start":
                self._handle_desktop_access_cloudflare_post("start")
                return
            if path == "/api/desktop-access/cloudflare/stop":
                self._handle_desktop_access_cloudflare_post("stop")
                return
            if path == "/api/desktop-access/relay":
                self._handle_desktop_access_relay_post()
                return
            if path == "/api/desktop-access/relay/start":
                self._handle_desktop_access_relay_post("start")
                return
            if path == "/api/desktop-access/relay/stop":
                self._handle_desktop_access_relay_post("stop")
                return
            if path == "/api/mcp":
                self._handle_mcp_post()
                return
            if path == "/api/translate":
                self._handle_translate_post()
                return
            if path == "/api/mcp/tokens":
                self._handle_mcp_tokens_post()
                return
            if path == "/api/client-sync-state":
                self._handle_client_sync_state_post()
                return
            if path == "/api/auth/login":
                self._handle_auth_login_post()
                return
            if path == "/api/auth/logout":
                self._handle_auth_logout_post()
                return
            if path == "/api/auth/password":
                self._handle_auth_password_post()
                return
            if path == "/api/cells/commit":
                self._handle_cell_commit_post(clear_mode=False)
                return
            if path == "/api/cells/clear":
                self._handle_cell_commit_post(clear_mode=True)
                return
            if path == "/api/cells/save-box":
                self._handle_box_save_post()
                return
            if path == "/api/presence":
                self._handle_presence_post()
                return
            if path == "/api/user/recent-boxes":
                self._handle_user_recent_boxes_post()
                return
            if path == "/api/user/theme":
                self._handle_user_theme_post()
                return
            if path == "/api/state/save":
                self._handle_state_save_post()
                return
            if path == "/api/logs":
                self._handle_logs_append_post()
                return
            if path == "/api/logs/save":
                self._handle_logs_save_post()
                return
            if path == "/api/admin/users":
                self._handle_admin_users_create_post()
                return
            if path == "/api/admin/users/import":
                self._handle_admin_users_import_post()
                return
            if path == "/api/admin/database/import":
                self._handle_admin_database_import_post()
                return
            if path == "/api/admin/permissions":
                self._handle_admin_permissions_post()
                return
            if path.startswith("/api/admin/users/") and path.endswith("/password"):
                username = path[len("/api/admin/users/") : -len("/password")]
                self._handle_admin_users_password_post(username)
                return
            if path.startswith("/api/admin/users/") and path.endswith("/update"):
                username = path[len("/api/admin/users/") : -len("/update")]
                self._handle_admin_users_patch(username)
                return
            if path.startswith("/api/admin/users/") and path.endswith("/transfer-private"):
                username = path[len("/api/admin/users/") : -len("/transfer-private")]
                if username and "/" not in username:
                    self._handle_admin_users_transfer_private_post(username)
                    return
            if path == "/api/attachments/commit":
                self._handle_attachments_commit_post()
                return
            if path.startswith("/api/repair-tasks/") and path.endswith("/retry"):
                task_id = path[len("/api/repair-tasks/") : -len("/retry")]
                self._handle_repair_task_retry(task_id)
                return
            if path.startswith("/api/repair-tasks/") and path.endswith("/ignore"):
                task_id = path[len("/api/repair-tasks/") : -len("/ignore")]
                # Ignoring a repair task hides a failed write for good: admin only.
                if not self._require_admin():
                    return
                if self.repair_task_store is None:
                    self._write_json(503, {"ok": False, "message": "repair task store unavailable"})
                else:
                    task = self.repair_task_store.set_status(task_id, "ignored")
                    if task is None:
                        self._write_json(404, {"ok": False, "message": "Repair task not found"})
                    else:
                        self._write_json(200, {"ok": True, "task": task})
                return
            if path == "/api/admin/quark/config":
                self._handle_quark_config_post()
                return
            if path == "/api/admin/quark/probe":
                self._handle_quark_probe_post()
                return
            if path == "/api/admin/quark/upload":
                self._handle_quark_upload_post()
                return
            if path == "/api/admin/quark/login-ticket":
                self._handle_quark_login_ticket_post()
                return
            if path == "/api/admin/quark/qr/start":
                self._handle_quark_qr_start_post()
                return
            if path == "/api/admin/quark/qr/cancel":
                self._handle_quark_qr_cancel_post()
                return
            if path == "/api/admin/quark/qr/status":
                self._handle_quark_qr_status_post()
                return
            if path == "/api/admin/quark/login-cookie":
                self._handle_quark_login_cookie_post()
                return
            if path == "/api/admin/database-backups/config":
                self._handle_database_backups_config_post()
                return
            if path == "/api/admin/database-backups/run":
                self._handle_database_backups_run_post()
                return
            if path == "/api/admin/database-backups/delete":
                self._handle_database_backups_delete_post()
                return
            if path == "/api/admin/database-backups/folders":
                self._handle_database_backups_folders_post()
                return
            if path == "/api/admin/database-backups/pick-folder":
                self._handle_database_backups_pick_folder_post()
                return
            if path.startswith("/api/"):
                self._write_json(404, {"ok": False, "message": "Not Found"})
                return
            self.send_error(404, "Not Found")
        except StorageError as exc:
            self._write_json(400, {"ok": False, "message": str(exc)})
        except Exception as exc:  # defensive
            logging.exception("Unhandled local API error")
            self._write_json(500, {"ok": False, "message": f"Internal server error: {exc}"})

    def do_DELETE(self) -> None:
        path = self._path_only()
        if path == "/api/desktop-access/cloudflare/credentials":
            self._handle_desktop_access_cloudflare_delete()
            return
        if path == "/api/desktop-access/relay/credentials":
            self._handle_desktop_access_relay_delete()
            return
        if path.startswith("/api/mcp/tokens/"):
            token_id = path[len("/api/mcp/tokens/") :]
            if token_id and "/" not in token_id:
                self._handle_mcp_tokens_delete(token_id)
                return
        if path == "/api/mcp" or path == "/api/mcp/tokens":
            self._write_json(405, {"ok": False, "message": "Use the token endpoint or POST for MCP"})
            return
        if path.startswith("/api/admin/users/"):
            username = path[len("/api/admin/users/") :]
            if username and "/" not in username:
                self._handle_admin_users_delete(username)
                return
        if path.startswith("/api/"):
            self._write_json(404, {"ok": False, "message": "Not Found"})
            return
        self.send_error(404, "Not Found")

class _InventoryHTTPServer(ThreadingHTTPServer):
    # Browser startup and parallel cell commits can exceed the default backlog.
    request_queue_size = 64


class UiStaticService:
    def __init__(
        self,
        html_path: pathlib.Path,
        host: str = "127.0.0.1",
        port: int = 0,
        server_config_path: Optional[pathlib.Path] = None,
        desktop_access_manager: Optional[DesktopAccessManager] = None,
    ) -> None:
        self.html_path = html_path
        self.host = host
        self.port = port
        self.sync_state_store = ClientSyncStateStore()
        # One storage mode. An explicit config path is used as given; a missing
        # or broken one still raises instead of silently opening a second, empty
        # data root. Without an explicit path the standalone per-user config the
        # desktop launcher maintains is created and used, so the mounted
        # filesystem backend is the only inventory storage.
        self.server_config_path = (
            pathlib.Path(server_config_path).expanduser().resolve()
            if server_config_path
            else ensure_standalone_server_config()
        )
        self.desktop_access_manager = desktop_access_manager
        self.server_config = load_server_config(self.server_config_path)

        data_root = pathlib.Path(self.server_config["dataRoot"]).resolve()
        global DOWNLOAD_SIGNING_SECRET
        DOWNLOAD_SIGNING_SECRET = _load_download_signing_secret(data_root)
        self.storage_backend = MountedFsStorage(data_root)
        self.storage_backend.ensure_layout()
        users_file = pathlib.Path(self.server_config["usersFile"]).resolve()
        self.mini_auth_store = MiniProgramAuthStore(
            users_file,
            data_root / "auth_sessions.json",
            default_ttl_hours=int(self.server_config.get("tokenTtlHours") or 24 * 7),
        )
        self.mcp_token_store = McpTokenStore(data_root / "mcp_tokens.json")
        self.repair_task_store = RepairTaskStore(data_root / "repair_tasks.json")
        self.user_preference_store = UserPreferenceStore(data_root / "user_preferences.json")
        self.box_commit_lock = BoxCommitLock(data_root / "locks")
        self.backup_manager = DatabaseBackupManager(
            data_root,
            self.storage_backend,
            self.mini_auth_store,
            desktop_mode=desktop_access_manager is not None,
            allowed_external_roots=_parse_backup_roots(os.getenv("FREEZER_BACKUP_ROOTS")),
        )
        logging.info(
            "dataRoot=%s  usersFile=%s  usersFile exists=%s  loaded users=%d  FREEZER_MINI_USERS_JSON=%s",
            data_root,
            users_file,
            users_file.is_file(),
            len(self.mini_auth_store._users),
            "set" if os.getenv("FREEZER_MINI_USERS_JSON") else "unset",
        )
        self.presence_store = ClientPresenceStore()
        self.quark_state = QuarkRuntimeState()
        # Created eagerly but loads the ONNX sessions lazily on the first request, so starting
        # the server stays fast and a box without onnxruntime still boots.
        self.translation_service = (
            translate_service.TranslationService() if translate_service is not None else None
        )
        self._service: Optional[ServiceThread] = None
        self._backup_scheduler: Optional[DatabaseBackupScheduler] = None

    def start(self) -> None:
        handler = functools.partial(
            QuietStaticHandler,
            directory=str(self.html_path.parent),
            sync_state_store=self.sync_state_store,
            storage_backend=self.storage_backend,
            mini_auth_store=self.mini_auth_store,
            repair_task_store=self.repair_task_store,
            box_commit_lock=self.box_commit_lock,
            backup_manager=self.backup_manager,
            presence_store=self.presence_store,
            user_preference_store=self.user_preference_store,
            mcp_token_store=self.mcp_token_store,
            desktop_access_manager=self.desktop_access_manager,
            quark_state=self.quark_state,
            translation_service=self.translation_service,
            data_root=(self.backup_manager.data_root if self.backup_manager is not None
                       else getattr(self, "data_root", None)),
        )
        server = _InventoryHTTPServer((self.host, self.port), handler)
        self.port = int(server.server_port)
        self._service = ServiceThread(server, "ui-static")
        self._service.start()
        if self.backup_manager is not None:
            # Scheduled backups must feed the same auto-upload hook as manual
            # ones, otherwise "自动上传" silently never runs for timer backups.
            self._backup_scheduler = DatabaseBackupScheduler(
                self.backup_manager,
                after_backup=lambda result: _after_scheduled_backup_hook(
                    self.backup_manager, self.quark_state, result),
            )
            self._backup_scheduler.start()
        logging.info("UI static server listening on http://%s:%s", self.host, self.port)

    def stop(self) -> None:
        if self._backup_scheduler is not None:
            self._backup_scheduler.stop()
            self._backup_scheduler = None
        if self._service is not None:
            self._service.stop()
            self._service = None

    @property
    def url(self) -> str:
        quoted_name = urllib.parse.quote(self.html_path.name)
        try:
            stat = self.html_path.stat()
            version = f"{int(stat.st_mtime_ns)}-{int(stat.st_size)}"
        except OSError:
            version = str(int(time.time() * 1000))
        return f"http://{self.host}:{self.port}/{quoted_name}?v={version}"

def resolve_runtime_dir() -> pathlib.Path:
    if getattr(sys, "frozen", False) and hasattr(sys, "_MEIPASS"):
        return pathlib.Path(getattr(sys, "_MEIPASS"))
    return pathlib.Path(__file__).resolve().parent


def resolve_html_path(html_name: str) -> pathlib.Path:
    bundled = resolve_runtime_dir() / html_name
    if bundled.is_file():
        return bundled.resolve()

    candidate = pathlib.Path(html_name)
    if candidate.is_file():
        return candidate.resolve()

    raise FileNotFoundError(f"HTML file not found: {html_name}")


def resolve_icon_path(icon_name: str) -> Optional[pathlib.Path]:
    bundled = resolve_runtime_dir() / icon_name
    if bundled.is_file():
        return bundled.resolve()

    candidate = pathlib.Path(icon_name)
    if candidate.is_file():
        return candidate.resolve()

    return None


def parse_size(size_text: str) -> Tuple[int, int]:
    text = str(size_text or "").strip().lower()
    if "x" not in text:
        raise ValueError("Invalid size format, expected WIDTHxHEIGHT")
    left, right = text.split("x", 1)
    width = int(left)
    height = int(right)
    if width < 320 or height < 240:
        raise ValueError("Window size is too small")
    return width, height


def default_webview2_cache_dir() -> pathlib.Path:
    local = os.getenv("LOCALAPPDATA")
    base = pathlib.Path(local) if local else (pathlib.Path.home() / "AppData" / "Local")
    return base / "FreezerWebView2" / "UserData"


def ensure_writable_dir(path: pathlib.Path) -> bool:
    try:
        path.mkdir(parents=True, exist_ok=True)
        probe = path / ".write_probe"
        probe.write_text("ok", encoding="utf-8")
        probe.unlink(missing_ok=True)
        return True
    except OSError:
        return False


def resolve_cache_dir(preferred: pathlib.Path) -> pathlib.Path:
    if ensure_writable_dir(preferred):
        return preferred

    fallback = pathlib.Path(tempfile.gettempdir()) / "FreezerWebView2" / "UserData"
    if ensure_writable_dir(fallback):
        logging.warning("Cache dir unavailable, fallback to temp: %s", fallback)
        return fallback

    raise OSError(f"No writable cache directory: {preferred} / {fallback}")


def setup_file_logging(log_dir: pathlib.Path) -> None:
    try:
        log_path = log_dir / "launcher.log"
        fh = logging.FileHandler(log_path, encoding="utf-8")
        fh.setLevel(logging.INFO)
        fh.setFormatter(logging.Formatter("[%(asctime)s] %(levelname)s %(message)s"))
        logging.getLogger().addHandler(fh)
        logging.info("Launcher log file: %s", log_path)
    except Exception as exc:
        logging.debug("Cannot initialize file log: %s", exc)


def show_startup_error(title: str, message: str) -> None:
    """Show a visible error for the windowed build when startup cannot continue."""
    if not _HAS_WIN32:
        return
    try:
        user32 = ctypes.windll.user32
        user32.MessageBoxW.argtypes = [wintypes.HWND, ctypes.c_wchar_p, ctypes.c_wchar_p, wintypes.UINT]
        user32.MessageBoxW.restype = ctypes.c_int
        user32.MessageBoxW(None, str(message), str(title), MB_OK | MB_ICONERROR | MB_TOPMOST)
    except Exception:
        logging.debug("Cannot show startup error dialog", exc_info=True)


def set_app_user_model_id() -> None:
    if not _HAS_WIN32:
        return
    try:
        shell32 = ctypes.windll.shell32
        shell32.SetCurrentProcessExplicitAppUserModelID.argtypes = [ctypes.c_wchar_p]
        shell32.SetCurrentProcessExplicitAppUserModelID.restype = ctypes.c_long
        shell32.SetCurrentProcessExplicitAppUserModelID(ctypes.c_wchar_p(APP_USER_MODEL_ID))
    except Exception as exc:
        logging.debug("Set AppUserModelID failed: %s", exc)


class NativeWebView2Window:
    def __init__(self, dll_dir: pathlib.Path) -> None:
        if not _HAS_WIN32:
            raise RuntimeError("NativeWebView2Window is only available on Windows")
        self.dll_dir = dll_dir
        self.dll = self._load_dll(dll_dir)
        self.set_position = None
        self.set_client = None
        self._last_client_geometry: Optional[Tuple[int, int, int, int]] = None
        self._wndproc_callback = None
        self._original_wndproc = None
        self._subclassed_hwnd: Optional[int] = None
        self._icon_handles: list[int] = []
        self._close_requested = False
        self._close_wait_notified = False
        self._exit_requested = False
        self._in_tray = False
        self._tray_added = False
        self._tray_icon_data = None
        self._desktop_access_manager: Optional[DesktopAccessManager] = None
        self._sync_state_endpoint = ""
        self._close_prompt_title = "Freezer"
        self._bind_dll()

    @staticmethod
    def _load_dll(dll_dir: pathlib.Path) -> ctypes.CDLL:
        if hasattr(os, "add_dll_directory"):
            os.add_dll_directory(str(dll_dir))
        dll_path = dll_dir / "WebView2Window.dll"
        if not dll_path.is_file():
            raise FileNotFoundError(f"WebView2Window.dll not found: {dll_path}")
        return ctypes.CDLL(str(dll_path))

    def _bind_dll(self) -> None:
        self.set_title = self.dll.set_title
        self.set_size = self.dll.set_size
        self.set_navigation = self.dll.set_navigation
        self.set_icon = self.dll.set_icon
        self.set_memory = self.dll.set_memory
        self.get_window = self.dll.get_window
        self.build = self.dll.build
        self.destroy = self.dll.destroy
        if hasattr(self.dll, "set_position"):
            self.set_position = self.dll.set_position
        if hasattr(self.dll, "set_client"):
            self.set_client = self.dll.set_client

        self.set_title.argtypes = [ctypes.c_char_p]
        self.set_title.restype = None
        self.set_size.argtypes = [ctypes.c_int, ctypes.c_int]
        self.set_size.restype = None
        self.set_navigation.argtypes = [ctypes.c_char_p]
        self.set_navigation.restype = None
        self.set_icon.argtypes = [ctypes.c_char_p]
        self.set_icon.restype = None
        self.set_memory.argtypes = [ctypes.c_int]
        self.set_memory.restype = None
        self.get_window.argtypes = []
        self.get_window.restype = ctypes.c_void_p
        self.build.argtypes = []
        self.build.restype = None
        self.destroy.argtypes = []
        self.destroy.restype = None
        if self.set_position is not None:
            self.set_position.argtypes = [ctypes.c_int, ctypes.c_int]
            self.set_position.restype = None
        if self.set_client is not None:
            self.set_client.argtypes = [ctypes.c_int, ctypes.c_int, ctypes.c_int, ctypes.c_int]
            self.set_client.restype = None

    @staticmethod
    def _state_bool(value: object) -> bool:
        return bool(value)

    def _set_sync_state_endpoint(self, page_url: str) -> None:
        parsed = urllib.parse.urlsplit(str(page_url or ""))
        if parsed.scheme and parsed.netloc:
            self._sync_state_endpoint = f"{parsed.scheme}://{parsed.netloc}/api/client-sync-state"
        else:
            self._sync_state_endpoint = ""

    def _fetch_sync_state(self) -> Optional[dict]:
        if not self._sync_state_endpoint:
            return None
        req = urllib.request.Request(self._sync_state_endpoint, method="GET")
        try:
            with urllib.request.urlopen(req, timeout=1.2) as resp:
                text = resp.read().decode("utf-8", errors="replace")
        except Exception as exc:
            logging.debug("Cannot read client sync state: %s", exc)
            return None
        try:
            payload = json.loads(text)
        except json.JSONDecodeError:
            return None
        if not isinstance(payload, dict):
            return None
        state = payload.get("state")
        return state if isinstance(state, dict) else None

    def _is_sync_clear(self, state: Optional[dict]) -> bool:
        if not isinstance(state, dict):
            return False
        if not state.get("updatedAt"):
            return False
        initial_sync_pending = self._state_bool(state.get("initialSyncPending"))
        if initial_sync_pending:
            # Allow exit during initial required login/pull flow.
            return True
        dirty = self._state_bool(state.get("dirty"))
        push_timer = self._state_bool(state.get("pushTimerActive"))
        push_in_flight = self._state_bool(state.get("pushInFlight"))
        pull_in_flight = self._state_bool(state.get("pullInFlight"))

        if dirty:
            return False
        if push_timer:
            return False
        if push_in_flight:
            return False
        if pull_in_flight:
            return False
        return True

    def _show_wait_sync_message(self, hwnd: int) -> None:
        user32 = ctypes.windll.user32
        user32.MessageBoxW.argtypes = [wintypes.HWND, ctypes.c_wchar_p, ctypes.c_wchar_p, wintypes.UINT]
        user32.MessageBoxW.restype = ctypes.c_int
        text = "请等待同步完成。"
        user32.MessageBoxW(
            wintypes.HWND(hwnd),
            text,
            self._close_prompt_title,
            MB_OK | MB_ICONINFORMATION | MB_TOPMOST,
        )

    def _add_tray_icon(self, hwnd: int) -> bool:
        if self._tray_added or _NotifyIconDataW is None:
            return self._tray_added
        user32 = ctypes.windll.user32
        user32.Shell_NotifyIconW.argtypes = [wintypes.DWORD, ctypes.POINTER(_NotifyIconDataW)]
        user32.Shell_NotifyIconW.restype = wintypes.BOOL
        icon_handle = self._icon_handles[-1] if self._icon_handles else 0
        if not icon_handle:
            user32.LoadIconW.argtypes = [ctypes.c_void_p, ctypes.c_void_p]
            user32.LoadIconW.restype = ctypes.c_void_p
            icon_handle = int(user32.LoadIconW(None, ctypes.c_void_p(32512)) or 0)
        if not icon_handle:
            logging.warning("Cannot create tray icon because no icon handle is available")
            return False
        data = _NotifyIconDataW()
        data.cbSize = ctypes.sizeof(_NotifyIconDataW)
        data.hWnd = wintypes.HWND(hwnd)
        data.uID = 1
        data.uFlags = NIF_MESSAGE | NIF_ICON | NIF_TIP
        data.uCallbackMessage = WM_TRAYICON
        data.hIcon = ctypes.c_void_p(icon_handle)
        data.szTip = "Freezer"
        if not user32.Shell_NotifyIconW(NIM_ADD, ctypes.byref(data)):
            logging.warning("Shell_NotifyIconW(NIM_ADD) failed")
            return False
        self._tray_icon_data = data
        self._tray_added = True
        logging.info("Freezer window is now running in the system tray")
        return True

    def _remove_tray_icon(self) -> None:
        if not self._tray_added or _NotifyIconDataW is None:
            return
        try:
            user32 = ctypes.windll.user32
            user32.Shell_NotifyIconW.argtypes = [wintypes.DWORD, ctypes.POINTER(_NotifyIconDataW)]
            user32.Shell_NotifyIconW.restype = wintypes.BOOL
            user32.Shell_NotifyIconW(NIM_DELETE, ctypes.byref(self._tray_icon_data))
        except Exception:
            logging.debug("Cannot remove tray icon", exc_info=True)
        self._tray_added = False
        self._tray_icon_data = None

    def _show_from_tray(self, hwnd: int) -> None:
        user32 = ctypes.windll.user32
        user32.ShowWindow.argtypes = [wintypes.HWND, ctypes.c_int]
        user32.ShowWindow.restype = wintypes.BOOL
        user32.SetForegroundWindow.argtypes = [wintypes.HWND]
        user32.SetForegroundWindow.restype = wintypes.BOOL
        user32.ShowWindow(wintypes.HWND(hwnd), SW_RESTORE)
        user32.SetForegroundWindow(wintypes.HWND(hwnd))
        self._in_tray = False
        self._close_requested = False

    def _exit_from_tray(self, hwnd: int) -> None:
        self._exit_requested = True
        self._close_requested = False
        if self._desktop_access_manager is not None:
            self._desktop_access_manager.stop_all()
        self._remove_tray_icon()
        user32 = ctypes.windll.user32
        user32.DestroyWindow.argtypes = [wintypes.HWND]
        user32.DestroyWindow.restype = wintypes.BOOL
        user32.DestroyWindow(wintypes.HWND(hwnd))

    def _show_tray_menu(self, hwnd: int) -> None:
        user32 = ctypes.windll.user32
        user32.CreatePopupMenu.argtypes = []
        user32.CreatePopupMenu.restype = wintypes.HMENU
        user32.AppendMenuW.argtypes = [wintypes.HMENU, wintypes.UINT, ctypes.c_size_t, ctypes.c_wchar_p]
        user32.AppendMenuW.restype = wintypes.BOOL
        user32.GetCursorPos.argtypes = [ctypes.POINTER(wintypes.POINT)]
        user32.GetCursorPos.restype = wintypes.BOOL
        user32.SetForegroundWindow.argtypes = [wintypes.HWND]
        user32.SetForegroundWindow.restype = wintypes.BOOL
        user32.TrackPopupMenu.argtypes = [wintypes.HMENU, wintypes.UINT, ctypes.c_int, ctypes.c_int, ctypes.c_int, wintypes.HWND, ctypes.POINTER(wintypes.RECT)]
        user32.TrackPopupMenu.restype = ctypes.c_uint
        user32.DestroyMenu.argtypes = [wintypes.HMENU]
        user32.DestroyMenu.restype = wintypes.BOOL
        menu = user32.CreatePopupMenu()
        if not menu:
            return
        command = 0
        try:
            user32.AppendMenuW(menu, MF_STRING, 1001, "打开 Freezer")
            user32.AppendMenuW(menu, MF_STRING, 1002, "暂停外网访问")
            user32.AppendMenuW(menu, MF_STRING, 1003, "恢复外网访问")
            user32.AppendMenuW(menu, MF_SEPARATOR, 0, None)
            user32.AppendMenuW(menu, MF_STRING, 1004, "退出 Freezer")
            point = wintypes.POINT()
            user32.GetCursorPos(ctypes.byref(point))
            user32.SetForegroundWindow(wintypes.HWND(hwnd))
            command = int(user32.TrackPopupMenu(
                menu,
                TPM_LEFTALIGN | TPM_BOTTOMALIGN | TPM_NONOTIFY | TPM_RETURNCMD | TPM_RIGHTBUTTON,
                point.x,
                point.y,
                0,
                wintypes.HWND(hwnd),
                None,
            ) or 0)
        finally:
            user32.DestroyMenu(menu)
        if command == 1001:
            self._show_from_tray(hwnd)
        elif command == 1002:
            if self._desktop_access_manager is not None:
                self._desktop_access_manager.pause_all()
        elif command == 1003:
            if self._desktop_access_manager is not None:
                self._desktop_access_manager.resume_all()
        elif command == 1004:
            self._exit_from_tray(hwnd)

    def _enter_tray(self, hwnd: int) -> bool:
        if not self._add_tray_icon(hwnd):
            return False
        user32 = ctypes.windll.user32
        user32.ShowWindow.argtypes = [wintypes.HWND, ctypes.c_int]
        user32.ShowWindow.restype = wintypes.BOOL
        user32.ShowWindow(wintypes.HWND(hwnd), SW_HIDE)
        self._in_tray = True
        self._close_requested = False
        return True

    def _try_finalize_close(self, hwnd: int) -> None:
        state = self._fetch_sync_state()
        if self._is_sync_clear(state):
            logging.info("Client sync is clear, moving window to the system tray")
            if self._enter_tray(hwnd):
                self._close_wait_notified = False
            return

        if not self._close_wait_notified:
            logging.info("Close blocked while sync is pending; asking user to wait")
            self._show_wait_sync_message(hwnd)
            self._close_wait_notified = True

    def _wait_window(self) -> int:
        user32 = ctypes.windll.user32
        user32.IsWindow.argtypes = [wintypes.HWND]
        user32.IsWindow.restype = wintypes.BOOL

        for _ in range(500):
            hwnd = int(self.get_window() or 0)
            if hwnd and user32.IsWindow(hwnd):
                return hwnd
            time.sleep(0.01)
        raise RuntimeError("WebView2 window handle not available")

    @staticmethod
    def _get_client_geometry(hwnd: int) -> Optional[Tuple[int, int, int, int]]:
        user32 = ctypes.windll.user32

        window_rect = wintypes.RECT()
        if not user32.GetWindowRect(wintypes.HWND(hwnd), ctypes.byref(window_rect)):
            return None

        client_rect = wintypes.RECT()
        if not user32.GetClientRect(wintypes.HWND(hwnd), ctypes.byref(client_rect)):
            return None

        origin = wintypes.POINT(0, 0)
        if not user32.ClientToScreen(wintypes.HWND(hwnd), ctypes.byref(origin)):
            return None

        left = int(origin.x - window_rect.left)
        top = int(origin.y - window_rect.top)
        width = int(client_rect.right - client_rect.left)
        height = int(client_rect.bottom - client_rect.top)
        if width <= 0 or height <= 0:
            return None
        return left, top, width, height

    def _sync_client_geometry(self, hwnd: int) -> None:
        geometry = self._get_client_geometry(hwnd)
        if geometry is None or geometry == self._last_client_geometry:
            return

        left, top, width, height = geometry
        if self.set_position is not None:
            self.set_position(left, top)
        if self.set_client is not None:
            self.set_client(left, top, width, height)

        user32 = ctypes.windll.user32
        user32.SetWindowPos.argtypes = [
            wintypes.HWND,
            wintypes.HWND,
            ctypes.c_int,
            ctypes.c_int,
            ctypes.c_int,
            ctypes.c_int,
            wintypes.UINT,
        ]
        user32.SetWindowPos.restype = wintypes.BOOL
        user32.SetWindowPos(
            wintypes.HWND(hwnd),
            None,
            0,
            0,
            0,
            0,
            SWP_NOSIZE | SWP_NOMOVE | SWP_NOZORDER | SWP_NOACTIVATE | SWP_FRAMECHANGED,
        )
        self._last_client_geometry = geometry
        logging.info(
            "Synced WebView client geometry: left=%s top=%s width=%s height=%s",
            left,
            top,
            width,
            height,
        )

    def _install_standard_nc_frame(self, hwnd: int) -> None:
        if self._subclassed_hwnd == hwnd:
            return

        user32 = ctypes.windll.user32
        lresult = ctypes.c_longlong if ctypes.sizeof(ctypes.c_void_p) == 8 else ctypes.c_long
        wndproc_type = ctypes.WINFUNCTYPE(lresult, wintypes.HWND, wintypes.UINT, wintypes.WPARAM, wintypes.LPARAM)

        user32.GetWindowLongPtrW.argtypes = [wintypes.HWND, ctypes.c_int]
        user32.GetWindowLongPtrW.restype = ctypes.c_void_p
        user32.SetWindowLongPtrW.argtypes = [wintypes.HWND, ctypes.c_int, ctypes.c_void_p]
        user32.SetWindowLongPtrW.restype = ctypes.c_void_p
        user32.CallWindowProcW.argtypes = [ctypes.c_void_p, wintypes.HWND, wintypes.UINT, wintypes.WPARAM, wintypes.LPARAM]
        user32.CallWindowProcW.restype = lresult
        user32.DefWindowProcW.argtypes = [wintypes.HWND, wintypes.UINT, wintypes.WPARAM, wintypes.LPARAM]
        user32.DefWindowProcW.restype = lresult

        original = user32.GetWindowLongPtrW(wintypes.HWND(hwnd), GWLP_WNDPROC)
        if not original:
            logging.warning("GetWindowLongPtrW failed for hwnd=%s", hwnd)
            return

        @wndproc_type
        def _wndproc(window_handle: int, msg: int, wparam: int, lparam: int) -> int:
            if msg == WM_TRAYICON:
                event = int(lparam) & 0xFFFF
                if event == WM_RBUTTONUP:
                    self._show_tray_menu(int(window_handle))
                elif event == WM_LBUTTONDBLCLK:
                    self._show_from_tray(int(window_handle))
                return 0
            if msg == WM_CLOSE:
                if self._exit_requested:
                    return 0
                self._close_requested = True
                self._close_wait_notified = False
                return 0
            if msg in (WM_NCCALCSIZE, WM_NCHITTEST, WM_NCPAINT, WM_NCACTIVATE):
                return user32.DefWindowProcW(window_handle, msg, wparam, lparam)
            return user32.CallWindowProcW(original, window_handle, msg, wparam, lparam)

        result = user32.SetWindowLongPtrW(wintypes.HWND(hwnd), GWLP_WNDPROC, ctypes.cast(_wndproc, ctypes.c_void_p))
        if not result:
            logging.warning("SetWindowLongPtrW may have failed for hwnd=%s", hwnd)

        self._wndproc_callback = _wndproc
        self._original_wndproc = original
        self._subclassed_hwnd = hwnd
        self._last_client_geometry = None
        logging.info("Installed standard NC frame subclass on hwnd=%s", hwnd)
        self._sync_client_geometry(hwnd)

    def _restore_original_wndproc(self) -> None:
        if self._subclassed_hwnd is None or self._original_wndproc is None:
            return

        user32 = ctypes.windll.user32
        user32.IsWindow.argtypes = [wintypes.HWND]
        user32.IsWindow.restype = wintypes.BOOL
        user32.SetWindowLongPtrW.argtypes = [wintypes.HWND, ctypes.c_int, ctypes.c_void_p]
        user32.SetWindowLongPtrW.restype = ctypes.c_void_p

        hwnd = self._subclassed_hwnd
        if user32.IsWindow(wintypes.HWND(hwnd)):
            user32.SetWindowLongPtrW(wintypes.HWND(hwnd), GWLP_WNDPROC, ctypes.c_void_p(self._original_wndproc))
            logging.info("Restored original wndproc for hwnd=%s", hwnd)

        self._wndproc_callback = None
        self._original_wndproc = None
        self._subclassed_hwnd = None

    def _apply_window_icon(self, hwnd: int, icon_path: Optional[str]) -> None:
        if not icon_path:
            logging.info("No icon file resolved for native window")
            return

        user32 = ctypes.windll.user32
        user32.GetSystemMetrics.argtypes = [ctypes.c_int]
        user32.GetSystemMetrics.restype = ctypes.c_int
        user32.LoadImageW.argtypes = [
            ctypes.c_void_p,
            ctypes.c_wchar_p,
            wintypes.UINT,
            ctypes.c_int,
            ctypes.c_int,
            wintypes.UINT,
        ]
        user32.LoadImageW.restype = ctypes.c_void_p
        user32.SendMessageW.argtypes = [wintypes.HWND, wintypes.UINT, wintypes.WPARAM, wintypes.LPARAM]
        user32.SendMessageW.restype = ctypes.c_void_p

        small_width = user32.GetSystemMetrics(SM_CXSMICON)
        small_height = user32.GetSystemMetrics(SM_CYSMICON)
        big_width = user32.GetSystemMetrics(SM_CXICON)
        big_height = user32.GetSystemMetrics(SM_CYICON)

        big_icon = user32.LoadImageW(None, str(icon_path), IMAGE_ICON, big_width, big_height, LR_LOADFROMFILE)
        small_icon = user32.LoadImageW(None, str(icon_path), IMAGE_ICON, small_width, small_height, LR_LOADFROMFILE)

        applied = False
        if big_icon:
            user32.SendMessageW(wintypes.HWND(hwnd), WM_SETICON, ICON_BIG, big_icon)
            self._icon_handles.append(int(big_icon))
            applied = True
        if small_icon:
            user32.SendMessageW(wintypes.HWND(hwnd), WM_SETICON, ICON_SMALL, small_icon)
            self._icon_handles.append(int(small_icon))
            applied = True

        if applied:
            logging.info("Applied native window icon: %s", icon_path)
        else:
            logging.warning("Failed to load icon file for native window: %s", icon_path)

    def _destroy_window_icons(self) -> None:
        if not self._icon_handles:
            return

        user32 = ctypes.windll.user32
        user32.DestroyIcon.argtypes = [wintypes.HICON]
        user32.DestroyIcon.restype = wintypes.BOOL

        for handle in self._icon_handles:
            if handle:
                user32.DestroyIcon(wintypes.HICON(handle))
        self._icon_handles.clear()

    def _maximize_window(self, hwnd: int) -> None:
        user32 = ctypes.windll.user32
        user32.ShowWindow.argtypes = [wintypes.HWND, ctypes.c_int]
        user32.ShowWindow.restype = wintypes.BOOL
        user32.UpdateWindow.argtypes = [wintypes.HWND]
        user32.UpdateWindow.restype = wintypes.BOOL
        user32.ShowWindow(wintypes.HWND(hwnd), SW_MAXIMIZE)
        user32.UpdateWindow(wintypes.HWND(hwnd))
        self._last_client_geometry = None
        logging.info("Requested startup maximize for hwnd=%s", hwnd)

    def run(
        self,
        url: str,
        title: str,
        width: int,
        height: int,
        icon: Optional[str],
        memory_size: int,
        start_maximized: bool = True,
        desktop_access_manager: Optional[DesktopAccessManager] = None,
    ) -> int:
        ole32 = ctypes.windll.ole32
        user32 = ctypes.windll.user32
        self._desktop_access_manager = desktop_access_manager
        self._set_sync_state_endpoint(url)

        self.set_size(int(width), int(height))
        self.set_title(str(title).encode("utf-8"))
        self.set_navigation(str(url).encode("utf-8"))
        if icon:
            self.set_icon(str(icon).encode("utf-8"))
        if memory_size > 0:
            self.set_memory(int(memory_size))

        hr = ole32.OleInitialize(None)
        if hr not in (0, 1):
            logging.warning("OleInitialize returned HRESULT=%s", hr)

        try:
            self.build()
            hwnd = self._wait_window()
            logging.info("WebView2 hwnd=%s", hwnd)
            self._install_standard_nc_frame(hwnd)
            self._apply_window_icon(hwnd, icon)
            if start_maximized:
                self._maximize_window(hwnd)
            self._sync_client_geometry(hwnd)

            msg = wintypes.MSG()
            user32.PeekMessageW.argtypes = [
                ctypes.POINTER(wintypes.MSG),
                wintypes.HWND,
                wintypes.UINT,
                wintypes.UINT,
                wintypes.UINT,
            ]
            user32.PeekMessageW.restype = wintypes.BOOL
            user32.IsWindow.argtypes = [wintypes.HWND]
            user32.IsWindow.restype = wintypes.BOOL

            PM_REMOVE = 0x0001
            next_sync_at = 0.0
            while user32.IsWindow(hwnd):
                had_message = False
                while user32.PeekMessageW(ctypes.byref(msg), None, 0, 0, PM_REMOVE):
                    had_message = True
                    if msg.message == WM_QUIT:
                        continue
                    user32.TranslateMessage(ctypes.byref(msg))
                    user32.DispatchMessageW(ctypes.byref(msg))
                now = time.monotonic()
                if now >= next_sync_at:
                    self._sync_client_geometry(hwnd)
                    next_sync_at = now + 0.1
                if self._close_requested and not self._in_tray:
                    self._try_finalize_close(hwnd)
                if not had_message:
                    time.sleep(0.01)
        finally:
            try:
                self._remove_tray_icon()
            except Exception:
                logging.debug("Remove tray icon failed", exc_info=True)
            if self._desktop_access_manager is not None:
                try:
                    self._desktop_access_manager.stop_all()
                except Exception:
                    logging.debug("Stop desktop access connectors failed", exc_info=True)
            try:
                self._restore_original_wndproc()
            except Exception:
                logging.debug("Restore wndproc failed", exc_info=True)
            try:
                self.destroy()
            except Exception:
                pass
            try:
                self._destroy_window_icons()
            except Exception:
                logging.debug("Destroy window icons failed", exc_info=True)
            ole32.CoUninitialize()
        return 0


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(description="Freezer desktop app (WebView2Window)")
    parser.add_argument("--html", default="freezer-mobile.html", help="HTML UI file name or path")
    parser.add_argument("--title", default="Freezer", help="Window title")
    parser.add_argument("--size", default="1380x860", help="Window size, e.g. 1380x860")
    parser.add_argument("--icon", default="Freezer.ico", help="Window icon (.ico)")
    parser.add_argument("--memory-size", type=int, default=10 * 1024 * 1024, help="WebView memory size")
    parser.add_argument("--cache-dir", default=None, help="WebView2 user data folder (default: LOCALAPPDATA/FreezerWebView2/UserData)")
    parser.add_argument("--ui-host", default="127.0.0.1", help="Static UI host")
    parser.add_argument("--ui-port", type=int, default=DEFAULT_UI_PORT, help=f"Static UI port (default: {DEFAULT_UI_PORT})")
    parser.add_argument("--server-config", default=None, help="Optional server config JSON for mounted filesystem storage")
    maximize_group = parser.add_mutually_exclusive_group()
    maximize_group.add_argument("--start-maximized", dest="start_maximized", action="store_true", help="Start window maximized (default)")
    maximize_group.add_argument("--no-start-maximized", dest="start_maximized", action="store_false", help="Start in normal size")
    parser.set_defaults(start_maximized=True)
    parser.add_argument("--log-level", default="INFO", help="Logging level")
    return parser


def main() -> int:
    args = build_parser().parse_args()

    logging.basicConfig(
        level=getattr(logging, str(args.log_level).upper(), logging.INFO),
        format="[%(asctime)s] %(levelname)s %(message)s",
    )

    set_app_user_model_id()

    ui: Optional[UiStaticService] = None
    access_manager: Optional[DesktopAccessManager] = None

    try:
        width, height = parse_size(args.size)
        html_path = resolve_html_path(args.html)
        icon_path = resolve_icon_path(args.icon)

        requested_cache_dir = pathlib.Path(args.cache_dir).expanduser() if args.cache_dir else default_webview2_cache_dir()
        cache_dir = resolve_cache_dir(requested_cache_dir)
        setup_file_logging(cache_dir)

        os.environ["WEBVIEW2_USER_DATA_FOLDER"] = str(cache_dir)
        logging.info("WebView2 cache: %s", cache_dir)

        server_config_path = (
            pathlib.Path(args.server_config).expanduser()
            if args.server_config
            else ensure_standalone_server_config()
        )
        if _HAS_WIN32:
            access_manager = DesktopAccessManager(
                runtime_dir=resolve_runtime_dir(),
                state_dir=default_local_app_state_dir(),
                local_port=args.ui_port,
            )

        ui = UiStaticService(
            html_path=html_path,
            host=args.ui_host,
            port=args.ui_port,
            server_config_path=server_config_path,
            desktop_access_manager=access_manager,
        )
        ui.start()
        if access_manager is not None:
            access_manager.set_local_port(ui.port)
            access_manager.start_enabled()

        logging.info("Loading UI: %s", ui.url)
        app = NativeWebView2Window(resolve_runtime_dir())
        return app.run(
            url=ui.url,
            title=args.title,
            width=width,
            height=height,
            icon=str(icon_path) if icon_path else None,
            memory_size=args.memory_size,
            start_maximized=bool(args.start_maximized),
            desktop_access_manager=access_manager,
        )
    except OSError as exc:
        logging.error("Failed to start local services: %s", exc)
        win_error = getattr(exc, "winerror", None)
        errno_value = getattr(exc, "errno", None)
        if win_error in (10013, 10048) or errno_value in (48, 98, 10048):
            message = (
                f"端口 {args.ui_port} 已被其他程序占用。\n"
                "请关闭已运行的 Freezer，或先释放该端口后再启动。"
            )
            logging.error("WinError 10013: %s", message.replace("\n", " "))
        else:
            message = f"Freezer 无法启动本地服务：\n{exc}"
        show_startup_error("Freezer 启动失败", message)
        return 1
    except (FileNotFoundError, ValueError, RuntimeError) as exc:
        logging.error(str(exc))
        show_startup_error("Freezer 启动失败", f"Freezer 无法启动：\n{exc}")
        return 1
    finally:
        if access_manager is not None:
            with contextlib.suppress(Exception):
                access_manager.stop_all()
        if ui is not None:
            ui.stop()


if __name__ == "__main__":
    sys.exit(main())
