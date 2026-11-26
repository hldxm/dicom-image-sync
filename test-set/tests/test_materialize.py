import json
import tempfile
import unittest
from pathlib import Path

import pydicom

from sync_testset.catalog import generate_catalog
from sync_testset.materialize import attach_stale_staging_trace, materialize_case


def _case(family_id: str, predicate=lambda _case: True):
    return next(
        case for case in generate_catalog(2026082501, "full")
        if case.family_id == family_id and predicate(case)
    )


class MaterializeV6Test(unittest.TestCase):
    def test_every_v6_family_can_materialize_a_bounded_fixture(self):
        representatives = {}
        for case in generate_catalog(2026082501, "full"):
            representatives.setdefault(case.family_id, case)
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            for family_id, case in representatives.items():
                with self.subTest(family_id=family_id):
                    materialized = materialize_case(case, root / family_id, file_limit=2)
                    self.assertTrue(materialized.remote_study_root.startswith("/"))
                    self.assertTrue(all(
                        path.startswith(materialized.remote_study_root.rstrip("/") + "/")
                        or path == materialized.remote_study_root
                        for path in materialized.series_paths
                    ))

    def test_append_round_hides_one_file_but_keeps_it_in_expected_result(self):
        case = _case("A06", lambda item: bool(item.initial.get("appendRound")))
        with tempfile.TemporaryDirectory() as directory:
            materialized = materialize_case(case, Path(directory), file_limit=4)
            descriptor = materialized.case_root / "events" / "append-arrival" / "arrival.json"
            data = json.loads(descriptor.read_text(encoding="utf-8"))
            self.assertTrue((descriptor.parent / data["payloadRelative"]).is_file())
            self.assertEqual(
                len(materialized.source_manifest) + 1,
                len(materialized.expected_final_manifest),
            )

    def test_pending_sweep_round_starts_with_one_deferred_source_and_final_file(self):
        case = _case("A11")
        with tempfile.TemporaryDirectory() as directory:
            materialized = materialize_case(case, Path(directory), file_limit=2)
            descriptor = materialized.case_root / "events" / "append-arrival" / "arrival.json"
            data = json.loads(descriptor.read_text(encoding="utf-8"))
            deferred_name = Path(data["targetRelative"]).name
            self.assertTrue((descriptor.parent / data["payloadRelative"]).is_file())
            self.assertEqual(1, len(materialized.source_manifest))
            self.assertEqual(2, len(materialized.expected_final_manifest))
            initial_names = {path.name for path in materialized.final_root.rglob("*") if path.is_file()}
            self.assertNotIn(deferred_name, initial_names)

    def test_discovery_final_layout_mirrors_the_endpoint_rooted_full_path(self):
        # 产品的最终路径 = final-root + FTP 全路径（含院码段）；期望清单必须
        # 同构为 <transport>/<hospital>/cases/...，否则首轮发布后全部文件
        # 会被误判 missing（2026-09-01 实跑 E01 证实）。
        case = _case("E01")
        with tempfile.TemporaryDirectory() as directory:
            materialized = materialize_case(case, Path(directory), file_limit=2)
            hospital = case.hospital_profile
            transport = "xxx11" if hospital.startswith("xxx11") else hospital
            self.assertTrue(materialized.expected_final_manifest)
            for entry in materialized.expected_final_manifest:
                self.assertEqual(
                    (transport, hospital, "cases"),
                    tuple(Path(entry.relative_path).parts[:3]),
                )
            for entry in materialized.source_manifest:
                parts = Path(entry.relative_path).parts
                self.assertEqual((hospital, "cases"), parts[:2])

    def test_same_path_mutation_fixture_changes_size_and_content_but_freezes_expected_final(self):
        case = _case("E09")
        with tempfile.TemporaryDirectory() as directory:
            materialized = materialize_case(case, Path(directory), file_limit=2)
            event_dir = materialized.case_root / "events" / "same-path-mutation"
            descriptor = json.loads((event_dir / "mutation.json").read_text(encoding="utf-8"))
            self.assertNotEqual(descriptor["originalSize"], descriptor["mutatedSize"])
            self.assertNotEqual(descriptor["originalSha256"], descriptor["mutatedSha256"])
            self.assertEqual(0, len(materialized.source_manifest))
            self.assertEqual(2, len(materialized.expected_final_manifest))

    def test_empty_source_revival_starts_empty_and_retains_delivery_payload(self):
        for family_id, predicate in (
            ("B11", lambda _item: True),
            ("A10", lambda item: bool(item.fault.get("reviveDeliverSource"))),
        ):
            case = _case(family_id, predicate)
            with self.subTest(family_id=family_id), tempfile.TemporaryDirectory() as directory:
                materialized = materialize_case(case, Path(directory), file_limit=2)
                arrivals = json.loads((
                    materialized.case_root / "events" / "source-arrival" / "arrivals.json"
                ).read_text(encoding="utf-8"))
                self.assertEqual(0, len(materialized.source_manifest))
                self.assertTrue(arrivals)
                self.assertTrue(all(
                    (materialized.case_root / "events" / "source-arrival" / item["payloadRelative"]).is_file()
                    for item in arrivals
                ))

    def test_partial_series_family_omits_the_unqualified_series(self):
        case = _case("C07")
        with tempfile.TemporaryDirectory() as directory:
            materialized = materialize_case(case, Path(directory), file_limit=6)
            qualified = set()
            for entry in materialized.expected_final_manifest:
                dataset = pydicom.dcmread(
                    materialized.expected_final_root / entry.relative_path,
                    stop_before_pixels=True,
                )
                qualified.add(str(dataset.SeriesInstanceUID))
            self.assertEqual(set(case.series_uids[:-1]), qualified)
            self.assertNotIn(case.series_uids[-1], qualified)

    def test_xxx2_series_share_one_study_root(self):
        case = _case("A02", lambda item: item.hospital_profile == "xxx2")
        with tempfile.TemporaryDirectory() as directory:
            materialized = materialize_case(case, Path(directory), file_limit=case.series_count)
            self.assertGreater(len(materialized.series_paths), 1)
            self.assertTrue(all(
                Path(path).parent.as_posix() == materialized.remote_study_root
                for path in materialized.series_paths
            ))

    def test_d13_residue_uses_the_exact_seeded_job_key(self):
        case = _case("D13")
        with tempfile.TemporaryDirectory() as directory:
            materialized = materialize_case(case, Path(directory), file_limit=2)
            updated = attach_stale_staging_trace(case, materialized, 17)
            descriptor = json.loads((
                updated.case_root / "events" / "stale-staging.json"
            ).read_text(encoding="utf-8"))
            self.assertEqual(f"{case.hospital_profile}/17", descriptor["jobKey"])
            stale = updated.final_root / descriptor["relativePath"]
            self.assertTrue(any(stale.glob("*.part")))
            self.assertTrue(any(stale.glob("*.ready")))

    def test_d06_contains_multiple_dicom_candidates_and_one_ambiguous_attachment(self):
        case = _case("D06")
        with tempfile.TemporaryDirectory() as directory:
            materialized = materialize_case(case, Path(directory), file_limit=case.series_count)
            sources = [path for path in materialized.ftp_root.rglob("*") if path.is_file()]
            self.assertEqual(1, sum(path.suffix.lower() == ".jpg" for path in sources))
            dicom_uids = {
                str(pydicom.dcmread(path, stop_before_pixels=True).SeriesInstanceUID)
                for path in sources if path.suffix.lower() != ".jpg"
            }
            self.assertGreaterEqual(len(dicom_uids), 2)

    def test_c03_really_contains_an_empty_sop_uid(self):
        case = _case("C03")
        with tempfile.TemporaryDirectory() as directory:
            materialized = materialize_case(case, Path(directory), file_limit=1)
            source = next(
                path for path in materialized.ftp_root.rglob("*") if path.is_file()
            )
            dataset = pydicom.dcmread(source, stop_before_pixels=True)
            self.assertEqual("", str(getattr(dataset, "SOPInstanceUID", "")))


if __name__ == "__main__":
    unittest.main()


class AuditBatch1MaterializeTest(unittest.TestCase):
    """审核批 1 造数面：D16 双 Study、E10 日历树、E11 外源追加载荷、
    E12 非空 discovery-root 布局。"""

    def test_d16_mixed_study_fixture_has_two_study_uids(self):
        case = _case("D16", lambda c: c.fault["variant"] == "standard")
        with tempfile.TemporaryDirectory() as directory:
            materialized = materialize_case(case, Path(directory), file_limit=6)
            studies = set()
            for path in (materialized.ftp_root).rglob("*.dcm"):
                dataset = pydicom.dcmread(path, stop_before_pixels=True)
                studies.add(str(dataset.StudyInstanceUID))
            self.assertEqual(
                {case.study_uid, f"{case.study_uid}.FOR"}, studies,
            )

    def test_d16_boundary_keeps_foreign_files_malformed(self):
        case = _case("D16", lambda c: c.fault["variant"] == "boundary-bad-foreign")
        with tempfile.TemporaryDirectory() as directory:
            materialized = materialize_case(case, Path(directory), file_limit=6)
            bad = list(materialized.ftp_root.rglob("LOCALTEST_*[0-9].dcm"))
            self.assertTrue(any(path.stat().st_size < 512 for path in bad))

    def test_e10_calendar_paths_and_control_exam(self):
        case = _case("E10", lambda c: c.fault["layout"] == "flat")
        with tempfile.TemporaryDirectory() as directory:
            materialized = materialize_case(case, Path(directory), file_limit=4)
            self.assertTrue(materialized.remote_study_root.startswith(
                f"/{case.hospital_profile}/2026/{case.fault['badMonth']}/{case.case_id}"
            ))
            control = list((materialized.ftp_root).rglob(f"{case.case_id}-CTL/**/*.dcm"))
            self.assertEqual(2, len(control))

    def test_e10_deep_layout_lives_under_calcc_cc(self):
        case = _case("E10", lambda c: c.fault["layout"] == "deep")
        with tempfile.TemporaryDirectory() as directory:
            materialized = materialize_case(case, Path(directory), file_limit=4)
            self.assertEqual("xxx2", case.hospital_profile)
            self.assertTrue(materialized.remote_study_root.startswith(
                f"/xxx2/CC/2026/{case.fault['badMonth']}/{case.case_id}"
            ))

    def test_e11_foreign_append_payloads_are_staged(self):
        with tempfile.TemporaryDirectory() as directory:
            for variant, expected_names in (
                ("foreign-first", {"0-LOCALTEST_FOREIGN.dcm"}),
                ("foreign-last", {"LOCALTEST_APPEND_MATCH.dcm", "LOCALTEST_ZZ_FOREIGN.dcm"}),
                ("deterministic-invalid", {"LOCALTEST_APPEND_BAD_SOP.dcm"}),
                ("mixed", {"LOCALTEST_APPEND_MATCH.dcm", "LOCALTEST_ZZ_BADSOP.dcm"}),
            ):
                case = _case("E11", lambda c, v=variant: c.fault["variant"] == v)
                materialized = materialize_case(case, Path(directory) / variant, file_limit=4)
                descriptor = (
                    materialized.case_root / "events" / "append-arrival-foreign" / "arrivals.json"
                )
                arrivals = json.loads(descriptor.read_text(encoding="utf-8"))["files"]
                self.assertEqual(
                    expected_names,
                    {Path(entry["targetRelative"]).name for entry in arrivals},
                )

    def test_e12_layout_sits_under_discovery_root_prefix(self):
        case = _case("E12", lambda c: not c.initial.get("appendRound"))
        with tempfile.TemporaryDirectory() as directory:
            materialized = materialize_case(case, Path(directory), file_limit=4)
            self.assertTrue(materialized.remote_study_root.startswith(
                f"/xxx2/CC/cases/{case.case_id}/"
            ))
