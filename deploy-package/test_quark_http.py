#!/usr/bin/env python3
"""HTTP contract test for the Quark endpoints against the LIVE container.

Never talks to the real Quark service: it only exercises our own endpoints with
a fabricated cookie, plus the rejection paths. Admin auth is obtained with the
deployment's own login endpoint only if credentials are supplied via env; the
broader deployment check is credential-free, so this test SKIPS auth-required
behaviour by default and only validates route existence + method handling.

Run:  docker exec freezer python /app/test_quark_http.py
"""
import json
import os
import urllib.error
import urllib.request

BASE = os.environ.get("FREEZER_BASE_URL", "http://127.0.0.1:8362")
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


def call(method, path, body=None):
    url = BASE + path
    data = json.dumps(body).encode() if body is not None else None
    req = urllib.request.Request(url, data=data, method=method,
                                 headers={"Content-Type": "application/json"})
    try:
        with urllib.request.urlopen(req, timeout=10) as r:
            return r.status, r.read().decode("utf-8", "replace")
    except urllib.error.HTTPError as e:
        return e.code, e.read().decode("utf-8", "replace")
    except Exception as e:
        return 0, "%s: %s" % (type(e).__name__, e)


try:
    with urllib.request.urlopen(BASE + "/api/health", timeout=5) as _probe:
        _probe.read()
except Exception as exc:
    print("SKIP: no live Freezer server at %s (%s)" % (BASE, exc))
    raise SystemExit(0)

print("=== 1. routes exist (auth required, so 401/403 is the correct answer) ===")
for method, path in [
    ("GET", "/api/admin/quark/config"),
    ("GET", "/api/admin/quark/status"),
    ("POST", "/api/admin/quark/probe"),
    ("POST", "/api/admin/quark/upload"),
    ("POST", "/api/admin/quark/login-ticket"),
    ("POST", "/api/admin/quark/login-cookie"),
]:
    st, body = call(method, path, {} if method == "POST" else None)
    # login-cookie is authenticated by its one-time TICKET, not by a session, so
    # an unknown ticket legitimately yields 404. Every other route needs a
    # session and must yield 401/403. Neither may be a bare "route missing" 404
    # that lacks a JSON body.
    if path.endswith("/login-cookie"):
        check("%s %s routed" % (method, path),
              st == 404 and "ticket" in body, "status=%s body=%s" % (st, body[:60]))
    else:
        check("%s %s routed" % (method, path), st in (401, 403), "status=%s" % st)

print("\n=== 2. unauthenticated access is refused ===")
st, body = call("GET", "/api/admin/quark/config")
check("config requires auth", st in (401, 403), "status=%s" % st)
st, _ = call("POST", "/api/admin/quark/upload", {"name": "x.zip"})
check("upload requires auth", st in (401, 403), "status=%s" % st)

print("\n=== 3. served SPA carries the new UI ===")
try:
    with urllib.request.urlopen(BASE + "/freezer-mobile.html", timeout=15) as r:
        html = r.read().decode("utf-8", "replace")
    check("quark card in markup", 'id="quark-card"' in html)
    check("qr panel in markup", 'id="quark-qr-panel"' in html)
    check("frontend calls quark config", "/api/admin/quark/config" in html)
    check("frontend calls quark upload", "/api/admin/quark/upload" in html)
    check("frontend calls login-ticket", "/api/admin/quark/login-ticket" in html)
    check("i18n tab labels present", "toolbarTabBackup" in html)
except Exception as exc:
    check("SPA fetch", False, str(exc)[:80])

print("\n================ SUMMARY ================")
print("%d passed, %d failed" % (ok, fail))
raise SystemExit(1 if fail else 0)
