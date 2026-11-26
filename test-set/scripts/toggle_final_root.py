from __future__ import annotations

import argparse
import time
from pathlib import Path


def validate(root: Path) -> Path:
    resolved = root.resolve()
    if "test-set" not in {part.lower() for part in resolved.parts} or "work" not in {part.lower() for part in resolved.parts}:
        raise RuntimeError(f"final root must be under test-set/work: {resolved}")
    return resolved


def rename_with_retry(source: Path, target: Path, attempts: int = 10, delay: float = 0.5) -> None:
    """Windows denies renaming a directory while any handle inside is open.

    The tested application can still hold a handle from the previous case
    when this hook fires (run 1787786780 D09-0001: WinError 5 exactly when
    the previous publish finished), so retry briefly before giving up.
    """
    for attempt in range(attempts):
        try:
            source.rename(target)
            return
        except PermissionError:
            if attempt == attempts - 1:
                raise
            time.sleep(delay)


def offline(root: Path) -> None:
    backup = root.with_name(root.name + ".localtest-offline")
    if backup.exists() and root.is_file():
        return
    if backup.exists():
        raise RuntimeError(f"offline backup already exists: {backup}")
    root.mkdir(parents=True, exist_ok=True)
    rename_with_retry(root, backup)
    root.write_bytes(b"LOCALTEST-FINAL-ROOT-UNAVAILABLE")


def online(root: Path) -> None:
    backup = root.with_name(root.name + ".localtest-offline")
    if root.is_file():
        root.unlink()
    if backup.exists():
        rename_with_retry(backup, root)
    else:
        root.mkdir(parents=True, exist_ok=True)


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("mode", choices=("offline", "online"))
    parser.add_argument("--root", required=True)
    args = parser.parse_args()
    root = validate(Path(args.root))
    offline(root) if args.mode == "offline" else online(root)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
