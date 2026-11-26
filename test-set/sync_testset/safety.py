from __future__ import annotations

import ipaddress
import os
import re
from pathlib import Path
from urllib.parse import urlparse


LOCAL_NAME_RE = re.compile(r"(^|[_-])local(test)?($|[_-])", re.IGNORECASE)
LOCAL_UID_PREFIX = "1.2.826.0.1.3680043.10.9999."


class SafetyViolation(RuntimeError):
    pass


def is_loopback_host(host: str) -> bool:
    value = host.strip().lower().strip("[]")
    if value in {"localhost", "localhost.localdomain"}:
        return True
    try:
        return ipaddress.ip_address(value).is_loopback
    except ValueError:
        return False


def assert_local_endpoint(endpoint: str) -> None:
    parsed = urlparse(endpoint if "://" in endpoint else f"tcp://{endpoint}")
    host = parsed.hostname or ""
    if not is_loopback_host(host):
        raise SafetyViolation(f"non-loopback endpoint is forbidden: {host or endpoint}")


def assert_local_database_name(name: str) -> None:
    if not LOCAL_NAME_RE.search(name):
        raise SafetyViolation(f"database/schema name must contain local or localtest boundary: {name}")


def assert_local_uid(uid: str) -> None:
    if not uid.startswith(LOCAL_UID_PREFIX):
        raise SafetyViolation(f"UID is outside LOCALTEST OID root: {uid}")


def assert_under_test_root(path: Path, test_root: Path) -> Path:
    resolved = path.resolve()
    root = test_root.resolve()
    try:
        resolved.relative_to(root)
    except ValueError as exc:
        raise SafetyViolation(f"path escapes test root: {resolved}") from exc
    if resolved == root:
        raise SafetyViolation("destructive or generated target must not be the broad test root itself")
    return resolved


def assert_within_or_equal(path: Path, allowed_root: Path, label: str) -> Path:
    resolved = path.resolve()
    allowed = allowed_root.resolve()
    try:
        resolved.relative_to(allowed)
    except ValueError as exc:
        raise SafetyViolation(f"{label} must stay under {allowed}: {resolved}") from exc
    return resolved


def require_localtest_ack() -> None:
    if os.environ.get("LOCALTEST_ACK") != "I_UNDERSTAND_LOCAL_ONLY":
        raise SafetyViolation("set LOCALTEST_ACK=I_UNDERSTAND_LOCAL_ONLY before integration execution")
