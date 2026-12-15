#!/usr/bin/env python3
"""Exercise Roku HELLO/CONNECT approval independently of Android."""

from __future__ import annotations

import argparse
import ipaddress
import json
import re
import socket
import sys
import time
import uuid
from urllib.parse import urlsplit


def validate_stream_url(url: str) -> None:
    if not isinstance(url, str) or not 1 <= len(url) <= 2048:
        raise ValueError("STREAM URL must contain 1 to 2048 characters")
    try:
        parsed = urlsplit(url)
        if parsed.scheme != "http":
            raise ValueError("STREAM URL must use http")
        if parsed.username is not None or parsed.password is not None:
            raise ValueError("STREAM URL must not contain authority credentials")
        if parsed.port != 8766 or parsed.path != "/frame.jpg":
            raise ValueError("STREAM URL must target port 8766 and /frame.jpg")
        ipaddress.IPv4Address(parsed.hostname or "")
    except ValueError as exc:
        raise ValueError(f"Invalid authenticated framebuffer URL: {exc}") from exc
    if parsed.fragment:
        raise ValueError("STREAM URL must not contain a fragment")
    token = parsed.query.split("&", 1)[0]
    if not token.startswith("token="):
        raise ValueError("STREAM URL must include token as its first query parameter")
    if not re.fullmatch(r"token=[0-9a-fA-F]{48}", token):
        raise ValueError("STREAM URL token must be 48 hexadecimal characters")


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


def run(host: str, port: int, timeout: float, duplicate_window: float, stream_url: str) -> None:
    validate_stream_url(stream_url)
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

        stream = {"v": 1, "type": "STREAM", "session": session, "url": stream_url}
        sock.sendall(json.dumps(stream, separators=(",", ":")).encode() + b"\n")
        started = read_message(sock, reader, deadline)
        if started.get("v") != 1 or started.get("type") != "STARTED":
            raise ValueError(f"Expected STARTED after STREAM; Roku returned {started.get('type')!r}")
        if started.get("session") != session:
            raise ValueError("STARTED response session ID did not match CONNECT")

        # Observe briefly for duplicate or unexpected follow-up control messages.
        try:
            duplicate = read_message(sock, reader, time.monotonic() + duplicate_window)
        except (TimeoutError, socket.timeout):
            duplicate = None
        if duplicate is not None:
            response_count += 1
            raise ValueError(f"Unexpected extra response after STARTED: {duplicate!r}")
        if response_count != 1:
            raise ValueError(f"Expected exactly one approval response, received {response_count}")
        print("PASS: one APPROVED and one STARTED with matching session IDs")


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("host", help="Roku IPv4 address")
    parser.add_argument("--port", type=int, default=8767)
    parser.add_argument("--timeout", type=float, default=120.0, help="Approval timeout in seconds")
    parser.add_argument("--duplicate-window", type=float, default=1.0)
    parser.add_argument("--stream-url", required=True, help="Authenticated Android framebuffer URL")
    args = parser.parse_args()
    if not (1 <= args.port <= 65535) or args.timeout <= 0 or args.duplicate_window <= 0:
        parser.error("port and timeout values must be positive and valid")
    try:
        run(args.host, args.port, args.timeout, args.duplicate_window, args.stream_url)
    except (OSError, ValueError, TimeoutError, ConnectionError) as exc:
        print(f"FAIL: {exc}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
