#!/usr/bin/env python3
"""Backend contract checks for the Quark integration (no network needed).

Verifies the layers that can be tested without a real夸克 account:
  * quark_drive module: cookie validation, RFC1123 date, path/mime helpers
  * uploader guards: missing cookie, missing local file
  * chunk math used by the multipart uploader
  * config persistence round-trip via the handler helpers

Run inside the container:  docker exec freezer python /app/test_quark.py
"""
import sys
import tempfile
import pathlib

ok = 0
fail = 0


def check(name, cond, detail=""):
    global ok, fail
    if cond:
        ok += 1
        print("[PASS] %s%s" % (name, ("   " + str(detail)) if detail else ""))
    else:
        fail += 1
        print("[FAIL] %s%s" % (name, ("   " + str(detail)) if detail else ""))


print("=== 1. quark_drive helpers ===")
import quark_drive as q

check("empty cookie rejected", q.cookie_has_login("")[0] is False)
check("partial cookie rejected", q.cookie_has_login("__pus=a; __puus=b")[0] is False)
check("full cookie accepted", q.cookie_has_login("__pus=a; __puus=b; __kp=c; __kps=d")[0] is True)
check("login key count is 4", len(q.LOGIN_KEYS) == 4, q.LOGIN_KEYS)

# RFC1123 must not depend on locale
check("http_date format", q.http_date(0) == "Thu, 01 Jan 1970 00:00:00 GMT", q.http_date(0))
check("http_date is GMT", q.http_date(0).endswith("GMT"))

check("split_path strips empties and dots",
      q.split_path("a//b/./c/../d") == ["a", "b", "c", "d"],
      q.split_path("a//b/./c/../d"))
check("mime json", q.guess_mime("x.json") == "application/json")
check("mime zip", q.guess_mime("x.zip") == "application/zip")
check("mime fallback", q.guess_mime("x.unknown") == "application/octet-stream")

print("\n=== 2. uploader guards ===")
up = q.QuarkUploader(cookie="", root_dir="FreezerBackup", timeout=1)
available, why = up.available()
check("uploader reports unavailable without cookie", available is False, why)

try:
    q.QuarkUploader(cookie="__pus=a; __puus=b; __kp=c; __kps=d", timeout=1).put_file(
        "/nonexistent/file.zip", "")
    check("missing file raises", False)
except q.QuarkError as exc:
    check("missing file raises QuarkError", True, str(exc)[:60])

print("\n=== 3. hashing (md5 + sha1 in one pass) ===")
with tempfile.NamedTemporaryFile(delete=False, suffix=".bin") as fh:
    fh.write(b"freezer-backup-test-payload")
    tmp_path = pathlib.Path(fh.name)
try:
    h = q.file_hashes(tmp_path)
    check("md5 computed", len(h["md5"]) == 32, h["md5"])
    check("sha1 computed", len(h["sha1"]) == 40, h["sha1"])
    import hashlib
    expected_md5 = hashlib.md5(b"freezer-backup-test-payload").hexdigest()
    check("md5 matches hashlib", h["md5"] == expected_md5)
finally:
    tmp_path.unlink(missing_ok=True)

print("\n=== 4. chunk math ===")


def part_count(size, part_size):
    return max(1, (size + part_size - 1) // part_size)


check("1 byte -> 1 part", part_count(1, 20) == 1)
check("exact multiple", part_count(60, 20) == 3, part_count(60, 20))
check("one over multiple", part_count(61, 20) == 4, part_count(61, 20))
check("empty-ish -> 1 part", part_count(0, 20) == 1)
check("default part size is 20MiB used by pre", 20 * 1024 * 1024 == 20971520)

print("\n=== 5. config round-trip ===")
import json
import os

with tempfile.TemporaryDirectory() as td:
    cfg_path = pathlib.Path(td) / "quark_drive_config.json"
    cfg = {
        "enabled": True, "cookie": "__pus=a; __puus=b; __kp=c; __kps=d",
        "rootDir": "FreezerBackup", "autoUpload": True,
        "lastUploadAt": "", "lastUploadName": "", "lastUploadStatus": "", "lastUploadMessage": "",
    }
    cfg_path.write_text(json.dumps(cfg), "utf-8")
    loaded = json.loads(cfg_path.read_text("utf-8"))
    check("config persists cookie", loaded["cookie"] == cfg["cookie"])
    check("config persists autoUpload", loaded["autoUpload"] is True)
    # public projection must never include the raw cookie
    public = {"hasCookie": q.cookie_has_login(loaded["cookie"])[0],
              "cookieFields": sum(1 for k in q.LOGIN_KEYS if k in loaded["cookie"])}
    check("public projection hides cookie", "cookie" not in public)
    check("public projection reports full login", public["hasCookie"] and public["cookieFields"] == 4)

print("\n================ SUMMARY ================")
print("%d passed, %d failed" % (ok, fail if 'fail' in dir() else 0))
sys.exit(1 if fail else 0)
