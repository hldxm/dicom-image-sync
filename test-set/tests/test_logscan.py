import tempfile
import unittest
from pathlib import Path

from sync_testset.logscan import JarLogObserver, scan_verification_events


PASS = "可见性验证通过: job=17 level=FILE reportId=abcd series=1 images=2"
FAIL = "可见性验证未通过（状态保持REGISTERED，人工核查）: job=18 xxx3/root"


class LogScanTest(unittest.TestCase):
    def test_parses_v6_job_ids(self):
        events = scan_verification_events((PASS + "\n" + FAIL).encode("utf-8"))
        self.assertEqual([("pass", "17"), ("fail", "18")], [(x.kind, x.key) for x in events])

    def test_gbk_and_utf8_are_supported_without_duplicates(self):
        self.assertEqual("17", scan_verification_events(PASS.encode("gbk"))[0].key)
        self.assertEqual(1, len(scan_verification_events(PASS.encode("utf-8"))))

    def test_observer_reads_only_after_mark(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "stdout.log"
            path.write_bytes((PASS + "\n").encode("utf-8"))
            observer = JarLogObserver(path)
            mark = observer.mark()
            with path.open("ab") as stream:
                stream.write((FAIL + "\n").encode("utf-8"))
            self.assertEqual(["fail"], [x.kind for x in observer.read(mark)])


if __name__ == "__main__":
    unittest.main()
