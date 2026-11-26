import tempfile
import unittest
from datetime import datetime, timedelta
from pathlib import Path

from sync_testset.assertions import evaluate_case, evaluate_discovery_extras, validate_state_trajectory
from sync_testset.catalog import generate_catalog
from sync_testset.database import DatabaseSnapshot


def snapshot(state: str, *, message=None, registered_at=None, events=()):
    return DatabaseSnapshot(
        job=({"id": 1, "state": state, "message": message,
              "verify_remark": None, "registered_at": registered_at},),
        artifacts=(), ledger_series=(), events=tuple(events), image360=(),
        oracle_study=(), oracle_series=(), oracle_image=(),
    )


class AssertionTest(unittest.TestCase):
    def test_quiet_window_probe_rejects_message_event_or_early_registration(self):
        case = next(
            item for item in generate_catalog(2026082501, "smoke")
            if item.family_id == "B03" and item.fault.get("quietWindowProbe")
        )
        anchor = datetime(2026, 8, 29, 12, 0, 0)
        before = snapshot("PARSED")
        before.job[0]["stable_since"] = anchor
        after = snapshot("REGISTERED", registered_at=anchor + timedelta(milliseconds=400))
        after.job[0]["study_instance_uid"] = case.study_uid
        trajectory = [{
            "time": 1.0,
            "state": "PARSED",
            "message": "静默窗口等待中",
            "stableSince": str(anchor),
            "claimToken": None,
            "eventCount": 1,
        }]
        with tempfile.TemporaryDirectory() as tmp:
            outcome = evaluate_case(
                case, after, Path(tmp), (), before_snapshot=before, trajectory=trajectory,
            )
        joined = "\n".join(outcome.failures)
        self.assertIn("quiet-window PARSED interval changed sync_job.message", joined)
        self.assertIn("quiet-window elapsed only", joined)
    def test_sampled_legal_state_chain_allows_skipped_fast_states(self):
        failures = validate_state_trajectory([
            {"state": "DISCOVERED"}, {"state": "TRANSFERRING"},
            {"state": "PARSED"}, {"state": "REGISTERED"},
        ])
        self.assertEqual([], failures)

    def test_illegal_terminal_change_is_rejected(self):
        failures = validate_state_trajectory([
            {"state": "QUARANTINED"}, {"state": "OBSERVING"},
        ])
        self.assertTrue(any("illegal" in item for item in failures))

    def test_harness_boundary_starts_a_new_trajectory_segment(self):
        failures = validate_state_trajectory([
            {"state": "REGISTERED"},
            {"state": "OBSERVING", "harnessBoundary": True},
            {"state": "REGISTERED"},
        ], manual_reset_expected=True)
        self.assertEqual([], failures)

    def test_empty_source_case_uses_sync_job_not_exam_status(self):
        case = next(x for x in generate_catalog(2026082501) if x.family_id == "C06")
        with tempfile.TemporaryDirectory() as tmp:
            outcome = evaluate_case(case, snapshot("EMPTY_SOURCE", message="源端目录持续为空"), Path(tmp), ())
        self.assertTrue(outcome.passed, outcome.failures + outcome.safety_violations)
        self.assertEqual("EMPTY_SOURCE", outcome.actual_state)

    def test_unknown_event_type_is_a_failure(self):
        case = next(x for x in generate_catalog(2026082501) if x.family_id == "C06")
        with tempfile.TemporaryDirectory() as tmp:
            outcome = evaluate_case(
                case,
                snapshot("EMPTY_SOURCE", events=({"event_type": "legacy.status.changed"},)),
                Path(tmp), (),
            )
        self.assertTrue(any("unsupported event" in item for item in outcome.failures))

    def test_guard_preempted_event_is_legal_under_fault_injection(self):
        case = next(x for x in generate_catalog(2026082501) if x.family_id == "C02")
        assert case.fault, "C02 用例必须带故障配置，否则负断言判据不成立"
        with tempfile.TemporaryDirectory() as tmp:
            outcome = evaluate_case(
                case,
                snapshot(
                    "FTP_BLOCKED",
                    events=({"event_type": "job.guard-preempted", "detail": "download: lease=PT3S"},),
                ),
                Path(tmp), (),
            )
        self.assertFalse(any("unsupported event" in item for item in outcome.failures))
        self.assertFalse(any("hang-guard" in item for item in outcome.failures))

    def test_hang_guard_events_fail_on_normal_path(self):
        case = next(
            x for x in generate_catalog(2026082501)
            if x.family_id == "A01" and not x.fault
        )
        with tempfile.TemporaryDirectory() as tmp:
            outcome = evaluate_case(
                case,
                snapshot(
                    "REGISTERED",
                    registered_at="2026-08-29 12:00:00",
                    events=({"event_type": "download.dispatch-stalled"},),
                ),
                Path(tmp), (),
            )
        self.assertTrue(any("hang-guard" in item for item in outcome.failures))

    def test_append_event_detail_must_match_the_registered_row_set(self):
        case = next(
            x for x in generate_catalog(2026082501)
            if x.family_id == "A06" and x.initial.get("appendRound")
        )
        data = snapshot(
            "REGISTERED",
            registered_at="2026-08-29 12:00:00",
            events=({"event_type": "append.registered", "detail": "追加注册完成 series=9 images=9"},),
        )
        with tempfile.TemporaryDirectory() as tmp:
            outcome = evaluate_case(case, data, Path(tmp), ())
        self.assertTrue(any("detail count mismatch" in item for item in outcome.failures))

    def test_pending_sweep_requires_one_sweep_appending_event(self):
        case = next(x for x in generate_catalog(2026082501) if x.family_id == "A11")
        data = snapshot(
            "REGISTERED",
            registered_at="2026-08-29 12:00:00",
            events=({"event_type": "append.registered", "detail": "追加注册完成 series=0 images=0"},),
        )
        data.job[0]["study_instance_uid"] = case.study_uid
        with tempfile.TemporaryDirectory() as tmp:
            outcome = evaluate_case(case, data, Path(tmp), ())
        self.assertTrue(any("PENDING sweep" in item for item in outcome.failures))

    def test_a10_replay_from_registered_row_expects_the_append_event(self):
        # 指导 §3.2：追加轮判据＝"registered_at 已非空再走注册"。A10 人工
        # 复位重放的正是终态行（造数 registeredAtPresent），复走注册按契约
        # 就得写 append.registered——2026-09-01 A10-0001 实跑曾按"重放不得
        # 出追加事件"误判 FAIL。
        replay = next(
            x for x in generate_catalog(2026082501)
            if x.family_id == "A10"
            and x.fault.get("reviveVariant") == "registered-replay"
        )
        data = snapshot(
            "REGISTERED",
            registered_at="2026-08-29 12:00:00",
            events=({"event_type": "append.registered", "detail": "追加注册完成 series=0 images=0"},),
        )
        data.job[0]["study_instance_uid"] = replay.study_uid
        with tempfile.TemporaryDirectory() as tmp:
            outcome = evaluate_case(replay, data, Path(tmp), ())
        self.assertFalse(
            any("unexpectedly" in item for item in outcome.failures),
            outcome.failures,
        )

        # 反向钉子：真正的首注册（registered_at 从未落过）出 append 事件仍是失败。
        first = next(x for x in generate_catalog(2026082501) if x.family_id == "A01")
        with tempfile.TemporaryDirectory() as tmp:
            outcome = evaluate_case(
                first,
                snapshot(
                    "REGISTERED",
                    registered_at="2026-08-29 12:00:00",
                    events=({"event_type": "append.registered", "detail": "追加注册完成 series=0 images=0"},),
                ),
                Path(tmp), (),
            )
        self.assertTrue(any("unexpectedly" in item for item in outcome.failures))

    def test_e03_revive_clears_counters_but_trajectory_witnesses_the_terminal(self):
        # 2026-09-01 公平窗口实测：复活成功的产品把 empty_observation_count
        # 清零，"走过终态"的证据只能在轨迹采样里找；按最终台账计数断言会把
        # 复活成功的包误判 FAIL。
        case = next(x for x in generate_catalog(2026082501) if x.family_id == "E03")
        data = snapshot(
            "REGISTERED",
            registered_at="2026-08-29 12:00:00",
            events=(
                {"event_type": "job.discovered"},
                {"event_type": "job.revived", "detail": "复活: EMPTY_SOURCE→OBSERVING"},
            ),
        )
        data.job[0]["remote_study_root"] = "cases/E03-0001/study-00117"
        data.job[0]["empty_observation_count"] = 0
        hospital_events = ({"event_type": "scan.completed"}, {"event_type": "watermark.advanced"})
        scan_cursor = {"last_success_at": "2026-09-01 18:00:00", "scan_mode": "FULL"}
        witnessed = (
            {"state": "OBSERVING"}, {"state": "EMPTY_SOURCE"}, {"state": "REGISTERED"},
        )
        failures = evaluate_discovery_extras(
            case, data, hospital_events, scan_cursor,
            "cases/E03-0001/study-00117", trajectory=witnessed,
        )
        self.assertFalse(
            any("计数全为 0" in item or "均未见复活前终态" in item for item in failures),
            failures,
        )

        # 反向钉子：轨迹从未走过终态就"复活"，且协调器证据缺席，终态观测缺失必须报失败。
        failures = evaluate_discovery_extras(
            case, data, hospital_events, scan_cursor,
            "cases/E03-0001/study-00117",
            trajectory=({"state": "OBSERVING"}, {"state": "REGISTERED"}),
        )
        self.assertTrue(
            any("均未见复活前终态" in item for item in failures),
            failures,
        )

        # 正向钉子（2026-09-02）：轨迹采样线程停顿会漏采持续约 2s 的瞬时终态
        # （E03-0004，run 1788342214：11s 采样空窗盖住 EMPTY_SOURCE），协调器
        # 投递前落盘的 terminalBeforeRevive 是独立 DB 轮询证据，必须可兜底。
        failures = evaluate_discovery_extras(
            case, data, hospital_events, scan_cursor,
            "cases/E03-0001/study-00117",
            trajectory=({"state": "OBSERVING"}, {"state": "PARSED"}, {"state": "REGISTERED"}),
            revive_record={"terminalBeforeRevive": "EMPTY_SOURCE", "revivalDriver": "discovery"},
        )
        self.assertFalse(
            any("均未见复活前终态" in item for item in failures),
            failures,
        )

    def test_cross_job_conflict_requires_exact_message_event_and_registered_owner(self):
        case = next(x for x in generate_catalog(2026082501) if x.family_id == "D15")
        data = DatabaseSnapshot(
            job=({"id": 2, "state": "QUARANTINED", "message": "wrong",
                  "verify_remark": None, "registered_at": None},),
            artifacts=(), ledger_series=(), events=(), image360=(),
            oracle_study=(), oracle_series=(), oracle_image=(),
            related_jobs=({"id": 1, "state": "OBSERVING"},),
        )
        with tempfile.TemporaryDirectory() as tmp:
            outcome = evaluate_case(case, data, Path(tmp), ())
        joined = "\n".join(outcome.failures)
        self.assertIn("cross-directory Study UID conflict message mismatch", joined)
        self.assertIn("conflict event must appear exactly once", joined)
        self.assertIn("first Study UID owner", joined)


if __name__ == "__main__":
    unittest.main()


class AuditBatch1AssertionTest(unittest.TestCase):
    """审核批 1（bba1fd2）：D11/D16 终局断言、APPENDING→QUARANTINED 边、
    断供看门狗事件词表。"""

    def test_appending_to_quarantined_is_now_legal(self):
        failures = validate_state_trajectory([
            {"state": "REGISTERED"}, {"state": "APPENDING"},
            {"state": "QUARANTINED"},
        ])
        self.assertEqual([], failures)

    def test_starved_watchdog_events_are_known(self):
        from sync_testset.assertions import KNOWN_EVENT_TYPES
        self.assertTrue({
            "discovery.starved", "registration.starved",
            "scan.failed", "discovery.enumeration-dir-failed",
        } <= KNOWN_EVENT_TYPES)

    def test_d11_quarantined_terminal_assertions(self):
        case = next(x for x in generate_catalog(2026082501) if x.family_id == "D11")
        events = (
            {"event_type": "job.claimed", "detail": ""},
            {"event_type": "job.state.changed", "detail": "quarantined: oracle contract violation"},
        )
        with tempfile.TemporaryDirectory() as tmp:
            good = evaluate_case(
                case, snapshot("QUARANTINED", message="Oracle 契约冲突，转人工裁决", events=events),
                Path(tmp), (),
            )
            bad = evaluate_case(
                case, snapshot("QUARANTINED", message="保持退避", events=events),
                Path(tmp), (),
            )
        self.assertFalse(any("oracle dirty" in item for item in good.failures), good.failures)
        self.assertTrue(any("oracle dirty conflict message mismatch" in item for item in bad.failures))

    def test_d16_must_not_bind_study_before_quarantine(self):
        case = next(
            x for x in generate_catalog(2026082501)
            if x.family_id == "D16" and x.fault["variant"] == "standard"
        )
        events = (
            {"event_type": "job.state.changed", "detail": "quarantined: multi-study directory (2)"},
        )
        with tempfile.TemporaryDirectory() as tmp:
            outcome = evaluate_case(
                case,
                snapshot("QUARANTINED", message="目录归属冲突：批内含 2 个 Study，转人工裁决", events=events),
                Path(tmp), (),
            )
        self.assertFalse(any("multi-study" in item for item in outcome.failures))
