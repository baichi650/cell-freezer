"""Serve the real PWA tree through the real `QuietStaticHandler`.

`tests/test_pwa_assets.py` proves the files are correct on disk and
`tests/test_pwa_offline.cjs` proves the browser behaviour, but both bypass the
Python static handler. This closes that gap: it starts the handler from the
Docker server copy on a loopback port and requests every PWA URL the page and
service worker use, asserting status, MIME type and the absence of caching
headers that would break an update.

It also asserts the scope header the PWA needs: `Service-Worker-Allowed: /` on
`/pwa/sw.js`. Without it the worker's scope is limited to `/pwa/` and offline
cold-start falls back to offline.html instead of the app shell. All three
backends now send it, so this is a hard assertion rather than a note.

Usage: python tests/test_pwa_static_serving.py
"""

from __future__ import annotations

import functools
import http.client
import importlib.util
import pathlib
import os
import sys
import threading

ROOT = pathlib.Path(__file__).resolve().parent.parent
SITE = pathlib.Path(os.environ.get("FREEZER_TEST_SITE", ROOT / "deploy-package" / "docker")).resolve()
SERVER = SITE / "freezer_app.py"

EXPECTED = {
    "/freezer-web.html": "text/html",
    "/freezer-mobile.html": "text/html",
    "/pwa/manifest.webmanifest": "application/manifest+json",
    "/pwa/sw.js": "text/javascript",
    "/pwa/pwa.js": "text/javascript",
    "/pwa/offline-store.js": "text/javascript",
    "/pwa/excel.js": "text/javascript",
    "/pwa/offline.html": "text/html",
    "/pwa/icons/icon-192.png": "image/png",
    "/pwa/icons/icon-512.png": "image/png",
    "/pwa/icons/icon-512-maskable.png": "image/png",
    "/pwa/icons/apple-touch-icon.png": "image/png",
    "/pwa/icons/icon.svg": "image/svg+xml",
    "/pwa/README.md": None,  # any text type is fine
    "/mobile/": "text/html",
    "/mobile/manifest.webmanifest": "application/manifest+json",
    "/mobile/sw.js": "text/javascript",
    "/mobile/js/views/fridge-dial.js": "text/javascript",
    "/mobile/js/views/fridge-swipe.js": "text/javascript",
}


def load_server_module():
    spec = importlib.util.spec_from_file_location("freezer_app_pwa_under_test", SERVER)
    module = importlib.util.module_from_spec(spec)
    sys.modules[spec.name] = module
    spec.loader.exec_module(module)
    return module


def main() -> int:
    if not SITE.is_dir():
        print("SKIP: docker build context not found at", SITE)
        return 0

    module = load_server_module()
    handler = functools.partial(module.QuietStaticHandler, directory=str(SITE))
    server = module.ThreadingHTTPServer(("127.0.0.1", 0), handler)
    port = server.server_address[1]
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()

    failures: list[str] = []
    try:
        bodies = {}
        for path, expected in EXPECTED.items():
            conn = http.client.HTTPConnection("127.0.0.1", port, timeout=20)
            conn.request("GET", path)
            response = conn.getresponse()
            content_type = (response.getheader("Content-Type") or "").split(";")[0].strip()
            cache_control = response.getheader("Cache-Control") or ""
            sw_allowed = response.getheader("Service-Worker-Allowed") or ""
            body = response.read()
            conn.close()
            if path in ("/freezer-web.html", "/freezer-mobile.html", "/mobile/"):
                bodies[path] = body

            ok = response.status == 200 and len(body) > 0
            if expected is not None and content_type != expected:
                ok = False
            print("%-40s %s %-28s %7d bytes  %s"
                  % (path, response.status, content_type, len(body), cache_control))
            if not ok:
                failures.append("%s -> %s %r" % (path, response.status, content_type))
            # The service worker itself must never be cached by the browser's
            # HTTP cache, or a new deployment could be pinned for hours.
            if path.endswith("sw.js") and "no-store" not in cache_control and "no-cache" not in cache_control:
                failures.append("%s is served with a cacheable Cache-Control: %r" % (path, cache_control))
            # The desktop worker needs root scope. The mobile worker is already
            # colocated with its application and uses its default directory scope.
            if path == "/pwa/sw.js" and sw_allowed != "/":
                failures.append("/pwa/sw.js is missing 'Service-Worker-Allowed: /' (got %r)" % sw_allowed)
            if path == "/mobile/sw.js" and sw_allowed not in ("", "/mobile/"):
                failures.append("/mobile/sw.js can control pages outside /mobile/")

        desktop = bodies["/freezer-web.html"]
        mobile = bodies["/mobile/"]
        if b'href="./pwa/manifest.webmanifest"' not in desktop or b'href="./manifest.webmanifest"' not in mobile:
            failures.append("desktop and mobile entries do not declare their own manifests")
        if b'src="./xlsx.full.min.js"' in desktop or b'xlsx.full.min.js' in mobile:
            failures.append("an entry loads Excel eagerly")
        for path, expected_status in (("/mobile", 301), ("/mobile/capacitor/package.json", 404)):
            conn = http.client.HTTPConnection("127.0.0.1", port, timeout=20)
            conn.request("GET", path)
            response = conn.getresponse()
            response.read()
            conn.close()
            if response.status != expected_status:
                failures.append("%s -> %s, expected %s" % (path, response.status, expected_status))
            if path == "/mobile" and response.getheader("Location") != "/mobile/":
                failures.append("/mobile does not redirect to /mobile/")
    finally:
        server.shutdown()
        server.server_close()

    if failures:
        print("\nFAILURES:")
        for failure in failures:
            print(" -", failure)
        return 1

    print("\npwa static serving: OK (%d URLs)" % len(EXPECTED))
    print("scope   /pwa/sw.js sends Service-Worker-Allowed: /")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
