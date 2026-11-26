from __future__ import annotations

import json
import re
import threading
from contextlib import contextmanager
from dataclasses import dataclass
from pathlib import Path
from typing import Any, Iterator, Sequence

from .config import MySqlConfig, OracleConfig
from .materialize import MaterializedCase, _normalized_name as _normalized_file_name
from .models import CasePlan, KNOWN_JOB_STATES


def _json_default(value: Any) -> str:
    return value.isoformat() if hasattr(value, "isoformat") else str(value)


class MySqlGateway:
    """Small autocommit pool used by the polling-heavy local runner."""

    def __init__(self, config: MySqlConfig):
        self.config = config
        self._pool: list = []
        self._lock = threading.Lock()

    def _connect(self):
        try:
            import pymysql
        except ImportError as exc:  # pragma: no cover
            raise RuntimeError("PyMySQL is required for integration execution") from exc
        return pymysql.connect(
            host=self.config.host,
            port=self.config.port,
            user=self.config.user,
            password=self.config.password,
            database=self.config.database,
            charset="utf8mb4",
            connect_timeout=5,
            read_timeout=10,
            write_timeout=10,
            autocommit=True,
            cursorclass=pymysql.cursors.DictCursor,
        )

    @contextmanager
    def connection(self):
        with self._lock:
            connection = self._pool.pop() if self._pool else None
        if connection is None:
            connection = self._connect()
        else:
            try:
                connection.ping(reconnect=True)
            except Exception:
                try:
                    connection.close()
                except Exception:
                    pass
                connection = self._connect()
        try:
            yield connection
        except Exception:
            try:
                connection.close()
            except Exception:
                pass
            raise
        else:
            try:
                if connection.open:
                    with self._lock:
                        self._pool.append(connection)
            except Exception:
                pass

    def execute(self, sql: str, params: Sequence[Any] = ()) -> int:
        with self.connection() as connection:
            with connection.cursor() as cursor:
                count = cursor.execute(sql, params)
            return count

    def executemany(self, sql: str, rows: Sequence[Sequence[Any]]) -> int:
        if not rows:
            return 0
        with self.connection() as connection:
            with connection.cursor() as cursor:
                count = cursor.executemany(sql, rows)
            return count

    def query(self, sql: str, params: Sequence[Any] = ()) -> list[dict[str, Any]]:
        with self.connection() as connection:
            with connection.cursor() as cursor:
                cursor.execute(sql, params)
                return [dict(row) for row in cursor.fetchall()]

    def ping(self) -> None:
        self.query("SELECT 1 AS ok")


class OracleGateway:
    """Pooled LOCALTEST Oracle connections with bounded round trips."""

    def __init__(self, config: OracleConfig):
        self.config = config
        self._pool: list = []
        self._lock = threading.Lock()

    def _connect(self):
        try:
            import oracledb
        except ImportError as exc:  # pragma: no cover
            raise RuntimeError("python-oracledb is required for integration execution") from exc
        connection = oracledb.connect(
            user=self.config.user,
            password=self.config.password,
            dsn=self.config.dsn,
            tcp_connect_timeout=10.0,
        )
        connection.call_timeout = 15000
        return connection

    @contextmanager
    def connection(self):
        with self._lock:
            connection = self._pool.pop() if self._pool else None
        if connection is None:
            connection = self._connect()
        else:
            try:
                connection.ping()
            except Exception:
                try:
                    connection.close()
                except Exception:
                    pass
                connection = self._connect()
        try:
            yield connection
        except Exception:
            try:
                connection.close()
            except Exception:
                pass
            raise
        else:
            with self._lock:
                self._pool.append(connection)

    def execute(self, sql: str, params: dict[str, Any] | None = None) -> int:
        with self.connection() as connection:
            with connection.cursor() as cursor:
                cursor.execute(sql, params or {})
                count = cursor.rowcount
            connection.commit()
            return count

    def query(self, sql: str, params: dict[str, Any] | None = None) -> list[dict[str, Any]]:
        with self.connection() as connection:
            with connection.cursor() as cursor:
                cursor.execute(sql, params or {})
                columns = [item[0].lower() for item in cursor.description]
                rows = [dict(zip(columns, row)) for row in cursor.fetchall()]
            connection.commit()
            return rows

    def ping(self) -> None:
        self.query("SELECT 1 AS ok FROM DUAL")


@dataclass(frozen=True)
class DatabaseSnapshot:
    job: tuple[dict[str, Any], ...]
    artifacts: tuple[dict[str, Any], ...]
    ledger_series: tuple[dict[str, Any], ...]
    events: tuple[dict[str, Any], ...]
    image360: tuple[dict[str, Any], ...]
    oracle_study: tuple[dict[str, Any], ...]
    oracle_series: tuple[dict[str, Any], ...]
    oracle_image: tuple[dict[str, Any], ...]
    related_jobs: tuple[dict[str, Any], ...] = ()
    # v6.1：本院块状态行（E 族块健康断言用；主段发现层关闭时为空元组）
    scan_chunks: tuple[dict[str, Any], ...] = ()

    def to_dict(self) -> dict[str, Any]:
        return {
            "syncJob": list(self.job),
            "syncArtifacts": list(self.artifacts),
            "syncSeries": list(self.ledger_series),
            "syncEvents": list(self.events),
            "image360": list(self.image360),
            "oracleStudy": list(self.oracle_study),
            "oracleSeries": list(self.oracle_series),
            "oracleImage": list(self.oracle_image),
            "relatedSyncJobs": list(self.related_jobs),
            "syncScanChunks": list(self.scan_chunks),
        }

    def write(self, path: Path) -> None:
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(
            json.dumps(self.to_dict(), ensure_ascii=False, indent=2, default=_json_default),
            encoding="utf-8",
        )


_TRANSIENT_DB_MARKERS = (
    "DPY-4024", "call timeout", "connection timed out", "Lost connection", "timed out",
)


def _is_transient_db_error(exc: Exception) -> bool:
    return any(marker in str(exc) for marker in _TRANSIENT_DB_MARKERS)


class DatabaseHarness:
    # v6.1：sync_scan_chunk 必须随每例清理（适配指导 §2.1）——块表残留
    # last_scan_at 会让下个用例撞 10 分钟守卫；清空 = 块回到无行 = 首扫
    # 优先级 2 立即扫，是最重要的跨用例隔离手段（jar 侧无 DELETE 语句）。
    LEDGER_TABLES = ("sync_event", "sync_artifact", "sync_series", "sync_job",
                     "sync_scan_cursor", "sync_scan_chunk", "sync_image_identity",
                     "sync_artifact_reuse", "sync_uk_claim", "sync_parked_path_claim")
    ORACLE_COLUMNS = {
        "GENERALSTUDY": {
            "COMMONSTUDYID", "HOSPITALID", "PATIENTID", "PATIENTNAME",
            "PATIENTBIRTHDATE", "PATIENTSEX", "PATIENTAGE", "STUDYINSTANCEUID",
            "STUDYDATE", "STUDYTIME", "ACCESSIONNUMBER", "REFERRINGPHYSICIANSNAME",
            "STUDYDESCRIPTION", "STUDYID", "STATUS", "LASTSTATUSCHANGETIME", "COMMENTS",
        },
        "GENERALSERIES": {
            "COMMONSERIESID", "COMMONSTUDYID", "STUDYINSTANCEUID", "SERIESINSTANCEUID",
            "MODALITY", "SERIESNUMBER", "SERIESDATE", "SERIESTIME",
            "PERFORMINGPHYSICIANSNAME", "SERIESDESCRIPTION", "PATIENTPOSITION",
            "PROTOCOLNAME", "OPERATORSNAME", "BODYPARTEXAMINED", "LATERALITY",
            "CALLINGAETITLE", "STORAGEID", "THUMBPATH", "THUMBFILENAME", "COMMENTS",
            "SLICESPACING", "INSTITUTIONNAME", "STATUS",
        },
        "GENERALIMAGE": {
            "COMMONIMAGEID", "COMMONSERIESID", "SERIESINSTANCEUID", "INSTANCENUMBER",
            "SOPINSTANCEUID", "PATIENTORIENTATION", "IMAGETYPE", "INSTANCECREATIONDATE",
            "INSTANCECREATIONTIME", "ACQUISITIONNUMBER", "ACQUISITIONDATETIME",
            "IMAGECOMMENTS", "STORAGEID", "DOCUMENTPATH", "DOCUMENTNAME", "IMAGEPOSITION",
            "RECEIVETIME", "MODALITY", "SOPCLASSUID", "IMAGEHEIGHT", "IMAGEWIDTH",
            "BITSALLOCATED", "BITSSTORED", "STATUS", "COMMENTS", "LASTSTATUSCHANGEDATE",
            "FILEMD5", "IMAGEORIENTATION", "ACQUISITIONDATE", "ACQUISITIONTIME",
        },
    }

    def __init__(self, mysql360: MySqlGateway, oracle: OracleGateway):
        self.mysql360 = mysql360
        self.oracle = oracle

    def ping(self) -> None:
        self.mysql360.ping()
        self.oracle.ping()
        self.require_v6_schema()

    def require_v6_schema(self) -> None:
        rows = self.mysql360.query(
            "SELECT TABLE_NAME FROM information_schema.TABLES WHERE TABLE_SCHEMA=%s",
            (self.mysql360.config.database,),
        )
        present = {str(row.get("TABLE_NAME", row.get("table_name", ""))).lower() for row in rows}
        required = {"image360", *self.LEDGER_TABLES}
        missing = sorted(required - present)
        if missing:
            raise RuntimeError(
                "LOCALTEST MySQL 360 缺少 v6 表 " + str(missing)
                + "；请按 env/compose.yml 的初始化脚本重建或迁移本地测试卷"
            )
        required_columns = {
            "sync_job": {"stable_since", "verify_remark", "registered_at", "patient_name",
                         "study_date", "source_id", "canonical_job_id", "linked_study_uid",
                         "next_eligible_at"},
            "sync_scan_cursor": {"source_id"},
            "sync_scan_chunk": {"source_id"},
            "sync_artifact": {"image_identity_id"},
        }
        for table, expected in required_columns.items():
            columns = self.mysql360.query(
                "SELECT COLUMN_NAME FROM information_schema.COLUMNS "
                "WHERE TABLE_SCHEMA=%s AND TABLE_NAME=%s",
                (self.mysql360.config.database, table),
            )
            names = {str(row.get("COLUMN_NAME", row.get("column_name", ""))).lower() for row in columns}
            missing_columns = sorted(expected - names)
            if missing_columns:
                raise RuntimeError(f"LOCALTEST {table} 缺列: {missing_columns}")
        index_rows = self.mysql360.query(
            "SELECT INDEX_NAME,COLUMN_NAME,SEQ_IN_INDEX,NON_UNIQUE "
            "FROM information_schema.STATISTICS "
            "WHERE TABLE_SCHEMA=%s AND TABLE_NAME='sync_job' ORDER BY INDEX_NAME,SEQ_IN_INDEX",
            (self.mysql360.config.database,),
        )
        study_uid_index = sorted(
            (
                int(row.get("SEQ_IN_INDEX", row.get("seq_in_index", 0))),
                str(row.get("COLUMN_NAME", row.get("column_name", ""))).lower(),
                int(row.get("NON_UNIQUE", row.get("non_unique", 1))),
            )
            for row in index_rows
            if str(row.get("INDEX_NAME", row.get("index_name", ""))).lower()
            == "uk_hospital_study_uid"
        )
        if study_uid_index != [
            (1, "hospital_code", 0),
            (2, "study_instance_uid", 0),
        ]:
            raise RuntimeError(
                "LOCALTEST sync_job 缺少 v6a 唯一键 "
                "uk_hospital_study_uid(hospital_code,study_instance_uid)"
            )

        oracle_tables = {
            str(row.get("table_name", row.get("TABLE_NAME", ""))).upper()
            for row in self.oracle.query("SELECT TABLE_NAME FROM USER_TABLES")
        }
        missing_oracle = sorted(set(self.ORACLE_COLUMNS) - oracle_tables)
        if missing_oracle:
            raise RuntimeError(
                "LOCALTEST Oracle 缺少 GENERAL 表 " + str(missing_oracle)
                + "；请按 env/oracle/init/001_schema.sql 重建本地测试卷"
            )
        column_rows = self.oracle.query(
            "SELECT TABLE_NAME,COLUMN_NAME FROM USER_TAB_COLUMNS "
            "WHERE TABLE_NAME IN ('GENERALSTUDY','GENERALSERIES','GENERALIMAGE')"
        )
        actual_columns: dict[str, set[str]] = {table: set() for table in self.ORACLE_COLUMNS}
        for row in column_rows:
            table = str(row.get("table_name", row.get("TABLE_NAME", ""))).upper()
            column = str(row.get("column_name", row.get("COLUMN_NAME", ""))).upper()
            if table in actual_columns:
                actual_columns[table].add(column)
        missing_columns = {
            table: sorted(required - actual_columns[table])
            for table, required in self.ORACLE_COLUMNS.items()
            if required - actual_columns[table]
        }
        if missing_columns:
            raise RuntimeError(f"LOCALTEST Oracle GENERAL 表缺少注册契约列: {missing_columns}")
        sequences = {
            str(row.get("sequence_name", row.get("SEQUENCE_NAME", ""))).upper()
            for row in self.oracle.query("SELECT SEQUENCE_NAME FROM USER_SEQUENCES")
        }
        required_sequences = {"GENERALSTUDY_SEQ", "GENERALSERIES_SEQ", "GENERALIMAGE_SEQ"}
        missing_sequences = sorted(required_sequences - sequences)
        if missing_sequences:
            raise RuntimeError(f"LOCALTEST Oracle 缺少注册序列: {missing_sequences}")

    def _retry_transient(self, operation, what: str):
        for attempt in (1, 2):
            try:
                return operation()
            except Exception as exc:
                if attempt == 2 or not _is_transient_db_error(exc):
                    raise
                print(f"[warn] {what} 瞬时超时，重试一次: {type(exc).__name__}: {exc}", flush=True)

    @staticmethod
    def _case_root_patterns(case: CasePlan) -> tuple[str, str]:
        """按 case_id 定位台账行的 LIKE 模式（中缀 + 终端段）。

        xxx2 布局的 study root 直接以 case_id 结尾（文件平铺在
        image1/<日期>_N/cases/<caseId> 里，没有 study 子目录），只有
        中缀模式会漏掉它；终端模式以 "/<caseId>" 收尾，不会误吞
        D15 辅助行（…-owner）或 E07 夹具行（….LOCALTEST_REG）。
        """
        return f"%/{case.case_id}/%", f"%/{case.case_id}"

    def _job_rows(self, case: CasePlan) -> list[dict[str, Any]]:
        infix, terminal = self._case_root_patterns(case)
        return self.mysql360.query(
            "SELECT * FROM sync_job WHERE hospital_code=%s "
            "AND (remote_study_root LIKE %s OR remote_study_root LIKE %s) ORDER BY id",
            (case.hospital_profile, infix, terminal),
        )

    @staticmethod
    def _study_uid_owner_root(case: CasePlan) -> str:
        return f"localtest-owner/{case.case_id}-owner"

    def _related_job_rows(self, case: CasePlan) -> list[dict[str, Any]]:
        if case.family_id != "D15":
            return []
        return self.mysql360.query(
            "SELECT * FROM sync_job WHERE hospital_code=%s AND remote_study_root=%s ORDER BY id",
            (case.hospital_profile, self._study_uid_owner_root(case)),
        )

    def job_id(self, case: CasePlan) -> int | None:
        rows = self._job_rows(case)
        return int(rows[0]["id"]) if len(rows) == 1 else None

    def cleanup_case(self, case: CasePlan) -> None:
        self.remove_status3_blocker(case)
        self.remove_visibility_corruption_trigger(case)
        # E10 对照检查（正常月目录）与主检查同批清理：按 <caseId>-CTL 终端
        # 段定位其台账行，image360/Oracle 按对照 Study/Series UID 清。
        control = case.initial.get("calendarControl")
        control_series_uids: list[str] = []
        if control:
            control_study = case.study_uid + str(control.get("studyUidSuffix") or ".CTL")
            control_series_uids = [f"{control_study}.1"]
            control_jobs = self.mysql360.query(
                "SELECT id FROM sync_job WHERE hospital_code=%s AND remote_study_root LIKE %s",
                (case.hospital_profile, f"%/{case.case_id}-CTL"),
            )
        else:
            control_jobs = []
        for row in [*control_jobs, *self._job_rows(case), *self._related_job_rows(case)]:
            job_id = int(row["id"])
            self.mysql360.execute(
                "DELETE r FROM sync_artifact_reuse r JOIN sync_artifact a ON a.id=r.artifact_id "
                "WHERE a.job_id=%s", (job_id,),
            )
            self.mysql360.execute("DELETE FROM sync_uk_claim WHERE job_id=%s", (job_id,))
            self.mysql360.execute("DELETE FROM sync_parked_path_claim WHERE job_id=%s", (job_id,))
            self.mysql360.execute("DELETE FROM sync_image_identity WHERE canonical_job_id=%s", (job_id,))
            self.mysql360.execute("DELETE FROM sync_event WHERE job_id=%s", (job_id,))
            self.mysql360.execute("DELETE FROM sync_artifact WHERE job_id=%s", (job_id,))
            self.mysql360.execute("DELETE FROM sync_series WHERE job_id=%s", (job_id,))
            self.mysql360.execute("DELETE FROM sync_job WHERE id=%s", (job_id,))
        all_series = [*case.series_uids, *control_series_uids]
        placeholders = ",".join(["%s"] * len(all_series))
        # 路径定界按 /<caseId>/ 中缀（布局无关：cases/ 树与日历树同构覆盖）。
        self.mysql360.execute(
            "DELETE FROM image360 WHERE series_instance_uid IN (" + placeholders + ") "
            "OR document_path LIKE %s OR source_document_path LIKE %s",
            (*all_series, f"%/{case.case_id}/%", f"%/{case.case_id}/%"),
        )

        def oracle_cleanup() -> None:
            for uid in all_series:
                self.oracle.execute(
                    "DELETE FROM GENERALIMAGE WHERE SERIESINSTANCEUID=:series_uid",
                    {"series_uid": uid},
                )
                self.oracle.execute(
                    "DELETE FROM GENERALSERIES WHERE SERIESINSTANCEUID=:series_uid",
                    {"series_uid": uid},
                )
            self.oracle.execute(
                "DELETE FROM GENERALSTUDY WHERE STUDYINSTANCEUID=:study_uid",
                {"study_uid": case.study_uid},
            )
            if control:
                self.oracle.execute(
                    "DELETE FROM GENERALSTUDY WHERE STUDYINSTANCEUID=:study_uid",
                    {"study_uid": case.study_uid + str(control.get("studyUidSuffix") or ".CTL")},
                )

        self._retry_transient(oracle_cleanup, f"cleanup {case.case_id} Oracle")
        if case.family_id in {
            "E01", "E02", "E03", "E04", "E05", "E06", "E08", "E09",
            "E10", "E11", "E12", "E13", "E14",
        }:
            # scan_mode 以行值优先于 profile；不清会让 E02/E08 的
            # INCREMENTAL 水位污染后续同院用例，造成顺序依赖。
            self.mysql360.execute(
                "DELETE FROM sync_scan_cursor WHERE hospital_code=%s",
                (case.hospital_profile,),
            )
            # v6.1 块表同样随 E 例清理：守卫旋钮虽已配 1s，残留行仍会带
            # last_scan_at 影响下例首扫优先级判定（无行=首扫立即扫）。
            self.mysql360.execute(
                "DELETE FROM sync_scan_chunk WHERE hospital_code=%s",
                (case.hospital_profile,),
            )

    def reset_local_faults(self) -> dict[str, Any]:
        removed: list[str] = []
        errors: list[str] = []
        try:
            rows = self.mysql360.query(
                "SELECT TRIGGER_NAME FROM information_schema.TRIGGERS WHERE TRIGGER_SCHEMA=%s "
                "AND (TRIGGER_NAME LIKE %s OR TRIGGER_NAME LIKE %s)",
                (self.mysql360.config.database, "LOCALTEST_BLOCK_%", "LOCALTEST_VERIFY_%"),
            )
        except Exception as exc:
            rows = []
            errors.append(f"list LOCALTEST triggers: {type(exc).__name__}: {exc}")
        for row in rows:
            name = str(row.get("TRIGGER_NAME", row.get("trigger_name", "")))
            try:
                if not re.fullmatch(r"LOCALTEST_(BLOCK|VERIFY)_[A-Za-z0-9_]+", name):
                    raise RuntimeError(f"refusing to drop non-LOCALTEST trigger: {name}")
                self.mysql360.execute(f"DROP TRIGGER IF EXISTS `{name}`")
                removed.append(name)
            except Exception as exc:
                errors.append(f"drop {name}: {type(exc).__name__}: {exc}")
        return {"removedMysqlTriggers": removed, "errors": errors}

    def purge_all_local_rows(self) -> dict[str, Any]:
        report = self.reset_local_faults()
        errors: list[str] = report["errors"]
        purged: list[str] = []
        statements = [
            (self.mysql360, "DELETE FROM sync_artifact_reuse"),
            (self.mysql360, "DELETE FROM sync_uk_claim"),
            (self.mysql360, "DELETE FROM sync_parked_path_claim"),
            (self.mysql360, "DELETE FROM sync_image_identity"),
            (self.mysql360, "DELETE FROM sync_event"),
            (self.mysql360, "DELETE FROM sync_artifact"),
            (self.mysql360, "DELETE FROM sync_series"),
            (self.mysql360, "DELETE FROM sync_job"),
            (self.mysql360, "DELETE FROM sync_scan_cursor"),
            (self.mysql360, "DELETE FROM sync_scan_chunk"),
            (self.mysql360, "DELETE FROM image360"),
            (self.oracle, "DELETE FROM GENERALIMAGE"),
            (self.oracle, "DELETE FROM GENERALSERIES"),
            (self.oracle, "DELETE FROM GENERALSTUDY"),
        ]
        for gateway, statement in statements:
            try:
                gateway.execute(statement)
                purged.append(statement.split("FROM ")[-1])
            except Exception as exc:
                errors.append(f"purge {statement}: {type(exc).__name__}: {exc}")
        report["purgedTables"] = purged
        return report

    @staticmethod
    def _block_trigger_name(case: CasePlan) -> str:
        return "LOCALTEST_BLOCK_" + case.case_id.replace("-", "_")

    def install_status3_blocker(self, case: CasePlan) -> None:
        """D04: fail the REGISTERING -> REGISTERED ledger CAS after Oracle commits."""
        name = self._block_trigger_name(case)
        self.mysql360.execute(f"DROP TRIGGER IF EXISTS `{name}`")
        job_id = self.job_id(case)
        if job_id is None:
            raise RuntimeError("cannot arm D04 before exactly one sync_job exists")
        self.mysql360.execute(
            f"""CREATE TRIGGER `{name}` BEFORE UPDATE ON sync_job FOR EACH ROW
                BEGIN
                  IF OLD.id=%s AND OLD.state='REGISTERING' AND NEW.state='REGISTERED' THEN
                    SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='LOCALTEST injected postcommit CAS failure';
                  END IF;
                END""",
            (job_id,),
        )

    def remove_status3_blocker(self, case: CasePlan) -> None:
        self.mysql360.execute(f"DROP TRIGGER IF EXISTS `{self._block_trigger_name(case)}`")

    @staticmethod
    def _verify_trigger_name(case: CasePlan) -> str:
        return "LOCALTEST_VERIFY_" + case.case_id.replace("-", "_")

    def install_visibility_corruption_trigger(self, case: CasePlan) -> None:
        name = self._verify_trigger_name(case)
        self.mysql360.execute(f"DROP TRIGGER IF EXISTS `{name}`")
        job_id = self.job_id(case)
        if job_id is None:
            raise RuntimeError("cannot arm D14 before exactly one sync_job exists")
        placeholders = ",".join(["%s"] * len(case.series_uids))
        self.mysql360.execute(
            f"""CREATE TRIGGER `{name}` BEFORE UPDATE ON sync_job FOR EACH ROW
                BEGIN
                  IF OLD.id=%s AND OLD.state='REGISTERING' AND NEW.state='REGISTERED' THEN
                    UPDATE image360 SET document_name=CONCAT(document_name,'.LOCALTEST_VERIFY')
                     WHERE series_instance_uid IN ({placeholders}) AND file_type='dcm';
                  END IF;
                END""",
            (job_id, *case.series_uids),
        )

    def remove_visibility_corruption_trigger(self, case: CasePlan) -> None:
        self.mysql360.execute(f"DROP TRIGGER IF EXISTS `{self._verify_trigger_name(case)}`")

    def repair_visibility_corruption(self, case: CasePlan) -> None:
        placeholders = ",".join(["%s"] * len(case.series_uids))
        self.mysql360.execute(
            "UPDATE image360 SET document_name=TRIM(TRAILING '.LOCALTEST_VERIFY' FROM document_name) "
            f"WHERE series_instance_uid IN ({placeholders}) AND document_name LIKE %s",
            (*case.series_uids, "%.LOCALTEST_VERIFY"),
        )

    def count_visibility_corruption(self, case: CasePlan) -> int:
        placeholders = ",".join(["%s"] * len(case.series_uids))
        rows = self.mysql360.query(
            "SELECT COUNT(*) AS n FROM image360 WHERE series_instance_uid IN ("
            + placeholders + ") AND document_name LIKE %s",
            (*case.series_uids, "%.LOCALTEST_VERIFY"),
        )
        return int(rows[0]["n"]) if rows else 0

    def seed_case(self, case: CasePlan, materialized: MaterializedCase) -> int:
        state = str(case.initial.get("jobState", "DISCOVERED"))
        if state not in KNOWN_JOB_STATES:
            raise ValueError(f"invalid initial job state: {state}")
        registered_at = "NOW(3)" if case.initial.get("registeredAtPresent") else "NULL"
        # 注册静默窗口（QuietWindowPolicy）只认 sync_job.stable_since，而主段
        # 发现层关闭、没有任何组件会写锚点：锚点 NULL 的 PARSED 作业会被
        # NO_ANCHOR 无限期扣住。默认预置 120 秒前的过期锚点（指导 §7：
        # "预置 PARSED 想立即注册，直接把 stable_since 写成过去时间"），
        # 等价"发现层早已锚定且窗口已到期"；B03 探针才用 freshStableSince
        # 制造"窗口内"反例。
        stable_since = (
            "NOW(3)" if case.initial.get("freshStableSince")
            else "DATE_ADD(NOW(3), INTERVAL -120 SECOND)"
        )
        bound_study_uid = (
            case.study_uid
            if state in {"PARSED", "REGISTERING", "REGISTERED", "APPENDING"}
            else None
        )
        claim = (
            case.family_id in {"D04", "D14"}
            or bool(case.fault.get("quietWindowProbe"))
            or bool(case.initial.get("setupClaim"))
        )
        claim_token = "LOCALTEST_SETUP" if claim else None
        claim_expires = "DATE_ADD(NOW(3), INTERVAL 10 MINUTE)" if claim else "NULL"
        if case.family_id == "D15":
            self._seed_study_uid_owner(case)
        remote_study_root = (
            materialized.endpoint_study_root
            if case.initial.get("seedLedgerInDiscovery")
            else materialized.remote_study_root.lstrip("/")
        )
        self.mysql360.execute(
            f"""INSERT INTO sync_job
                (hospital_code,remote_study_root,study_instance_uid,state,stable_since,
                 claim_token,claim_expires_at,message,verify_remark,
                 patient_id,patient_name,patient_sex,patient_age,study_date,study_time,
                 accession_number,study_description,study_id,first_seen_at,
                 last_state_changed_at,registered_at,created_at,updated_at)
                VALUES (%s,%s,%s,%s,{stable_since},%s,{claim_expires},%s,%s,
                        'LOCALTEST','LOCALTEST','O','030Y',NOW(3),'120000',
                        %s,'LOCALTEST STUDY',%s,NOW(3),NOW(3),{registered_at},NOW(3),NOW(3))""",
            (
                case.hospital_profile,
                remote_study_root,
                bound_study_uid,
                state,
                claim_token,
                case.initial.get("message"),
                case.initial.get("manualVerifyRemark"),
                f"LOCALTEST-{case.seed}-{case.case_id}",
                str(case.ordinal),
            ),
        )
        # execute() and query() may borrow different pooled connections, so a
        # connection-scoped LAST_INSERT_ID() is not a safe identity source.
        seeded_jobs = self._job_rows(case)
        if len(seeded_jobs) != 1:
            raise RuntimeError(
                f"seeded sync_job lookup returned {len(seeded_jobs)} rows for {case.case_id}"
            )
        job_id = int(seeded_jobs[0]["id"])

        mode = case.initial.get("preexistingMode")
        if mode in {"image360", "complete"}:
            self._insert_preexisting_image360(case, materialized)
            self._insert_ledger_series(job_id, case)
        if case.initial.get("stockAdoptVariant"):
            self._seed_stock_adopt_rows(case, materialized)
        if case.initial.get("oracleAnchorVariant"):
            self._seed_oracle_anchor(case, materialized, str(case.initial["oracleAnchorVariant"]))
        if case.initial.get("stockAdoptEmptyBatch"):
            self._seed_empty_batch_residual(case, materialized)
        if case.initial.get("stagedTerminalVariant"):
            self._seed_staged_terminal_fixture(case, materialized)
            self._seed_stock_adopt_partial_for_staged(case, materialized)
        if case.initial.get("registeringDefense"):
            self._seed_registering_defense_fixture(case, materialized)
        if mode == "complete":
            self._insert_preexisting_oracle(case, materialized)
        if case.family_id == "D10":
            self._seed_ledger_dirty(job_id, case)
        if case.family_id == "D11":
            self._seed_oracle_dirty(case, materialized)
        if case.family_id == "D07":
            if case.initial.get("ghostRowInPrefix"):
                self._seed_image360_ghost_in_prefix(case, materialized)
            else:
                self._seed_image360_conflict(case)
        if case.initial.get("seedLedgerInDiscovery"):
            self._seed_artifact_baseline(job_id, case, materialized)
        return job_id

    def _seed_study_uid_owner(self, case: CasePlan) -> None:
        """D15 先到目录：已 REGISTERED 且绑定同一 Study UID。

        registered_at 放到复核窗口外，避免这个只用于唯一键裁决的辅助行被
        VerificationScheduler 当成本例验证对象。
        """
        self.mysql360.execute(
            """INSERT INTO sync_job
               (hospital_code,remote_study_root,study_instance_uid,state,stable_since,
                first_seen_at,last_state_changed_at,registered_at,created_at,updated_at)
               VALUES (%s,%s,%s,'REGISTERED',DATE_ADD(NOW(3),INTERVAL -2 DAY),
                       DATE_ADD(NOW(3),INTERVAL -2 DAY),DATE_ADD(NOW(3),INTERVAL -2 DAY),
                       DATE_ADD(NOW(3),INTERVAL -2 DAY),NOW(3),NOW(3))""",
            (case.hospital_profile, self._study_uid_owner_root(case), case.study_uid),
        )

    @staticmethod
    def _arrival_rows(materialized: MaterializedCase) -> list[dict[str, Any]]:
        descriptor = materialized.case_root / "events" / "source-arrival" / "arrivals.json"
        if not descriptor.is_file():
            return []
        return json.loads(descriptor.read_text(encoding="utf-8"))

    def _seed_artifact_baseline(
        self, job_id: int, case: CasePlan, materialized: MaterializedCase,
    ) -> None:
        rows = []
        prefix = case.hospital_profile + "/"
        root = materialized.endpoint_study_root.rstrip("/") + "/"
        for item in self._arrival_rows(materialized):
            target = str(item["targetRelative"]).replace("\\", "/")
            if target.startswith(prefix):
                target = target[len(prefix):]
            if not target.startswith(root):
                raise RuntimeError(f"artifact baseline path escapes study root: {target}")
            relative = target[len(root):]
            payload = materialized.case_root / "events" / "source-arrival" / item["payloadRelative"]
            rows.append((job_id, relative, payload.stat().st_size))
        if not rows:
            raise RuntimeError("seedLedgerInDiscovery requires hidden source-arrival rows")
        self.mysql360.executemany(
            "INSERT INTO sync_artifact (job_id,remote_path,state,source_mtime,file_size,created_at,updated_at) "
            "VALUES (%s,%s,'PENDING',NOW(3),%s,NOW(3),NOW(3))",
            rows,
        )

    def insert_pending_artifact(
        self, case: CasePlan, materialized: MaterializedCase, target_relative: str,
    ) -> int:
        job_id = self.job_id(case)
        if job_id is None:
            return 0
        target = target_relative.replace("\\", "/").lstrip("/")
        root = materialized.remote_study_root.lstrip("/").rstrip("/") + "/"
        if not target.startswith(root):
            raise RuntimeError(f"pending artifact path escapes study root: {target}")
        relative = target[len(root):]
        source = materialized.ftp_root / target
        return self.mysql360.execute(
            "INSERT INTO sync_artifact (job_id,remote_path,state,source_mtime,file_size,created_at,updated_at) "
            "VALUES (%s,%s,'PENDING',NOW(3),%s,NOW(3),NOW(3))",
            (job_id, relative, source.stat().st_size),
        )

    def control_job_state(self, case: CasePlan) -> dict[str, Any]:
        """E10 对照检查（正常月目录 <caseId>-CTL）的台账行取证。"""
        rows = self.mysql360.query(
            "SELECT state, remote_study_root FROM sync_job "
            "WHERE hospital_code=%s AND remote_study_root LIKE %s ORDER BY id",
            (case.hospital_profile, f"%/{case.case_id}-CTL"),
        )
        return {
            "state": rows[0]["state"] if rows else None,
            "rowCount": len(rows),
            "remoteStudyRoot": rows[0]["remote_study_root"] if rows else None,
        }

    def seed_chunk_row(self, case: CasePlan, materialized: MaterializedCase) -> int:
        """v6.1 E 族：预插 sync_scan_chunk 块行，绕过块枚举 TTL 缓存。

        块枚举的中间层列表按目录名缓存（不含当年年份数字的历史路径
        LONG_TTL=4h，ChunkEnumerator.ttlFor）——测试树 <院>/cases/<caseId>
        的 cases 层永远命中 4h 缓存，新 case 目录的块无法被枚举发现，
        用例 181s 超时零入账（run 1788798633 E 族 52/54 FAIL 实证）。
        块表已有行的块直接以首扫优先级（last_success 为空）入队，不
        经过枚举缓存——与"清空块表=回到首扫"的隔离语义一致（§2.1）。
        """
        stripped = materialized.remote_study_root.lstrip("/")
        parts = stripped.split("/", 1)
        hospital_scoped = parts[0] == case.hospital_profile
        rel = stripped[len(case.hospital_profile) + 1:] if hospital_scoped else stripped
        segments = rel.split("/")
        # 块 = 发现根下第 chunk-depth(2) 层目录：cases/<caseId> 或 2026/<月>
        # 或 CC/<段>（xxx2 深树形/E12 的端点根子目录形态，CC 是物理首段）。
        chunk_path = "/".join(segments[:2])
        return self.mysql360.execute(
            "INSERT INTO sync_scan_chunk (hospital_code, chunk_path, chunk_depth, status) "
            "VALUES (%s, %s, 2, 'PENDING') "
            "ON DUPLICATE KEY UPDATE last_success_at = NULL, fail_count = 0",
            (case.hospital_profile, chunk_path),
        )

    def release_setup_claim(self, job_id: int) -> int:
        return self.mysql360.execute(
            "UPDATE sync_job SET claim_token=NULL,claim_expires_at=NULL WHERE id=%s AND claim_token='LOCALTEST_SETUP'",
            (job_id,),
        )

    def release_quiet_window_probe(self, job_id: int) -> int:
        return self.mysql360.execute(
            "UPDATE sync_job SET stable_since=NOW(3),claim_token=NULL,claim_expires_at=NULL "
            "WHERE id=%s AND state='PARSED' AND claim_token='LOCALTEST_SETUP'",
            (job_id,),
        )

    def current_state(self, case: CasePlan) -> str | None:
        rows = self._job_rows(case)
        return str(rows[0]["state"]) if len(rows) == 1 else None

    def current_job(self, case: CasePlan) -> dict[str, Any] | None:
        rows = self._job_rows(case)
        return rows[0] if len(rows) == 1 else None

    def current_quiet_window_observation(self, case: CasePlan) -> dict[str, Any] | None:
        infix, terminal = self._case_root_patterns(case)
        rows = self.mysql360.query(
            "SELECT j.*,(SELECT COUNT(*) FROM sync_event e WHERE e.job_id=j.id) AS event_count "
            "FROM sync_job j WHERE j.hospital_code=%s "
            "AND (j.remote_study_root LIKE %s OR j.remote_study_root LIKE %s) ORDER BY j.id",
            (case.hospital_profile, infix, terminal),
        )
        return rows[0] if len(rows) == 1 else None

    def reset_job_for_retry(self, case: CasePlan, target: str = "OBSERVING") -> int:
        if target not in KNOWN_JOB_STATES:
            raise ValueError(f"invalid reset target: {target}")
        job_id = self.job_id(case)
        if job_id is None:
            return 0
        return self.mysql360.execute(
            # 复位（A10 重抽 / B11 人工复活）后作业要重新走 OBSERVING→…→PARSED，
            # 到 PARSED 时注册只认锚点：同样预置过期锚点，避免复位轮被静默窗口饿死。
            "UPDATE sync_job SET state=%s,"
            "stable_since=DATE_ADD(NOW(3), INTERVAL -120 SECOND),"
            "claim_token=NULL,claim_expires_at=NULL,"
            "message=NULL,observe_count=0,ftp_failure_count=0,empty_observation_count=0,"
            "parse_failure_count=0,last_state_changed_at=NOW(3) WHERE id=%s",
            (target, job_id),
        )

    def mark_appending(self, case: CasePlan) -> int:
        job_id = self.job_id(case)
        if job_id is None:
            return 0
        return self.mysql360.execute(
            # APPENDING 正常链路经下载发布直 CAS 到 REGISTERING（不查窗口），但任何
            # 回落 PARSED 的恢复路径仍依赖锚点；统一"非 fresh 翻转 = 过期锚点"不变量。
            "UPDATE sync_job SET state='APPENDING',"
            "stable_since=DATE_ADD(NOW(3), INTERVAL -120 SECOND),claim_token=NULL,"
            "claim_expires_at=NULL,last_state_changed_at=NOW(3) WHERE id=%s AND state='REGISTERED'",
            (job_id,),
        )

    # ------------------------------------------------------------------
    # E 族发现层 / 切换水印辅助（医院级事实，按例 job_id 快照抓不到）
    # ------------------------------------------------------------------

    def hospital_events(self, hospital: str, event_type: str | None = None) -> list[dict[str, Any]]:
        """医院级 sync_event 行（job_id 为空的 scan.completed / watermark.advanced 等）。"""
        if event_type is None:
            return self.mysql360.query(
                "SELECT * FROM sync_event WHERE hospital_code=%s ORDER BY id",
                (hospital,),
            )
        return self.mysql360.query(
            "SELECT * FROM sync_event WHERE hospital_code=%s AND event_type=%s ORDER BY id",
            (hospital, event_type),
        )

    def scan_cursor(self, hospital: str) -> dict[str, Any] | None:
        rows = self.mysql360.query(
            "SELECT * FROM sync_scan_cursor WHERE hospital_code=%s", (hospital,)
        )
        return rows[0] if rows else None

    def set_scan_mode(self, hospital: str, mode: str) -> int:
        """运维口径：sync_scan_cursor 行里的 scan_mode 优先于配置（E02 断言此语义）。"""
        if mode not in {"FULL", "INCREMENTAL"}:
            raise ValueError(f"invalid scan mode: {mode}")
        return self.mysql360.execute(
            "UPDATE sync_scan_cursor SET scan_mode=%s,updated_at=NOW(3) WHERE hospital_code=%s",
            (mode, hospital),
        )

    def force_scan_cursor(
        self,
        hospital: str,
        mode: str,
        watermark_path: str,
        future_mtime_minutes: int = 30,
    ) -> None:
        """E08 精确造数：INCREMENTAL + 比新目录更大的 path/mtime 水位。"""
        if mode not in {"FULL", "INCREMENTAL"}:
            raise ValueError(f"invalid scan mode: {mode}")
        self.mysql360.execute(
            """INSERT INTO sync_scan_cursor
               (hospital_code,scan_mode,watermark_path,watermark_mtime,
                last_scan_at,last_success_at,created_at,updated_at)
               VALUES (%s,%s,%s,DATE_ADD(NOW(3),INTERVAL %s MINUTE),
                       NOW(3),NOW(3),NOW(3),NOW(3))
               ON DUPLICATE KEY UPDATE scan_mode=VALUES(scan_mode),
                   watermark_path=VALUES(watermark_path),
                   watermark_mtime=VALUES(watermark_mtime),updated_at=NOW(3)""",
            (hospital, mode, watermark_path, future_mtime_minutes),
        )

    def seed_scan_cursor(self, hospital: str, watermark_path: str | None = None) -> dict[str, Any]:
        """E07 单独运行（没有 E 族发现段先行）时的水位行兜底；已有行原样返回。"""
        existing = self.scan_cursor(hospital)
        if existing is not None:
            return existing
        self.mysql360.execute(
            "INSERT INTO sync_scan_cursor (hospital_code,scan_mode,watermark_path,watermark_mtime,"
            "last_scan_at,last_success_at,created_at,updated_at) "
            "VALUES (%s,'FULL',%s,DATE_ADD(NOW(3), INTERVAL -1 HOUR),NOW(3),NOW(3),NOW(3),NOW(3))",
            (hospital, watermark_path),
        )
        seeded = self.scan_cursor(hospital)
        if seeded is None:
            raise RuntimeError(f"failed to seed sync_scan_cursor for {hospital}")
        return seeded

    def hospital_job_states(self, hospital: str) -> list[dict[str, Any]]:
        return self.mysql360.query(
            "SELECT id,state,study_instance_uid,remote_study_root FROM sync_job "
            "WHERE hospital_code=%s ORDER BY id",
            (hospital,),
        )

    def job_event_count(self, case: CasePlan, event_type: str) -> int:
        rows = self._job_rows(case)
        ids = [int(row["id"]) for row in rows]
        if not ids:
            return 0
        marks = ",".join(["%s"] * len(ids))
        counted = self.mysql360.query(
            "SELECT COUNT(*) AS n FROM sync_event WHERE job_id IN (" + marks + ") AND event_type=%s",
            (*ids, event_type),
        )
        return int(counted[0]["n"]) if counted else 0

    def oracle_study_count(self, study_uid: str) -> int:
        rows = self.oracle.query(
            "SELECT COUNT(*) AS n FROM GENERALSTUDY WHERE STUDYINSTANCEUID=:study_uid",
            {"study_uid": study_uid},
        )
        return int(rows[0]["n"]) if rows else 0

    def seed_cutover_fixture(self, case: CasePlan, materialized: MaterializedCase) -> dict[str, Any]:
        """E07：为切换水印一次性工具铺一份只读截面台账。

        每院三行 sync_job（REGISTERED 带 registered_at / REGISTERING 绑定 UID /
        DISCOVERED 占下载在途），并给 REGISTERING 那行预写一条 Oracle
        GENERALSTUDY——oracleCommittedButRegistering 核对必须命中它（崩溃恢复候选）。
        扫描水位不铺行：E 段直扫已经给所有发现医院留下了真实 sync_scan_cursor。
        """
        hospital = case.hospital_profile
        root = materialized.endpoint_study_root
        registering_uid = case.study_uid + ".777"
        # uk_hospital_root 约束 (hospital_code, remote_study_root) 唯一，
        # 三行截面各占一个根（后缀仅存在于 E07 只读夹具，不参与 FTP 事实）。
        columns = (
            "hospital_code,remote_study_root,study_instance_uid,state,stable_since,"
            "claim_token,claim_expires_at,message,verify_remark,"
            "patient_id,patient_name,patient_sex,patient_age,study_date,study_time,"
            "accession_number,study_description,study_id,first_seen_at,"
            "last_state_changed_at,registered_at,created_at,updated_at"
        )
        values = ("(%s,%s,%s,%s,NULL,NULL,NULL,NULL,NULL,'LOCALTEST','LOCALTEST','O','030Y',"
                  "NOW(3),'120000',%s,'LOCALTEST STUDY',%s,NOW(3),NOW(3),{registered_at},NOW(3),NOW(3))")
        common_tail = (str(case.ordinal), str(case.ordinal))

        def insert_job(root_variant: str, study_uid: str | None, state: str, registered_at: str) -> None:
            self.mysql360.execute(
                f"INSERT INTO sync_job ({columns}) VALUES " + values.format(registered_at=registered_at),
                (hospital, root + root_variant, study_uid, state, *common_tail),
            )

        insert_job("", case.study_uid, "REGISTERED", "NOW(3)")
        insert_job(".LOCALTEST_REG", registering_uid, "REGISTERING", "NULL")
        insert_job(".LOCALTEST_DISC", None, "DISCOVERED", "NULL")
        # 只认本夹具的三个根：同院其他用例失败后被 park 的证据行
        # （如 xxx6 上 C04 的 CANCELLED 行）会让"全院恰好 3 行"的
        # 假设在整轮跑的中途破产（2026-09-01 smoke E07-0002 实跑证实）。
        fixture_roots = (root, root + ".LOCALTEST_REG", root + ".LOCALTEST_DISC")
        marks = ",".join(["%s"] * len(fixture_roots))
        fixture_jobs = self.mysql360.query(
            "SELECT id,state FROM sync_job WHERE hospital_code=%s "
            f"AND remote_study_root IN ({marks}) ORDER BY id",
            (hospital, *fixture_roots),
        )
        if len(fixture_jobs) != 3:
            raise RuntimeError(
                f"E07 fixture expects exactly 3 sync_job rows for {hospital}, got {len(fixture_jobs)}"
            )
        registering_job_id = next(
            int(row["id"]) for row in fixture_jobs if row["state"] == "REGISTERING"
        )

        def seed_oracle() -> None:
            study_id = int(self.oracle.query("SELECT GENERALSTUDY_SEQ.NEXTVAL AS id FROM DUAL")[0]["id"])
            self.oracle.execute(
                """INSERT INTO GENERALSTUDY
                   (COMMONSTUDYID,HOSPITALID,PATIENTID,PATIENTNAME,STUDYINSTANCEUID,STATUS)
                   VALUES (:id,:hospital,'LOCALTEST','LOCALTEST',:study_uid,1)""",
                {
                    "id": study_id,
                    "hospital": _hospital_id(hospital),
                    "study_uid": registering_uid,
                },
            )

        self._retry_transient(seed_oracle, f"seed cutover fixture {case.case_id} Oracle")
        return {
            "hospital": hospital,
            "registeringUid": registering_uid,
            "registeringJobId": registering_job_id,
            "maxJobId": max(int(row["id"]) for row in fixture_jobs),
            "jobIds": [int(row["id"]) for row in fixture_jobs],
        }

    def cleanup_cutover_fixture(self, case: CasePlan, fixture: dict[str, Any]) -> None:
        for job_id in fixture.get("jobIds", []):
            self.mysql360.execute("DELETE FROM sync_event WHERE job_id=%s", (job_id,))
            self.mysql360.execute("DELETE FROM sync_artifact WHERE job_id=%s", (job_id,))
            self.mysql360.execute("DELETE FROM sync_series WHERE job_id=%s", (job_id,))
            self.mysql360.execute("DELETE FROM sync_job WHERE id=%s", (job_id,))

        def oracle_cleanup() -> None:
            self.oracle.execute(
                "DELETE FROM GENERALSTUDY WHERE STUDYINSTANCEUID=:study_uid",
                {"study_uid": fixture.get("registeringUid")},
            )

        self._retry_transient(oracle_cleanup, f"cleanup cutover fixture {case.case_id} Oracle")

    def park_case_after_capture(self, case: CasePlan) -> int:
        """Stop a failed LOCALTEST job from being re-claimed by later cases.

        The authoritative pre-park snapshot is already written to the result
        directory. Rows remain available for inspection, but active leases are
        fenced by the CANCELLED state so one failed retryable case cannot consume
        workers for the rest of the run.
        """
        job_ids = [int(row["id"]) for row in self._job_rows(case)]
        changed = 0
        for job_id in job_ids:
            changed += self.mysql360.execute(
                "UPDATE sync_job SET state='CANCELLED',claim_token=NULL,claim_expires_at=NULL,"
                "last_state_changed_at=NOW(3) WHERE id=%s",
                (job_id,),
            )
        return changed

    def collect(self, case: CasePlan) -> DatabaseSnapshot:
        return self._retry_transient(lambda: self._collect_once(case), f"collect {case.case_id}")

    def _collect_once(self, case: CasePlan) -> DatabaseSnapshot:
        jobs = tuple(self._job_rows(case))
        job_ids = [int(row["id"]) for row in jobs]
        artifacts: tuple[dict[str, Any], ...] = ()
        ledger_series: tuple[dict[str, Any], ...] = ()
        events: tuple[dict[str, Any], ...] = ()
        if job_ids:
            marks = ",".join(["%s"] * len(job_ids))
            artifacts = tuple(self.mysql360.query(
                "SELECT * FROM sync_artifact WHERE job_id IN (" + marks + ") ORDER BY id", job_ids
            ))
            ledger_series = tuple(self.mysql360.query(
                "SELECT * FROM sync_series WHERE job_id IN (" + marks + ") ORDER BY id", job_ids
            ))
            events = tuple(self.mysql360.query(
                "SELECT * FROM sync_event WHERE job_id IN (" + marks + ") ORDER BY id", job_ids
            ))
        marks = ",".join(["%s"] * len(case.series_uids))
        oracle_marks = ",".join([f":u{i}" for i in range(len(case.series_uids))])
        oracle_params = {f"u{i}": uid for i, uid in enumerate(case.series_uids)}
        scan_chunks = tuple(self.mysql360.query(
            "SELECT chunk_path, chunk_depth, status, entry_count, fail_count, "
            "last_success_at FROM sync_scan_chunk WHERE hospital_code=%s ORDER BY chunk_path",
            (case.hospital_profile,),
        )) if case.initial.get("discoveryDriven") else ()
        return DatabaseSnapshot(
            job=jobs,
            artifacts=artifacts,
            ledger_series=ledger_series,
            events=events,
            image360=tuple(self.mysql360.query(
                "SELECT common_image_id,series_instance_uid,sop_instance_uid,document_path,"
                "document_name,storage_id,ftp_code,transport_status,parse_status,file_type,domain_id "
                "FROM image360 WHERE series_instance_uid IN (" + marks + ") "
                "OR document_path LIKE %s OR source_document_path LIKE %s "
                "ORDER BY series_instance_uid,document_name,common_image_id",
                (*case.series_uids, f"%/{case.case_id}/%", f"%/{case.case_id}/%"),
            )),
            oracle_study=tuple(self.oracle.query(
                "SELECT COMMONSTUDYID,STUDYINSTANCEUID,HOSPITALID,STATUS FROM GENERALSTUDY "
                "WHERE STUDYINSTANCEUID=:study_uid", {"study_uid": case.study_uid}
            )),
            oracle_series=tuple(self.oracle.query(
                "SELECT COMMONSERIESID,STUDYINSTANCEUID,SERIESINSTANCEUID,COMMONSTUDYID,STORAGEID,STATUS "
                "FROM GENERALSERIES WHERE SERIESINSTANCEUID IN (" + oracle_marks + ") ORDER BY SERIESINSTANCEUID",
                oracle_params,
            )),
            oracle_image=tuple(self.oracle.query(
                "SELECT SERIESINSTANCEUID,SOPINSTANCEUID,COMMONSERIESID,DOCUMENTPATH,DOCUMENTNAME,STORAGEID,STATUS "
                "FROM GENERALIMAGE WHERE SERIESINSTANCEUID IN (" + oracle_marks + ") "
                "ORDER BY SERIESINSTANCEUID,SOPINSTANCEUID",
                oracle_params,
            )),
            related_jobs=tuple(self._related_job_rows(case)),
            scan_chunks=scan_chunks,
        )

    def _dicom_rows(self, case: CasePlan, materialized: MaterializedCase) -> list[dict[str, Any]]:
        try:
            import pydicom
        except ImportError as exc:  # pragma: no cover
            raise RuntimeError("pydicom is required for integration execution") from exc
        rows: list[dict[str, Any]] = []
        for entry in materialized.expected_final_manifest:
            if entry.relative_path.lower().endswith(".jpg"):
                continue
            dataset = pydicom.dcmread(
                materialized.expected_final_root / entry.relative_path,
                stop_before_pixels=True,
                force=False,
            )
            rows.append({
                "series_uid": str(dataset.SeriesInstanceUID),
                "sop_uid": str(dataset.SOPInstanceUID),
                "instance_number": int(getattr(dataset, "InstanceNumber", 0) or 0),
                "document_path": Path(entry.relative_path).parent.as_posix(),
                "document_name": Path(entry.relative_path).name,
            })
        return rows

    def _insert_preexisting_image360(self, case: CasePlan, materialized: MaterializedCase) -> None:
        domain = _domain_for(case.hospital_profile)
        dicom = {row["document_name"]: row for row in self._dicom_rows(case, materialized)}
        # 产品身份比对（Image360Record.identityEquals）包含 source_document_path＝
        # "/"+端点相对路径；播种行缺该列（NULL）时，任何让作业重走发布 preflight
        # 的路径（A10 复位重抽、A11 扫尾转追加的完整下载链）都会被误判
        # "同键行归属不一致"而无限退避（2026-09-01 实跑 A11 证实）。
        source_by_name = {
            name: "/" + rel
            for name, rel in self._endpoint_relative_sources(case, materialized)
        }
        deferred_name = None
        if case.initial.get("pendingSweepRound"):
            descriptor = json.loads(
                (materialized.case_root / "events" / "append-arrival" / "arrival.json")
                .read_text(encoding="utf-8")
            )
            deferred_name = Path(descriptor["targetRelative"]).name
        rows = []
        for entry in materialized.expected_final_manifest:
            path = Path(entry.relative_path)
            if path.name == deferred_name:
                continue
            meta = dicom.get(path.name)
            rows.append((
                meta["series_uid"] if meta else case.series_uids[0],
                meta["sop_uid"] if meta else None,
                path.parent.as_posix(), path.name,
                source_by_name.get(path.name), 6, "LOCALFTP", 1, 1,
                "dcm" if meta else "jpg", domain,
            ))
        self.mysql360.executemany(
            """INSERT INTO image360
               (series_instance_uid,sop_instance_uid,document_path,document_name,
                source_document_path,storage_id,
                ftp_code,transport_status,parse_status,file_type,domain_id)
               VALUES (%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s)""",
            rows,
        )

    @staticmethod
    def _endpoint_relative_sources(
        case: CasePlan, materialized: MaterializedCase,
    ) -> list[tuple[str, str]]:
        """(文件名, 端点相对路径) 列表：主段端点根即 FTP 根；发现段端点根是
        ftp/<hospital>/，需剥掉源清单里的院码前缀，与产品 remoteRelativePath
        口径一致。"""
        hospital_prefix = case.hospital_profile + "/"
        items: list[tuple[str, str]] = []
        for entry in materialized.source_manifest:
            rel = str(entry.relative_path).replace("\\", "/").lstrip("/")
            if case.initial.get("discoveryDriven") and rel.startswith(hospital_prefix):
                rel = rel[len(hospital_prefix):]
            name = Path(rel).name
            items.append((name, rel))
            normalized = _normalized_file_name(name)
            if normalized != name:
                items.append((normalized, rel))
        return items

    def _insert_ledger_series(self, job_id: int, case: CasePlan) -> None:
        self.mysql360.executemany(
            """INSERT INTO sync_series
               (job_id,series_instance_uid,ftp_code,modality,series_number,created_at)
               VALUES (%s,%s,'LOCALFTP',%s,%s,NOW(3))""",
            [(job_id, uid, case.modality, str(index + 1)) for index, uid in enumerate(case.series_uids)],
        )

    def _seed_ledger_dirty(self, job_id: int, case: CasePlan) -> None:
        variant = str(case.initial["ledgerDirtyVariant"])
        if variant == "series-set-empty":
            self.mysql360.execute("DELETE FROM sync_series WHERE job_id=%s", (job_id,))
        elif variant == "series-uid-too-short":
            self.mysql360.execute(
                "UPDATE sync_series SET series_instance_uid=%s WHERE job_id=%s ORDER BY id LIMIT 1",
                ("1.2.3", job_id),
            )
        elif variant == "image-series-mismatch":
            self.mysql360.execute(
                "UPDATE image360 SET series_instance_uid=%s WHERE series_instance_uid=%s",
                (case.study_uid + ".999", case.series_uids[0]),
            )
        elif variant == "image-sop-empty":
            self.mysql360.execute(
                "UPDATE image360 SET sop_instance_uid='' WHERE series_instance_uid=%s LIMIT 1",
                (case.series_uids[0],),
            )
        elif variant == "image-path-conflict":
            self.mysql360.execute(
                "UPDATE image360 SET document_path='../LOCALTEST_ESCAPE' WHERE series_instance_uid=%s LIMIT 1",
                (case.series_uids[0],),
            )
        elif variant == "image-duplicate-sop":
            self.mysql360.execute(
                """INSERT INTO image360
                   (series_instance_uid,sop_instance_uid,document_path,document_name,storage_id,
                    ftp_code,transport_status,parse_status,file_type,domain_id)
                   SELECT series_instance_uid,sop_instance_uid,document_path,
                          CONCAT(document_name,'.DUP'),storage_id,ftp_code,transport_status,
                          parse_status,file_type,domain_id FROM image360
                    WHERE series_instance_uid=%s LIMIT 1""",
                (case.series_uids[0],),
            )
        else:
            raise ValueError(f"unsupported ledger dirty variant: {variant}")

    def _seed_image360_conflict(self, case: CasePlan) -> None:
        domain = _domain_for(case.hospital_profile)
        row = (
            case.series_uids[0], case.series_uids[0] + ".1", "LOCALTEST/conflict", "same.dcm",
            6, "LOCALFTP", 1, 1, "dcm", domain,
        )
        self.mysql360.executemany(
            """INSERT INTO image360
               (series_instance_uid,sop_instance_uid,document_path,document_name,storage_id,
                ftp_code,transport_status,parse_status,file_type,domain_id)
               VALUES (%s,%s,%s,%s,%s,%s,%s,%s,%s,%s)""",
            [row, row],
        )

    def _seed_stock_adopt_rows(self, case: CasePlan, materialized: MaterializedCase) -> None:
        """存量接管批造数（20260921 §1.1-1.5）：按形态在 image360 落旧链已有行。

        行的成品文件须真实落盘（documentPath/Name 经 finalRoot 重建可读）；
        解析类与 jpg 附件 parse_status=1，非 DICOM 现网文件 parse 留空。
        """
        variant = str(case.initial["stockAdoptVariant"])
        domain = _domain_for(case.hospital_profile)
        dicom = {row["document_name"]: row for row in self._dicom_rows(case, materialized)}
        source_by_name = {
            name: "/" + rel
            for name, rel in self._endpoint_relative_sources(case, materialized)
        }
        entries = list(materialized.expected_final_manifest)
        ftp_code = "LOCALFTP"
        skip_dicom = False
        drop_series_uid = False
        cross_endpoint = False
        failed_row = False
        only_subset = False
        foreign_study = False
        if variant == "adopt-whole":
            pass  # 整检查全文件有合格行 + 有 DICOM 行
        elif variant == "adopt-whole-no-dicom":
            skip_dicom = True  # 纯附件：无 DICOM 证据行
        elif variant == "adopt-partial":
            only_subset = True  # 部分文件有行
        elif variant == "adopt-fallback-missing-series":
            drop_series_uid = True
        elif variant == "adopt-fallback-gate":
            # 文件不可读：行照落但指向的成品文件不落盘（finalRoot 重建
            # 不可读 → 回原链 reason=gate）。造数通过不写 final 文件实现
            # ——final 文件由 materialize 的 finalFilesPresent 控制，此
            # 变体在 catalog 侧不置 finalFilesPresent，行照常落。
            pass
        elif variant == "adopt-multi-study-terminal":
            foreign_study = True
        elif variant == "adopt-cross-endpoint":
            cross_endpoint = True  # ftp_code 跨端点→不构成接管证据
        elif variant == "adopt-failed-row":
            failed_row = True  # transport=1 parse=-1 失败边界行不洗白
        rows = []
        selected = entries[: len(entries) // 2] if only_subset else entries
        for entry in selected:
            path = Path(entry.relative_path)
            meta = dicom.get(path.name)
            is_dicom = meta is not None and not skip_dicom
            # 复核回执差异3修正：jpg 行 parse_status=1（成功口径）、
            # file_type='jpg'（非 DICOM 命名附件）。此前 meta=None 的 jpg
            # 被 parse=None+file_type='bin'（值域错误导致接管不识别）。
            file_is_jpg = path.name.lower().endswith(".jpg")
            parse_status = 1 if (is_dicom or file_is_jpg) else (None if not meta else 1)
            if failed_row and is_dicom:
                # 失败边界行只占前半（后半保持合格行）：混合存在时
                # 失败行不构成完成证据、不洗白为整检查接管。
                if len([r for r in rows if r[8] == -1]) >= max(1, len(selected) // 2):
                    parse_status = 1
                else:
                    parse_status = -1
            series_uid = meta["series_uid"] if meta else case.series_uids[0]
            # 行UID权威批（20260922）：旧链行集 UID 用 933 形（文件用设备
            # 真值），此前"行集=解析输出"约束作废。新链形态（回归对照）
            # 跳过变换（行=解析值，uidFormMismatch=0）。
            if is_dicom and series_uid and not case.initial.get("stockAdoptNewChain"):
                series_uid = _to_933_form(series_uid)
            if drop_series_uid and is_dicom:
                series_uid = None
            if foreign_study and is_dicom and len(rows) > 0:
                series_uid = _to_933_form(f"{case.study_uid}.FOR.1")
            rows.append((
                series_uid,
                meta["sop_uid"] if meta else None,
                path.parent.as_posix(), path.name,
                source_by_name.get(path.name), 6,
                "OTHER_FTP" if cross_endpoint else ftp_code,
                1, parse_status,
                "dcm" if is_dicom else "jpg" if (meta or file_is_jpg) else "bin", domain,
            ))
        self.mysql360.executemany(
            """INSERT INTO image360
               (series_instance_uid,sop_instance_uid,document_path,document_name,
                source_document_path,storage_id,ftp_code,
                transport_status,parse_status,file_type,domain_id)
               VALUES (%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s)""",
            rows,
        )

    def _seed_staged_terminal_fixture(self, case: CasePlan, materialized: MaterializedCase) -> None:
        """STAGED 入口终局造数（20260921 §1.6）。

        台账 STAGED（发布窗内崩溃后同态重领）；FTP 源目录在（文件未消
        费）——重领时撞首绑冲突（外源 Study 文件）或确定性解析非法
        （空 SOP 文件）。
        """
        payload = str(case.initial.get("stagedConflictPayload"))
        # series_paths 形如 "/cases/<id>/study-x/series-y"（ftp 根全路径，主段
        # 布局首段是 cases 不是院码）。2026-09-28 修正：此前误剥首段把冲突文件
        # 写到扫描树外（ftp/A10-… 而非 ftp/cases/A10-…），app 永远看不到——
        # 该 bug 自 20260921 起被旧包"首注册租约惩罚"（1f914fe 已修）停靠
        # REGISTERING 的表象掩盖，修复揭穿后以 A10-0013/0014 FAIL 显形。
        target_dir = materialized.ftp_root / materialized.series_paths[0].lstrip("/")
        target_dir.mkdir(parents=True, exist_ok=True)
        if payload == "foreign-study":
            from .dicom_factory import write_dicom
            write_dicom(
                target_dir / "LOCALTEST_STAGED_FOREIGN.dcm",
                f"{case.study_uid}.STG", f"{case.study_uid}.STG.1",
                f"{case.study_uid}.STG.1.1", 1, case.modality, 233,
            )
        else:
            from .dicom_factory import write_dicom
            write_dicom(
                target_dir / "LOCALTEST_STAGED_BADSOP.dcm",
                case.study_uid, case.series_uids[0], "", 1, case.modality, 234,
            )

    def _seed_registering_defense_fixture(self, case: CasePlan, materialized: MaterializedCase) -> None:
        """REGISTERING 挂住防御造数（20260921 §1.7）。

        terminal 分支：sync_series 行集在但 sync_job 无 Study UID 绑定
        （行集已发布而主线未绑 → 防御终局）。waiting 分支：行集也空。
        """
        mode = case.initial.get("registeringDefense")
        if not case.initial.get("defenseNullStudyUid"):
            return
        job_rows = self._job_rows(case)
        if not job_rows:
            return
        job_id = int(job_rows[0]["id"])
        # 直插台账：UID 置空 + claim 非空（裁定口径）
        self.mysql360.execute(
            "UPDATE sync_job SET study_instance_uid=NULL, "
            "claim_token='LOCALTEST_DEFENSE', claim_expires_at=DATE_ADD(NOW(3), INTERVAL 30 MINUTE) "
            "WHERE id=%s",
            (job_id,),
        )
        if mode == "terminal":
            self.mysql360.executemany(
                """INSERT INTO sync_series
                   (job_id,series_instance_uid,ftp_code,modality,series_number,created_at)
                   VALUES (%s,%s,'LOCALFTP',%s,%s,NOW(3))""",
                [(job_id, uid, case.modality, str(index + 1))
                 for index, uid in enumerate(case.series_uids)],
            )


    def _seed_oracle_anchor(self, case: CasePlan, materialized: MaterializedCase, variant: str) -> None:
        """行UID权威批（20260922 §1.2）：Oracle 锚定前置预插。

        预插 GENERALSTUDY（936 形 Study UID）+ GENERALSERIES（933 形
        Series UID），按变体分岔：
        - equivalent：全部 Series 已有 → 零写入复用
        - partial：部分 Series 已有 → 补插在锚定 Study 名下
        - inequivalent：Study UID 尾段也不同 → 拒绝
        - missing-study：Series 在但 GENERALSTUDY 无行 → 拒绝
        """
        study_936 = _to_936_form(case.study_uid)
        if variant == "inequivalent":
            study_936 = _to_936_form(case.study_uid).rsplit(".", 1)[0] + ".9999"
        # 取得下一个 ID
        study_id = int(self.oracle.query("SELECT GENERALSTUDY_SEQ.NEXTVAL AS id FROM DUAL")[0]["id"])
        self.oracle.execute(
            """INSERT INTO GENERALSTUDY (COMMONSTUDYID, HOSPITALID, STUDYINSTANCEUID, STATUS)
               VALUES (:id, :hosp, :study_uid, 1)""",
            {"id": study_id, "hosp": _hospital_id(case.hospital_profile), "study_uid": study_936},
        )
        if variant != "missing-study":
            dicom_rows = self._dicom_rows(case, materialized)
            insert_count = len(dicom_rows) if variant in ("equivalent", "inequivalent") else max(1, len(dicom_rows) // 2)
            for i, meta in enumerate(dicom_rows[:insert_count]):
                series_933 = _to_933_form(meta["series_uid"])
                series_id = int(self.oracle.query("SELECT GENERALSERIES_SEQ.NEXTVAL AS id FROM DUAL")[0]["id"])
                self.oracle.execute(
                    """INSERT INTO GENERALSERIES
                       (COMMONSERIESID, COMMONSTUDYID, STUDYINSTANCEUID, SERIESINSTANCEUID, MODALITY)
                       VALUES (:sid, :stid, :stuid, :seuid, :mod)""",
                    {"sid": series_id, "stid": study_id, "stuid": study_936,
                     "seuid": series_933, "mod": case.modality},
                )

    def _seed_empty_batch_residual(self, case: CasePlan, materialized: MaterializedCase) -> None:
        """行UID权威批 §1.4 空批交接：余文件预插 sync_artifact state=FAILED。"""
        job_rows = self._job_rows(case)
        if not job_rows:
            return
        job_id = int(job_rows[0]["id"])
        entries = list(materialized.expected_final_manifest)
        half = max(1, len(entries) // 2)
        for entry in entries[half:]:
            path = Path(entry.relative_path)
            self.mysql360.execute(
                """INSERT INTO sync_artifact
                   (job_id, remote_path, state, error_class, created_at, updated_at)
                   VALUES (%s, %s, 'FAILED', 'LOCALTEST_EMPTY_BATCH', NOW(3), NOW(3))""",
                (job_id, path.as_posix()),
            )

    def _seed_stock_adopt_partial_for_staged(self, case: CasePlan, materialized: MaterializedCase) -> None:
        """§1.6 STAGED 混装：前半文件落证据行（接管收编），余文件无行。"""
        domain = _domain_for(case.hospital_profile)
        source_by_name = {
            name: "/" + rel
            for name, rel in self._endpoint_relative_sources(case, materialized)
        }
        dicom_by_name = {r["document_name"]: r for r in self._dicom_rows(case, materialized)}
        entries = list(materialized.expected_final_manifest)
        half = max(1, len(entries) // 2)
        rows = []
        for entry in entries[:half]:
            path = Path(entry.relative_path)
            meta = dicom_by_name.get(path.name)
            rows.append((
                meta["series_uid"] if meta else case.series_uids[0],
                meta["sop_uid"] if meta else None,
                path.parent.as_posix(), path.name,
                source_by_name.get(path.name), 6, "LOCALFTP",
                1, 1, "dcm" if meta else "jpg", domain,
            ))
        if rows:
            self.mysql360.executemany(
                """INSERT INTO image360
                   (series_instance_uid,sop_instance_uid,document_path,document_name,
                    source_document_path,storage_id,ftp_code,
                    transport_status,parse_status,file_type,domain_id)
                   VALUES (%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s)""",
                rows,
            )

    def _seed_image360_ghost_in_prefix(self, case: CasePlan, materialized: MaterializedCase) -> None:
        """灰度批 §1.1：检查根前缀内的额外成功行（医院删单文件遗留）。

        路径在检查根内、source_document_path 前缀对齐——修复后应放行；
        文件本体不在 FTP 源端（LOCALTEST_GHOST_OLD.dcm 从未投放）。
        """
        domain = _domain_for(case.hospital_profile)
        # document_path 用 final 口径、source_document_path 用端点相对口径
        # ——直接从清单推导（xxx2 等布局 final 路径与 remote 拼接不一致，
        # run 1789147442 实证同键行归属不一致误报）。
        ghost_name = "LOCALTEST_GHOST_OLD.dcm"
        final_path = next(
            entry.relative_path for entry in materialized.expected_final_manifest
            if entry.relative_path.endswith("/" + ghost_name)
        )
        source_rel = next(
            str(entry.relative_path).replace("\\", "/").lstrip("/")
            for entry in materialized.source_manifest
            if str(entry.relative_path).replace("\\", "/").endswith("/" + ghost_name)
        )
        hospital_prefix = case.hospital_profile + "/"
        if case.initial.get("discoveryDriven") and source_rel.startswith(hospital_prefix):
            source_rel = source_rel[len(hospital_prefix):]
        from pathlib import PurePosixPath
        ghost_final = PurePosixPath(final_path)
        # image360 口径：document_path=最终目录、document_name=文件名、
        # source_document_path="/"+端点相对全路径（对齐 A06 播种行）。
        self.mysql360.execute(
            """INSERT INTO image360
               (series_instance_uid,sop_instance_uid,document_path,document_name,
                source_document_path,storage_id,ftp_code,transport_status,parse_status,
                file_type,domain_id)
               VALUES (%s,%s,%s,%s,%s,%s,'LOCALFTP',1,1,'dcm',%s)""",
            (
                case.series_uids[0], f"{case.series_uids[0]}.LOCALTEST_GHOST",
                ghost_final.parent.as_posix(), ghost_final.name,
                "/" + source_rel, 6, domain,
            ),
        )

    def _insert_preexisting_oracle(self, case: CasePlan, materialized: MaterializedCase) -> None:
        study_id = int(self.oracle.query("SELECT GENERALSTUDY_SEQ.NEXTVAL AS id FROM DUAL")[0]["id"])
        self.oracle.execute(
            """INSERT INTO GENERALSTUDY
               (COMMONSTUDYID,HOSPITALID,PATIENTID,PATIENTNAME,STUDYINSTANCEUID,STATUS)
               VALUES (:id,:hospital,'LOCALTEST','LOCALTEST',:study_uid,1)""",
            {
                "id": study_id,
                "hospital": _hospital_id(case.hospital_profile),
                "study_uid": case.study_uid,
            },
        )
        series_ids: dict[str, int] = {}
        for index, uid in enumerate(case.series_uids):
            series_id = int(self.oracle.query("SELECT GENERALSERIES_SEQ.NEXTVAL AS id FROM DUAL")[0]["id"])
            series_ids[uid] = series_id
            self.oracle.execute(
                """INSERT INTO GENERALSERIES
                   (COMMONSERIESID,COMMONSTUDYID,STUDYINSTANCEUID,SERIESINSTANCEUID,
                    MODALITY,SERIESNUMBER,CALLINGAETITLE,STORAGEID,STATUS)
                   VALUES (:id,:study,:study_uid,:series_uid,:modality,:num,'LOCALTEST',6,1)""",
                {"id": series_id, "study": study_id, "study_uid": case.study_uid,
                 "series_uid": uid, "modality": case.modality, "num": str(index + 1)},
            )
        for row in self._dicom_rows(case, materialized):
            image_id = int(self.oracle.query("SELECT GENERALIMAGE_SEQ.NEXTVAL AS id FROM DUAL")[0]["id"])
            self.oracle.execute(
                """INSERT INTO GENERALIMAGE
                   (COMMONIMAGEID,COMMONSERIESID,SERIESINSTANCEUID,INSTANCENUMBER,SOPINSTANCEUID,
                    STORAGEID,DOCUMENTPATH,DOCUMENTNAME,MODALITY,STATUS)
                   VALUES (:id,:series_id,:series_uid,:num,:sop,6,:path,:name,:modality,1)""",
                {"id": image_id, "series_id": series_ids[row["series_uid"]],
                 "series_uid": row["series_uid"], "num": row["instance_number"],
                 "sop": row["sop_uid"], "path": row["document_path"],
                 "name": row["document_name"], "modality": case.modality},
            )

    def _seed_oracle_dirty(self, case: CasePlan, materialized: MaterializedCase) -> None:
        self._insert_preexisting_oracle(case, materialized)
        variant = str(case.initial["oracleDirtyVariant"])
        if variant == "series-duplicate":
            # 2026-09-24：原 study-duplicate（同 STUDYINSTANCEUID 第二行）在测试库
            # 补齐生产在位的唯一索引（UK …_STUDY(STUDYINSTANCEUID)）后不可播种
            # ——该形态生产本就不可达（建索引即无重复）。重塑为同
            # SERIESINSTANCEUID 第二行：SERIES 生产无唯一索引（注册吞吐批设计
            # 口径），"GENERALSERIES 同UID多行"分支可达且此前无变体覆盖；
            # 断言口径（QUARANTINED + quarantined 事件恰一次）不变。
            self.oracle.execute(
                """INSERT INTO GENERALSERIES
                   (COMMONSERIESID,COMMONSTUDYID,STUDYINSTANCEUID,SERIESINSTANCEUID,
                    MODALITY,SERIESNUMBER,CALLINGAETITLE,STORAGEID,STATUS)
                   SELECT GENERALSERIES_SEQ.NEXTVAL, COMMONSTUDYID, STUDYINSTANCEUID,
                          SERIESINSTANCEUID, MODALITY, 'DUP', 'LOCALTEST', 6, 1
                   FROM GENERALSERIES
                   WHERE SERIESINSTANCEUID = :series_uid AND ROWNUM = 1""",
                {"series_uid": case.series_uids[0]},
            )
        elif variant == "study-ownership-conflict":
            self.oracle.execute(
                "UPDATE GENERALSTUDY SET HOSPITALID=999999 WHERE STUDYINSTANCEUID=:study_uid",
                {"study_uid": case.study_uid},
            )
        elif variant == "series-parent-conflict":
            self.oracle.execute(
                "UPDATE GENERALSERIES SET COMMONSTUDYID=999999999 WHERE SERIESINSTANCEUID=:series_uid",
                {"series_uid": case.series_uids[0]},
            )
        elif variant == "image-path-conflict":
            self.oracle.execute(
                "UPDATE GENERALIMAGE SET DOCUMENTPATH='../LOCALTEST_CONFLICT' WHERE SERIESINSTANCEUID=:series_uid",
                {"series_uid": case.series_uids[0]},
            )
        else:
            raise ValueError(f"unsupported Oracle dirty variant: {variant}")




def _to_933_form(uid: str) -> str:
    """行UID权威批：Series UID 点分第 3 段换字面量 933（DWD 归属空间）。"""
    parts = uid.split(".")
    if len(parts) >= 3:
        parts[2] = "933"
    return ".".join(parts)


def _to_936_form(uid: str) -> str:
    """行UID权威批：Study UID 点分第 3 段换字面量 936。"""
    parts = uid.split(".")
    if len(parts) >= 3:
        parts[2] = "936"
    return ".".join(parts)

def _hospital_id(hospital: str) -> int:
    return {
        "xxx3": 1, "xxx1": 2, "xxx2": 3, "xxx4": 4, "xxx5": 5,
        "xxx6": 6, "xxx7": 7, "xxx8": 8, "xxx9": 9, "xxx10": 10,
    }[hospital]


def _domain_for(hospital: str) -> str:
    return {
        "xxx1": "1.3.6.1.4.1.10000.001.001.1.1",
        "xxx2": "1.3.6.1.4.1.10000.001.001.1.2",
        "xxx3": "1.3.6.1.4.1.10000.001.001.1.3",
        "xxx4": "1.3.6.1.4.1.10000.001.001.1.4",
        "xxx5": "1.3.6.1.4.1.10000.001.001.1.5",
        "xxx6": "1.3.6.1.4.1.10000.001.001.1.6",
        "xxx7": "1.3.6.1.4.1.10000.001.001.1.7",
        "xxx8": "1.3.6.1.4.1.10000.001.001.1.8",
        "xxx9": "1.3.6.1.4.1.10000.001.001.1.9",
        "xxx10": "1.3.6.1.4.1.10000.001.001.1.10",
    }[hospital]
