from __future__ import annotations

import json
import subprocess
import time
from pathlib import Path


class HookRunner:
    """Executes explicitly configured local service hooks.

    Hooks are command arrays from local.json. No shell parsing is used, which keeps
    credentials and metacharacters out of generated command lines.
    """

    def __init__(self, hooks: dict[str, list[str]], cwd: Path, event_log: Path):
        self.hooks = hooks
        self.cwd = cwd
        self.event_log = event_log
        self.event_log.parent.mkdir(parents=True, exist_ok=True)

    def supports(self, name: str) -> bool:
        return bool(self.hooks.get(name))

    def run(self, name: str, timeout: float = 120.0, variables: dict[str, str] | None = None) -> subprocess.CompletedProcess[str]:
        command = self.hooks.get(name)
        if not command:
            raise RuntimeError(f"local hook is not configured: {name}")
        variables = variables or {}
        command = [
            _substitute(part, variables)
            for part in command
        ]
        started = time.time()
        # 输出走临时文件而非管道（capture_output 禁用）：钩子脚本内的
        # Start-Process -NoNewWindow 会让孙进程（FTP server 等）继承
        # powershell 的 stdout/stderr 管道句柄——powershell 退出后管道
        # 仍不 EOF，subprocess 的 reader 线程死等 fh.read()、主线程卡在
        # communicate（run 1788478535 py-spy 铁证，轮首 startFtp 挂死）。
        # 文件句柄不构成 EOF 依赖，进程退出即返回；GBK 字节按 replace 容错。
        import tempfile
        with tempfile.TemporaryFile(mode="w+b") as out_fh, tempfile.TemporaryFile(mode="w+b") as err_fh:
            proc = subprocess.Popen(
                command, cwd=self.cwd, stdout=out_fh, stderr=err_fh,
                shell=False,
            )
            try:
                proc.wait(timeout=timeout)
            except subprocess.TimeoutExpired:
                proc.kill()
                proc.wait(timeout=10)
            out_fh.seek(0)
            err_fh.seek(0)
            stdout_tail = out_fh.read()[-4000:].decode("utf-8", errors="replace")
            stderr_tail = err_fh.read()[-4000:].decode("utf-8", errors="replace")
        completed = subprocess.CompletedProcess(
            command, proc.returncode, stdout_tail, stderr_tail,
        )
        record = {
            "event": name,
            "command": [command[0], "<redacted-args>"],
            "startedAt": started,
            "endedAt": time.time(),
            "exitCode": completed.returncode,
            "stdout": completed.stdout[-2000:],
            "stderr": completed.stderr[-2000:],
        }
        with self.event_log.open("a", encoding="utf-8") as stream:
            stream.write(json.dumps(record, ensure_ascii=False) + "\n")
        if completed.returncode != 0:
            raise RuntimeError(f"hook {name} failed with exit code {completed.returncode}")
        return completed


def _substitute(value: str, variables: dict[str, str]) -> str:
    rendered = value
    for key, replacement in variables.items():
        rendered = rendered.replace("{" + key + "}", replacement)
    return rendered
