from __future__ import annotations

import argparse
import json
import math
import os
import threading
import time
from pathlib import Path

from .safety import assert_under_test_root, require_localtest_ack


class TransferStats:
    """E11 热循环断言的观测面：登录与逐文件读取计数（RETR）。

    pyftpdlib 单 ioloop 线程内回调，无锁累加；节流原子写 JSON，
    协调器跨时间窗采样差分——重启清零不破坏语义（只在单用例窗口内比较）。
    """

    def __init__(self, path: Path):
        self.path = path
        self.logins = 0
        self.reads: dict[str, int] = {}
        self._last_write = 0.0

    def count_login(self) -> None:
        self.logins += 1
        self.flush(force=False)

    def count_read(self, relative: str) -> None:
        self.reads[relative] = self.reads.get(relative, 0) + 1
        self.flush(force=False)

    def flush(self, force: bool = True) -> None:
        now = time.time()
        if not force and now - self._last_write < 0.5:
            return
        self._last_write = now
        payload = {
            "logins": self.logins,
            "reads": self.reads,
            "updatedAt": now,
        }
        try:
            self.path.parent.mkdir(parents=True, exist_ok=True)
            temporary = self.path.with_suffix(self.path.suffix + ".tmp")
            temporary.write_text(json.dumps(payload, ensure_ascii=False), encoding="utf-8")
            os.replace(temporary, self.path)
        except OSError:
            pass


class TransferFaultController:
    def __init__(self, root: Path, control_path: Path):
        self.root = root.resolve()
        self.control_path = control_path.resolve()
        self._lock = threading.Lock()

    def claim(self, path: Path, size: int) -> int | None:
        try:
            relative = path.resolve().relative_to(self.root).as_posix()
        except ValueError:
            return None
        with self._lock:
            if not self.control_path.is_file():
                return None
            data = json.loads(self.control_path.read_text(encoding="utf-8"))
            if not data.get("enabled") or int(data.get("remainingFailures", 0)) <= 0:
                return None
            if str(data.get("targetRelative", "")).strip("/") != relative.strip("/"):
                return None
            percent = max(1, min(99, int(data.get("progressPercent", 50))))
            fail_after = max(1, min(max(1, size - 1), math.ceil(size * percent / 100)))
            data["remainingFailures"] = int(data.get("remainingFailures", 0)) - 1
            data["claimedCount"] = int(data.get("claimedCount", 0)) + 1
            data["claimedAt"] = time.time()
            data["failAfterBytes"] = fail_after
            temporary = self.control_path.with_suffix(self.control_path.suffix + ".tmp")
            temporary.write_text(json.dumps(data, ensure_ascii=False, indent=2), encoding="utf-8")
            os.replace(temporary, self.control_path)
            return fail_after

    def mark_triggered(self, path: Path, fail_after: int) -> None:
        try:
            relative = path.resolve().relative_to(self.root).as_posix()
        except ValueError:
            return
        with self._lock:
            if not self.control_path.is_file():
                return
            data = json.loads(self.control_path.read_text(encoding="utf-8"))
            if str(data.get("targetRelative", "")).strip("/") != relative.strip("/"):
                return
            data["triggeredCount"] = int(data.get("triggeredCount", 0)) + 1
            data["triggeredAt"] = time.time()
            data["triggeredAfterBytes"] = fail_after
            temporary = self.control_path.with_suffix(self.control_path.suffix + ".tmp")
            temporary.write_text(json.dumps(data, ensure_ascii=False, indent=2), encoding="utf-8")
            os.replace(temporary, self.control_path)

    def reject_authentication(self, username: str) -> bool:
        with self._lock:
            if not self.control_path.is_file():
                return False
            data = json.loads(self.control_path.read_text(encoding="utf-8"))
            if not data.get("enabled") or data.get("mode") != "auth-reject":
                return False
            expected = str(data.get("username", "")).strip()
            if expected and expected != username:
                return False
            data["authFailureTriggeredCount"] = int(data.get("authFailureTriggeredCount", 0)) + 1
            data["authFailureTriggeredAt"] = time.time()
            temporary = self.control_path.with_suffix(self.control_path.suffix + ".tmp")
            temporary.write_text(json.dumps(data, ensure_ascii=False, indent=2), encoding="utf-8")
            os.replace(temporary, self.control_path)
            return True

    def reject_retrieval(self, path: Path) -> bool:
        """E14: fail the new file's RETR even on an already authenticated session."""
        try:
            relative = path.resolve().relative_to(self.root).as_posix()
        except ValueError:
            return False
        with self._lock:
            if not self.control_path.is_file():
                return False
            data = json.loads(self.control_path.read_text(encoding="utf-8"))
            now = time.time()
            if (not data.get("enabled") or data.get("mode") != "retr-reject"
                    or now >= float(data.get("rejectUntil", 0))
                    or relative != str(data.get("targetRelative", "")).strip("/")):
                return False
            data["retrFailureTriggeredCount"] = int(data.get("retrFailureTriggeredCount", 0)) + 1
            data.setdefault("firstRetrFailureAt", now)
            data["lastRetrFailureAt"] = now
            temporary = self.control_path.with_suffix(self.control_path.suffix + ".tmp")
            temporary.write_text(json.dumps(data, ensure_ascii=False, indent=2), encoding="utf-8")
            os.replace(temporary, self.control_path)
            return True


class FaultingReader:
    def __init__(self, wrapped, fail_after: int, on_reset=None):
        self._wrapped = wrapped
        self._fail_after = fail_after
        self._delivered = 0
        self._on_reset = on_reset

    def read(self, size: int = -1):
        if self._delivered >= self._fail_after:
            if self._on_reset is not None:
                callback, self._on_reset = self._on_reset, None
                callback()
            raise ConnectionResetError("LOCALTEST injected FTP transfer reset")
        remaining = self._fail_after - self._delivered
        requested = remaining if size is None or size < 0 else min(size, remaining)
        data = self._wrapped.read(requested)
        self._delivered += len(data)
        return data

    def __getattr__(self, name):
        return getattr(self._wrapped, name)

    def __enter__(self):
        return self

    def __exit__(self, exc_type, exc, tb):
        return self._wrapped.__exit__(exc_type, exc, tb)


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="LOCALTEST-only FTP server")
    parser.add_argument("--root", required=True)
    parser.add_argument("--test-root", required=True)
    parser.add_argument("--host", default="127.0.0.1")
    parser.add_argument("--port", type=int, default=21210)
    parser.add_argument("--user", default="localtest")
    parser.add_argument("--password-env", default="LOCALTEST_FTP_PASSWORD")
    parser.add_argument("--fault-control")
    parser.add_argument("--stats")
    args = parser.parse_args(argv)
    require_localtest_ack()
    root = assert_under_test_root(Path(args.root), Path(args.test_root))
    root.mkdir(parents=True, exist_ok=True)
    stats_path = (
        assert_under_test_root(Path(args.stats), Path(args.test_root))
        if args.stats else root.parent / "ftp-stats.json"
    )
    stats = TransferStats(stats_path)
    password = os.environ.get(args.password_env)
    if not password:
        raise RuntimeError(f"missing password environment variable: {args.password_env}")
    try:
        from pyftpdlib.authorizers import AuthenticationFailed, DummyAuthorizer
        from pyftpdlib.filesystems import AbstractedFS
        from pyftpdlib.handlers import FTPHandler
        from pyftpdlib.servers import FTPServer
    except ImportError as exc:
        raise RuntimeError("pyftpdlib is required for the local FTP service") from exc
    class LocalTestAuthorizer(DummyAuthorizer):
        def validate_authentication(self, username, supplied_password, handler):
            if controller is not None and controller.reject_authentication(username):
                raise AuthenticationFailed("LOCALTEST injected FTP 530 authentication failure")
            return super().validate_authentication(username, supplied_password, handler)

    authorizer = LocalTestAuthorizer()
    authorizer.add_user(args.user, password, str(root), perm="elradfmwMT")
    controller = None
    if args.fault_control:
        control_path = assert_under_test_root(Path(args.fault_control), Path(args.test_root))
        controller = TransferFaultController(root, control_path)

    class LocalTestFilesystem(AbstractedFS):
        def open(self, filename, mode):
            opened = super().open(filename, mode)
            if "r" in mode:
                try:
                    relative = Path(filename).resolve().relative_to(root).as_posix()
                except ValueError:
                    relative = str(filename)
                stats.count_read(relative)
                if controller is not None:
                    try:
                        size = Path(filename).stat().st_size
                        fail_after = controller.claim(Path(filename), size)
                    except Exception:
                        opened.close()
                        raise
                    if fail_after is not None:
                        return FaultingReader(
                            opened,
                            fail_after,
                            lambda: controller.mark_triggered(Path(filename), fail_after),
                        )
            return opened

    class LocalTestHandler(FTPHandler):
        def ftp_RETR(self, file):
            if controller is not None and controller.reject_retrieval(Path(file)):
                self.respond("451 LOCALTEST injected FTP retrieval failure")
                return
            return super().ftp_RETR(file)

        def on_login(self, username):
            stats.count_login()

    handler = LocalTestHandler
    handler.authorizer = authorizer
    handler.banner = "dicom-image-sync LOCALTEST FTP"
    # 200 passive slots: the jar opens one data connection per file attempt, so a
    # 20-slot pool serializes giant-case transfers into avoidable connect failures.
    handler.passive_ports = range(30000, 30200)
    handler.abstracted_fs = LocalTestFilesystem
    handler.use_sendfile = False
    FTPServer((args.host, args.port), handler).serve_forever(timeout=0.5, blocking=True, handle_exit=True)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
