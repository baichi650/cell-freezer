"""Run the repository test suite with a single command.

Usage:
    python tests/run_all.py            # run everything
    python tests/run_all.py tests/test_fs_storage_backend.py
"""

from __future__ import annotations

import importlib.util
import subprocess
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
TIMEOUT = 300


def collect() -> list[Path]:
    tests_dir = ROOT / "tests"
    files = sorted(p for p in tests_dir.glob("test_*") if p.is_file())
    files += sorted((ROOT / "deploy-package").glob("test_*.py"))
    return files


def command_for(path: Path) -> list[str] | None:
    if path.suffix == ".py":
        return [sys.executable, "-X", "utf8", str(path)]
    if path.suffix == ".cjs":
        return ["node", str(path)]
    return None


def main() -> int:
    if len(sys.argv) > 1:
        targets = [(Path(a) if Path(a).is_absolute() else (ROOT / a)).resolve() for a in sys.argv[1:]]
    else:
        targets = collect()

    failures: list[tuple[str, str]] = []
    ran = 0
    for path in targets:
        if not path.is_file():
            print(f"MISSING {path}")
            failures.append((str(path), "missing"))
            continue
        cmd = command_for(path)
        if cmd is None:
            continue
        rel = path.relative_to(ROOT)
        print(f"\n===== {rel} =====", flush=True)
        ran += 1
        try:
            result = subprocess.run(
                cmd,
                cwd=str(path.parent),
                capture_output=True,
                text=True,
                encoding="utf-8",
                errors="replace",
                timeout=TIMEOUT,
            )
        except FileNotFoundError as exc:
            print(f"SKIP (missing runtime): {exc}")
            ran -= 1
            continue
        except subprocess.TimeoutExpired:
            print("TIMEOUT")
            failures.append((str(rel), "timeout"))
            continue
        output = (result.stdout or "") + (result.stderr or "")
        lines = output.strip().splitlines()
        print("\n".join(lines[-20:])[:4000])
        print(f"EXIT {result.returncode}")
        if result.returncode != 0:
            failures.append((str(rel), str(result.returncode)))

    contract = ROOT / "android-app" / "tests" / "contract" / "test_server_contract.py"
    if not sys.argv[1:] and contract.is_file() and importlib.util.find_spec("pytest"):
        print(f"\n===== {contract.relative_to(ROOT)} =====", flush=True)
        ran += 1
        result = subprocess.run(
            [sys.executable, "-X", "utf8", "-m", "pytest", str(contract), "-q"],
            cwd=str(contract.parent),
            capture_output=True,
            text=True,
            encoding="utf-8",
            errors="replace",
            timeout=TIMEOUT,
        )
        print(((result.stdout or "") + (result.stderr or "")).strip()[-2000:])
        print(f"EXIT {result.returncode}")
        if result.returncode != 0:
            failures.append((str(contract.relative_to(ROOT)), str(result.returncode)))

    print("\n=== SUMMARY ===")
    for rel, code in failures:
        print(f"FAIL {code}: {rel}")
    print(f"{ran - len(failures)}/{ran} passed")
    return 1 if failures else 0


if __name__ == "__main__":
    raise SystemExit(main())
