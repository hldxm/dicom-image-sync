import json
import tempfile
import threading
import unittest
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import Mock, patch

from sync_testset.catalog import generate_catalog
from sync_testset.coordinator import IntegrationCoordinator, should_stop_on_terminal
from sync_testset.engine import ApplicationSpec
from sync_testset.materialize import attach_stale_staging_trace, materialize_case


def _case(family_id: str, predicate=lambda _case: True):
    return next(
        case for case in generate_catalog(2026082501, "full")
        if case.family_id == family_id and predicate(case)
    )


class CoordinatorV6Test(unittest.TestCase):
    def test_dead_application_fails_before_case_setup(self):
        coordinator = object.__new__(IntegrationCoordinator)
        supervisor = SimpleNamespace(
            spec=SimpleNamespace(name="application-under-test"),
            is_running=lambda: False,
        )
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            result = coordinator._run_case(
                _case("A01"), root / "work", root / "results",
                supervisor, object(), {}, None,
            )
        self.assertEqual("FAIL", result.verdict)
        self.assertEqual("application-process", result.evidence["phase"])

    def test_empty_selection_fails_before_environment_preflight(self):
        coordinator = object.__new__(IntegrationCoordinator)
        coordinator.preflight = Mock(side_effect=AssertionError("preflight must not run"))
        with self.assertRaisesRegex(ValueError, "absent from smoke suite"):
            coordinator.run("smoke", 2026082501, families=("D13",))
        coordinator.preflight.assert_not_called()

    def test_d13_seed_shape_error_is_isolated_as_a_case_result(self):
        coordinator = object.__new__(IntegrationCoordinator)
        coordinator.db = SimpleNamespace(
            cleanup_case=lambda _case: None,
            seed_case=lambda _case, _materialized: 17,
            collect=lambda _case: SimpleNamespace(job=()),
        )
        supervisor = SimpleNamespace(
            spec=SimpleNamespace(name="application-under-test"),
            log_dir=None,
        )
        hooks = SimpleNamespace(supports=lambda _name: False)
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            materialized = SimpleNamespace(case_root=root / "case")
            with patch("sync_testset.coordinator.materialize_case", return_value=materialized):
                result = coordinator._run_case(
                    _case("D13"), root / "work", root / "results",
                    supervisor, hooks, {}, None,
                )
        self.assertEqual("FAIL", result.verdict)
        self.assertIsNone(result.actual_state)
        self.assertEqual("case-setup", result.evidence["phase"])
        self.assertIn("exactly one seeded sync_job row", result.failures[0])

    def test_application_spec_overrides_exactly_one_jar(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            spec = ApplicationSpec(
                "application-under-test",
                ("java", "-jar", "artifact/app-under-test.jar", "--spring.profiles.active=local"),
                root,
                startup_seconds=0,
            )
            overridden = spec.with_jar(root / "replacement.jar")
        self.assertTrue(overridden.command[2].endswith("replacement.jar"))
        self.assertEqual("--spring.profiles.active=local", overridden.command[3])

    def test_artifact_evidence_contains_sha256(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            artifact = root / "application.jar"
            artifact.write_bytes(b"LOCALTEST-V6-JAR")
            spec = ApplicationSpec("test", ("java", "-jar", str(artifact)), root, startup_seconds=0)
            evidence = IntegrationCoordinator._artifact_evidence(spec)
        self.assertTrue(evidence["exists"])
        self.assertEqual(64, len(evidence["sha256"]))

    def test_config_location_is_forwarded_through_the_process_environment(self):
        with tempfile.TemporaryDirectory() as directory:
            spec = ApplicationSpec(
                "application-under-test",
                ("java", "-jar", "app.jar", "--spring.config.location=file:profiles/application-local.yml"),
                Path(directory),
                startup_seconds=0,
            )
            compatible = IntegrationCoordinator._boot_env_compat(spec)
        self.assertEqual(
            "file:profiles/application-local.yml",
            compatible.env["SPRING_CONFIG_LOCATION"],
        )

    def test_manual_ledger_reset_records_an_explicit_harness_boundary(self):
        case = _case("A10", lambda item: item.fault.get("reviveFrom") == "REGISTERED")
        calls = []
        coordinator = object.__new__(IntegrationCoordinator)
        coordinator.config = SimpleNamespace(cycle_seconds=0.001)
        coordinator.db = SimpleNamespace(
            current_state=lambda _case: "REGISTERED",
            reset_job_for_retry=lambda _case: calls.append("reset") or 1,
        )
        coordinator._deadline_seconds = lambda _case: 1.0
        boundary = threading.Event()
        with tempfile.TemporaryDirectory() as directory:
            materialized = materialize_case(case, Path(directory), file_limit=2)
            coordinator._manual_ledger_reset(case, materialized, boundary)
            evidence = json.loads((
                materialized.case_root / "events" / "ledger-reset.json"
            ).read_text(encoding="utf-8"))
        self.assertEqual(["reset"], calls)
        self.assertTrue(boundary.is_set())
        self.assertEqual("OBSERVING", evidence["resetTo"])

    def test_append_fixture_waits_for_registered_then_moves_to_appending(self):
        case = _case("A06", lambda item: bool(item.initial.get("appendRound")))
        coordinator = object.__new__(IntegrationCoordinator)
        coordinator.config = SimpleNamespace(cycle_seconds=0.001)
        coordinator.db = SimpleNamespace(
            current_state=lambda _case: "REGISTERED",
            mark_appending=lambda _case: 1,
        )
        coordinator._deadline_seconds = lambda _case: 1.0
        boundary = threading.Event()
        with tempfile.TemporaryDirectory() as directory:
            materialized = materialize_case(case, Path(directory), file_limit=4)
            descriptor = json.loads((
                materialized.case_root / "events" / "append-arrival" / "arrival.json"
            ).read_text(encoding="utf-8"))
            coordinator._append_after_first_registration(case, materialized, boundary)
            target = materialized.ftp_root / descriptor["targetRelative"]
            self.assertTrue(target.is_file())
            self.assertTrue((
                materialized.case_root / "events" / "append-arrival" / "released.json"
            ).is_file())
        self.assertTrue(boundary.is_set())

    def test_pending_sweep_fixture_reveals_one_file_and_seeds_one_fact(self):
        case = _case("A11")
        coordinator = object.__new__(IntegrationCoordinator)
        coordinator.db = SimpleNamespace(insert_pending_artifact=Mock(return_value=1))
        with tempfile.TemporaryDirectory() as directory:
            materialized = materialize_case(case, Path(directory), file_limit=4)
            descriptor_path = (
                materialized.case_root / "events" / "append-arrival" / "arrival.json"
            )
            descriptor = json.loads(descriptor_path.read_text(encoding="utf-8"))
            target = materialized.ftp_root / descriptor["targetRelative"]
            self.assertFalse(target.exists())

            coordinator._prepare_pending_sweep(case, materialized)

            self.assertTrue(target.is_file())
            self.assertTrue((descriptor_path.parent / "pending-seeded.json").is_file())
            coordinator.db.insert_pending_artifact.assert_called_once_with(
                case, materialized, descriptor["targetRelative"]
            )

    def test_unknown_root_fixture_seeds_high_watermark_before_reveal(self):
        case = _case("E08")
        coordinator = object.__new__(IntegrationCoordinator)
        coordinator.db = SimpleNamespace(force_scan_cursor=Mock())
        with tempfile.TemporaryDirectory() as directory:
            materialized = materialize_case(case, Path(directory), file_limit=2)
            descriptor_path = (
                materialized.case_root / "events" / "source-arrival" / "arrivals.json"
            )
            arrivals = json.loads(descriptor_path.read_text(encoding="utf-8"))
            self.assertTrue(arrivals)
            self.assertTrue(all(
                not (materialized.ftp_root / item["targetRelative"]).exists()
                for item in arrivals
            ))

            coordinator._release_unknown_below_watermark(case, materialized)

            coordinator.db.force_scan_cursor.assert_called_once_with(
                case.hospital_profile,
                "INCREMENTAL",
                case.fault["watermarkPath"],
                case.fault["watermarkMtimeFutureMinutes"],
            )
            self.assertTrue(all(
                (materialized.ftp_root / item["targetRelative"]).is_file()
                for item in arrivals
            ))
            self.assertTrue((
                materialized.case_root / "events" / "unknown-below-watermark.json"
            ).is_file())

    def test_same_path_mutation_waits_for_two_scans_and_changes_the_exact_file(self):
        case = _case("E09")
        coordinator = object.__new__(IntegrationCoordinator)
        coordinator.db = SimpleNamespace(
            hospital_events=Mock(side_effect=[[], [{}], [{}], [{}, {}]]),
            job_event_count=lambda _case, _event_type: 0,
        )
        with tempfile.TemporaryDirectory() as directory:
            materialized = materialize_case(case, Path(directory), file_limit=2)
            event_dir = materialized.case_root / "events" / "same-path-mutation"
            descriptor = json.loads((event_dir / "mutation.json").read_text(encoding="utf-8"))

            coordinator._mutate_registered_same_path(case, materialized)

            target = materialized.ftp_root / descriptor["targetRelative"]
            observed = json.loads((event_dir / "observed.json").read_text(encoding="utf-8"))
            self.assertEqual(descriptor["mutatedSha256"], observed["observedSha256"])
            self.assertEqual(descriptor["mutatedSize"], target.stat().st_size)
            self.assertNotEqual(descriptor["originalSha256"], observed["observedSha256"])
            self.assertEqual(4, coordinator.db.hospital_events.call_count)

    def test_d13_residue_probe_observes_both_part_and_ready_files(self):
        case = _case("D13")
        with tempfile.TemporaryDirectory() as directory:
            materialized = materialize_case(case, Path(directory), file_limit=2)
            materialized = attach_stale_staging_trace(case, materialized, 23)
            self.assertTrue(IntegrationCoordinator._has_stale_staging_residue(materialized))
            for root in materialized.final_case_roots:
                if ".sync-staging" in root.as_posix():
                    for path in (materialized.final_root / root).rglob("*"):
                        if path.is_file():
                            path.unlink()
            self.assertFalse(IntegrationCoordinator._has_stale_staging_residue(materialized))

    def test_pr_v5_scheduled_recheck_review_reports_only_foreign_failures(self):
        from sync_testset.models import CaseResult

        coordinator = object.__new__(IntegrationCoordinator)
        # key 是 sync_job 数字主键；产品日志按 {hospital}/{jobId} 打印（VerificationScheduler）。
        coordinator._visibility_keys = {"D14-0001": "4213"}
        results = [CaseResult(
            case_id="D14-0001", application="x", verdict="PASS", category="high-risk",
            family_id="D14", expected_state="REGISTERED", actual_state="REGISTERED",
            duration_seconds=1.0,
        )]
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            # 空结果目录：没有日志就没有实账结论。
            self.assertEqual([], coordinator._review_scheduler_rechecks(root, results))
            (root / "process").mkdir()
            (root / "process" / "stdout.log").write_text(
                "复核通过，验证备注已自愈清除: job=4213\n"
                "可见性验证通过: job=4214\n"
                "复核未通过: xxx3/4215 reportId=1 事实=[可见性缺失]\n"
                "复核未通过: xxx3/4213 reportId=9 事实=[文件缺失]\n"
                "复核单检查异常（继续）: xxx3/4213 空指针\n"
                "复核单检查异常（继续）: xxx3/4216 连接失败\n",
                encoding="utf-8",
            )
            findings = coordinator._review_scheduler_rechecks(root, results)
            # D14 的 job=4213 三行（未通过/异常/自愈清除）按 job 号排除，
            # 剩下两条外来复核失败都是要上报的实账。
            self.assertEqual(2, len(findings))
            self.assertEqual({"process/stdout.log"}, {x["log"] for x in findings})
            self.assertTrue(all("4213" not in x["line"] for x in findings))

    def test_deadline_doubles_for_append_and_manual_revival(self):
        coordinator = object.__new__(IntegrationCoordinator)
        coordinator.config = SimpleNamespace(deadline_for=lambda _name: 100.0)
        self.assertEqual(200.0, coordinator._deadline_seconds(_case("A10")))
        a06_append = next(
            item for item in sorted(
                (x for x in generate_catalog(2026082501, "full")
                 if x.family_id == "A06" and x.initial.get("appendRound")
                 and x.file_count <= 500),
                key=lambda item: item.case_id,
            )
        )
        self.assertEqual(200.0, coordinator._deadline_seconds(a06_append))
        self.assertEqual(200.0, coordinator._deadline_seconds(_case("A11")))

    def test_revive_midway_terminal_never_fails_the_case_early(self):
        # E03 教训（2026-09-01 定向复验）：旧实现按"复活证据落盘后即可按
        # 终态收车"，载荷投递后 0.25s 就采样收车，产品物理上来不及完成
        # 扫描→复活→下载→注册，FAIL 判定不成立。复活链（B11/E03）的
        # 终态是中途站，只能等期望终态或 deadline 兜底。
        for family in ("B11", "E03"):
            for state in ("EMPTY_SOURCE", "FTP_BLOCKED", "QUARANTINED", "CANCELLED"):
                self.assertFalse(
                    should_stop_on_terminal(state, "REGISTERED", family),
                    f"{family} must not fail-fast on midway terminal {state}",
                )
        # 非复活族照旧快速收车：失败终态不必陪跑整个 deadline。
        self.assertTrue(should_stop_on_terminal("QUARANTINED", "REGISTERED", "D01"))
        self.assertTrue(should_stop_on_terminal("EMPTY_SOURCE", "REGISTERED", "E05"))
        # 期望终态本身走成功收车路径，不归提前收车管。
        self.assertFalse(should_stop_on_terminal("REGISTERED", "REGISTERED", "D01"))
        self.assertFalse(should_stop_on_terminal(None, "REGISTERED", "D01"))
        # 旧的"复活证据门控后即可收车"实现不得回潮。
        source = (
            Path(__file__).resolve().parents[1] / "sync_testset" / "coordinator.py"
        ).read_text(encoding="utf-8")
        self.assertNotIn("revive_evidence.is_file()", source)


if __name__ == "__main__":
    unittest.main()
