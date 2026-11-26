from __future__ import annotations

import argparse
import json
import sys
import unittest
from pathlib import Path

from .artifact_contract import (
    ArtifactContractViolation,
    inspect_artifact_contract,
    resolve_jar_path,
    resolve_profile_path,
)
from .catalog import generate_catalog, read_catalog, summary, write_catalog
from .compare import compare_runs, write_comparison
from .config import LocalConfig
from .coordinator import IntegrationCoordinator
from .manifest import build_manifest, write_manifest
from .materialize import materialize_case
from .reset import reset_local_environment
from .safety import assert_under_test_root


def _case_from_args(args) -> tuple[list, object]:
    cases = read_catalog(Path(args.catalog)) if args.catalog else generate_catalog(args.seed, args.suite)
    selected = next((case for case in cases if case.case_id == args.case_id), None)
    if selected is None:
        raise SystemExit(f"case not found: {args.case_id}")
    return cases, selected


def _csv_values(value: str) -> tuple[str, ...]:
    values = tuple(dict.fromkeys(item.strip().upper() for item in value.split(",") if item.strip()))
    if not values:
        raise argparse.ArgumentTypeError("comma-separated selection cannot be empty")
    return values


def command_catalog(args) -> int:
    cases = generate_catalog(args.seed, args.suite)
    write_catalog(cases, Path(args.output))
    print(json.dumps(summary(cases), ensure_ascii=False, indent=2))
    return 0


def command_materialize(args) -> int:
    _, case = _case_from_args(args)
    package_root = Path(__file__).resolve().parents[1]
    work_root = assert_under_test_root(Path(args.work_root), package_root / "work")
    result = materialize_case(case, work_root, args.file_limit)
    print(json.dumps({
        "caseId": case.case_id,
        "caseRoot": str(result.case_root),
        "ftpRoot": str(result.ftp_root),
        "finalRoot": str(result.final_root),
        "sourceFiles": len(result.source_manifest),
        "expectedFinalFiles": len(result.expected_final_manifest),
        "limited": result.limited,
    }, ensure_ascii=False, indent=2))
    return 0


def command_manifest(args) -> int:
    entries = build_manifest(Path(args.root))
    write_manifest(entries, Path(args.output))
    print(f"wrote {len(entries)} entries to {args.output}")
    return 0


def command_preflight(args) -> int:
    config = LocalConfig.load(Path(args.config))
    spec = config.application.with_jar(Path(args.jar)) if args.jar else config.application
    report = {
        "config": str(config.path),
        "testRoot": str(config.test_root),
        "resultsRoot": str(config.results_root),
        "application": config.application.name,
        "hooks": sorted(config.hooks),
        "connectionsChecked": bool(args.connect),
    }
    jar_path = resolve_jar_path(spec)
    if not jar_path.is_file():
        report["artifactContract"] = {"passed": False, "blockers": [f"JAR 不存在: {jar_path}"]}
        print(json.dumps(report, ensure_ascii=False, indent=2))
        return 2
    artifact_contract = inspect_artifact_contract(jar_path, resolve_profile_path(spec))
    report["artifactContract"] = artifact_contract.to_dict()
    if not artifact_contract.passed:
        print(json.dumps(report, ensure_ascii=False, indent=2))
        return 2
    if args.connect:
        IntegrationCoordinator(config).preflight()
    print(json.dumps(report, ensure_ascii=False, indent=2))
    return 0


def command_run(args) -> int:
    config = LocalConfig.load(Path(args.config))
    try:
        result = IntegrationCoordinator(config).run(
            suite=args.suite,
            seed=args.seed,
            jar_path=Path(args.jar) if args.jar else None,
            max_cases=args.max_cases,
            file_limit=args.file_limit,
            families=args.families or (),
            case_ids=args.cases or (),
            preset=args.preset,
            profile_path=Path(args.profile) if args.profile else None,
        )
    except ArtifactContractViolation as exc:
        print(json.dumps(exc.report.to_dict(), ensure_ascii=False, indent=2), file=sys.stderr)
        return 2
    except ValueError as exc:
        print(f"invalid test selection: {exc}", file=sys.stderr)
        return 2
    print(result)
    return 0


def command_reset(args) -> int:
    config = LocalConfig.load(Path(args.config))
    report = reset_local_environment(config)
    print(json.dumps(report, ensure_ascii=False, indent=2))
    return 0 if report["success"] else 2


def command_compare(args) -> int:
    comparison = compare_runs(
        [Path(path) for path in args.baseline],
        [Path(path) for path in args.candidate],
        baseline_label=args.baseline_label,
        candidate_label=args.candidate_label,
    )
    write_comparison(comparison, Path(args.output))
    print(json.dumps({
        "candidateHigherOverall": comparison["candidateHigherOverall"],
        "candidateNotWorseRecoverable": comparison["candidateNotWorseRecoverable"],
        "baselineFailCandidatePass": len(comparison["transitions"]["baselineFailCandidatePass"]),
        "baselinePassCandidateFail": len(comparison["transitions"]["baselinePassCandidateFail"]),
    }, ensure_ascii=False, indent=2))
    return 0


def command_selftest(args) -> int:
    root = Path(__file__).resolve().parents[1]
    suite = unittest.defaultTestLoader.discover(str(root / "tests"))
    result = unittest.TextTestRunner(verbosity=2).run(suite)
    return 0 if result.wasSuccessful() else 1


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(prog="sync-testset", description="dicom-image-sync local black-box test set")
    sub = parser.add_subparsers(dest="command", required=True)

    catalog = sub.add_parser("catalog", help="generate deterministic case catalog")
    catalog.add_argument("--suite", choices=("smoke", "full"), default="full")
    catalog.add_argument("--seed", type=int, default=2026082501)
    catalog.add_argument("--output", required=True)
    catalog.set_defaults(handler=command_catalog)

    materialize = sub.add_parser("materialize", help="materialize one case into a local work root")
    materialize.add_argument("--catalog")
    materialize.add_argument("--suite", choices=("smoke", "full"), default="smoke")
    materialize.add_argument("--seed", type=int, default=2026082501)
    materialize.add_argument("--case-id", required=True)
    materialize.add_argument("--work-root", required=True)
    materialize.add_argument("--file-limit", type=int)
    materialize.set_defaults(handler=command_materialize)

    manifest = sub.add_parser("manifest", help="write a SHA-256 file manifest")
    manifest.add_argument("--root", required=True)
    manifest.add_argument("--output", required=True)
    manifest.set_defaults(handler=command_manifest)

    preflight = sub.add_parser("preflight", help="validate local-only config and optionally connect")
    preflight.add_argument("--config", required=True)
    preflight.add_argument("--jar", help="override the configured JAR for artifact-contract validation")
    preflight.add_argument("--connect", action="store_true")
    preflight.set_defaults(handler=command_preflight)

    run = sub.add_parser("run", help="run cases against one application JAR")
    run.add_argument("--config", required=True)
    run.add_argument("--jar", help="override the single application JAR configured in local.json")
    run.add_argument("--suite", choices=("smoke", "full"), default="smoke")
    run.add_argument("--seed", type=int, default=2026082501)
    run.add_argument("--max-cases", type=int)
    run.add_argument("--file-limit", type=int)
    selectors = run.add_mutually_exclusive_group()
    selectors.add_argument("--families", type=_csv_values, help="comma-separated family IDs")
    selectors.add_argument("--cases", type=_csv_values, help="comma-separated exact case IDs")
    selectors.add_argument("--preset", choices=("dev", "nightly"))
    run.add_argument(
        "--profile",
        help="覆盖被测应用的 Spring profile（如 profiles/defaults-local.yml 做缺省值对照）",
    )
    run.set_defaults(handler=command_run)

    reset = sub.add_parser("reset", help="restore framework-owned LOCALTEST fault state")
    reset.add_argument("--config", required=True)
    reset.set_defaults(handler=command_reset)

    compare = sub.add_parser("compare", help="compare two independently produced JSONL result sets")
    compare.add_argument("--baseline", required=True, nargs="+")
    compare.add_argument("--candidate", required=True, nargs="+")
    compare.add_argument("--baseline-label", default="Baseline")
    compare.add_argument("--candidate-label", default="Candidate")
    compare.add_argument("--output", required=True)
    compare.set_defaults(handler=command_compare)

    selftest = sub.add_parser("selftest", help="run the framework's own unit tests")
    selftest.set_defaults(handler=command_selftest)
    return parser


def main(argv: list[str] | None = None) -> int:
    parser = build_parser()
    args = parser.parse_args(argv)
    try:
        return int(args.handler(args))
    except KeyboardInterrupt:
        return 130
    except Exception as exc:
        print(f"ERROR: {type(exc).__name__}: {exc}", file=sys.stderr)
        return 2


if __name__ == "__main__":
    raise SystemExit(main())
