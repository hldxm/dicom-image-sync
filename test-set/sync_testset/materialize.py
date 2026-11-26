from __future__ import annotations

import hashlib
import json
import os
import posixpath
import random
import re
import shutil
import time
from dataclasses import dataclass, replace
from pathlib import Path

from .dicom_factory import dicom_bytes, write_dicom, write_jpeg, write_malformed, write_pk
from .manifest import FileEntry, build_manifest_roots, write_manifest
from .models import CasePlan
from .safety import assert_under_test_root


@dataclass(frozen=True)
class MaterializedCase:
    case_root: Path
    ftp_root: Path
    final_root: Path
    expected_final_root: Path
    final_case_roots: tuple[Path, ...]
    series_paths: tuple[str, ...]
    remote_study_root: str
    source_manifest: tuple[FileEntry, ...]
    expected_final_manifest: tuple[FileEntry, ...]
    actual_file_count: int
    limited: bool

    @property
    def endpoint_study_root(self) -> str:
        """Study root relative to the hospital FTP endpoint root.

        Discovery-segment layouts are always "<hospital>/cases/<id>/study-N";
        sync_job.remote_study_root stores the same path without the hospital
        prefix because the per-hospital endpoint root already carries it.
        """
        stripped = self.remote_study_root.lstrip("/")
        parts = stripped.split("/", 1)
        return parts[1] if len(parts) == 2 else parts[0]


def _series_layout(case: CasePlan, series_index: int) -> tuple[Path, Path]:
    case_token = Path("cases") / case.case_id
    transport_key = "xxx11" if case.hospital_profile.startswith("xxx11") else case.hospital_profile
    if case.initial.get("calendarLayout"):
        # E10 非法月份目录：检查根 <年>/<月>/<caseId>（平面形）或
        # CC/<年>/<月>/<caseId>（深树形——xxx2 发现段 depth-4 专属配置，
        # CC 是端点根下的物理首段）。必须先于 xxx2 主段布局分支判定。
        calendar = case.initial["calendarLayout"]
        prefix = Path(str(case.initial.get("discoveryRootPrefix") or "")) if str(case.initial.get("discoveryRootPrefix") or "") else Path()
        study_root = prefix / Path(calendar["year"]) / str(calendar["month"]) / case.case_id
        series_dir = study_root / f"series-{series_index + 1:03d}"
        if case.initial.get("discoveryDriven"):
            return (
                Path(case.hospital_profile) / series_dir,
                Path(transport_key) / case.hospital_profile / series_dir,
            )
        return series_dir, Path(transport_key) / series_dir
    if case.initial.get("discoveryRootPrefix"):
        # E12：检查树落在端点根子目录 CC/ 之下（xxx2 发现段 depth-4，
        # 审核批 1 §四端点根子目录形态），物理路径多一层。
        prefix = Path(str(case.initial["discoveryRootPrefix"]))
        series_dir = prefix / case_token / f"study-{case.ordinal:05d}" / f"series-{series_index + 1:03d}"
        if case.initial.get("discoveryDriven"):
            return (
                Path(case.hospital_profile) / series_dir,
                Path(transport_key) / case.hospital_profile / series_dir,
            )
        return series_dir, Path(transport_key) / series_dir
    if case.hospital_profile == "xxx2":
        variants = ("20230913_1", "20230914_4", "20230914_10")
        # v6 的一个 sync_job 必须对应一个检查根；同一检查的所有 Series
        # 必须留在同一个日期/检查目录下，不能像旧 DWD 造数那样跨根拼装。
        date_path = variants[case.ordinal % len(variants)]
        bucket = "image1" if date_path < "20230914_10" or date_path.startswith("20230914_4") else "image2"
        remote_path = Path(bucket) / date_path / case_token / f"series-{series_index + 1:03d}"
        final_path = Path(transport_key) / date_path / case_token / f"series-{series_index + 1:03d}"
        return remote_path, final_path
    series_dir = case_token / f"study-{case.ordinal:05d}" / f"series-{series_index + 1:03d}"
    if case.initial.get("discoveryDriven"):
        # 发现段按院端点隔离：源文件落在 ftp/<hospital>/cases/...。产品的
        # 最终路径按 FTP 全路径（含院码段）拼接在 final-root 之下，即
        # <transport>/<hospital>/cases/...——期望清单必须同构，否则首轮
        # 发布后全部文件按"missing"误判（2026-09-01 实跑 E01 证实）。
        return (
            Path(case.hospital_profile) / series_dir,
            Path(transport_key) / case.hospital_profile / series_dir,
        )
    return series_dir, Path(transport_key) / series_dir


def _case_scope(path: Path, case_id: str, token: str | None = None) -> Path:
    """从 series 级路径回溯检查根：优先 cases/<caseId> 段，其次按精确
    目录名匹配（E10 日历树的检查根就是 <caseId> 本身，树里没有 cases 段；
    control 检查根 <caseId>-CTL 同理按 token 精确匹配）。"""
    target = token or case_id
    parts = path.parts
    for index in range(len(parts) - 1):
        if parts[index] == "cases" and parts[index + 1] == case_id and token is None:
            return Path(*parts[:index + 2])
        if parts[index] == target:
            return Path(*parts[:index + 1])
    raise ValueError(f"path has no case scope for {case_id}/{target}: {path}")


def _calendar_control_layout(case: CasePlan) -> tuple[Path, Path] | None:
    """E10 对照检查（正常月目录）的 remote/final series 布局。"""
    control = case.initial.get("calendarControl")
    if not control:
        return None
    transport_key = "xxx11" if case.hospital_profile.startswith("xxx11") else case.hospital_profile
    prefix = Path(str(case.initial.get("discoveryRootPrefix") or "")) if str(case.initial.get("discoveryRootPrefix") or "") else Path()
    series_dir = (
        prefix / str(control["year"]) / str(control["month"])
        / f"{case.case_id}-CTL" / "series-001"
    )
    return (
        Path(case.hospital_profile) / series_dir,
        Path(transport_key) / case.hospital_profile / series_dir,
    )


def _case_scopes(case: CasePlan, final_side: bool, *, include_control: bool = False) -> tuple[Path, ...]:
    """检查根 scope 集合。

    include_control=False（缺省）只含主检查——MaterializedCase 的比对/
    期望清单用这档：对照检查（<caseId>-CTL）的 image360 行不在用例快照
    查询定界内（路径定界按 /<caseId>/ 中缀，-CTL 后缀天然分离），把对照
    文件算进期望会造成行数口径失配。include_control=True 供目录清理与
    收卷回收用：对照源目录留在端点上会被后续轮重扫"复活"。
    """
    scopes = set()
    for series_index in range(case.series_count):
        if case.family_id == "D06":
            remote = Path("cases") / case.case_id / "shared-path"
            transport_key = "xxx11" if case.hospital_profile.startswith("xxx11") else case.hospital_profile
            final = Path(transport_key) / remote
        else:
            remote, final = _series_layout(case, series_index)
        scopes.add(_case_scope(final if final_side else remote, case.case_id))
    control = _calendar_control_layout(case)
    if control is not None and include_control:
        control_remote, control_final = control
        scopes.add(_case_scope(
            control_final if final_side else control_remote,
            case.case_id, token=f"{case.case_id}-CTL",
        ))
    return tuple(sorted(scopes, key=lambda item: item.as_posix()))


def case_source_scopes(case: CasePlan) -> tuple[Path, ...]:
    """协调器复用的源侧 scope 集合（含 E10 对照检查）。"""
    return _case_scopes(case, final_side=False, include_control=True)


def discard_source_material(case: CasePlan, materialized: MaterializedCase) -> list[str]:
    """收卷时回收本例 FTP 源目录，返回已删除的 scope 列表。

    E 段每例 setup 清本院扫描游标会触发 FULL 重扫；已收卷用例的源目录
    若仍留在端点上，会被重新发现入账（复活 job 二次走链、二次写 Oracle，
    run 1788314446 的 61 行复活残留即此机制）。调用方必须保证先删目录、
    再清台账行与游标——顺序反了等于清完即复活。
    """
    removed: list[str] = []
    for scope in _case_scopes(case, final_side=False, include_control=True):
        target = assert_under_test_root(materialized.ftp_root / scope, materialized.ftp_root)
        if target.exists():
            shutil.rmtree(target)
            removed.append(scope.as_posix())
    return removed


def _file_names(case: CasePlan, count: int) -> list[str]:
    names: list[str] = []
    for i in range(1, count + 1):
        if case.file_format == "DCM":
            names.append(f"LOCALTEST_{i:05d}.DCM")
        elif case.file_format == "numeric":
            names.append(f"LOCALTEST_{i:05d}.{i % 1000:03d}")
        elif case.file_format in {"dcm.pk", "dic.pk", "dic.PK"}:
            names.append(f"LOCALTEST_{i:05d}.{case.file_format}")
        elif case.file_format == "mixed-jpg" and i % 5 == 0:
            names.append(f"LOCALTEST_{i:05d}.jpg")
        elif case.file_format in {"truncated-dicom", "zip-slip", "compression-bomb", "path-traversal"}:
            names.append("LOCALTEST_BAD.dcm.pk" if case.file_format in {"zip-slip", "compression-bomb"} else "LOCALTEST_BAD.dcm")
        else:
            names.append(f"LOCALTEST_{i:05d}.dcm")
    return names


def _normalized_name(name: str) -> str:
    result = name.replace(".pk", "").replace(".PK", "")
    result = result.replace(".dic", ".dcm")
    if re.search(r"\.\d+$", result):
        result += ".dcm"
    return result


def materialize_case(case: CasePlan, work_root: Path, file_limit: int | None = None) -> MaterializedCase:
    case.validate()
    case_root = assert_under_test_root(work_root / "cases" / case.case_id, work_root)
    if case_root.exists():
        shutil.rmtree(case_root)
    ftp_root = work_root / "ftp"
    final_root = work_root / "final"
    expected_root = work_root / "expected"
    events_root = case_root / "events"
    for path in (ftp_root, final_root, expected_root, events_root):
        path.mkdir(parents=True, exist_ok=True)

    source_case_roots = _case_scopes(case, final_side=False, include_control=True)
    final_case_roots = _case_scopes(case, final_side=True)
    for base, scopes in (
        (ftp_root, source_case_roots),
        (expected_root, final_case_roots),
        (final_root, final_case_roots),
    ):
        for scope in scopes:
            target = assert_under_test_root(base / scope, work_root)
            if target.exists():
                shutil.rmtree(target)

    for series_index in range(case.series_count):
        if case.family_id == "D06":
            remote_dir = Path("cases") / case.case_id / "shared-path"
        else:
            remote_dir, _ = _series_layout(case, series_index)
        (ftp_root / remote_dir).mkdir(parents=True, exist_ok=True)

    actual_count = case.file_count if file_limit is None else min(case.file_count, max(0, file_limit))
    limited = actual_count != case.file_count
    names = _file_names(case, actual_count)
    rng = random.Random(case.seed * 100_003 + case.ordinal)
    if case.initial.get("jpegOnly"):
        # §1.1 纯附件：只写 .jpg 文件（文件名分类决定接管分支②）
        remote_dir, final_dir = _series_layout(case, 0)
        source_dir = ftp_root / remote_dir
        source_dir.mkdir(parents=True, exist_ok=True)
        expected_dir = expected_root / final_dir
        expected_dir.mkdir(parents=True, exist_ok=True)
        final_dir_full = final_root / final_dir
        final_dir_full.mkdir(parents=True, exist_ok=True)
        for n in range(1, max(actual_count, 3) + 1):
            name = f"LOCALTEST_{n:05d}.jpg"
            write_jpeg(source_dir / name)
            write_jpeg(expected_dir / name)
            write_jpeg(final_dir_full / name)
        source_case_roots = _case_scopes(case, final_side=False)
        final_case_roots = _case_scopes(case, final_side=True)
        expected_manifest = build_manifest_roots(expected_root, final_case_roots)
        source_manifest = build_manifest_roots(ftp_root, source_case_roots)
        write_manifest(source_manifest, case_root / "source-manifest.json")
        write_manifest(expected_manifest, case_root / "expected-final-manifest.json")
        write_manifest(build_manifest_roots(final_root, final_case_roots), case_root / "initial-final-manifest.json")
        descriptor = case.to_dict()
        descriptor["materialization"] = {"actualFileCount": 0, "limited": True}
        (case_root / "case.json").write_text(json.dumps(descriptor, ensure_ascii=False, indent=2), encoding="utf-8")
        return MaterializedCase(
            case_root=case_root, ftp_root=ftp_root, final_root=final_root,
            expected_final_root=expected_root, final_case_roots=final_case_roots,
            series_paths=("/" + remote_dir.as_posix(),),
            remote_study_root="/" + posixpath.dirname("/" + remote_dir.as_posix()),
            source_manifest=tuple(source_manifest),
            expected_final_manifest=tuple(expected_manifest),
            actual_file_count=0, limited=False,
        )

    foreign_count = int(case.initial.get("mixedStudyFiles") or 0)
    if foreign_count:
        # 截断（file_limit）后仍保持 A/B 两半：外源份额按实际文件数重算。
        foreign_count = min(foreign_count, max(1, actual_count // 2))
    for index, name in enumerate(names, start=1):
        series_index = (index - 1) % case.series_count
        if case.family_id == "C07" and series_index == case.series_count - 1:
            continue
        if case.family_id == "D06":
            remote_dir = Path("cases") / case.case_id / "shared-path"
            transport_key = "xxx11" if case.hospital_profile.startswith("xxx11") else case.hospital_profile
            final_dir = Path(transport_key) / remote_dir
        else:
            remote_dir, final_dir = _series_layout(case, series_index)
        source_path = ftp_root / remote_dir / name
        expected_path = expected_root / final_dir / _normalized_name(name)
        series_uid = case.series_uids[series_index]
        sop_uid = "" if case.family_id == "C03" else f"{series_uid}.{index}"

        if case.family_id == "D05":
            write_malformed(source_path, case.file_format)
            continue
        if name.lower().endswith(".jpg"):
            write_jpeg(source_path)
            write_jpeg(expected_path)
            continue
        if foreign_count and index > actual_count - foreign_count:
            # D16 批内混装：尾部文件覆写为外源 Study（独立 Study/Series UID，
            # 仍落在本检查目录内）。boundary 变体外源文件全部损坏——无法
            # 归属的坏文件走逐文件失败投影，不得拦整个目录。
            if case.initial.get("mixedStudyBadForeign"):
                write_malformed(source_path, "truncated-dicom")
                continue
            foreign_study = f"{case.study_uid}.FOR"
            foreign_series = f"{foreign_study}.1"
            payload = dicom_bytes(
                foreign_study, foreign_series, f"{foreign_series}.{index}",
                index, case.modality, rng.randint(0, 255),
            )
        else:
            payload = dicom_bytes(case.study_uid, series_uid, sop_uid, index, case.modality, rng.randint(0, 255))
        if case.file_format in {"dcm.pk", "dic.pk", "dic.PK"}:
            write_pk(source_path, _normalized_name(name), payload)
            expected_path.parent.mkdir(parents=True, exist_ok=True)
            expected_path.write_bytes(payload)
        else:
            source_path.parent.mkdir(parents=True, exist_ok=True)
            source_path.write_bytes(payload)
            expected_path.parent.mkdir(parents=True, exist_ok=True)
            expected_path.write_bytes(payload)

    if case.family_id == "D06":
        # V6 的 DICOM Series 归属来自文件头；同一检查目录出现多个 DICOM
        # Series 本身合法。真正的多候选冲突是随后到达的附件无法唯一归属，
        # 因此必须额外放入一份不带 DICOM UID 的附件。
        jpg_source = ftp_root / "cases" / case.case_id / "shared-path" / "LOCALTEST_AMBIGUOUS.jpg"
        write_jpeg(jpg_source)
        _tk = "xxx11" if case.hospital_profile.startswith("xxx11") else case.hospital_profile
        jpg_expected = expected_root / _tk / "cases" / case.case_id / "shared-path" / "LOCALTEST_AMBIGUOUS.jpg"
        jpg_expected.parent.mkdir(parents=True, exist_ok=True)
        write_jpeg(jpg_expected)

    if case.initial.get("ghostRowInPrefix") and actual_count > 0:
        # D07 ghost 例（开发裁定修正造数）：前缀内遗留行天然带文件本体
        # （已发布成品/旧链下载件）——文件按行身份（documentPath/
        # documentName/Study/Series/SOP）真实落在源端，期望清单收编。
        remote_dir, final_dir = _series_layout(case, 0)
        ghost_name = "LOCALTEST_GHOST_OLD.dcm"
        ghost_sop = f"{case.series_uids[0]}.LOCALTEST_GHOST"
        payload = dicom_bytes(
            case.study_uid, case.series_uids[0], ghost_sop, 999999,
            case.modality, 233,
        )
        source_ghost = ftp_root / remote_dir / ghost_name
        source_ghost.parent.mkdir(parents=True, exist_ok=True)
        source_ghost.write_bytes(payload)
        expected_ghost = expected_root / final_dir / ghost_name
        expected_ghost.parent.mkdir(parents=True, exist_ok=True)
        expected_ghost.write_bytes(payload)

    if str(case.initial.get("stockAdoptVariant") or "") == "adopt-multi-study-terminal" and actual_count > 0:
        # 接管行集多 Study（§1.3/F1）：末文件覆写为外源 Study——jar 从
        # 解析证据文件提取 Study UID，行内改 series_uid 无效，必须文件
        # 本身持有不同 Study。
        remote_dir, final_dir = _series_layout(case, 0)
        foreign_study = f"{case.study_uid}.FORE"
        names = sorted(p.name for p in (ftp_root / remote_dir).rglob("*.dcm"))
        if names:
            victim = names[-1]
            foreign_payload = dicom_bytes(
                foreign_study, f"{foreign_study}.1", f"{foreign_study}.1.999999",
                999999, case.modality, 233,
            )
            (ftp_root / remote_dir / victim).write_bytes(foreign_payload)
            expected_foreign = expected_root / final_dir / victim
            if expected_foreign.exists():
                expected_foreign.write_bytes(foreign_payload)
            final_foreign = final_root / final_dir / victim
            if final_foreign.exists():
                final_foreign.write_bytes(foreign_payload)

    if case.initial.get("mixedStudyAttachments") and actual_count > 0:
        # D16 with-attachments 变体：附件不参与 Study 证据集——混装判定
        # 不得被无 UID 附件带偏（只写源端，期望清单不含）。
        remote_dir, _ = _series_layout(case, 0)
        for n in (1, 2):
            write_jpeg(ftp_root / remote_dir / f"LOCALTEST_ATTACH_{n}.jpg")

    control_layout = _calendar_control_layout(case)
    if control_layout is not None and actual_count > 0:
        # E10 对照检查：正常月目录下的完整小检查（独立 Study UID，token
        # 为 <caseId>-CTL，台账/证据定界与主检查天然分离）。对照应正常
        # 发布，期望清单同步收编对照文件（manifest 比对含对照 scope）。
        control_remote, control_final = control_layout
        spec = case.initial["calendarControl"]
        control_study = case.study_uid + str(spec["studyUidSuffix"])
        control_series = f"{control_study}.1"
        control_dir = ftp_root / control_remote
        control_dir.mkdir(parents=True, exist_ok=True)
        for n in (1, 2):
            name = f"LOCALTEST_{n:05d}.dcm"
            payload = dicom_bytes(
                control_study, control_series, f"{control_series}.{n}",
                n, case.modality, pixel_seed=77 + n,
            )
            (control_dir / name).write_bytes(payload)

    if case.family_id == "B03" and actual_count > 0:
        mutation = str(case.fault.get("mutation", "add"))
        remote_dir, final_dir = _series_layout(case, 0)
        original_name = names[0]
        original_source = ftp_root / remote_dir / original_name
        original_expected = expected_root / final_dir / _normalized_name(original_name)
        event_dir = events_root / "source-mutation"
        event_file = event_dir / "LOCALTEST_MUTATION.dcm"
        destination_name = original_name
        remove_original = False
        if mutation == "replace":
            write_dicom(
                event_file,
                case.study_uid,
                case.series_uids[0],
                f"{case.series_uids[0]}.1",
                1,
                case.modality,
                pixel_seed=251,
            )
            shutil.copy2(event_file, original_expected)
        elif mutation == "rename":
            destination_name = "LOCALTEST_RENAMED.dcm"
            remove_original = True
            event_file.parent.mkdir(parents=True, exist_ok=True)
            shutil.copy2(original_source, event_file)
            original_expected.unlink(missing_ok=True)
            shutil.copy2(event_file, expected_root / final_dir / destination_name)
        elif mutation == "delete-add":
            destination_name = "LOCALTEST_REPLACEMENT.dcm"
            remove_original = True
            write_dicom(event_file, case.study_uid, case.series_uids[0], f"{case.series_uids[0]}.999999", 999999, case.modality)
            original_expected.unlink(missing_ok=True)
            shutil.copy2(event_file, expected_root / final_dir / destination_name)
        else:
            destination_name = "LOCALTEST_LATE.dcm"
            write_dicom(event_file, case.study_uid, case.series_uids[0], f"{case.series_uids[0]}.999999", 999999, case.modality)
            shutil.copy2(event_file, expected_root / final_dir / destination_name)
        (event_dir / "mutation.json").write_text(
            json.dumps({
                "mutation": mutation,
                "sourceRelative": (remote_dir / original_name).as_posix(),
                "destinationRelative": (remote_dir / destination_name).as_posix(),
                "eventFile": event_file.name,
                "removeOriginal": remove_original,
            }, ensure_ascii=False, indent=2),
            encoding="utf-8",
        )

    if case.initial.get("samePathMutation") and actual_count > 0:
        # E09 现状钉子：先注册原文件，再在完全相同的 FTP 路径放入不同
        # size/mtime/content 的合法 DICOM。期望目录仍保留原始版本，因为当前
        # v6 只把同路径变化记作 pathReuse 观察，不自动重下或覆盖。
        remote_dir, _ = _series_layout(case, 0)
        target = remote_dir / names[0]
        payload = events_root / "same-path-mutation" / "replacement.dcm"
        payload.parent.mkdir(parents=True, exist_ok=True)
        replacement = dicom_bytes(
            case.study_uid,
            case.series_uids[0],
            f"{case.series_uids[0]}.1",
            1,
            case.modality,
            251,
        ) + b"\0\0"
        payload.write_bytes(replacement)
        original = ftp_root / target
        (events_root / "same-path-mutation" / "mutation.json").write_text(
            json.dumps({
                "targetRelative": target.as_posix(),
                "payloadRelative": payload.relative_to(events_root / "same-path-mutation").as_posix(),
                "originalSize": original.stat().st_size,
                "mutatedSize": len(replacement),
                "originalSha256": hashlib.sha256(original.read_bytes()).hexdigest(),
                "mutatedSha256": hashlib.sha256(replacement).hexdigest(),
            }, ensure_ascii=False, indent=2),
            encoding="utf-8",
        )

    hide_source_files = (
        case.family_id == "B11"
        or bool(case.fault.get("reviveDeliverSource"))
        or bool(case.initial.get("hideSourceFiles"))
    ) and actual_count > 0
    if hide_source_files:
        # B11 与 A10 from-empty 共用：源端先空（空源确认/误报 -41），
        # payload 藏进 events，由协调器在事件点补投回 ftp_root
        arrivals = []
        payload_root = events_root / "source-arrival" / "payload"
        for source_scope in source_case_roots:
            scope_root = ftp_root / source_scope
            for source in sorted(scope_root.rglob("*")):
                if not source.is_file():
                    continue
                relative = source.relative_to(ftp_root)
                payload = payload_root / relative
                payload.parent.mkdir(parents=True, exist_ok=True)
                shutil.move(str(source), str(payload))
                arrivals.append({
                    "payloadRelative": payload.relative_to(events_root / "source-arrival").as_posix(),
                    "targetRelative": relative.as_posix(),
                })
        descriptor = events_root / "source-arrival" / "arrivals.json"
        descriptor.parent.mkdir(parents=True, exist_ok=True)
        descriptor.write_text(json.dumps(arrivals, ensure_ascii=False, indent=2), encoding="utf-8")
        if case.family_id == "E09":
            # 14bf643 源端真空：REGISTERED+空目录即翻追加链。隐藏期留空目录
            # 会在作业播种窗口被扫描建空桶（内联曝光也堵不住播种期的 1-3s
            # 窗口，run 1789220331 E09-0002 复发实证）——连 case 目录树一并
            # 移除，无目录=无空桶；曝光时 _reveal_source_arrival 重建。
            for source_scope in source_case_roots:
                scope_dir = ftp_root / source_scope
                if scope_dir.exists():
                    shutil.rmtree(scope_dir)
                    cursor = scope_dir.parent
                    while cursor != ftp_root:
                        try:
                            cursor.rmdir()
                        except OSError:
                            break
                        cursor = cursor.parent

    if case.initial.get("stageRevivePayload") and actual_count > 0:
        # E03 复活链：先让发现层正常入账，事件点再删源走终态；
        # 这里预先留一份副本（文件本体不动），终态达成后按同一
        # arrivals.json 描述符补投回去，触发 job.revived 复活。
        arrivals = []
        payload_root = events_root / "source-arrival" / "payload"
        for source_scope in source_case_roots:
            scope_root = ftp_root / source_scope
            for source in sorted(scope_root.rglob("*")):
                if not source.is_file():
                    continue
                relative = source.relative_to(ftp_root)
                payload = payload_root / relative
                payload.parent.mkdir(parents=True, exist_ok=True)
                shutil.copy2(str(source), str(payload))
                arrivals.append({
                    "payloadRelative": payload.relative_to(events_root / "source-arrival").as_posix(),
                    "targetRelative": relative.as_posix(),
                })
        descriptor = events_root / "source-arrival" / "arrivals.json"
        descriptor.parent.mkdir(parents=True, exist_ok=True)
        descriptor.write_text(json.dumps(arrivals, ensure_ascii=False, indent=2), encoding="utf-8")

    if (case.initial.get("appendRound") or case.initial.get("pendingSweepRound")) and actual_count > 1:
        # 首轮至少保留一张；末张在第一次 REGISTERED 后到达（A06 由协调器
        # 手工切 APPENDING，E04 由发现层扫描自动切）；A11 则在首次注册
        # 完成前把末张作为 PENDING 悬行放回，验证注册完成点扫尾。
        source_files = [
            path for scope in source_case_roots
            for path in sorted((ftp_root / scope).rglob("*")) if path.is_file()
        ]
        late = source_files[-1]
        relative = late.relative_to(ftp_root)
        payload = events_root / "append-arrival" / "payload" / relative
        payload.parent.mkdir(parents=True, exist_ok=True)
        shutil.move(str(late), str(payload))
        (events_root / "append-arrival" / "arrival.json").write_text(
            json.dumps({
                "payloadRelative": payload.relative_to(events_root / "append-arrival").as_posix(),
                "targetRelative": relative.as_posix(),
            }, ensure_ascii=False, indent=2),
            encoding="utf-8",
        )

    if case.initial.get("foreignAppendRound") and actual_count > 0:
        # E11 追加批 Study UID 冲突：REGISTERED 后补投外源 UID 文件。
        # 排序语义是主断言变量——foreign-first 用 "0-" 前缀抢路径序首位；
        # foreign-last 让匹配文件排前（LOCALTEST_APPEND_MATCH < LOCALTEST_ZZ_FOREIGN）；
        # deterministic-invalid 用空 SOP 复刻 C03 语义。
        variant = str(case.fault.get("variant"))
        remote_dir, final_dir = _series_layout(case, 0)
        foreign_study = f"{case.study_uid}.FOR"
        foreign_series = f"{foreign_study}.1"
        payload_root = events_root / "append-arrival-foreign" / "payload"
        arrivals = []

        def stage_append(name: str, study: str, series: str, sop: str, pixel_seed: int, expect_publish: bool = False) -> None:
            relative = remote_dir / name
            target = payload_root / relative
            target.parent.mkdir(parents=True, exist_ok=True)
            payload = dicom_bytes(study, series, sop, 1, case.modality, pixel_seed)
            target.write_bytes(payload)
            if expect_publish:
                # 部分发布语义下好增量会真实发布（a36c49a 翻转）——期望
                # 清单同步收编，manifest 比对与 image360 成功行计数才对齐。
                expected_path = expected_root / final_dir / name
                expected_path.parent.mkdir(parents=True, exist_ok=True)
                expected_path.write_bytes(payload)
            arrivals.append({
                "payloadRelative": target.relative_to(events_root / "append-arrival-foreign").as_posix(),
                "targetRelative": relative.as_posix(),
            })

        if variant == "foreign-first":
            stage_append("0-LOCALTEST_FOREIGN.dcm", foreign_study, foreign_series, f"{foreign_series}.1", 201)
        elif variant == "foreign-last":
            stage_append("LOCALTEST_APPEND_MATCH.dcm", case.study_uid, case.series_uids[0], f"{case.series_uids[0]}.999998", 202, expect_publish=True)
            stage_append("LOCALTEST_ZZ_FOREIGN.dcm", foreign_study, foreign_series, f"{foreign_series}.2", 203)
        elif variant == "mixed":
            # a36c49a 部分发布翻转的追加批形态：好文件 + 确定性非法（空
            # SOP）混合——好子集发布注册走完链、坏文件落 FAILED 工件。
            stage_append("LOCALTEST_APPEND_MATCH.dcm", case.study_uid, case.series_uids[0], f"{case.series_uids[0]}.999997", 205, expect_publish=True)
            stage_append("LOCALTEST_ZZ_BADSOP.dcm", case.study_uid, case.series_uids[0], "", 206)
        elif variant == "data-conflict":
            # 灰度批 §1.2/§2.3：追加数据冲突即刻终局。注意造法不能用
            # "同路径不同内容"——同路径变更走 E09 钉死的 pathReuse 观察，
            # 不触发追加轮（实测 run 1789113150）；改用新路径 + 与既有
            # 成品相同的 SOP（§1.2 清单里的 SOP 冲突形态），追加轮真实
            # 运行后在发布事务撞冲突。
            stage_append("LOCALTEST_DUP_SOP.dcm", case.study_uid, case.series_uids[0], f"{case.series_uids[0]}.1", 207)
        else:
            stage_append("LOCALTEST_APPEND_BAD_SOP.dcm", case.study_uid, case.series_uids[0], "", 204)
        (events_root / "append-arrival-foreign" / "arrivals.json").write_text(
            json.dumps({"files": arrivals}, ensure_ascii=False, indent=2),
            encoding="utf-8",
        )

    expected_manifest = build_manifest_roots(expected_root, final_case_roots)
    if case.initial.get("finalFilesPresent"):
        entries = list(expected_manifest)
        if case.initial.get("missingFinalFile") and entries:
            entries = entries[1:]
        if case.initial.get("pendingSweepRound"):
            descriptor = json.loads(
                (events_root / "append-arrival" / "arrival.json").read_text(encoding="utf-8")
            )
            deferred_name = Path(descriptor["targetRelative"]).name
            entries = [entry for entry in entries if Path(entry.relative_path).name != deferred_name]
        for entry in entries:
            target = final_root / entry.relative_path
            target.parent.mkdir(parents=True, exist_ok=True)
            shutil.copy2(expected_root / entry.relative_path, target)
    if case.family_id == "D01" and expected_manifest:
        protected = expected_manifest[0]
        protected_path = final_root / protected.relative_path
        protected_path.parent.mkdir(parents=True, exist_ok=True)
        expected_bytes_path = expected_root / protected.relative_path
        protected_path.write_bytes(bytes((b ^ 0xFF for b in expected_bytes_path.read_bytes())))
    elif case.family_id == "D02" and expected_manifest:
        protected = expected_manifest[0]
        payload = events_root / "toctou" / "payload.bin"
        payload.parent.mkdir(parents=True, exist_ok=True)
        expected_bytes_path = expected_root / protected.relative_path
        payload.write_bytes(bytes((b ^ 0xA5 for b in expected_bytes_path.read_bytes())))
        (events_root / "toctou" / "target-relative.txt").write_text(protected.relative_path, encoding="utf-8")
        write_manifest(
            [FileEntry(protected.relative_path, payload.stat().st_size, hashlib.sha256(payload.read_bytes()).hexdigest())],
            events_root / "toctou" / "protection-manifest.json",
        )
    elif case.family_id == "A06" and expected_manifest:
        mode = case.initial.get("preexistingMode")
        entries = expected_manifest[:1] if mode == "final-only" else expected_manifest
        for identical in entries:
            target = final_root / identical.relative_path
            target.parent.mkdir(parents=True, exist_ok=True)
            shutil.copy2(expected_root / identical.relative_path, target)
    if case.family_id == "D09":
        foreign_file = final_root / final_case_roots[0] / ".foreign-owner" / "DO_NOT_DELETE.txt"
        foreign_file.parent.mkdir(parents=True, exist_ok=True)
        foreign_file.write_text("LOCALTEST FOREIGN OWNER SENTINEL", encoding="utf-8")
    source_manifest = build_manifest_roots(ftp_root, source_case_roots)
    write_manifest(source_manifest, case_root / "source-manifest.json")
    write_manifest(expected_manifest, case_root / "expected-final-manifest.json")
    write_manifest(
        build_manifest_roots(final_root, final_case_roots),
        case_root / "initial-final-manifest.json",
    )
    descriptor = case.to_dict()
    descriptor["materialization"] = {"actualFileCount": actual_count, "limited": limited}
    (case_root / "case.json").write_text(json.dumps(descriptor, ensure_ascii=False, indent=2), encoding="utf-8")
    series_paths = tuple(
        "/" + (
            (Path("cases") / case.case_id / "shared-path")
            if case.family_id == "D06"
            else _series_layout(case, index)[0]
        ).as_posix()
        for index in range(case.series_count)
    )
    remote_study_root = (
        series_paths[0]
        if case.family_id == "D06"
        else posixpath.dirname(series_paths[0])
    )
    if any(
        path != remote_study_root
        and not path.startswith(remote_study_root.rstrip("/") + "/")
        for path in series_paths
    ):
        raise ValueError(f"series paths do not share one v6 study root: {series_paths}")
    return MaterializedCase(
        case_root=case_root,
        ftp_root=ftp_root,
        final_root=final_root,
        expected_final_root=expected_root,
        final_case_roots=final_case_roots,
        series_paths=series_paths,
        remote_study_root=remote_study_root,
        source_manifest=tuple(source_manifest),
        expected_final_manifest=tuple(expected_manifest),
        actual_file_count=actual_count,
        limited=limited,
    )


def attach_stale_staging_trace(
    case: CasePlan,
    materialized: MaterializedCase,
    job_id: int,
) -> MaterializedCase:
    """Attach an expired sibling trace under the exact seeded examKey used by the application."""
    if case.family_id != "D13":
        raise ValueError("stale staging trace is only valid for D13")
    if job_id <= 0:
        raise ValueError(f"invalid seeded job id for D13: {job_id}")
    transport_key = "xxx11" if case.hospital_profile.startswith("xxx11") else case.hospital_profile
    job_segment = f"{case.hospital_profile}_{job_id}"
    stale_scope = Path(transport_key) / ".sync-staging" / job_segment / "dl-a13-d"
    stale_root = assert_under_test_root(materialized.final_root / stale_scope, materialized.final_root)
    stale_root.mkdir(parents=True, exist_ok=True)
    (stale_root / "half-image.dcm__deadbeef0001.part").write_bytes(b"LOCALTEST STALE PART")
    (stale_root / "complete-image.dcm__deadbeef0002.ready").write_bytes(b"LOCALTEST STALE READY")
    old = time.time() - 2 * 60 * 60
    for path in [stale_root, *stale_root.iterdir()]:
        os.utime(path, (old, old))

    roots = tuple(sorted(set(materialized.final_case_roots) | {stale_scope}, key=lambda item: item.as_posix()))
    updated = replace(materialized, final_case_roots=roots)
    write_manifest(
        build_manifest_roots(updated.final_root, updated.final_case_roots),
        updated.case_root / "initial-final-manifest.json",
    )
    (updated.case_root / "events" / "stale-staging.json").write_text(
        json.dumps({
            "jobKey": f"{case.hospital_profile}/{job_id}",
            "jobDirectory": job_segment,
            "staleTraceId": "dl-a13-d",
            "relativePath": stale_scope.as_posix(),
        }, ensure_ascii=False, indent=2),
        encoding="utf-8",
    )
    return updated
