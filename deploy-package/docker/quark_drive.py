#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
quark_drive.py —— 夸克网盘直传（上传备份用）

移植自 tcia-monitor-v2.5.2/server/quark_push.py 的 QuarkUploader，保留其
全部踩坑修复，裁掉与 TCIA 数据集强绑定的部分（stage/failed 批目录、
done.tsv 台账、限速器、面板状态文件）。

保留的关键修复（都是从真实事故里定位出来的，不能丢）：
  1. `find_child` 只以「本页没有返回条目」作为翻页终止条件。
     夸克的 file/sort 在 _fetch_total=1 下对部分账号返回空 metadata，
     旧写法 `page*size>=total` 会让 total=0 从而第一页就 break ——
     目标在第 101 项之后永远找不到，进而重复 mkdir 同名目录，
     服务端报 code=23008，上传静默失败。
  2. `mkdir` 必须带 `dir_init_lock: True`，否则并发首建同名目录报 23008。
  3. 分片必须串行：先 auth 再 PUT，绝不并发（否则 PartNotSequential）。
  4. OSS 签名里的 UA 必须与 x-oss-user-agent 逐字一致，且时间用 RFC1123。
  5. 秒传命中（pre.finish === true）时只需 finish，不传分片。

依赖：仅 Python3 标准库（容器内无 node、无浏览器）。
"""

from __future__ import annotations

import base64
import hashlib
import json
import re
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path
from typing import Any, Dict, List, Optional, Tuple

API = "https://drive-pc.quark.cn/1/clouddrive"
Q = "pr=ucpro&fr=pc&uc_param_str="

#: 参与 OSS 签名的固定 UA（服务端校验，必须逐字一致）
OSS_UA = "aliyun-sdk-js/6.6.1 Chrome 98.0.4758.80 on Windows 10 64-bit"
UA = ("Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
      "(KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36")

#: 登录态必需字段
LOGIN_KEYS = ("__pus", "__puus", "__kp", "__kps")

MIME_MAP = {
    ".json": "application/json",
    ".zip": "application/zip",
    ".gz": "application/gzip",
    ".txt": "text/plain",
    ".csv": "text/csv",
    ".tsv": "text/tab-separated-values",
    ".xlsx": "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
}

_WDAY = ("Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun")
_MON = ("Jan", "Feb", "Mar", "Apr", "May", "Jun",
        "Jul", "Aug", "Sep", "Oct", "Nov", "Dec")

PART_TIMEOUT = 300

#: 十六进制哈希字面量（md5/sha1 的合法性判定）
_HEX_RE = re.compile(r"^[0-9a-f]+$")


class QuarkError(RuntimeError):
    def __init__(self, message: str, retryable: bool = True,
                 code: Optional[int] = None, auth: Optional[bool] = None) -> None:
        super().__init__(message)
        self.retryable = retryable
        #: HTTP status when the failure came from an HTTP layer (401/403 = auth)
        self.code = code
        #: Explicit auth verdict when the caller can tell session from signature.
        self._auth = auth

    @property
    def is_auth(self) -> bool:
        if self._auth is not None:
            return bool(self._auth)
        return self.code in (401, 403)


# ---------------------------------------------------------------- 错误脱敏
#: 这些模式会把 Cookie / 签名 / 回调票据从错误文本里抹掉。上传失败原因会
#: 进状态接口、日志和 UI，绝不能带出可重放的凭证。
_REDACT_PATTERNS: Tuple[Tuple["re.Pattern[str]", str], ...] = (
    (re.compile(r"(?i)\b(__pus|__puus|__kp|__kps)\s*=\s*[^;\s&\"']+"), r"\1=***"),
    (re.compile(r"(?i)\b(cookie|set-cookie)\b\s*[:=]\s*[^\r\n]+"), r"\1: ***"),
    (re.compile(r"(?i)\bauthorization\b\s*[:=]\s*[^\r\n,}]+"), "authorization: ***"),
    (re.compile(r"(?i)\bx-oss-callback\s*[:=]\s*[A-Za-z0-9+/=]+"), "x-oss-callback: ***"),
    (re.compile(r"\"?\b(Signature|OSSAccessKeyId|security-token|auth_key|authKey|"
                r"upload_id|uploadId|task_id|obj_key|objKey|ticket)\b\"?\s*[:=]\s*"
                r"\"?[^&\s\",}]*\"?"),
     r"\1=***"),
    # 裸 base64/blob 片段（签名、回调体）一律折叠
    (re.compile(r"[A-Za-z0-9+/]{64,}={0,2}"), "***"),
)


def redact_text(value: Any, limit: int = 300) -> str:
    """Return a safe, bounded description of an error for logs/API/UI."""
    text = str(value if value is not None else "")
    for pattern, replacement in _REDACT_PATTERNS:
        text = pattern.sub(replacement, text)
    text = " ".join(text.split())
    if limit and len(text) > limit:
        text = text[: max(0, limit - 1)] + "…"
    return text


_XML_TAG = re.compile(r"<[^>]{0,400}>")
#: Thing that look like credentials regardless of the field they appear in.
_TOKEN_LIKE = (
    (re.compile(r"\beyJ[A-Za-z0-9_-]{4,}\.[A-Za-z0-9_-]{4,}\.[A-Za-z0-9_-]{4,}"), "***"),
    (re.compile(r"(?i)\b(bearer|basic)\s+[A-Za-z0-9._~+/=-]{6,}"), r"\1 ***"),
    (re.compile(r"\b[A-Za-z0-9_-]{32,}\b"), "***"),
)


def _scrub_free_text(text: str) -> str:
    """Remove token-shaped substrings from arbitrary (non-XML) error text."""
    out = str(text)
    for pattern, replacement in _TOKEN_LIKE:
        out = pattern.sub(replacement, out)
    return redact_text(out, 120)


def summarize_http_body(body: Any, limit: int = 160) -> str:
    """Reduce an OSS/HTTP error body to a safe, structured summary.

    Raw XML/JSON bodies must never reach the status payload, the logs or the UI:
    they can carry request ids, internal host ids and echoed credentials.  Keep
    only the machine-readable error code/message when they can be found, and
    scrub token-shaped text even then.
    """
    text = body or b""
    if isinstance(text, (bytes, bytearray)):
        text = text.decode("utf-8", "replace")
    text = str(text)
    parts = []
    for tag in ("Code", "Message"):
        match = re.search(r"<%s>\s*(.*?)\s*</%s>" % (tag, tag), text, re.S)
        if match:
            parts.append("%s=%s" % (tag, _scrub_free_text(match.group(1))))
    if not parts:
        for key in ("code", "message", "error", "error_description"):
            match = re.search(r'"%s"\s*:\s*"([^"]{0,200})"' % key, text)
            if match:
                parts.append("%s=%s" % (key, _scrub_free_text(match.group(1))))
    if not parts:
        # Unrecognisable structure: report only the size, never the content.
        parts.append("%d bytes (内容已省略)" % len(text))
    return redact_text(_XML_TAG.sub(" ", " ".join(parts)), limit) or "无法解析的响应"


def classify_error(exc: BaseException, phase: str = "") -> Dict[str, Any]:
    """Map an exception to a redacted, UI-safe stage + reason.

    ``phase`` is the pipeline stage the caller knows about (准备/上传/校验);
    the returned ``reason`` never contains credentials or raw HTTP bodies.
    """
    if isinstance(exc, QuarkError):
        retryable = bool(exc.retryable)
        auth = exc.is_auth
        reason = redact_text(exc, 200)
    else:
        retryable = True
        auth = False
        reason = redact_text("%s: %s" % (type(exc).__name__, exc), 200)
    if auth:
        retryable = False
        reason = "网盘登录状态已失效（401/403），请重新扫码登录"
    elif "HTTP 401" in reason or "HTTP 403" in reason:
        # An OSS-layer rejection (e.g. SignatureDoesNotMatch) is a hard failure
        # but NOT a session problem: re-scanning the QR code would not fix it.
        retryable = False
        reason = "网盘对象存储拒绝了请求（权限/签名类错误），未改动登录状态"
    return {
        "phase": phase or "上传",
        "auth": auth,
        "retryable": retryable,
        "reason": reason,
    }


# ---------------------------------------------------------------- 工具函数

def http_date(ts: Optional[float] = None) -> str:
    """RFC1123 日期；手写星期/月份数组，不依赖 locale。"""
    t = time.gmtime(ts if ts is not None else time.time())
    return "%s, %02d %s %04d %02d:%02d:%02d GMT" % (
        _WDAY[t.tm_wday], t.tm_mday, _MON[t.tm_mon - 1], t.tm_year,
        t.tm_hour, t.tm_min, t.tm_sec)


def guess_mime(path: Any) -> str:
    return MIME_MAP.get(Path(path).suffix.lower(), "application/octet-stream")


def split_path(p: Any) -> list:
    raw = str(p or "").replace("\\", "/").split("/")
    return [x.strip() for x in raw if x.strip() and x.strip() not in (".", "..")]


def _b64_md5(data: bytes) -> str:
    return base64.b64encode(hashlib.md5(data).digest()).decode("ascii")


def file_hashes(path: Any, chunk: int = 1 << 20) -> Dict[str, str]:
    """一次读盘同时算 md5 与 sha1（夸克 upload/pre 两个都要）。"""
    m = hashlib.md5()
    s = hashlib.sha1()
    with open(path, "rb") as f:
        while True:
            b = f.read(chunk)
            if not b:
                break
            m.update(b)
            s.update(b)
    return {"md5": m.hexdigest(), "sha1": s.hexdigest()}


def cookie_has_login(cookie: Any) -> Tuple[bool, str]:
    text = (cookie or "").strip()
    if not text:
        return False, "未配置夸克 Cookie"
    missing = [k for k in LOGIN_KEYS if k not in text]
    if missing:
        return False, "Cookie 缺少字段: %s" % ", ".join(missing)
    return True, "ok"


# ---------------------------------------------------------------- 上传器

class QuarkUploader:
    """夸克直传。线程安全（目录 fid 缓存 + 解析锁）。"""

    def __init__(self, cookie: str, root_dir: str = "FreezerBackup",
                 timeout: float = 120, progress=None) -> None:
        self.cookie = (cookie or "").strip()
        self.root_dir = "/".join(split_path(root_dir))
        self.timeout = float(timeout)
        self.progress = progress        # callable(sent:int, total:int) 或 None
        self._dir_cache: Dict[str, str] = {}
        self._root_fid: Optional[str] = None
        self._dirlock = threading.RLock()
        #: resolved local path -> {"md5","sha1"} computed during put_file
        self._local_hashes: Dict[str, Dict[str, str]] = {}

    # ------------------------------------------------------------ 基础请求
    def _headers(self, extra: Optional[Dict[str, str]] = None) -> Dict[str, str]:
        h = {
            "accept": "application/json, text/plain, */*",
            "accept-language": "zh-CN,zh;q=0.9",
            "cookie": self.cookie,
            "origin": "https://pan.quark.cn",
            "referer": "https://pan.quark.cn/",
            "user-agent": UA,
        }
        if extra:
            h.update(extra)
        return h

    @staticmethod
    def _code(r: Any) -> Optional[int]:
        try:
            return int((r or {}).get("code"))
        except (TypeError, ValueError):
            return None

    def call(self, path: str, body: Optional[Any] = None, method: str = "POST",
             extra: Optional[Dict[str, str]] = None,
             timeout: Optional[float] = None, retries: int = 3) -> Dict[str, Any]:
        url = path if path.startswith("http") else (
            "%s/%s?%s" % (API, path.lstrip("/"), Q))
        if body is None and method == "POST":
            method = "GET"
        data = json.dumps(body).encode("utf-8") if body is not None else None
        h = self._headers(extra)
        if data is not None:
            h["content-type"] = "application/json"
        last: Optional[QuarkError] = None
        for attempt in range(max(1, retries)):
            try:
                req = urllib.request.Request(url, data=data, headers=h, method=method)
                with urllib.request.urlopen(req, timeout=timeout or self.timeout) as r:
                    raw = r.read()
                return json.loads(raw.decode("utf-8"))
            except urllib.error.HTTPError as e:
                txt = e.read().decode("utf-8", "replace") if hasattr(e, "read") else ""
                try:
                    j = json.loads(txt)
                    j["_http"] = e.code
                    if e.code in (401, 403):
                        # Auth failure: retrying with the same cookie cannot help.
                        raise QuarkError("网盘登录状态已失效（HTTP %s）" % e.code,
                                         retryable=False, code=e.code)
                    return j
                except QuarkError:
                    raise
                except Exception:
                    last = QuarkError(
                        "HTTP %s: %s" % (e.code, summarize_http_body(txt)),
                        retryable=e.code >= 500 or e.code == 429, code=e.code)
                    if not last.retryable:
                        raise last
            except QuarkError:
                raise
            except Exception as e:
                last = QuarkError("%s: %s" % (type(e).__name__, redact_text(e, 200)),
                                  retryable=True)
            if attempt < retries - 1:
                time.sleep(1.5 * (attempt + 1))
        raise last or QuarkError("请求失败")

    def _must_ok(self, r: Any, what: str, retryable: bool = True) -> Dict[str, Any]:
        c = self._code(r)
        http = (r or {}).get("_http")
        if c == 0:
            return (r or {}).get("data") or {}
        if http in (401, 403) or c in (31001, 31023):
            raise QuarkError("%s 失败：登录状态可能已失效（code=%s）" % (what, c),
                             retryable=False, code=http or 401)
        raise QuarkError("%s 失败 code=%s msg=%s" % (
            what, c, redact_text((r or {}).get("message"), 120)), retryable=retryable)

    def _oss_request(self, method: str, url: str, data: Optional[bytes] = None,
                     headers: Optional[Dict[str, str]] = None,
                     timeout: Optional[float] = None):
        h = dict(headers or {})
        req = urllib.request.Request(url, data=data, headers=h, method=method)
        try:
            with urllib.request.urlopen(req, timeout=timeout or self.timeout) as r:
                return r.status, dict(r.headers), r.read()
        except urllib.error.HTTPError as e:
            body = e.read() if hasattr(e, "read") else b""
            return e.code, dict(e.headers or {}), body

    # ------------------------------------------------------------ 可用性
    def available(self) -> Tuple[bool, str]:
        return cookie_has_login(self.cookie)

    def capacity(self) -> Dict[str, Any]:
        r = self.call("member?" + Q + "&_ch=home&fetch_share=true&fetch_shop=true"
                      "&fetch_subscribe=true", method="GET")
        d = self._must_ok(r, "容量查询")
        total = d.get("total_capacity") or 0
        used = d.get("use_capacity") or 0
        return {
            "total_gib": round(float(total) / 1024 ** 3, 2),
            "used_gib": round(float(used) / 1024 ** 3, 2),
            "percent": round(float(used) / float(total) * 100, 2) if total else None,
            "nickname": ((d.get("member_info") or {}).get("nickname")
                         or d.get("nickname") or ""),
        }

    # ------------------------------------------------------------ 目录
    def list_dir(self, pdir_fid: str = "0", page: int = 1, size: int = 100):
        q = urllib.parse.urlencode({
            "pr": "ucpro", "fr": "pc", "uc_param_str": "",
            "pdir_fid": str(pdir_fid),
            "_page": str(page), "_size": str(size),
            "_fetch_total": "1",
            "_sort": "file_type:asc,updated_at:desc",
        })
        r = self.call("file/sort?" + q, method="GET")
        d = self._must_ok(r, "列目录")
        return (d.get("list") or []), (d.get("_metadata") or d.get("metadata") or {})

    def find_child(self, pdir_fid: str, name: str) -> Optional[Dict[str, Any]]:
        """按名字在目录内找子项，翻完所有页。

        终止条件只看「本页没有返回条目」。total 仅在有效时才用来提前收尾 ——
        绝不能因为 metadata 为空（total=0）就在第一页 break，那会让第 101 项
        之后的目标永远找不到，进而重复 mkdir 触发 23008。
        """
        page, size = 1, 100
        while page <= 200:
            items, meta = self.list_dir(pdir_fid, page=page, size=size)
            if not items:
                break
            for it in items:
                if it.get("file_name") == name:
                    return it
            total = int(meta.get("_total") or meta.get("total") or 0)
            if total and page * size >= total:
                break
            if len(items) < size:
                break
            page += 1
        return None

    def mkdir(self, name: str, pdir_fid: str = "0") -> str:
        """建目录。dir_init_lock 必须为 True，否则并发首建同名目录报 23008。"""
        r = self.call("file", {
            "pdir_fid": str(pdir_fid),
            "file_name": name,
            "dir_path": "",
            "dir_init_lock": True,
        })
        c = self._code(r)
        if c == 0:
            fid = ((r or {}).get("data") or {}).get("fid")
            if fid:
                return fid
        found = self.find_child(pdir_fid, name)
        if found and found.get("fid"):
            return found["fid"]
        raise QuarkError("mkdir 失败 code=%s msg=%s" % (c, (r or {}).get("message")))

    def ensure_dir(self, rel_path: Any) -> str:
        rel_path = str(rel_path or "").strip("/").replace("\\", "/")
        if not rel_path:
            return self.root_fid()
        with self._dirlock:
            if rel_path in self._dir_cache:
                return self._dir_cache[rel_path]
            cur = self.root_fid()
            acc: list = []
            for name in [p for p in rel_path.split("/") if p]:
                acc.append(name)
                key = "/".join(acc)
                if key in self._dir_cache:
                    cur = self._dir_cache[key]
                    continue
                node = self.find_child(cur, name)
                cur = node["fid"] if node and node.get("fid") else self.mkdir(name, cur)
                self._dir_cache[key] = cur
            return cur

    def root_fid(self) -> str:
        with self._dirlock:
            if self._root_fid:
                return self._root_fid
            if not split_path(self.root_dir):
                self._root_fid = "0"
                return "0"
            cur, acc = "0", []
            for name in split_path(self.root_dir):
                acc.append(name)
                key = "/".join(acc)
                if key in self._dir_cache:
                    cur = self._dir_cache[key]
                    continue
                node = self.find_child(cur, name)
                cur = node["fid"] if node and node.get("fid") else self.mkdir(name, cur)
                self._dir_cache[key] = cur
            self._root_fid = cur
            return cur

    def size_of(self, rel_dir: Any, filename: str) -> Optional[int]:
        with self._dirlock:
            fid = self.ensure_dir(rel_dir)
            node = self.find_child(fid, filename)
            return node.get("size") if node else None

    def stat_entry(self, rel_dir: Any, filename: str) -> Optional[Dict[str, Any]]:
        """Return the remote directory entry for ``filename`` (or ``None``).

        Only non-folder objects count: a same-named folder must never be
        mistaken for the uploaded file.
        """
        with self._dirlock:
            fid = self.ensure_dir(rel_dir)
            node = self.find_child(fid, filename)
        if not node:
            return None
        if node.get("file_type") in (0, "0") or node.get("dir") is True:
            return None
        size = node.get("size")
        try:
            size_int = int(size) if size is not None else None
        except (TypeError, ValueError):
            size_int = None
        return {
            "name": node.get("file_name") or filename,
            "size": size_int,
            "fid": node.get("fid"),
            "md5": node.get("md5") or node.get("file_md5") or "",
            "sha1": node.get("sha1") or node.get("file_sha1") or "",
        }

    # ------------------------------------------------------------ 上传主流程
    def put_file(self, local_path: Any, rel_dir: Any, filename: Optional[str] = None) -> Dict[str, Any]:
        local_path = Path(local_path)
        if not local_path.exists():
            raise QuarkError("本地文件不存在: %s" % local_path.name, retryable=False)
        size = local_path.stat().st_size
        mime = guess_mime(local_path)
        fid = self.ensure_dir(rel_dir)
        result = self._upload(local_path, fid, filename or local_path.name, size, mime)
        # Remember the digests we already read the file for, so verification can
        # compare hashes without a second full read of the artifact.
        try:
            if result.get("md5") and result.get("sha1"):
                self._local_hashes[str(local_path.resolve()).casefold()] = {
                    "md5": result["md5"], "sha1": result["sha1"]}
        except OSError:
            pass
        return result

    def local_hashes_for(self, local_path: Any) -> Optional[Dict[str, str]]:
        """Digests computed during ``put_file`` for this exact file, if any."""
        try:
            key = str(Path(local_path).resolve()).casefold()
        except (OSError, RuntimeError):
            return None
        return self._local_hashes.get(key)

    def _pre(self, fid: str, file_name: str, size: int, md5: str, sha1: str, mime: str) -> Dict[str, Any]:
        now_ms = int(time.time() * 1000)
        body = {
            "ccp_hash_update": True,
            "dir_name": "",
            "file_name": file_name,
            "format_type": mime,
            "l_created_at": now_ms,
            "l_updated_at": now_ms,
            "pdir_fid": str(fid),
            "size": int(size),
            "md5": md5,
            "sha1": sha1,
            "llw": "0",
        }
        r = self.call("file/upload/pre?%s" % Q, body)
        return self._must_ok(r, "upload/pre", retryable=False)

    def _auth(self, upload_id: str, bucket: str, obj_key: str, n: int, mime: str,
              auth_info: Any, task_id: str) -> Tuple[str, str]:
        now = http_date()
        meta = "\n".join([
            "PUT", "", mime, now,
            "x-oss-date:%s" % now,
            "x-oss-user-agent:%s" % OSS_UA,
            "/%s/%s?partNumber=%d&uploadId=%s" % (bucket, obj_key, n, upload_id),
        ])
        r = self.call("file/upload/auth?%s" % Q,
                      {"auth_info": auth_info, "auth_meta": meta, "task_id": task_id})
        d = self._must_ok(r, "upload/auth")
        key = d.get("auth_key") or d.get("authKey")
        if not key:
            raise QuarkError("auth 未返回 auth_key", retryable=False, code=None)
        return key, now

    def _put_part(self, bucket: str, host: str, obj_key: str, upload_id: str,
                  n: int, chunk: bytes, auth_key: str, mime: str, now: str) -> str:
        url = "https://%s.%s/%s?partNumber=%d&uploadId=%s" % (
            bucket, host, obj_key, n, upload_id)
        headers = {
            "Authorization": auth_key,
            "Content-Type": mime,
            "Referer": "https://pan.quark.cn/",
            "x-oss-date": now,
            "x-oss-user-agent": OSS_UA,
            "Content-Length": str(len(chunk)),
        }
        status, hdrs, body = self._oss_request("PUT", url, data=chunk, headers=headers,
                                               timeout=PART_TIMEOUT)
        etag = hdrs.get("ETag") or hdrs.get("Etag")
        if status not in (200, 201) or not etag:
            raise QuarkError("分片 %d PUT 失败 HTTP %s etag=%s detail=%s" % (
                n, status, etag, summarize_http_body(body)),
                retryable=status >= 500 or status == 0, code=status or None,
                # OSS-layer 403 is a signature/permission refusal, not a
                # session expiry: do not tell the operator to re-scan the QR.
                auth=False)
        return etag

    def _commit(self, bucket: str, host: str, obj_key: str, upload_id: str,
                parts: list, callback: Any, auth_info: Any, task_id: str) -> str:
        xml = ('<?xml version="1.0" encoding="UTF-8"?>'
               '<CompleteMultipartUpload>'
               + "".join("<Part><PartNumber>%d</PartNumber><ETag>%s</ETag></Part>"
                         % (n, etag) for n, etag in parts)
               + '</CompleteMultipartUpload>').encode("utf-8")
        content_md5 = _b64_md5(xml)
        cb_b64 = base64.b64encode(json.dumps(callback).encode("utf-8")).decode("ascii")
        now = http_date()
        meta = "\n".join([
            "POST", content_md5, "application/xml", now,
            "x-oss-callback:%s" % cb_b64,
            "x-oss-date:%s" % now,
            "x-oss-user-agent:%s" % OSS_UA,
            "/%s/%s?uploadId=%s" % (bucket, obj_key, upload_id),
        ])
        r = self.call("file/upload/auth?%s" % Q,
                      {"auth_info": auth_info, "auth_meta": meta, "task_id": task_id})
        auth_key = self._must_ok(r, "提交层 auth").get("auth_key")
        if not auth_key:
            raise QuarkError("提交层未返回 auth_key")
        url = "https://%s.%s/%s?uploadId=%s" % (bucket, host, obj_key, upload_id)
        headers = {
            "Authorization": auth_key,
            "Content-Type": "application/xml",
            "Referer": "https://pan.quark.cn/",
            "x-oss-date": now,
            "x-oss-user-agent": OSS_UA,
            "Content-MD5": content_md5,
            "x-oss-callback": cb_b64,
            "Content-Length": str(len(xml)),
        }
        status, hdrs, body = self._oss_request("POST", url, data=xml, headers=headers)
        txt = (body or b"")[:600].decode("utf-8", "replace")
        if status not in (200, 201) or '"Status":"OK"' not in txt.replace(" ", ""):
            raise QuarkError(
                "CompleteMultipartUpload 失败 HTTP %s detail=%s"
                % (status, summarize_http_body(body)),
                retryable=status >= 500 or status == 0, code=status or None,
                auth=False)
        return txt

    def _finish(self, obj_key: str, task_id: str) -> Dict[str, Any]:
        r = self.call("file/upload/finish?%s" % Q,
                      {"obj_key": obj_key, "task_id": task_id})
        return self._must_ok(r, "upload/finish", retryable=False)

    def _upload(self, path: Path, fid: str, file_name: str, size: int, mime: str) -> Dict[str, Any]:
        t0 = time.time()
        h = file_hashes(path)
        pre = self._pre(fid, file_name, size, h["md5"], h["sha1"], mime)

        # 秒传命中：无需分片，只要 finish
        if pre.get("finish") is True:
            self._finish(pre.get("obj_key"), pre.get("task_id"))
            if self.progress:
                self.progress(size, size)
            return {"bytes": size, "dedup": True,
                    "seconds": round(time.time() - t0, 2),
                    # reuse the digests already computed for upload/pre
                    "md5": h["md5"], "sha1": h["sha1"]}

        upload_id = pre.get("upload_id") or pre.get("uploadId")
        obj_key = pre.get("obj_key")
        bucket = pre.get("bucket")
        upload_url = pre.get("upload_url") or ""
        auth_info = pre.get("auth_info")
        task_id = pre.get("task_id")
        callback = pre.get("callback")
        part_size = int(pre.get("part_size") or pre.get("partSize") or 20 * 1024 * 1024)

        if not all([upload_id, obj_key, bucket, upload_url, auth_info, task_id]):
            raise QuarkError("pre 返回字段不完整", retryable=False)
        host = upload_url[7:] if upload_url.startswith("http://") else (
            upload_url[8:] if upload_url.startswith("https://") else upload_url)
        host = host.rstrip("/")

        n_parts = max(1, (size + part_size - 1) // part_size)
        parts: list = []
        sent = 0
        with open(path, "rb") as f:
            for n in range(1, n_parts + 1):
                chunk = f.read(part_size)
                if not chunk:
                    break
                # 串行：先 auth 再 PUT（并发会 PartNotSequential）
                auth_key, now = self._auth(upload_id, bucket, obj_key, n, mime,
                                           auth_info, task_id)
                etag = self._put_part(bucket, host, obj_key, upload_id, n, chunk,
                                      auth_key, mime, now)
                parts.append((n, etag))
                sent += len(chunk)
                if self.progress:
                    self.progress(sent, size)

        if parts:
            self._commit(bucket, host, obj_key, upload_id, parts, callback,
                         auth_info, task_id)
        self._finish(obj_key, task_id)
        if self.progress:
            self.progress(size, size)
        return {"bytes": size, "dedup": False,
                "seconds": round(time.time() - t0, 2), "parts": len(parts),
                # reuse the digests already computed for upload/pre
                "md5": h["md5"], "sha1": h["sha1"]}

    #: 校验结论的稳定类别
    VERIFY_OK = "ok"                    # 大小一致（且无可用哈希冲突）
    VERIFY_MISSING = "not_visible"      # 远端暂时还看不到 / 大小还没稳定
    VERIFY_MISMATCH = "mismatch"        # 反复确认后仍然不一致
    VERIFY_AUTH = "auth"                # 401/403，需要重新登录
    VERIFY_ERROR = "error"              # 非重试的硬错误（不是登录问题）

    #: 可比较的哈希算法及十六进制长度
    HASH_LENGTHS = {"md5": 32, "sha1": 40}

    @classmethod
    def compare_hashes(cls, local_hashes: Optional[Dict[str, Any]],
                       entry: Optional[Dict[str, Any]]) -> Dict[str, Any]:
        """Compare every hash the API actually returned against the local one.

        Returns ``{"compared": [(algo, local, remote)], "conflicts": [...],
        "usable": bool}``.  A pair is *comparable* only when both sides are
        present, the right length and hexadecimal — a missing or malformed
        field simply cannot participate (so it degrades to the size check).
        A comparable pair that differs is a **conflict** and must fail the file
        even if another algorithm happens to match.
        """
        compared: List[Tuple[str, str, str]] = []
        conflicts: List[Tuple[str, str, str]] = []
        if not local_hashes or not entry:
            return {"compared": compared, "conflicts": conflicts, "usable": False}
        for algo, length in cls.HASH_LENGTHS.items():
            local_digest = str(local_hashes.get(algo) or "").strip().lower()
            remote_digest = str(entry.get(algo) or "").strip().lower()
            if len(local_digest) != length or len(remote_digest) != length:
                continue
            if not _HEX_RE.match(local_digest) or not _HEX_RE.match(remote_digest):
                continue
            compared.append((algo, local_digest, remote_digest))
            if local_digest != remote_digest:
                conflicts.append((algo, local_digest, remote_digest))
        return {"compared": compared, "conflicts": conflicts,
                "usable": bool(compared)}

    def verify_file(self, rel_dir: Any, filename: str, expect_size: int,
                    attempts: int = 4, delay: float = 1.0,
                    local_hashes: Optional[Dict[str, str]] = None) -> Dict[str, Any]:
        """Confirm the uploaded object, retrying briefly while it settles.

        Decision order per attempt:

        1. a hash pair the API actually returned is comparable and *differs* →
           the object content is wrong.  Retry first (a just-committed object
           can briefly report a stale digest), then report ``mismatch``.  A
           conflict is never downgraded to a size-only ``ok``, even when a
           second algorithm happens to match.
        2. size differs → retry, then ``mismatch``.
        3. size matches and no conflict → ``ok``.  ``level`` is ``hash`` only
           when at least one comparable hash pair matched; otherwise it is
           ``size`` and we say so, because no hash was ever compared.
        """
        attempts = max(1, int(attempts))
        last: Dict[str, Any] = {}
        # Confirmed conflicts are latched PER ALGORITHM.  A later attempt that
        # merely omits the digest must not clear it, and another algorithm
        # matching must not clear it either: only that same algorithm being
        # re-read as a comparable *matching* pair may retire its own conflict.
        conflicts: Dict[str, str] = {}
        for index in range(attempts):
            if index:
                time.sleep(max(0.0, float(delay)) * index)
            try:
                entry = self.stat_entry(rel_dir, filename)
            except QuarkError as exc:
                if exc.is_auth:
                    return {
                        "ok": False, "level": "size", "status": self.VERIFY_AUTH,
                        "expected": int(expect_size), "actual": None,
                        "attempts": index + 1, "reason": redact_text(exc, 160),
                        "auth": True,
                    }
                if not exc.retryable:
                    # A hard, non-auth failure is NOT a login problem: don't tell
                    # the operator to re-scan a QR code that would change nothing.
                    return {
                        "ok": False, "level": "size", "status": self.VERIFY_ERROR,
                        "expected": int(expect_size), "actual": None,
                        "attempts": index + 1, "reason": redact_text(exc, 160),
                        "auth": False,
                    }
                last = {"status": self.VERIFY_MISSING, "actual": None,
                        "reason": redact_text(exc, 160)}
                continue
            if entry is None or entry.get("size") is None:
                last = {"status": self.VERIFY_MISSING, "actual": None,
                        "reason": "远端暂未出现该对象"}
                continue
            actual = int(entry["size"])
            hashes = self.compare_hashes(local_hashes, entry)
            # Retire a latched conflict only when *that same algorithm* was just
            # re-read as a comparable match; a match from another algorithm
            # proves nothing about the conflicting one.
            matching_algos = {algo for algo, _l, _r in hashes["compared"]
                              if (_l == _r)}
            for algo in list(conflicts):
                if algo in matching_algos:
                    conflicts.pop(algo, None)
            # Then record any conflict observed in this attempt.
            for algo, _local_digest, _remote_digest in hashes["conflicts"]:
                conflicts.setdefault(algo, "远端 %s 与本地不一致" % algo)
            if conflicts:
                algo = sorted(conflicts)[0]
                last = {
                    "status": self.VERIFY_MISMATCH, "actual": actual,
                    "hashConflict": algo, "reason": conflicts[algo],
                }
                # Retry: the digest of a just-finished upload can lag briefly.
                continue
            if actual != int(expect_size):
                last = {"status": self.VERIFY_MISMATCH, "actual": actual,
                        "reason": "远端大小 %s 与本地 %s 不一致" % (actual, int(expect_size))}
                continue
            result = {
                "ok": True, "level": "size", "status": self.VERIFY_OK,
                "expected": int(expect_size), "actual": actual,
                "attempts": index + 1, "hash_verified": False,
            }
            if hashes["usable"]:
                result["hash_verified"] = True
                result["level"] = "hash"
                result["hashAlgo"] = hashes["compared"][0][0]
            return result
        return {
            "ok": False,
            "level": "size",
            "status": last.get("status") or self.VERIFY_MISSING,
            "expected": int(expect_size),
            "actual": last.get("actual"),
            "attempts": attempts,
            "hash_verified": False,
            "hashConflict": last.get("hashConflict"),
            "reason": last.get("reason") or "校验未通过",
        }

    def verify(self, rel_dir: Any, filename: str, expect_size: int) -> Dict[str, Any]:
        """Backwards-compatible single-shot size check (no retry)."""
        check = self.verify_file(rel_dir, filename, expect_size, attempts=1)
        return {"ok": bool(check.get("ok")), "expected": check.get("expected"),
                "actual": check.get("actual"), "status": check.get("status"),
                "level": check.get("level", "size")}


def probe(cookie: str, root_dir: str = "FreezerBackup", timeout: float = 20) -> Dict[str, Any]:
    """只读探测：Cookie 有效性 + 容量。不创建任何目录。"""
    ok, why = cookie_has_login(cookie)
    if not ok:
        return {"ok": False, "reason": why, "needsRelogin": True}
    up = QuarkUploader(cookie=cookie, root_dir=root_dir, timeout=timeout)
    try:
        return {"ok": True, "capacity": up.capacity(), "rootDir": root_dir}
    except Exception as e:
        info = classify_error(e, "校验")
        return {"ok": False, "reason": info["reason"],
                "needsRelogin": bool(info["auth"])}
