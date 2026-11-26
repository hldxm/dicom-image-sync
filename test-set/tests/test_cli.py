import unittest
from contextlib import redirect_stdout
from io import StringIO
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import Mock, patch

from sync_testset.cli import build_parser, command_preflight


class CliTest(unittest.TestCase):
    def test_run_targets_one_application_without_version_identity(self):
        args = build_parser().parse_args(["run", "--config", "config/local.json"])
        self.assertEqual("run", args.command)
        self.assertIsNone(args.jar)
        self.assertFalse(hasattr(args, "engine"))

    def test_compare_uses_neutral_sides(self):
        args = build_parser().parse_args([
            "compare",
            "--baseline", "first.jsonl",
            "--candidate", "second.jsonl",
            "--output", "comparison.json",
        ])
        self.assertEqual(["first.jsonl"], args.baseline)
        self.assertEqual(["second.jsonl"], args.candidate)
        self.assertFalse(hasattr(args, "legacy"))
        self.assertFalse(hasattr(args, "rebuilt"))

    def test_reset_targets_one_local_config(self):
        args = build_parser().parse_args(["reset", "--config", "config/local.json"])
        self.assertEqual("reset", args.command)
        self.assertEqual("config/local.json", args.config)

    def test_preflight_can_validate_one_jar_without_version_identity(self):
        args = build_parser().parse_args([
            "preflight", "--config", "config/local.json", "--jar", "artifact/application.jar",
        ])
        self.assertEqual("artifact/application.jar", args.jar)
        self.assertFalse(hasattr(args, "legacy"))
        self.assertFalse(hasattr(args, "rebuilt"))

    def test_preflight_without_jar_validates_the_configured_artifact(self):
        application = SimpleNamespace(name="configured-application")
        config = SimpleNamespace(
            path=Path("config/local.json"),
            test_root=Path("work"),
            results_root=Path("results"),
            application=application,
            hooks={},
        )
        contract = Mock(passed=True)
        contract.to_dict.return_value = {"passed": True}
        args = SimpleNamespace(config="config/local.json", jar=None, connect=False)

        with patch("sync_testset.cli.LocalConfig.load", return_value=config), \
                patch("sync_testset.cli.resolve_jar_path", return_value=Path(__file__)) as resolve_jar, \
                patch("sync_testset.cli.resolve_profile_path", return_value=Path(__file__)), \
                patch("sync_testset.cli.inspect_artifact_contract", return_value=contract), \
                redirect_stdout(StringIO()):
            exit_code = command_preflight(args)

        self.assertEqual(0, exit_code)
        resolve_jar.assert_called_once_with(application)

    def test_run_parses_family_case_and_preset_selectors(self):
        parser = build_parser()
        families = parser.parse_args([
            "run", "--config", "config/local.json", "--families", "a01, B02,D04",
        ])
        self.assertEqual(("A01", "B02", "D04"), families.families)
        cases = parser.parse_args([
            "run", "--config", "config/local.json", "--cases", "A01-0003,B02-0017",
        ])
        self.assertEqual(("A01-0003", "B02-0017"), cases.cases)
        preset = parser.parse_args([
            "run", "--config", "config/local.json", "--preset", "dev",
        ])
        self.assertEqual("dev", preset.preset)

    def test_run_rejects_multiple_selectors(self):
        with self.assertRaises(SystemExit):
            build_parser().parse_args([
                "run", "--config", "config/local.json",
                "--families", "A01", "--cases", "A01-0001",
            ])


if __name__ == "__main__":
    unittest.main()
