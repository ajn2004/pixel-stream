#!/usr/bin/env python3
"""Probe Roku DIAL app discovery and optionally attempt a bare app launch.

This sends no session URL or other launch payload. A successful probe on one
device does not establish support for arbitrary sideloaded channels.
"""

import argparse
import ipaddress
import socket
import time
from urllib.error import HTTPError, URLError
from urllib.parse import quote, urlparse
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


def parse_ssdp_response(data):
    """Extract LOCATION and USN from a valid SSDP response."""
    lines = data.decode("iso-8859-1", "replace").splitlines()
    if not lines or not lines[0].upper().startswith("HTTP/1."):
        return None
    try:
        if int(lines[0].split()[1]) != 200:
            return None
    except (IndexError, ValueError):
        return None
    headers = {}
    for line in lines[1:]:
        if ":" in line:
            key, value = line.split(":", 1)
            headers[key.strip().lower()] = value.strip()
    location = headers.get("location")
    return {"location": location, "usn": headers.get("usn", "")} if location else None


def validate_device_url(url, source):
    """Require an HTTP(S) URL whose literal IP is the SSDP sender."""
    try:
        parsed = urlparse(url)
        endpoint = ipaddress.ip_address(parsed.hostname)
        sender = ipaddress.ip_address(source)
    except (TypeError, ValueError):
        return False
    return (
        parsed.scheme in ("http", "https")
        and not parsed.username
        and not parsed.password
        and endpoint == sender
    )


def fetch_application_url(location, source, opener=None):
    """GET the SSDP LOCATION and validate its Application-URL response header."""
    if not validate_device_url(location, source):
        raise ValueError("LOCATION is not an HTTP(S) endpoint on the SSDP sender")
    open_url = opener or urlopen
    with open_url(location, timeout=4) as response:
        application_url = response.headers.get("Application-URL")
    if not application_url:
        raise ValueError("device description response has no Application-URL header")
    if not validate_device_url(application_url, source):
        raise ValueError("Application-URL is not an HTTP(S) endpoint on the SSDP sender")
    return application_url.rstrip("/") + "/"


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
            response = parse_ssdp_response(data)
            if response:
                try:
                    base = fetch_application_url(response["location"], address[0])
                except (OSError, URLError, ValueError, TimeoutError) as error:
                    print(f"Skipping DIAL advertisement from {address[0]}: {error}")
                    continue
                results[base] = {
                    "source": address[0],
                    "location": response["location"],
                    "application_url": base,
                    "usn": response["usn"],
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
        print("No valid DIAL devices found from SSDP LOCATION and the "
              "device-description Application-URL header. Check the LAN, "
              "multicast/firewall, and device support.")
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
