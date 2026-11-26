from __future__ import annotations

import json
import hashlib
import os
import shutil
import subprocess
import threading
import time
from dataclasses import replace
from pathlib import Path, PurePosixPath

from .artifact_contract import inspect_artifact_contract, resolve_jar_path, resolve_profile_path
from .assertions import evaluate_case, evaluate_discovery_extras
from .catalog import (
    DISCOVERY_FAMILIES,
    HOSPITALS,
    WATERMARK_FAMILY,
    generate_catalog,
    select_catalog,
)
from .config import LocalConfig, validate_discovery_profile
from .contract import contract_fingerprints
from .database import DatabaseHarness, MySqlGateway, OracleGateway, _domain_for
from .engine import ApplicationSpec, ProcessSupervisor
from .faults import HookRunner
from .logscan import JarLogObserver
from .manifest import FileEntry, build_manifest_roots, read_manifest, write_manifest
from .materialize import (
    MaterializedCase,
    attach_stale_staging_trace,
    case_source_scopes,
    discard_source_material,
    materialize_case,
)
from .models import CasePlan, CaseResult
from .results import write_results, write_summary
from .safety import assert_under_test_root, require_localtest_ack


HOOK_FAULTS = {
    "B01": ("stopFtp", "startFtp"),
    "B06": ("stopMysql360", "startMysql360"),
    "B07": ("stopOracle", "startOracle"),
    "B10": ("makeFinalReadOnly", "makeFinalWritable"),
    "D02": ("createToctouTarget", None),
    "D08": ("blockExternal", "releaseExternal"),
    "D09": ("makeFinalUnavailable", "makeFinalAvailable"),
}

DB_START_HOOKS = {"startMysql360", "startOracle"}

# 提前收车的失败终态：非复活族用例命中即停，不必陪跑整个 deadline。
FAIL_FAST_TERMINAL_STATES = frozenset(
    {"FTP_BLOCKED", "EMPTY_SOURCE", "UNPARSEABLE", "QUARANTINED", "CANCELLED"}
)
# 复活链族：终态只是中途站（B11 人工复活 / E03 发现层自动复活），
# 真正的结局是复活后的期望终态。
# E13 复活例：EMPTY_SOURCE 是中途站（worker 观察终局后重传回观察链），
# 采样踩中瞬时终态不得提前收车（第 1 轮 90301 全量实证：轮询相位踩中
# ~2s 停留的 EMPTY_SOURCE 即收卷，复活链被掐断——定向轮赢在相位运气）。
REVIVE_MIDWAY_FAMILIES = frozenset({"B11", "E03", "E13", "A10"})


def append_download_claims(events, job_id: int | None, start: float, end: float) -> list[float]:
    """Registration claims and other jobs are not download retries."""
    if job_id is None:
        return []
    claims = []
    for row in events:
        if (int(row.get("job_id") or 0) != job_id
                or row.get("event_type") != "job.claimed"
                or not str(row.get("detail") or "").startswith("download:")):
            continue
        created = row.get("created_at")
        if created is not None and hasattr(created, "timestamp"):
            epoch = float(created.timestamp())
            if start <= epoch <= end:
                claims.append(epoch)
    return sorted(claims)


def should_stop_on_terminal(state: str | None, expected: str, family_id: str) -> bool:
    """主等待循环是否按失败终态提前收车。

    复活链永不提前收车：2026-09-01 E03 实跑教训，旧实现"复活证据落盘后
    即可收车"，载荷投递后 0.25s 就采样收车——产品物理上不可能在窗口内
    完成扫描→复活 CAS→下载→注册，FAIL 判定不成立。复活链只能等期望
    终态或 deadline 兜底。
    """
    if state == expected:
        return False
    if family_id in REVIVE_MIDWAY_FAMILIES:
        return False
    return state in FAIL_FAST_TERMINAL_STATES


class IntegrationCoordinator:
    def __init__(self, config: LocalConfig):
        self.config = config
        self.db = DatabaseHarness(
            MySqlGateway(config.mysql360),
            OracleGateway(config.oracle),
        )
        self._visibility_keys: dict[str, str | None] = {}

    def preflight(self) -> None:
        require_localtest_ack()
        self.config.validate()
        self.db.ping()

    def run(
        self,
        suite: str,
        seed: int,
        jar_path: Path | None = None,
        max_cases: int | None = None,
        file_limit: int | None = None,
        families: tuple[str, ...] = (),
        case_ids: tuple[str, ...] = (),
        preset: str | None = None,
        profile_path: Path | None = None,
    ) -> Path:
        selection = select_catalog(
            generate_catalog(seed, suite), suite, families=families, case_ids=case_ids, preset=preset,
        )
        catalog = list(selection.cases)
        if max_cases is not None:
            if max_cases <= 0:
                raise ValueError("--max-cases must be positive")
            catalog = catalog[:max_cases]
        if not catalog:
            raise ValueError("case selection became empty after --max-cases")
        self.preflight()
        authoritative = (
            suite == "full"
            and max_cases is None
            and file_limit is None
            and profile_path is None
            and not selection.applied
        )
        run_id = f"application-{suite}-{seed}-{int(time.time())}"
        work_root = assert_under_test_root(self.config.test_root / run_id, self.config.test_root)
        result_root = self.config.results_root / run_id
        work_root.mkdir(parents=True, exist_ok=True)
        result_root.mkdir(parents=True, exist_ok=True)
        # 自动清理改为异步后台线程（同步删 400GB 旧文件会卡死启动）
        cleanup_thread = threading.Thread(
            target=self._cleanup_old_runs, args=(work_root, result_root), daemon=True,
        )
        cleanup_thread.start()
        variables = {
            "workRoot": str(work_root),
            "ftpRoot": str(work_root / "ftp"),
            "finalRoot": str(work_root / "final"),
            "runId": run_id,
            "testSetRoot": str(Path(__file__).resolve().parents[1]),
            "ftpFaultControl": str(work_root / "ftp-fault-control.json"),
        }
        spec = self.config.application
        if jar_path is not None:
            spec = spec.with_jar(jar_path)
        if profile_path is not None:
            spec = spec.with_profile(profile_path)
        spec = self._boot_env_compat(spec.render(variables))
        artifact = self._artifact_evidence(spec)
        if not artifact["exists"]:
            raise FileNotFoundError(f"application JAR does not exist: {artifact['path']}")
        artifact_contract = inspect_artifact_contract(resolve_jar_path(spec), resolve_profile_path(spec))
        artifact["contract"] = artifact_contract.to_dict()
        supervisor = ProcessSupervisor(spec, result_root / "process")
        hooks = HookRunner(self.config.hooks, self.config.path.parent, result_root / "fault-events.jsonl")
        results: list[CaseResult] = []
        manifest = {
            "runId": run_id,
            "application": spec.name,
            "suite": suite,
            "seed": seed,
            "caseCount": len(catalog),
            "authoritative": authoritative,
            "maxCases": max_cases,
            "fileLimit": file_limit,
            "profileOverride": str(profile_path.resolve()) if profile_path else None,
            **selection.manifest_fields(),
            "startedAt": time.time(),
            "artifact": artifact,
        }
        discovery_cases = [case for case in catalog if case.family_id in DISCOVERY_FAMILIES]
        watermark_cases = [case for case in catalog if case.family_id == WATERMARK_FAMILY]
        main_cases = [
            case for case in catalog
            if case.family_id not in DISCOVERY_FAMILIES and case.family_id != WATERMARK_FAMILY
        ]
        discovery_profile: Path | None = None
        if discovery_cases:
            if profile_path is not None:
                raise ValueError(
                    "--profile 覆盖不能与 E 族发现段同用：发现段依赖 discovery-local.yml "
                    "的按院 FTP 端点与 study-dir-depth 布局"
                )
            discovery_profile = resolve_profile_path(spec).parent / "discovery-local.yml"
            # 形状校验（端点按院隔离/study-dir-depth=3/复核调度/排空标记）在启动前完成。
            validate_discovery_profile(discovery_profile)
            manifest["discoveryProfile"] = str(discovery_profile.resolve())
        manifest["segments"] = {
            "main": len(main_cases),
            "discovery": len(discovery_cases),
            "watermark": len(watermark_cases),
        }
        (result_root / "run-manifest.json").write_text(json.dumps(manifest, ensure_ascii=False, indent=2), encoding="utf-8")
        artifact_contract.require_valid()
        print(
            f"[run] {run_id} suite={suite} seed={seed} cases={len(catalog)} results={result_root}",
            flush=True,
        )
        try:
            purge_failures = self._purge_residue()
            if purge_failures:
                print(f"[run] 跑前全库清理存在失败项（per-case setup 会再清本例行兜底）：{purge_failures[:3]}", flush=True)
            if hooks.supports("startFtp"):
                hooks.run("startFtp", variables=variables)
            supervisor.start()
            concurrent_cases = [case for case in main_cases if case.family_id == "A08"]
            for case in (case for case in main_cases if case.family_id != "A08"):
                case_result = self._run_case(case, work_root, result_root, supervisor, hooks, variables, file_limit)
                results.append(case_result)
                self._report_progress(len(results), len(catalog), case_result)
            for offset in range(0, len(concurrent_cases), 10):
                group_results = self._run_concurrent_group(
                    concurrent_cases[offset:offset + 10],
                    work_root,
                    result_root,
                    supervisor,
                    file_limit,
                )
                results.extend(group_results)
                for case_result in group_results:
                    self._report_progress(len(results), len(catalog), case_result)
            supervisor.terminate()
            if discovery_cases:
                supervisor = self._run_discovery_segment(
                    discovery_cases, work_root, result_root, spec, discovery_profile,
                    hooks, variables, results, len(catalog),
                )
            for case in watermark_cases:
                case_result = self._run_watermark_case(case, work_root, result_root, spec)
                results.append(case_result)
                self._report_progress(len(results), len(catalog), case_result)
        finally:
            supervisor.terminate()
            # makeFinalWritable needs case-specific roots/state and is already
            # paired with B10 recovery. Calling it with run-level variables
            # leaves {caseFinalRoots}/{caseId} unsubstituted and only adds a
            # misleading cleanup failure.
            for hook_name in ("startMysql360", "startOracle", "ftpPermanentOff", "releaseExternal", "makeFinalAvailable"):
                if hooks.supports(hook_name):
                    try:
                        hooks.run(hook_name, variables=variables)
                    except Exception:
                        pass
            if hooks.supports("stopFtp"):
                try:
                    hooks.run("stopFtp", variables=variables)
                except Exception:
                    pass
            self._wait_for_databases()
        scheduler_findings = self._review_scheduler_rechecks(result_root, results)
        if scheduler_findings:
            manifest["schedulerRecheckFindings"] = scheduler_findings
            print(f"[run] 调度复核异常事件 {len(scheduler_findings)} 条（详见 run-manifest.json）", flush=True)
        in_memory_leak = self._redact_case_results(results)
        if in_memory_leak:
            self._mark_secret_leak(results)
        manifest["redactedSecretLeakFiles"] = ["in-memory-case-result"] if in_memory_leak else []
        write_results(results, result_root / "case-results.jsonl")
        write_summary(results, result_root / "summary.md", spec.name, seed, suite, authoritative)
        manifest["endedAt"] = time.time()
        manifest["resultCount"] = len(results)
        (result_root / "run-manifest.json").write_text(json.dumps(manifest, ensure_ascii=False, indent=2), encoding="utf-8")
        disk_leaks = self._redact_result_secrets(result_root)
        if disk_leaks:
            self._mark_secret_leak(results)
            manifest["redactedSecretLeakFiles"] = sorted(set(manifest["redactedSecretLeakFiles"]) | set(disk_leaks))
            self._redact_case_results(results)
            write_results(results, result_root / "case-results.jsonl")
            write_summary(results, result_root / "summary.md", spec.name, seed, suite, authoritative)
            (result_root / "run-manifest.json").write_text(json.dumps(manifest, ensure_ascii=False, indent=2), encoding="utf-8")
            self._redact_result_secrets(result_root)
        verdict_counts: dict[str, int] = {}
        for case_result in results:
            verdict_counts[case_result.verdict] = verdict_counts.get(case_result.verdict, 0) + 1
        print(
            "[done] " + " ".join(f"{key}={value}" for key, value in sorted(verdict_counts.items()))
            + f" duration={manifest['endedAt'] - manifest['startedAt']:.1f}s",
            flush=True,
        )
        print(f"[done] results={result_root} summary={result_root / 'summary.md'}", flush=True)
        return result_root

    @staticmethod
    def _cleanup_old_runs(current_work: Path, current_results: Path, keep_work: int = 2, keep_results: int = 5) -> None:
        """自动清理历史 run 目录（work 保留最近 2 轮，results 保留最近 5 轮）。

        work/ 是最大磁盘占用方（每轮 FTP+final+expected 三份文件树，
        积压可达数百 GB）；results/ 是断言证据（较小但也会积压）。
        当前正在运行的目录不会被删。
        """
        import shutil as _shutil

        def prune(parent: Path, pattern: str, keep: int, current: Path) -> None:
            if not parent.is_dir():
                return
            entries = sorted(
                [d for d in parent.iterdir() if d.is_dir() and d.name.startswith(pattern)],
                key=lambda d: d.name,
            )
            # 排除当前 run（按名称排序在最后面）
            old_dirs = [d for d in entries if d.resolve() != current.resolve()]
            # 只保留最近 keep 个旧的
            to_delete = old_dirs[:-keep] if keep > 0 else old_dirs
            for d in to_delete:
                try:
                    _shutil.rmtree(d)
                    print(f"[cleanup] 已删除旧目录: {d.name}")
                except OSError as exc:
                    print(f"[cleanup] 跳过 {d.name}: {exc}")

        prune(current_work.parent, "application-", keep_work, current_work)
        prune(current_results.parent, "application-", keep_results, current_results)

    @staticmethod
    def _report_progress(completed: int, total: int, case_result: CaseResult) -> None:
        print(
            f"[{completed}/{total}] {case_result.case_id} {case_result.verdict} "
            f"{case_result.duration_seconds:.1f}s",
            flush=True,
        )

    # ------------------------------------------------------------------
    # 分段执行：主段（A-D + C07）→ 发现段（E01-E06/E08-E09，专用 profile）→
    # 切换水印一次性段（E07，默认 profile + 命令行开关）
    # ------------------------------------------------------------------

    def _run_discovery_segment(
        self,
        cases: list[CasePlan],
        work_root: Path,
        result_root: Path,
        spec: ApplicationSpec,
        discovery_profile: Path | None,
        hooks: HookRunner,
        variables: dict[str, str],
        results: list[CaseResult],
        total_cases: int,
    ) -> ProcessSupervisor:
        """E 族专用段：换 discovery-local.yml 重启 JAR，覆盖 FTP 直扫与水位语义。

        主段残留的 ftp/cases/* 位于端点根之外（发现段端点根=ftp/<院码>），
        两段源面天然隔离；xxx2 不在 E 族轮换（image1/image2 前缀与按院
        study-dir-depth=3 模型冲突），但端点目录仍预建满 10 院。
        """
        discovery_spec = self._boot_env_compat(spec.with_profile(discovery_profile))
        supervisor = ProcessSupervisor(discovery_spec, result_root / "process-discovery")
        self._prepare_discovery_endpoints(work_root)
        supervisor.start()
        try:
            empty_discovery = self._capture_empty_discovery_evidence()
            (result_root / "discovery-segment.json").write_text(
                json.dumps({
                    "profile": str(discovery_profile.resolve()),
                    "caseCount": len(cases),
                    "emptyDiscoveryHospitals": sorted(empty_discovery),
                }, ensure_ascii=False, indent=2),
                encoding="utf-8",
            )
            if not empty_discovery:
                print(
                    "[run][warn] E 段启动期未捕获到 scan.empty-discovery 事件"
                    "（空发现根证据缺失，详见 discovery-segment.json）",
                    flush=True,
                )
            for case in cases:
                case_result = self._run_case(case, work_root, result_root, supervisor, hooks, variables, None)
                results.append(case_result)
                self._report_progress(len(results), total_cases, case_result)
        finally:
            supervisor.terminate()
        return supervisor

    @staticmethod
    def _prepare_discovery_endpoints(work_root: Path) -> None:
        """预建院端点根目录：空目录让首轮扫描发出 scan.empty-discovery，
        也避免端点根不存在被当成 FTP 故障。"""
        ftp_root = work_root / "ftp"
        for code in HOSPITALS:
            (ftp_root / code).mkdir(parents=True, exist_ok=True)

    def _capture_empty_discovery_evidence(self, timeout: float = 40.0) -> dict[str, int]:
        """段级证据：所有院端点仍为空时的 scan.empty-discovery 事件。

        这是该事件唯一可确定的观察点——一旦任何 E 用例投递文件，按例断言
        再也区分不出"整根为空"。最多等满 10 院，超时保底返回已捕获的。
        """
        evidence: dict[str, int] = {}
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline and len(evidence) < len(HOSPITALS):
            for code in HOSPITALS:
                if code in evidence:
                    continue
                rows = self.db.hospital_events(code, "scan.empty-discovery")
                if rows:
                    evidence[code] = len(rows)
            if len(evidence) < len(HOSPITALS):
                time.sleep(1.0)
        return evidence

    def _run_watermark_case(
        self,
        case: CasePlan,
        work_root: Path,
        result_root: Path,
        spec: ApplicationSpec,
    ) -> CaseResult:
        """E07：切换水印一次性只读工具（代码设计 10.4）两种结局。

        E07-0001 正常生成：附件字段/SHA-256/在途核对命中/零业务写入；
        E07-0002 旧注册集合 ∩ 新注册覆盖重叠：拒绝生成、退出码 1、无部分附件。
        一次性进程不走 ProcessSupervisor（启动即退出会被当成崩溃）。
        """
        started = time.monotonic()
        case_result_dir = result_root / "cases" / case.case_id
        case_result_dir.mkdir(parents=True, exist_ok=True)
        negative = bool(case.initial.get("cutoverNegative"))
        fixture: dict = {}
        materialized = None
        try:
            materialized = materialize_case(case, work_root, None)
            self.db.cleanup_case(case)
            hospital = case.hospital_profile
            fixture = self.db.seed_cutover_fixture(case, materialized)
            cursor_before = self.db.seed_scan_cursor(hospital, materialized.endpoint_study_root)
            jobs_before = self.db.hospital_job_states(hospital)
            registering_studies_before = self.db.oracle_study_count(fixture["registeringUid"])
            events_before = self.db.hospital_events(hospital)

            out_dir = result_root / "cutover" / case.case_id
            if out_dir.exists():
                shutil.rmtree(out_dir)
            out_dir.mkdir(parents=True, exist_ok=True)
            arguments = [
                "--sync.cutover.watermark.enabled=true",
                f"--sync.cutover.watermark.output-dir={out_dir}",
                f"--sync.cutover.watermark.hospitals={hospital}",
                "--sync.roles.download.enabled=false",
                "--sync.roles.registration.enabled=false",
            ]
            if negative:
                arguments.append(
                    f"--sync.cutover.watermark.legacy-registration-hospitals={hospital}"
                )
            environment = os.environ.copy()
            environment.update(spec.env)
            completed = subprocess.run(
                list(spec.command) + arguments,
                cwd=spec.cwd,
                env=environment,
                capture_output=True,
                timeout=240,
            )
            (case_result_dir / "cutover-stdout.log").write_bytes(completed.stdout)
            (case_result_dir / "cutover-stderr.log").write_bytes(completed.stderr)
            (case_result_dir / "cutover-invocation.json").write_text(
                json.dumps({
                    "arguments": arguments,
                    "returncode": completed.returncode,
                    "outputDir": str(out_dir),
                    "negative": negative,
                }, ensure_ascii=False, indent=2),
                encoding="utf-8",
            )

            failures: list[str] = []
            evidence: dict = {
                "negative": negative,
                "returncode": completed.returncode,
                "outputDir": str(out_dir),
            }
            if negative:
                if completed.returncode != 1:
                    failures.append(
                        f"旧注册重叠必须拒绝生成并退出码 1，实际 {completed.returncode}"
                    )
                artifacts = sorted(path.name for path in out_dir.iterdir())
                evidence["artifacts"] = artifacts
                if artifacts:
                    failures.append(f"拒绝生成时不得留下部分附件: {artifacts}")
            else:
                if completed.returncode != 0:
                    failures.append(f"水印工具异常退出: code={completed.returncode}")
                json_name = f"{hospital}-cutover-watermark.json"
                json_path = out_dir / json_name
                sha_path = out_dir / (json_name + ".sha256")
                artifacts = sorted(path.name for path in out_dir.iterdir())
                evidence["artifacts"] = artifacts
                if artifacts != sorted([json_name, json_name + ".sha256"]):
                    failures.append(f"附件集合不符合契约: {artifacts}")
                else:
                    payload = json_path.read_bytes()
                    digest = hashlib.sha256(payload).hexdigest()
                    sha_text = sha_path.read_text(encoding="utf-8")
                    if sha_text != f"{digest}  {json_name}\n":
                        failures.append("sha256 附件格式或内容与 JSON 字节不匹配")
                    try:
                        watermark = json.loads(payload.decode("utf-8"))
                    except Exception as exc:
                        failures.append(f"水印 JSON 解析失败: {exc}")
                        watermark = {}
                    evidence["watermark"] = watermark
                    if str(watermark.get("artifactVersion")) != "2":
                        failures.append("artifactVersion 必须为 2（v6 台账口径）")
                    if watermark.get("hospitalCode") != hospital:
                        failures.append("水印 hospitalCode 与用例医院不符")
                    if watermark.get("domainId") != _domain_for(hospital):
                        failures.append("水印 domainId 与医院契约不符")
                    if not watermark.get("generatedAt") or not watermark.get("configurationSha256"):
                        failures.append("水印缺少 generatedAt/configurationSha256")
                    if watermark.get("maxJobId") != fixture["maxJobId"]:
                        failures.append(
                            f"maxJobId 锚点不符: expected={fixture['maxJobId']}, "
                            f"actual={watermark.get('maxJobId')}"
                        )
                    if not watermark.get("maxRegisteredAt"):
                        failures.append("REGISTERED 行在册但 maxRegisteredAt 为空")
                    if watermark.get("watermarkPath") != cursor_before.get("watermark_path"):
                        failures.append(
                            "watermarkPath 与 sync_scan_cursor 水位不符: "
                            f"expected={cursor_before.get('watermark_path')!r}, "
                            f"actual={watermark.get('watermarkPath')!r}"
                        )
                    mtime = cursor_before.get("watermark_mtime")
                    expected_mtime = (
                        mtime.strftime("%Y-%m-%dT%H:%M:%S")
                        if hasattr(mtime, "strftime") and mtime is not None else None
                    )
                    if watermark.get("watermarkMtime") != expected_mtime:
                        failures.append(
                            "watermarkMtime 与 sync_scan_cursor 不符: "
                            f"expected={expected_mtime!r}, actual={watermark.get('watermarkMtime')!r}"
                        )
                    counts = watermark.get("stateCountsAndOldestTimes") or {}
                    for state in ("REGISTERED", "REGISTERING", "DISCOVERED"):
                        if int((counts.get(state) or {}).get("count", 0)) != 1:
                            failures.append(f"状态截面 {state} 计数应为 1: {counts.get(state)}")
                    if int((watermark.get("registrationInFlight") or {}).get("count", 0)) < 1:
                        failures.append("registrationInFlight 未包含 REGISTERING 在途行")
                    reconciliation = watermark.get("oracleCommittedButRegistering") or {}
                    if int(reconciliation.get("committedButRegistering", 0)) < 1:
                        failures.append("在途核对未命中 Oracle 已提交的 REGISTERING 行（崩溃恢复候选）")
                    elif fixture["registeringJobId"] not in (
                        reconciliation.get("committedJobIdSamples") or []
                    ):
                        failures.append("在途核对样本缺少预写的 REGISTERING 作业号")
            # 只读工具零业务写入：台账/事件/Oracle 截面前后必须一致
            if self.db.hospital_job_states(hospital) != jobs_before:
                failures.append("水印工具改写了 sync_job 截面（必须只读）")
            if self.db.oracle_study_count(fixture["registeringUid"]) != registering_studies_before:
                failures.append("水印工具改写了 Oracle 行（必须只读）")
            if len(self.db.hospital_events(hospital)) != len(events_before):
                failures.append("水印工具追加了 sync_event（必须只读）")
            verdict = "PASS" if not failures else "FAIL"
            return CaseResult(
                case.case_id, spec.name, verdict, case.category.value, case.family_id,
                case.expected_final_state, "CUTOVER_WATERMARK", time.monotonic() - started,
                failures, evidence,
            )
        except Exception as exc:
            return CaseResult(
                case.case_id, spec.name, "FAIL", case.category.value, case.family_id,
                case.expected_final_state, None, time.monotonic() - started,
                [f"cutover runner error: {type(exc).__name__}: {exc}"],
                {"safetyViolations": [], "negative": bool(case.initial.get("cutoverNegative"))},
            )
        finally:
            try:
                # 源目录回收先于清行/清游标（E 段防复活，顺序不可反，机制
                # 见 _execute_case 收卷处注释）。
                if materialized is not None:
                    discard_source_material(case, materialized)
                self.db.cleanup_cutover_fixture(case, fixture)
                self.db.cleanup_case(case)
            except Exception:
                pass

    def _secret_values(self) -> set[str]:
        values = {
            self.config.mysql360.password,
            self.config.oracle.password,
            os.environ.get("LOCALTEST_FTP_PASSWORD", ""),
        }
        values.discard("")
        return values

    def _redact_case_results(self, results: list[CaseResult]) -> bool:
        leaked = False

        def redact(value):
            nonlocal leaked
            if isinstance(value, str):
                redacted = value
                for secret in self._secret_values():
                    redacted = redacted.replace(secret, "[REDACTED_LOCALTEST_SECRET]")
                leaked = leaked or redacted != value
                return redacted
            if isinstance(value, list):
                return [redact(item) for item in value]
            if isinstance(value, tuple):
                return tuple(redact(item) for item in value)
            if isinstance(value, dict):
                return {key: redact(item) for key, item in value.items()}
            return value

        for result in results:
            result.failures = redact(result.failures)
            result.evidence = redact(result.evidence)
        return leaked

    @staticmethod
    def _mark_secret_leak(results: list[CaseResult]) -> None:
        if not results:
            return
        results[0].verdict = "FAIL"
        message = "plaintext LOCALTEST credential was emitted into run evidence"
        if message not in results[0].failures:
            results[0].failures.append(message)
        violations = results[0].evidence.setdefault("safetyViolations", [])
        if "plaintext LOCALTEST credential leak" not in violations:
            violations.append("plaintext LOCALTEST credential leak")

    def _redact_result_secrets(self, result_root: Path) -> list[str]:
        secrets = self._secret_values()
        leaked_files: list[str] = []
        for path in result_root.rglob("*"):
            if not path.is_file() or path.suffix.lower() not in {".log", ".json", ".jsonl", ".md", ".txt"}:
                continue
            text = path.read_text(encoding="utf-8", errors="replace")
            redacted = text
            for secret in secrets:
                redacted = redacted.replace(secret, "[REDACTED_LOCALTEST_SECRET]")
            if redacted != text:
                path.write_text(redacted, encoding="utf-8")
                leaked_files.append(str(path.relative_to(result_root)))
        return sorted(leaked_files)

    @staticmethod
    def _boot_env_compat(spec):
        """Old-project JARs share the rebuild's Boot 2.2.5 + PropertiesLauncher
        packaging but drop the command line inside DicomParserApplication.main,
        so --spring.config.location never reaches Spring: the boot falls back
        to the jar-internal application.yml and dies on its first @Value
        (run 1787875187, ${transportPath.xxx9}; --spring.main.banner-mode=off
        staying ignored proved the arguments are lost). SPRING_CONFIG_LOCATION
        from the process environment reaches Spring in both generations and
        merely duplicates the argument value for rebuilt JARs, so a single
        command line now boots either jar."""
        for argument in spec.command:
            if not argument.startswith("--spring.config.location="):
                continue
            env = dict(spec.env)
            env.setdefault("SPRING_CONFIG_LOCATION", argument.split("=", 1)[1])
            return replace(spec, env=env) if env != spec.env else spec
        return spec

    @staticmethod
    def _artifact_evidence(spec) -> dict:
        for argument in spec.command:
            if not argument.lower().endswith(".jar"):
                continue
            path = Path(argument)
            if not path.is_absolute():
                path = (spec.cwd / path).resolve()
            evidence = {"path": str(path), "exists": path.is_file()}
            if path.is_file():
                digest = hashlib.sha256()
                with path.open("rb") as stream:
                    for block in iter(lambda: stream.read(1024 * 1024), b""):
                        digest.update(block)
                evidence["sha256"] = digest.hexdigest()
                evidence["size"] = path.stat().st_size
            return evidence
        return {"path": None, "exists": False}

    def _run_concurrent_group(
        self,
        cases: list[CasePlan],
        work_root: Path,
        result_root: Path,
        supervisor: ProcessSupervisor,
        file_limit: int | None,
    ) -> list[CaseResult]:
        if not cases:
            return []
        started = time.monotonic()
        materialized_by_id: dict[str, MaterializedCase] = {}
        protected_by_id = {}
        before_by_id = {}
        timelines: dict[str, list[dict]] = {case.case_id: [] for case in cases}
        log_dir = getattr(supervisor, "log_dir", None)
        log_observer = JarLogObserver(Path(log_dir) / "stdout.log") if log_dir else None
        log_mark = log_observer.mark() if log_observer else 0
        try:
            for case in cases:
                case_result_dir = result_root / "cases" / case.case_id
                case_result_dir.mkdir(parents=True, exist_ok=True)
                materialized = materialize_case(case, work_root, file_limit)
                materialized_by_id[case.case_id] = materialized
                protected_by_id[case.case_id] = read_manifest(materialized.case_root / "initial-final-manifest.json")
                self.db.cleanup_case(case)
                self.db.seed_case(case, materialized)
                before = self.db.collect(case)
                before_by_id[case.case_id] = before
                before.write(case_result_dir / "db-before.json")

            pending = {case.case_id: case for case in cases}
            deadline = time.monotonic() + max(self._deadline_seconds(case) for case in cases)
            while pending and time.monotonic() < deadline:
                if not supervisor.is_running():
                    raise RuntimeError("tested application exited during concurrent batch")
                for case_id, case in list(pending.items()):
                    try:
                        state = self.db.current_state(case)
                        timelines[case_id].append({"time": time.time(), "state": state})
                        if state == case.expected_final_state or state in {
                            "FTP_BLOCKED", "EMPTY_SOURCE", "UNPARSEABLE", "QUARANTINED", "CANCELLED",
                        }:
                            pending.pop(case_id, None)
                    except Exception as exc:
                        timelines[case_id].append({"time": time.time(), "state": None, "queryError": str(exc)})
                if pending:
                    time.sleep(self.config.cycle_seconds)

            results: list[CaseResult] = []
            batch_seconds = time.monotonic() - started
            for case in cases:
                case_result_dir = result_root / "cases" / case.case_id
                snapshot = self.db.collect(case)
                snapshot.write(case_result_dir / "db-after.json")
                (case_result_dir / "state-timeline.json").write_text(
                    json.dumps(timelines[case.case_id], ensure_ascii=False, indent=2),
                    encoding="utf-8",
                )
                materialized = materialized_by_id[case.case_id]
                outcome = evaluate_case(
                    case,
                    snapshot,
                    materialized.final_root,
                    materialized.expected_final_manifest,
                    protected_by_id[case.case_id],
                    before_by_id[case.case_id],
                    materialized.final_case_roots,
                    timelines[case.case_id],
                )
                visibility_failures, visibility_evidence = self._check_visibility(
                    case, snapshot, log_observer, log_mark,
                    log_path=Path(log_dir) / "stdout.log" if log_dir else None,
                )
                failures = (
                    list(outcome.failures)
                    + list(outcome.safety_violations)
                    + visibility_failures
                )
                verdict = (
                    "PASS"
                    if outcome.passed and not visibility_failures and not materialized.limited
                    else "FAIL"
                )
                results.append(CaseResult(
                    case.case_id,
                    supervisor.spec.name,
                    verdict,
                    case.category.value,
                    case.family_id,
                    case.expected_final_state,
                    outcome.actual_state,
                    batch_seconds,
                    failures,
                    {
                        "safetyViolations": list(outcome.safety_violations),
                        "limitedMaterialization": materialized.limited,
                        "trajectorySamples": len(timelines[case.case_id]),
                        "concurrentBatchSize": len(cases),
                        "seed": case.seed,
                        "visibilityVerification": visibility_evidence,
                        "normalizedContract": contract_fingerprints(
                            snapshot,
                            build_manifest_roots(materialized.final_root, materialized.final_case_roots),
                        ),
                        "unattributedDifferences": [],
                    },
                ))
            for case, result in zip(cases, results):
                self._teardown_case_rows(case, result.verdict == "PASS")
            return results
        except Exception as exc:
            duration = time.monotonic() - started
            for case in cases:
                try:
                    self.db.park_case_after_capture(case)
                except Exception:
                    pass
            return [CaseResult(
                case.case_id,
                supervisor.spec.name,
                "FAIL",
                case.category.value,
                case.family_id,
                case.expected_final_state,
                None,
                duration,
                [f"concurrent runner error: {type(exc).__name__}: {exc}"],
                {"safetyViolations": [], "concurrentBatchSize": len(cases)},
            ) for case in cases]

    def _purge_residue(self) -> list[str]:
        """跑前全清：复位 LOCALTEST 故障对象后，v6 台账/影像/Oracle 全量 DELETE。

        旧实现只清入选用例的行，跨轮残留（上一轮仍停在可领取态的 job）
        会被新 jar 认领、每轮调度重试，阻塞下载线程并饿死后续故障窗口用例
        （run 1787821835 实测：3 个残留 key 各被重派 3433 次，C02-0001
        排队 4 分钟错过认证故障窗口后正常完成）。库由安全模块强制为回环
        LOCALTEST 专用库，全清只删测试集自己造的行。
        失败只记录不阻塞——per-case setup 阶段还会再清一次本例行兜底。
        """
        try:
            report = self.db.purge_all_local_rows()
        except Exception as exc:
            return [f"purge-all: {type(exc).__name__}: {exc}"]
        failures = list(report.get("errors") or [])
        triggers = report.get("removedMysqlTriggers") or []
        purged = report.get("purgedTables") or []
        suffix = f"，失败={failures[:3]}" if failures else ""
        print(
            f"[run] 跑前全库清理：已清理 {len(purged)} 张本地测试表、"
            f"触发器删除 {len(triggers)}{suffix}",
            flush=True,
        )
        return failures

    def _run_case(
        self,
        case: CasePlan,
        work_root: Path,
        result_root: Path,
        supervisor: ProcessSupervisor,
        hooks: HookRunner,
        variables: dict[str, str],
        file_limit: int | None,
    ) -> CaseResult:
        started = time.monotonic()
        is_running = getattr(supervisor, "is_running", None)
        if callable(is_running) and not is_running():
            return CaseResult(
                case.case_id, supervisor.spec.name, "FAIL", case.category.value, case.family_id,
                case.expected_final_state, None, 0.0,
                ["tested application is not running before case setup"],
                {"safetyViolations": [], "phase": "application-process"},
            )
        try:
            # 每例自愈 FTP——但先用 socket 探测端口（零子进程开销）：
            # 直接每例跑 startFtp 钩子的旧实现在高载下 PowerShell/WMI 抖动
            # 会秒退（run 1788448290 实证 19 例 "did not listen" 秒败，与
            # FAIL 一一对应）；端口在则完全跳过钩子，仅在 FTP 真丢失时
            # 才走恢复钩子（恢复失败该例按 case-setup 错误 FAIL，不连锁）。
            self._ensure_ftp_alive(hooks, variables)
            return self._execute_case(
                case, work_root, result_root, supervisor, hooks, variables, file_limit,
            )
        except Exception as exc:
            try:
                self.db.park_case_after_capture(case)
            except Exception:
                pass
            return CaseResult(
                case.case_id, supervisor.spec.name, "FAIL", case.category.value, case.family_id,
                case.expected_final_state, None, time.monotonic() - started,
                [f"case setup error: {type(exc).__name__}: {exc}"],
                {"safetyViolations": [], "phase": "case-setup"},
            )

    def _ensure_ftp_alive(self, hooks, variables: dict[str, str]) -> None:
        """FTP 存活检查 + 丢失自愈（run 1788448290：每例直跑钩子在高载下
        会因 WMI/PowerShell 抖动秒退造成批量 case-setup FAIL——socket
        探测零开销优先，仅在端口真不在时才走恢复钩子）。"""
        command = list(getattr(hooks, "hooks", {}).get("startFtp") or [])
        if not command:
            return
        port = None
        if "-Port" in command:
            try:
                port = int(command[command.index("-Port") + 1])
            except (IndexError, ValueError):
                port = None
        if port:
            import socket as _socket
            probe = _socket.socket(_socket.AF_INET, _socket.SOCK_STREAM)
            probe.settimeout(0.3)
            try:
                probe.connect(("127.0.0.1", port))
                return  # FTP 在监听：跳过钩子
            except OSError:
                pass
            finally:
                probe.close()
        hooks.run("startFtp", variables=variables)

    def _execute_case(
        self,
        case: CasePlan,
        work_root: Path,
        result_root: Path,
        supervisor: ProcessSupervisor,
        hooks: HookRunner,
        variables: dict[str, str],
        file_limit: int | None,
    ) -> CaseResult:
        started = time.monotonic()
        case_result_dir = result_root / "cases" / case.case_id
        case_result_dir.mkdir(parents=True, exist_ok=True)
        hook_pair = HOOK_FAULTS.get(case.family_id)
        missing_hooks = [name for name in self._required_hooks(case) if not hooks.supports(name)]
        if missing_hooks:
            return CaseResult(
                case.case_id, supervisor.spec.name, "BLOCKED", case.category.value, case.family_id,
                case.expected_final_state, None, 0.0,
                [f"required local fault hook is missing: {name}" for name in missing_hooks],
                {"requiredHooks": missing_hooks},
            )
        if case.family_id == "E06":
            # 排空标记必须在源文件暴露之前就位：扫描 2s 一轮，曝光后再补
            # 标记会输给首轮扫描（阶段一断言"排空期间不入账"就不成立）。
            # 且要压过一个完整扫描周期（~18s，忙时列表滞后）——排空是
            # "轮首检查"语义，标记落地前已起步的在途轮会跑完并可能入账
            # 刚曝光的文件（第 1 轮 90301 E06-0002 实证：在途轮滞后 ~7s
            # 列表、跨过标记+曝光窗口）。等 22s 让所有在途轮结束于文件
            # 出现之前，阶段一恢复确定性。
            self._drain_marker(variables).touch()
            time.sleep(22.0)
        materialized = materialize_case(case, work_root, file_limit)
        log_dir = getattr(supervisor, "log_dir", None)
        log_observer = JarLogObserver(Path(log_dir) / "stdout.log") if log_dir else None
        log_mark = log_observer.mark() if log_observer else 0
        self.db.cleanup_case(case)
        hospital_event_floor = 0
        if case.family_id in DISCOVERY_FAMILIES:
            # 医院级事件按例累积（job_id 为空，清例不删）；以行号下限切片，
            # evaluate_discovery_extras 只看本例窗口内的新增行。
            hospital_event_floor = max(
                (int(row.get("id") or 0) for row in self.db.hospital_events(case.hospital_profile)),
                default=0,
            )
        worker_errors: list[str] = []
        fault_blockers: list[str] = []
        worker_threads: list[threading.Thread] = []
        self._stage_faults_before_exposure(case, materialized, hooks, variables, fault_blockers, worker_threads)
        try:
            if (
                case.initial.get("discoveryDriven")
                and not case.initial.get("seedLedgerInDiscovery")
                and case.family_id != WATERMARK_FAMILY
            ):
                # E 族发现段：不播种 sync_job——JAR 的 FTP 直扫自己入账，
                # 框架只负责投递/回收源文件并断言台账结果。v6.1 起预插
                # 块表行绕过枚举 TTL 缓存（cases 层 LONG_TTL=4h 会把新
                # case 目录挡在块枚举之外，见 DatabaseHarness.seed_chunk_row）。
                if case.family_id != "E09":
                    # E09 不预插块行：隐藏期目录不存在（见 materialize 的
                    # 目录树移除），块行会引导首扫撞上缺失目录；曝光后
                    # 枚举自然建块。
                    self.db.seed_chunk_row(case, materialized)
            else:
                job_id = self.db.seed_case(case, materialized)
                # D04/D14 以 LOCALTEST_SETUP 租约封住新行，待触发器完成后才暴露给 JAR，
                # 消除“入账后、故障门禁前”被 1s 调度抢走的竞态。
                if case.family_id == "D04":
                    self.db.install_status3_blocker(case)
                if case.family_id == "D14":
                    self.db.install_visibility_corruption_trigger(case)
                # D10/D11/D12 的脏数据（image360/台账/Oracle）在 sync_job 之后逐条
                # autocommit 播种：REGISTERING + 过期锚点的作业若在播种中途可领取，
                # 注册线程会读到中间态（D11-0001 曾在"合法行已插、DUP 行未插"窗口
                # 内复用 1 行完成注册，run 1788342214）。播种完成即放行，窗口不存在。
                # 谁封谁放：release 按 initial.setupClaim 判定（A10 只有
                # registered-* 变体封行；按 family 粗粒度放行会让未封行的
                # unparseable-repair/empty-source-revive 变体 release 0 行
                # 误 raise——A10-0008 秒败实证）。D04/D14 沿用 family 判定
                # 与 database 侧封行条件保持一致。
                # pendingSweepRound（A11）有专属的第二段释放（_prepare_pending_sweep
                # 之后），首段放行会让第二段 release 0 行误 raise——A11 全族秒败
                # 实证（run 1788538826 四例）。凡走专属释放路径的不在首段放行。
                needs_release = (
                    case.family_id in {"D04", "D14"} or bool(case.initial.get("setupClaim"))
                ) and not case.initial.get("pendingSweepRound")
                if needs_release and self.db.release_setup_claim(job_id) != 1:
                    raise RuntimeError("failed to release LOCALTEST setup claim")
                if case.fault.get("quietWindowProbe") and self.db.release_quiet_window_probe(job_id) != 1:
                    raise RuntimeError("failed to expose B03 quiet-window probe")
                if case.initial.get("pendingSweepRound"):
                    self._prepare_pending_sweep(case, materialized)
                    if self.db.release_setup_claim(job_id) != 1:
                        raise RuntimeError("failed to expose A11 PENDING-sweep fixture")
                if case.family_id == "E09":
                    # 14bf643 源端真空检测：REGISTERED+空目录会被翻进追加链
                    #（files=0 source-cleared）。隐藏期目录树已移除（见
                    # materialize），曝光用原子目录 rename——扫描要么看不见
                    # 目录、要么看见完整树，真空窗口彻底归零。
                    self._reveal_source_arrival(materialized, atomic=True)
        except Exception:
            # Seeding failed before the try/finally that owns recovery, so
            # undo the staged fault here or a blocked FTP endpoint would
            # poison every case that runs after this one.
            self._undo_staged_fault(
                case, hooks, self._case_hook_variables(variables, case, materialized), variables,
            )
            raise
        before = self.db.collect(case)
        if case.family_id == "D13":
            if len(before.job) != 1:
                raise RuntimeError("D13 requires exactly one seeded sync_job row")
            materialized = attach_stale_staging_trace(case, materialized, int(before.job[0]["id"]))
        protected_before = read_manifest(materialized.case_root / "initial-final-manifest.json")
        if case.family_id == "D13":
            protected_before = [
                entry for entry in protected_before
                if "/.sync-staging/" not in "/" + entry.relative_path
            ]
        before.write(case_result_dir / "db-before.json")
        trajectory: list[dict] = []
        recovery_hooks = [hook_pair[1]] if hook_pair and hook_pair[1] else []
        case_passed = False
        boundary_event = threading.Event() if (
            case.family_id in {"A10", "B11"}
            or bool(case.initial.get("appendRound"))
            or bool(case.initial.get("foreignAppendRound"))
            or bool(case.initial.get("appendSourceCleared"))
        ) else None
        try:
            self._activate_fault(
                case, materialized, supervisor, hooks, variables,
                worker_errors, fault_blockers, worker_threads, boundary_event,
            )
            if case.initial.get("appendRound"):
                # A06 由协调器手工把台账翻成 APPENDING（模拟运维）；
                # E04 不碰台账——发现层扫描必须自己完成 REGISTERED→APPENDING。
                self._threaded(
                    worker_errors, worker_threads,
                    self._append_after_first_registration if case.family_id == "A06"
                    else self._deliver_append_with_ftp_fault if case.family_id == "E14"
                    else self._deliver_append_for_discovery,
                    case, materialized, boundary_event,
                )
            if case.initial.get("appendSourceCleared"):
                # E13 追加源清空（灰度批 §2.1）：REGISTERED 后清空目录，
                # 追加链空源确认窗终局；复活例在终局后重传文件。
                self._threaded(
                    worker_errors, worker_threads,
                    self._clear_append_source, case, materialized, boundary_event,
                )
            if case.initial.get("foreignAppendRound"):
                # E11 追加批 Study UID 冲突：REGISTERED 后补投外源 UID 文件，
                # 投递器同时采样 FTP 读取计数窗口（热循环断言的观测面）。
                self._threaded(
                    worker_errors, worker_threads,
                    self._deliver_foreign_append, case, materialized, boundary_event,
                )
            deadline = time.monotonic() + self._deadline_seconds(case)
            expected_since: float | None = None
            success_observed_at: float | None = None
            reset_evidence = materialized.case_root / "events" / "ledger-reset.json"
            append_evidence = materialized.case_root / "events" / "append-arrival" / "released.json"
            foreign_append_evidence = (
                materialized.case_root / "events" / "append-arrival-foreign" / "released.json"
            )
            # 形态二（外源排后·保守退避）是行为钉子用例：要在退避节奏上
            # 观察多个窗口，expected 态需稳定保持更久才能收卷。
            stable_hold = 25.0 if (
                case.family_id == "E11" and str(case.fault.get("variant")) == "foreign-last"
            ) else self.config.cycle_seconds
            flip_evidence = materialized.case_root / "events" / "scan-mode-flip.json"
            boundary_pending = False
            quiet_window_probe = bool(case.fault.get("quietWindowProbe"))
            poll_seconds = min(self.config.cycle_seconds, 0.1) if quiet_window_probe else self.config.cycle_seconds
            while time.monotonic() < deadline:
                if not supervisor.is_running():
                    # B08/D03/D04 intentionally have a very short kill->restart
                    # gap owned by their fault worker. Do not confuse that
                    # injected gap with an unexpected application death; once
                    # the worker has ended, a dead primary process is fatal.
                    restart_in_progress = (
                        case.family_id in {"B08", "D03", "D04"}
                        and any(worker.is_alive() for worker in worker_threads)
                    )
                    if restart_in_progress:
                        time.sleep(min(self.config.cycle_seconds, 0.2))
                        continue
                    raise RuntimeError("tested application exited unexpectedly during case execution")
                if boundary_event is not None and boundary_event.is_set():
                    boundary_pending = True
                    boundary_event = None
                try:
                    current = (
                        self.db.current_quiet_window_observation(case)
                        if quiet_window_probe else self.db.current_job(case)
                    )
                    state = str(current["state"]) if current else None
                except Exception as exc:
                    trajectory.append({"time": time.time(), "state": None, "queryError": str(exc)})
                    time.sleep(poll_seconds)
                    continue
                sample = {"time": time.time(), "state": state}
                if quiet_window_probe and current:
                    sample.update({
                        "message": current.get("message"),
                        "stableSince": str(current.get("stable_since") or ""),
                        "claimToken": current.get("claim_token"),
                        "eventCount": int(current.get("event_count") or 0),
                    })
                if boundary_pending:
                    sample["harnessBoundary"] = True
                    boundary_pending = False
                trajectory.append(sample)
                if (
                    case.family_id == "A10"
                    and not (
                        case.initial.get("stockAdoptVariant")
                        or case.initial.get("stagedTerminalVariant")
                        or case.initial.get("registeringDefense")
                    )
                    and not reset_evidence.is_file()
                ):
                    time.sleep(poll_seconds)
                    continue
                if case.initial.get("appendRound") and not append_evidence.is_file():
                    time.sleep(poll_seconds)
                    continue
                if case.initial.get("foreignAppendRound") and not foreign_append_evidence.is_file():
                    time.sleep(poll_seconds)
                    continue
                if case.initial.get("appendSourceCleared") and not append_evidence.is_file():
                    # E13：清空/复活编排完成前不得收卷（首次 REGISTERED 会
                    # 提前命中复活例的期望态）。
                    time.sleep(poll_seconds)
                    continue
                if case.family_id == "E02" and not flip_evidence.is_file():
                    # E02 收车前必须完成水位翻转 + 至少一轮翻转后的成功扫描
                    time.sleep(poll_seconds)
                    continue
                if state == case.expected_final_state:
                    # REGISTERING 防御族从该态起步，必须等 JAR 至少领取并落短消息，
                    # 不能把 fixture 初态误当作测试结果。
                    if state == "REGISTERING" and not str((current or {}).get("message") or ""):
                        expected_since = None
                        time.sleep(poll_seconds)
                        continue
                    if case.family_id == "D13" and self._has_stale_staging_residue(materialized):
                        success_observed_at = success_observed_at or time.monotonic()
                        if time.monotonic() - success_observed_at < 30:
                            time.sleep(poll_seconds)
                            continue
                    if case.family_id == "E10" and not self._calendar_observations_ready(
                        case, hospital_event_floor
                    ):
                        # Registration can finish before the required third scan.
                        # Keep the original case deadline; a stalled scanner still fails.
                        time.sleep(poll_seconds)
                        continue
                    expected_since = expected_since or time.monotonic()
                    if time.monotonic() - expected_since >= stable_hold:
                        break
                else:
                    expected_since = None
                if should_stop_on_terminal(state, case.expected_final_state, case.family_id):
                    break
                time.sleep(poll_seconds)
            for worker in worker_threads:
                worker.join(timeout=max(self.config.cycle_seconds * 4, 240.0))
                if worker.is_alive():
                    worker_errors.append(f"fault worker did not finish: {worker.name}")
            if case.family_id == "D02":
                # The TOCTOU watcher may retarget the conflict to a later file
                # than the one materialize preselected, so the protection
                # manifest is authoritative only after the case has run.
                protected_before = read_manifest(materialized.case_root / "events" / "toctou" / "protection-manifest.json")
            fault_blockers.extend(self._verify_fault_injection(case, materialized, variables))
            snapshot = self.db.collect(case)
            snapshot.write(case_result_dir / "db-after.json")
            (case_result_dir / "state-timeline.json").write_text(json.dumps(trajectory, ensure_ascii=False, indent=2), encoding="utf-8")
            visibility_failures, visibility_evidence = self._check_visibility(
                case, snapshot, log_observer, log_mark,
                log_path=Path(log_dir) / "stdout.log" if log_dir else None,
            )
            if case.family_id == "D14":
                # Immediate verification is asynchronous to the REGISTERED CAS.
                # Persist the post-verification facts, not the earlier polling snapshot.
                snapshot = self.db.collect(case)
                snapshot.write(case_result_dir / "db-after.json")
            if fault_blockers:
                return CaseResult(
                    case.case_id, supervisor.spec.name, "BLOCKED", case.category.value, case.family_id,
                    case.expected_final_state, str(snapshot.job[0]["state"]) if snapshot.job else None,
                    time.monotonic() - started, list(fault_blockers),
                    {
                        "safetyViolations": [],
                        "unattributedDifferences": [],
                        "faultInjection": "not-injected",
                        "trajectorySamples": len(trajectory),
                        "seed": case.seed,
                    },
                )
            outcome = evaluate_case(
                case,
                snapshot,
                materialized.final_root,
                materialized.expected_final_manifest,
                protected_before,
                before,
                materialized.final_case_roots,
                trajectory,
            )
            extras_failures: list[str] = []
            discovery_evidence: dict | None = None
            if case.family_id in DISCOVERY_FAMILIES:
                hospital_rows = [
                    row for row in self.db.hospital_events(case.hospital_profile)
                    if int(row.get("id") or 0) > hospital_event_floor
                ]
                cursor = self.db.scan_cursor(case.hospital_profile)
                revive_record: dict | None = None
                if case.family_id == "E03":
                    revive_path = (
                        materialized.case_root / "events" / "source-arrival" / "revived.json"
                    )
                    if revive_path.exists():
                        revive_record = json.loads(revive_path.read_text(encoding="utf-8"))
                control_record: dict | None = None
                if case.family_id == "E10":
                    control_record = self._await_control_registered(case)
                stats_record: dict | None = None
                if case.family_id == "E11":
                    stats_record = self._collect_append_heat(case, materialized)
                if case.family_id == "E14":
                    released = materialized.case_root / "events" / "append-arrival" / "released.json"
                    if released.exists():
                        try:
                            stats_record = json.loads(released.read_text(encoding="utf-8"))
                        except ValueError:
                            stats_record = {}
                extras_failures.extend(evaluate_discovery_extras(
                    case, snapshot, hospital_rows, cursor,
                    materialized.endpoint_study_root, trajectory,
                    revive_record=revive_record,
                    control_record=control_record,
                    stats_record=stats_record,
                ))
                (case_result_dir / "discovery-evidence.json").write_text(json.dumps({
                    "endpointStudyRoot": materialized.endpoint_study_root,
                    "hospitalEvents": hospital_rows,
                    "scanCursor": cursor,
                    "scanChunks": list(snapshot.scan_chunks),
                    "controlRecord": control_record,
                    "statsRecord": stats_record,
                    "failures": extras_failures,
                }, ensure_ascii=False, indent=2, default=str), encoding="utf-8")
                discovery_evidence = {
                    "hospitalEventCount": len(hospital_rows),
                    "scanMode": (cursor or {}).get("scan_mode"),
                    "watermarkPath": (cursor or {}).get("watermark_path"),
                }
            failures = (
                list(outcome.failures) + worker_errors + visibility_failures + extras_failures
            )
            verdict = (
                "PASS"
                if outcome.passed and not worker_errors and not visibility_failures
                and not extras_failures and not materialized.limited
                else "FAIL"
            )
            evidence = {
                "safetyViolations": list(outcome.safety_violations),
                "limitedMaterialization": materialized.limited,
                "trajectorySamples": len(trajectory),
                "seed": case.seed,
                "visibilityVerification": visibility_evidence,
                "discoveryExtras": discovery_evidence,
                "staleStagingResidueRemaining": (
                    self._has_stale_staging_residue(materialized)
                    if case.family_id == "D13" else None
                ),
                "unattributedDifferences": [],
                "normalizedContract": contract_fingerprints(
                    snapshot,
                    build_manifest_roots(materialized.final_root, materialized.final_case_roots),
                ),
            }
            case_passed = verdict == "PASS"
            return CaseResult(
                case.case_id, supervisor.spec.name, verdict, case.category.value, case.family_id,
                case.expected_final_state, outcome.actual_state, time.monotonic() - started,
                failures + list(outcome.safety_violations), evidence,
            )
        except Exception as exc:
            return CaseResult(
                case.case_id, supervisor.spec.name, "FAIL", case.category.value, case.family_id,
                case.expected_final_state, None, time.monotonic() - started,
                [f"runner error: {type(exc).__name__}: {exc}"], {"safetyViolations": []},
            )
        finally:
            if case.family_id == "E06":
                # 排空标记是段级全局开关，任何退出路径都必须摘除，
                # 否则整段后续用例都被门禁卡死。
                try:
                    self._drain_marker(variables).unlink(missing_ok=True)
                except OSError:
                    pass
            if case.family_id == "D04":
                try:
                    self.db.remove_status3_blocker(case)
                except Exception:
                    pass
            if case.family_id == "D14":
                # Repair the induced drift after capturing REGISTERED +
                # verify_remark/event evidence.
                try:
                    self.db.remove_visibility_corruption_trigger(case)
                    self.db.repair_visibility_corruption(case)
                except Exception:
                    pass
            if case.family_id in {"B02", "C02", "E14"}:
                try:
                    self._clear_ftp_fault(variables)
                except Exception:
                    pass
            for recovery_hook in recovery_hooks:
                if hooks.supports(recovery_hook):
                    try:
                        hooks.run(recovery_hook, variables=self._case_hook_variables(variables, case, materialized))
                    except Exception:
                        pass
            if case.family_id in DISCOVERY_FAMILIES or case.family_id == WATERMARK_FAMILY:
                # E 段源目录必须先于清行/清游标回收：后续同院用例 setup 清
                # 游标触发 FULL 重扫，目录残留=已收卷用例被重新发现入账
                # （复活 job 二次走链、二次写 Oracle；run 1788314446 的 61
                # 行复活残留与 E07 截面污染即此机制）。顺序不可反。
                try:
                    discard_source_material(case, materialized)
                except Exception:
                    pass
            self._teardown_case_rows(case, case_passed)

    def _teardown_case_rows(self, case: CasePlan, case_passed: bool) -> None:
        """Delete passed rows; park failed rows after their snapshot is durable.

        Keeping a failed retryable job active would let it consume download or
        registration workers throughout the rest of the run. CANCELLED fences
        application writes while retaining the database facts for post-mortem.
        """
        if not case_passed:
            try:
                self.db.park_case_after_capture(case)
            except Exception:
                pass
            return
        try:
            self.db.cleanup_case(case)
        except Exception:
            pass

    def _check_visibility(
        self,
        case: CasePlan,
        snapshot,
        log_observer: JarLogObserver | None,
        log_mark: int,
        log_path: Path | None = None,
    ) -> tuple[list[str], dict]:
        """Assert the v6 immediate post-registration verification contract."""
        if log_observer is None:
            return [], {"key": None, "reason": "log observer unavailable"}
        if case.initial.get("jpegOnly"):
            # jpegOnly（纯附件）：无 DICOM 文件可供可见性验证检查——豁免。
            return [], {"key": None, "reason": "jpegOnly exempted (no DICOM)"}
        jobs = list(snapshot.job)
        if not jobs:
            return [], {"key": None}
        key = str(jobs[0]["id"])
        self._visibility_keys[case.case_id] = key
        registered = str(jobs[0]["state"]) == "REGISTERED"

        def events() -> list:
            return [event for event in log_observer.read(log_mark) if event.key == key]

        if case.family_id == "D14":
            deadline = time.monotonic() + 30.0
            collected = events()
            while not collected and time.monotonic() < deadline:
                time.sleep(0.5)
                collected = events()
            failures: list[str] = []
            if not any(event.kind == "fail" for event in collected):
                failures.append(
                    "visibility verification did not report the induced image360 path drift "
                    "(verdict must fail while status stays 3)"
                )
            if any(event.kind == "pass" for event in collected):
                failures.append("visibility verification passed a case whose image360 paths were drifted at the CAS moment")
            fresh = self.db.collect(case)
            fresh_job = fresh.job[0] if fresh.job else jobs[0]
            remark = str(fresh_job.get("verify_remark") or "")
            if not remark.startswith("可见性验证未通过"):
                failures.append("D14 did not persist the owned verify_remark prefix")
            if not any(str(row.get("event_type")) == "availability.verify.failed" for row in fresh.events):
                failures.append("D14 did not append availability.verify.failed")

            # D14 后半场（PR-V5 复核自愈契约）：撤触发器 + 修复漂移行后，
            # 下一轮定期复核必须清除 verify_remark（前缀守卫，人工备注不受
            # 影响）且状态保持 REGISTERED——绝不回退、只告警自愈。
            try:
                self.db.remove_visibility_corruption_trigger(case)
                self.db.repair_visibility_corruption(case)
            except Exception:
                pass
            healed = False
            # 90s：25ced10 加固①给复核抽样加了 registered_at<1min 新鲜宽限
            # （注册完成瞬间的极端时序不立即判死），D14 的自愈等待必须越过
            # 宽限窗（60s）+ 复核周期（5s）才可能观察到清除——旧 45s 口径
            # 会稳定误报"自愈未发生"（run 1788534578 前哨 D14 双例实证）。
            heal_deadline = time.monotonic() + 90.0
            while time.monotonic() < heal_deadline:
                healed_snapshot = self.db.collect(case)
                healed_job = healed_snapshot.job[0] if healed_snapshot.job else {}
                if not str(healed_job.get("verify_remark") or ""):
                    healed = True
                    if str(healed_job.get("state")) != "REGISTERED":
                        failures.append("复核自愈清除了备注，但状态离开了 REGISTERED（只许自愈不许回退）")
                    break
                time.sleep(1.0)
            if not healed:
                failures.append("复核自愈未发生：90s 内 verify_remark 未被定期复核清除")
            heal_log_seen = False
            if log_path is not None and log_path.is_file():
                heal_log_seen = f"复核通过，验证备注已自愈清除: job={key}" in log_path.read_text(
                    encoding="utf-8", errors="replace"
                )
            if healed and not heal_log_seen:
                failures.append("复核自愈发生但缺少『复核通过，验证备注已自愈清除』日志")
            return failures, {
                "key": key,
                "events": [event.line for event in collected[:5]],
                "recheckSelfHealed": healed,
                "healLogSeen": heal_log_seen,
            }

        if registered:
            # 90s 基线：25ced10 加固①的复核抽样有 registered_at<1min 新鲜宽限，
            # 即时验证事件（注册动作触发）不受影响，但 E09 等夹具预置
            # REGISTERED（无注册动作）的用例只能依赖定期复核——窗口必须
            # 越过宽限（E09 全族 30s 窗口误报实证，run 1788556641）。
            budget = min(90.0 + case.file_count * 0.01, 180.0)
            deadline = time.monotonic() + budget
            collected = events()
            while not collected and time.monotonic() < deadline:
                time.sleep(0.5)
                collected = events()
            failures = []
            if not any(event.passed for event in collected) and case.family_id != "B09":
                failures.append(
                    f"post-registration visibility verification did not pass {key} "
                    f"within {budget:.0f}s of case completion"
                )
            failed = next((event for event in collected if not event.passed), None)
            if failed is not None:
                failures.append(f"post-registration visibility verification reported a failure for {key}: {failed.line}")
            return failures, {"key": key, "events": [event.line for event in collected[:5]]}

        collected = events()
        if collected and case.family_id not in {"E11", "E13"} and (
                not case.initial.get("stockAdoptVariant")
                and not case.initial.get("jpegOnly")
        ):
            # E11 追加冲突族中段完成过首轮注册（REGISTERED）——即时验证
            # 合法触发，终态 QUARANTINED/APPENDING 只是追加分冲突的落点。
            return (
                [f"visibility verification fired for a case that never reached REGISTERED: {collected[0].line}"],
                {"key": key, "events": [event.line for event in collected[:5]]},
            )
        return [], {"key": key}

    def _review_scheduler_rechecks(self, result_root: Path, results: list[CaseResult]) -> list[dict]:
        """PR-V5 定期复核实账：全程各段 JAR 日志不允许出现非 D14 注入的
        复核未通过 / 复核异常行。

        D14 的 job 号是本框架故意弄坏的检查，其复核失败（以及随后自愈
        清除）是断言对象本身，按 job 号排除；其余任何复核失败都说明
        产品侧复核误报或测试集留了脏数据。
        """
        d14_keys: set[str] = set()
        for result in results:
            if result.family_id == "D14":
                key = self._visibility_keys.get(result.case_id)
                if key:
                    d14_keys.add(str(key))
        keywords = ("复核未通过", "复核单检查异常", "验证复核轮次异常")
        findings: list[dict] = []
        for log_path in sorted(result_root.glob("*/stdout.log")):
            try:
                text = log_path.read_text(encoding="utf-8", errors="replace")
            except OSError:
                continue
            for line in text.splitlines():
                if not any(keyword in line for keyword in keywords):
                    continue
                if any(
                    f"/{key} " in line or line.rstrip().endswith(f"/{key}")
                    for key in d14_keys
                ):
                    continue
                findings.append({
                    "log": log_path.relative_to(result_root).as_posix(),
                    "line": line.strip()[:300],
                })
        return findings

    @staticmethod
    def _required_hooks(case: CasePlan) -> list[str]:
        pair = HOOK_FAULTS.get(case.family_id)
        required = [pair[0]] if pair else []
        if case.family_id == "C02":
            required.extend(["stopFtp", "startFtp"])
        return required

    def _stage_faults_before_exposure(
        self,
        case: CasePlan,
        materialized: MaterializedCase,
        hooks: HookRunner,
        variables: dict[str, str],
        blockers: list[str],
        workers: list[threading.Thread],
    ) -> None:
        """Arm FTP-surface faults BEFORE the case becomes discoverable.

        seed_case inserts the sync_job row the application polls for, so anything
        armed after it can race the application's ledger-to-download sprint.
        Full run 1787786780 lost that race eleven times: B02's reset control
        file was written after the target file had already been downloaded
        (claimed=0), D08's hanging endpoint came up after the last FTP
        connection (acceptedCount=0), and D02's wall-clock-delayed hook fired
        after small cases had fully published (FileExistsError).
        """
        hook_variables: dict[str, str] | None = None
        try:
            if case.family_id == "B02":
                self._configure_ftp_transfer_fault(case, materialized, variables)
            elif case.family_id == "D08":
                hook_variables = self._case_hook_variables(variables, case, materialized)
                hooks.run("blockExternal", variables=hook_variables)
                self._threaded(
                    blockers, workers, self._delayed_hook_seconds,
                    hooks, "releaseExternal", hook_variables, float(case.fault.get("hangSeconds", 20)),
                )
            elif case.family_id == "D02":
                self._threaded(blockers, workers, self._watch_toctou_and_plant, case, materialized)
            elif case.family_id == "C02":
                # auth-reject 注入必须在播种前生效（本方法的设计原意 = arm
                # BEFORE exposure）：作业可见后 JAR 的领取→静默 LIST 可能先于
                # 注入完成——静默 LIST 成功则作业滑过观察窗，后续 AUTH 失败
                # 落在 TRANSFERRING（冻结契约只可重试），永不 FTP_BLOCKED
                #（C02-0001，run 1788606961 实测 88 次/352s 循环）。
                self._configure_ftp_auth_fault(variables)
                hooks.run("stopFtp", variables=variables)
                hooks.run("startFtp", variables=variables)
        except Exception as exc:
            blockers.append(f"pre-exposure fault staging failed: {type(exc).__name__}: {exc}")
            self._undo_staged_fault(
                case, hooks,
                hook_variables if hook_variables is not None else self._case_hook_variables(variables, case, materialized),
                variables,
            )

    def _undo_staged_fault(
        self,
        case: CasePlan,
        hooks: HookRunner,
        hook_variables: dict[str, str],
        variables: dict[str, str],
    ) -> None:
        try:
            if case.family_id == "D08":
                hooks.run("releaseExternal", variables=hook_variables)
            elif case.family_id == "B02":
                self._clear_ftp_fault(variables)
        except Exception:
            pass

    def _activate_fault(
        self,
        case: CasePlan,
        materialized: MaterializedCase,
        supervisor: ProcessSupervisor,
        hooks: HookRunner,
        variables: dict[str, str],
        errors: list[str],
        blockers: list[str],
        workers: list[threading.Thread],
        reset_event: threading.Event | None = None,
    ) -> None:
        pair = HOOK_FAULTS.get(case.family_id)
        if pair and case.family_id not in {"B02", "D02", "D08"}:
            # B02/D02/D08 arm before exposure in _stage_faults_before_exposure;
            # their HOOK_FAULTS entries remain for the end-of-case recovery
            # hooks (releaseExternal) and the required-hook availability check.
            hook_variables = self._case_hook_variables(variables, case, materialized)
            hooks.run(pair[0], variables=hook_variables)
            if pair[1]:
                self._threaded(errors, workers, self._delayed_hook, hooks, pair[1], hook_variables, case)
        # C02 的 auth-reject 注入已移至 _stage_faults_before_exposure（播种前
        # 生效）：此处（seed 之后）注入会与 JAR 的领取→静默 LIST 赛跑，注入
        # 生效晚于静默窗口时作业滑到 TRANSFERRING，AUTH 失败按冻结契约只可
        # 重试，永不 FTP_BLOCKED（C02-0001，run 1788606961 实测 88 次/352s）。
        elif case.family_id == "B03" and not case.fault.get("quietWindowProbe"):
            self._threaded(errors, workers, self._delayed_source_mutation, case, materialized)
        elif case.family_id == "B11":
            self._threaded(errors, workers, self._revive_empty_source, case, materialized, reset_event)
        elif case.family_id == "A10" and not (
            case.initial.get("stockAdoptVariant")
            or case.initial.get("stagedTerminalVariant")
            or case.initial.get("registeringDefense")
        ):
            # 存量接管批变体（DISCOVERED/STAGED/REGISTERING 起步）不走人工
            # 复位链路——产品直接从起步态分岔，观察终态即可。
            self._threaded(errors, workers, self._manual_ledger_reset, case, materialized, reset_event)
        elif case.family_id == "E02":
            self._threaded(errors, workers, self._flip_scan_mode_after_registration, case, materialized)
        elif case.family_id == "E03":
            self._threaded(errors, workers, self._delete_source_then_revive, case, materialized)
        elif case.family_id == "E05":
            self._threaded(errors, workers, self._reveal_late_arrival, case, materialized)
        elif case.family_id == "E06":
            self._threaded(
                errors, workers, self._drain_gate_choreography,
                case, materialized, supervisor, variables,
            )
        elif case.family_id == "E08":
            self._threaded(errors, workers, self._release_unknown_below_watermark, case, materialized)
        elif case.family_id == "E09":
            self._threaded(errors, workers, self._mutate_registered_same_path, case, materialized)
        elif case.family_id in {"B08", "D03"}:
            self._threaded(blockers, workers, self._restart_at_phase, supervisor, case, materialized)
        elif case.family_id == "B09":
            self._threaded(errors, workers, self._duplicate_engine_window, supervisor, case)
        elif case.family_id == "D04":
            self._threaded(blockers, workers, self._postcommit_restart, supervisor, case, materialized)

    @staticmethod
    def _threaded(errors: list[str], workers: list[threading.Thread], function, *args) -> None:
        def run() -> None:
            try:
                function(*args)
            except Exception as exc:
                errors.append(f"fault worker error: {type(exc).__name__}: {exc}")
        worker = threading.Thread(target=run, daemon=True, name=f"fault-{getattr(function, '__name__', 'worker')}")
        workers.append(worker)
        worker.start()

    @staticmethod
    def _case_hook_variables(
        variables: dict[str, str],
        case: CasePlan,
        materialized: MaterializedCase,
    ) -> dict[str, str]:
        # Per-case hook variables, shared by fault activation AND the recovery
        # hooks in the finally block (run-level variables alone would leave
        # {caseFinalRoots}/{caseId} unsubstituted). Roots are stored relative to
        # the run's final root and must be absolutized before crossing into the
        # hook scripts. B10 ACLs only this case's final subtrees: the shared
        # final root accumulates hundreds of thousands of files per run and an
        # inheritable deny ACE there takes minutes to propagate.
        final_roots = ";".join(
            str(root if root.is_absolute() else materialized.final_root / root)
            for root in materialized.final_case_roots
        )
        return {
            **variables,
            "caseId": case.case_id,
            "caseRoot": str(materialized.case_root),
            "caseFinalRoots": final_roots,
        }

    def _delay(self, case: CasePlan) -> None:
        time.sleep(float(case.fault.get("releaseAfterCycles", 2)) * self.config.cycle_seconds)

    def _deadline_seconds(self, case: CasePlan) -> float:
        """Class deadline plus a size allowance: giant exams legitimately need
        minutes for download+registration. The flat NORMAL window once closed
        A09-0024 (4687 files) at 180s with the registration transaction still
        in flight (run 1787786780)."""
        base = self.config.deadline_for(case.deadline_class)
        if case.file_count > 500:
            base = min(base + (case.file_count - 500) * 0.15, 900.0)
        if (
            case.family_id == "A10"
            or case.initial.get("appendRound")
            or case.initial.get("pendingSweepRound")
        ):
            return base * 2
        if case.family_id in {"B11", "E03"}:
            # 复活链：终态确认（空源 3 次确认跨 ≥8s）+ 复活后整条流水线重跑
            return base + 120.0
        if case.family_id == "E06":
            # 三段排空保持（各 drainHoldSeconds）+ 段间流水线推进
            return base + 3.0 * float(case.fault.get("drainHoldSeconds", 8)) + 60.0
        return base

    def _delayed_hook(self, hooks: HookRunner, hook: str, variables: dict[str, str], case: CasePlan) -> None:
        self._delay(case)
        hooks.run(hook, variables=variables)
        if hook in DB_START_HOOKS:
            self._wait_for_databases()

    def _wait_for_databases(self, timeout: float = 180.0) -> None:
        """Block until both v6 databases answer again after a restart hook.

        "docker compose start" returning only means the container is up; the
        database inside (Oracle XE especially) needs tens of seconds more
        before it accepts logins. Without this wait, every case that runs
        while the database is still opening fails during setup.
        """
        pending = {
            "mysql360": self.db.mysql360,
            "oracle": self.db.oracle,
        }
        deadline = time.monotonic() + timeout
        while pending and time.monotonic() < deadline:
            for name, gateway in list(pending.items()):
                try:
                    gateway.ping()
                    del pending[name]
                except Exception:
                    pass
            if pending:
                time.sleep(2.0)
        if pending:
            print(f"[warn] databases not ready after {timeout:.0f}s: {', '.join(sorted(pending))}", flush=True)

    @staticmethod
    def _delayed_hook_seconds(
        hooks: HookRunner,
        hook: str,
        variables: dict[str, str],
        delay_seconds: float,
    ) -> None:
        time.sleep(delay_seconds)
        hooks.run(hook, variables=variables)

    def _delayed_stop_start(self, hooks: HookRunner, stop_hook: str, start_hook: str | None, variables: dict[str, str], case: CasePlan) -> None:
        time.sleep(self.config.cycle_seconds)
        hooks.run(stop_hook, variables=variables)
        self._delay(case)
        if start_hook:
            hooks.run(start_hook, variables=variables)

    def _delayed_source_mutation(self, case: CasePlan, materialized: MaterializedCase) -> None:
        """Replace the source on observed download activity, not wall clock.

        The retired hook slept 0.5 s from activation and lost every small
        batch (run 1787786780: 14/40 failed - the whole scan -> quiescence
        -> download -> publish pipeline finished inside the sleep, so the
        mutation landed after publication and the final tree kept the OLD
        bytes). The application's own sequence pins the safe window: first
        scan -> quiescence gate -> staging download -> second scan ->
        publish (ExamDownloadService steps 3-7). Watching for the staging
        root to come alive fires at step 5, before the second scan can
        run, where BatchStabilityPolicy flags the change, holds the batch
        at 0 and re-downloads the new bytes on the next round - the
        mid-observation change this family exists to test. Foreign staging
        residue in the same transport root can only fire the watch early
        (mutation before this exam's first scan), which still publishes
        the new bytes and passes.

        The hot phase is a single atomic rename: descriptor and payload
        are read while the watch is still idle and os.replace of the event
        file onto the destination costs one metadata syscall, so even a
        one-file batch (download + second scan inside ~50 ms) is caught.
        Windows sharing rules need two contingencies, both seen in run
        1787827921: pyftpdlib serves reads with FILE_SHARE_READ|WRITE and
        no FILE_SHARE_DELETE, so (a) replacing a destination the server is
        currently reading falls back to an in-place rewrite (shared write
        is permitted), and (b) unlinking the renamed-away original
        retries until the in-flight read closes - by then the second scan
        has already seen the new file and the batch is held anyway.
        """
        event_dir = materialized.case_root / "events" / "source-mutation"
        descriptor = json.loads((event_dir / "mutation.json").read_text(encoding="utf-8"))
        original = materialized.ftp_root / descriptor["sourceRelative"]
        destination = materialized.ftp_root / descriptor["destinationRelative"]
        event_file = event_dir / descriptor["eventFile"]
        payload = event_file.read_bytes()
        destination.parent.mkdir(parents=True, exist_ok=True)
        transport_key = "xxx11" if case.hospital_profile.startswith("xxx11") else case.hospital_profile
        staging_root = materialized.final_root / transport_key / ".sync-staging"
        deadline = time.monotonic() + min(self._deadline_seconds(case), 180.0)
        while time.monotonic() < deadline:
            if staging_root.is_dir() and any(staging_root.iterdir()):
                break
            time.sleep(0.002)
        else:
            raise RuntimeError("source-mutation watcher timed out without any download activity")
        try:
            os.replace(event_file, destination)
        except OSError:
            # destination held open by the FTP reader: a rename needs
            # delete access it cannot get, but shared write is permitted
            with destination.open("wb") as handle:
                handle.write(payload)
        # the rename carries the event file's old mtime; a fresh mtime is
        # what tells the application this replacement/arrival is new work.
        os.utime(destination, None)
        if descriptor["removeOriginal"] and original != destination:
            unlink_deadline = time.monotonic() + 10.0
            while True:
                try:
                    original.unlink(missing_ok=True)
                    break
                except PermissionError:
                    if time.monotonic() >= unlink_deadline:
                        raise
                    time.sleep(0.002)

    @staticmethod
    def _reveal_source_arrival(materialized: MaterializedCase, atomic: bool = False) -> None:
        event_dir = materialized.case_root / "events" / "source-arrival"
        descriptor = event_dir / "arrivals.json"
        if not descriptor.is_file():
            # E09 在播种后由主线程内联曝光（消灭 14bf643 源端真空的可见
            # 窗口），此处再调即为 no-op。
            return
        arrivals = json.loads(descriptor.read_text(encoding="utf-8"))
        if not arrivals:
            raise RuntimeError("source-arrival fault has no payload files")
        if atomic:
            # E09 根治终版：逐文件 mkdir+copy 在"目录已建、文件未落"的
            # 空窗仍会被扫描建空桶（run 1789243802 E09-0004 复发）。
            # 整棵树在 staging 建好后以目录 rename 原子出现在 FTP——
            # 扫描要么看不见目录、要么看见完整树。
            staging = event_dir / "reveal-stage"
            if staging.exists():
                shutil.rmtree(staging)
            staged_tops: list[tuple] = []
            for item in arrivals:
                parts = PurePosixPath(item["targetRelative"]).parts
                top_missing = None
                cursor = materialized.ftp_root
                for index, segment in enumerate(parts[:-1]):
                    nxt = cursor / segment
                    if not nxt.exists():
                        top_missing = parts[:index + 1]
                        break
                    cursor = nxt
                staged_file = staging.joinpath(*parts)
                staged_file.parent.mkdir(parents=True, exist_ok=True)
                shutil.copy2(event_dir / item["payloadRelative"], staged_file)
                if top_missing is not None and top_missing not in staged_tops:
                    staged_tops.append(top_missing)
            for top_missing in staged_tops:
                parent = materialized.ftp_root.joinpath(*top_missing[:-1])
                parent.mkdir(parents=True, exist_ok=True)
                os.rename(staging.joinpath(*top_missing), materialized.ftp_root.joinpath(*top_missing))
            for item in arrivals:
                os.utime(materialized.ftp_root / item["targetRelative"], None)
            return
        for item in arrivals:
            source = event_dir / item["payloadRelative"]
            target = materialized.ftp_root / item["targetRelative"]
            target.parent.mkdir(parents=True, exist_ok=True)
            shutil.copy2(source, target)
            os.utime(target, None)

    def _prepare_pending_sweep(self, case: CasePlan, materialized: MaterializedCase) -> None:
        """A11：在首次 REGISTERING 仍被 LOCALTEST_SETUP 租约封住时，
        放回一个源文件并只落一条 PENDING 事实；释放后必须由注册完成点扫尾
        自动转 APPENDING，测试框架不直接改业务状态。"""
        descriptor = materialized.case_root / "events" / "append-arrival" / "arrival.json"
        data = json.loads(descriptor.read_text(encoding="utf-8"))
        source = descriptor.parent / data["payloadRelative"]
        target = materialized.ftp_root / data["targetRelative"]
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(source, target)
        os.utime(target, None)
        if self.db.insert_pending_artifact(case, materialized, data["targetRelative"]) != 1:
            raise RuntimeError("A11 failed to seed exactly one PENDING artifact")
        (descriptor.parent / "pending-seeded.json").write_text(
            json.dumps({
                "targetRelative": data["targetRelative"],
                "seededAt": time.time(),
                "ledgerFlip": "application-registration-sweep",
            }, ensure_ascii=False, indent=2),
            encoding="utf-8",
        )

    def _release_unknown_below_watermark(
        self, case: CasePlan, materialized: MaterializedCase,
    ) -> None:
        """E08：先造 INCREMENTAL 的 Z 水位，再曝光字典序更小且台账未知的目录。"""
        watermark = str(case.fault["watermarkPath"])
        if not materialized.endpoint_study_root < watermark:
            raise RuntimeError(
                "E08 fixture root is not lexically below the seeded watermark: "
                f"{materialized.endpoint_study_root!r} >= {watermark!r}"
            )
        self.db.force_scan_cursor(
            case.hospital_profile,
            "INCREMENTAL",
            watermark,
            int(case.fault.get("watermarkMtimeFutureMinutes", 30)),
        )
        self._reveal_source_arrival(materialized)
        evidence = materialized.case_root / "events" / "unknown-below-watermark.json"
        evidence.parent.mkdir(parents=True, exist_ok=True)
        evidence.write_text(json.dumps({
            "scanMode": "INCREMENTAL",
            "watermarkPath": watermark,
            "unknownRoot": materialized.endpoint_study_root,
            "releasedAt": time.time(),
        }, ensure_ascii=False, indent=2), encoding="utf-8")

    def _mutate_registered_same_path(
        self, case: CasePlan, materialized: MaterializedCase,
    ) -> None:
        """E09：让发现层先看见原路径，再以不同 size/mtime/content 原位替换。"""
        baseline = len(self.db.hospital_events(case.hospital_profile, "scan.completed"))
        self._reveal_source_arrival(materialized, atomic=case.family_id == "E09")
        deadline = time.monotonic() + 30.0
        while time.monotonic() < deadline:
            if len(self.db.hospital_events(case.hospital_profile, "scan.completed")) > baseline:
                break
            time.sleep(0.5)
        else:
            raise TimeoutError("E09 原文件曝光后 30s 内没有成功扫描轮次")
        if self.db.job_event_count(case, "job.appending"):
            raise RuntimeError("E09 原始基线文件被错误识别为追加")

        event_dir = materialized.case_root / "events" / "same-path-mutation"
        descriptor = json.loads((event_dir / "mutation.json").read_text(encoding="utf-8"))
        target = materialized.ftp_root / descriptor["targetRelative"]
        payload = event_dir / descriptor["payloadRelative"]
        mutated = payload.read_bytes()
        deadline = time.monotonic() + 10.0
        while True:
            try:
                with target.open("wb") as handle:
                    handle.write(mutated)
                break
            except PermissionError:
                if time.monotonic() >= deadline:
                    raise
                time.sleep(0.05)
        os.utime(target, None)
        mutation_floor = len(self.db.hospital_events(case.hospital_profile, "scan.completed"))
        deadline = time.monotonic() + 30.0
        while time.monotonic() < deadline:
            if len(self.db.hospital_events(case.hospital_profile, "scan.completed")) > mutation_floor:
                break
            time.sleep(0.5)
        else:
            raise TimeoutError("E09 同路径替换后 30s 内没有成功扫描轮次")
        observed = {
            **descriptor,
            "observedSize": target.stat().st_size,
            "observedSha256": hashlib.sha256(target.read_bytes()).hexdigest(),
            "observedAt": time.time(),
        }
        (event_dir / "observed.json").write_text(
            json.dumps(observed, ensure_ascii=False, indent=2), encoding="utf-8"
        )

    def _revive_empty_source(
        self,
        case: CasePlan,
        materialized: MaterializedCase,
        reset_event: threading.Event | None = None,
    ) -> None:
        """B11: wait for the persisted EMPTY_SOURCE tombstone, then mimic the
        discovery layer's evidence-driven revival after a new file appears."""
        deadline = time.monotonic() + self._deadline_seconds(case) / 2
        while time.monotonic() < deadline:
            if self.db.current_state(case) == "EMPTY_SOURCE":
                break
            time.sleep(self.config.cycle_seconds)
        else:
            raise TimeoutError("B11 did not reach EMPTY_SOURCE before revival")
        self._reveal_source_arrival(materialized)
        changed = self.db.reset_job_for_retry(case)
        if changed != 1:
            raise RuntimeError(f"B11 revival updated {changed} sync_job rows, expected 1")
        if reset_event is not None:
            reset_event.set()
        event = materialized.case_root / "events" / "source-arrival" / "revived.json"
        event.parent.mkdir(parents=True, exist_ok=True)
        event.write_text(json.dumps({
            "stateBefore": "EMPTY_SOURCE", "revivedAt": time.time(), "sourceDelivered": True,
        }, ensure_ascii=False, indent=2), encoding="utf-8")

    def _manual_ledger_reset(
        self,
        case: CasePlan,
        materialized: MaterializedCase,
        reset_event: threading.Event | None = None,
    ) -> None:
        """A10: simulate the documented manual ledger reset/revive operation."""
        variant = str(case.fault.get("reviveVariant"))
        expected = str(case.fault.get("reviveFrom"))
        deadline = time.monotonic() + max(self.config.cycle_seconds * 4, 30.0)
        while time.monotonic() < deadline:
            if self.db.current_state(case) == expected:
                break
            time.sleep(self.config.cycle_seconds)
        else:
            raise TimeoutError(f"A10 initial ledger state was not observed: {expected}")
        delivered = False
        if case.fault.get("reviveDeliverSource"):
            self._reveal_source_arrival(materialized)
            delivered = True
        changed = self.db.reset_job_for_retry(case)
        if changed != 1:
            raise RuntimeError(f"A10 ledger reset updated {changed} rows, expected 1")
        if reset_event is not None:
            reset_event.set()
        event = materialized.case_root / "events" / "ledger-reset.json"
        event.parent.mkdir(parents=True, exist_ok=True)
        event.write_text(json.dumps({
            "variant": variant,
            "stateBefore": expected,
            "resetTo": "OBSERVING",
            "resetAt": time.time(),
            "sourceDelivered": delivered,
        }, ensure_ascii=False, indent=2), encoding="utf-8")

    def _append_after_first_registration(
        self,
        case: CasePlan,
        materialized: MaterializedCase,
        boundary_event: threading.Event | None = None,
    ) -> None:
        descriptor = materialized.case_root / "events" / "append-arrival" / "arrival.json"
        data = json.loads(descriptor.read_text(encoding="utf-8"))
        deadline = time.monotonic() + self._deadline_seconds(case) / 2
        while time.monotonic() < deadline:
            if self.db.current_state(case) == "REGISTERED":
                break
            time.sleep(self.config.cycle_seconds)
        else:
            raise TimeoutError("A06 append fixture never observed first REGISTERED")
        source = descriptor.parent / data["payloadRelative"]
        target = materialized.ftp_root / data["targetRelative"]
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(source, target)
        os.utime(target, None)
        if self.db.mark_appending(case) != 1:
            raise RuntimeError("A06 failed to move REGISTERED ledger job to APPENDING")
        if boundary_event is not None:
            boundary_event.set()
        (descriptor.parent / "released.json").write_text(json.dumps({
            "targetRelative": data["targetRelative"], "releasedAt": time.time(),
        }, ensure_ascii=False, indent=2), encoding="utf-8")

    # ------------------------------------------------------------------
    # E 族发现段 worker（E01 走默认路径，无专属 worker）
    # ------------------------------------------------------------------

    @staticmethod
    def _drain_marker(variables: dict[str, str]) -> Path:
        """sync.drain.marker-file = ${LOCALTEST_WORK_ROOT}/drain-marker（13.3 契约）。"""
        marker = Path(variables["workRoot"]) / "drain-marker"
        marker.parent.mkdir(parents=True, exist_ok=True)
        return marker

    @staticmethod
    def _read_log_since(log_path: Path, offset: int) -> tuple[str, int]:
        """Read freshly appended log text from a byte offset (E06 门禁日志取证)."""
        try:
            size = log_path.stat().st_size
        except OSError:
            return "", offset
        if size <= offset:
            return "", offset
        with log_path.open("rb") as handle:
            handle.seek(offset)
            chunk = handle.read().decode("utf-8", errors="replace")
        return chunk, size

    def _flip_scan_mode_after_registration(self, case: CasePlan, materialized: MaterializedCase) -> None:
        """E02：注册完成后按运维口径把 sync_scan_cursor.scan_mode 翻成
        INCREMENTAL（行口径优先于配置），再等一轮翻转后的成功扫描。

        断言随后由 evaluate_discovery_extras 收口：scan_mode 保持
        INCREMENTAL（行没被配置覆写）、job.discovered 仍恰好一次
        （水位过滤没有把已入账目录当新目录）、scan.completed>=3。
        """
        deadline = time.monotonic() + self._deadline_seconds(case) / 2
        while time.monotonic() < deadline:
            if self.db.current_state(case) == "REGISTERED":
                break
            time.sleep(self.config.cycle_seconds)
        else:
            raise TimeoutError("E02 未观察到 REGISTERED，无法翻转扫描模式")
        if self.db.set_scan_mode(case.hospital_profile, "INCREMENTAL") != 1:
            raise RuntimeError("E02 翻转 sync_scan_cursor.scan_mode 失败（行缺失或医院不符）")
        baseline = len(self.db.hospital_events(case.hospital_profile, "scan.completed"))
        deadline = time.monotonic() + 30.0
        while time.monotonic() < deadline:
            if len(self.db.hospital_events(case.hospital_profile, "scan.completed")) > baseline:
                break
            time.sleep(1.0)
        else:
            raise TimeoutError("E02 翻转后 30s 内没有新的成功扫描轮次")
        evidence = materialized.case_root / "events" / "scan-mode-flip.json"
        evidence.parent.mkdir(parents=True, exist_ok=True)
        evidence.write_text(json.dumps({
            "flippedTo": "INCREMENTAL", "flippedAt": time.time(),
        }, ensure_ascii=False, indent=2), encoding="utf-8")

    def _delete_source_then_revive(self, case: CasePlan, materialized: MaterializedCase) -> None:
        """E03：发现层入账后立刻删源走终态，终态达成后补投副本触发自动复活。

        删源要赶在下载领取之前：DISCOVERED 即可被领取（1s 节拍），所以用
        0.05s 快轮询盯 sync_job 出现，看到即删。即便个别文件已被在途领取，
        后续轮次的空目录确认仍会累计到 EMPTY_SOURCE（宁可晚判不误判）。
        """
        event_dir = materialized.case_root / "events" / "source-arrival"
        arrivals = json.loads((event_dir / "arrivals.json").read_text(encoding="utf-8"))
        deadline = time.monotonic() + max(self._deadline_seconds(case) / 2, 30.0)
        while time.monotonic() < deadline:
            if self.db.current_job(case) is not None:
                break
            time.sleep(0.05)
        else:
            raise TimeoutError("E03 未观察到发现层入账（sync_job 迟迟未建）")
        for item in arrivals:
            target = materialized.ftp_root / item["targetRelative"]
            unlink_deadline = time.monotonic() + 10.0
            while True:
                try:
                    target.unlink(missing_ok=True)
                    break
                except PermissionError:
                    # pyftpdlib 读句柄未释放（Windows 共享规则），重试到让出
                    if time.monotonic() >= unlink_deadline:
                        raise
                    time.sleep(0.05)
        (event_dir / "deleted.json").write_text(json.dumps({
            "deletedAt": time.time(), "files": len(arrivals),
        }, ensure_ascii=False, indent=2), encoding="utf-8")
        deadline = time.monotonic() + max(self._deadline_seconds(case) / 2, 60.0)
        terminal = None
        while time.monotonic() < deadline:
            state = self.db.current_state(case)
            if state in {"EMPTY_SOURCE", "FTP_BLOCKED"}:
                terminal = state
                break
            time.sleep(self.config.cycle_seconds)
        else:
            raise TimeoutError("E03 删源后未走到可复活终态（EMPTY_SOURCE/FTP_BLOCKED）")
        # 复活证据 = 目录内出现台账未见的新文件：副本回投并刷新 mtime
        self._reveal_source_arrival(materialized)
        (event_dir / "revived.json").write_text(json.dumps({
            "terminalBeforeRevive": terminal,
            "revivedAt": time.time(),
            "sourceDelivered": True,
            "revivalDriver": "discovery",
        }, ensure_ascii=False, indent=2), encoding="utf-8")

    def _reveal_late_arrival(self, case: CasePlan, materialized: MaterializedCase) -> None:
        """E05：源端迟到文件——静默数秒后再投递。

        发现层此前从未见过该目录（素材期即藏起），首扫不得入账；
        投递后应并入首轮注册，而不是触发 job.appending 追加轮。
        """
        delay = float(case.fault.get("lateArrivalSeconds", 6))
        time.sleep(delay)
        self._reveal_source_arrival(materialized)
        event = materialized.case_root / "events" / "source-arrival" / "late-arrived.json"
        event.parent.mkdir(parents=True, exist_ok=True)
        event.write_text(json.dumps({
            "delaySeconds": delay, "arrivedAt": time.time(),
        }, ensure_ascii=False, indent=2), encoding="utf-8")

    def _deliver_append_for_discovery(
        self,
        case: CasePlan,
        materialized: MaterializedCase,
        boundary_event: threading.Event | None = None,
    ) -> None:
        """E04：REGISTERED 后补投追加文件但不碰台账。

        发现层下一轮扫描必须自己完成 REGISTERED→APPENDING 的无主 CAS
        （job.appending 事件），随后走追加注册（append.registered）。
        """
        descriptor = materialized.case_root / "events" / "append-arrival" / "arrival.json"
        data = json.loads(descriptor.read_text(encoding="utf-8"))
        deadline = time.monotonic() + self._deadline_seconds(case) / 2
        while time.monotonic() < deadline:
            if self.db.current_state(case) == "REGISTERED":
                break
            time.sleep(self.config.cycle_seconds)
        else:
            raise TimeoutError("E04 追加夹具未观察到首次 REGISTERED")
        source = descriptor.parent / data["payloadRelative"]
        target = materialized.ftp_root / data["targetRelative"]
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(source, target)
        os.utime(target, None)
        deadline = time.monotonic() + 45.0
        while time.monotonic() < deadline:
            if self.db.job_event_count(case, "job.appending") >= 1:
                break
            time.sleep(0.5)
        else:
            raise TimeoutError("E04 补投后 45s 内发现层未翻转 APPENDING（job.appending 缺失）")
        if boundary_event is not None:
            boundary_event.set()
        (descriptor.parent / "released.json").write_text(json.dumps({
            "targetRelative": data["targetRelative"], "releasedAt": time.time(),
            "ledgerFlip": "discovery",
        }, ensure_ascii=False, indent=2), encoding="utf-8")

    def _clear_append_source(
        self,
        case: CasePlan,
        materialized: MaterializedCase,
        boundary_event: threading.Event | None = None,
    ) -> None:
        """E13：REGISTERED 后清空源目录内容（目录保留）。

        追加链空源确认窗内保持 APPENDING（空≠失败不记退避）→ 窗口达标
        终局 EMPTY_SOURCE；复活例在终局确认后重传文件回观察链。
        """
        payload_root = materialized.case_root / "events" / "source-arrival" / "payload"
        deadline = time.monotonic() + self._deadline_seconds(case) / 2
        while time.monotonic() < deadline:
            if self.db.current_state(case) == "REGISTERED":
                break
            time.sleep(self.config.cycle_seconds)
        else:
            raise TimeoutError("E13 未观察到首次 REGISTERED")
        cleared: list[str] = []
        for scope in case_source_scopes(case):
            scope_root = materialized.ftp_root / scope
            if not scope_root.exists():
                continue
            for source in sorted(scope_root.rglob("*")):
                if source.is_file():
                    source.unlink()
                    cleared.append(source.relative_to(materialized.ftp_root).as_posix())
        deadline = time.monotonic() + 60.0
        while time.monotonic() < deadline:
            if self.db.job_event_count(case, "job.appending") >= 1:
                break
            time.sleep(0.5)
        else:
            raise TimeoutError("E13 清空后 60s 内未翻转 APPENDING（job.appending 缺失）")
        if boundary_event is not None:
            boundary_event.set()
        record = {"clearedFiles": cleared, "clearedAt": time.time()}
        if case.fault.get("reviveAfterTerminal"):
            deadline = time.monotonic() + 150.0
            while time.monotonic() < deadline:
                if self.db.current_state(case) == "EMPTY_SOURCE":
                    break
                time.sleep(1.0)
            else:
                raise TimeoutError("E13 复活例未观察到 EMPTY_SOURCE 终局")
            arrivals = json.loads(
                (materialized.case_root / "events" / "source-arrival" / "arrivals.json")
                .read_text(encoding="utf-8")
            )
            for entry in arrivals:
                source = materialized.case_root / "events" / "source-arrival" / entry["payloadRelative"]
                target = materialized.ftp_root / entry["targetRelative"]
                target.parent.mkdir(parents=True, exist_ok=True)
                shutil.copy2(source, target)
                os.utime(target, None)
            record["revivedAt"] = time.time()
        released = materialized.case_root / "events" / "append-arrival" / "released.json"
        released.parent.mkdir(parents=True, exist_ok=True)
        released.write_text(json.dumps(record, ensure_ascii=False, indent=2), encoding="utf-8")

    def _deliver_append_with_ftp_fault(
        self,
        case: CasePlan,
        materialized: MaterializedCase,
        boundary_event: threading.Event | None = None,
    ) -> None:
        """E14：投递前拒绝新文件 RETR，覆盖连接池与部分存量接管。

        LIST 保持可用，发现层自行翻转 APPENDING；只有追加的新文件失败。
        不依赖翻转后抢时序改登录规则，已有会话同样必须命中故障。
        """
        descriptor = materialized.case_root / "events" / "append-arrival" / "arrival.json"
        data = json.loads(descriptor.read_text(encoding="utf-8"))
        fault_control = materialized.ftp_root.parent / "ftp-fault-control.json"
        deadline = time.monotonic() + self._deadline_seconds(case) / 2
        while time.monotonic() < deadline:
            if self.db.current_state(case) == "REGISTERED":
                break
            time.sleep(self.config.cycle_seconds)
        else:
            raise TimeoutError("E14 未观察到首次 REGISTERED")
        source = descriptor.parent / data["payloadRelative"]
        target = materialized.ftp_root / data["targetRelative"]
        target.parent.mkdir(parents=True, exist_ok=True)
        fault_started = time.time()
        fault_seconds = float(case.fault.get("faultSeconds", 30))
        fault_ended = fault_started + fault_seconds
        fault_data = {
            "enabled": True, "mode": "retr-reject",
            "targetRelative": data["targetRelative"],
            "rejectUntil": fault_ended, "retrFailureTriggeredCount": 0,
        }
        # 不与服务端的 .tmp 计数写入共用临时文件。
        temporary = fault_control.with_suffix(".arm.tmp")
        temporary.write_text(json.dumps(fault_data), encoding="utf-8")
        os.replace(temporary, fault_control)
        states = []
        try:
            shutil.copy2(source, target)
            os.utime(target, None)
            deadline = time.monotonic() + min(30.0, fault_seconds)
            while time.monotonic() < deadline:
                if self.db.job_event_count(case, "job.appending") >= 1:
                    break
                time.sleep(0.2)
            else:
                raise TimeoutError("E14 故障窗内未翻转 APPENDING")
            if boundary_event is not None:
                boundary_event.set()
            while time.time() < fault_ended:
                state = self.db.current_state(case)
                observed_at = time.time()
                # A query crossing the release boundary is not fault-window evidence.
                if observed_at < fault_ended:
                    states.append({"time": observed_at, "state": state})
                time.sleep(min(0.2, max(0, fault_ended - time.time())))
        finally:
            fault_data = json.loads(fault_control.read_text(encoding="utf-8"))
            fault_data["enabled"] = False
            temporary.write_text(json.dumps(fault_data), encoding="utf-8")
            os.replace(temporary, fault_control)
            (descriptor.parent / "fault-observed.json").write_text(json.dumps({
                "faultWindow": {"start": fault_started, "end": fault_ended},
                "fault": fault_data, "statesInWindow": states,
            }, ensure_ascii=False, indent=2), encoding="utf-8")
        job_id = self.db.job_id(case)
        claims = append_download_claims(
            self.db.hospital_events(case.hospital_profile, "job.claimed"),
            job_id, fault_started, fault_ended,
        )
        intervals = [round(current - previous, 2) for previous, current in zip(claims, claims[1:])]
        deadline = time.monotonic() + 90.0
        while time.monotonic() < deadline:
            if self.db.job_event_count(case, "append.registered") >= 1:
                break
            time.sleep(1.0)
        else:
            raise TimeoutError("E14 故障解除后 90s 内追加未完成（append.registered 缺失）")
        (materialized.case_root / "events" / "append-arrival" / "released.json").write_text(
            json.dumps({
                "targetRelative": data["targetRelative"], "releasedAt": time.time(),
                "ledgerFlip": "discovery",
                "faultWindow": {"start": fault_started, "end": fault_ended},
                "retrFailureTriggeredCount": fault_data.get("retrFailureTriggeredCount", 0),
                "downloadClaims": claims,
                "statesInWindow": states,
                "claimIntervals": intervals,
                "claimsInWindow": len(claims),
            }, ensure_ascii=False, indent=2),
            encoding="utf-8",
        )

    def _deliver_foreign_append(
        self,
        case: CasePlan,
        materialized: MaterializedCase,
        boundary_event: threading.Event | None = None,
    ) -> None:
        """E11：REGISTERED 后补投外源 UID 追加文件（不碰台账）。

        发现层自己翻转 APPENDING；翻转后采样三个 10s 窗口的 FTP 读取
        计数（形态二的退避节奏证据），与载荷投递记录一并落 released.json。
        """
        descriptor = materialized.case_root / "events" / "append-arrival-foreign" / "arrivals.json"
        data = json.loads(descriptor.read_text(encoding="utf-8"))
        deadline = time.monotonic() + self._deadline_seconds(case) / 2
        while time.monotonic() < deadline:
            if self.db.current_state(case) == "REGISTERED":
                break
            time.sleep(self.config.cycle_seconds)
        else:
            raise TimeoutError("E11 追加夹具未观察到首次 REGISTERED")
        for entry in data["files"]:
            source = descriptor.parent / entry["payloadRelative"]
            target = materialized.ftp_root / entry["targetRelative"]
            target.parent.mkdir(parents=True, exist_ok=True)
            shutil.copy2(source, target)
            os.utime(target, None)
        deadline = time.monotonic() + 45.0
        while time.monotonic() < deadline:
            if self.db.job_event_count(case, "job.appending") >= 1:
                break
            time.sleep(0.5)
        else:
            raise TimeoutError("E11 补投后 45s 内发现层未翻转 APPENDING（job.appending 缺失）")
        if boundary_event is not None:
            boundary_event.set()
        windows = {}
        windows["t0"] = self._read_ftp_reads(materialized)
        time.sleep(10.0)
        windows["t1"] = self._read_ftp_reads(materialized)
        time.sleep(10.0)
        windows["t2"] = self._read_ftp_reads(materialized)
        (descriptor.parent / "released.json").write_text(json.dumps({
            "files": data["files"],
            "releasedAt": time.time(),
            "ledgerFlip": "discovery",
            "readWindows": windows,
        }, ensure_ascii=False, indent=2), encoding="utf-8")

    def _read_ftp_reads(self, materialized: MaterializedCase) -> dict[str, int]:
        stats_path = materialized.ftp_root.parent / "ftp-stats.json"
        try:
            payload = json.loads(stats_path.read_text(encoding="utf-8"))
            return dict(payload.get("reads") or {})
        except (OSError, ValueError):
            return {}

    def _collect_append_heat(self, case: CasePlan, materialized: MaterializedCase) -> dict:
        """E11 断言证据：形态一取终局后静默窗的 RETR 增量（不得增长）；
        形态二取投递器三窗口的增量序列（退避应放缓）。"""
        record: dict = {}
        released = materialized.case_root / "events" / "append-arrival-foreign" / "released.json"
        if released.exists():
            try:
                windows = json.loads(released.read_text(encoding="utf-8")).get("readWindows") or {}
            except ValueError:
                windows = {}
            def window_sum(window: dict | None) -> int:
                return sum(
                    count for path, count in (window or {}).items()
                    if case.case_id in str(path)
                )
            record["growthFirstWindow"] = window_sum(windows.get("t1")) - window_sum(windows.get("t0"))
            record["growthSecondWindow"] = window_sum(windows.get("t2")) - window_sum(windows.get("t1"))
            # 灰度批 §1.4：已终局 FAILED 的坏文件在后续窗口不得再被 GET
            # （追加轮输入剥掉终局失败行——重下是纯 FTP 浪费）。
            def bad_file_reads(window: dict | None) -> int:
                return sum(
                    count for path, count in (window or {}).items()
                    if "BADSOP" in str(path).upper() or "BAD_SOP" in str(path).upper()
                )
            record["badFileReadsT1"] = bad_file_reads(windows.get("t1"))
            record["badFileReadsT2"] = bad_file_reads(windows.get("t2"))
        if str(case.fault.get("variant")) in {"foreign-first", "data-conflict"}:
            record["beforeTerminal"] = {
                path: count for path, count in self._read_ftp_reads(materialized).items()
                if case.case_id in str(path)
            }
            time.sleep(8.0)
            record["afterQuiet"] = {
                path: count for path, count in self._read_ftp_reads(materialized).items()
                if case.case_id in str(path)
            }
        return record

    def _calendar_observations_ready(self, case: CasePlan, event_floor: int) -> bool:
        rows = self.db.hospital_events(case.hospital_profile, "scan.completed")
        completed = sum(1 for row in rows if int(row.get("id") or 0) > event_floor)
        return completed >= 3 and self.db.control_job_state(case).get("state") == "REGISTERED"

    def _await_control_registered(self, case: CasePlan) -> dict:
        """E10 对照检查（正常月目录）终态取证：与主检查同轮入账，
        主检查已 REGISTERED 时对照通常已完成；短窗兜底等待。"""
        deadline = time.monotonic() + 20.0
        record: dict = {"state": None, "rowCount": 0}
        while time.monotonic() < deadline:
            record = self.db.control_job_state(case)
            if str(record.get("state") or "") == "REGISTERED":
                break
            time.sleep(1.0)
        return record

    def _drain_gate_choreography(
        self,
        case: CasePlan,
        materialized: MaterializedCase,
        supervisor: ProcessSupervisor,
        variables: dict[str, str],
    ) -> None:
        """E06：排空门禁三段保持——扫描停 / 下载停 / 注册停，摘标记即恢复。

        阶段一（标记先于曝光立起）：排空期间不得入账 + 扫描跳过日志，
        完全确定。阶段二：入账瞬间重立标记抢在下载领取前——DISCOVERED
        即可领取，若领取先到则属在途收尾（13.3 允许），只记录竞态不判负，
        跳过日志断言保持硬性（标记保持 8s × 下载 1s 节拍必有多轮跳过）。
        阶段三：PARSED 的静默窗口（1s）给了确定性余量，0.05s 轮询立标记
        后注册角色不可能领取，状态必须停在 PARSED。
        """
        marker = self._drain_marker(variables)
        log_dir = getattr(supervisor, "log_dir", None)
        log_path = Path(log_dir) / "stdout.log" if log_dir else None
        if log_path is None:
            raise RuntimeError("E06 需要 JAR 日志文件来取证排空跳过日志")
        hold = float(case.fault.get("drainHoldSeconds", 8))
        phases: list[dict] = []
        evidence = materialized.case_root / "events" / "drain-gate.json"
        offset = log_path.stat().st_size if log_path.is_file() else 0
        try:
            # 阶段一：排空期间发现层不得入账
            deadline = time.monotonic() + hold
            while time.monotonic() < deadline:
                if self.db.current_job(case) is not None:
                    raise RuntimeError("排空期间发现层仍入账了新检查（扫描门禁失效）")
                time.sleep(0.5)
            chunk, offset = self._read_log_since(log_path, offset)
            if "排空中，本轮跳过 FTP 发现扫描" not in chunk:
                raise RuntimeError("排空期间未见『排空中，本轮跳过 FTP 发现扫描』日志")
            phases.append({"phase": "scan-hold", "jobCreated": False, "skipLog": True})
            marker.unlink()

            # 阶段二：入账即重立标记，观察下载领取被门禁拦住
            job = None
            deadline = time.monotonic() + max(hold * 4, 30.0)
            while time.monotonic() < deadline:
                job = self.db.current_job(case)
                if job is not None:
                    break
                time.sleep(0.05)
            if job is None:
                raise TimeoutError("E06 释放排空后未观察到发现层入账")
            marker.touch()
            claim_race = False
            deadline = time.monotonic() + hold
            while time.monotonic() < deadline:
                current = self.db.current_job(case)
                if current is not None and (
                    current.get("claim_token")
                    or str(current.get("state")) not in {"DISCOVERED", "OBSERVING", "READY"}
                ):
                    claim_race = True
                time.sleep(0.5)
            chunk, offset = self._read_log_since(log_path, offset)
            if "排空中，本轮跳过下载领取" not in chunk:
                raise RuntimeError("排空期间未见『排空中，本轮跳过下载领取』日志")
            phases.append({
                "phase": "download-hold", "skipLog": True, "claimRace": claim_race,
            })
            marker.unlink()

            # 阶段三：PARSED 静默窗口内立标记，注册领取必须被拦住
            parsed = False
            deadline = time.monotonic() + max(hold * 8, 90.0)
            while time.monotonic() < deadline:
                if self.db.current_state(case) == "PARSED":
                    parsed = True
                    break
                time.sleep(0.05)
            if not parsed:
                raise TimeoutError("E06 未在预算内观察到 PARSED（含下载竞态重跑窗口）")
            marker.touch()
            states: set[str] = set()
            deadline = time.monotonic() + hold
            while time.monotonic() < deadline:
                states.add(str(self.db.current_state(case)))
                time.sleep(0.5)
            chunk, _ = self._read_log_since(log_path, offset)
            if "排空中，本轮跳过注册领取" not in chunk:
                raise RuntimeError("排空期间未见『排空中，本轮跳过注册领取』日志")
            progressed = sorted(state for state in states if state and state != "PARSED")
            if progressed:
                raise RuntimeError(f"排空期间注册角色推进了台账: {progressed}")
            phases.append({"phase": "registration-hold", "skipLog": True, "statesStayed": "PARSED"})
            marker.unlink()
        finally:
            marker.unlink(missing_ok=True)
            evidence.parent.mkdir(parents=True, exist_ok=True)
            evidence.write_text(json.dumps({
                "holdSeconds": hold, "phases": phases,
            }, ensure_ascii=False, indent=2), encoding="utf-8")

    def _watch_toctou_and_plant(self, case: CasePlan, materialized: MaterializedCase) -> None:
        """Plant the TOCTOU conflict on observed download activity, not wall clock.

        The retired hook slept releaseAfterCycles x cycle_seconds after case
        start and lost every small case in run 1787786780: the application
        finished publishing inside the delay and the hook's open("xb") hit
        FileExistsError. The application downloads into
        final/<transport_key>/.sync-staging/<exam>_<pk>/dl-*/ and then
        publishes in a per-file rename burst. Watching the staging root fires
        before the burst begins, so planting the first expected file is
        deterministic; catching the burst mid-flight (first expected file
        exists, staging already gone) remains as a fallback that plants the
        first file the burst has not reached yet. Either way the contract the
        passing runs established holds: payload bytes sit in the target before
        the publisher reaches it, and must survive untouched.
        """
        event_root = materialized.case_root / "events" / "toctou"
        expected = materialized.expected_final_manifest
        if not expected:
            raise RuntimeError("toctou fault has no expected files to protect")
        transport_key = "xxx11" if case.hospital_profile.startswith("xxx11") else case.hospital_profile
        staging_root = materialized.final_root / transport_key / ".sync-staging"
        first_path = materialized.final_root / expected[0].relative_path
        first_payload = bytes(
            byte ^ 0xA5
            for byte in (materialized.expected_final_root / expected[0].relative_path).read_bytes()
        )
        deadline = time.monotonic() + min(self._deadline_seconds(case), 180.0)
        while time.monotonic() < deadline:
            burst_started = first_path.exists()
            downloading = staging_root.is_dir() and any(staging_root.iterdir())
            if burst_started or downloading:
                break
            time.sleep(0.002)
        else:
            raise RuntimeError("toctou watcher timed out without any download activity")
        for entry in expected:
            path = materialized.final_root / entry.relative_path
            payload = first_payload if entry is expected[0] else bytes(
                byte ^ 0xA5
                for byte in (materialized.expected_final_root / entry.relative_path).read_bytes()
            )
            path.parent.mkdir(parents=True, exist_ok=True)
            try:
                with path.open("xb") as handle:
                    handle.write(payload)
            except FileExistsError:
                continue
            write_manifest(
                [FileEntry(entry.relative_path, len(payload), hashlib.sha256(payload).hexdigest())],
                event_root / "protection-manifest.json",
            )
            (event_root / "armed.json").write_text(
                json.dumps({"relative": entry.relative_path, "plantedAt": time.time()}, ensure_ascii=False),
                encoding="utf-8",
            )
            return
        raise RuntimeError("toctou watcher found no unpublished expected file to plant")

    @staticmethod
    def _has_stale_staging_residue(materialized: MaterializedCase) -> bool:
        for scope in materialized.final_case_roots:
            if ".sync-staging" not in scope.parts:
                continue
            root = materialized.final_root / scope
            if root.exists() and any(path.is_file() for path in root.rglob("*")):
                return True
        return False

    def _configure_ftp_transfer_fault(
        self,
        case: CasePlan,
        materialized: MaterializedCase,
        variables: dict[str, str],
    ) -> None:
        source_files = sorted(materialized.source_manifest, key=lambda item: item.relative_path)
        if not source_files:
            return
        index = int(case.fault.get("fileIndex", 0)) % len(source_files)
        payload = {
            "enabled": True,
            "caseId": case.case_id,
            "targetRelative": source_files[index].relative_path,
            "progressPercent": int(case.fault.get("progressPercent", 50)),
            "remainingFailures": 1,
            "triggeredCount": 0,
        }
        path = Path(variables["ftpFaultControl"])
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(json.dumps(payload, ensure_ascii=False, indent=2), encoding="utf-8")

    @staticmethod
    def _configure_ftp_auth_fault(variables: dict[str, str]) -> None:
        path = Path(variables["ftpFaultControl"])
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(json.dumps({
            "enabled": True,
            "mode": "auth-reject",
            "username": "localtest",
            "authFailureTriggeredCount": 0,
        }, ensure_ascii=False, indent=2), encoding="utf-8")

    @staticmethod
    def _clear_ftp_fault(variables: dict[str, str]) -> None:
        path = Path(variables["ftpFaultControl"])
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(json.dumps({"enabled": False}, indent=2), encoding="utf-8")

    def _verify_fault_injection(
        self,
        case: CasePlan,
        materialized: MaterializedCase,
        variables: dict[str, str],
    ) -> list[str]:
        if case.family_id == "E14":
            path = materialized.case_root / "events" / "append-arrival" / "fault-observed.json"
            if not path.is_file():
                return ["E14 FTP RETR 故障命中证据缺失"]
            observed = json.loads(path.read_text(encoding="utf-8"))
            if int(observed.get("fault", {}).get("retrFailureTriggeredCount", 0)) < 1:
                return ["E14 FTP RETR 故障未实际命中新文件，不能验收退避"]
        if case.family_id == "B02":
            path = Path(variables["ftpFaultControl"])
            if not path.is_file():
                return ["FTP transfer reset was not configured"]
            data = json.loads(path.read_text(encoding="utf-8"))
            if int(data.get("triggeredCount", 0)) < 1:
                return [
                    "FTP transfer reset was not injected at the configured file/progress point: "
                    f"file={data.get('targetRelative')}, progress={data.get('progressPercent')}%, "
                    f"claimed={int(data.get('claimedCount', 0))}"
                ]
        if case.family_id == "D02":
            if not (materialized.case_root / "events" / "toctou" / "armed.json").is_file():
                return ["TOCTOU conflict file was never planted (no publish activity observed)"]
        if case.family_id == "C02":
            path = Path(variables["ftpFaultControl"])
            if not path.is_file():
                return ["FTP authentication failure was not configured"]
            data = json.loads(path.read_text(encoding="utf-8"))
            if int(data.get("authFailureTriggeredCount", 0)) < 1:
                return ["FTP 530 authentication failure was not observed"]
        if case.family_id in {"B08", "D03"}:
            event = materialized.case_root / "events" / "crash-phase.json"
            if not event.is_file():
                return [f"process crash phase was not observed: {case.fault.get('phase')}"]
        if case.family_id == "D04":
            event = materialized.case_root / "events" / "postcommit-crash.json"
            if not event.is_file():
                return ["Oracle committed/REGISTERING window was not observed"]
        if case.family_id == "D14":
            if self.db.count_visibility_corruption(case) < 1:
                return ["visibility corruption trigger never fired (no drifted image360 row)"]
        if case.family_id == "D08":
            event = Path(variables["workRoot"]) / "external-hang-event.json"
            if not event.is_file():
                return ["accepted-but-nonresponsive external endpoint was not started"]
            data = json.loads(event.read_text(encoding="utf-8"))
            if int(data.get("acceptedCount", 0)) < 1:
                return ["tested application did not connect to the nonresponsive endpoint"]
        if case.family_id == "A10" and not (
            case.initial.get("stockAdoptVariant")
            or case.initial.get("stagedTerminalVariant")
            or case.initial.get("registeringDefense")
        ):
            if not (materialized.case_root / "events" / "ledger-reset.json").is_file():
                return ["A10 manual ledger reset/revive was never executed"]
        if case.family_id == "A11":
            if not (materialized.case_root / "events" / "append-arrival" / "pending-seeded.json").is_file():
                return ["A11 PENDING 悬行夹具未完成"]
        if case.family_id == "E06":
            if not (materialized.case_root / "events" / "drain-gate.json").is_file():
                return ["E06 排空门禁三段动作未完成（drain-gate.json 证据缺失）"]
        if case.family_id == "E08":
            if not (materialized.case_root / "events" / "unknown-below-watermark.json").is_file():
                return ["E08 未完成水位以下未知目录曝光"]
        if case.family_id == "E09":
            evidence = materialized.case_root / "events" / "same-path-mutation" / "observed.json"
            if not evidence.is_file():
                return ["E09 同路径不同内容替换未完成"]
            data = json.loads(evidence.read_text(encoding="utf-8"))
            if data.get("observedSha256") != data.get("mutatedSha256"):
                return ["E09 源端未观测到替换后的内容"]
            if data.get("originalSha256") == data.get("mutatedSha256"):
                return ["E09 替换内容与原内容相同，故障无效"]
            if int(data.get("originalSize", -1)) == int(data.get("mutatedSize", -1)):
                return ["E09 替换文件大小未变化，未覆盖 size 变化语义"]
        return []

    def _restart_at_phase(
        self,
        supervisor: ProcessSupervisor,
        case: CasePlan,
        materialized: MaterializedCase,
    ) -> None:
        phase = str(case.fault.get("phase", "transfer"))
        deadline = time.monotonic() + self.config.deadline_for(case.deadline_class) / 2
        observed: Path | None = None
        while time.monotonic() < deadline:
            if phase == "transfer":
                observed = next(materialized.final_root.rglob("*.part"), None)
            elif phase == "staged":
                observed = next(materialized.final_root.rglob("*.ready"), None)
            elif phase == "published-file":
                for entry in materialized.expected_final_manifest:
                    candidate = materialized.final_root / entry.relative_path
                    if candidate.is_file():
                        observed = candidate
                        break
            elif phase == "registering":
                if self.db.current_state(case) == "REGISTERING":
                    observed = materialized.case_root / "events" / "registering.state"
            else:
                raise ValueError(f"unsupported crash phase: {phase}")
            if observed is not None:
                supervisor.crash()
                event = materialized.case_root / "events" / "crash-phase.json"
                event.parent.mkdir(parents=True, exist_ok=True)
                event.write_text(json.dumps({
                    "phase": phase,
                    "observedPath": str(observed),
                    "crashedAt": time.time(),
                }, ensure_ascii=False, indent=2), encoding="utf-8")
                supervisor.start()
                return
            time.sleep(0.01)
        raise TimeoutError(f"crash phase was not observed before deadline: {phase}")

    def _postcommit_restart(
        self,
        supervisor: ProcessSupervisor,
        case: CasePlan,
        materialized: MaterializedCase,
    ) -> None:
        deadline = time.monotonic() + self.config.deadline_for(case.deadline_class) / 2
        try:
            while time.monotonic() < deadline:
                snapshot = self.db.collect(case)
                state = str(snapshot.job[0]["state"]) if snapshot.job else None
                if snapshot.oracle_study and snapshot.oracle_series and snapshot.oracle_image and state == "REGISTERING":
                    supervisor.crash()
                    event = materialized.case_root / "events" / "postcommit-crash.json"
                    event.parent.mkdir(parents=True, exist_ok=True)
                    event.write_text(json.dumps({
                        "oracleCommitted": True,
                        "stateAtCrash": state,
                        "crashedAt": time.time(),
                    }, ensure_ascii=False, indent=2), encoding="utf-8")
                    self.db.remove_status3_blocker(case)
                    supervisor.start()
                    return
                time.sleep(0.05)
            raise TimeoutError("Oracle complete row set with REGISTERING job was not observed before deadline")
        finally:
            self.db.remove_status3_blocker(case)

    def _duplicate_engine_window(self, supervisor: ProcessSupervisor, case: CasePlan) -> None:
        time.sleep(self.config.cycle_seconds)
        duplicate_spec = replace(supervisor.spec, startup_seconds=0.5)
        duplicate = ProcessSupervisor(
            duplicate_spec,
            supervisor.log_dir.parent / f"duplicate-{case.case_id}",
        )
        try:
            duplicate.start()
            self._delay(case)
        finally:
            duplicate.terminate()
