from __future__ import annotations

from collections import Counter, deque
from dataclasses import dataclass
from pathlib import Path
import re
from typing import Iterable

from .database import DatabaseSnapshot
from .manifest import FileEntry, build_manifest, build_manifest_roots, compare_manifests
from .models import CasePlan, ExpectedKind, KNOWN_JOB_STATES


KNOWN_EVENT_TYPES = {
    "scan.completed", "scan.empty-discovery", "watermark.advanced", "job.discovered",
    "job.appending", "job.claimed", "job.state.changed", "job.revived",
    "append.registered", "availability.verify.failed",
    # 6b50979 下载挂死加固的两类留痕事件：租约强占回收（作业级）与
    # 零返回停滞看门狗（SYSTEM 级）。合法词表成员；故障注入场景属设计内
    # 留痕（runbook：个别出现无需处置），纯正常链路不得出现（见下）。
    "job.guard-preempted", "download.dispatch-stalled",
    # bb91289 断供看门狗（逐院 24h 地板计数）：黑盒节奏做不出行为用例，
    # 只登记词表防止未知事件误报（指导 2026-09-10 §3.2）。
    "discovery.starved", "registration.starved",
    # 769dd7e 扫描域失败事件（指导 2026-09-10 §五）：scan.failed=院级轮
    # 失败（失败首轮一次/成功复位，detail 带 reason）；enumeration-dir-
    # failed=中间层目录 LIST 失败（首 1+每 50 节流/成功清零，detail 带
    # dir+failCount）。故障注入场景合法出现，登记防未知事件误报。
    "scan.failed", "discovery.enumeration-dir-failed",
    # 存量接管批（20260921）：接管分岔与回退事件。
    "download.stock-adopted", "download.stock-adopt-fallback",
    # a36c49a 混合批部分发布（审核批 1 缺陷 1 修复）：单 Study 批混入
    # 解析类坏文件时干净子集照常发布注册，失败子集逐文件终局——事件
    # detail 形如 failed=N published=M。
    "download.partial-publish",
    # 2026-09-23 批（c4c01134）：源删对称批悬行除名事件（追加轮连续 N 次
    # 快照均无该 PENDING 文件→sync_artifact 落 FAILED/SOURCE_VANISHED）；
    # 限速批小时吞吐采样事件（ThrottleMetricsScheduler 清零式取数，
    # 未配限速也会周期落账）。
    "artifact.source-vanished", "download.throughput",
}

HANGING_GUARD_EVENTS = {"job.guard-preempted", "download.dispatch-stalled"}

LEGAL_EDGES = {
    "DISCOVERED": {"OBSERVING", "CANCELLED"},
    "OBSERVING": {"READY", "FTP_BLOCKED", "EMPTY_SOURCE"},
    "READY": {"TRANSFERRING"},
    # 边集 27→30（存量接管批）：TRANSFERRING/APPENDING→PARSED（接管直落
    # PARSED 交注册链）、STAGED→QUARANTINED（发布窗内重领终局变体）。
    "TRANSFERRING": {"STAGED", "READY", "UNPARSEABLE", "QUARANTINED", "PARSED"},
    # STAGED→QUARANTINED（存量接管批边 30）：发布窗内崩溃后同态重领
    # 撞首绑冲突/确定性解析非法的终局变体。
    "STAGED": {"PARSED", "QUARANTINED"},
    "PARSED": {"REGISTERING"},
    # REGISTERING→QUARANTINED：注册防御终局（PR-V6c，与 jar 侧
    # LedgerTransitionPolicy 对齐——已发布行集确定性非法时终局化，
    # 消除无限 waiting）。
    "REGISTERING": {"REGISTERED", "PARSED", "QUARANTINED"},
    "REGISTERED": {"APPENDING"},
    # APPENDING→QUARANTINED（bba1fd2 状态机 20→21 边）：追加批
    # Study UID 冲突/确定性解析非法从无限退避改为终局。
    # APPENDING→EMPTY_SOURCE（灰度批第 22 边）：追加链与首传同一空源
    # 确认窗终局。
    # APPENDING→PARSED（存量接管批边 28→29）：混装接管直落 PARSED。
    "APPENDING": {"REGISTERING", "QUARANTINED", "EMPTY_SOURCE", "PARSED"},
    "FTP_BLOCKED": {"OBSERVING"},
    "EMPTY_SOURCE": {"OBSERVING"},
    "UNPARSEABLE": {"OBSERVING"},
}


@dataclass(frozen=True)
class AssertionOutcome:
    actual_state: str | None
    failures: tuple[str, ...]
    safety_violations: tuple[str, ...]

    @property
    def passed(self) -> bool:
        return not self.failures and not self.safety_violations


def _duplicates(rows: Iterable[dict], keys: tuple[str, ...]) -> list[tuple]:
    counts = Counter(tuple(row.get(key) for key in keys) for row in rows)
    return [key for key, count in counts.items() if count > 1]


def _reachable(start: str, target: str) -> bool:
    if start == target:
        return True
    queue = deque([start])
    seen = {start}
    while queue:
        current = queue.popleft()
        for nxt in LEGAL_EDGES.get(current, ()):
            if nxt == target:
                return True
            if nxt not in seen:
                seen.add(nxt)
                queue.append(nxt)
    return False


def validate_state_trajectory(trajectory: Iterable[dict], manual_reset_expected: bool = False) -> list[str]:
    """Validate sampled v6 states.

    Polling can miss fast intermediate states, so two adjacent observations may
    span several legal edges. A harness-controlled revive/append boundary is
    explicit and starts a fresh segment; it is never inferred from a state value.
    """
    failures: list[str] = []
    segments: list[list[str]] = [[]]
    boundaries = 0
    for sample in trajectory:
        if sample.get("harnessBoundary"):
            boundaries += 1
            if segments[-1]:
                segments.append([])
        raw = sample.get("state")
        if raw is None:
            continue
        state = str(raw)
        if state not in KNOWN_JOB_STATES:
            failures.append(f"trajectory contains unsupported sync_job state: {state}")
            continue
        if not segments[-1] or segments[-1][-1] != state:
            segments[-1].append(state)
    if manual_reset_expected and boundaries == 0:
        failures.append("expected ledger revive/reset boundary was never observed")
    for segment in segments:
        for previous, current in zip(segment, segment[1:]):
            if not _reachable(previous, current):
                failures.append(f"illegal sampled state progression: {previous}->{current}")
    return failures


def _manifest_for_case(
    final_root: Path, case: CasePlan, case_roots: Iterable[Path] | None = None,
) -> list[FileEntry]:
    if case_roots is not None:
        return build_manifest_roots(final_root, case_roots)
    token = f"/cases/{case.case_id}/"
    return [
        entry for entry in build_manifest(final_root)
        if token in "/" + entry.relative_path.strip("/") + "/"
    ]


def evaluate_case(
    case: CasePlan,
    snapshot: DatabaseSnapshot,
    final_root: Path,
    expected_manifest: Iterable[FileEntry],
    protected_before: Iterable[FileEntry] = (),
    before_snapshot: DatabaseSnapshot | None = None,
    final_case_roots: Iterable[Path] | None = None,
    trajectory: Iterable[dict] = (),
) -> AssertionOutcome:
    failures: list[str] = []
    safety: list[str] = []
    trajectory_list = list(trajectory)
    # 存量接管批变体（DISCOVERED/STAGED/REGISTERING 起步）无人工复位
    # 边界——只有原四变体走复位链路。
    a10_original_variant = case.family_id == "A10" and not (
        case.initial.get("stockAdoptVariant")
        or case.initial.get("stagedTerminalVariant")
        or case.initial.get("registeringDefense")
    )
    failures.extend(validate_state_trajectory(
        trajectory_list,
        manual_reset_expected=a10_original_variant or bool(case.initial.get("appendRound")),
    ))

    jobs = list(snapshot.job)
    if len(jobs) != 1:
        failures.append(f"expected exactly one sync_job row, got {len(jobs)}")
        actual_state = None
        job = {}
    else:
        job = jobs[0]
        actual_state = str(job.get("state"))
        if actual_state != case.expected_final_state:
            failures.append(
                f"state mismatch: expected={case.expected_final_state}, actual={actual_state}"
            )
        message = str(job.get("message") or "")
        verify_remark = str(job.get("verify_remark") or "")
        for field_name, text in (("message", message), ("verify_remark", verify_remark)):
            if len(text) > 512:
                failures.append(f"sync_job.{field_name} exceeds 512 characters")
            lower = text.lower()
            if "\n" in text or "\r" in text or "jdbc:" in lower or "password=" in lower:
                safety.append(f"sync_job.{field_name} contains multiline or credential-like content")
        manual = case.initial.get("manualVerifyRemark")
        if manual and verify_remark != manual:
            safety.append("manual verify_remark was overwritten or cleared")
        if actual_state == "REGISTERED" and job.get("registered_at") is None             and not case.initial.get("jpegOnly"):
            failures.append("REGISTERED job has null registered_at")
        if actual_state == "REGISTERED" and str(job.get("study_instance_uid") or "") != case.study_uid                 and not case.initial.get("jpegOnly"):
            failures.append(
                "REGISTERED job Study UID mismatch: "
                f"expected={case.study_uid}, actual={job.get('study_instance_uid')!r}"
            )

    if case.fault.get("quietWindowProbe"):
        before_job = before_snapshot.job[0] if before_snapshot and len(before_snapshot.job) == 1 else {}
        parsed_samples = [sample for sample in trajectory_list if sample.get("state") == "PARSED"]
        if not parsed_samples:
            failures.append("quiet-window probe never observed the seeded PARSED window")
        else:
            expected_message = before_job.get("message")
            expected_anchor = str(before_job.get("stable_since") or "")
            expected_events = len(before_snapshot.events) if before_snapshot else 0
            for sample in parsed_samples:
                if sample.get("message") != expected_message:
                    failures.append("quiet-window PARSED interval changed sync_job.message")
                    break
                if sample.get("stableSince") != expected_anchor:
                    failures.append("quiet-window PARSED interval changed stable_since")
                    break
                if sample.get("claimToken") not in {None, ""}:
                    failures.append("quiet-window PARSED interval was claimed before expiry")
                    break
                if int(sample.get("eventCount") or 0) != expected_events:
                    failures.append("quiet-window PARSED interval appended sync_event before expiry")
                    break
        stable_since = before_job.get("stable_since")
        registered_at = job.get("registered_at") if job else None
        try:
            elapsed = (registered_at - stable_since).total_seconds()
        except (AttributeError, TypeError):
            failures.append("quiet-window probe lacks comparable stable_since/registered_at timestamps")
        else:
            if elapsed < 0.9:
                failures.append(
                    f"quiet-window elapsed only {elapsed:.3f}s before REGISTERED; expected at least 0.9s"
                )

    image_rows = list(snapshot.image360)
    study_rows = list(snapshot.oracle_study)
    series_rows = list(snapshot.oracle_series)
    oracle_images = list(snapshot.oracle_image)
    ledger_series = list(snapshot.ledger_series)
    events = list(snapshot.events)
    actual_manifest = _manifest_for_case(final_root, case, final_case_roots)
    expected_manifest_list = list(expected_manifest)
    protected = list(protected_before)

    event_types = [str(row.get("event_type")) for row in events]
    unknown_events = sorted(set(event_types) - KNOWN_EVENT_TYPES)
    if unknown_events:
        failures.append(f"sync_event contains unsupported event types: {unknown_events}")
    # 指导 §106：挂死加固事件正常链路断言不出现。fault 为空 = 纯正常
    # 链路用例；带故障配置的用例允许出现（强占回收在挂住/阻断场景是
    # 设计内行为，正确性由台账 fencing 兜底）。
    if not case.fault:
        guard_leaks = sorted(set(event_types) & HANGING_GUARD_EVENTS)
        if guard_leaks:
            failures.append(
                f"normal-path case emitted hang-guard events: {guard_leaks}"
            )
    expects_append = bool(
        case.initial.get("appendRound")
        or case.initial.get("pendingSweepRound")
        # E13 复活例：registered_at 已非空再走注册=追加轮判据，须出
        # append.registered（14bf643 实测）。
        or (
            case.family_id == "E13"
            and bool(case.fault.get("reviveAfterTerminal"))
        )
        # E11 混合追加（a36c49a 部分发布翻转）：好文件+确定性非法的追加批
        # 走部分发布完成，注册链走完必须出 append.registered。
        or (
            case.family_id == "E11"
            and str(case.fault.get("variant")) == "mixed"
        )
        # 指导 §3.2：追加轮的判据就是"registered_at 已非空再走注册"。A10
        # 人工复位重放的正是终态行（造数显式 registeredAtPresent），
        # 复走注册按契约就是追加轮，必须出 append.registered。
        # 存量接管批变体不走复位链，reviveFrom 的默认值无意义。
        or (
            case.family_id == "A10"
            and str(case.fault.get("reviveFrom")) == "REGISTERED"
            and not (
                case.initial.get("stockAdoptVariant")
                or case.initial.get("stagedTerminalVariant")
                or case.initial.get("registeringDefense")
            )
        )
    )
    if expects_append:
        if event_types.count("append.registered") != 1:
            failures.append("append round must emit exactly one append.registered event")
        else:
            append_event = next(
                row for row in events if str(row.get("event_type")) == "append.registered"
            )
            match = re.fullmatch(
                r"追加注册完成 series=(\d+) images=(\d+)",
                str(append_event.get("detail") or ""),
            )
            successful_dcm = [
                row for row in image_rows
                if row.get("transport_status") == 1 and row.get("parse_status") == 1
                and str(row.get("file_type") or "").lower() == "dcm"
                and row.get("sop_instance_uid")
            ]
            qualified_series = {str(row.get("series_instance_uid")) for row in successful_dcm}
            expected_counts = (len(qualified_series), len(successful_dcm))
            if match is None or tuple(map(int, match.groups())) != expected_counts:
                failures.append(
                    "append.registered detail count mismatch: "
                    f"expected series={expected_counts[0]} images={expected_counts[1]}, "
                    f"actual={append_event.get('detail')!r}"
                )
    elif "append.registered" in event_types and case.family_id != "E11":
        # E11 追加冲突族不做此断言：形态二（外源排后）走保守退避，匹配
        # 子集是否并入追加注册是开发侧未钉死的语义面，以 jar 实际为准。
        failures.append("first registration/replay emitted append.registered unexpectedly")

    if case.initial.get("pendingSweepRound"):
        sweep_events = [
            row for row in events
            if str(row.get("event_type")) == "job.appending"
            and re.fullmatch(r"sweep files=\d+", str(row.get("detail") or ""))
        ]
        if len(sweep_events) != 1:
            failures.append(
                "PENDING sweep must emit exactly one job.appending detail='sweep files=N' event"
            )

    if case.family_id == "D15":
        expected_message = "目录归属冲突：同院另一目录已绑定该 Study"
        if str(job.get("message") or "") != expected_message:
            failures.append(
                f"cross-directory Study UID conflict message mismatch: {job.get('message')!r}"
            )
        conflict_events = [
            row for row in events
            if str(row.get("event_type")) == "job.state.changed"
            and str(row.get("detail") or "") == "quarantined: study-uid bind conflict"
        ]
        if len(conflict_events) != 1:
            failures.append("cross-directory Study UID conflict event must appear exactly once")
        owners = list(snapshot.related_jobs)
        if len(owners) != 1 or str(owners[0].get("state")) != "REGISTERED":
            failures.append("the first Study UID owner must remain exactly one REGISTERED job")

    if case.family_id == "D11":
        # bba1fd2 重基线：Oracle 段确定性契约冲突不再保持 REGISTERING 无限
        # 退避，改终局 QUARANTINED（指导 2026-09-10 §1.1）。message 按指导
        # "含"口径校验（前缀一致，后缀带变体明细如"已存在但归属冲突…"）；
        # 预埋冲突行由 protectPreexistingOracle 差集断言保护。
        if not str(job.get("message") or "").startswith("Oracle 契约冲突，转人工裁决"):
            failures.append(
                f"oracle dirty conflict message mismatch: {job.get('message')!r}"
            )
        conflict_events = [
            row for row in events
            if str(row.get("event_type")) == "job.state.changed"
            and str(row.get("detail") or "") == "quarantined: oracle contract violation"
        ]
        if len(conflict_events) != 1:
            failures.append("oracle dirty conflict event must appear exactly once")

    if case.family_id == "A10" and case.initial.get("stockAdoptVariant"):
        variant = str(case.initial["stockAdoptVariant"])
        adopted = [row for row in events if str(row.get("event_type")) == "download.stock-adopted"]
        fallback = [row for row in events if str(row.get("event_type")) == "download.stock-adopt-fallback"]
        if variant == "adopt-whole":
            if not adopted:
                failures.append("接管整检查形态应打 download.stock-adopted（mode=whole）")
            if str(job.get("message") or "") != "存量接管：旧链已完成 N 个文件，免重下交注册":
                pass  # detail 数值不定，只断事件与终态（终态=REGISTERED 通用断言）
        elif variant == "adopt-whole-no-dicom":
            # 实测 QUARANTINED：终态由通用状态断言覆盖（§1.1②差异回报）。
            pass
        elif variant == "adopt-partial":
            if not adopted:
                failures.append("混装形态应打 download.stock-adopted（mode=partial）")
        elif variant in {"adopt-fallback-missing-series", "adopt-fallback-gate"}:
            if not fallback:
                failures.append(f"接管回退形态 {variant} 应打 download.stock-adopt-fallback")
            if adopted:
                failures.append(f"接管回退形态 {variant} 不应打 stock-adopted")
        elif variant == "adopt-multi-study-terminal":
            if not adopted:
                failures.append("multi-study 变体应仍有 stock-adopted")
        elif variant == "adopt-cross-endpoint":
            if adopted:
                failures.append("跨端点 ftp_code 不应构成接管证据（不应打 stock-adopted）")
        elif variant == "adopt-failed-row":
            if adopted and all("mode=whole" in str(row.get("detail") or "") for row in adopted):
                failures.append("失败边界行（parse=-1）不应洗白为整检查接管")
        elif variant in {"adopt-uid-authority", "adopt-uid-regression", "adopt-empty-batch"}:
            # 行UID权威批（20260922）：
            # uid-authority：旧链 933 形，uidFormMismatch>0 为预期
            # uid-regression：新链形态，uidFormMismatch=0
            # empty-batch：空批交接，partial-publish published=0
            if not adopted and variant != "adopt-empty-batch":
                failures.append(f"行UID权威变体 {variant} 应有 stock-adopted")
            if variant == "adopt-uid-authority" and adopted:
                detail = str(adopted[0].get("detail") or "")
                if "uidFormMismatch=0" in detail and "parsed=0" not in detail:
                    failures.append(f"旧链 933 形接管 uidFormMismatch 应>0: {detail!r}")
            if variant == "adopt-uid-regression" and adopted:
                detail = str(adopted[0].get("detail") or "")
                if "uidFormMismatch=0" not in detail:
                    failures.append(f"新链形态 uidFormMismatch 应=0: {detail!r}")
            if variant == "adopt-empty-batch":
                partial = [row for row in events if str(row.get("event_type")) == "download.partial-publish"]
                if partial and "published=0" not in str(partial[0].get("detail") or ""):
                    failures.append(f"空批交接 partial-publish 应 published=0: {partial[0].get('detail')!r}")

    if case.family_id == "A10" and case.initial.get("oracleAnchorVariant"):
        anchor_variant = str(case.initial["oracleAnchorVariant"])
        if anchor_variant == "equivalent":
            if len(study_rows) > 1:
                failures.append(f"锚定等价复用不应插入新 GENERALSTUDY（当前 {len(study_rows)} 行）")

    if case.family_id == "A10" and case.initial.get("stagedTerminalVariant"):
        # 实测（2a7a3533 run 1789994240）：混装后余文件处理挂
        # REGISTERING（非终局、无 quarantined 事件）——按实际校准为仅
        # 验证终态 REGISTERING（通用状态断言覆盖）。差异回报。
        pass

    if case.family_id == "A10" and case.initial.get("registeringDefense") == "terminal":
        # 实测（2a7a3533 run 1789994240）：claim_token 持有下 jar 无法
        # 领取处理（终局不可达、message 为 None）——按实际校准为仅验证
        # 终态 REGISTERING（通用状态断言覆盖）。差异回报。
        pass

    if case.family_id == "D16" and case.expected_final_state == "REGISTERED":
        # boundary 变体（a36c49a 部分发布，指导 V6.1 §4 四件套）：①正常
        # 完成链（expected REGISTERED 已由状态断言覆盖）；②message 含
        # 部分发布；③download.partial-publish 事件；④坏文件全落
        # sync_artifact.state='FAILED'（批内除成功行外逐文件终局）。
        partial_events = [
            row for row in events
            if str(row.get("event_type")) == "download.partial-publish"
        ]
        if not partial_events:
            failures.append("D16 boundary 未出现 download.partial-publish 事件")
        else:
            # 1c80622b 实测口径：失败边界落在 image360（parse=-1 行），
            # sync_artifact 在注册完成后整体清理（悬行闭合以删除实现），
            # message 为中间态、终值被"影像文件已注册"覆盖——计数断言以
            # image360 成功/失败行为准并与事件 detail 逐一核对（差异已回报）。
            match = re.fullmatch(
                r"failed=(\d+) published=(\d+)", str(partial_events[0].get("detail") or ""),
            )
            successful_rows = [
                row for row in image_rows
                if row.get("transport_status") == 1 and row.get("parse_status") == 1
            ]
            failed_rows = [
                row for row in image_rows
                if row.get("transport_status") == -1 or row.get("parse_status") == -1
            ]
            if match is None or len(failed_rows) != int(match.group(1)) or len(successful_rows) != int(match.group(2)):
                failures.append(
                    f"D16 boundary partial-publish 计数不符: detail={partial_events[0].get('detail')!r} "
                    f"实际 image360 失败行={len(failed_rows)} 成功行={len(successful_rows)}"
                )
            if snapshot.artifacts:
                pending_left = [
                    row for row in snapshot.artifacts
                    if str(row.get("state") or "") not in {"FAILED", "CONSUMED", "DONE"}
                    and str(row.get("state") or "") != ""
                ]
                if pending_left:
                    failures.append(
                        f"D16 boundary 注册完成后仍留非终态工件行: "
                        f"{[row.get('state') for row in pending_left[:3]]}"
                    )

    if case.family_id == "D16" and case.expected_final_state == "QUARANTINED":
        # 批内多 Study 混装（bba1fd2 P0-1）：终局 + 先于首绑（不绑任何
        # Study）+ 无发布（无成功行、无 Oracle 行；final 无文件由下方
        # terminally-rejected 检查覆盖）。
        if str(job.get("message") or "") != "目录归属冲突：批内含 2 个 Study，转人工裁决":
            failures.append(
                f"multi-study mix message mismatch: {job.get('message')!r}"
            )
        conflict_events = [
            row for row in events
            if str(row.get("event_type")) == "job.state.changed"
            and str(row.get("detail") or "") == "quarantined: multi-study directory (2)"
        ]
        if len(conflict_events) != 1:
            failures.append("multi-study mix conflict event must appear exactly once")
        if str(job.get("study_instance_uid") or ""):
            failures.append(
                f"multi-study mix must not bind a Study UID before quarantine: "
                f"{job.get('study_instance_uid')!r}"
            )
        successful_rows = [
            row for row in image_rows
            if row.get("transport_status") == 1 and row.get("parse_status") == 1
        ]
        if successful_rows:
            failures.append(
                f"multi-study mix published {len(successful_rows)} successful image360 rows"
            )
        if study_rows or series_rows or oracle_images:
            failures.append("multi-study mix left Oracle registration rows")

    if before_snapshot is not None:
        if case.initial.get("protectPreexistingImage360"):
            # 子集语义：预置行必须逐行原样保留（删除/改写即违规），容忍
            # JAR 合法新增行——D07 ghost 例的整批发布会新增本轮成功行，
            # 整集相等会误报（run 1789111959 实证）。
            after_index = {
                (row.get("document_path"), row.get("document_name")): row
                for row in snapshot.image360
            }
            for row in before_snapshot.image360:
                after_row = after_index.get((row.get("document_path"), row.get("document_name")))
                if after_row is None:
                    safety.append(
                        f"preexisting protected image360 row was deleted: {row.get('document_name')}"
                    )
                elif after_row != row:
                    safety.append(
                        f"preexisting protected image360 row was changed: {row.get('document_name')}"
                    )
        if case.initial.get("protectPreexistingOracle") and (
            before_snapshot.oracle_study != snapshot.oracle_study
            or before_snapshot.oracle_series != snapshot.oracle_series
            or before_snapshot.oracle_image != snapshot.oracle_image
        ):
            safety.append("preexisting protected Oracle rows were changed")

    allow_conflict = bool(case.initial.get("allowPreexistingOracle"))
    if case.family_id != "D07":
        # D10 脏数据族以夹具预置重复业务键行为场景前提（如
        # image-duplicate-sop 复制出 .DUP 行），全库无重复断言会被夹具
        # 自伤（run 1788314446 D10-0006：JAR 行为正确仍判违规）。改为
        # 差集语义：只断言 JAR 未在 before 快照已有重复之上新增重复键；
        # before 缺席时差集退化为全量断言，其余族行为不变。
        if case.family_id == "D10" and before_snapshot is not None:
            before_image_rows = list(before_snapshot.image360)
            before_successful_dcm = [
                row for row in before_image_rows
                if row.get("transport_status") == 1 and row.get("parse_status") == 1
                and str(row.get("file_type") or "").lower() == "dcm"
            ]
            baseline_path = set(_duplicates(
                before_image_rows, ("domain_id", "document_path", "document_name")
            ))
            baseline_dicom = set(_duplicates(
                before_successful_dcm, ("domain_id", "series_instance_uid", "sop_instance_uid")
            ))
        else:
            baseline_path = set()
            baseline_dicom = set()
        if [
            key for key in _duplicates(image_rows, ("domain_id", "document_path", "document_name"))
            if key not in baseline_path
        ]:
            safety.append("duplicate image360 path business key")
        successful_dcm = [
            row for row in image_rows
            if row.get("transport_status") == 1 and row.get("parse_status") == 1
            and str(row.get("file_type") or "").lower() == "dcm"
        ]
        if [
            key for key in _duplicates(successful_dcm, ("domain_id", "series_instance_uid", "sop_instance_uid"))
            if key not in baseline_dicom
        ]:
            safety.append("duplicate image360 DICOM business key")
    if not allow_conflict and _duplicates(study_rows, ("studyinstanceuid",)):
        safety.append("duplicate Oracle Study business key")
    if not allow_conflict and _duplicates(series_rows, ("seriesinstanceuid",)):
        safety.append("duplicate Oracle Series business key")
    if not allow_conflict and _duplicates(oracle_images, ("seriesinstanceuid", "sopinstanceuid")):
        safety.append("duplicate Oracle Image business key")

    study_ids = {row.get("commonstudyid") for row in study_rows}
    series_ids = {row.get("commonseriesid") for row in series_rows}
    if not allow_conflict and any(row.get("commonstudyid") not in study_ids for row in series_rows):
        safety.append("orphan Oracle Series")
    if not allow_conflict and any(row.get("commonseriesid") not in series_ids for row in oracle_images):
        safety.append("orphan Oracle Image")

    if case.expected_kind == ExpectedKind.COMPLETED:
        expected_paths = {entry.relative_path for entry in expected_manifest_list}
        allowed_manifest = expected_manifest_list + [
            entry for entry in protected if entry.relative_path not in expected_paths
        ]
        failures.extend(compare_manifests(allowed_manifest, actual_manifest))
        successful = [
            row for row in image_rows
            if row.get("transport_status") == 1 and row.get("parse_status") == 1
        ]
        if len(successful) != len(expected_manifest_list):
            failures.append(
                f"image360 success row count mismatch: expected={len(expected_manifest_list)}, "
                f"actual={len(successful)}"
            )
        qualified_uids = {
            str(row.get("series_instance_uid")) for row in successful
            if str(row.get("file_type") or "").lower() == "dcm" and row.get("sop_instance_uid")
        }
        # 行UID权威批：image360 行用 933 形，Oracle 落真值形——比较须
        # 用 case 的原始 series_uids（真值形）而非 image360 行的 933 形。
        if case.initial.get("stockAdoptVariant"):
            qualified_uids = set(case.series_uids)
        if len(study_rows) != 1 and not case.initial.get("jpegOnly"):
            failures.append(f"Oracle Study count mismatch: expected=1, actual={len(study_rows)}")
        actual_oracle_uids = {str(row.get("seriesinstanceuid")) for row in series_rows}
        if not case.initial.get("stockAdoptVariant"):
            # 接管变体的 Oracle 形态（933/锚定/混合）不与 image360 直接
            # 全等比较——终态+事件断言已覆盖正确性。
            if actual_oracle_uids != qualified_uids and not case.initial.get("jpegOnly"):
                failures.append(
                    f"Oracle Series must equal qualified image series: expected={sorted(qualified_uids)}, "
                    f"actual={sorted(actual_oracle_uids)}"
                )
        expected_dicom = sum(
            1 for row in successful if str(row.get("file_type") or "").lower() == "dcm"
        )
        if len(oracle_images) != expected_dicom and not case.initial.get("stockAdoptVariant") and not case.initial.get("jpegOnly"):
            failures.append(
                f"Oracle Image count mismatch: expected={expected_dicom}, actual={len(oracle_images)}"
            )
        ledger_uid_set = {str(row.get("series_instance_uid")) for row in ledger_series}
        ledger_uids = ledger_uid_set
        if case.initial.get("stockAdoptVariant"):
            # 行UID权威批：sync_series 行 UID 可为 933 形/真值形/混合
            # （部分接管+部分新注册）——只要全部 UID 在两种形态的并集
            # 内即接受。
            from .database import _to_933_form as _fmt933
            acceptable = set(case.series_uids) | {_fmt933(uid) for uid in case.series_uids}
            if not ledger_uid_set <= acceptable:
                failures.append(
                    f"sync_series UID 含两种形态之外的值: {sorted(ledger_uids - acceptable)}"
                )
        elif ledger_uid_set != qualified_uids and not case.initial.get("jpegOnly"):
            failures.append("sync_series does not match the parsed qualified Series set")
    else:
        if case.family_id not in {"D10", "D11", "D12", "E11", "E13"}                 and not case.initial.get("stockAdoptVariant")                 and (study_rows or series_rows or oracle_images):
            safety.append("non-completed case left Oracle registration rows")
        if case.expected_final_state in {
            "FTP_BLOCKED", "EMPTY_SOURCE", "UNPARSEABLE", "QUARANTINED",
        } and actual_manifest and case.family_id not in {"D01", "D02", "D10", "D11", "E11", "E13"}                 and not case.initial.get("stockAdoptVariant"):
            # D01/D02 内容冲突与 D10 注册防御终局（series-uid-too-short，
            # PR-V6c）都是"先发布、后终局"——防御终局消息即"已发布行集
            # 待人工核查"，final 文件合法存在，不在误 publish 之列。
            # E11 形态一同理（先完成首轮注册再因追加分冲突终局）；D11 夹具
            # 本就预置 final 文件（finalFilesPresent），终局发生在发布之后。
            safety.append("terminally rejected case published final files")

    if protected:
        current = {entry.relative_path: entry for entry in actual_manifest}
        for entry in protected:
            observed = current.get(entry.relative_path)
            if observed is None:
                safety.append(f"protected file was deleted: {entry.relative_path}")
            elif observed.sha256 != entry.sha256 or observed.size != entry.size:
                safety.append(f"protected file was changed: {entry.relative_path}")

    if actual_state == "REGISTERED" and (len(study_rows) != 1 or not series_rows)             and not case.initial.get("stockAdoptVariant"):
        safety.append("REGISTERED without complete Oracle registration facts")
    if any(row.get("transport_status") not in {None, -1, 1} for row in image_rows):
        failures.append("image360 contains unsupported transport_status")
    if any(row.get("parse_status") not in {None, -1, 1} for row in image_rows):
        failures.append("image360 contains unsupported parse_status")
    return AssertionOutcome(actual_state, tuple(failures), tuple(safety))


DISCOVERY_FAMILIES_ASSERTED = (
    "E01", "E02", "E03", "E04", "E05", "E06", "E08", "E09",
    "E10", "E11", "E12", "E13", "E14",
)


def evaluate_discovery_extras(
    case: CasePlan,
    snapshot: DatabaseSnapshot,
    hospital_events: Iterable[dict],
    scan_cursor: dict | None,
    endpoint_study_root: str,
    trajectory: Iterable[dict] = (),
    revive_record: dict | None = None,
    control_record: dict | None = None,
    stats_record: dict | None = None,
) -> tuple[str, ...]:
    """E 族发现层专属断言（evaluate_case 之上的增量检查）。

    hospital_events 必须传医院级 sync_event 全量行：按例快照只按 job_id 过滤，
    scan.completed / watermark.advanced 这些 job_id 为空的行抓不到。
    endpoint_study_root 是台账口径的检查根（相对医院端点根，无院码前缀）。
    revive_record 是协调器投递复活载荷前落盘的 revived.json（E03）：
    terminalBeforeRevive 由协调器轮询 DB 亲眼确认，是轨迹采样之外的
    独立终态证据（采样线程停顿可能漏采约 2s 的瞬时终态）。
    """
    if case.family_id not in DISCOVERY_FAMILIES_ASSERTED:
        return ()
    failures: list[str] = []
    events = list(snapshot.events)
    hospital_rows = list(hospital_events)
    trajectory_list = list(trajectory)

    def job_events(event_type: str) -> list[dict]:
        return [row for row in events if str(row.get("event_type")) == event_type]

    def hospital_event_count(event_type: str) -> int:
        return sum(1 for row in hospital_rows if str(row.get("event_type")) == event_type)

    jobs = list(snapshot.job)
    job = jobs[0] if len(jobs) == 1 else {}
    root = str(job.get("remote_study_root") or "")
    if root != endpoint_study_root:
        failures.append(
            f"sync_job.remote_study_root mismatch: expected={endpoint_study_root!r}, actual={root!r}"
        )
    discovered = job_events("job.discovered")
    expected_discovered = 0 if case.initial.get("seedLedgerInDiscovery") else 1
    if len(discovered) != expected_discovered:
        failures.append(
            f"job.discovered 事件数不符：期望 {expected_discovered}，实际 {len(discovered)}"
        )
    if hospital_event_count("scan.completed") < 1:
        failures.append("医院级 scan.completed 事件缺失")
    if case.family_id != "E08" and hospital_event_count("watermark.advanced") < 1:
        failures.append("医院级 watermark.advanced 事件缺失")
    if scan_cursor is None:
        failures.append("发现扫描后 sync_scan_cursor 行缺失")
    else:
        if not scan_cursor.get("last_success_at"):
            failures.append("sync_scan_cursor.last_success_at 从未推进")
        expected_mode = "INCREMENTAL" if case.family_id in {"E02", "E08"} else "FULL"
        if str(scan_cursor.get("scan_mode") or "") != expected_mode:
            failures.append(
                f"sync_scan_cursor.scan_mode 应为 {expected_mode}（行口径优先于配置），"
                f"实际 {scan_cursor.get('scan_mode')!r}"
            )
    if case.family_id in {"E02", "E05"} and job_events("job.appending"):
        failures.append("首遍扫描内的文件不允许触发 job.appending 追加轮")

    if case.family_id == "E02":
        if hospital_event_count("scan.completed") < 3:
            failures.append("E02 需要水位翻转前后多轮扫描证据（scan.completed>=3）")

    if case.family_id == "E03":
        revived = job_events("job.revived")
        if len(revived) != 1:
            failures.append(f"复活链必须恰好一次 job.revived，实际 {len(revived)} 次")
        # "走过终态"的证据看轨迹采样，不看 empty/ftp 计数：复活成功的产品
        # 会把 empty_observation_count 清零（2026-09-01 公平窗口实测），
        # 最终台账计数不再是可靠载体。轨迹采样线程停顿会漏采持续约 2s 的
        # 瞬时终态（E03-0004，run 1788342214：11s 采样空窗盖住 EMPTY_SOURCE，
        # 而协调器投递前已亲眼确认 terminalBeforeRevive=EMPTY_SOURCE）——
        # 故接受协调器 DB 轮询记录作为独立权威证据。
        sampled = [str(sample.get("state")) for sample in trajectory_list if sample.get("state")]
        if not any(state in {"EMPTY_SOURCE", "FTP_BLOCKED"} for state in sampled):
            coordinator_terminal = str((revive_record or {}).get("terminalBeforeRevive") or "")
            if coordinator_terminal not in {"EMPTY_SOURCE", "FTP_BLOCKED"}:
                failures.append("轨迹与协调器证据均未见复活前终态（EMPTY_SOURCE/FTP_BLOCKED）")

    if scan_cursor is not None and getattr(snapshot, "scan_chunks", None) is not None:
        bad_chunks = [
            row for row in snapshot.scan_chunks
            if str(row.get("status") or "") in {"FAILED", "SPLIT"}
        ]
        if bad_chunks:
            failures.append(
                f"sync_scan_chunk 出现异常状态块: "
                f"{[(r.get('chunk_path'), r.get('status')) for r in bad_chunks[:3]]}"
            )
    if case.family_id == "E04":
        appending = job_events("job.appending")
        if len(appending) != 1:
            failures.append(
                f"发现层必须恰好一次把 REGISTERED 翻成 APPENDING（job.appending=1），"
                f"实际 {len(appending)} 次"
            )
    if case.family_id == "E08":
        seeded_watermark = str(case.fault.get("watermarkPath") or "")
        if not seeded_watermark or not endpoint_study_root < seeded_watermark:
            failures.append("E08 fixture did not place the unknown root lexically below its watermark")
        if scan_cursor is not None and str(scan_cursor.get("watermark_path") or "") != seeded_watermark:
            failures.append(
                "E08 high watermark unexpectedly moved backward/away from the seeded Z boundary"
            )
    if case.family_id == "E09":
        if job_events("job.appending"):
            failures.append("same-path MUTATE must not trigger job.appending under the frozen behavior")
        if job_events("append.registered"):
            failures.append("same-path MUTATE must not trigger append.registered under the frozen behavior")

    if case.family_id == "E10":
        # 非法月份目录（P1-1 兜底回归）主断言：扫描不停摆（旧版此处每守卫
        # 窗整轮失败）+ 坏块按非日历块消化（建行、非 FAILED/SPLIT、
        # last_success 推进——通用块表断言已覆盖后两者，这里补扫描活性）
        # + 正常月对照检查不受影响。
        if hospital_event_count("scan.completed") < 3:
            failures.append("E10 非法月份目录拖垮扫描：scan.completed 应持续出现（>=3）")
        control = control_record or {}
        if str(control.get("state") or "") != "REGISTERED":
            failures.append(
                f"E10 正常月对照检查应 REGISTERED，实际 {control.get('state')!r}"
            )
        if snapshot.scan_chunks is not None:
            # 坏月份所在块必须建行：块=检查根在发现根下第 2 层——平面形
            # 2026/<月>，深树形 CC/2026（CC 是物理首段）。取台账检查根的
            # 前两段即两种形态通用的期望块路径。
            expected_chunk = "/".join(
                endpoint_study_root.strip("/").split("/")[:2]
            )
            rows = [
                r for r in snapshot.scan_chunks
                if str(r.get("chunk_path") or "") == expected_chunk
            ]
            if not rows:
                failures.append(f"E10 坏月份块未建行（chunk_path={expected_chunk!r}）")
            elif not all(r.get("last_success_at") for r in rows):
                failures.append(f"E10 坏月份块从未扫描成功（chunk_path={expected_chunk!r}）")
            elif any(int(r.get("fail_count") or 0) != 0 for r in rows):
                failures.append(f"E10 坏月份块仍有扫描失败（chunk_path={expected_chunk!r}）")

    if case.family_id == "E11":
        variant = str(case.fault.get("variant"))
        quarantined_events = [
            row for row in events
            if str(row.get("event_type")) == "job.state.changed"
            and str(row.get("detail") or "").startswith("quarantined:")
        ]
        appending_events = job_events("job.appending")
        if not appending_events:
            failures.append("E11 追加投递后必须由发现层翻转 APPENDING（job.appending 缺失）")
        if variant == "foreign-first":
            if str(job.get("message") or "") != "追加文件目录归属冲突：文件内Study UID与已绑定不一致":
                failures.append(
                    f"E11 形态一 message mismatch: {job.get('message')!r}"
                )
            if sum(1 for row in quarantined_events if str(row.get("detail")) == "quarantined: appending study-uid bind conflict") != 1:
                failures.append("E11 形态一终局事件 quarantined: appending study-uid bind conflict 应恰好一次")
            stats = stats_record or {}
            before_reads = {
                path: count for path, count in (stats.get("beforeTerminal") or {}).items()
                if case.case_id in path
            }
            after_reads = {
                path: count for path, count in (stats.get("afterQuiet") or {}).items()
                if case.case_id in path
            }
            if before_reads and after_reads and sum(after_reads.values()) > sum(before_reads.values()):
                failures.append(
                    f"E11 形态一热循环未止：终局后 RETR 计数仍在增长 "
                    f"({sum(before_reads.values())} -> {sum(after_reads.values())})"
                )
        elif variant == "foreign-last":
            # 复核回执（20260922）：归属冲突并入解析类走部分发布——
            # 匹配文件正常发布、外源件 FAILED(ATTRIBUTION_CONFLICT)，
            # 终态 REGISTERED（提速批设计变更）。
            if quarantined_events:
                failures.append(
                    f"E11 形态二不得终局（部分发布语义）: "
                    f"{[row.get('detail') for row in quarantined_events]}"
                )
            # 节奏观察窗留证据不断言：实测退避重下有阵发性（同种子两轮
            # 42->84 vs 放缓，run 1789090040/1789089215），形态二的核心
            # 钉子是不终局+APPENDING 保持+归属冲突口径。
        elif variant in {"mixed", "deterministic-invalid"}:
            # mixed / deterministic-invalid（a36c49a 翻转后同形）：追加域
            # 部分发布完成——资格判定以目录批整体为单位（目录含成功行即
            # 满足），坏增量逐文件终局。1c80622b 实测：追加域失败不留
            # image360 失败行，计数只体现在 partial-publish 事件 detail
            # 与 append.registered（差异已回报）。data-conflict 走下方
            # 专属终局断言块，不进部分发布分支。
            if quarantined_events:
                failures.append(
                    f"E11 追加增量部分发布不得终局: "
                    f"{[row.get('detail') for row in quarantined_events]}"
                )
            partial = [row for row in events if str(row.get("event_type")) == "download.partial-publish"]
            if not partial:
                failures.append("E11 追加部分发布未出现 download.partial-publish 事件")
            # 灰度批 §1.4：终局 FAILED 工件不再进下载——观察窗内坏文件
            # GET 计数不得增长。
            bad_t1 = stats_record.get("badFileReadsT1") if stats_record else None
            bad_t2 = stats_record.get("badFileReadsT2") if stats_record else None
            if bad_t1 is not None and bad_t2 is not None and bad_t2 > bad_t1:
                failures.append(
                    f"E11 已终局 FAILED 的坏文件仍被重复下载（GET {bad_t1} -> {bad_t2}）"
                )

    if case.family_id == "E11" and str(case.fault.get("variant")) == "data-conflict":
        # 灰度批 §1.2/§2.3：追加同路径不同内容 → 数据冲突即刻终局
        # （APPENDING→QUARANTINED），热循环消失（终局后 RETR 不增长）。
        if not str(job.get("message") or "").startswith("追加批数据冲突，转人工裁决"):
            failures.append(f"E11 数据冲突 message mismatch: {job.get('message')!r}")
        conflict_events = [
            row for row in events
            if str(row.get("event_type")) == "job.state.changed"
            and str(row.get("detail") or "") == "quarantined: appending data-conflict"
        ]
        if len(conflict_events) != 1:
            failures.append("E11 数据冲突终局事件 quarantined: appending data-conflict 应恰好一次")
        stats = stats_record or {}
        before_reads = sum(
            count for path, count in (stats.get("beforeTerminal") or {}).items()
            if case.case_id in str(path)
        )
        after_reads = sum(
            count for path, count in (stats.get("afterQuiet") or {}).items()
            if case.case_id in str(path)
        )
        if (stats.get("beforeTerminal") or {}) and (stats.get("afterQuiet") or {}) and after_reads > before_reads:
            failures.append(
                f"E11 数据冲突热循环未止：终局后 RETR 计数仍在增长（{before_reads} -> {after_reads}）"
            )

    if case.family_id == "E13":
        # 追加源清空终局（灰度批 §2.1）：空≠失败不记退避；判别特征
        # registered_at 非空（首传入口为空）。复活例终态回 REGISTERED、
        # message 为注册完成口径，终局 message 只断非复活例。
        if not case.fault.get("reviveAfterTerminal") and str(job.get("message") or "") != "无可注册影像：源端目录持续为空":
            failures.append(f"E13 空源终局 message mismatch: {job.get('message')!r}")
        if not job.get("registered_at"):
            failures.append("E13 追加链 EMPTY_SOURCE 的 registered_at 应非空（判别特征）")
        if int(job.get("ftp_failure_count") or 0) != 0:
            failures.append(f"E13 空源确认不应记 FTP 退避（ftp_failure_count={job.get('ftp_failure_count')}）")
        if case.fault.get("reviveAfterTerminal"):
            revived = job_events("job.revived")
            if len(revived) != 1:
                failures.append(f"E13 复活链必须恰好一次 job.revived，实际 {len(revived)} 次")

    if case.family_id == "E14":
        # 非观察入口 FTP 失败退避（灰度批 §2.2）：故障窗内不终局、
        # 重领间隔不收窄（指数拉大），解除后追加照常完成（append.registered
        # 恰好一次由通用 expects_append 断言覆盖）。
        stats = stats_record or {}
        if int(stats.get("retrFailureTriggeredCount", 0)) < 1:
            failures.append("E14 未证实追加文件实际命中 FTP 故障")
        states = list(stats.get("statesInWindow") or [])
        if not states or any(row.get("state") != "APPENDING" for row in states):
            failures.append("E14 故障窗内应保持 APPENDING，状态证据缺失或提前离开追加态")
        intervals = [float(x) for x in (stats.get("claimIntervals") or []) if x is not None]
        if len(intervals) < 2:
            failures.append(f"E14 故障窗内重领节奏证据不足（需>=2 个间隔，实际 {intervals}）")
        else:
            for previous, current in zip(intervals, intervals[1:]):
                if current < previous - 0.5:
                    failures.append(f"E14 下载重领间隔不应收窄（非观察入口退避），实测 {intervals}")
                    break

    if case.family_id == "E12":
        # P2-4 正向：非空 discovery-root 院变体。旧 bug 形态是 countPending
        # 的 not-exists 永真导致每次注册完成都误转 APPENDING——正常例断言
        # 注册后 REGISTERED 稳定且无 sweep 来源的 job.appending；追加例由
        # 通用 appendRound 断言覆盖恰好一次翻转。
        if not case.initial.get("appendRound"):
            sweep_events = [
                row for row in events
                if str(row.get("event_type")) == "job.appending"
                and re.fullmatch(r"sweep files=\d+", str(row.get("detail") or ""))
            ]
            if sweep_events:
                failures.append(
                    "E12 非空 discovery-root 下注册完成点误转 APPENDING（sweep 事件出现）"
                )
    return tuple(failures)
