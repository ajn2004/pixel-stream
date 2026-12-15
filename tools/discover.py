#!/usr/bin/env python3
"""Discover Roku ECP endpoints with an SSDP M-SEARCH; standard library only."""

import argparse
import socket
import time
from urllib.parse import urlparse

GROUP = ("239.255.255.250", 1900)
REQUEST = (
    "M-SEARCH * HTTP/1.1\r\n"
    "Host: 239.255.255.250:1900\r\n"
    'Man: "ssdp:discover"\r\n'
    "ST: roku:ecp\r\n"
    "MX: 2\r\n\r\n"
).encode("ascii")


def parse_response(data, source=None):
    """Return normalized SSDP response fields, or None for invalid responses."""
    try:
        lines = data.decode("iso-8859-1").replace("\r\n", "\n").split("\n")
    except (AttributeError, UnicodeError):
        return None
    if not lines or not lines[0].upper().startswith("HTTP/1."):
        return None
    try:
        status = int(lines[0].split()[1])
    except (IndexError, ValueError):
        return None
    if status != 200:
        return None
    headers = {}
    for line in lines[1:]:
        if ":" in line:
            key, value = line.split(":", 1)
            headers[key.strip().lower()] = value.strip()
    location = headers.get("location")
    usn = headers.get("usn", "")
    if not location or "roku:ecp" not in (headers.get("st", "") + usn).lower():
        return None
    parsed = urlparse(location)
    if parsed.scheme not in ("http", "https") or not parsed.hostname:
        return None
    return {"location": location, "usn": usn, "source": source}


def discover(timeout=3.0, interface=None):
    found = {}
    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM, socket.IPPROTO_UDP)
    try:
        sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        if interface:
            sock.setsockopt(socket.IPPROTO_IP, socket.IP_MULTICAST_IF,
                            socket.inet_aton(interface))
        sock.settimeout(0.25)
        sock.sendto(REQUEST, GROUP)
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            try:
                data, address = sock.recvfrom(8192)
            except socket.timeout:
                continue
            result = parse_response(data, address[0])
            if result:
                found[result["usn"] or result["location"]] = result
    finally:
        sock.close()
    return list(found.values())


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--timeout", type=float, default=3.0)
    parser.add_argument("--interface", help="local IPv4 address for multicast")
    args = parser.parse_args()
    if args.timeout <= 0 or args.timeout > 60:
        parser.error("--timeout must be between 0 and 60 seconds")
    devices = discover(args.timeout, args.interface)
    if not devices:
        print("No Roku ECP advertisements received.")
        return 1
    for device in devices:
        print(f'{device["location"]}  USN={device["usn"]}  source={device["source"]}')
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
