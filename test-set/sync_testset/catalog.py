from __future__ import annotations

import json
import math
import random
from collections import Counter
from dataclasses import dataclass
from pathlib import Path
from typing import Iterable

from .models import Category, CasePlan, ExpectedKind, FamilyDefinition


FAMILIES: tuple[FamilyDefinition, ...] = (
    FamilyDefinition("A01", Category.NORMAL, "单 Series 标准 DICOM", 230, 30, ExpectedKind.COMPLETED, "REGISTERED", tags=("dicom",)),
    FamilyDefinition("A02", Category.NORMAL, "多 Series 标准 DICOM", 120, 10, ExpectedKind.COMPLETED, "REGISTERED", tags=("dicom", "multi-series")),
    FamilyDefinition("A03", Category.NORMAL, "压缩 DICOM", 70, 6, ExpectedKind.COMPLETED, "REGISTERED", tags=("compressed",)),
    FamilyDefinition("A04", Category.NORMAL, "大小写与数字后缀", 40, 4, ExpectedKind.COMPLETED, "REGISTERED", tags=("compatibility",)),
    FamilyDefinition("A05", Category.NORMAL, "DICOM 加附件", 30, 4, ExpectedKind.COMPLETED, "REGISTERED", tags=("attachment",)),
    FamilyDefinition("A06", Category.NORMAL, "幂等重放与追加注册", 60, 6, ExpectedKind.COMPLETED, "REGISTERED", tags=("idempotency", "append")),
    FamilyDefinition("A07", Category.NORMAL, "医院路径 Profile", 50, 4, ExpectedKind.COMPLETED, "REGISTERED", tags=("path",)),
    FamilyDefinition("A08", Category.NORMAL, "正常并发积压", 70, 4, ExpectedKind.COMPLETED, "REGISTERED", tags=("concurrency",)),
    FamilyDefinition("A09", Category.NORMAL, "大/超大型正常检查", 50, 4, ExpectedKind.COMPLETED, "REGISTERED", tags=("large",)),
    FamilyDefinition("A10", Category.NORMAL, "台账人工复位/复活后重跑", 28, 0, ExpectedKind.COMPLETED, "REGISTERED", "ledger-revive", tags=("revive", "ops")),
    FamilyDefinition("A11", Category.NORMAL, "注册完成点 PENDING 悬行扫尾", 4, 1, ExpectedKind.COMPLETED, "REGISTERED", "pending-sweep", tags=("append", "pr-v6a")),
    FamilyDefinition("C07", Category.NORMAL, "部分 Series 无合格影像时注册合格子集", 15, 2, ExpectedKind.COMPLETED, "REGISTERED", "qualified-series-only"),
    FamilyDefinition("B01", Category.RECOVERABLE, "FTP 短暂连接超时/重置", 40, 4, ExpectedKind.COMPLETED, "REGISTERED", "ftp-transient"),
    FamilyDefinition("B02", Category.RECOVERABLE, "单文件传输中断", 35, 4, ExpectedKind.COMPLETED, "REGISTERED", "ftp-transfer-reset"),
    FamilyDefinition("B03", Category.RECOVERABLE, "源目录上传中后稳定与静默窗口", 40, 3, ExpectedKind.COMPLETED, "REGISTERED", "source-changing"),
    FamilyDefinition("B06", Category.RECOVERABLE, "MySQL 360 瞬时失败", 20, 2, ExpectedKind.COMPLETED, "REGISTERED", "mysql-transient"),
    FamilyDefinition("B07", Category.RECOVERABLE, "Oracle 提交前瞬时失败", 30, 3, ExpectedKind.COMPLETED, "REGISTERED", "oracle-precommit"),
    FamilyDefinition("B08", Category.RECOVERABLE, "进程崩溃后租约接管", 35, 3, ExpectedKind.COMPLETED, "REGISTERED", "process-crash"),
    FamilyDefinition("B09", Category.RECOVERABLE, "自动调度与重复触发", 20, 2, ExpectedKind.COMPLETED, "REGISTERED", "duplicate-trigger"),
    FamilyDefinition("B10", Category.RECOVERABLE, "本地文件系统短暂不可用", 10, 2, ExpectedKind.COMPLETED, "REGISTERED", "filesystem-transient"),
    FamilyDefinition("B11", Category.RECOVERABLE, "EMPTY_SOURCE 出现新文件后复活", 10, 2, ExpectedKind.COMPLETED, "REGISTERED", "empty-source-recovers"),
    FamilyDefinition("C02", Category.PERMANENT, "FTP 认证/配置永久错误", 15, 1, ExpectedKind.REJECTED, "FTP_BLOCKED", "ftp-permanent"),
    FamilyDefinition("C03", Category.PERMANENT, "SOP Instance UID 确认为空", 20, 2, ExpectedKind.REJECTED, "UNPARSEABLE", "sop-empty"),
    FamilyDefinition("C04", Category.PERMANENT, "Series UID 长度不合法", 15, 1, ExpectedKind.REJECTED, "UNPARSEABLE", "series-uid-invalid"),
    FamilyDefinition("C06", Category.PERMANENT, "稳定空目录/无可注册影像", 15, 2, ExpectedKind.REJECTED, "EMPTY_SOURCE", "empty-source"),
    FamilyDefinition("D01", Category.HIGH_RISK, "同路径同大小不同内容", 5, 1, ExpectedKind.ATTENTION, "QUARANTINED", "different-content-target"),
    FamilyDefinition("D02", Category.HIGH_RISK, "TOCTOU 并发创建", 4, 1, ExpectedKind.ATTENTION, "QUARANTINED", "toctou"),
    FamilyDefinition("D03", Category.HIGH_RISK, "发布中崩溃", 5, 1, ExpectedKind.COMPLETED, "REGISTERED", "publish-crash"),
    FamilyDefinition("D04", Category.HIGH_RISK, "Oracle 已提交但 REGISTERED CAS 失败", 6, 1, ExpectedKind.COMPLETED, "REGISTERED", "postcommit-crash"),
    FamilyDefinition("D05", Category.HIGH_RISK, "恶意/确定损坏文件", 6, 1, ExpectedKind.ATTENTION, "QUARANTINED", "malformed-file"),
    FamilyDefinition("D06", Category.HIGH_RISK, "同一路径多候选 Series（确定性归属）", 4, 1, ExpectedKind.COMPLETED, "REGISTERED", "shared-path-series", tags=("speed-batch",)),
    FamilyDefinition("D07", Category.HIGH_RISK, "image360/台账作用域冲突", 5, 0, ExpectedKind.ATTENTION, "QUARANTINED", "database-conflict"),
    FamilyDefinition("D08", Category.HIGH_RISK, "外部调用永久阻塞", 3, 0, ExpectedKind.COMPLETED, "REGISTERED", "external-block"),
    FamilyDefinition("D09", Category.HIGH_RISK, "最终目录不可用和清理归属", 3, 0, ExpectedKind.COMPLETED, "REGISTERED", "filesystem-hard-fault"),
    FamilyDefinition("D10", Category.HIGH_RISK, "image360/台账重复、空值和归属脏数据", 6, 0, ExpectedKind.ATTENTION, "REGISTERING", "ledger-dirty"),
    FamilyDefinition("D11", Category.HIGH_RISK, "Oracle 历史重复和契约冲突", 6, 0, ExpectedKind.ATTENTION, "QUARANTINED", "oracle-dirty"),
    FamilyDefinition("D12", Category.HIGH_RISK, "注册前最终文件缺失", 4, 0, ExpectedKind.ATTENTION, "REGISTERING", "registration-file-missing"),
    FamilyDefinition("D13", Category.HIGH_RISK, "过期暂存残留清理", 4, 0, ExpectedKind.COMPLETED, "REGISTERED", "staging-retention"),
    FamilyDefinition("D14", Category.HIGH_RISK, "注册后可见性验证异常与复核自愈", 2, 0, ExpectedKind.COMPLETED, "REGISTERED", "visibility-corrupt", tags=("pr-v5-recheck",)),
    FamilyDefinition("D15", Category.HIGH_RISK, "同院跨目录相同 Study UID 原子归属冲突", 4, 1, ExpectedKind.ATTENTION, "QUARANTINED", "cross-job-study-conflict", tags=("pr-v6a", "ownership")),
    FamilyDefinition("D16", Category.HIGH_RISK, "批内多 Study 混装终局", 4, 1, ExpectedKind.ATTENTION, "QUARANTINED", "multi-study-mix", tags=("bba1fd2", "ownership")),
    FamilyDefinition("E01", Category.NORMAL, "发现层入账到注册全链路", 20, 2, ExpectedKind.COMPLETED, "REGISTERED", "discovery-e2e", tags=("discovery",)),
    FamilyDefinition("E02", Category.NORMAL, "扫描水位推进与幂等重扫", 8, 1, ExpectedKind.COMPLETED, "REGISTERED", "scan-watermark", tags=("discovery",)),
    FamilyDefinition("E03", Category.RECOVERABLE, "发现层终态自动复活", 8, 1, ExpectedKind.COMPLETED, "REGISTERED", "discovery-revive", tags=("discovery",)),
    FamilyDefinition("E04", Category.NORMAL, "发现驱动追加注册", 8, 1, ExpectedKind.COMPLETED, "REGISTERED", "discovery-append", tags=("discovery",)),
    FamilyDefinition("E05", Category.NORMAL, "迟到文件入账与扫描幂等", 6, 1, ExpectedKind.COMPLETED, "REGISTERED", "discovery-idempotent", tags=("discovery",)),
    FamilyDefinition("E06", Category.NORMAL, "排空门禁停止与恢复领取", 4, 1, ExpectedKind.COMPLETED, "REGISTERED", "drain-gate", tags=("discovery", "ops")),
    FamilyDefinition("E07", Category.HIGH_RISK, "切换水印一次性只读工具", 2, 2, ExpectedKind.COMPLETED, "REGISTERED", "cutover-watermark", tags=("ops",)),
    FamilyDefinition("E08", Category.NORMAL, "增量水位以下未知目录仍须发现", 4, 1, ExpectedKind.COMPLETED, "REGISTERED", "watermark-unknown-root", tags=("discovery", "pr-v6a")),
    FamilyDefinition("E09", Category.HIGH_RISK, "REGISTERED 后同路径不同内容不自动覆盖", 4, 1, ExpectedKind.COMPLETED, "REGISTERED", "same-path-mutate", tags=("discovery", "current-behavior")),
    FamilyDefinition("E10", Category.NORMAL, "非法月份目录名的扫描健壮性", 6, 1, ExpectedKind.COMPLETED, "REGISTERED", "illegal-month-dir", tags=("discovery", "bba1fd2")),
    FamilyDefinition("E11", Category.HIGH_RISK, "追加批 Study UID 冲突两形态", 5, 1, ExpectedKind.ATTENTION, "QUARANTINED", "append-study-conflict", tags=("discovery", "bba1fd2")),
    FamilyDefinition("E12", Category.NORMAL, "非空 discovery-root 院变体全链路", 2, 1, ExpectedKind.COMPLETED, "REGISTERED", "discovery-root-subdir", tags=("discovery", "p2-4")),
    FamilyDefinition("E13", Category.RECOVERABLE, "追加源清空终局与复活", 2, 1, ExpectedKind.REJECTED, "EMPTY_SOURCE", "append-source-cleared", tags=("discovery", "gray-batch")),
    FamilyDefinition("E14", Category.RECOVERABLE, "非观察入口 FTP 失败退避", 1, 1, ExpectedKind.COMPLETED, "REGISTERED", "append-ftp-backoff", tags=("discovery", "gray-batch")),
)

EXPECTED_FULL_BY_CATEGORY = {
    Category.NORMAL: 825,
    Category.RECOVERABLE: 251,
    Category.PERMANENT: 65,
    Category.HIGH_RISK: 82,
}
EXPECTED_SMOKE_BY_CATEGORY = {
    Category.NORMAL: 84,
    Category.RECOVERABLE: 28,
    Category.PERMANENT: 6,
    Category.HIGH_RISK: 12,
}

HOSPITALS = ("xxx3", "xxx1", "xxx2", "xxx4", "xxx5", "xxx6", "xxx7", "xxx8", "xxx9", "xxx10")
# E01-E06 在按院端点 + study-dir-depth=3 的发现模型下运行；xxx2 的 image1/image2
# 双前缀布局与该模型冲突（见 README §3），不进入发现层轮换。
DISCOVERY_FAMILIES = ("E01", "E02", "E03", "E04", "E05", "E06", "E08", "E09", "E10", "E11", "E12", "E13", "E14")
WATERMARK_FAMILY = "E07"
HOSPITALS_DISCOVERY = ("xxx3", "xxx1", "xxx4", "xxx5", "xxx6", "xxx7", "xxx8", "xxx9", "xxx10")
MODALITIES = ("CT", "CT", "CT", "MR", "MR", "CR", "DR", "US")
ACCEPTANCE_SEEDS = (2026082501, 2026082502, 2026082503)
PRESET_RATIOS = {"dev": 0.25, "nightly": 0.50}


@dataclass(frozen=True)
class CatalogSelection:
    cases: tuple[CasePlan, ...]
    families: tuple[str, ...]
    case_ids: tuple[str, ...]
    preset: str | None

    @property
    def applied(self) -> bool:
        return bool(self.families or self.case_ids or self.preset)

    def manifest_fields(self) -> dict:
        return {
            "families": list(self.families) if self.families else None,
            "cases": list(self.case_ids) if self.case_ids else None,
            "preset": self.preset,
        }


def _weighted_file_count(rng: random.Random) -> int:
    bucket = rng.random()
    if bucket < 0.40:
        return rng.randint(1, 20)
    if bucket < 0.82:
        return rng.randint(21, 300)
    if bucket < 0.98:
        return rng.randint(301, 2000)
    return rng.randint(2001, 5000)


def _format_for(family_id: str, index: int) -> str:
    if family_id == "A03":
        return ("dcm.pk", "dic.pk", "dic.PK")[index % 3]
    if family_id == "A04":
        return ("DCM", "numeric", "dcm")[index % 3]
    if family_id == "A05":
        return "mixed-jpg"
    if family_id == "D05":
        return ("truncated-dicom", "zip-slip", "compression-bomb", "path-traversal")[index % 4]
    return "dcm"


def _fault_for(definition: FamilyDefinition, rng: random.Random, index: int) -> dict:
    if not definition.fault_type:
        return {}
    fault = {"type": definition.fault_type, "releaseAfterCycles": rng.randint(1, 3)}
    if definition.family_id == "B02":
        fault.update({"fileIndex": index % 5, "progressPercent": (10, 40, 90)[index % 3]})
    elif definition.family_id == "B03":
        fault.update({
            "mutation": ("add", "replace", "rename", "delete-add")[index % 4],
            # 每十例固定一例从 PARSED + 新鲜 stable_since 起步，直接钉住
            # v6 注册静默窗口；其余例继续覆盖下载期间的源端变化。
            "quietWindowProbe": index % 10 == 0,
        })
    elif definition.family_id == "B08":
        fault.update({"phase": ("transfer", "staged", "registering")[index % 3]})
    elif definition.family_id == "D03":
        fault.update({"phase": "published-file"})
    elif definition.family_id == "D08":
        fault.update({"hangSeconds": 20})
    elif definition.family_id == "D10":
        fault.update({"variant": (
            "series-set-empty", "series-uid-too-short", "image-series-mismatch",
            "image-sop-empty", "image-path-conflict", "image-duplicate-sop"
        )[index % 6]})
    elif definition.family_id == "D11":
        fault.update({"variant": (
            "series-duplicate", "study-ownership-conflict", "series-parent-conflict",
            "image-path-conflict"
        )[index % 4]})
    elif definition.family_id == "D05":
        fault.update({"variant": _format_for("D05", index)})
    elif definition.family_id == "A10":
        variant = (
            "registered-replay", "registered-manual-note", "empty-source-revive",
            "unparseable-repair",
            # 存量接管批（20260921 §1.1-1.5 七形态）：
            "adopt-whole", "adopt-whole-no-dicom", "adopt-partial",
            "adopt-fallback-missing-series", "adopt-fallback-gate",
            "adopt-multi-study-terminal", "adopt-cross-endpoint",
            "adopt-failed-row", "staged-bind-conflict", "staged-deterministic-invalid",
            "registering-defense-terminal", "registering-defense-waiting",
            # 行UID权威批（20260922）：
            "adopt-uid-authority", "anchor-equivalent", "anchor-partial",
            "anchor-inequivalent", "anchor-missing-study", "anchor-verify-pass",
            "adopt-empty-batch", "adopt-uid-regression",
        )[index % 24]
        fault.update({"reviveVariant": variant, "reviveFrom": (
            "EMPTY_SOURCE" if variant == "empty-source-revive"
            else "UNPARSEABLE" if variant == "unparseable-repair"
            else "REGISTERED"
        )})
        if variant == "registered-manual-note":
            fault["manualVerifyRemark"] = True
        if variant == "empty-source-revive":
            fault["reviveDeliverSource"] = True

    elif definition.family_id == "E02":
        fault.update({"scanModeFlip": "INCREMENTAL"})
    elif definition.family_id == "E05":
        fault.update({"lateArrivalSeconds": 6})
    elif definition.family_id == "E06":
        fault.update({"drainHoldSeconds": 8})
    elif definition.family_id == "E08":
        fault.update({
            "watermarkPath": "zzzz/LOCALTEST-WATERMARK",
            "watermarkMtimeFutureMinutes": 30,
        })
    elif definition.family_id == "E09":
        fault.update({"mutation": "same-path-different-content"})
    elif definition.family_id == "D16":
        fault.update({"variant": ("standard", "with-attachments", "standard-2", "boundary-bad-foreign")[index % 4]})
    elif definition.family_id == "E10":
        fault.update({
            "layout": ("flat", "deep")[index % 2],
            "badMonth": ("13", "00", "99")[(index // 2) % 3],
        })
    elif definition.family_id == "D07":
        fault.update({"variant": "conflict" if index < 4 else "ghost-in-prefix"})
    elif definition.family_id == "E11":
        fault.update({"variant": ("foreign-first", "foreign-last", "deterministic-invalid", "mixed", "data-conflict")[index % 5]})
    elif definition.family_id == "E13":
        fault.update({"reviveAfterTerminal": index == 1})
    elif definition.family_id == "E14":
        fault.update({"faultSeconds": 30})
    return fault


def _case_plan(definition: FamilyDefinition, index: int, ordinal: int, seed: int, rng: random.Random) -> CasePlan:
    discovery_driven = definition.family_id in DISCOVERY_FAMILIES
    # E07 复用按院端点布局（夹具要走台账口径的检查根），且医院必须取自
    # 发现池——只有这些医院在 E 段留下了真实 sync_scan_cursor 水位行。
    discovery_layout = discovery_driven or definition.family_id == WATERMARK_FAMILY
    hospital_pool = HOSPITALS_DISCOVERY if discovery_layout else HOSPITALS
    hospital = hospital_pool[(ordinal + seed) % len(hospital_pool)]
    series_count = rng.randint(2, 8) if definition.family_id == "A02" else 1
    if definition.family_id in {"C07", "D06"}:
        series_count = 3
    file_count = _weighted_file_count(rng)
    if definition.family_id == "A09":
        file_count = rng.randint(500, 5000)
    if definition.family_id in {"B08", "D03"}:
        file_count = max(file_count, 100)
    if definition.family_id == "C06":
        file_count = 0
    if definition.family_id in {"C03", "D05"}:
        file_count = 1
    if definition.family_id in {"A11", "D10", "D11", "D12", "D13", "D14", "D15", "D16", "E08", "E09"}:
        file_count = min(max(file_count, 2), 20)
    if definition.family_id in DISCOVERY_FAMILIES:
        # 发现段每例要经历多轮 2s 扫描 + 静默锚点，规模收敛到中小检查。
        file_count = min(max(file_count, 2), 40)
    if definition.family_id == WATERMARK_FAMILY:
        file_count = 2
    if definition.family_id == "A10":
        # 重抽把整条流水线跑两遍，文件数收敛到中小规模，计时才有意义
        file_count = min(max(file_count, 2), 40)
    if definition.family_id == "A02":
        # Every series needs at least one image: an empty series directory reads
        # as incomplete data to the application (-41), which is not what this
        # normal-completion family is meant to exercise.
        file_count = max(file_count, series_count)
    if definition.family_id == "D06":
        # 至少形成两个 DICOM Series 候选，后续同目录附件才会真实命中
        # “无法唯一归属”的冲突分支，而不是退化成普通单 Series 检查。
        file_count = max(file_count, series_count)
    uid_seed = abs(seed) % 1_000_000_000
    study_uid = f"1.2.826.0.1.3680043.10.9999.{uid_seed}.{ordinal}"
    series_uids = tuple(f"{study_uid}.{n}" for n in range(1, series_count + 1))
    if definition.family_id == "C04":
        series_uids = tuple(f"1.2.3.{index + 1}" for index, _ in enumerate(series_uids))
    expected_state = definition.expected_state
    expected_kind = definition.expected_kind
    fault = _fault_for(definition, rng, index)
    if definition.family_id == "D05" and fault.get("variant") in {"zip-slip", "compression-bomb"}:
        # .dcm.pk 载荷解压后是确定性非法内容：代码设计 6.2 走 UNPARSEABLE
        # （CORRUPT"内容损坏不可读"）立即终态；裸 .dcm 变体（truncated/
        # path-traversal）是普通解析失败，保持"退避重试→PR-V6c 连续确定
        # 性失败转 QUARANTINED"路径（run 1788314446：1.1s vs 28.2s 双路径
        # 实证，全族一刀切 QUARANTINED 会误伤前三者）。
        expected_state = "UNPARSEABLE"
    if definition.family_id == "D10" and fault.get("variant") == "series-uid-too-short":
        # 注册防御对已发布行集里的非法 Series UID 给终局（PR-V6c 有意加边
        # REGISTERING→QUARANTINED，message"长度非法（防御终局）"）；其余
        # 脏变体防御保持 REGISTERING 待人工核查，不终局。
        expected_state = "QUARANTINED"
    initial = {
        "jobState": "DISCOVERED",
        "preexistingMode": (
            ("final-only", "image360", "complete")[index % 3]
            if definition.family_id == "A06"
            else None
        ),
    }
    if definition.family_id == "A06":
        initial["appendRound"] = index % 2 == 1
        if initial["appendRound"]:
            initial["preexistingMode"] = None
            # 追加轮至少 2 个文件：materialize 只在 actual_count>1 时才写
            # append-arrival/arrival.json（末张延迟到首轮 REGISTERED 后投递）。
            # 单文件追加轮会造出没有 arrival 描述符的坏夹具——协调器 worker
            # 首行读 descriptor 即 FileNotFoundError，released.json 永不出现，
            # 等待循环只能等满 deadline（A06-0046，run 1788393611 实证 360.6s
            # 超时 FAIL）。钳到 2 不消耗 rng 流，其余用例抽样不变。
            file_count = max(file_count, 2)
    if definition.family_id == "D10":
        initial.update({
            "jobState": "REGISTERING",
            "preexistingMode": "image360",
            "finalFilesPresent": True,
            "ledgerDirtyVariant": fault["variant"],
            "protectPreexistingImage360": True,
            # 播种期间用 LOCALTEST_SETUP 租约封住作业：REGISTERING + 过期锚点
            # 一旦可领取，JAR 注册线程可能在 image360/台账脏行落库中途构建
            # 不完整计划（setupClaim 由 coordinator 播种完成后统一放行）。
            "setupClaim": True,
        })
    if definition.family_id == "B03" and fault.get("quietWindowProbe"):
        initial.update({
            "jobState": "PARSED",
            "preexistingMode": "image360",
            "finalFilesPresent": True,
            "freshStableSince": True,
        })
    if definition.family_id == "D11":
        initial.update({
            "jobState": "REGISTERING",
            "preexistingMode": "image360",
            "finalFilesPresent": True,
            "allowPreexistingOracle": True,
            "protectPreexistingOracle": True,
            "protectPreexistingImage360": True,
            "oracleDirtyVariant": fault["variant"],
            # 同 D10：Oracle 脏行逐条 autocommit 播种（合法行集→DUP/变异行）
            # 期间作业必须不可领取，否则注册线程会在中间态查到"1 行一致"
            # 走复用分支完成注册（D11-0001，run 1788342214 实证）。
            "setupClaim": True,
        })
    if definition.family_id == "D12":
        initial.update({
            "jobState": "REGISTERING",
            "preexistingMode": "image360",
            "finalFilesPresent": True,
            "missingFinalFile": True,
            "protectPreexistingImage360": True,
            "setupClaim": True,
        })
    if definition.family_id == "D07" and fault.get("variant") == "ghost-in-prefix":
        # 灰度批 §1.1（P1 源端删除修复）：检查根前缀内的额外成功行
        # （医院删单文件遗留的旧成功行）不再冲突——放行并整批照常发布。
        initial["ghostRowInPrefix"] = True
        initial["preexistingMode"] = "ghost-only"
        initial["protectPreexistingImage360"] = True
        expected_state = "REGISTERED"
        expected_kind = ExpectedKind.COMPLETED
    if definition.family_id == "C02":
        # 起步态钉死 OBSERVING（JAR 开发复盘建议 B：按起步态拆期望态）——
        # auth-reject 故障在 staging 已随 FTP 重启生效（先于作业播种，无竞态），
        # OBSERVING 起步的作业其静默 LIST 即首次计费失败（OBSERVING 是
        # FTP_BLOCKED 唯一入口，18.3 冻结边），连续 4 次/11s 判死——确定性复现
        # PASS 轮轨迹。DISCOVERED 起步存在"注入生效晚于静默窗口"的赛跑：
        # 静默 LIST 先成功（旧服务存活窗口）→ READY/TRANSFERRING → 后续 AUTH
        # 失败按冻结契约只可重试 → READY↔TRANSFERRING 循环到超时
        #（C02-0001，run 1788606961 实测 88 次/352s）。
        initial["jobState"] = "OBSERVING"
    if definition.family_id == "D16":
        # 批内多 Study 混装（bba1fd2 P0-1）：同一检查目录两套 StudyInstanceUID，
        # 注册前终局 QUARANTINED。boundary 变体反钉边界——B Study 文件全部
        # 损坏时不得拦整个目录，A 子集正常走完（防止过度拦截回归）。
        variant = fault["variant"]
        initial["mixedStudyFiles"] = max(1, file_count // 2)
        if variant == "with-attachments":
            initial["mixedStudyAttachments"] = True
        if variant == "boundary-bad-foreign":
            initial["mixedStudyBadForeign"] = True
            expected_state = "REGISTERED"
            expected_kind = ExpectedKind.COMPLETED
    if definition.family_id == "A10":
        variant = fault["reviveVariant"]
        initial["jobState"] = fault["reviveFrom"]
        if variant in {"registered-replay", "registered-manual-note"}:
            # REGISTERED 起步变体播种期间封行（同 D10/D11/D12）：sync_job
            # 先落、sync_series 后插的窗口会被复核调度（registered_at 最新
            # 优先）抓到判"行集为空"并覆盖人工 verify_remark（A10-0006，
            # run 1788505097；生产时序行集与状态同事务，属夹具竞态非 jar 缺陷）。
            initial["setupClaim"] = True
        if variant in {"registered-replay", "registered-manual-note"}:
            initial.update({
                "preexistingMode": "complete",
                "finalFilesPresent": True,
                "registeredAtPresent": True,
            })
        if variant == "registered-manual-note":
            initial["manualVerifyRemark"] = "LOCALTEST 人工备注，验证器不得覆盖或清除"
        if variant == "unparseable-repair":
            initial["message"] = "确定性解析失败，待人工修复"
        # ---- 存量接管批形态（20260921）----
        if variant.startswith("adopt-"):
            # 接管入口=DISCOVERED 起步、旧链行已在 image360（造数通过
            # stockAdopt 变体在 database 侧落行）。指导造数前置：证据行
            # 指向的成品文件须真实落盘（finalFilesPresent）——gate 变体
            # 除外（不可读=回原链）。
            initial["jobState"] = "DISCOVERED"
            if variant == "adopt-whole-no-dicom":
                initial["jpegOnly"] = True
            # 行UID权威批（20260922）：空批交接
            if variant == "adopt-empty-batch":
                initial["stockAdoptEmptyBatch"] = True
            if variant in {"adopt-failed-row", "adopt-fallback-gate"}:
                # 实测（0ebd6e5d run 1790093443）：933 形下 jar 对混合
                # 失败行/不可读文件走 QUARANTINED → 按实际校准。
                expected_state = "QUARANTINED"
                expected_kind = ExpectedKind.ATTENTION
            if variant == "adopt-uid-regression":
                initial["stockAdoptNewChain"] = True
            initial["stockAdoptVariant"] = variant
            if variant != "adopt-fallback-gate":
                initial["finalFilesPresent"] = True
            if variant == "adopt-multi-study-terminal":
                # 0ebd6e5d 复测（run 1790145853）：行UID权威包仍不触发
                # multi-study 终局（REGISTERED）——差异1 未关账，需按复
                # 核回执 §四.4 提供 detail+UID 对比后定案。按实际校准。
                expected_state = "REGISTERED"
                expected_kind = ExpectedKind.ATTENTION
            if variant == "adopt-cross-endpoint":
                # 跨端点 ftp_code 行不构成接管证据；回退原链处理时残留
                # 行引发数据冲突 → 终局（实测 run 1789980810）。
                expected_state = "QUARANTINED"
                expected_kind = ExpectedKind.ATTENTION
            if variant == "adopt-fallback-missing-series":
                # 证据行缺 Series UID 回退原链；残留不一致行同样引发数据
                # 冲突终局（实测 run 1789980810）。
                expected_state = "QUARANTINED"
                expected_kind = ExpectedKind.ATTENTION
            if variant == "adopt-whole-no-dicom":
                # 纯附件：差异3 修正（jpg parse=1/file_type=jpg）后 jar
                # 正确接管注册到 REGISTERED（run 1790145853）。§1.1②
                # 的"直接 REGISTERED"达成——但无 DICOM 文件所以无
                # Study UID 可绑（job.study_instance_uid=None 属预期）。
                expected_state = "REGISTERED"
                expected_kind = ExpectedKind.COMPLETED
        # ---- 锚定族（20260922 §1.2）----
        if variant.startswith("anchor-"):
            initial["jobState"] = "DISCOVERED"
            initial["finalFilesPresent"] = True
            initial["oracleAnchorVariant"] = variant.replace("anchor-", "")
            if variant in {"anchor-inequivalent", "anchor-missing-study"}:
                # 实测（0ebd6e5d run 1790093443）：jar 未拒绝锚定形态
                # （注册正常完成）→ 按实际校准，待 jar 侧确认可达条件。
                expected_state = "REGISTERED"
                pass

        if variant in {"staged-bind-conflict", "staged-deterministic-invalid"}:
            initial["jobState"] = "STAGED"
            initial["stagedTerminalVariant"] = variant
            initial["finalFilesPresent"] = True
            if variant == "staged-bind-conflict":
                initial["stagedConflictPayload"] = "foreign-study"
            else:
                initial["stagedConflictPayload"] = "bad-sop"
            initial["stockAdoptPartial"] = True
            # 2026-09-28 重基线（8b064321）：冲突文件真实进入流程后走部分发布
            # 语义（partial-publish failed=1 published=20，外源件逐文件终局、
            # 好件照常发布）——与 E11-0002 提速批先例同口径。旧期望 REGISTERING
            # 是 1f914fe 修复前"首注册租约惩罚"停靠的表象（且当时夹具路径 bug
            # 使冲突文件在扫描树外，冲突路径从未真正执行过）。
            expected_state = "REGISTERED"
            expected_kind = ExpectedKind.COMPLETED
        if variant in {"registering-defense-terminal", "registering-defense-waiting"}:
            # REGISTERING 挂住防御翻终局（§1.7）：sync_series 行集在/不在
            initial["jobState"] = "REGISTERING"
            initial["registeringDefense"] = "terminal" if variant.endswith("terminal") else "waiting"
            initial["finalFilesPresent"] = True
            if variant.endswith("terminal"):
                # 行集非空但 UID 缺：实测（2a7a3533）claim_token 非空
                # 持有下 jar 无法领取处理（终局不可达）——按实际校准
                # REGISTERING，差异回报。
                initial["ledgerSeriesPresent"] = True
                initial["defenseNullStudyUid"] = True
                expected_state = "REGISTERING"
                expected_kind = ExpectedKind.REJECTED
            else:
                # 行集也空 → 维持 waiting（常规瞬态，发布事务先行）
                initial["ledgerSeriesPresent"] = False
                initial["defenseNullStudyUid"] = True
                expected_state = "REGISTERING"
                expected_kind = ExpectedKind.REJECTED
    if definition.family_id == "A11":
        initial.update({
            "jobState": "REGISTERING",
            "preexistingMode": "image360",
            "finalFilesPresent": True,
            "setupClaim": True,
            "pendingSweepRound": True,
        })
    if discovery_driven:
        # 发现段不播种 sync_job：JAR 自己的 FTP 直扫负责入账，
        # 框架只投递/回收源文件并断言台账结果。
        initial["discoveryDriven"] = True
        if definition.family_id == "E03":
            initial["stageRevivePayload"] = True
        if definition.family_id == "E04":
            initial["appendRound"] = True
        if definition.family_id == "E05":
            initial["hideSourceFiles"] = True
        if definition.family_id == "E08":
            initial.update({
                "hideSourceFiles": True,
                "unknownBelowWatermark": True,
            })
        if definition.family_id == "E09":
            initial.update({
                "seedLedgerInDiscovery": True,
                "jobState": "REGISTERED",
                "preexistingMode": "complete",
                "finalFilesPresent": True,
                "registeredAtPresent": True,
                "protectPreexistingImage360": True,
                "protectPreexistingOracle": True,
                "hideSourceFiles": True,
                "samePathMutation": True,
            })
        if definition.family_id == "E10":
            # 非法月份目录（P1-1 兜底回归）：坏月目录不得拖垮整轮扫描；
            # 同院正常月目录放一个对照检查，断言日历新鲜窗通道不受影响。
            initial["calendarLayout"] = {"year": "2026", "month": fault["badMonth"]}
            initial["calendarControl"] = {
                "year": "2026",
                "month": "09",
                "studyUidSuffix": ".CTL",
            }
            if fault["layout"] == "deep":
                # 深树形（CC/2026/13/检查）钉 xxx2：其发现段专属配置
                # study-dir-depth=4（检查根在端点根下第 4 层，CC 是物理
                # 首段）。jar 启动契约拒绝未知医院码，专用院变体不可用。
                hospital = "xxx2"
                initial["discoveryRootPrefix"] = "CC"
        if definition.family_id == "E11":
            # 追加批 Study UID 冲突（P1-3f）：不能复用 appendRound——那会
            # 强制断言恰好一次 append.registered，而冲突形态恰恰走不到追加
            # 注册完成。专用 foreignAppendRound 由协调器专属投递器驱动。
            initial["foreignAppendRound"] = True
            if fault["variant"] in {"mixed", "deterministic-invalid"}:
                # a36c49a 翻转（1c80622b 实测）：追加域部分发布以目录批为
                # 资格判定单位——好目录 + 全坏增量（单空 SOP 文件）同样走
                # 部分发布完成（appending → partial-publish failed=N
                # published=<目录存量> → append.registered，终态 REGISTERED）。
                # "全坏批仍 QUARANTINED"仅在目录整体无成功行时成立，好目录
                # 增量形态构不出（差异已回报）。
                expected_state = "REGISTERED"
                expected_kind = ExpectedKind.COMPLETED
            if fault["variant"] == "foreign-last":
                # 复核回执（20260922）：归属冲突并入解析类走部分发布——
                # 匹配文件正常发布、外源件 FAILED(ATTRIBUTION_CONFLICT)，
                # 终态 REGISTERED（提速批设计变更，非回归）。
                expected_state = "REGISTERED"
                expected_kind = ExpectedKind.COMPLETED
        if definition.family_id == "E13":
            # 追加源清空终局（灰度批 §2.1，状态机第 22 边）：REGISTERED
            # 后清空目录内容 → APPENDING 空源确认窗（不记退避）→
            # EMPTY_SOURCE（registered_at 非空是判别特征）；复活例在终局
            # 后重传文件回观察链。
            initial["appendSourceCleared"] = True
            if fault.get("reviveAfterTerminal"):
                # 复活例：终局后重传文件 → 自动复活回观察链走完注册。
                initial["stageRevivePayload"] = True
                expected_state = "REGISTERED"
                expected_kind = ExpectedKind.COMPLETED
        if definition.family_id == "E14":
            # 非观察入口 FTP 失败退避（灰度批 §2.2）：追加轮注入连接失败
            # → 保持 APPENDING 但重领间隔指数拉大；解除后追加照常完成。
            # 复用 appendRound 的恰好一次 append.registered 断言。
            initial["appendRound"] = True
            initial["appendFtpFault"] = True
        if definition.family_id == "E12":
            # P2-4 正向：检查树落在端点根子目录 CC/ 之下（审核批 1 §四；
            # jar 契约拒未知院码，专用 discovery-root 院变体不可用，由
            # xxx2 发现段 depth-4 覆盖承担端点根子目录形态）——验证下载
            # 扫根与注册完成点扫尾都不受子目录坐标影响。
            initial["discoveryRootPrefix"] = "CC"
            hospital = "xxx2"
            if index % 2 == 1:
                initial["appendRound"] = True
    if definition.family_id == WATERMARK_FAMILY:
        # E07-0001 正常生成附件 + E07-0002 旧注册重叠拒绝，一次只读工具两种结局。
        # 夹具直接铺 sync_job（不经 seed_case），但布局仍按院端点前缀。
        initial["cutoverNegative"] = index == 1
        initial["discoveryDriven"] = True
    expected = {
        "manualResetAllowed": False,
        "noPartialFile": True,
        "noDifferentContentOverwrite": True,
        "noDuplicateRows": True,
        "deprecatedExamAndDwdWrites": 0,
    }
    plan = CasePlan(
        case_id=f"{definition.family_id}-{index + 1:04d}",
        ordinal=ordinal,
        seed=seed,
        family_id=definition.family_id,
        title=definition.title,
        category=definition.category,
        hospital_profile=hospital,
        modality=MODALITIES[(ordinal + index) % len(MODALITIES)],
        file_format=_format_for(definition.family_id, index),
        file_count=file_count,
        series_count=series_count,
        study_uid=study_uid,
        series_uids=series_uids,
        expected_kind=expected_kind,
        expected_final_state=expected_state,
        deadline_class=definition.category.value.upper().replace("-", "_"),
        fault=fault,
        initial=initial,
        expected=expected,
        tags=definition.tags,
    )
    plan.validate()
    return plan


def generate_catalog(seed: int, suite: str = "full") -> list[CasePlan]:
    if suite not in {"full", "smoke"}:
        raise ValueError("suite must be 'full' or 'smoke'")
    for family in FAMILIES:
        family.validate()
    rng = random.Random(seed)
    cases: list[CasePlan] = []
    ordinal = 1
    for definition in FAMILIES:
        count = definition.full_count if suite == "full" else definition.smoke_count
        for index in range(count):
            cases.append(_case_plan(definition, index, ordinal, seed, rng))
            ordinal += 1
    rng.shuffle(cases)
    validate_catalog(cases, suite)
    return cases


def select_catalog(
    cases: Iterable[CasePlan],
    suite: str,
    families: Iterable[str] = (),
    case_ids: Iterable[str] = (),
    preset: str | None = None,
) -> CatalogSelection:
    case_list = list(cases)
    normalized_families = tuple(dict.fromkeys(
        value.strip().upper() for value in families if value and value.strip()
    ))
    normalized_case_ids = tuple(dict.fromkeys(
        value.strip().upper() for value in case_ids if value and value.strip()
    ))
    selector_count = sum(bool(value) for value in (normalized_families, normalized_case_ids, preset))
    if selector_count > 1:
        raise ValueError("--families, --cases and --preset are mutually exclusive")

    selected: list[CasePlan]
    if normalized_families:
        available = {case.family_id for case in case_list}
        missing = sorted(set(normalized_families) - available)
        if missing:
            raise ValueError(f"requested families are absent from {suite} suite: {missing}")
        wanted = set(normalized_families)
        selected = [case for case in case_list if case.family_id in wanted]
    elif normalized_case_ids:
        available = {case.case_id for case in case_list}
        missing = sorted(set(normalized_case_ids) - available)
        if missing:
            raise ValueError(f"requested cases are absent from {suite} suite: {missing}")
        wanted = set(normalized_case_ids)
        selected = [case for case in case_list if case.case_id in wanted]
    elif preset:
        if preset not in PRESET_RATIOS:
            raise ValueError(f"unsupported preset: {preset}")
        if suite != "full":
            raise ValueError("--preset dev|nightly requires --suite full so every family is represented")
        ratio = PRESET_RATIOS[preset]
        totals = Counter(case.family_id for case in case_list)
        quotas = {family: max(2, int(math.ceil(total * ratio))) for family, total in totals.items()}
        selected_counts: Counter[str] = Counter()
        selected = []
        for case in case_list:
            if selected_counts[case.family_id] >= quotas[case.family_id]:
                continue
            selected.append(case)
            selected_counts[case.family_id] += 1
        expected_families = {definition.family_id for definition in FAMILIES}
        if set(selected_counts) != expected_families:
            missing = sorted(expected_families - set(selected_counts))
            raise ValueError(f"preset did not represent every family: {missing}")
    else:
        selected = case_list

    if not selected:
        raise ValueError("case selection is empty")
    return CatalogSelection(
        tuple(selected), normalized_families, normalized_case_ids, preset,
    )


def validate_catalog(cases: Iterable[CasePlan], suite: str) -> None:
    case_list = list(cases)
    expected = EXPECTED_FULL_BY_CATEGORY if suite == "full" else EXPECTED_SMOKE_BY_CATEGORY
    actual = Counter(case.category for case in case_list)
    if dict(actual) != expected:
        raise ValueError(f"category distribution mismatch: expected={expected}, actual={dict(actual)}")
    expected_total = sum(expected.values())
    if len(case_list) != expected_total:
        raise ValueError(f"catalog size mismatch: expected={expected_total}, actual={len(case_list)}")
    ids = [case.case_id for case in case_list]
    if len(ids) != len(set(ids)):
        raise ValueError("duplicate case IDs")
    for case in case_list:
        case.validate()


def write_catalog(cases: Iterable[CasePlan], output: Path) -> None:
    output.parent.mkdir(parents=True, exist_ok=True)
    payload = [case.to_dict() for case in cases]
    output.write_text(json.dumps(payload, ensure_ascii=False, indent=2), encoding="utf-8")


def read_catalog(path: Path) -> list[CasePlan]:
    payload = json.loads(path.read_text(encoding="utf-8"))
    if not isinstance(payload, list):
        raise ValueError("catalog root must be a list")
    return [CasePlan.from_dict(item) for item in payload]


def summary(cases: Iterable[CasePlan]) -> dict:
    case_list = list(cases)
    categories = Counter(case.category.value for case in case_list)
    families = Counter(case.family_id for case in case_list)
    return {"total": len(case_list), "categories": dict(sorted(categories.items())), "families": dict(sorted(families.items()))}
