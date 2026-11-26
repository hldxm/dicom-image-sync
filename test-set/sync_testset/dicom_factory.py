from __future__ import annotations

import io
import zipfile
from contextlib import nullcontext
from pathlib import Path

try:
    from pydicom.dataset import Dataset, FileMetaDataset, FileDataset
    from pydicom.filewriter import dcmwrite
    from pydicom.config import disable_value_validation
    from pydicom.uid import CTImageStorage, ExplicitVRLittleEndian
except ImportError as exc:  # pragma: no cover - exercised by environment preflight
    raise RuntimeError("pydicom is required to generate LOCALTEST DICOM fixtures") from exc


JPEG_1X1 = bytes.fromhex(
    "FFD8FFE000104A46494600010100000100010000FFDB004300"
    + "08" * 64
    + "FFC0000B080001000101011100FFC40014000100000000000000000000000000000000"
    + "FFDA0008010100003F00FFD9"
)


def dicom_bytes(
    study_uid: str,
    series_uid: str,
    sop_uid: str,
    instance_number: int,
    modality: str = "CT",
    pixel_seed: int = 0,
) -> bytes:
    context = disable_value_validation() if len(series_uid) > 64 else nullcontext()
    with context:
        return _dicom_bytes_impl(study_uid, series_uid, sop_uid, instance_number, modality, pixel_seed)


def _dicom_bytes_impl(
    study_uid: str,
    series_uid: str,
    sop_uid: str,
    instance_number: int,
    modality: str = "CT",
    pixel_seed: int = 0,
) -> bytes:
    meta = FileMetaDataset()
    meta.MediaStorageSOPClassUID = CTImageStorage
    # File Meta requires an instance UID even when C03 intentionally omits the
    # dataset-level SOP Instance UID that the application validates.
    meta.MediaStorageSOPInstanceUID = sop_uid or f"{series_uid}.0"
    meta.TransferSyntaxUID = ExplicitVRLittleEndian
    meta.ImplementationClassUID = "1.2.826.0.1.3680043.10.9999.999"

    ds = FileDataset(None, {}, file_meta=meta, preamble=b"\0" * 128)
    ds.PatientName = "LOCALTEST"
    ds.PatientID = "LOCALTEST"
    ds.PatientBirthDate = "20000101"
    ds.PatientSex = "O"
    ds.StudyInstanceUID = study_uid
    ds.SeriesInstanceUID = series_uid
    if sop_uid:
        ds.SOPInstanceUID = sop_uid
    ds.SOPClassUID = CTImageStorage
    ds.Modality = modality
    ds.InstanceNumber = instance_number
    ds.SeriesNumber = 1
    ds.StudyDate = "20260825"
    ds.StudyTime = "120000"
    ds.SeriesDate = "20260825"
    ds.Rows = 32
    ds.Columns = 32
    ds.BitsAllocated = 8
    ds.BitsStored = 8
    ds.HighBit = 7
    ds.PixelRepresentation = 0
    ds.SamplesPerPixel = 1
    ds.PhotometricInterpretation = "MONOCHROME2"
    ds.RescaleIntercept = "0"
    ds.RescaleSlope = "1"
    ds.PixelData = bytes(((i + pixel_seed + instance_number) % 256 for i in range(32 * 32)))

    buffer = io.BytesIO()
    dcmwrite(buffer, ds, enforce_file_format=True)
    return buffer.getvalue()


def write_dicom(
    path: Path,
    study_uid: str,
    series_uid: str,
    sop_uid: str,
    instance_number: int,
    modality: str = "CT",
    pixel_seed: int = 0,
) -> Path:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_bytes(dicom_bytes(study_uid, series_uid, sop_uid, instance_number, modality, pixel_seed))
    return path


def write_pk(path: Path, entry_name: str, payload: bytes) -> Path:
    path.parent.mkdir(parents=True, exist_ok=True)
    with zipfile.ZipFile(path, "w", compression=zipfile.ZIP_DEFLATED) as archive:
        archive.writestr(entry_name, payload)
    return path


def write_jpeg(path: Path) -> Path:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_bytes(JPEG_1X1)
    return path


def write_malformed(path: Path, variant: str) -> Path:
    path.parent.mkdir(parents=True, exist_ok=True)
    if variant == "truncated-dicom":
        path.write_bytes(b"DICM\x00\x01LOCALTEST-TRUNCATED")
    elif variant == "zip-slip":
        with zipfile.ZipFile(path, "w", compression=zipfile.ZIP_DEFLATED) as archive:
            archive.writestr("../../escape.dcm", b"LOCALTEST")
    elif variant == "compression-bomb":
        with zipfile.ZipFile(path, "w", compression=zipfile.ZIP_DEFLATED) as archive:
            archive.writestr("large.dcm", b"0" * (8 * 1024 * 1024))
    elif variant == "path-traversal":
        path.write_bytes(b"LOCALTEST-PATH-TRAVERSAL")
    else:
        raise ValueError(f"unknown malformed variant: {variant}")
    return path
