import json
import tempfile
import unittest
from pathlib import Path
from types import SimpleNamespace

from sync_testset.database import DatabaseHarness
from sync_testset.reset import reset_runtime_faults


class FakeGateway:
    def __init__(self, database: str, trigger_names=()):
        self.config = SimpleNamespace(database=database)
        self.trigger_names = tuple(trigger_names)
        self.executed = []

    def query(self, sql, params=()):
        if "information_schema.TRIGGERS" in sql:
            return [{"TRIGGER_NAME": name} for name in self.trigger_names]
        return []

    def execute(self, sql, params=()):
        self.executed.append((sql, params))
        return 1


class ResetTest(unittest.TestCase):
    def test_database_reset_drops_the_two_owned_v6_trigger_families(self):
        mysql360 = FakeGateway(
            "localtest_360",
            trigger_names=("LOCALTEST_BLOCK_D04_0001", "LOCALTEST_VERIFY_D14_0001"),
        )
        report = DatabaseHarness(mysql360, object()).reset_local_faults()
        self.assertEqual(
            ["LOCALTEST_BLOCK_D04_0001", "LOCALTEST_VERIFY_D14_0001"],
            report["removedMysqlTriggers"],
        )
        self.assertEqual(2, sum(sql.startswith("DROP TRIGGER") for sql, _ in mysql360.executed))
        self.assertEqual([], report["errors"])

    def test_database_reset_refuses_foreign_trigger_but_continues_owned_trigger(self):
        mysql360 = FakeGateway(
            "localtest_360",
            trigger_names=("LOCALTEST_BLOCK_D04_0001", "PRODUCTION_TRIGGER"),
        )
        report = DatabaseHarness(mysql360, object()).reset_local_faults()
        self.assertEqual(["LOCALTEST_BLOCK_D04_0001"], report["removedMysqlTriggers"])
        self.assertEqual(1, len(report["errors"]))
        self.assertIn("refusing to drop non-LOCALTEST trigger", report["errors"][0])

    def test_runtime_reset_discovers_every_owned_fault_surface(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            run = root / "application-full-1"
            run.mkdir()
            for name in ("hanging-service.json", "ftp-service.json"):
                (run / name).write_text("{}", encoding="utf-8")
            case_root_a = run / "final" / "xxx3" / "cases" / "B10-0001"
            case_root_b = run / "final" / "xxx9" / "cases" / "B10-0001"
            acl_state = run / "final-root-acl-B10-0001.xml"
            acl_state.write_text(
                f"{case_root_a}\tLOCALTEST-SDDL-A\n{case_root_b}\tLOCALTEST-SDDL-B\n",
                encoding="utf-8",
            )
            panel = run / "ftp-fault-control.json"
            panel.write_text(json.dumps({"enabled": True}), encoding="utf-8")
            (run / "final").write_bytes(b"LOCALTEST-FINAL-ROOT-UNAVAILABLE")
            (run / "final.localtest-offline").mkdir()
            commands = []

            report = reset_runtime_faults(root, root / "scripts", commands.append)

            self.assertEqual([], report["errors"])
            self.assertFalse(json.loads(panel.read_text(encoding="utf-8"))["enabled"])
            rendered = [" ".join(command) for command in commands]
            self.assertTrue(any("stop_hanging_endpoint.ps1" in command for command in rendered))
            self.assertTrue(any("stop_ftp.ps1" in command for command in rendered))
            self.assertTrue(any("toggle_final_root.py online" in command for command in rendered))
            self.assertTrue(any("toggle_final_readonly.ps1" in command for command in rendered))
            acl_command = next(command for command in rendered if "toggle_final_readonly.ps1" in command)
            self.assertIn(str(case_root_a), acl_command)
            self.assertIn(str(case_root_b), acl_command)


if __name__ == "__main__":
    unittest.main()
