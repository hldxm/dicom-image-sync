import unittest

from sync_testset.contract import contract_fingerprints
from sync_testset.database import DatabaseSnapshot


def _snapshot(job_id: int, registered_at: str, final_path: str) -> DatabaseSnapshot:
    return DatabaseSnapshot(
        job=({
            "hospital_code": "xxx3", "remote_study_root": "cases/A01-0001/study-1",
            "study_instance_uid": "1.2.3", "state": "REGISTERED",
            "message": None, "verify_remark": None, "registered_at": registered_at,
        },),
        artifacts=({
            "job_id": job_id, "remote_path": "series/a.dcm", "state": "PUBLISHED",
            "file_size": 10, "sha256": "a" * 64, "final_path": final_path,
            "error_class": None,
        },),
        ledger_series=({
            "job_id": job_id, "series_instance_uid": "1.2.3.4", "ftp_code": "LOCALFTP",
            "modality": "CT", "series_number": "1",
        },),
        events=({
            "job_id": job_id, "hospital_code": "xxx3", "event_type": "job.state.changed",
            "detail": "进入已注册",
        },),
        image360=(), oracle_study=(), oracle_series=(), oracle_image=(),
    )


class ContractFingerprintTest(unittest.TestCase):
    def test_generated_ids_timestamps_and_absolute_final_roots_do_not_break_comparison(self):
        first = contract_fingerprints(
            _snapshot(1, "2026-08-29 10:00:00", "D:/work/run-1/final/a.dcm"), (),
        )
        second = contract_fingerprints(
            _snapshot(900, "2026-08-29 11:00:00", "D:/work/run-2/final/a.dcm"), (),
        )
        self.assertEqual(first, second)


if __name__ == "__main__":
    unittest.main()
