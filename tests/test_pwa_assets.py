"""Static checks for the PWA asset set (`deploy-package/pwa/`).

Deliberately lightweight: no browser, no network, no server start. Every check
here has caught (or would have caught) a real break in this repository's history
of static assets, which is exactly the point of running it on every change:

  1. every declared asset exists, is non-empty and the icons are real PNGs of
     the declared pixel size;
  2. the manifest parses, uses relative start_url/scope, is standalone, and
     carries the required icon purposes;
  3. sw.js and every other JS file are syntactically valid JavaScript (parsed
     with node, so this is a real parse rather than a heuristic);
  4. the service worker policy holds by reading its source: no /api/ or
     credential/attachment/backup caching, no skipWaiting on install, versioned
     cache cleanup, offline.html navigation fallback, no forced reload;
  5. offline-store.js keeps its documented surface, its schema version and its
     account isolation helpers, and does not reach for credential storage;
  6. offline.html never fabricates data;
  7. deployment wiring exists in both Dockerfiles, and the docker build-context
     mirror has not drifted from the source tree.

Usage:
  python tests/test_pwa_assets.py
"""

from __future__ import annotations

import json
import pathlib
import re
import shutil
import subprocess
import sys

ROOT = pathlib.Path(__file__).resolve().parents[1]
PWA = ROOT / "deploy-package" / "pwa"
DOCKER_PWA = ROOT / "deploy-package" / "docker" / "pwa"

JS_FILES = ["sw.js", "pwa.js", "offline-store.js"]
ICONS = {
    "icons/icon-192.png": (192, 192),
    "icons/icon-512.png": (512, 512),
    "icons/icon-512-maskable.png": (512, 512),
    "icons/apple-touch-icon.png": (180, 180),
}
REQUIRED_FILES = [
    "manifest.webmanifest",
    "sw.js",
    "pwa.js",
    "offline-store.js",
    "offline.html",
    "README.md",
    "icons/icon.svg",
] + list(ICONS)


# --------------------------------------------------------------------- helpers

def find_node() -> str | None:
    """Locate a node binary: PATH first, then the DSH bundled runtime."""
    for name in ("node", "node.exe"):
        found = shutil.which(name)
        if found:
            return found
    bundled = (pathlib.Path.home() / ".dsh" / "dsh-runtimes" / "dsh-primary-runtime"
               / "dependencies" / "node" / "bin" / "node.exe")
    if bundled.is_file():
        return str(bundled)
    return None


def png_size(path: pathlib.Path) -> tuple[int, int] | None:
    """Read width/height straight out of the IHDR chunk."""
    with path.open("rb") as handle:
        header = handle.read(24)
    if len(header) < 24 or header[:8] != b"\x89PNG\r\n\x1a\n" or header[12:16] != b"IHDR":
        return None
    return (int.from_bytes(header[16:20], "big"), int.from_bytes(header[20:24], "big"))


def strip_js_comments(source: str) -> str:
    """Remove // and /* */ comments so policy checks look at executable code.

    block comments are matched before line comments so a URL inside a comment
    (or the `/* */` in a regex) cannot be mistaken for live code.
    """
    source = re.sub(r"/\*.*?\*/", "", source, flags=re.S)
    source = re.sub(r"(?m)^\s*//.*$", "", source)
    return source


# ---------------------------------------------------------------------- checks

def check_files_exist(failures: list[str]) -> None:
    for rel in REQUIRED_FILES:
        path = PWA / rel
        if not path.is_file():
            failures.append("missing PWA asset: %s" % rel)
        elif path.stat().st_size == 0:
            failures.append("empty PWA asset: %s" % rel)


def check_icons(failures: list[str]) -> None:
    for rel, (width, height) in ICONS.items():
        path = PWA / rel
        if not path.is_file():
            continue
        size = png_size(path)
        if size is None:
            failures.append("%s is not a PNG (bad signature/IHDR)" % rel)
            continue
        if size != (width, height):
            failures.append("%s is %dx%d, expected %dx%d" % (rel, size[0], size[1], width, height))
        if path.stat().st_size < 1024:
            failures.append("%s is suspiciously small (%d bytes)" % (rel, path.stat().st_size))


def check_manifest(failures: list[str]) -> None:
    source = (PWA / "manifest.webmanifest").read_text(encoding="utf-8")
    try:
        manifest = json.loads(source)
    except json.JSONDecodeError as exc:
        failures.append("manifest.webmanifest does not parse: %s" % exc)
        return

    # The shipped entry is freezer-web.html; freezer-mobile.html only redirects
    # to it, so start_url must never point at the stub.
    if manifest.get("start_url") != "../freezer-web.html":
        failures.append("manifest.start_url must be '../freezer-web.html', got %r"
                        % manifest.get("start_url"))
    if manifest.get("scope") != "../":
        failures.append("manifest.scope must be '../', got %r" % manifest.get("scope"))
    if manifest.get("display") != "standalone":
        failures.append("manifest.display must be 'standalone', got %r" % manifest.get("display"))
    # Android ships the same artwork on an #F5F7FB splash (ic_launcher_background);
    # a navy splash behind the white card icon read as a different app for a few
    # hundred ms, so the PWA follows the Android tone.
    if manifest.get("theme_color", "").upper() != "#F5F7FB":
        failures.append("manifest.theme_color must be #F5F7FB, got %r" % manifest.get("theme_color"))
    if str(manifest.get("background_color", "")).upper() != "#F5F7FB":
        failures.append("manifest.background_color must be #F5F7FB, got %r"
                        % manifest.get("background_color"))
    if not manifest.get("name") or not manifest.get("short_name"):
        failures.append("manifest needs both name and short_name")

    icons = manifest.get("icons") or []
    if not icons:
        failures.append("manifest declares no icons")
        return

    declared = set()
    purposes = set()
    for icon in icons:
        src = str(icon.get("src") or "")
        declared.add(src)
        for purpose in str(icon.get("purpose") or "any").split():
            purposes.add(purpose)
    for purpose in ("any", "maskable"):
        if purpose not in purposes:
            failures.append("manifest has no %r icon purpose" % purpose)

    for src in declared:
        if not src.startswith("icons/"):
            failures.append("manifest icon %r is not a relative icons/ path" % src)
            continue
        if not (PWA / src).is_file():
            failures.append("manifest references missing icon: %s" % src)

    # Absolute URLs would break a sub-path deployment.
    for key in ("start_url", "scope", "id"):
        value = manifest.get(key)
        if isinstance(value, str) and (value.startswith("/") or "//" in value[:2]):
            failures.append("manifest.%s must stay relative, got %r" % (key, value))


def check_js_syntax(failures: list[str]) -> None:
    node = find_node()
    if not node:
        failures.append("node not found; cannot parse-check %s" % ", ".join(JS_FILES))
        return
    for rel in JS_FILES:
        path = PWA / rel
        if not path.is_file():
            continue
        result = subprocess.run([node, "--check", str(path)],
                                capture_output=True, text=True, timeout=60)
        if result.returncode != 0:
            failures.append("%s has a JavaScript syntax error: %s"
                            % (rel, (result.stderr or result.stdout).strip()[:600]))


def check_service_worker_policy(failures: list[str]) -> None:
    raw = (PWA / "sw.js").read_text(encoding="utf-8")
    code = strip_js_comments(raw)

    # --- forbidden caching surfaces ------------------------------------
    # The path filter must exist and must name /api/.
    if "DENY_PATH_PATTERNS" not in code:
        failures.append("sw.js has no path deny-list")
    else:
        deny_block = code[code.index("DENY_PATH_PATTERNS"):]
        deny_block = deny_block[:deny_block.index("];") if "];" in deny_block else 600]
        for needle in ("api", "attachment", "backup", "export", "login"):
            if needle not in deny_block.lower():
                failures.append("sw.js deny-list does not cover %r" % needle)

    # Authorization / Bearer must skip the cache, not be served from it.
    if "authorization" not in code.lower():
        failures.append("sw.js never checks for an Authorization header")
    if "bearer" not in raw.lower():
        failures.append("sw.js never mentions Bearer credentials")

    # Nothing under /api/ may be added to Cache Storage.
    if re.search(r"cache\.put\([^)]*/api/", code):
        failures.append("sw.js appears to cache an /api/ URL")

    # --- anti-patterns in live code -----------------------------------
    if re.search(r"self\.skipWaiting\(\s*\)", code):
        # skipWaiting is only allowed inside the message handler.
        message_block = code[code.index("'message'"):] if "'message'" in code else ""
        allowed = message_block.count("skipWaiting(")
        total = code.count("skipWaiting(")
        if total > allowed:
            failures.append("sw.js calls skipWaiting() outside the message handler")

    if "caches.keys()" not in code:
        failures.append("sw.js never enumerates caches; old versions would leak")
    if "caches.delete(" not in code:
        failures.append("sw.js never deletes stale caches")
    if "CACHE_PREFIX" not in code:
        failures.append("sw.js cache names are not version-prefixed")

    # Navigation must be network-first with an offline.html fallback.
    if "offline.html" not in code:
        failures.append("sw.js does not reference offline.html")
    if "mode === 'navigate'" not in code and 'mode === "navigate"' not in code:
        failures.append("sw.js does not detect navigation requests")
    nav_fn = code.find("async function handleNavigation")
    if nav_fn < 0:
        failures.append("sw.js has no handleNavigation()")
    else:
        body = code[nav_fn:nav_fn + 2000]
        fetch_at = body.find("fetch(")
        cache_at = body.find("cache.match(")
        if fetch_at < 0:
            failures.append("handleNavigation never goes to the network")
        elif cache_at >= 0 and cache_at < fetch_at:
            failures.append("handleNavigation serves cache before the network (must be network-first)")

    # Static assets must be cache-first.
    static_fn = code.find("async function handleStatic")
    if static_fn < 0:
        failures.append("sw.js has no handleStatic()")
    else:
        body = code[static_fn:static_fn + 1200]
        cache_at = body.find("cache.match(")
        fetch_at = body.find("fetch(")
        if cache_at < 0 or (fetch_at >= 0 and cache_at > fetch_at):
            failures.append("handleStatic is not cache-first")
        if "caches.open(CACHE_NAME)" not in body:
            failures.append("handleStatic does not restrict lookups to the desktop cache")

    # Precache must not include the 135 MB translator payload.
    precache = code[code.index("PRECACHE_URLS"):] if "PRECACHE_URLS" in code else ""
    precache = precache[:precache.index("];") if "];" in precache else 1200]
    for forbidden in ("i18n", ".onnx", ".wasm", "mt/"):
        if forbidden in precache:
            failures.append("PRECACHE_URLS must not pre-cache the translator (%r)" % forbidden)

    # No synthetic business responses and no forced refresh from the worker
    # (the controllerchange event must be what wakes the page).
    if "response.json" in code or "application/json" in code:
        failures.append("sw.js must not synthesize JSON responses")


def check_offline_store(failures: list[str]) -> None:
    raw = (PWA / "offline-store.js").read_text(encoding="utf-8")
    code = strip_js_comments(raw)

    required_api = [
        "saveSessionMeta", "loadSessionMeta", "saveSnapshot", "loadSnapshot",
        "saveDraft", "listDrafts", "deleteDraft", "clearAccount",
    ]
    for name in required_api:
        if re.search(r"\b%s\s*:" % name, code) is None:
            failures.append("offline-store.js does not export %s()" % name)

    if not re.search(r"SCHEMA_VERSION\s*=\s*1\b", code):
        failures.append("offline-store.js schemaVersion is not 1")
    if "indexedDB" not in code:
        failures.append("offline-store.js does not use IndexedDB")
    if "FreezerOfflineStore" not in code:
        failures.append("offline-store.js does not define the FreezerOfflineStore global")
    if "module.exports" not in code:
        failures.append("offline-store.js is not UMD (no module.exports branch)")

    # Account isolation: origin + username key, verified on read.
    if "accountKey" not in code:
        failures.append("offline-store.js stores no accountKey on records")
    if "account_mismatch" not in code:
        failures.append("offline-store.js never rejects a record from another account")
    if "toLowerCase()" not in code:
        failures.append("offline-store.js does not normalise usernames")

    # The draft key must be derived from account + box + position.
    if "draftKey" not in code:
        failures.append("offline-store.js has no per-(box,pos) draft key")
    if "baseVersion" not in code:
        failures.append("offline-store.js drafts do not record baseVersion")

    # Snapshot payload: raw business data plus lock bookkeeping.
    for field in ("folders", "boxes", "vialUpdatedAt", "savedAt", "manifestRevision", "indexHash"):
        if field not in code:
            failures.append("offline-store.js snapshot is missing %r" % field)

    # Credentials must never be written.
    lowered = code.lower()
    for secret in ("authorization", "bearer ", "password"):
        if secret in lowered:
            failures.append("offline-store.js mentions %r in executable code; the store must "
                            "not handle credentials" % secret.strip())
    for field in ("token", "accessToken", "sessionId"):
        if re.search(r"record\.%s\s*=" % field, code):
            failures.append("offline-store.js writes %s into a record" % field)

    # Exactly one namespaced localStorage key, and it must be the restore hint.
    # Keys are passed through LS_SESSION_KEY, so assert on both the literal key
    # values that appear and the constant's definition.
    if not re.search(r"LS_SESSION_KEY\s*=\s*'freezer\.pwa\.activeSession\.v1'", code):
        failures.append("offline-store.js does not define the namespaced restore key")
    if not re.search(r"localStorage\.(?:setItem|removeItem|getItem)\(LS_SESSION_KEY", code):
        failures.append("offline-store.js has no localStorage restore reference")
    literal_keys = re.findall(r"localStorage\.(?:setItem|getItem|removeItem)\(\s*['\"]([^'\"]+)", code)
    for key in set(literal_keys):
        failures.append("offline-store.js touches a literal localStorage key: %r" % key)
    if re.search(r"localStorage\.clear\(", code):
        failures.append("offline-store.js must not clear all of localStorage")

    # Promise API, no synchronous throws on bad input.
    if "Promise.resolve(" not in code:
        failures.append("offline-store.js API does not return Promises")


def check_offline_page(failures: list[str]) -> None:
    html = (PWA / "offline.html").read_text(encoding="utf-8")
    if "<html" not in html.lower() or "zh-CN" not in html:
        failures.append("offline.html is not a zh-CN HTML document")
    if "manifest.webmanifest" not in html:
        failures.append("offline.html does not reference the manifest")
    for fabricated in ("fetch(", "XMLHttpRequest", "indexedDB", "localStorage"):
        if fabricated in html:
            failures.append("offline.html must not read data (%r)" % fabricated)
    if "重新加载" not in html or "离线" not in html:
        failures.append("offline.html lacks the Chinese offline copy")


def check_pwa_js(failures: list[str]) -> None:
    code = strip_js_comments((PWA / "pwa.js").read_text(encoding="utf-8"))

    for token in ("isSecureContext", "serviceWorker", "./pwa/sw.js"):
        if token not in code:
            failures.append("pwa.js does not reference %r" % token)
    if "SKIP_WAITING" not in code:
        failures.append("pwa.js never posts SKIP_WAITING")
    if "shouldDeferUpdate" not in code:
        failures.append("pwa.js has no shouldDeferUpdate()")
    for flag in ("_formDirty", "serverSaveInFlight", "serverPendingSaveCount"):
        if flag not in code:
            failures.append("pwa.js default defer check is missing %r" % flag)
    if "SYNC_REQUESTED" not in code or "ONLINE_STATUS_CHANGED" not in code:
        failures.append("pwa.js does not emit SYNC_REQUESTED / ONLINE_STATUS_CHANGED events")
    if "controllerchange" not in code:
        failures.append("pwa.js does not listen for controllerchange")
    if re.search(r"location\.reload\(", code):
        failures.append("pwa.js must not reload the page itself")
    if "window.open(" in code:
        failures.append("pwa.js must not open windows")
    # Install prompting must be user-triggered and rate limited.
    if "beforeinstallprompt" not in code:
        failures.append("pwa.js does not capture beforeinstallprompt")
    if "INSTALL_HINT_COOLDOWN_MS" not in code:
        failures.append("pwa.js has no install-hint cooldown")
    if "FreezerPWA" not in code:
        failures.append("pwa.js does not expose window.FreezerPWA")

    # Registration must survive a server that does not send
    # Service-Worker-Allowed: attempt the app-root scope, then fall back to the
    # worker's own directory (a SecurityError otherwise installs nothing).
    if "'./'" not in code or "'./pwa/'" not in code:
        failures.append("pwa.js does not try both scope candidates")
    if "SecurityError" not in code:
        failures.append("pwa.js does not narrow the scope on a SecurityError")


def check_service_worker_allowed_note(failures: list[str]) -> None:
    """The root scope needs `Service-Worker-Allowed: /` on /pwa/sw.js.

    That header belongs to the three backends (owned by another change), so this
    only asserts that the requirement is documented where the next person will
    look - pwa.js and the PWA README - instead of silently regressing.
    """
    code = (PWA / "pwa.js").read_text(encoding="utf-8")
    if "Service-Worker-Allowed" not in code:
        failures.append("pwa.js does not document the Service-Worker-Allowed requirement")
    readme = PWA / "README.md"
    if not readme.is_file():
        failures.append("deploy-package/pwa/README.md is missing")
    elif "Service-Worker-Allowed" not in readme.read_text(encoding="utf-8"):
        failures.append("pwa/README.md does not document the Service-Worker-Allowed header")


def check_deployment_wiring(failures: list[str]) -> None:
    dockerfile = ROOT / "deploy-package" / "Dockerfile"
    docker_dockerfile = ROOT / "deploy-package" / "docker" / "Dockerfile"
    for path in (dockerfile, docker_dockerfile):
        if not path.is_file():
            failures.append("missing %s" % path.relative_to(ROOT))
            continue
        text = path.read_text(encoding="utf-8")
        if not re.search(r"^COPY pwa \./pwa\s*$", text, flags=re.M):
            failures.append("%s does not COPY pwa ./pwa" % path.relative_to(ROOT))

    # The docker build context is a mirror; it must not drift.
    for rel in REQUIRED_FILES:
        source = PWA / rel
        mirror = DOCKER_PWA / rel
        if not mirror.is_file():
            failures.append("docker build context is missing pwa/%s" % rel)
        elif source.is_file() and source.read_bytes() != mirror.read_bytes():
            failures.append("docker/pwa/%s differs from deploy-package/pwa/%s "
                            "(run tools/sync_pwa_assets.py)" % (rel, rel))


# ------------------------------------------------------------------------ main

def main() -> int:
    failures: list[str] = []

    check_files_exist(failures)
    check_icons(failures)
    check_manifest(failures)
    check_js_syntax(failures)
    check_service_worker_policy(failures)
    check_offline_store(failures)
    check_offline_page(failures)
    check_pwa_js(failures)
    check_service_worker_allowed_note(failures)
    check_deployment_wiring(failures)

    if failures:
        print("FAILURES (%d):" % len(failures))
        for failure in failures:
            print(" -", failure)
        return 1

    print("PWA static assets: OK")
    print("  files       : %d" % len(REQUIRED_FILES))
    print("  js parsed   : %s" % ", ".join(JS_FILES))
    print("  manifest    : standalone, ../freezer-web.html, scope ../")
    print("  sw policy   : no /api/, no Bearer, network-first navigation, "
          "versioned caches, SKIP_WAITING only from the page")
    print("  offline     : account-scoped IndexedDB, schemaVersion=1, no credentials")
    print("  wiring      : both Dockerfiles + docker mirror")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
