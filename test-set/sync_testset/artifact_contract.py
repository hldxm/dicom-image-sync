from __future__ import annotations

import re
import zipfile
from dataclasses import asdict, dataclass
from pathlib import Path

from .engine import ApplicationSpec


V6_CLASSES = {
    "syncJobState": "com/ykys/dicomparser/domain/model/SyncJobState.class",
    "downloadDispatcher": "com/ykys/dicomparser/job/DownloadDispatcher.class",
    "registrationDispatcher": "com/ykys/dicomparser/job/RegistrationDispatcher.class",
    "availabilityVerification": "com/ykys/dicomparser/application/verification/AvailabilityVerificationService.class",
    "syncJobMapper": "com/ykys/dicomparser/mapper/SyncJobMapper.class",
    "syncSeriesMapper": "com/ykys/dicomparser/mapper/SyncSeriesMapper.class",
    "syncEventMapper": "com/ykys/dicomparser/mapper/SyncEventMapper.class",
    "hospitalProfiles": "com/ykys/dicomparser/config/HospitalProfileProperties.class",
    "hospitalOverrides": "com/ykys/dicomparser/config/HospitalProfileProperties$Overrides.class",
    "startupContractValidator": "com/ykys/dicomparser/config/StartupContractValidator.class",
    "studyUidBindResult": "com/ykys/dicomparser/domain/model/StudyUidBindResult.class",
    "ftpScanService": "com/ykys/dicomparser/application/discovery/FtpScanService.class",
    "registrationExamService": "com/ykys/dicomparser/application/registration/RegistrationExamService.class",
}


class ArtifactContractViolation(RuntimeError):
    def __init__(self, report: "ArtifactContractReport"):
        self.report = report
        super().__init__("被测 JAR 不满足 v6 本地测试契约:\n - " + "\n - ".join(report.blockers))


@dataclass(frozen=True)
class ArtifactContractReport:
    jar_path: str
    profile_path: str
    capabilities: dict[str, bool]
    checks: dict[str, bool]
    blockers: tuple[str, ...]

    @property
    def passed(self) -> bool:
        return not self.blockers

    def to_dict(self) -> dict:
        payload = asdict(self)
        payload["passed"] = self.passed
        return payload

    def require_valid(self) -> None:
        if self.blockers:
            raise ArtifactContractViolation(self)


def resolve_jar_path(spec: ApplicationSpec) -> Path:
    candidates = [Path(part) for part in spec.command if part.lower().endswith(".jar")]
    if len(candidates) != 1:
        raise ValueError("application command must contain exactly one JAR argument")
    path = candidates[0]
    return path.resolve() if path.is_absolute() else (spec.cwd / path).resolve()


def resolve_profile_path(spec: ApplicationSpec) -> Path:
    prefix = "--spring.config.location=file:"
    candidates = [part[len(prefix):] for part in spec.command if part.startswith(prefix)]
    if len(candidates) != 1:
        raise ValueError("application command must contain exactly one explicit file Spring profile")
    path = Path(candidates[0])
    return path.resolve() if path.is_absolute() else (spec.cwd / path).resolve()


def inspect_artifact_contract(jar_path: Path, profile_path: Path) -> ArtifactContractReport:
    jar_path = jar_path.resolve()
    profile_path = profile_path.resolve()
    blockers: list[str] = []
    text = profile_path.read_text(encoding="utf-8")
    try:
        with zipfile.ZipFile(jar_path) as archive:
            entries = set(archive.namelist())

            def read(suffix: str) -> bytes | None:
                matches = [name for name in entries if name == suffix or name.endswith("/" + suffix)]
                if len(matches) != 1:
                    return None
                return archive.read(matches[0])

            classes = {name: read(path) for name, path in V6_CLASSES.items()}
    except (OSError, zipfile.BadZipFile) as exc:
        blockers.append(f"被测制品不是可检查 JAR: {type(exc).__name__}: {exc}")
        return ArtifactContractReport(str(jar_path), str(profile_path), {}, {}, tuple(blockers))

    capabilities = {name: value is not None for name, value in classes.items()}
    missing = sorted(name for name, present in capabilities.items() if not present)
    if missing:
        blockers.append(f"JAR 缺少 v6 台账链路类: {missing}")

    states = classes.get("syncJobState") or b""
    required_states = {
        b"DISCOVERED", b"OBSERVING", b"READY", b"TRANSFERRING", b"STAGED", b"PARSED",
        b"REGISTERING", b"REGISTERED", b"APPENDING", b"FTP_BLOCKED", b"EMPTY_SOURCE",
        b"UNPARSEABLE", b"QUARANTINED", b"CANCELLED",
    }
    state_contract = all(value in states for value in required_states)
    if classes.get("syncJobState") is not None and not state_contract:
        blockers.append("SyncJobState 未包含冻结的 14 态")

    props = classes.get("hospitalProfiles") or b""
    overrides = classes.get("hospitalOverrides") or b""
    profile_contract = all(
        token in props and token in overrides
        for token in (b"sourceQuiescenceWindow", b"quietWindow", b"oracleHospitalId")
    )
    if classes.get("hospitalProfiles") is not None and not profile_contract:
        blockers.append("医院配置未同时绑定 sourceQuiescenceWindow/quietWindow/oracleHospitalId")

    startup_validator = classes.get("startupContractValidator") or b""
    startup_gate_contract = b"oracle-hospital-id" in startup_validator
    if classes.get("startupContractValidator") is not None and not startup_gate_contract:
        blockers.append("启动契约门禁未包含 oracle-hospital-id 缺失校验")

    study_bind = classes.get("studyUidBindResult") or b""
    ftp_scan = classes.get("ftpScanService") or b""
    registration = classes.get("registrationExamService") or b""
    v6a_study_conflict = b"CROSS_JOB_CONFLICT" in study_bind
    v6a_unknown_root_watermark = b"selectKnownRoots" in ftp_scan
    # 存量接管批（20260921）起扫尾器重构为独立 PendingArtifactSweeper
    # （方法名 sweepCompletedToAppending）；旧内联方法名作为兼容锚保留。
    v6a_pending_sweep = (
        (b"countPending" in registration and b"sweepPendingToAppending" in registration)
        or b"PendingArtifactSweeper" in registration
    )
    if classes.get("studyUidBindResult") is not None and not v6a_study_conflict:
        blockers.append("被测制品缺少 V6a CROSS_JOB_CONFLICT 原子归属裁决")
    if classes.get("ftpScanService") is not None and not v6a_unknown_root_watermark:
        blockers.append("被测制品缺少 V6a 未知目录水位放行能力")
    if classes.get("registrationExamService") is not None and not v6a_pending_sweep:
        blockers.append("被测制品缺少 V6a 注册完成点 PENDING 扫尾能力")

    datasource_contract = (
        not re.search(r"(?mi)^\s*(?:dwd|cdr):\s*$", text)
        and len(re.findall(r"(?mi)^\s+oracle-hospital-id:\s*\d+\s*$", text)) >= 10
        and bool(re.search(r"(?mi)^\s+quiet-window:\s*[\"']?1s[\"']?\s*$", text))
    )
    if not datasource_contract:
        blockers.append("Profile 未满足 v6 双数据源、逐院 Oracle 院内码与 1s 静默窗口契约")

    checks = {
        "allV6ClassesPresent": not missing,
        "fourteenStatesPresent": state_contract,
        "v6HospitalFieldsBound": profile_contract,
        "oracleHospitalIdStartupGate": startup_gate_contract,
        "v6aStudyUidConflict": v6a_study_conflict,
        "v6aUnknownRootWatermark": v6a_unknown_root_watermark,
        "v6aPendingSweep": v6a_pending_sweep,
        "v6ProfileShape": datasource_contract,
    }
    return ArtifactContractReport(
        str(jar_path), str(profile_path), capabilities, checks, tuple(blockers)
    )
