from __future__ import annotations

import argparse
import shutil
from pathlib import Path


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--case-root", required=True)
    parser.add_argument("--final-root", required=True)
    args = parser.parse_args()
    case_root = Path(args.case_root).resolve()
    final_root = Path(args.final_root).resolve()
    event_root = case_root / "events" / "toctou"
    relative = (event_root / "target-relative.txt").read_text(encoding="utf-8").strip()
    target = (final_root / relative).resolve()
    target.relative_to(final_root)
    target.parent.mkdir(parents=True, exist_ok=True)
    with (event_root / "payload.bin").open("rb") as source, target.open("xb") as destination:
        shutil.copyfileobj(source, destination)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
