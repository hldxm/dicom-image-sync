from __future__ import annotations

import json
import os
import re
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any

from .engine import ApplicationSpec
from .safety import (
    SafetyViolation,
    assert_local_database_name,
    assert_local_endpoint,
    assert_under_test_root,
    assert_within_or_equal,
)


@dataclass(frozen=True)
class MySqlConfig:
    host: str
    port: int
    database: str
    user: str
    password_env: str

    @property
    def password(self) -> str:
        value = os.environ.get(self.password_env)
        if not value:
            raise SafetyViolation(f"missing password environment variable: {self.password_env}")
        return value


@dataclass(frozen=True)
class OracleConfig:
    dsn: str
    user: str
    password_env: str

    @property
    def password(self) -> str:
        value = os.environ.get(self.password_env)
        if not value:
            raise SafetyViolation(f"missing password environment variable: {self.password_env}")
        return value


@dataclass(frozen=True)
class LocalConfig:
    path: Path
    test_root: Path
    results_root: Path
    mysql360: MySqlConfig
    oracle: OracleConfig
    application: ApplicationSpec
    hooks: dict[str, list[str]] = field(default_factory=dict)
    cycle_seconds: float = 2.0
    deadlines: dict[str, float] = field(default_factory=dict)

    @classmethod
    def load(cls, path: Path) -> "LocalConfig":
        path = path.resolve()
        data = json.loads(path.read_text(encoding="utf-8"))
        base = path.parent

        def resolve(value: str) -> Path:
            candidate = Path(value)
            return candidate.resolve() if candidate.is_absolute() else (base / candidate).resolve()

        def mysql(item: dict[str, Any]) -> MySqlConfig:
            return MySqlConfig(
                host=str(item["host"]),
                port=int(item["port"]),
                database=str(item["database"]),
                user=str(item["user"]),
                password_env=str(item["passwordEnv"]),
            )

        oracle_data = data["oracle"]
        application = ApplicationSpec.from_dict("application-under-test", data["application"], base)
        config = cls(
            path=path,
            test_root=resolve(data["testRoot"]),
            results_root=resolve(data["resultsRoot"]),
            mysql360=mysql(data["mysql360"]),
            oracle=OracleConfig(str(oracle_data["dsn"]), str(oracle_data["user"]), str(oracle_data["passwordEnv"])),
            application=application,
            hooks={name: [str(part) for part in command] for name, command in data.get("hooks", {}).items()},
            cycle_seconds=float(data.get("cycleSeconds", 2.0)),
            deadlines={str(k): float(v) for k, v in data.get("deadlines", {}).items()},
        )
        config.validate()
        return config

    def validate(self) -> None:
        assert_local_endpoint(f"{self.mysql360.host}:{self.mysql360.port}")
        assert_local_endpoint(self.oracle.dsn)
        assert_local_database_name(self.mysql360.database)
        if "LOCALTEST" not in self.oracle.user.upper():
            raise SafetyViolation("Oracle test user must contain LOCALTEST")
        self.test_root.mkdir(parents=True, exist_ok=True)
        self.results_root.mkdir(parents=True, exist_ok=True)
        assert_under_test_root(self.test_root / "probe", self.test_root)
        if self.test_root == self.results_root:
            raise SafetyViolation("testRoot and resultsRoot must be different directories")
        if self.cycle_seconds <= 0:
            raise SafetyViolation("cycleSeconds must be positive")
        test_set_root = Path(__file__).resolve().parents[1]
        assert_within_or_equal(self.test_root, test_set_root / "work", "testRoot")
        assert_within_or_equal(self.results_root, test_set_root / "results", "resultsRoot")
        profile_root = (self.path.parent.parent / "profiles").resolve()
        spec = self.application
        profile_arguments = [
            item.split("file:", 1)[1]
            for item in spec.command
            if "spring.config.location=file:" in item
        ]
        if len(profile_arguments) != 1:
            raise SafetyViolation("application must use exactly one explicit LOCALTEST Spring profile")
        profile = Path(profile_arguments[0])
        if not profile.is_absolute():
            profile = (spec.cwd / profile).resolve()
        else:
            profile = profile.resolve()
        try:
            profile.relative_to(profile_root)
        except ValueError as exc:
            raise SafetyViolation(f"application profile escapes the test-set profile directory: {profile}") from exc
        if not profile.name.endswith("-local.yml") or not profile.is_file():
            raise SafetyViolation(f"application profile must be an existing *-local.yml file: {profile}")
        _validate_local_profile(profile)
        _validate_shard_bindings(self, profile)

    def deadline_for(self, deadline_class: str) -> float:
        return self.deadlines.get(deadline_class, self.deadlines.get("default", 120.0))


def _indented_block(text: str, header_pattern: str) -> str:
    """Extract one YAML mapping block (header line + deeper-indented body)."""
    for index, line in enumerate(text.splitlines()):
        if not re.match(header_pattern, line):
            continue
        indent = len(line) - len(line.lstrip())
        collected = [line]
        for follower in text.splitlines()[index + 1:]:
            if follower.strip() and (len(follower) - len(follower.lstrip())) <= indent:
                break
            collected.append(follower)
        return "\n".join(collected)
    return ""


_FROZEN_HOSPITALS = ("xxx3", "xxx1", "xxx2", "xxx4", "xxx5", "xxx6", "xxx7", "xxx8", "xxx9", "xxx10")


def _validate_local_profile(path: Path, main_segment: bool = True) -> None:
    text = path.read_text(encoding="utf-8")
    for raw_url in re.findall(r"(?mi)^\s*url:\s*([^\s#]+)", text):
        if raw_url.startswith("jdbc:mysql://"):
            assert_local_endpoint(raw_url[len("jdbc:"):])
        elif raw_url.startswith("jdbc:oracle:thin:@"):
            authority = raw_url.split("@", 1)[1].lstrip("/")
            host = re.split(r"[:/]", authority, maxsplit=1)[0]
            assert_local_endpoint(f"{host}:1")
        else:
            raise SafetyViolation(f"unsupported or non-local JDBC URL in {path.name}: {raw_url}")
    for server in re.findall(r"(?mi)^\s*server:\s*([^\s#]+)", text):
        assert_local_endpoint(f"{server}:1")
    usernames = re.findall(r"(?mi)^\s*username:\s*([^\s#]+)", text)
    if not usernames or any("localtest" not in username.lower() for username in usernames):
        raise SafetyViolation(f"all datasource and FTP usernames must be LOCALTEST-only in {path.name}")
    passwords = re.findall(r"(?mi)^\s*password:\s*([^\s#]+)", text)
    if not passwords or any(not password.startswith("${LOCALTEST_") for password in passwords):
        raise SafetyViolation(f"profile passwords must come from LOCALTEST environment variables in {path.name}")
    if "${LOCALTEST_FINAL_ROOT}" not in text:
        raise SafetyViolation(f"profile final paths must use LOCALTEST_FINAL_ROOT in {path.name}")
    if re.search(r"(?mi)^\s*(?:dwd|cdr):\s*$", text):
        raise SafetyViolation(f"v6 profile must not configure retired cdr/DWD datasources: {path.name}")
    hospital_blocks = re.findall(r"(?mi)^\s{4}(xxx3|xxx1|xxx2|xxx4|xxx5|xxx6|xxx7|xxx8|xxx9|xxx10):\s*", text)
    if len(set(hospital_blocks)) != 10:
        raise SafetyViolation(f"profile must define all 10 frozen hospitals: {path.name}")
    if len(re.findall(r"(?mi)^\s+oracle-hospital-id:\s*\d+\s*$", text)) < 10:
        raise SafetyViolation(f"every registration hospital must define oracle-hospital-id: {path.name}")
    # YAML anchors allow nine hospitals to inherit quiet-window/discovery from
    # the first block; require one explicit frozen value and the shared anchor.
    if not re.search(r"(?mi)^\s+quiet-window:\s*[\"']?1s[\"']?\s*$", text):
        raise SafetyViolation(f"v6 LOCALTEST profile must freeze quiet-window to 1s: {path.name}")
    if not re.search(r"(?mi)^\s+claim-lease:\s*[\"']?3s[\"']?\s*$", text):
        raise SafetyViolation(f"v6 LOCALTEST profile must freeze claim-lease to 3s: {path.name}")
    if "ftp-code: LOCALFTP" not in text:
        raise SafetyViolation(f"every inherited v6 hospital profile needs a LOCALFTP discovery endpoint: {path.name}")

    # PR-V5 定期复核基线：主段与发现段都开着复核调度（5s 一轮），
    # D14 自愈断言与 _review_scheduler_rechecks 实账依赖它。
    verification = _indented_block(text, r"^\s{2}verification:\s*$")
    for needle in ("enabled: true", "scheduler-enabled: true"):
        if needle not in verification:
            raise SafetyViolation(
                f"v6 profile must enable scheduled rechecks (sync.verification.{needle}): {path.name}"
            )
    if not re.search(r"recheck-window-hours:\s*[1-9]", verification) or not re.search(
        r"sample-limit:\s*[1-9]", verification
    ):
        raise SafetyViolation(f"v6 profile must set a non-zero recheck window/sample limit: {path.name}")
    # 13.3 排空门禁基线：E06 依赖 ${LOCALTEST_WORK_ROOT}/drain-marker。
    drain = _indented_block(text, r"^\s{2}drain:\s*$")
    if "marker-file" not in drain or "${LOCALTEST_WORK_ROOT}" not in drain:
        raise SafetyViolation(
            f"v6 profile must bind sync.drain.marker-file to LOCALTEST_WORK_ROOT: {path.name}"
        )
    discovery = _indented_block(text, r"^\s{2}discovery:\s*$")
    if main_segment and "enabled: false" not in discovery:
        raise SafetyViolation(
            f"主段 profile 必须保持发现层关闭（E 族走 discovery-local.yml 专用段）: {path.name}"
        )


def validate_discovery_profile(path: Path) -> None:
    """E 族发现段专用 profile（discovery-local.yml 及分片变体）的形状校验。

    逐院端点隔离 + study-dir-depth=3 是发现段素材布局的硬前提：
    BatchSnapshotService 扫描端点根+remote_study_root（无发现根前缀），
    按院隔离只能靠端点 remote-path 承担（见 profile 头部注释）。
    """
    if not path.is_file():
        raise SafetyViolation(f"E 族发现段专用 profile 缺失: {path}")
    _validate_local_profile(path, main_segment=False)
    text = path.read_text(encoding="utf-8")
    discovery = _indented_block(text, r"^\s{2}discovery:\s*$")
    for needle in ("enabled: true", "scheduler-enabled: true"):
        if needle not in discovery:
            raise SafetyViolation(
                f"发现段 profile 必须打开 FTP 直扫 (sync.discovery.{needle}): {path.name}"
            )
    if not re.search(r"scheduler-cron:", discovery):
        raise SafetyViolation(f"发现段 profile 必须显式配置扫描节奏: {path.name}")
    codes = re.findall(r"(?mi)^\s*code:\s*(LOCALFTP_[A-Z0-9]+)\s*$", text)
    # calcc = 非空 discovery-root 院变体（审核批 1 §2.2/§四，E10 深树形/
    # E12 钉院专用，不进 9 院轮换）——端点数 10 或 11 均合法。
    expected_endpoints = len(_FROZEN_HOSPITALS) + 1 if "LOCALFTP_CALCC" in codes else len(_FROZEN_HOSPITALS)
    if len(codes) != expected_endpoints or len(set(codes)) != len(codes):
        raise SafetyViolation(
            f"发现段 profile 需要 {expected_endpoints} 个互不重复的 LOCALFTP_* 按院端点: {path.name}"
        )
    remote_paths = re.findall(r"(?mi)^\s*remote-path:\s*/(\S+)\s*$", text)
    expected_roots = sorted((*_FROZEN_HOSPITALS, "calcc")) if "LOCALFTP_CALCC" in codes else sorted(_FROZEN_HOSPITALS)
    if sorted(remote_paths) != expected_roots or len(remote_paths) != expected_endpoints:
        raise SafetyViolation(
            f"发现段端点 remote-path 必须逐一对应院根目录: {sorted(remote_paths)}"
        )
    # 锚点块（xxx3 首块）必须显式给出深度 3；其余医院经 <<: *discovery-defaults 继承。
    anchor_block = _indented_block(text, r"^\s+discovery: &discovery-defaults\s*$")
    if "study-dir-depth: 3" not in anchor_block or "scan-mode: FULL" not in anchor_block:
        raise SafetyViolation(
            f"&discovery-defaults 锚点块必须显式冻结 study-dir-depth: 3 与 scan-mode: FULL: {path.name}"
        )
    for hospital in _FROZEN_HOSPITALS:
        block = _indented_block(text, rf"^\s{{4}}{hospital}:\s*(?:&\S+)?\s*$")
        if not block:
            raise SafetyViolation(f"发现段 profile 缺少医院块: {hospital} ({path.name})")
        if f"ftp-code: LOCALFTP_{hospital.upper()}" not in block:
            raise SafetyViolation(
                f"{hospital} 的 discovery.ftp-code 必须指向本院端点 LOCALFTP_{hospital.upper()}: {path.name}"
            )
        if "study-dir-depth: 3" not in block and "<<: *discovery-defaults" not in block:
            raise SafetyViolation(
                f"{hospital} 的 discovery.study-dir-depth 必须为 3（显式或经 *discovery-defaults 继承）: {path.name}"
            )


def _validate_shard_bindings(config: LocalConfig, profile: Path) -> None:
    port_keys = {
        "LOCALTEST_MYSQL360_PORT",
        "LOCALTEST_ORACLE_PORT",
        "LOCALTEST_FTP_PORT",
    }
    present = port_keys.intersection(config.application.env)
    if not present:
        return
    if present != port_keys:
        missing = sorted(port_keys - present)
        raise SafetyViolation(f"shard application environment is missing port bindings: {missing}")
    try:
        bound_ports = {key: int(config.application.env[key]) for key in port_keys}
    except ValueError as exc:
        raise SafetyViolation("shard application port bindings must be integers") from exc
    oracle_match = re.match(r"^[^:]+:(\d+)(?:/|$)", config.oracle.dsn)
    if not oracle_match:
        raise SafetyViolation(f"unsupported Oracle DSN for shard validation: {config.oracle.dsn}")
    expected = {
        "LOCALTEST_MYSQL360_PORT": config.mysql360.port,
        "LOCALTEST_ORACLE_PORT": int(oracle_match.group(1)),
    }
    for key, expected_port in expected.items():
        if bound_ports[key] != expected_port:
            raise SafetyViolation(f"{key} must match the harness endpoint port {expected_port}")
    profile_text = profile.read_text(encoding="utf-8")
    for key in port_keys:
        if "${" + key + ":" not in profile_text:
            raise SafetyViolation(f"shard profile does not bind {key}: {profile}")

    for hook_name in ("startFtp", "ftpPermanentOff", "blockExternal", "releaseExternal"):
        command = config.hooks.get(hook_name, [])
        try:
            port_index = command.index("-Port")
            hook_port = int(command[port_index + 1])
        except (ValueError, IndexError) as exc:
            raise SafetyViolation(f"shard hook {hook_name} must declare an explicit -Port") from exc
        if hook_port != bound_ports["LOCALTEST_FTP_PORT"]:
            raise SafetyViolation(f"shard hook {hook_name} uses FTP port {hook_port}, expected {bound_ports['LOCALTEST_FTP_PORT']}")

    compose_hooks = ("stopMysql360", "startMysql360", "stopOracle", "startOracle")
    projects: set[str] = set()
    env_files: set[str] = set()
    for hook_name in compose_hooks:
        command = config.hooks.get(hook_name, [])
        try:
            projects.add(command[command.index("-p") + 1])
            env_files.add(command[command.index("--env-file") + 1])
        except (ValueError, IndexError) as exc:
            raise SafetyViolation(f"shard compose hook {hook_name} must declare -p and --env-file") from exc
    if len(projects) != 1 or len(env_files) != 1:
        raise SafetyViolation("all shard compose hooks must use one consistent project and environment file")
    if ".example." not in config.path.name:
        env_file = Path(next(iter(env_files)))
        if not env_file.is_absolute():
            env_file = (config.path.parent / env_file).resolve()
        if not env_file.is_file():
            raise SafetyViolation(f"shard Compose environment file does not exist: {env_file}")
