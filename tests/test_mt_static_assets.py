"""Verify the packaged static server serves the translator assets correctly.

This exercises the real `QuietStaticHandler` from the Docker server copy on a
loopback port, then requests each asset the engine needs and asserts the MIME
type WebView2 / ONNX Runtime require. It is the routing half of the desktop and
NAS story; the browser test covers execution.

Usage: python tests/test_mt_static_assets.py
"""

from __future__ import annotations

import functools
import http.client
import importlib.util
import pathlib
import sys
import threading

ROOT = pathlib.Path(__file__).resolve().parent.parent
SERVER = ROOT / "deploy-package" / "docker" / "freezer_app.py"
SITE = ROOT / "deploy-package" / "docker"

EXPECTED = {
    "/i18n/freezer-mt.js": "text/javascript",
    "/i18n/mt/freezer-mt-worker.js": "text/javascript",
    "/i18n/mt/vendor/transformers.min.js": "text/javascript",
    "/i18n/mt/vendor/ort-wasm-simd-threaded.jsep.mjs": "text/javascript",
    "/i18n/mt/vendor/ort-wasm-simd-threaded.jsep.wasm": "application/wasm",
    "/i18n/mt/models/Xenova/opus-mt-zh-en/config.json": "application/json",
    "/i18n/mt/models/Xenova/opus-mt-zh-en/onnx/encoder_model_quantized.onnx": "application/octet-stream",
}


def load_server_module():
    spec = importlib.util.spec_from_file_location("freezer_app_under_test", SERVER)
    module = importlib.util.module_from_spec(spec)
    sys.modules[spec.name] = module
    spec.loader.exec_module(module)
    return module


def main() -> int:
    module = load_server_module()
    handler = functools.partial(module.QuietStaticHandler, directory=str(SITE))
    server = module.ThreadingHTTPServer(("127.0.0.1", 0), handler)
    port = server.server_address[1]
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()

    failures = []
    try:
        for path, expected in EXPECTED.items():
            conn = http.client.HTTPConnection("127.0.0.1", port, timeout=20)
            conn.request("GET", path)
            response = conn.getresponse()
            content_type = (response.getheader("Content-Type") or "").split(";")[0].strip()
            length = response.getheader("Content-Length")
            body_length = len(response.read())
            conn.close()
            ok = response.status == 200 and content_type == expected and body_length > 0
            print("%-72s %s %-24s %s bytes" % (path, response.status, content_type, body_length))
            if not ok:
                failures.append("%s -> %s %r (expected %s, %s bytes)"
                                % (path, response.status, content_type, expected, length))
    finally:
        server.shutdown()
        server.server_close()

    if failures:
        print("\nFAILURES:")
        for failure in failures:
            print(" -", failure)
        return 1
    print("\nstatic asset routing + MIME: OK (%d assets)" % len(EXPECTED))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
