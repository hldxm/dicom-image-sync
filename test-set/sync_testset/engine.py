from __future__ import annotations

import os
import subprocess
import time
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any


@dataclass(frozen=True)
class ApplicationSpec:
    name: str
    command: tuple[str, ...]
    cwd: Path
    env: dict[str, str] = field(default_factory=dict)
    startup_seconds: float = 10.0

    def render(self, variables: dict[str, str]) -> "ApplicationSpec":
        def substitute(value: str) -> str:
            rendered = value
            for key, replacement in variables.items():
                rendered = rendered.replace("{" + key + "}", replacement)
            return rendered

        return ApplicationSpec(
            name=self.name,
            command=tuple(substitute(part) for part in self.command),
            cwd=Path(substitute(str(self.cwd))),
            env={key: substitute(value) for key, value in self.env.items()},
            startup_seconds=self.startup_seconds,
        )

    def with_jar(self, jar_path: Path) -> "ApplicationSpec":
        jar_arguments = [index for index, part in enumerate(self.command) if part.lower().endswith(".jar")]
        if len(jar_arguments) != 1:
            raise ValueError("application command must contain exactly one JAR argument")
        command = list(self.command)
        command[jar_arguments[0]] = str(jar_path.resolve())
        return ApplicationSpec(
            name=self.name,
            command=tuple(command),
            cwd=self.cwd,
            env=dict(self.env),
            startup_seconds=self.startup_seconds,
        )

    def with_profile(self, profile_path: Path) -> "ApplicationSpec":
        """Swap the explicit Spring profile argument (缺省值对照等特殊运行)."""
        prefix = "--spring.config.location=file:"
        indices = [index for index, part in enumerate(self.command) if part.startswith(prefix)]
        if len(indices) != 1:
            raise ValueError("application command must contain exactly one explicit file Spring profile")
        command = list(self.command)
        command[indices[0]] = prefix + str(profile_path.resolve())
        return ApplicationSpec(
            name=self.name,
            command=tuple(command),
            cwd=self.cwd,
            env=dict(self.env),
            startup_seconds=self.startup_seconds,
        )

    def with_extra_args(self, *arguments: str) -> "ApplicationSpec":
        """Append one-shot overrides (E07 切换水印：开关/输出目录/角色停用)."""
        return ApplicationSpec(
            name=self.name,
            command=tuple(self.command) + tuple(arguments),
            cwd=self.cwd,
            env=dict(self.env),
            startup_seconds=self.startup_seconds,
        )

    @classmethod
    def from_dict(cls, name: str, data: dict[str, Any], base: Path) -> "ApplicationSpec":
        cwd = Path(data.get("cwd", "."))
        if not cwd.is_absolute():
            cwd = (base / cwd).resolve()
        return cls(
            name=name,
            command=tuple(data["command"]),
            cwd=cwd,
            env={str(k): str(v) for k, v in data.get("env", {}).items()},
            startup_seconds=float(data.get("startupSeconds", 10)),
        )


class ProcessSupervisor:
    def __init__(self, spec: ApplicationSpec, log_dir: Path):
        self.spec = spec
        self.log_dir = log_dir
        self.process: subprocess.Popen | None = None
        self._stdout = None
        self._stderr = None

    def start(self) -> int:
        if self.process and self.process.poll() is None:
            raise RuntimeError(f"application already running: {self.spec.name}")
        self.log_dir.mkdir(parents=True, exist_ok=True)
        self._stdout = (self.log_dir / "stdout.log").open("ab")
        self._stderr = (self.log_dir / "stderr.log").open("ab")
        env = os.environ.copy()
        env.update(self.spec.env)
        creationflags = subprocess.CREATE_NEW_PROCESS_GROUP if os.name == "nt" else 0
        self.process = subprocess.Popen(
            list(self.spec.command),
            cwd=self.spec.cwd,
            env=env,
            stdout=self._stdout,
            stderr=self._stderr,
            shell=False,
            creationflags=creationflags,
        )
        time.sleep(self.spec.startup_seconds)
        if self.process.poll() is not None:
            code = self.process.returncode
            self.close_logs()
            raise RuntimeError(f"application exited during startup: {self.spec.name}, code={code}")
        return self.process.pid

    def is_running(self) -> bool:
        return bool(self.process and self.process.poll() is None)

    def terminate(self, timeout: float = 15.0) -> None:
        if not self.process or self.process.poll() is not None:
            self.close_logs()
            return
        self.process.terminate()
        try:
            self.process.wait(timeout=timeout)
        except subprocess.TimeoutExpired:
            self.process.kill()
            self.process.wait(timeout=5)
        finally:
            self.close_logs()

    def crash(self) -> None:
        if not self.process or self.process.poll() is not None:
            raise RuntimeError("cannot crash an application that is not running")
        self.process.kill()
        self.process.wait(timeout=10)
        self.close_logs()

    def close_logs(self) -> None:
        for stream in (self._stdout, self._stderr):
            if stream:
                stream.close()
        self._stdout = None
        self._stderr = None

    def __enter__(self) -> "ProcessSupervisor":
        self.start()
        return self

    def __exit__(self, exc_type, exc, tb) -> None:
        self.terminate()
