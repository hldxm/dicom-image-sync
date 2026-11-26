import tempfile
import unittest
from pathlib import Path
from types import SimpleNamespace

from sync_testset.catalog import generate_catalog
from sync_testset.database import DatabaseHarness, DatabaseSnapshot
from sync_testset.materialize import materialize_case


class RecordingGateway:
    def __init__(self, database="localtest_360"):
        self.config = SimpleNamespace(database=database)
        self.executed = []
        self.queries = []
        self.rows = []

    def execute(self, sql, params=()):
        self.executed.append((" ".join(sql.split()), params))
        return 1

    def executemany(self, sql, rows):
        self.executed.append((" ".join(sql.split()), tuple(rows)))
        return len(rows)

    def query(self, sql, params=()):
        self.queries.append((" ".join(sql.split()), params))
        return list(self.rows)


def _case(family_id="A01"):
    return next(
        case for case in generate_catalog(2026082501, "full")
        if case.family_id == family_id
    )


class DatabaseV6Test(unittest.TestCase):
    def test_oracle_bind_names_do_not_use_reserved_uid_identifier(self):
        source = (Path(__file__).resolve().parents[1] / "sync_testset" / "database.py").read_text(
            encoding="utf-8"
        )
        self.assertNotIn(":uid", source)

    def test_mysql_init_schema_contains_v6a_study_uid_unique_key(self):
        ddl = (
            Path(__file__).resolve().parents[2] / "main" / "ops" / "sql" / "ledger-schema-v6.sql"
        ).read_text(encoding="utf-8")
        self.assertIn(
            "UNIQUE KEY uk_hospital_study_uid (hospital_code, study_instance_uid)", ddl,
        )

    def test_snapshot_exposes_only_v6_ledger_image_and_oracle_surfaces(self):
        snapshot = DatabaseSnapshot((), (), (), (), (), (), (), ())
        self.assertEqual(
            {
                "syncJob", "syncArtifacts", "syncSeries", "syncEvents", "image360",
                "oracleStudy", "oracleSeries", "oracleImage", "relatedSyncJobs",
                "syncScanChunks",
            },
            set(snapshot.to_dict()),
        )

    def test_purge_clears_local_mysql_and_oracle_tables(self):
        mysql = RecordingGateway()
        oracle = RecordingGateway("LOCALTEST")
        report = DatabaseHarness(mysql, oracle).purge_all_local_rows()
        self.assertEqual([], report["errors"])
        self.assertEqual(
            [
                "sync_artifact_reuse", "sync_uk_claim", "sync_parked_path_claim", "sync_image_identity",
                "sync_event", "sync_artifact", "sync_series", "sync_job",
                "sync_scan_cursor", "sync_scan_chunk", "image360", "GENERALIMAGE",
                "GENERALSERIES", "GENERALSTUDY",
            ],
            report["purgedTables"],
        )

    def test_reset_drops_only_owned_v6_fault_triggers(self):
        class TriggerGateway(RecordingGateway):
            def query(self, sql, params=()):
                if "information_schema.TRIGGERS" in sql:
                    return [
                        {"TRIGGER_NAME": "LOCALTEST_BLOCK_D04_0001"},
                        {"TRIGGER_NAME": "LOCALTEST_VERIFY_D14_0001"},
                    ]
                return []

        mysql = TriggerGateway()
        report = DatabaseHarness(mysql, RecordingGateway("LOCALTEST")).reset_local_faults()
        self.assertEqual([], report["errors"])
        self.assertEqual(
            ["LOCALTEST_BLOCK_D04_0001", "LOCALTEST_VERIFY_D14_0001"],
            report["removedMysqlTriggers"],
        )
        self.assertEqual(2, sum(sql.startswith("DROP TRIGGER") for sql, _ in mysql.executed))

    def test_seed_looks_the_job_up_by_business_scope_not_last_insert_id(self):
        case = _case()

        class SeedGateway(RecordingGateway):
            def query(self, sql, params=()):
                self.queries.append((" ".join(sql.split()), params))
                if "FROM sync_job" in sql:
                    return [{"id": 41, "state": "DISCOVERED"}]
                return []

        mysql = SeedGateway()
        with tempfile.TemporaryDirectory() as directory:
            materialized = materialize_case(case, Path(directory), file_limit=1)
            job_id = DatabaseHarness(mysql, RecordingGateway("LOCALTEST")).seed_case(
                case, materialized,
            )
        self.assertEqual(41, job_id)
        self.assertTrue(any("INSERT INTO sync_job" in sql for sql, _ in mysql.executed))
        self.assertFalse(any("LAST_INSERT_ID" in sql for sql, _ in mysql.queries))
        insert_params = next(params for sql, params in mysql.executed if "INSERT INTO sync_job" in sql)
        self.assertIsNone(insert_params[2], "DISCOVERED fixtures must exercise first-file Study UID binding")

    def test_preexisting_image360_rows_carry_the_product_source_path(self):
        # identityEquals 比对 source_document_path（"/"+端点相对路径）：播种行
        # 缺列会让 A10 复位重抽 / A11 追加轮的完整下载链在 preflight 上
        # 被误判"同键行归属不一致"而无限退避。
        case = _case("A11")

        class SeedGateway(RecordingGateway):
            def query(self, sql, params=()):
                if "FROM sync_job" in sql:
                    return [{"id": 41, "state": "REGISTERING"}]
                return []

        with tempfile.TemporaryDirectory() as directory:
            materialized = materialize_case(case, Path(directory), file_limit=2)
            mysql = SeedGateway()
            DatabaseHarness(mysql, RecordingGateway("LOCALTEST")).seed_case(
                case, materialized,
            )
        sql, rows = next(
            (sql, params) for sql, params in mysql.executed
            if "INSERT INTO image360" in sql
        )
        self.assertIn("source_document_path", sql)
        self.assertTrue(rows)
        for row in rows:
            self.assertTrue(
                str(row[4]).startswith("/cases/"),
                f"source path must be endpoint-relative with leading slash: {row[4]}",
            )

    def test_job_row_lookup_matches_xxx2_terminal_case_root(self):
        # xxx2 布局的 study root 以 case_id 结尾（文件平铺在
        # image1/<日期>_N/cases/<caseId>，没有 study 子目录）：只有中缀
        # LIKE 会 0 行命中，xxx2 用例在播种阶段直接崩（application-full
        # -1788245455 的 D04-0001/A10-0001 实跑证实）。
        case = next(
            item for item in generate_catalog(2026082501, "full")
            if item.hospital_profile == "xxx2"
        )
        with tempfile.TemporaryDirectory() as directory:
            materialized = materialize_case(case, Path(directory), file_limit=1)
            root = materialized.remote_study_root.lstrip("/")
        self.assertTrue(
            root.endswith(f"/{case.case_id}"),
            f"xxx2 study root must terminate at the case id: {root}",
        )

        class LookupGateway(RecordingGateway):
            def query(self, sql, params=()):
                self.queries.append((" ".join(sql.split()), params))
                return [{"id": 7, "state": "DISCOVERED"}]

        mysql = LookupGateway()
        DatabaseHarness(mysql, RecordingGateway("LOCALTEST"))._job_rows(case)
        sql, params = mysql.queries[0]
        self.assertIn("OR remote_study_root LIKE %s", sql)
        self.assertEqual(
            (case.hospital_profile, f"%/{case.case_id}/%", f"%/{case.case_id}"),
            params,
        )

    def test_cutover_fixture_placeholders_match_parameters(self):
        # E07 夹具 INSERT 曾有 6 个 %s 却只传 5 个参数（study_id 落空），
        # pymysql 直接抛 TypeError: not enough arguments for format string。
        case = _case("E07")

        class FixtureGateway(RecordingGateway):
            def query(self, sql, params=()):
                self.queries.append((" ".join(sql.split()), params))
                if "GENERALSTUDY_SEQ" in sql:
                    return [{"id": 501}]
                if "FROM sync_job" in sql:
                    return [
                        {"id": 61, "state": "REGISTERED"},
                        {"id": 62, "state": "REGISTERING"},
                        {"id": 63, "state": "DISCOVERED"},
                    ]
                return []

        mysql = FixtureGateway()
        with tempfile.TemporaryDirectory() as directory:
            materialized = materialize_case(case, Path(directory), file_limit=1)
            DatabaseHarness(mysql, FixtureGateway("LOCALTEST")).seed_cutover_fixture(
                case, materialized,
            )
        inserts = [
            (sql, params) for sql, params in mysql.executed
            if "INSERT INTO sync_job" in sql
        ]
        self.assertEqual(3, len(inserts))
        for sql, params in inserts:
            self.assertEqual(
                sql.count("%s"), len(params),
                f"placeholder/param mismatch: {sql} <- {params}",
            )
        # 夹具核对必须限定在自己的三个根上：同院被 park 的历史用例行
        # 不该破坏计数（E07-0002 实跑教训）。
        scoped = next(
            (sql, params) for sql, params in mysql.queries
            if "FROM sync_job" in sql and "remote_study_root IN" in sql
        )
        self.assertEqual(4, len(scoped[1]))
        hospital, root, reg, disc = scoped[1]
        self.assertEqual(case.hospital_profile, hospital)
        self.assertTrue(root.startswith(f"cases/{case.case_id}/"))
        self.assertEqual((root + ".LOCALTEST_REG", root + ".LOCALTEST_DISC"), (reg, disc))

    def test_seed_carries_expired_anchor_by_default_and_fresh_anchor_for_probes(self):
        # 指导 §7：主段没有发现层写锚点，注册静默窗口只认 sync_job.stable_since。
        # 普通播种必须预置过期锚点；B03 探针用 freshStableSince 制造"窗口内"反例。
        probe = next(
            case for case in generate_catalog(2026082501, "full")
            if case.family_id == "B03" and case.fault.get("quietWindowProbe")
        )

        class SeedGateway(RecordingGateway):
            def query(self, sql, params=()):
                if "FROM sync_job" in sql:
                    return [{"id": 41, "state": "PARSED"}]
                return []

        for case, expected in (
            (_case("A01"), "DATE_ADD(NOW(3), INTERVAL -120 SECOND)"),
            (probe, "NOW(3)"),
        ):
            with tempfile.TemporaryDirectory() as directory:
                materialized = materialize_case(case, Path(directory), file_limit=1)
                mysql = SeedGateway()
                DatabaseHarness(mysql, RecordingGateway("LOCALTEST")).seed_case(
                    case, materialized,
                )
            rendered = " ".join(next(
                sql for sql, _ in mysql.executed if "INSERT INTO sync_job" in sql
            ).split())
            self.assertIn(f"VALUES (%s,%s,%s,%s,{expected},%s", rendered)

    def test_retry_and_append_updates_target_the_v6_state_machine(self):
        case = _case("A10")

        class JobGateway(RecordingGateway):
            def query(self, sql, params=()):
                if "FROM sync_job" in sql:
                    return [{"id": 9, "state": "REGISTERED"}]
                return []

        mysql = JobGateway()
        harness = DatabaseHarness(mysql, RecordingGateway("LOCALTEST"))
        self.assertEqual(1, harness.reset_job_for_retry(case))
        self.assertEqual(1, harness.mark_appending(case))
        rendered = "\n".join(sql for sql, _ in mysql.executed)
        # 复位/追加翻转都必须携带过期锚点：重走 PARSED 后注册只认
        # stable_since，锚点缺失的作业会被静默窗口（NO_ANCHOR）饿死。
        self.assertIn(
            "state=%s,stable_since=DATE_ADD(NOW(3), INTERVAL -120 SECOND)", rendered,
        )
        self.assertIn(
            "state='APPENDING',stable_since=DATE_ADD(NOW(3), INTERVAL -120 SECOND)",
            rendered,
        )
        self.assertIn("state='REGISTERED'", rendered)

    def test_failed_case_can_be_parked_without_deleting_its_evidence_rows(self):
        case = _case("D01")

        class JobGateway(RecordingGateway):
            def query(self, sql, params=()):
                if "FROM sync_job" in sql:
                    return [{"id": 19, "state": "READY"}]
                return []

        mysql = JobGateway()
        changed = DatabaseHarness(mysql, RecordingGateway("LOCALTEST")).park_case_after_capture(case)
        self.assertEqual(1, changed)
        rendered = "\n".join(sql for sql, _ in mysql.executed)
        self.assertIn("state='CANCELLED'", rendered)
        self.assertNotIn("DELETE FROM", rendered)

    def test_fault_triggers_are_ledger_transitions_not_legacy_status_updates(self):
        class JobGateway(RecordingGateway):
            def query(self, sql, params=()):
                if "FROM sync_job" in sql:
                    return [{"id": 12, "state": "REGISTERING"}]
                return []

        mysql = JobGateway()
        harness = DatabaseHarness(mysql, RecordingGateway("LOCALTEST"))
        harness.install_status3_blocker(_case("D04"))
        harness.install_visibility_corruption_trigger(_case("D14"))
        rendered = "\n".join(sql for sql, _ in mysql.executed)
        self.assertIn("BEFORE UPDATE ON sync_job", rendered)
        self.assertIn("OLD.state='REGISTERING'", rendered)
        self.assertIn("NEW.state='REGISTERED'", rendered)
        self.assertNotIn("hdsd00_05_02", rendered)

    def test_schema_gate_accepts_current_ledger(self):
        required_tables = [
            "image360", "sync_event", "sync_artifact", "sync_series",
            "sync_job", "sync_scan_cursor", "sync_scan_chunk", "sync_image_identity",
            "sync_artifact_reuse", "sync_uk_claim", "sync_parked_path_claim",
        ]
        required_columns = [
            "stable_since", "verify_remark", "registered_at", "patient_name", "study_date",
            "source_id", "canonical_job_id", "linked_study_uid", "next_eligible_at", "image_identity_id",
        ]

        class SchemaGateway(RecordingGateway):
            def query(self, sql, params=()):
                if "information_schema.TABLES" in sql:
                    return [{"TABLE_NAME": name} for name in required_tables]
                if "information_schema.COLUMNS" in sql:
                    return [{"COLUMN_NAME": name} for name in required_columns]
                if "information_schema.STATISTICS" in sql:
                    return [
                        {"INDEX_NAME": "uk_hospital_study_uid", "COLUMN_NAME": "hospital_code", "SEQ_IN_INDEX": 1, "NON_UNIQUE": 0},
                        {"INDEX_NAME": "uk_hospital_study_uid", "COLUMN_NAME": "study_instance_uid", "SEQ_IN_INDEX": 2, "NON_UNIQUE": 0},
                    ]
                return []

        class OracleSchemaGateway(RecordingGateway):
            def query(self, sql, params=None):
                if "USER_TABLES" in sql:
                    return [{"table_name": table} for table in DatabaseHarness.ORACLE_COLUMNS]
                if "USER_TAB_COLUMNS" in sql:
                    return [
                        {"table_name": table, "column_name": column}
                        for table, columns in DatabaseHarness.ORACLE_COLUMNS.items()
                        for column in columns
                    ]
                if "USER_SEQUENCES" in sql:
                    return [{"sequence_name": name} for name in (
                        "GENERALSTUDY_SEQ", "GENERALSERIES_SEQ", "GENERALIMAGE_SEQ",
                    )]
                return []

        DatabaseHarness(SchemaGateway(), OracleSchemaGateway("LOCALTEST")).require_v6_schema()

    def test_schema_gate_rejects_a_cursor_without_source_id(self):
        class OldCursorGateway(RecordingGateway):
            def query(self, sql, params=()):
                if "information_schema.TABLES" in sql:
                    return [{"TABLE_NAME": name} for name in ("image360", *DatabaseHarness.LEDGER_TABLES)]
                if "information_schema.COLUMNS" in sql and params[1] == "sync_job":
                    return [{"COLUMN_NAME": name} for name in (
                        "stable_since", "verify_remark", "registered_at", "patient_name", "study_date",
                        "source_id", "canonical_job_id", "linked_study_uid", "next_eligible_at",
                    )]
                return []

        with self.assertRaisesRegex(RuntimeError, "sync_scan_cursor.*source_id"):
            DatabaseHarness(OldCursorGateway(), RecordingGateway("LOCALTEST")).require_v6_schema()

    def test_schema_gate_rejects_missing_v6a_study_uid_unique_key(self):
        class MySqlWithoutV6aIndex(RecordingGateway):
            def query(self, sql, params=()):
                if "information_schema.TABLES" in sql:
                    return [{"TABLE_NAME": name} for name in (
                        "image360", *DatabaseHarness.LEDGER_TABLES,
                    )]
                if "information_schema.COLUMNS" in sql:
                    return [{"COLUMN_NAME": name} for name in (
                        "stable_since", "verify_remark", "registered_at", "patient_name", "study_date",
                        "source_id", "canonical_job_id", "linked_study_uid", "next_eligible_at", "image_identity_id",
                    )]
                if "information_schema.STATISTICS" in sql:
                    return []
                return []

        with self.assertRaisesRegex(RuntimeError, "uk_hospital_study_uid"):
            DatabaseHarness(MySqlWithoutV6aIndex(), RecordingGateway("LOCALTEST")).require_v6_schema()

    def test_schema_gate_rejects_missing_oracle_registration_sequence(self):
        class MySqlSchemaGateway(RecordingGateway):
            def query(self, sql, params=()):
                if "information_schema.TABLES" in sql:
                    return [{"TABLE_NAME": name} for name in (
                        "image360", *DatabaseHarness.LEDGER_TABLES,
                    )]
                if "information_schema.COLUMNS" in sql:
                    return [{"COLUMN_NAME": name} for name in (
                        "stable_since", "verify_remark", "registered_at", "patient_name", "study_date",
                        "source_id", "canonical_job_id", "linked_study_uid", "next_eligible_at", "image_identity_id",
                    )]
                if "information_schema.STATISTICS" in sql:
                    return [
                        {"INDEX_NAME": "uk_hospital_study_uid", "COLUMN_NAME": "hospital_code", "SEQ_IN_INDEX": 1, "NON_UNIQUE": 0},
                        {"INDEX_NAME": "uk_hospital_study_uid", "COLUMN_NAME": "study_instance_uid", "SEQ_IN_INDEX": 2, "NON_UNIQUE": 0},
                    ]
                return []

        class OracleWithoutSequences(RecordingGateway):
            def query(self, sql, params=None):
                if "USER_TABLES" in sql:
                    return [{"table_name": table} for table in DatabaseHarness.ORACLE_COLUMNS]
                if "USER_TAB_COLUMNS" in sql:
                    return [
                        {"table_name": table, "column_name": column}
                        for table, columns in DatabaseHarness.ORACLE_COLUMNS.items()
                        for column in columns
                    ]
                if "USER_SEQUENCES" in sql:
                    return []
                return []

        with self.assertRaisesRegex(RuntimeError, "Oracle.*注册序列"):
            DatabaseHarness(
                MySqlSchemaGateway(), OracleWithoutSequences("LOCALTEST"),
            ).require_v6_schema()

    def test_image_series_mismatch_moves_the_whole_case_set_not_one_row(self):
        case = next(
            item for item in generate_catalog(2026082501, "full")
            if item.family_id == "D10" and item.fault.get("variant") == "image-series-mismatch"
        )
        mysql = RecordingGateway()
        DatabaseHarness(mysql, RecordingGateway("LOCALTEST"))._seed_ledger_dirty(7, case)
        statement = next(sql for sql, _ in mysql.executed if sql.startswith("UPDATE image360"))
        self.assertNotIn("LIMIT 1", statement)


if __name__ == "__main__":
    unittest.main()
