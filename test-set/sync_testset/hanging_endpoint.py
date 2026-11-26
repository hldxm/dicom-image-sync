from __future__ import annotations

import argparse
import json
import os
import socket
import threading
import time
from pathlib import Path

from .safety import assert_under_test_root, require_localtest_ack


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="LOCALTEST endpoint that accepts and deliberately never replies")
    parser.add_argument("--host", default="127.0.0.1")
    parser.add_argument("--port", type=int, default=21210)
    parser.add_argument("--event-file", required=True)
    parser.add_argument("--test-root", required=True)
    args = parser.parse_args(argv)
    require_localtest_ack()
    if args.host not in {"127.0.0.1", "localhost", "::1"}:
        raise RuntimeError("hanging endpoint must bind loopback only")
    event_file = assert_under_test_root(Path(args.event_file), Path(args.test_root))
    event_file.parent.mkdir(parents=True, exist_ok=True)
    event_file.write_text(json.dumps({
        "injected": True,
        "kind": "accepted-connection-no-reply",
        "acceptedCount": 0,
        "startedAt": time.time(),
    }, indent=2), encoding="utf-8")
    clients: list[socket.socket] = []
    lock = threading.Lock()
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as server:
        server.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        server.bind(("127.0.0.1", args.port))
        server.listen(32)
        while True:
            client, _ = server.accept()
            with lock:
                clients.append(client)
                data = json.loads(event_file.read_text(encoding="utf-8"))
                data["acceptedCount"] = int(data.get("acceptedCount", 0)) + 1
                data["lastAcceptedAt"] = time.time()
                temporary = event_file.with_suffix(event_file.suffix + ".tmp")
                temporary.write_text(json.dumps(data, indent=2), encoding="utf-8")
                os.replace(temporary, event_file)


if __name__ == "__main__":
    raise SystemExit(main())
