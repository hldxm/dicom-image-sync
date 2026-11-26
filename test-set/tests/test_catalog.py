import tempfile
import unittest
from collections import Counter
from pathlib import Path

from sync_testset.catalog import (
    ACCEPTANCE_SEEDS, DISCOVERY_FAMILIES, EXPECTED_FULL_BY_CATEGORY,
    EXPECTED_SMOKE_BY_CATEGORY, FAMILIES, HOSPITALS_DISCOVERY, WATERMARK_FAMILY,
    generate_catalog, read_catalog, select_catalog, write_catalog,
)
from sync_testset.models import Category, KNOWN_JOB_STATES


class CatalogTest(unittest.TestCase):
    def test_v6_catalog_has_55_families_and_1223_cases(self):
        cases = generate_catalog(ACCEPTANCE_SEEDS[0], "full")
        self.assertEqual(55, len(FAMILIES))
        self.assertEqual(1223, len(cases))
        self.assertEqual(EXPECTED_FULL_BY_CATEGORY, Counter(x.category for x in cases))
        self.assertTrue(all(x.expected_final_state in KNOWN_JOB_STATES for x in cases))

    def test_smoke_distribution_is_exact(self):
        cases = generate_catalog(ACCEPTANCE_SEEDS[0], "smoke")
        self.assertEqual(130, len(cases))
        self.assertEqual(EXPECTED_SMOKE_BY_CATEGORY, Counter(x.category for x in cases))

    def test_retired_dwd_families_are_absent(self):
        ids = {family.family_id for family in FAMILIES}
        self.assertTrue({"B04", "B05", "C01", "C05"}.isdisjoint(ids))
        self.assertEqual(Category.NORMAL, next(x for x in FAMILIES if x.family_id == "C07").category)

    def test_terminal_family_state_mapping(self):
        expected = {
            "C02": "FTP_BLOCKED", "C03": "UNPARSEABLE", "C04": "UNPARSEABLE",
            "C06": "EMPTY_SOURCE", "D01": "QUARANTINED", "D02": "QUARANTINED",
            "D05": "QUARANTINED", "D06": "REGISTERED", "D10": "REGISTERING",
            "D11": "QUARANTINED", "D12": "REGISTERING", "D15": "QUARANTINED",
            "D16": "QUARANTINED", "E11": "QUARANTINED",
        }
        actual = {x.family_id: x.expected_state for x in FAMILIES}
        self.assertEqual(expected, {key: actual[key] for key in expected})

    def test_append_and_revival_variants_are_deterministic(self):
        cases = generate_catalog(ACCEPTANCE_SEEDS[0], "full")
        a06 = [x for x in cases if x.family_id == "A06"]
        self.assertEqual({True, False}, {bool(x.initial.get("appendRound")) for x in a06})
        a10 = [x for x in cases if x.family_id == "A10"]
        self.assertTrue(
            {"registered-replay", "registered-manual-note", "empty-source-revive", "unparseable-repair"}
            <= {x.fault["reviveVariant"] for x in a10}
        )

    def test_b03_includes_a_real_quiet_window_probe_in_smoke(self):
        cases = generate_catalog(ACCEPTANCE_SEEDS[0], "smoke")
        probes = [
            case for case in cases
            if case.family_id == "B03" and case.fault.get("quietWindowProbe")
        ]
        self.assertEqual(1, len(probes))
        self.assertEqual("PARSED", probes[0].initial["jobState"])
        self.assertTrue(probes[0].initial["freshStableSince"])

    def test_dirty_ledger_variants_cover_registration_defenses(self):
        cases = generate_catalog(ACCEPTANCE_SEEDS[0], "full")
        variants = {x.fault["variant"] for x in cases if x.family_id == "D10"}
        self.assertEqual({
            "series-set-empty", "series-uid-too-short", "image-series-mismatch",
            "image-sop-empty", "image-path-conflict", "image-duplicate-sop",
        }, variants)

    def test_selection_presets_and_round_trip(self):
        cases = generate_catalog(ACCEPTANCE_SEEDS[0], "full")
        selected = select_catalog(cases, "full", families=("A01", "D14"))
        self.assertEqual({"A01", "D14"}, {x.family_id for x in selected.cases})
        dev = select_catalog(cases, "full", preset="dev")
        self.assertEqual(55, len({x.family_id for x in dev.cases}))
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "catalog.json"
            write_catalog(cases[:10], path)
            self.assertEqual(cases[:10], read_catalog(path))

    def test_three_acceptance_seeds_are_fixed_and_distinct(self):
        self.assertEqual((2026082501, 2026082502, 2026082503), ACCEPTANCE_SEEDS)

    def test_discovery_families_exclude_xxx2_and_use_per_hospital_rotation(self):
        # xxx2 的 image1/image2 双前缀与按院 study-dir-depth=3 模型冲突，不进 E 族。
        self.assertNotIn("xxx2", HOSPITALS_DISCOVERY)
        self.assertEqual(9, len(HOSPITALS_DISCOVERY))
        cases = generate_catalog(ACCEPTANCE_SEEDS[0], "full")
        e_cases = [x for x in cases if x.family_id.startswith("E")]
        self.assertTrue(e_cases)
        # xxx2 不进轮换池，只服务钉院族（E10 深树形 / E12 端点根子目录
        # 形态——jar 契约拒未知院码，深树由 xxx2 发现段 depth-4 承担）。
        pinned = {
            x.case_id for x in e_cases
            if x.hospital_profile not in HOSPITALS_DISCOVERY
        }
        self.assertTrue(all(
            x.hospital_profile == "xxx2" and x.family_id in {"E10", "E12"}
            for x in e_cases if x.case_id in pinned
        ))
        # E 族全量轮换必须铺满 9 院，让每院端点都被发现扫描真实扫过。
        self.assertEqual(
            set(HOSPITALS_DISCOVERY),
            {x.hospital_profile for x in e_cases
             if x.family_id != WATERMARK_FAMILY and x.case_id not in pinned},
        )

    def test_discovery_family_initials_and_fault_keys(self):
        cases = generate_catalog(ACCEPTANCE_SEEDS[0], "full")
        by_family = {
            family: [x for x in cases if x.family_id == family]
            for family in DISCOVERY_FAMILIES + (WATERMARK_FAMILY,)
        }
        # E01-E08 由发现扫描自己入账；E09 为 REGISTERED pathReuse 反例，
        # 故意预置台账和注册事实，只让发现层观察同路径变更。
        for family, fam_cases in by_family.items():
            self.assertTrue(all(x.initial.get("discoveryDriven") for x in fam_cases), family)
            expected_state = "REGISTERED" if family == "E09" else "DISCOVERED"
            self.assertTrue(all(x.initial.get("jobState") == expected_state for x in fam_cases), family)
        # 复活/追加/迟到的编排开关挂在 initial 上，由 coordinator 在对应相位触发。
        self.assertTrue(all(x.initial.get("stageRevivePayload") for x in by_family["E03"]))
        self.assertTrue(all(x.initial.get("appendRound") for x in by_family["E04"]))
        self.assertTrue(all(x.initial.get("hideSourceFiles") for x in by_family["E05"]))
        self.assertEqual({"discovery-e2e", "scan-watermark", "discovery-revive",
                          "discovery-append", "discovery-idempotent", "drain-gate",
                          "cutover-watermark", "watermark-unknown-root", "same-path-mutate",
                          "illegal-month-dir", "append-study-conflict", "discovery-root-subdir",
                          "append-source-cleared", "append-ftp-backoff"},
                         {x.fault["type"] for family in by_family.values() for x in family})
        # E02 的水位翻转与 E06 的排空时长是断言依赖的编排参数。
        self.assertTrue(all(x.fault.get("scanModeFlip") == "INCREMENTAL" for x in by_family["E02"]))
        self.assertTrue(all(int(x.fault["drainHoldSeconds"]) >= 8 for x in by_family["E06"]))
        self.assertTrue(all(x.initial.get("unknownBelowWatermark") for x in by_family["E08"]))
        self.assertTrue(all(x.initial.get("seedLedgerInDiscovery") for x in by_family["E09"]))

    def test_pr_v6a_counterexamples_are_explicit_families(self):
        cases = generate_catalog(ACCEPTANCE_SEEDS[0], "full")
        by_family = {family: [x for x in cases if x.family_id == family] for family in (
            "A11", "D15", "E08", "E09",
        )}
        self.assertTrue(all(x.initial.get("pendingSweepRound") for x in by_family["A11"]))
        self.assertTrue(all(x.expected_final_state == "QUARANTINED" for x in by_family["D15"]))
        self.assertTrue(all(x.fault.get("watermarkPath", "").startswith("zzzz/") for x in by_family["E08"]))
        self.assertTrue(all(x.initial.get("samePathMutation") for x in by_family["E09"]))

    def test_watermark_family_covers_positive_and_negative_variants(self):
        full = generate_catalog(ACCEPTANCE_SEEDS[0], "full")
        flags = {x.case_id: bool(x.initial.get("cutoverNegative")) for x in full if x.family_id == WATERMARK_FAMILY}
        self.assertEqual(2, len(flags))
        self.assertEqual({False, True}, set(flags.values()))
        smoke = generate_catalog(ACCEPTANCE_SEEDS[0], "smoke")
        smoke_flags = {
            x.case_id: bool(x.initial.get("cutoverNegative"))
            for x in smoke if x.family_id == WATERMARK_FAMILY
        }
        # smoke 也要一次正向 + 一次旧注册重叠拒绝，两种结局不可偏废。
        self.assertEqual({False, True}, set(smoke_flags.values()))

    def test_smoke_covers_every_discovery_family(self):
        smoke = generate_catalog(ACCEPTANCE_SEEDS[0], "smoke")
        smoke_families = {x.family_id for x in smoke if x.family_id.startswith("E")}
        self.assertEqual(set(DISCOVERY_FAMILIES) | {WATERMARK_FAMILY}, smoke_families)

    def test_discovery_profiles_exist_for_every_profile_directory(self):
        # E 族发现段与主段共用 profiles 目录树；每个分片目录都必须有 discovery-local.yml。
        profile_root = Path(__file__).resolve().parents[1] / "profiles"
        discovered = sorted(
            path.relative_to(profile_root).parts
            for path in [profile_root / "discovery-local.yml", *profile_root.glob("*/discovery-local.yml")]
        )
        self.assertEqual(
            [("discovery-local.yml",),
             ("shard1", "discovery-local.yml"),
             ("shard2", "discovery-local.yml"),
             ("shard3", "discovery-local.yml")],
            discovered,
        )


if __name__ == "__main__":
    unittest.main()


class AuditBatch1CatalogTest(unittest.TestCase):
    """审核批 1（bba1fd2）新增四族与 D11 重基线的目录契约。"""

    def test_d11_rebaseline_is_quarantined_terminal(self):
        cases = generate_catalog(ACCEPTANCE_SEEDS[0], "full")
        d11 = [x for x in cases if x.family_id == "D11"]
        self.assertTrue(d11)
        self.assertTrue(all(x.expected_final_state == "QUARANTINED" for x in d11))

    def test_d16_multi_study_variants_and_boundary(self):
        cases = generate_catalog(ACCEPTANCE_SEEDS[0], "full")
        d16 = [x for x in cases if x.family_id == "D16"]
        self.assertEqual(
            {"standard", "with-attachments", "standard-2", "boundary-bad-foreign"},
            {x.fault["variant"] for x in d16},
        )
        boundary = next(x for x in d16 if x.fault["variant"] == "boundary-bad-foreign")
        self.assertEqual("REGISTERED", boundary.expected_final_state)
        self.assertTrue(boundary.initial["mixedStudyBadForeign"])
        for case in d16:
            self.assertGreater(int(case.initial["mixedStudyFiles"]), 0)

    def test_e10_calendar_layouts_cover_flat_and_deep(self):
        cases = generate_catalog(ACCEPTANCE_SEEDS[0], "full")
        e10 = [x for x in cases if x.family_id == "E10"]
        self.assertEqual({"flat", "deep"}, {x.fault["layout"] for x in e10})
        self.assertEqual({"13", "00", "99"}, {x.fault["badMonth"] for x in e10})
        for case in e10:
            self.assertTrue(case.initial["calendarControl"])
            if case.fault["layout"] == "deep":
                self.assertEqual("xxx2", case.hospital_profile)
                self.assertEqual("CC", case.initial["discoveryRootPrefix"])

    def test_e11_append_conflict_variants(self):
        cases = generate_catalog(ACCEPTANCE_SEEDS[0], "full")
        e11 = [x for x in cases if x.family_id == "E11"]
        self.assertEqual(
            {"foreign-first", "foreign-last", "deterministic-invalid", "mixed", "data-conflict"},
            {x.fault["variant"] for x in e11},
        )
        for case in e11:
            self.assertTrue(case.initial["foreignAppendRound"])
            self.assertFalse(case.initial.get("appendRound"))
        last = next(x for x in e11 if x.fault["variant"] == "foreign-last")
        self.assertEqual("REGISTERED", last.expected_final_state)
        for variant in ("mixed", "deterministic-invalid"):
            case = next(x for x in e11 if x.fault["variant"] == variant)
            self.assertEqual("REGISTERED", case.expected_final_state)

    def test_e12_pinned_to_calcc_with_one_append_round(self):
        cases = generate_catalog(ACCEPTANCE_SEEDS[0], "full")
        e12 = [x for x in cases if x.family_id == "E12"]
        self.assertEqual(2, len(e12))
        self.assertTrue(all(x.hospital_profile == "xxx2" for x in e12))
        self.assertEqual(
            {False, True}, {bool(x.initial.get("appendRound")) for x in e12}
        )
