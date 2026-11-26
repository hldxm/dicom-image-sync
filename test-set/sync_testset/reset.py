from __future__ import annotations

import json
import os
import subprocess
import sys
from pathlib import Path
from typing import Callable

from .config import LocalConfig
from .database import DatabaseHarness, MySqlGateway, OracleGateway
from .safety import assert_under_test_root, require_localtest_ack


CommandRunner = Callable[[list[str]], None]


def _run_command(command: list[str]) -> None:
    completed = subprocess.run(
        command, capture_output=True, text=True, timeout=30, check=False,
        encoding="utf-8", errors="replace",
    )
    if completed.returncode != 0:
        detail = (completed.stderr or completed.stdout or "no process output").strip()
        raise RuntimeError(f"reset command failed ({completed.returncode}): {detail}")


def _walk(test_root: Path):
    for directory, names, files in os.walk(test_root, followlinks=False):
        current = Path(directory)
        names[:] = [name for name in names if not (current / name).is_symlink()]
        # Runtime control files live at each run root. Fixture payload trees can
        # contain millions of DICOM/final files and never contain reset state;
        # do not rescan them on every interrupted run.
        if current.parent == test_root:
            payload_roots = {"cases", "expected", "ftp", "final", "final.localtest-offline"}
            names[:] = [name for name in names if name not in payload_roots]
        yield current, tuple(names), tuple(files)


def reset_runtime_faults(
    test_root: Path,
    scripts_root: Path,
    command_runner: CommandRunner = _run_command,
) -> dict:
    """Reset framework-owned process and filesystem faults without deleting test data."""
    root = test_root.resolve()
    scripts = scripts_root.resolve()
    hanging_states: list[Path] = []
    ftp_states: list[Path] = []
    acl_states: list[Path] = []
    fault_panels: list[Path] = []
    unavailable_roots: set[Path] = set()

    for directory, names, files in _walk(root):
        for name in files:
            path = assert_under_test_root(directory / name, root)
            if name == "hanging-service.json":
                hanging_states.append(path)
            elif name == "ftp-service.json":
                ftp_states.append(path)
            elif name == "final-root-acl.xml" or (
                name.startswith("final-root-acl-") and name.endswith(".xml")
            ):
                acl_states.append(path)
            elif name == "ftp-fault-control.json":
                fault_panels.append(path)
            elif name == "final":
                try:
                    if path.read_bytes() == b"LOCALTEST-FINAL-ROOT-UNAVAILABLE":
                        unavailable_roots.add(path)
                except OSError:
                    pass
        for name in names:
            if name == "final.localtest-offline":
                unavailable_roots.add(assert_under_test_root(directory / "final", root))

    report = {
        "stoppedHangingEndpoints": [],
        "stoppedFtpServers": [],
        "restoredUnavailableRoots": [],
        "restoredAclRoots": [],
        "clearedFtpFaultPanels": [],
        "errors": [],
    }

    def attempt(label: str, action, success_key: str, value: Path) -> None:
        try:
            action()
            report[success_key].append(str(value))
        except Exception as exc:
            report["errors"].append(f"{label}: {type(exc).__name__}: {exc}")

    powershell_prefix = ["powershell", "-NoProfile", "-ExecutionPolicy", "Bypass", "-File"]
    for state in sorted(set(hanging_states)):
        attempt(
            "stop hanging endpoint",
            lambda state=state: command_runner(
                powershell_prefix + [str(scripts / "stop_hanging_endpoint.ps1"), "-StateFile", str(state)]
            ),
            "stoppedHangingEndpoints",
            state,
        )
    for state in sorted(set(ftp_states)):
        attempt(
            "stop FTP server",
            lambda state=state: command_runner(
                powershell_prefix + [str(scripts / "stop_ftp.ps1"), "-StateFile", str(state)]
            ),
            "stoppedFtpServers",
            state,
        )
    for final_root in sorted(unavailable_roots):
        attempt(
            "restore unavailable final root",
            lambda final_root=final_root: command_runner([
                sys.executable,
                str(scripts / "toggle_final_root.py"),
                "online",
                "--root",
                str(final_root),
            ]),
            "restoredUnavailableRoots",
            final_root,
        )
    for state in sorted(set(acl_states)):
        try:
            saved_roots = []
            for line in state.read_text(encoding="utf-8-sig").splitlines():
                saved_path, separator, _sddl = line.partition("\t")
                if not separator or not saved_path.strip():
                    continue
                saved_roots.append(str(assert_under_test_root(Path(saved_path.strip()), root)))
            if not saved_roots:
                raise RuntimeError("ACL state does not contain a recoverable LOCALTEST root")
            final_roots = ";".join(dict.fromkeys(saved_roots))
        except Exception as exc:
            report["errors"].append(
                f"read ACL state {state}: {type(exc).__name__}: {exc}"
            )
            continue
        attempt(
            "restore final-root ACL",
            lambda state=state, final_roots=final_roots: command_runner(
                powershell_prefix + [
                    str(scripts / "toggle_final_readonly.ps1"),
                    "-Mode", "writable",
                    "-Root", final_roots,
                    "-StateFile", str(state),
                ]
            ),
            "restoredAclRoots",
            state,
        )
    for panel in sorted(set(fault_panels)):
        attempt(
            "clear FTP fault panel",
            lambda panel=panel: panel.write_text(
                json.dumps({"enabled": False}, indent=2), encoding="utf-8"
            ),
            "clearedFtpFaultPanels",
            panel,
        )
    return report


def reset_local_environment(config: LocalConfig) -> dict:
    require_localtest_ack()
    config.validate()
    package_root = Path(__file__).resolve().parents[1]
    report = reset_runtime_faults(config.test_root, package_root / "scripts")
    database = DatabaseHarness(
        MySqlGateway(config.mysql360),
        OracleGateway(config.oracle),
    )
    try:
        report["database"] = database.reset_local_faults()
        report["errors"].extend(report["database"].get("errors", []))
    except Exception as exc:
        report["database"] = {"removedMysqlTriggers": [], "errors": []}
        report["errors"].append(f"reset LOCALTEST database faults: {type(exc).__name__}: {exc}")
    report["success"] = not report["errors"]
    return report
