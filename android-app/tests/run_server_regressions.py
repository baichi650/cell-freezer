#!/usr/bin/env python3
"""Run the repository's server regression suites under a restricted sandbox.

The suites in ``tests/`` create their throw-away data roots with
``tempfile.mkdtemp``, which on Windows asks for mode 0700. Under this harness's
file sandbox that yields a DACL without inheritance, so the *next* ``mkdir``
inside it fails with ``PermissionError: [WinError 5]`` - it is a sandbox artefact,
not a server bug.

This runner patches ``tempfile.mkdtemp`` to create its directory with a plain
``mkdir`` (default inheritance) before importing the suite, then runs the suite's
own ``main()``. The test files themselves are not modified.

Usage::

    python android-app/tests/run_server_regressions.py
    python android-app/tests/run_server_regressions.py tests/test_private_read_isolation.py
"""
from __future__ import annotations

import importlib.util
import os
import pathlib
import sys
import tempfile
import uuid

try:
    sys.stdout.reconfigure(encoding="utf-8")
    sys.stderr.reconfigure(encoding="utf-8")
except Exception:  # noqa: BLE001
    pass

ROOT = pathlib.Path(__file__).resolve().parents[2]
SCRATCH = ROOT / ".tmp-regression"


def _plain_mkdtemp(suffix: str = "", prefix: str = "tmp", dir: str | None = None) -> str:
    """``tempfile.mkdtemp`` with normal directory inheritance."""
    base = pathlib.Path(dir) if dir else SCRATCH
    base.mkdir(parents=True, exist_ok=True)
    target = base / f"{prefix}{uuid.uuid4().hex[:8]}{suffix}"
    target.mkdir(exist_ok=False)
    return str(target)


def run(path: pathlib.Path) -> int:
    tempfile.mkdtemp = _plain_mkdtemp  # type: ignore[assignment]
    name = "_regression_" + path.stem
    spec = importlib.util.spec_from_file_location(name, path)
    module = importlib.util.module_from_spec(spec)
    sys.modules[name] = module
    sys.path.insert(0, str(path.parent))
    try:
        spec.loader.exec_module(module)
    finally:
        sys.path.pop(0)
    main = getattr(module, "main", None)
    if main is None:
        print(f"SKIP {path.name}: no main()")
        return 0
    return int(main())


def main() -> int:
    args = sys.argv[1:]
    if args:
        targets = [pathlib.Path(a) for a in args]
    else:
        targets = [
            ROOT / "tests" / "test_private_read_isolation.py",
            ROOT / "tests" / "probe_visibility_read_endpoints.py",
        ]
    failures = 0
    for target in targets:
        if not target.is_file():
            print(f"MISS {target}")
            failures += 1
            continue
        print("=" * 70)
        print(f"running {target.relative_to(ROOT)}")
        if run(target) != 0:
            failures += 1
    print("=" * 70)
    print(f"{len(targets) - failures}/{len(targets)} suites passed")
    return 1 if failures else 0


if __name__ == "__main__":
    raise SystemExit(main())
