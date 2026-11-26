from __future__ import annotations

import hashlib
import json
from dataclasses import asdict, dataclass
from pathlib import Path
from typing import Iterable


@dataclass(frozen=True)
class FileEntry:
    relative_path: str
    size: int
    sha256: str


def sha256_file(path: Path, chunk_size: int = 1024 * 1024) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        while chunk := stream.read(chunk_size):
            digest.update(chunk)
    return digest.hexdigest()


def build_manifest(root: Path) -> list[FileEntry]:
    root = root.resolve()
    if not root.exists():
        return []
    entries: list[FileEntry] = []
    for path in sorted(root.rglob("*")):
        if path.is_symlink():
            raise ValueError(f"symlink is not allowed in a test manifest: {path}")
        if path.is_file():
            relative = path.resolve().relative_to(root).as_posix()
            entries.append(FileEntry(relative, path.stat().st_size, sha256_file(path)))
    return entries


def build_manifest_roots(root: Path, relative_roots: Iterable[Path]) -> list[FileEntry]:
    root = root.resolve()
    entries: list[FileEntry] = []
    visited: set[Path] = set()
    for relative_root in relative_roots:
        scope = (root / relative_root).resolve()
        scope.relative_to(root)
        if scope in visited or not scope.exists():
            continue
        visited.add(scope)
        for path in sorted(scope.rglob("*")):
            if path.is_symlink():
                raise ValueError(f"symlink is not allowed in a test manifest: {path}")
            if path.is_file():
                relative = path.resolve().relative_to(root).as_posix()
                entries.append(FileEntry(relative, path.stat().st_size, sha256_file(path)))
    return sorted(entries, key=lambda item: item.relative_path)


def write_manifest(entries: Iterable[FileEntry], path: Path) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps([asdict(item) for item in entries], ensure_ascii=False, indent=2), encoding="utf-8")


def read_manifest(path: Path) -> list[FileEntry]:
    return [FileEntry(**item) for item in json.loads(path.read_text(encoding="utf-8"))]


def compare_manifests(expected: Iterable[FileEntry], actual: Iterable[FileEntry]) -> list[str]:
    expected_map = {item.relative_path: item for item in expected}
    actual_map = {item.relative_path: item for item in actual}
    failures: list[str] = []
    for missing in sorted(expected_map.keys() - actual_map.keys()):
        failures.append(f"missing file: {missing}")
    for extra in sorted(actual_map.keys() - expected_map.keys()):
        failures.append(f"extra file: {extra}")
    for common in sorted(expected_map.keys() & actual_map.keys()):
        exp, got = expected_map[common], actual_map[common]
        if exp.size != got.size:
            failures.append(f"size mismatch: {common}: expected={exp.size}, actual={got.size}")
        if exp.sha256 != got.sha256:
            failures.append(f"sha256 mismatch: {common}: expected={exp.sha256}, actual={got.sha256}")
    return failures
