"""HTTP contract for the shared i18n/translator resources.

The root checkout intentionally keeps only the newer JSON i18n module under
`deploy-package/i18n/`; the legacy web entry needs the Docker-canonical
`messages.js` / `FreezerI18n` / on-device translator bundle. The root static
handler therefore resolves the whole `/i18n/` namespace to `docker/i18n` when
the local `messages.js` is absent. Packaged Docker keeps its local copy and must
remain self-contained.

This test starts the real handlers from both backend files and checks status,
MIME, content and traversal/missing-path behaviour. It does not copy the
translator model directory or touch a real data root.

Usage: python tests/test_i18n_static_serving.py
"""

from __future__ import annotations

import functools
import http.client
import importlib.util
import pathlib
import sys
import threading

ROOT = pathlib.Path(__file__).resolve().parent.parent
SITES = {
    "root": ROOT / "deploy-package",
    "docker": ROOT / "deploy-package" / "docker",
}

# The root source tree deliberately has no messages.js; the server must fall
# back to the Docker canonical bundle for the legacy page.
EXPECTED_TEXT = {
    "/i18n/messages.js": ("text/javascript", "FreezerMessages"),
    "/i18n/freezer-i18n.js": ("text/javascript", "globalThis.FreezerI18n"),
    "/i18n/freezer-mt.js": ("text/javascript", "FreezerMt"),
}


def load_backend(site: pathlib.Path, name: str):
    spec = importlib.util.spec_from_file_location(name, site / "freezer_app.py")
    module = importlib.util.module_from_spec(spec)
    sys.modules[name] = module
    spec.loader.exec_module(module)
    return module


def request(port: int, path: str, method: str = "GET"):
    conn = http.client.HTTPConnection("127.0.0.1", port, timeout=20)
    conn.request(method, path)
    response = conn.getresponse()
    body = response.read()
    headers = {key.lower(): value for key, value in response.getheaders()}
    conn.close()
    return response.status, headers, body


def serve(module, site: pathlib.Path):
    handler = functools.partial(module.QuietStaticHandler, directory=str(site))
    server = module.ThreadingHTTPServer(("127.0.0.1", 0), handler)
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    return server


def check_site(label: str, module, site: pathlib.Path) -> list[str]:
    failures: list[str] = []
    server = serve(module, site)
    port = server.server_address[1]
    try:
        for path, (expected_type, marker) in EXPECTED_TEXT.items():
            status, headers, body = request(port, path)
            content_type = (headers.get("content-type") or "").split(";")[0].strip()
            text = body.decode("utf-8", "replace")
            good = status == 200 and content_type == expected_type and marker in text
            print(f"{label:6} {path:36} {status} {content_type:22} {len(body):8} bytes")
            if not good:
                failures.append(
                    f"{label} {path}: status={status} type={content_type!r} marker={marker!r}"
                )

        # The legacy module must be the Docker one, not the root JSON module.
        _, _, legacy = request(port, "/i18n/freezer-i18n.js")
        legacy_text = legacy.decode("utf-8", "replace")
        if "root.FreezerI18N" in legacy_text:
            failures.append(f"{label} /i18n/freezer-i18n.js served the incompatible JSON module")

        # Large model/wasm files are checked by HEAD so the test stays bounded.
        for path, expected_type in (
            ("/i18n/mt/freezer-mt-worker.js", "text/javascript"),
            ("/i18n/mt/vendor/ort-wasm-simd-threaded.jsep.wasm", "application/wasm"),
            ("/i18n/mt/models/Xenova/opus-mt-zh-en/onnx/encoder_model_quantized.onnx",
             "application/octet-stream"),
        ):
            status, headers, _ = request(port, path, method="HEAD")
            content_type = (headers.get("content-type") or "").split(";")[0].strip()
            length = int(headers.get("content-length") or "0")
            print(f"{label:6} {path:36} {status} {content_type:22} {length:8} bytes (HEAD)")
            if status != 200 or content_type != expected_type or length <= 0:
                failures.append(
                    f"{label} {path}: HEAD status={status} type={content_type!r} length={length}"
                )

        # Missing files and the namespace root must be explicit 404s, never a
        # directory listing. Encoded traversal must not escape i18n.
        for path in (
            "/i18n/",
            "/i18n",
            "/i18n/does-not-exist.js",
            "/i18n/%2e%2e/freezer_app.py",
            "/i18n/%2E%2E/freezer_app.py",
            "/i18n/%2e%2e/%2e%2e/README.md",
            "/i18n//etc/passwd",
            "/i18n/%5c..%5cfreezer_app.py",
        ):
            status, headers, body = request(port, path)
            print(f"{label:6} {path:36} {status}")
            if status != 404:
                failures.append(f"{label} {path}: expected 404, got {status}")
            if b"<title>Directory listing" in body:
                failures.append(f"{label} {path}: exposed a directory listing")

        status, headers, body = request(port, "/api/health")
        content_type = (headers.get("content-type") or "").split(";")[0].strip()
        if status != 200 or content_type != "application/json":
            failures.append(f"{label} /api/health: status={status} type={content_type!r}")
        print(f"{label:6} /api/health                            {status} {content_type}")
    finally:
        server.shutdown()
        server.server_close()
    return failures


def main() -> int:
    failures: list[str] = []
    for label, site in SITES.items():
        if not (site / "freezer_app.py").is_file():
            failures.append(f"{label}: missing backend at {site}")
            continue
        module = load_backend(site, f"i18n_static_{label}")
        failures.extend(check_site(label, module, site))

    print()
    if failures:
        print("FAILURES:")
        for failure in failures:
            print(" -", failure)
        return 1
    print("i18n static serving: OK (root fallback + Docker self-contained)")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
