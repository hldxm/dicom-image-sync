"""Cheap in-run progress poll for a coordinator run.

Reads only finished-case artifacts (results/<run>/cases/<id>/db-after.json) and
compares the V6 sync_job state against the catalog expectation embedded in
run-manifest.json. This is a heartbeat proxy for checkpoints, NOT a verdict:
the authoritative evaluation is case-results.jsonl written at run completion.
"""
from __future__ import annotations

import json
import sys
from pathlib import Path


def main() -> int:
    run_root = Path(sys.argv[1])
    manifest = json.loads((run_root / "run-manifest.json").read_text(encoding="utf-8"))
    sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
    from sync_testset.catalog import generate_catalog

    expected = {
        case.case_id: (case.family_id, case.expected_final_state, case.expected_kind.value)
        for case in generate_catalog(manifest["seed"], manifest["suite"])
    }

    finished: list[tuple[str, str, str | None, str | None]] = []
    for case_dir in (run_root / "cases").iterdir():
        after = case_dir / "db-after.json"
        if not after.is_file():
            continue
        snapshot = json.loads(after.read_text(encoding="utf-8"))
        jobs = snapshot.get("job") or []
        state = str(jobs[0].get("state")) if len(jobs) == 1 and jobs[0].get("state") is not None else None
        family, want, _kind = expected.get(case_dir.name, ("?", None, None))
        finished.append((case_dir.name, family, want, state))

    non_pass = [item for item in finished if item[3] != item[2]]
    print(f"finished={len(finished)}/{len(expected)} state_ok={len(finished) - len(non_pass)} state_mismatch={len(non_pass)}")
    for case_id, family, want, got in non_pass:
        print(f"  {case_id} {family} expected={want} actual={got}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
