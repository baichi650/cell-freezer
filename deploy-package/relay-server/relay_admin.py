#!/usr/bin/env python3
"""Small, dependency-free relay pairing service for Freezer desktop clients."""

from __future__ import annotations

import hashlib
import json
import os
import pathlib
import secrets
import threading
import time
import urllib.parse
import calendar
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from typing import Any, Dict, Optional


def now() -> int:
    return int(time.time())


def iso(timestamp: Optional[int] = None) -> str:
    return time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime(timestamp or now()))


def sha256(value: object) -> str:
    return hashlib.sha256(str(value or "").encode("utf-8")).hexdigest()


def env_text(name: str, default: str = "") -> str:
    return str(os.getenv(name) or default).strip()


def normalize_url(value: object) -> str:
    text = str(value or "").strip().rstrip("/")
    parsed = urllib.parse.urlsplit(text)
    if parsed.scheme not in {"http", "https"} or not parsed.hostname or parsed.username or parsed.password:
        return ""
    try:
        parsed.port
    except ValueError:
        return ""
    return text


class PairingStore:
    def __init__(self, path: pathlib.Path) -> None:
        self.path = path
        self.lock = threading.RLock()
        self.rows: Dict[str, Dict[str, Any]] = {}
        self._load()

    def _load(self) -> None:
        try:
            raw = json.loads(self.path.read_text(encoding="utf-8")) if self.path.is_file() else {}
        except Exception:
            raw = {}
        rows = raw.get("devices") if isinstance(raw, dict) else []
        if isinstance(rows, list):
            for row in rows:
                if isinstance(row, dict) and str(row.get("deviceId") or "").strip():
                    self.rows[str(row["deviceId"])] = dict(row)

    def _save_locked(self) -> None:
        self.path.parent.mkdir(parents=True, exist_ok=True)
        temp = self.path.with_suffix(self.path.suffix + ".tmp")
        temp.write_text(json.dumps({"schema": "freezer-relay-v1", "devices": list(self.rows.values())}, ensure_ascii=False, indent=2), encoding="utf-8")
        os.replace(temp, self.path)

    def create_code(self, device_label: object, public_url: object, ttl_minutes: object) -> Dict[str, Any]:
        label = str(device_label or "Freezer desktop").strip()[:120] or "Freezer desktop"
        requested_url = normalize_url(public_url)
        try:
            ttl = min(60, max(1, int(ttl_minutes or 10)))
        except (TypeError, ValueError):
            ttl = 10
        device_id = "device-" + secrets.token_hex(5)
        code = "frpair_" + secrets.token_urlsafe(18)
        base_domain = env_text("RELAY_BASE_DOMAIN")
        default_url = "https://" + device_id + "." + base_domain if base_domain else ""
        row = {
            "deviceId": device_id,
            "deviceLabel": label,
            "publicUrl": requested_url or default_url,
            "pairingCodeHash": sha256(code),
            "pairingCodeCreatedAt": iso(),
            "pairingCodeExpiresAt": iso(now() + ttl * 60),
            "pairedAt": "",
            "lastSeenAt": "",
            "revoked": False,
            "proxyName": "freezer-" + device_id,
        }
        with self.lock:
            self.rows[device_id] = row
            self._save_locked()
        return {
            "code": code,
            "deviceId": device_id,
            "deviceLabel": label,
            "publicUrl": row["publicUrl"],
            "expiresAt": row["pairingCodeExpiresAt"],
        }

    def exchange(self, code: object, requested_url: object) -> Optional[Dict[str, Any]]:
        digest = sha256(str(code or "").strip())
        server_addr = env_text("RELAY_FRP_SERVER_ADDR")
        auth_token = env_text("RELAY_FRP_AUTH_TOKEN")
        if not server_addr or not auth_token:
            return None
        target: Optional[Dict[str, Any]] = None
        with self.lock:
            for row in self.rows.values():
                if row.get("pairingCodeHash") != digest or row.get("revoked"):
                    continue
                try:
                    expires_at = calendar.timegm(time.strptime(str(row.get("pairingCodeExpiresAt") or ""), "%Y-%m-%dT%H:%M:%SZ"))
                except (TypeError, ValueError, OverflowError):
                    expires_at = 0
                if row.get("pairedAt") or expires_at <= now():
                    return None
                clean_url = normalize_url(requested_url) or normalize_url(row.get("publicUrl"))
                if not clean_url:
                    base_domain = env_text("RELAY_BASE_DOMAIN")
                    clean_url = "https://" + str(row.get("deviceId")) + "." + base_domain if base_domain else ""
                row["publicUrl"] = clean_url
                row["pairedAt"] = iso()
                row["lastSeenAt"] = iso()
                self._save_locked()
                target = dict(row)
                break
        if target is None:
            return None
        try:
            server_port = max(1, int(env_text("RELAY_FRP_SERVER_PORT", "7000")))
        except ValueError:
            server_port = 7000
        return {
            "ok": True,
            "clientConfig": {
                "serverAddr": server_addr,
                "serverPort": server_port,
                "authToken": auth_token,
                "deviceId": target["deviceId"],
                "proxyName": target["proxyName"],
                "publicUrl": target["publicUrl"],
            },
        }

    def public_devices(self) -> list[Dict[str, Any]]:
        with self.lock:
            return [
                {
                    "deviceId": row.get("deviceId"),
                    "deviceLabel": row.get("deviceLabel"),
                    "publicUrl": row.get("publicUrl"),
                    "pairedAt": row.get("pairedAt"),
                    "lastSeenAt": row.get("lastSeenAt"),
                    "revoked": bool(row.get("revoked")),
                }
                for row in self.rows.values()
            ]

    def revoke(self, device_id: str) -> bool:
        with self.lock:
            row = self.rows.get(device_id)
            if not row:
                return False
            row["revoked"] = True
            self._save_locked()
            return True


class RelayHandler(BaseHTTPRequestHandler):
    store: PairingStore
    admin_token: str

    def log_message(self, fmt: str, *args: object) -> None:
        # Never log request bodies or Authorization headers: pairing responses contain a client secret.
        print("relay-admin: " + fmt % args, flush=True)

    def _write(self, status: int, payload: Dict[str, Any]) -> None:
        data = json.dumps(payload, ensure_ascii=False).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Cache-Control", "no-store")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def _body(self) -> Dict[str, Any]:
        try:
            length = min(1024 * 1024, max(0, int(self.headers.get("Content-Length", "0"))))
            raw = self.rfile.read(length) if length else b"{}"
            value = json.loads(raw.decode("utf-8"))
            return value if isinstance(value, dict) else {}
        except Exception:
            return {}

    def _admin(self) -> bool:
        if not self.admin_token:
            self._write(503, {"ok": False, "message": "RELAY_ADMIN_TOKEN is not configured"})
            return False
        auth = str(self.headers.get("Authorization") or "")
        if not auth.lower().startswith("bearer ") or not secrets.compare_digest(auth[7:].strip(), self.admin_token):
            self._write(401, {"ok": False, "message": "Unauthorized"})
            return False
        return True

    def do_GET(self) -> None:
        path = urllib.parse.urlsplit(self.path).path
        if path == "/api/health":
            self._write(200, {"ok": True, "service": "freezer-relay-admin", "frps": bool(env_text("RELAY_FRP_SERVER_ADDR"))})
            return
        if path == "/api/devices":
            if self._admin():
                self._write(200, {"ok": True, "devices": self.store.public_devices()})
            return
        if path == "/" or path == "/index.html":
            self._write_html(ADMIN_HTML)
            return
        self._write(404, {"ok": False, "message": "Not Found"})

    def _write_html(self, content: str) -> None:
        data = content.encode("utf-8")
        self.send_response(200)
        self.send_header("Content-Type", "text/html; charset=utf-8")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def do_POST(self) -> None:
        path = urllib.parse.urlsplit(self.path).path
        body = self._body()
        if path == "/api/pair":
            result = self.store.exchange(body.get("pairingCode"), body.get("publicUrl"))
            if not result:
                self._write(401, {"ok": False, "message": "Pairing code is invalid, expired, or already used"})
            else:
                self._write(200, result)
            return
        if path == "/api/pairing-codes":
            if not self._admin():
                return
            result = self.store.create_code(body.get("deviceLabel"), body.get("publicUrl"), body.get("expiresMinutes"))
            self._write(201, {"ok": True, "pairing": result})
            return
        if path.startswith("/api/devices/") and path.endswith("/revoke"):
            if not self._admin():
                return
            device_id = path[len("/api/devices/") : -len("/revoke")].strip("/")
            revoked = self.store.revoke(device_id)
            self._write(200 if revoked else 404, {"ok": revoked})
            return
        self._write(404, {"ok": False, "message": "Not Found"})


ADMIN_HTML = r"""<!doctype html>
<html lang="zh-CN"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><title>Freezer Relay Admin</title>
<style>body{margin:0;background:#f5f5f7;color:#1d1d1f;font:14px system-ui,-apple-system,sans-serif}main{max-width:760px;margin:40px auto;padding:0 18px}section{background:#fff;border:1px solid #d2d2d7;border-radius:10px;padding:18px;margin:14px 0}h1{font-size:26px;margin:0 0 24px}h2{font-size:16px;margin:0 0 14px}label{display:block;color:#515154;font-size:12px;font-weight:600;margin:10px 0 5px}input,button{font:inherit;box-sizing:border-box}input{width:100%;padding:9px;border:1px solid #d2d2d7;border-radius:7px}button{border:1px solid #0066cc;border-radius:7px;background:#0066cc;color:white;padding:8px 13px;cursor:pointer;margin-top:12px}button.secondary{background:white;color:#0066cc}.row{display:flex;gap:8px;align-items:end}.row>div{flex:1}.message{margin-top:12px;white-space:pre-wrap;color:#515154}.code{font:14px ui-monospace,monospace;background:#f5f5f7;padding:12px;overflow-wrap:anywhere}.device{border-top:1px solid #e5e5ea;padding:12px 0}.device:first-child{border-top:0}.muted{color:#6e6e73;font-size:12px}</style></head>
<body><main><h1>Freezer Relay Admin</h1><section><h2>管理员登录</h2><label for="token">Relay admin token</label><input id="token" type="password" autocomplete="current-password"><button onclick="loadDevices()">加载设备</button></section>
<section><h2>生成一次性配对码</h2><label for="label">设备名称</label><input id="label" placeholder="Freezer desktop"><label for="url">公网地址（可选）</label><input id="url" placeholder="https://device.example.com"><button onclick="createPairing()">生成配对码</button><div id="pairing"></div><div id="message" class="message"></div></section>
<section><h2>已配对设备</h2><div id="devices" class="muted">尚未加载</div></section></main>
<script>const token=()=>document.getElementById('token').value.trim();const api=async(path,method='GET',body)=>{const o={method,headers:{Authorization:'Bearer '+token(),'Content-Type':'application/json'}};if(body)o.body=JSON.stringify(body);const r=await fetch(path,o);const d=await r.json().catch(()=>({}));if(!r.ok)throw Error(d.message||('HTTP '+r.status));return d};const msg=x=>document.getElementById('message').textContent=x||'';async function createPairing(){try{const d=await api('/api/pairing-codes','POST',{deviceLabel:document.getElementById('label').value,publicUrl:document.getElementById('url').value,expiresMinutes:10});document.getElementById('pairing').innerHTML='<p class="code">'+d.pairing.code+'</p><p class="muted">'+d.pairing.deviceId+' · '+d.pairing.expiresAt+'</p>';msg('配对码只显示这一次，请立即复制到 Freezer。')}catch(e){msg(e.message)}}async function loadDevices(){try{const d=await api('/api/devices');document.getElementById('devices').innerHTML=d.devices.map(x=>'<div class="device"><strong>'+x.deviceLabel+'</strong><div class="muted">'+x.deviceId+' · '+(x.publicUrl||'')+' · '+(x.pairedAt?'已配对':'等待配对')+'</div><button class="secondary" onclick="revoke(\''+x.deviceId+'\')">撤销</button></div>').join('')||'暂无设备';msg('')}catch(e){msg(e.message)}}async function revoke(id){try{await api('/api/devices/'+encodeURIComponent(id)+'/revoke','POST');await loadDevices()}catch(e){msg(e.message)}}</script></body></html>"""


def main() -> int:
    data_dir = pathlib.Path(env_text("RELAY_DATA_DIR", "/data")).expanduser().resolve()
    store = PairingStore(data_dir / "pairings.json")
    handler = RelayHandler
    handler.store = store
    handler.admin_token = env_text("RELAY_ADMIN_TOKEN")
    host = env_text("RELAY_LISTEN_HOST", "0.0.0.0")
    try:
        port = max(1, int(env_text("RELAY_LISTEN_PORT", "8081")))
    except ValueError:
        port = 8081
    server = ThreadingHTTPServer((host, port), handler)
    print(f"relay-admin listening on {host}:{port}", flush=True)
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        server.shutdown()
        server.server_close()
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
