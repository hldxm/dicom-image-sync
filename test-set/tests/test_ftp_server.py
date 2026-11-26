import json
import tempfile
import unittest
from pathlib import Path

from sync_testset.ftp_server import FaultingReader, TransferFaultController


class FtpFaultTest(unittest.TestCase):
    def test_authentication_fault_is_counted_only_for_configured_user(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            control = root / "fault.json"
            control.write_text(json.dumps({
                "enabled": True,
                "mode": "auth-reject",
                "username": "localtest",
                "authFailureTriggeredCount": 0,
            }), encoding="utf-8")
            controller = TransferFaultController(root, control)
            self.assertFalse(controller.reject_authentication("someone-else"))
            self.assertTrue(controller.reject_authentication("localtest"))
            state = json.loads(control.read_text(encoding="utf-8"))
        self.assertEqual(1, state["authFailureTriggeredCount"])

    def test_fault_controller_claims_exact_file_once(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            target = root / "cases" / "B02-0001" / "image.dcm"
            target.parent.mkdir(parents=True)
            target.write_bytes(b"x" * 100)
            control = root / "fault.json"
            control.write_text(json.dumps({
                "enabled": True,
                "targetRelative": "cases/B02-0001/image.dcm",
                "progressPercent": 40,
                "remainingFailures": 1,
                "triggeredCount": 0,
            }), encoding="utf-8")
            controller = TransferFaultController(root, control)
            self.assertEqual(40, controller.claim(target, 100))
            self.assertIsNone(controller.claim(target, 100))
            state = json.loads(control.read_text(encoding="utf-8"))
        self.assertEqual(1, state["claimedCount"])
        self.assertEqual(0, state["triggeredCount"])
        self.assertEqual(0, state["remainingFailures"])

    def test_faulting_reader_resets_after_configured_bytes(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "source.bin"
            path.write_bytes(b"0123456789")
            with path.open("rb") as source:
                resets = []
                reader = FaultingReader(source, 4, lambda: resets.append("triggered"))
                self.assertEqual(b"0123", reader.read(20))
                with self.assertRaises(ConnectionResetError):
                    reader.read(20)
                self.assertEqual(["triggered"], resets)
                with self.assertRaises(ConnectionResetError):
                    reader.read(20)
                self.assertEqual(["triggered"], resets)

    def test_controller_records_trigger_only_after_reader_reaches_reset_point(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            target = root / "cases" / "B02-0001" / "image.dcm"
            target.parent.mkdir(parents=True)
            target.write_bytes(b"0123456789")
            control = root / "fault.json"
            control.write_text(json.dumps({
                "enabled": True,
                "targetRelative": "cases/B02-0001/image.dcm",
                "progressPercent": 40,
                "remainingFailures": 1,
                "triggeredCount": 0,
            }), encoding="utf-8")
            controller = TransferFaultController(root, control)
            fail_after = controller.claim(target, 10)
            with target.open("rb") as source:
                reader = FaultingReader(source, fail_after, lambda: controller.mark_triggered(target, fail_after))
                reader.read(10)
                self.assertEqual(0, json.loads(control.read_text(encoding="utf-8"))["triggeredCount"])
                with self.assertRaises(ConnectionResetError):
                    reader.read(10)
            state = json.loads(control.read_text(encoding="utf-8"))
        self.assertEqual(1, state["triggeredCount"])
        self.assertEqual(4, state["triggeredAfterBytes"])


if __name__ == "__main__":
    unittest.main()
