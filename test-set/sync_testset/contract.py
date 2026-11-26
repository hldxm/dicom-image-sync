from __future__ import annotations

import hashlib
import json
from typing import Any, Iterable

from .database import DatabaseSnapshot
from .manifest import FileEntry


_ROW_FIELDS = {
    "syncJob": (
        "hospital_code", "remote_study_root", "study_instance_uid", "state",
    ),
    "syncArtifacts": (
        "remote_path", "state", "file_size", "sha256", "error_class",
    ),
    "syncSeries": (
        "series_instance_uid", "ftp_code", "modality", "series_number",
    ),
    "syncEvents": (
        "hospital_code", "event_type",
    ),
    "image360": (
        "series_instance_uid", "sop_instance_uid", "document_path", "document_name",
        "storage_id", "ftp_code", "transport_status", "parse_status", "file_type", "domain_id",
    ),
    "oracleStudy": (
        "studyinstanceuid", "hospitalid", "status",
    ),
    "oracleSeries": (
        "studyinstanceuid", "seriesinstanceuid", "storageid", "status",
    ),
    "oracleImage": (
        "seriesinstanceuid", "sopinstanceuid", "documentpath", "documentname", "storageid", "status",
    ),
}


def _scalar(value: Any) -> str | None:
    if value is None:
        return None
    if hasattr(value, "isoformat"):
        return value.isoformat()
    return str(value)


def _normalize_rows(rows: Iterable[dict[str, Any]], fields: tuple[str, ...]) -> list[dict[str, str | None]]:
    normalized = []
    for row in rows:
        lowered = {str(key).lower(): value for key, value in row.items()}
        normalized.append({field: _scalar(lowered.get(field)) for field in fields})
    return sorted(normalized, key=lambda item: json.dumps(item, ensure_ascii=False, sort_keys=True))


def _fingerprint(value: list[dict[str, Any]]) -> dict[str, Any]:
    encoded = json.dumps(value, ensure_ascii=False, sort_keys=True, separators=(",", ":")).encode("utf-8")
    return {"count": len(value), "sha256": hashlib.sha256(encoded).hexdigest()}


def contract_fingerprints(snapshot: DatabaseSnapshot, files: Iterable[FileEntry]) -> dict[str, dict[str, Any]]:
    """Return stable external-contract fingerprints with generated IDs and timestamps removed."""
    row_sets = {
        "syncJob": snapshot.job,
        "syncArtifacts": snapshot.artifacts,
        "syncSeries": snapshot.ledger_series,
        "syncEvents": snapshot.events,
        "image360": snapshot.image360,
        "oracleStudy": snapshot.oracle_study,
        "oracleSeries": snapshot.oracle_series,
        "oracleImage": snapshot.oracle_image,
    }
    result = {
        name: _fingerprint(_normalize_rows(row_sets[name], fields))
        for name, fields in _ROW_FIELDS.items()
    }
    normalized_files = [
        {"relativePath": item.relative_path, "size": item.size, "sha256": item.sha256}
        for item in sorted(files, key=lambda entry: entry.relative_path)
    ]
    result["files"] = _fingerprint(normalized_files)
    return result
