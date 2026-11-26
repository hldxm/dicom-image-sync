import tempfile
import unittest
import json
from pathlib import Path

from sync_testset.compare import compare_runs
from sync_testset.models import CaseResult
from sync_testset.results import summarize, write_results


def result(case_id: str, application: str, verdict: str, category: str = "normal") -> CaseResult:
    evidence = {
        "safetyViolations": [],
        "normalizedContract": {"job": {"count": 1, "sha256": case_id}},
        "unattributedDifferences": [],
    }
    return CaseResult(
        case_id, application, verdict, category, case_id[:3],
        "REGISTERED", "REGISTERED" if verdict == "PASS" else "OBSERVING",
        1.0, [], evidence,
    )


class ResultTest(unittest.TestCase):
    def test_blocked_is_not_pass(self):
        data = summarize([result("A01-0001", "application-under-test", "BLOCKED")])
        self.assertEqual(1, data["overall"]["blocked"])
        self.assertFalse(data["gatePassed"])

    def test_auto_completion_gate_uses_all_normal_and_recoverable_cases(self):
        items = [result(f"A01-{index:04d}", "application-under-test", "PASS") for index in range(1, 100)]
        items.append(result("B01-0001", "application-under-test", "FAIL", "recoverable"))
        data = summarize(items)
        self.assertEqual(100, data["autoCompletion"]["total"])
        self.assertEqual(99, data["autoCompletion"]["completed"])
        self.assertAlmostEqual(0.99, data["autoCompletion"]["rate"])

    def test_unattributed_difference_is_a_hard_gate_failure(self):
        item = result("A01-0001", "application-under-test", "PASS")
        item.evidence["unattributedDifferences"] = ["unexpected row"]
        data = summarize([item])
        self.assertEqual(1, data["unattributedDifferences"])
        self.assertFalse(data["gatePassed"])

    def test_compare_detects_improvement_and_regression(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            baseline = root / "baseline.jsonl"
            candidate = root / "candidate.jsonl"
            write_results([result("A01-0001", "application-under-test", "FAIL"), result("A01-0002", "application-under-test", "PASS")], baseline)
            write_results([result("A01-0001", "application-under-test", "PASS"), result("A01-0002", "application-under-test", "FAIL")], candidate)
            comparison = compare_runs(baseline, candidate)
        self.assertEqual(["A01-0001"], comparison["transitions"]["baselineFailCandidatePass"])
        self.assertEqual(["A01-0002"], comparison["transitions"]["baselinePassCandidateFail"])

    def test_compare_rejects_unattributed_contract_difference_between_two_passes(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            baseline = result("A01-0001", "application-under-test", "PASS")
            candidate = result("A01-0001", "application-under-test", "PASS")
            candidate.evidence["normalizedContract"]["files"] = {"count": 1, "sha256": "different"}
            baseline_path = root / "baseline.jsonl"
            candidate_path = root / "candidate.jsonl"
            write_results([baseline], baseline_path)
            write_results([candidate], candidate_path)
            comparison = compare_runs(baseline_path, candidate_path)
        self.assertEqual(1, len(comparison["unattributedContractDifferences"]))
        self.assertEqual(1, comparison["candidate"]["unattributedDifferences"])
        self.assertFalse(comparison["candidate"]["gatePassed"])

    def test_compare_aggregates_paired_seed_runs_without_case_id_collision(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            baseline_paths = [root / "baseline1.jsonl", root / "baseline2.jsonl"]
            candidate_paths = [root / "candidate1.jsonl", root / "candidate2.jsonl"]
            write_results([result("A01-0001", "application-under-test", "FAIL")], baseline_paths[0])
            write_results([result("A01-0001", "application-under-test", "PASS")], baseline_paths[1])
            write_results([result("A01-0001", "application-under-test", "PASS")], candidate_paths[0])
            write_results([result("A01-0001", "application-under-test", "PASS")], candidate_paths[1])
            comparison = compare_runs(baseline_paths, candidate_paths)
        self.assertEqual(2, comparison["pairedRunCount"])
        self.assertEqual(["run1:A01-0001"], comparison["transitions"]["baselineFailCandidatePass"])
        self.assertEqual(["run2:A01-0001"], comparison["transitions"]["bothPass"])

    def test_compare_rejects_different_seed_manifests(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            baseline_dir, candidate_dir = root / "baseline", root / "candidate"
            baseline_dir.mkdir()
            candidate_dir.mkdir()
            baseline_results = baseline_dir / "case-results.jsonl"
            candidate_results = candidate_dir / "case-results.jsonl"
            write_results([result("A01-0001", "application-under-test", "PASS")], baseline_results)
            write_results([result("A01-0001", "application-under-test", "PASS")], candidate_results)
            base = {"suite": "full", "caseCount": 1, "fileLimit": None, "authoritative": True}
            (baseline_dir / "run-manifest.json").write_text(json.dumps({**base, "seed": 1}), encoding="utf-8")
            (candidate_dir / "run-manifest.json").write_text(json.dumps({**base, "seed": 2}), encoding="utf-8")
            with self.assertRaises(ValueError):
                compare_runs(baseline_results, candidate_results)


if __name__ == "__main__":
    unittest.main()
