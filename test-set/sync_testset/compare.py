from __future__ import annotations

import json
from pathlib import Path
from typing import Sequence

from .results import read_results, summarize


def _paths(value: Path | Sequence[Path]) -> list[Path]:
    return [value] if isinstance(value, Path) else list(value)


def compare_runs(
    baseline_path: Path | Sequence[Path],
    candidate_path: Path | Sequence[Path],
    baseline_label: str = "Baseline",
    candidate_label: str = "Candidate",
) -> dict:
    baseline_paths = _paths(baseline_path)
    candidate_paths = _paths(candidate_path)
    if len(baseline_paths) != len(candidate_paths):
        raise ValueError("baseline and candidate result run counts must match")
    baseline_results = []
    candidate_results = []
    baseline = {}
    candidate = {}
    paired_manifests = []
    for run_index, (baseline_run, candidate_run) in enumerate(zip(baseline_paths, candidate_paths), start=1):
        baseline_run_results = read_results(baseline_run)
        candidate_run_results = read_results(candidate_run)
        baseline_manifest = _read_run_manifest(baseline_run)
        candidate_manifest = _read_run_manifest(candidate_run)
        if (baseline_manifest is None) != (candidate_manifest is None):
            raise ValueError(f"paired run {run_index} has a run-manifest on only one side")
        if baseline_manifest is not None and candidate_manifest is not None:
            for field in (
                "suite", "seed", "caseCount", "maxCases", "fileLimit", "families", "cases", "preset",
                "authoritative",
            ):
                if baseline_manifest.get(field) != candidate_manifest.get(field):
                    raise ValueError(
                        f"paired run {run_index} input mismatch for {field}: "
                        f"baseline={baseline_manifest.get(field)!r}, candidate={candidate_manifest.get(field)!r}"
                    )
            if (
                len(baseline_run_results) != baseline_manifest.get("caseCount")
                or len(candidate_run_results) != candidate_manifest.get("caseCount")
            ):
                raise ValueError(f"paired run {run_index} result count does not match run-manifest")
            paired_manifests.append({
                "seed": baseline_manifest.get("seed"),
                "suite": baseline_manifest.get("suite"),
                "authoritative": baseline_manifest.get("authoritative"),
            })
        else:
            baseline_seeds = {
                item.evidence.get("seed")
                for item in baseline_run_results
                if item.evidence.get("seed") is not None
            }
            candidate_seeds = {
                item.evidence.get("seed")
                for item in candidate_run_results
                if item.evidence.get("seed") is not None
            }
            if baseline_seeds and candidate_seeds and baseline_seeds != candidate_seeds:
                raise ValueError(
                    f"paired run {run_index} seed mismatch: "
                    f"baseline={baseline_seeds}, candidate={candidate_seeds}"
                )
        baseline_results.extend(baseline_run_results)
        candidate_results.extend(candidate_run_results)
        prefix = "" if len(baseline_paths) == 1 else f"run{run_index}:"
        baseline.update({f"{prefix}{item.case_id}": item for item in baseline_run_results})
        candidate.update({f"{prefix}{item.case_id}": item for item in candidate_run_results})
    manifest_seeds = [item["seed"] for item in paired_manifests]
    if len(manifest_seeds) > 1 and len(set(manifest_seeds)) != len(manifest_seeds):
        raise ValueError(f"duplicate seed in multi-run comparison: {manifest_seeds}")
    all_ids = sorted(baseline.keys() | candidate.keys())
    missing_baseline = sorted(candidate.keys() - baseline.keys())
    missing_candidate = sorted(baseline.keys() - candidate.keys())
    transitions = {
        "baselineFailCandidatePass": [],
        "bothPass": [],
        "bothFail": [],
        "baselinePassCandidateFail": [],
    }
    for case_id in all_ids:
        baseline_case = baseline.get(case_id)
        candidate_case = candidate.get(case_id)
        if not baseline_case or not candidate_case:
            continue
        baseline_pass = baseline_case.verdict == "PASS"
        candidate_pass = candidate_case.verdict == "PASS"
        if not baseline_pass and candidate_pass:
            transitions["baselineFailCandidatePass"].append(case_id)
        elif baseline_pass and candidate_pass:
            transitions["bothPass"].append(case_id)
        elif baseline_pass and not candidate_pass:
            transitions["baselinePassCandidateFail"].append(case_id)
        else:
            transitions["bothFail"].append(case_id)
    contract_differences: list[dict] = []
    for case_id in transitions["bothPass"]:
        baseline_case = baseline[case_id]
        candidate_case = candidate[case_id]
        baseline_contract = baseline_case.evidence.get("normalizedContract")
        candidate_contract = candidate_case.evidence.get("normalizedContract")
        if baseline_contract == candidate_contract and baseline_contract is not None:
            continue
        sections = sorted(
            key for key in set((baseline_contract or {}).keys()) | set((candidate_contract or {}).keys())
            if (baseline_contract or {}).get(key) != (candidate_contract or {}).get(key)
        )
        reason = (
            f"normalized contract differs in: {', '.join(sections)}"
            if sections else "normalized contract evidence is missing"
        )
        candidate_case.evidence.setdefault("unattributedDifferences", []).append(reason)
        contract_differences.append({"caseId": case_id, "sections": sections, "reason": reason})
    baseline_summary = summarize(baseline_results)
    candidate_summary = summarize(candidate_results)
    return {
        "labels": {"baseline": baseline_label, "candidate": candidate_label},
        "baseline": baseline_summary,
        "candidate": candidate_summary,
        "missingBaseline": missing_baseline,
        "missingCandidate": missing_candidate,
        "transitions": transitions,
        "candidateHigherOverall": candidate_summary["overall"]["rate"] > baseline_summary["overall"]["rate"],
        "candidateNotWorseRecoverable": candidate_summary["categories"].get("recoverable", {}).get("rate", 0)
        >= baseline_summary["categories"].get("recoverable", {}).get("rate", 0),
        "pairedRunCount": len(baseline_paths),
        "pairedInputs": paired_manifests,
        "unattributedContractDifferences": contract_differences,
    }


def _read_run_manifest(results_path: Path) -> dict | None:
    path = results_path.parent / "run-manifest.json"
    if not path.is_file():
        return None
    data = json.loads(path.read_text(encoding="utf-8"))
    if not isinstance(data, dict):
        raise ValueError(f"run-manifest root must be an object: {path}")
    return data


def write_comparison(comparison: dict, output: Path) -> None:
    output.parent.mkdir(parents=True, exist_ok=True)
    output.write_text(json.dumps(comparison, ensure_ascii=False, indent=2), encoding="utf-8")
    markdown = output.with_suffix(".md")
    baseline_label = comparison["labels"]["baseline"]
    candidate_label = comparison["labels"]["candidate"]
    baseline_rate = comparison["baseline"]["overall"]["rate"]
    candidate_rate = comparison["candidate"]["overall"]["rate"]
    lines = [
        "# 两次本地测试结果对比",
        "",
        f"- {baseline_label} 总体通过率：**{baseline_rate:.2%}**",
        f"- {candidate_label} 总体通过率：**{candidate_rate:.2%}**",
        f"- Baseline 失败、Candidate 通过：**{len(comparison['transitions']['baselineFailCandidatePass'])}**",
        f"- Baseline 通过、Candidate 失败：**{len(comparison['transitions']['baselinePassCandidateFail'])}**",
        f"- Candidate 总体是否更高：**{comparison['candidateHigherOverall']}**",
        f"- Candidate 可恢复异常是否不低于 Baseline：**{comparison['candidateNotWorseRecoverable']}**",
        f"- 未归因台账/影像/Oracle/文件差异：**{len(comparison['unattributedContractDifferences'])}**",
        "",
    ]
    if comparison["missingBaseline"] or comparison["missingCandidate"]:
        lines.extend([
            "## 用例集合不一致",
            "",
            f"- Baseline 缺少：{len(comparison['missingBaseline'])}",
            f"- Candidate 缺少：{len(comparison['missingCandidate'])}",
            "",
        ])
    markdown.write_text("\n".join(lines), encoding="utf-8")
