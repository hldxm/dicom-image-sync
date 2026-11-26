import tempfile
import unittest
import zipfile
from pathlib import Path

from sync_testset.artifact_contract import V6_CLASSES, inspect_artifact_contract


class ArtifactContractTest(unittest.TestCase):
    def _profile(self, root: Path, valid=True) -> Path:
        profile = root / "application-local.yml"
        hospitals = "\n".join(
            f"    h{i}:\n      oracle-hospital-id: {i}" for i in range(1, 11)
        )
        profile.write_text(
            "spring:\n  datasource:\n    dynamic:\n      datasource:\n        master: {}\n        360: {}\n"
            + "sync:\n  hospitals:\n" + hospitals
            + ("\n      quiet-window: \"1s\"\n" if valid else "\n      dwd: {}\n"),
            encoding="utf-8",
        )
        return profile

    def _jar(self, root: Path, missing=()) -> Path:
        jar = root / "app.jar"
        state_bytes = b" ".join(x.encode() for x in (
            "DISCOVERED OBSERVING READY TRANSFERRING STAGED PARSED REGISTERING REGISTERED "
            "APPENDING FTP_BLOCKED EMPTY_SOURCE UNPARSEABLE QUARANTINED CANCELLED"
        ).split())
        fields = b"sourceQuiescenceWindow quietWindow oracleHospitalId"
        with zipfile.ZipFile(jar, "w") as archive:
            for name, path in V6_CLASSES.items():
                if name in missing:
                    continue
                payload = (
                    state_bytes if name == "syncJobState"
                    else b"oracle-hospital-id" if name == "startupContractValidator"
                    else b"CROSS_JOB_CONFLICT" if name == "studyUidBindResult"
                    else b"selectKnownRoots" if name == "ftpScanService"
                    else b"countPending sweepPendingToAppending" if name == "registrationExamService"
                    else fields
                )
                archive.writestr("BOOT-INF/classes/" + path, payload)
        return jar

    def test_complete_v6_artifact_and_profile_pass(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            report = inspect_artifact_contract(self._jar(root), self._profile(root))
            self.assertTrue(report.passed, report.blockers)
            self.assertTrue(report.checks["fourteenStatesPresent"])
            self.assertTrue(report.checks["oracleHospitalIdStartupGate"])
            self.assertTrue(report.checks["v6aStudyUidConflict"])
            self.assertTrue(report.checks["v6aUnknownRootWatermark"])
            self.assertTrue(report.checks["v6aPendingSweep"])

    def test_missing_ledger_class_is_blocked(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            report = inspect_artifact_contract(
                self._jar(root, missing=("syncJobMapper",)), self._profile(root),
            )
            self.assertFalse(report.passed)
            self.assertTrue(any("v6" in item for item in report.blockers))

    def test_retired_dwd_profile_is_blocked(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            report = inspect_artifact_contract(self._jar(root), self._profile(root, valid=False))
            self.assertFalse(report.passed)

    def test_missing_oracle_hospital_startup_gate_is_blocked(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            report = inspect_artifact_contract(
                self._jar(root, missing=("startupContractValidator",)), self._profile(root),
            )
            self.assertFalse(report.passed)
            self.assertFalse(report.capabilities["startupContractValidator"])

    def test_missing_v6a_pending_sweep_class_is_blocked(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            report = inspect_artifact_contract(
                self._jar(root, missing=("registrationExamService",)), self._profile(root),
            )
            self.assertFalse(report.passed)
            self.assertFalse(report.capabilities["registrationExamService"])


if __name__ == "__main__":
    unittest.main()
