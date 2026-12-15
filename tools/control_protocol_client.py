#!/usr/bin/env python3
"""Exercise Roku HELLO/CONNECT approval independently of Android."""

from __future__ import annotations

import argparse
import json
import socket
import sys
import time
import uuid


def read_message(sock: socket.socket, reader, deadline: float) -> dict:
    remaining = deadline - time.monotonic()
    if remaining <= 0:
        raise TimeoutError("Timed out waiting for Roku response")
    sock.settimeout(remaining)
    line = reader.readline(4097)
    if not line:
        raise ConnectionError("Roku closed the control connection")
    if len(line) > 4096 or not line.endswith(b"\n"):
        raise ValueError("Roku response exceeded the line limit or was unterminated")
    try:
        result = json.loads(line)
    except (UnicodeDecodeError, json.JSONDecodeError) as exc:
        raise ValueError("Roku returned invalid JSON") from exc
    if not isinstance(result, dict):
        raise ValueError("Roku response must be a JSON object")
    return result


def run(host: str, port: int, timeout: float, duplicate_window: float) -> None:
    session = str(uuid.uuid4())
    deadline = time.monotonic() + timeout
    with socket.create_connection((host, port), timeout=min(timeout, 5.0)) as sock:
        sock.settimeout(timeout)
        reader = sock.makefile("rb")
        hello = {"v": 1, "type": "HELLO", "service": "pixelstream", "probe": False}
        sock.sendall(json.dumps(hello, separators=(",", ":")).encode() + b"\n")
        ready = read_message(sock, reader, deadline)
        if ready.get("v") != 1 or ready.get("type") != "READY" or ready.get("service") != "pixelstream":
            raise ValueError(f"Incompatible readiness response: {ready!r}")

        connect = {"v": 1, "type": "CONNECT", "session": session, "client": "PythonTestClient"}
        sock.sendall(json.dumps(connect, separators=(",", ":")).encode() + b"\n")
        print("Connected; approve the request on the TV to continue.", flush=True)

        response_count = 0
        response = read_message(sock, reader, deadline)
        response_count += 1
        if response.get("v") != 1:
            raise ValueError("Approval response has an unsupported protocol version")
        if response.get("type") != "APPROVED":
            raise ValueError(f"Expected APPROVED; Roku returned {response.get('type')!r}")
        if response.get("session") != session:
            raise ValueError("APPROVED response session ID did not match CONNECT")

        # Catch duplicate decision writes while allowing the receiver to remain
        # connected briefly after approval. Closing then exercises disconnect cleanup.
        try:
            duplicate = read_message(sock, reader, time.monotonic() + duplicate_window)
        except (TimeoutError, socket.timeout):
            duplicate = None
        if duplicate is not None:
            response_count += 1
            if duplicate.get("type") == "APPROVED":
                raise ValueError("Roku sent more than one APPROVED response")
            raise ValueError(f"Unexpected extra response after approval: {duplicate!r}")
        if response_count != 1:
            raise ValueError(f"Expected exactly one approval response, received {response_count}")
        print("PASS: exactly one APPROVED response with the matching session ID")


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("host", help="Roku IPv4 address")
    parser.add_argument("--port", type=int, default=8767)
    parser.add_argument("--timeout", type=float, default=120.0, help="Approval timeout in seconds")
    parser.add_argument("--duplicate-window", type=float, default=1.0)
    args = parser.parse_args()
    if not (1 <= args.port <= 65535) or args.timeout <= 0 or args.duplicate_window <= 0:
        parser.error("port and timeout values must be positive and valid")
    try:
        run(args.host, args.port, args.timeout, args.duplicate_window)
    except (OSError, ValueError, TimeoutError, ConnectionError) as exc:
        print(f"FAIL: {exc}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
