from __future__ import annotations

from dataclasses import asdict, dataclass, field
from enum import Enum
from typing import Any


class Category(str, Enum):
    NORMAL = "normal"
    RECOVERABLE = "recoverable"
    PERMANENT = "permanent"
    HIGH_RISK = "high-risk"


class ExpectedKind(str, Enum):
    COMPLETED = "completed"
    REJECTED = "rejected"
    ATTENTION = "attention"


KNOWN_JOB_STATES = {
    "DISCOVERED", "OBSERVING", "READY", "TRANSFERRING", "STAGED", "PARSED",
    "REGISTERING", "REGISTERED", "APPENDING", "FTP_BLOCKED", "EMPTY_SOURCE",
    "UNPARSEABLE", "QUARANTINED", "CANCELLED",
}


@dataclass(frozen=True)
class FamilyDefinition:
    family_id: str
    category: Category
    title: str
    full_count: int
    smoke_count: int
    expected_kind: ExpectedKind
    expected_state: str
    fault_type: str | None = None
    tags: tuple[str, ...] = ()

    def validate(self) -> None:
        if not self.family_id or self.full_count < 1 or self.smoke_count < 0:
            raise ValueError(f"invalid family definition: {self}")
        if self.expected_state not in KNOWN_JOB_STATES:
            raise ValueError(f"unsupported sync_job state: {self.expected_state}")


@dataclass(frozen=True)
class CasePlan:
    case_id: str
    ordinal: int
    seed: int
    family_id: str
    title: str
    category: Category
    hospital_profile: str
    modality: str
    file_format: str
    file_count: int
    series_count: int
    study_uid: str
    series_uids: tuple[str, ...]
    expected_kind: ExpectedKind
    expected_final_state: str
    deadline_class: str
    fault: dict[str, Any] = field(default_factory=dict)
    initial: dict[str, Any] = field(default_factory=dict)
    expected: dict[str, Any] = field(default_factory=dict)
    tags: tuple[str, ...] = ()

    def validate(self) -> None:
        if self.file_count < 0 or self.series_count < 1:
            raise ValueError(f"invalid counts for {self.case_id}")
        if len(self.series_uids) != self.series_count:
            raise ValueError(f"series UID count mismatch for {self.case_id}")
        if len(self.study_uid) > 64:
            raise ValueError(f"Study UID too long for {self.case_id}")
        if self.family_id != "C04":
            for uid in self.series_uids:
                if len(uid) > 64:
                    raise ValueError(f"Series UID too long for {self.case_id}")
        if self.expected_final_state not in KNOWN_JOB_STATES:
            raise ValueError(f"unsupported expected state for {self.case_id}: {self.expected_final_state}")
        if not self.case_id.startswith(self.family_id + "-"):
            raise ValueError(f"case ID/family mismatch: {self.case_id}")

    def to_dict(self) -> dict[str, Any]:
        data = asdict(self)
        data["category"] = self.category.value
        data["expected_kind"] = self.expected_kind.value
        data["series_uids"] = list(self.series_uids)
        data["tags"] = list(self.tags)
        return data

    @classmethod
    def from_dict(cls, data: dict[str, Any]) -> "CasePlan":
        converted = dict(data)
        converted["category"] = Category(converted["category"])
        converted["expected_kind"] = ExpectedKind(converted["expected_kind"])
        converted["series_uids"] = tuple(converted["series_uids"])
        converted["tags"] = tuple(converted.get("tags", ()))
        plan = cls(**converted)
        plan.validate()
        return plan


@dataclass
class CaseResult:
    case_id: str
    application: str
    verdict: str
    category: str
    family_id: str
    expected_state: str
    actual_state: str | None
    duration_seconds: float
    failures: list[str] = field(default_factory=list)
    evidence: dict[str, Any] = field(default_factory=dict)

    def to_dict(self) -> dict[str, Any]:
        return asdict(self)
