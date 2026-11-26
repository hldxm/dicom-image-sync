import tempfile
import unittest
from pathlib import Path

from sync_testset.safety import SafetyViolation, assert_local_database_name, assert_local_endpoint, assert_under_test_root


class SafetyTest(unittest.TestCase):
    def test_accepts_loopback_and_localtest_database(self):
        assert_local_endpoint("127.0.0.1:3306")
        assert_local_endpoint("localhost:1521/FREEPDB1")
        assert_local_database_name("localtest_360")

    def test_rejects_non_loopback(self):
        with self.assertRaises(SafetyViolation):
            assert_local_endpoint("10.1.2.3:3306")

    def test_rejects_path_escape_and_broad_root(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            with self.assertRaises(SafetyViolation):
                assert_under_test_root(root, root)
            with self.assertRaises(SafetyViolation):
                assert_under_test_root(root.parent / "escape", root)


if __name__ == "__main__":
    unittest.main()
