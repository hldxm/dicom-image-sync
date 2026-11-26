import json
import unittest
from pathlib import Path

from sync_testset.config import LocalConfig


ROOT = Path(__file__).resolve().parents[1]


class ConfigTest(unittest.TestCase):
    def test_example_config_has_only_v6_databases(self):
        data = json.loads((ROOT / "config" / "local.example.json").read_text(encoding="utf-8"))
        self.assertIn("mysql360", data)
        self.assertIn("oracle", data)
        self.assertNotIn("mysqlDwd", data)
        self.assertNotIn("stopMysqlDwd", data["hooks"])

    def test_profile_has_master_and_360_only(self):
        profile = (ROOT / "profiles" / "application-local.yml").read_text(encoding="utf-8")
        self.assertIn("        master:", profile)
        self.assertIn("        360:", profile)
        self.assertNotIn("        dwd:", profile)
        self.assertIn('claim-lease: "3s"', profile)
        self.assertNotIn("        cdr:", profile)
        self.assertEqual(10, profile.count("oracle-hospital-id:"))
        self.assertIn('quiet-window: "1s"', profile)
        # 主段：发现层关闭（E 族走 discovery-local.yml 专用段），复核调度开启（PR-V5）。
        self.assertIn("    scheduler-enabled: false", profile)
        verification = profile.split("  verification:", 1)[1].split("  scheduler:", 1)[0]
        self.assertIn("scheduler-enabled: true", verification)

    def test_dead_hospital_keys_are_absent(self):
        profile = (ROOT / "profiles" / "application-local.yml").read_text(encoding="utf-8")
        for key in (
            "lag-days", "series-wait-window", "study-wait-window",
            "partial-series-wait-window", "partial-series-strategy",
            "partial-series-approval-ref", "non-image-series-modalities",
        ):
            self.assertNotIn(key + ":", profile)

    def test_all_profiles_share_v6_contract(self):
        baseline = (ROOT / "profiles" / "application-local.yml").read_bytes()
        paths = [ROOT / "profiles" / "defaults-local.yml"] + [
            ROOT / "profiles" / f"shard{i}" / "application-local.yml" for i in (1, 2, 3)
        ]
        self.assertTrue(all(path.read_bytes() == baseline for path in paths))

    def test_all_discovery_profiles_share_contract_and_validate(self):
        from sync_testset.config import validate_discovery_profile
        baseline = (ROOT / "profiles" / "discovery-local.yml").read_bytes()
        for i in (1, 2, 3):
            path = ROOT / "profiles" / f"shard{i}" / "discovery-local.yml"
            self.assertEqual(baseline, path.read_bytes())
            validate_discovery_profile(path)
        validate_discovery_profile(ROOT / "profiles" / "discovery-local.yml")

    def test_three_shards_isolate_mysql_oracle_ftp_and_roots(self):
        configs = [
            json.loads((ROOT / "config" / f"local.shard{i}.example.json").read_text(encoding="utf-8"))
            for i in (1, 2, 3)
        ]
        self.assertEqual(3, len({x["mysql360"]["port"] for x in configs}))
        self.assertEqual(3, len({x["oracle"]["dsn"] for x in configs}))
        self.assertEqual(3, len({x["testRoot"] for x in configs}))
        self.assertTrue(all("LOCALTEST_MYSQLDWD_PORT" not in x["application"]["env"] for x in configs))

    def test_local_config_loads_without_dwd(self):
        config = LocalConfig.load(ROOT / "config" / "local.example.json")
        self.assertEqual("localtest_360", config.mysql360.database)
        self.assertFalse(hasattr(config, "mysql_dwd"))

    def test_compose_defines_two_database_services(self):
        text = (ROOT / "env" / "compose.yml").read_text(encoding="utf-8")
        self.assertIn("  mysql360:", text)
        self.assertIn("  oracle:", text)
        self.assertNotIn("mysqldwd", text)


if __name__ == "__main__":
    unittest.main()
