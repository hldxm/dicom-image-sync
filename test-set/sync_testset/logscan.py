"""Scan v6 immediate availability-verification evidence from JAR stdout."""

from __future__ import annotations

import re
from dataclasses import dataclass
from pathlib import Path


PASS_SIGNATURE = "可见性验证通过: job="
FAIL_SIGNATURE = "可见性验证未通过（状态保持REGISTERED，人工核查）: job="


@dataclass(frozen=True)
class VerificationEvent:
    kind: str
    key: str  # sync_job.id
    line: str

    @property
    def passed(self) -> bool:
        return self.kind == "pass"


def _decode_views(raw: bytes) -> list[str]:
    return [raw.decode("utf-8", errors="replace"), raw.decode("gbk", errors="replace")]


def scan_verification_events(raw: bytes) -> list[VerificationEvent]:
    events: list[VerificationEvent] = []
    seen: set[tuple[str, str]] = set()
    for text in _decode_views(raw):
        for line in text.splitlines():
            for signature, kind in ((PASS_SIGNATURE, "pass"), (FAIL_SIGNATURE, "fail")):
                index = line.find(signature)
                if index < 0:
                    continue
                rest = line[index + len(signature):]
                match = re.match(r"(\d+)", rest)
                if not match:
                    continue
                key = match.group(1)
                marker = (kind, key)
                if marker in seen:
                    continue
                seen.add(marker)
                events.append(VerificationEvent(kind, key, line.strip()))
    return events


class JarLogObserver:
    def __init__(self, log_path: Path):
        self.log_path = log_path

    def mark(self) -> int:
        try:
            return self.log_path.stat().st_size
        except OSError:
            return 0

    def read(self, mark: int) -> list[VerificationEvent]:
        try:
            raw = self.log_path.read_bytes()
        except OSError:
            return []
        return scan_verification_events(raw[mark:])
