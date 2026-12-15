#!/usr/bin/env python3
"""Probe Roku DIAL app discovery and optionally attempt a bare app launch.

This sends no session URL or other launch payload. A successful probe on one
device does not establish support for arbitrary sideloaded channels.
"""

import argparse
import socket
import time
from urllib.error import HTTPError, URLError
from urllib.parse import quote
from urllib.request import Request, urlopen
from xml.etree import ElementTree

GROUP = ("239.255.255.250", 1900)
SEARCH = (
    "M-SEARCH * HTTP/1.1\r\n"
    "HOST: 239.255.255.250:1900\r\n"
    'MAN: "ssdp:discover"\r\n'
    "MX: 2\r\n"
    "ST: urn:dial-multiscreen-org:service:dial:1\r\n\r\n"
).encode("ascii")


def find_dial_devices(timeout):
    results = {}
    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM, socket.IPPROTO_UDP)
    try:
        sock.settimeout(0.25)
        sock.sendto(SEARCH, GROUP)
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            try:
                data, address = sock.recvfrom(8192)
            except socket.timeout:
                continue
            headers = {}
            for line in data.decode("iso-8859-1", "replace").splitlines()[1:]:
                if ":" in line:
                    key, value = line.split(":", 1)
                    headers[key.strip().lower()] = value.strip()
            if headers.get("location") and headers.get("application-url"):
                base = headers["application-url"].rstrip("/") + "/"
                results[base] = {
                    "source": address[0],
                    "location": headers["location"],
                    "application_url": base,
                    "usn": headers.get("usn", ""),
                }
    finally:
        sock.close()
    return list(results.values())


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--timeout", type=float, default=3)
    parser.add_argument("--app", required=True,
                        help="DIAL application name to inspect (e.g. PixelStream)")
    parser.add_argument("--launch", action="store_true",
                        help="POST an empty body to launch the named app; no URL is passed")
    args = parser.parse_args()
    if not 0 < args.timeout <= 60:
        parser.error("--timeout must be between 0 and 60 seconds")
    if not args.app or len(args.app) > 128 or "/" in args.app:
        parser.error("--app must be a non-empty app name (max 128 chars)")

    devices = find_dial_devices(args.timeout)
    if not devices:
        print("No DIAL SSDP advertisements with Application-URL found. "
              "Check same-LAN multicast/firewall and Roku support.")
        return 1
    failures = 0
    for device in devices:
        print(f'DIAL device {device["source"]}: {device["application_url"]}')
        app_url = device["application_url"] + quote(args.app, safe="")
        try:
            with urlopen(app_url, timeout=4) as response:
                body = response.read(8192).decode("utf-8", "replace")
                print(f"GET {app_url}: HTTP {response.status}")
                try:
                    root = ElementTree.fromstring(body)
                    state = next((element.text for element in root.iter()
                                  if element.tag.rsplit("}", 1)[-1] == "state"), None)
                    if state:
                        print(f"Application state: {state}")
                except ElementTree.ParseError:
                    print(body[:300])
        except (HTTPError, URLError, TimeoutError) as error:
            failures += 1
            print(f"DIAL app lookup failed for {device['source']}: {error}")
            continue

        if args.launch:
            print("Attempting documented DIAL bare launch only; no launch data is sent.")
            try:
                request = Request(app_url, data=b"", method="POST")
                with urlopen(request, timeout=8) as response:
                    print(f"POST {app_url}: HTTP {response.status}")
                    print(response.read(1000).decode("utf-8", "replace"))
            except (HTTPError, URLError, TimeoutError) as error:
                failures += 1
                print(f"DIAL launch attempt failed for {device['source']}: {error}")
    print("A successful bare launch only proves behavior for this device/app "
          "combination; custom sideload launch and session-parameter delivery remain unverified.")
    return 1 if failures == len(devices) else 0


if __name__ == "__main__":
    raise SystemExit(main())
