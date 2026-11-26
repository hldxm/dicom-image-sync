import ftplib
import io
import json
import os
import socket
import subprocess
import sys
import tempfile
import time
import unittest
from dataclasses import replace
from datetime import datetime
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import Mock, patch

from sync_testset.assertions import evaluate_discovery_extras
from sync_testset.catalog import generate_catalog
from sync_testset.coordinator import IntegrationCoordinator, append_download_claims
from sync_testset.database import DatabaseSnapshot
from sync_testset.ftp_server import TransferFaultController


def case_for(family):
    return next(c for c in generate_catalog(2026090302, "full") if c.family_id == family)


def discovery_failures(case, root, chunks=(), stats=None, scans=3):
    snapshot = DatabaseSnapshot(
        job=({"remote_study_root": root, "state": "REGISTERED"},),
        artifacts=(), ledger_series=(), image360=(), oracle_study=(),
        oracle_series=(), oracle_image=(), scan_chunks=tuple(chunks),
        events=({"event_type": "job.discovered"},),
    )
    return evaluate_discovery_extras(
        case, snapshot,
        [{"event_type": "scan.completed"}] * scans + [{"event_type": "watermark.advanced"}],
        {"scan_mode": "FULL", "last_success_at": "2026-10-10"}, root,
        control_record={"state": "REGISTERED"}, stats_record=stats,
    )


class DiscoveryEvidenceTest(unittest.TestCase):
    def test_e10_case_collection_waits_for_scan_evidence_but_still_times_out(self):
        # Drive the real collection loop and discovery assertions. Registration
        # finishes at t=3, while scan.completed arrives at t=2/4/6.
        for scan_limit, expected in ((3, "PASS"), (2, "FAIL")):
            with self.subTest(scan_limit=scan_limit), tempfile.TemporaryDirectory() as directory:
                now = [0.0]
                clock = SimpleNamespace(time=lambda: now[0], monotonic=lambda: now[0],
                    sleep=lambda seconds: now.__setitem__(0, now[0] + seconds))
                case = case_for("E10")
                root = Path(directory)
                case_root = root / "case"
                case_root.mkdir()
                study_root = "2026/00/" + case.case_id
                chunks = ({"chunk_path": "2026/00", "status": "PENDING", "fail_count": 0,
                           "last_success_at": "2026-10-10T12:00:00"},)
                data = DatabaseSnapshot(
                    job=({"id": 1, "state": "REGISTERED", "remote_study_root": study_root},),
                    artifacts=(), ledger_series=(), image360=(), oracle_study=(),
                    oracle_series=(), oracle_image=(), scan_chunks=chunks,
                    events=({"event_type": "job.discovered"},),
                )
                materialized = SimpleNamespace(case_root=case_root, final_root=root / "final",
                    final_case_roots=(), expected_final_manifest=(), limited=False,
                    endpoint_study_root=study_root)
                def hospital_events(_hospital, kind=None):
                    rows = [{"id": i, "event_type": "scan.completed"}
                            for i in range(1, min(scan_limit, int(now[0] // 2)) + 1)]
                    if kind is None and rows:
                        rows.append({"id": 100, "event_type": "watermark.advanced"})
                    return rows
                coordinator = object.__new__(IntegrationCoordinator)
                coordinator.config = SimpleNamespace(cycle_seconds=1)
                coordinator._deadline_seconds = lambda _: 9
                coordinator.db = SimpleNamespace(
                    cleanup_case=Mock(), seed_chunk_row=Mock(), collect=lambda _: data,
                    hospital_events=hospital_events,
                    current_job=lambda _: {"state": "REGISTERED" if now[0] >= 3 else "DISCOVERED"},
                    control_job_state=lambda _: {"state": "REGISTERED"},
                    scan_cursor=lambda _: {"scan_mode": "FULL", "last_success_at": "2026-10-10"},
                )
                for name in ("_stage_faults_before_exposure", "_activate_fault", "_teardown_case_rows"):
                    setattr(coordinator, name, Mock())
                coordinator._check_visibility = Mock(return_value=([], {}))
                coordinator._verify_fault_injection = Mock(return_value=[])
                supervisor = SimpleNamespace(spec=SimpleNamespace(name="test"),
                                             is_running=lambda: True, log_dir=None)
                outcome = SimpleNamespace(passed=True, actual_state="REGISTERED",
                                          failures=(), safety_violations=())
                with patch("sync_testset.coordinator.time", clock), \
                        patch("sync_testset.coordinator.materialize_case", return_value=materialized), \
                        patch("sync_testset.coordinator.read_manifest", return_value=[]), \
                        patch("sync_testset.coordinator.evaluate_case", return_value=outcome), \
                        patch("sync_testset.coordinator.build_manifest_roots", return_value=[]), \
                        patch("sync_testset.coordinator.contract_fingerprints", return_value={}), \
                        patch("sync_testset.coordinator.discard_source_material"):
                    result = coordinator._execute_case(case, root / "work", root / "results",
                                                       supervisor, Mock(), {}, None)
                self.assertEqual(expected, result.verdict, result.failures)
                evidence = json.loads((root / "results/cases" / case.case_id /
                                       "discovery-evidence.json").read_text("utf-8"))
                self.assertEqual(scan_limit, sum(row["event_type"] == "scan.completed"
                                                for row in evidence["hospitalEvents"]))
                if expected == "PASS":
                    self.assertGreaterEqual(now[0], 6)
                    self.assertEqual([], evidence["failures"])
                else:
                    self.assertGreaterEqual(now[0], 9)
                    self.assertTrue(any("拖垮扫描" in failure for failure in evidence["failures"]))

    def test_claim_intervals_exclude_registration_other_jobs_and_outside_window(self):
        base = 1790000000
        def event(epoch, job_id=7, detail="download: 追加中"):
            return {"event_type": "job.claimed", "job_id": job_id,
                    "detail": detail, "created_at": datetime.fromtimestamp(base + epoch)}
        events = [event(119), event(110), event(111, detail="register: 注册中"),
                  event(111, job_id=8), event(106), event(99), event(121)]
        self.assertEqual([base + x for x in (106, 110, 119)],
                         append_download_claims(events, 7, base + 100, base + 120))
        self.assertEqual([], append_download_claims(events, None, base + 100, base + 120))

    def test_e10_bad_month_row_must_exist_and_have_successful_scan(self):
        case = case_for("E10")
        for root, chunk in [("2026/00/E10-0003", "2026/00"),
                            ("CC/2026/00/E10-0003", "CC/2026")]:
            with self.subTest(root=root):
                row = {"chunk_path": chunk, "status": "PENDING", "fail_count": 0,
                       "last_success_at": "2026-10-10T12:00:00"}
                self.assertEqual((), discovery_failures(case, root, [row]))
                self.assertTrue(any("未建行" in x for x in discovery_failures(case, root)))
                row["last_success_at"] = None
                self.assertTrue(any("从未扫描成功" in x for x in discovery_failures(case, root, [row])))
                row.update(last_success_at="2026-10-10", fail_count=1)
                self.assertTrue(any("仍有扫描失败" in x for x in discovery_failures(case, root, [row])))

    def test_e10_waits_for_three_current_scans_and_control_registration(self):
        coordinator = object.__new__(IntegrationCoordinator)
        coordinator.db = SimpleNamespace(hospital_events=Mock(), control_job_state=Mock())
        coordinator.db.control_job_state.return_value = {"state": "REGISTERED"}
        coordinator.db.hospital_events.return_value = [{"id": 9}, {"id": 11}, {"id": 12}]
        self.assertFalse(coordinator._calendar_observations_ready(case_for("E10"), 10))
        coordinator.db.hospital_events.return_value.append({"id": 13})
        self.assertTrue(coordinator._calendar_observations_ready(case_for("E10"), 10))
        coordinator.db.control_job_state.return_value = {"state": "REGISTERING"}
        self.assertFalse(coordinator._calendar_observations_ready(case_for("E10"), 10))
        self.assertTrue(any("扫描不停摆" in x or "拖垮扫描" in x for x in
                            discovery_failures(case_for("E10"), "2026/00/E10-0003", scans=2)))

    def test_e14_cannot_pass_without_hit_state_evidence_or_retry_intervals(self):
        case = case_for("E14")
        good = {"retrFailureTriggeredCount": 3, "claimIntervals": [2, 4, 8, 8],
                "statesInWindow": [{"state": "APPENDING"}]}
        self.assertEqual((), discovery_failures(case, "cases/E14-0001/study", stats=good))
        for field, value in [("retrFailureTriggeredCount", 0), ("claimIntervals", [0.97]),
                             ("claimIntervals", [8, 2]), ("statesInWindow", []),
                             ("statesInWindow", [{"state": "REGISTERED"}])]:
            with self.subTest(field=field, value=value):
                self.assertTrue(discovery_failures(case, "cases/E14-0001/study",
                                                   stats={**good, field: value}))

    def test_missing_fault_hit_is_blocked(self):
        coordinator = object.__new__(IntegrationCoordinator)
        with tempfile.TemporaryDirectory() as directory:
            materialized = SimpleNamespace(case_root=Path(directory))
            evidence = Path(directory) / "events/append-arrival/fault-observed.json"
            self.assertTrue(coordinator._verify_fault_injection(case_for("E14"), materialized, {}))
            evidence.parent.mkdir(parents=True)
            evidence.write_text(json.dumps({"fault": {"retrFailureTriggeredCount": 0}}))
            self.assertTrue(coordinator._verify_fault_injection(case_for("E14"), materialized, {}))
            evidence.write_text(json.dumps({"fault": {"retrFailureTriggeredCount": 1}}))
            self.assertEqual([], coordinator._verify_fault_injection(case_for("E14"), materialized, {}))

    def test_e14_arms_before_exposure_and_preserves_fault_evidence(self):
        coordinator = object.__new__(IntegrationCoordinator)
        now = [100.0]
        clock = SimpleNamespace(time=lambda: now[0], monotonic=lambda: now[0],
                                sleep=lambda seconds: now.__setitem__(0, now[0] + seconds))
        coordinator.config = SimpleNamespace(cycle_seconds=0.1)
        coordinator._deadline_seconds = lambda _: 10
        coordinator.db = SimpleNamespace(
            current_state=Mock(side_effect=lambda _: "REGISTERED" if now[0] == 100 else "APPENDING"),
            job_event_count=lambda *_: 1, job_id=lambda _: 7,
            hospital_events=lambda *_: [],
        )
        case = replace(case_for("E14"), fault={"faultSeconds": 1})
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            event = root / "case/events/append-arrival"
            event.mkdir(parents=True)
            (event / "arrival.json").write_text(json.dumps({
                "payloadRelative": "new.dcm", "targetRelative": "hospital/new.dcm"}))
            (event / "new.dcm").write_bytes(b"new")
            materialized = SimpleNamespace(case_root=root / "case", ftp_root=root / "ftp")
            control = root / "ftp-fault-control.json"
            controller = TransferFaultController(materialized.ftp_root, control)

            def expose(source, target):
                # The gate already exists when the very first RETR becomes possible.
                self.assertEqual("retr-reject", json.loads(control.read_text())["mode"])
                target.write_bytes(source.read_bytes())
                self.assertTrue(controller.reject_retrieval(target))
                now[0] += 0.01

            with patch("sync_testset.coordinator.time", clock), \
                    patch("sync_testset.ftp_server.time", clock), \
                    patch("sync_testset.coordinator.shutil.copy2", side_effect=expose):
                coordinator._deliver_append_with_ftp_fault(case, materialized)
            result = json.loads((event / "released.json").read_text())
            self.assertEqual(1, result["retrFailureTriggeredCount"])
            self.assertFalse(json.loads(control.read_text())["enabled"])
            self.assertTrue(result["statesInWindow"])

    def test_e14_fault_is_cleared_when_exposure_fails(self):
        coordinator = object.__new__(IntegrationCoordinator)
        coordinator.config = SimpleNamespace(cycle_seconds=0.1)
        coordinator._deadline_seconds = lambda _: 10
        coordinator.db = SimpleNamespace(current_state=lambda _: "REGISTERED")
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            event = root / "case/events/append-arrival"
            event.mkdir(parents=True)
            (event / "arrival.json").write_text(json.dumps({
                "payloadRelative": "absent.dcm", "targetRelative": "hospital/new.dcm"}))
            materialized = SimpleNamespace(case_root=root / "case", ftp_root=root / "ftp")
            with self.assertRaises(FileNotFoundError):
                coordinator._deliver_append_with_ftp_fault(case_for("E14"), materialized)
            self.assertFalse(json.loads((root / "ftp-fault-control.json").read_text())["enabled"])
            self.assertTrue((event / "fault-observed.json").exists())


class ReusedFtpSessionTest(unittest.TestCase):
    def test_retr_fault_hits_authenticated_session_preserves_listing_and_recovers(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            ftp_root = root / "ftp"
            ftp_root.mkdir()
            (ftp_root / "new.dcm").write_bytes(b"new image")
            (ftp_root / "old.dcm").write_bytes(b"old image")
            control = root / "fault.json"
            control.write_text('{"enabled":false}')
            with socket.socket() as reservation:
                reservation.bind(("127.0.0.1", 0))
                port = reservation.getsockname()[1]
            env = {**os.environ, "LOCALTEST_ACK": "I_UNDERSTAND_LOCAL_ONLY",
                   "LOCALTEST_FTP_PASSWORD": "localtest-network-probe", "PYTHONDONTWRITEBYTECODE": "1"}
            with (root / "server.log").open("w") as log:
                process = subprocess.Popen([
                    sys.executable, "-m", "sync_testset.ftp_server", "--root", str(ftp_root),
                    "--test-root", str(root), "--port", str(port), "--fault-control", str(control),
                ], cwd=Path(__file__).resolve().parents[1], env=env, stdout=log, stderr=log,
                    creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0))
                ftp = ftplib.FTP()
                try:
                    deadline = time.monotonic() + 10
                    while True:
                        try:
                            ftp.connect("127.0.0.1", port, timeout=2)
                            break
                        except OSError:
                            if time.monotonic() >= deadline or process.poll() is not None:
                                self.fail((root / "server.log").read_text())
                            time.sleep(0.05)
                    ftp.login("localtest", env["LOCALTEST_FTP_PASSWORD"])
                    control.write_text(json.dumps({"enabled": True, "mode": "retr-reject",
                        "targetRelative": "new.dcm", "rejectUntil": time.time() + 30}))
                    self.assertIn("new.dcm", ftp.nlst())
                    for _ in range(2):
                        with self.assertRaisesRegex(ftplib.error_temp, "451"):
                            ftp.retrbinary("RETR new.dcm", lambda _: None)
                    old = io.BytesIO()
                    ftp.retrbinary("RETR old.dcm", old.write)
                    self.assertEqual(b"old image", old.getvalue())
                    state = json.loads(control.read_text())
                    self.assertEqual(2, state["retrFailureTriggeredCount"])
                    # An expired gate cannot keep blocking even if cleanup was interrupted.
                    state["rejectUntil"] = time.time() - 1
                    control.write_text(json.dumps(state))
                    new = io.BytesIO()
                    ftp.retrbinary("RETR new.dcm", new.write)
                    self.assertEqual(b"new image", new.getvalue())
                    self.assertEqual(2, json.loads(control.read_text())["retrFailureTriggeredCount"])
                finally:
                    ftp.close()
                    if os.name == "nt" and process.poll() is None:
                        # Windows venvs can launch a second interpreter that inherits the log.
                        subprocess.run(["taskkill", "/PID", str(process.pid), "/T", "/F"],
                                       capture_output=True, timeout=10)
                    elif process.poll() is None:
                        process.terminate()
                    process.wait(timeout=5)
