from __future__ import annotations

import json
from collections import Counter, defaultdict
from pathlib import Path
from typing import Iterable

from .models import CaseResult


GATES = {
    "normal": 0.995,
    "recoverable": 0.95,
    "permanent": 0.99,
    "high-risk": 0.95,
    "overall": 0.98,
    "auto-completion": 0.98,
}


def write_results(results: Iterable[CaseResult], output: Path) -> None:
    output.parent.mkdir(parents=True, exist_ok=True)
    with output.open("w", encoding="utf-8") as stream:
        for result in results:
            stream.write(json.dumps(result.to_dict(), ensure_ascii=False, default=str) + "\n")


def read_results(path: Path) -> list[CaseResult]:
    results: list[CaseResult] = []
    for line in path.read_text(encoding="utf-8").splitlines():
        if line.strip():
            results.append(CaseResult(**json.loads(line)))
    return results


def summarize(results: Iterable[CaseResult]) -> dict:
    result_list = list(results)
    by_category: dict[str, list[CaseResult]] = defaultdict(list)
    for result in result_list:
        by_category[result.category].append(result)

    def stats(items: list[CaseResult]) -> dict:
        total = len(items)
        passed = sum(item.verdict == "PASS" for item in items)
        blocked = sum(item.verdict == "BLOCKED" for item in items)
        failed = total - passed - blocked
        return {"total": total, "passed": passed, "failed": failed, "blocked": blocked, "rate": passed / total if total else 0.0}

    categories = {category: stats(items) for category, items in sorted(by_category.items())}
    overall = stats(result_list)
    completable = [item for item in result_list if item.category in {"normal", "recoverable"}]
    auto_completed = sum(item.actual_state == "REGISTERED" for item in completable)
    auto_completion = {
        "total": len(completable),
        "completed": auto_completed,
        "rate": auto_completed / len(completable) if completable else 0.0,
    }
    safety = sum(len(result.evidence.get("safetyViolations", [])) for result in result_list)
    unattributed = sum(len(result.evidence.get("unattributedDifferences", [])) for result in result_list)
    gate_failures: list[str] = []
    for category in ("normal", "recoverable", "permanent", "high-risk"):
        if category in categories and categories[category]["rate"] < GATES[category]:
            gate_failures.append(f"{category} rate below gate: {categories[category]['rate']:.4f} < {GATES[category]:.4f}")
    if overall["rate"] < GATES["overall"]:
        gate_failures.append(f"overall rate below gate: {overall['rate']:.4f} < {GATES['overall']:.4f}")
    if auto_completion["rate"] < GATES["auto-completion"]:
        gate_failures.append(
            f"A+B auto-completion rate below gate: {auto_completion['rate']:.4f} < {GATES['auto-completion']:.4f}"
        )
    if safety:
        gate_failures.append(f"data safety violations: {safety}")
    if unattributed:
        gate_failures.append(f"unattributed table/file differences: {unattributed}")
    if overall["blocked"]:
        gate_failures.append(f"blocked cases are not passes: {overall['blocked']}")
    return {
        "overall": overall,
        "categories": categories,
        "verdicts": dict(Counter(result.verdict for result in result_list)),
        "dataSafetyViolations": safety,
        "unattributedDifferences": unattributed,
        "autoCompletion": auto_completion,
        "gatePassed": not gate_failures,
        "gateFailures": gate_failures,
    }


def write_summary(results: Iterable[CaseResult], path: Path, application: str, seed: int, suite: str, authoritative: bool) -> dict:
    result_list = list(results)
    data = summarize(result_list)
    lines = [
        f"# {application} 本地测试结果",
        "",
        f"- suite: `{suite}`",
        f"- seed: `{seed}`",
        f"- authoritative: `{str(authoritative).lower()}`",
        f"- gate passed: `{str(data['gatePassed'] and authoritative).lower()}`",
        "",
        "| 类别 | 总数 | 通过 | 失败 | 阻塞 | 通过率 |",
        "|---|---:|---:|---:|---:|---:|",
    ]
    for category, stats in data["categories"].items():
        lines.append(f"| {category} | {stats['total']} | {stats['passed']} | {stats['failed']} | {stats['blocked']} | {stats['rate']:.2%} |")
    overall = data["overall"]
    lines.append(f"| **overall** | **{overall['total']}** | **{overall['passed']}** | **{overall['failed']}** | **{overall['blocked']}** | **{overall['rate']:.2%}** |")
    lines.extend([
        "",
        f"A+B 可完成检查自动完成率：**{data['autoCompletion']['rate']:.2%}** "
        f"({data['autoCompletion']['completed']}/{data['autoCompletion']['total']})",
        f"数据安全违规：**{data['dataSafetyViolations']}**",
        f"未归因台账/影像/Oracle/文件差异：**{data['unattributedDifferences']}**",
        "",
    ])
    if not authoritative:
        lines.append("> 本轮是冒烟集或使用了用例/文件截断，只用于开发调试和快速回归，不构成正式验收。")
        lines.append("")
    if data["gateFailures"]:
        lines.append("## 门禁失败")
        lines.append("")
        lines.extend(f"- {failure}" for failure in data["gateFailures"])
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text("\n".join(lines) + "\n", encoding="utf-8")
    return data
