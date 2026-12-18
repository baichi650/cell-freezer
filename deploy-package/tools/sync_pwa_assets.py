"""Mirror deploy-package/pwa into the docker build context.

`deploy-package/docker/` is the build context for `deploy-package/docker/Dockerfile`
(see docker-compose.yml and .github/workflows/docker-publish.yml), so its
`COPY pwa ./pwa` can only see files that live inside that directory. The repo
already mirrors the front end and backend there (freezer-mobile.html,
freezer_app.py, i18n/), and this keeps the PWA assets in the same convention.

`deploy-package/pwa/` stays the single source of truth: run this script after
changing anything under it. `tests/test_pwa_assets.py` fails when the two trees
drift, so a stale mirror cannot ship silently.

Usage: python deploy-package/tools/sync_pwa_assets.py [--check]
"""

from __future__ import annotations

import argparse
import filecmp
import pathlib
import shutil
import sys

ROOT = pathlib.Path(__file__).resolve().parents[2]
SOURCE = ROOT / "deploy-package" / "pwa"
TARGET = ROOT / "deploy-package" / "docker" / "pwa"

# Everything the PWA needs at runtime. Kept explicit so a stray editor backup
# cannot end up in the image.
FILES = [
    "manifest.webmanifest",
    "sw.js",
    "pwa.js",
    "offline-store.js",
    "excel.js",
    "offline.html",
    "README.md",
    "icons/icon-192.png",
    "icons/icon-512.png",
    "icons/icon-512-maskable.png",
    "icons/apple-touch-icon.png",
    "icons/icon.svg",
]


def collect() -> list[str]:
    missing = [rel for rel in FILES if not (SOURCE / rel).is_file()]
    if missing:
        raise SystemExit("source PWA assets are missing: %s" % ", ".join(missing))
    return FILES


def differences() -> list[str]:
    drift: list[str] = []
    for rel in FILES:
        source = SOURCE / rel
        target = TARGET / rel
        if not target.is_file():
            drift.append("missing in docker/pwa: %s" % rel)
            continue
        if not filecmp.cmp(source, target, shallow=False):
            drift.append("content differs: %s" % rel)
    return drift


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--check", action="store_true",
                        help="report drift instead of copying")
    args = parser.parse_args()

    files = collect()
    drift = differences()

    if args.check:
        if drift:
            print("docker/pwa is out of date:")
            for item in drift:
                print(" -", item)
            print("run: python deploy-package/tools/sync_pwa_assets.py")
            return 1
        print("docker/pwa mirror is in sync (%d files)" % len(files))
        return 0

    for rel in files:
        target = TARGET / rel
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(SOURCE / rel, target)
    print("copied %d PWA assets to %s" % (len(files), TARGET.relative_to(ROOT)))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
