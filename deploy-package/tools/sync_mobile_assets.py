"""Mirror deploy-package/mobile into the docker build context.

`deploy-package/docker/` is the build context for `deploy-package/docker/Dockerfile`
(see docker-compose.yml and .github/workflows/docker-publish.yml), so its
`COPY mobile ./mobile` can only see files inside that directory.

`deploy-package/mobile/` stays the single source of truth. Run this script after
changing anything under it, then rebuild the image.

Usage: python deploy-package/tools/sync_mobile_assets.py [--check]
"""

from __future__ import annotations

import argparse
import filecmp
import pathlib
import shutil
import sys

ROOT = pathlib.Path(__file__).resolve().parents[2]
SOURCE = ROOT / "deploy-package" / "mobile"
TARGET = ROOT / "deploy-package" / "docker" / "mobile"

FILES = [
    "index.html",
    "manifest.webmanifest",
    "sw.js",
    "README.md",
    "css/app.css",
    "assets/login-bg.jpg",
    "icons/icon-192.png",
    "icons/icon-512.png",
    "icons/icon-512-maskable.png",
    "icons/apple-touch-icon.png",
    "js/app.js",
    "js/version.js",
    "js/update.js",
    "js/i18n.js",
    "js/messages.js",
    "js/translation.js",
    "js/native.js",
    "js/api.js",
    "js/store.js",
    "js/model.js",
    "js/vial.js",
    "js/write.js",
    "js/ui.js",
    "js/util.js",
    "js/router.js",
    "js/views/tree.js",
    "js/views/fridge.js",
    "js/views/fridge-dial.js",
    "js/views/fridge-swipe.js",
    "js/views/grid.js",
    "js/screens/login.js",
    "js/screens/home.js",
    "js/screens/box.js",
    "js/screens/search.js",
    "js/screens/settings.js",
    "js/screens/account.js",
    "js/screens/admin.js",
    "js/screens/manage.js",
    "js/screens/mcp.js",
]


def collect() -> list[str]:
    missing = [rel for rel in FILES if not (SOURCE / rel).is_file()]
    if missing:
        raise SystemExit("source mobile assets are missing: %s" % ", ".join(missing))
    return FILES


def differences() -> list[str]:
    drift: list[str] = []
    for rel in FILES:
        source = SOURCE / rel
        target = TARGET / rel
        if not target.is_file():
            drift.append("missing in docker/mobile: %s" % rel)
            continue
        if not filecmp.cmp(source, target, shallow=False):
            drift.append("content differs: %s" % rel)
    return drift


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--check", action="store_true", help="report drift instead of copying")
    args = parser.parse_args()

    files = collect()
    drift = differences()

    if args.check:
        if drift:
            print("docker/mobile is out of date:")
            for item in drift:
                print(" -", item)
            print("run: python deploy-package/tools/sync_mobile_assets.py")
            return 1
        print("docker/mobile mirror is in sync (%d files)" % len(files))
        return 0

    for rel in files:
        target = TARGET / rel
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(SOURCE / rel, target)
    print("copied %d mobile assets to %s" % (len(files), TARGET.relative_to(ROOT)))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
