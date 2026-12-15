#!/usr/bin/env python3
"""Wait for a newly started Android stream, validate live JPEGs, then launch Roku."""

import argparse
import html
import subprocess
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
import xml.etree.ElementTree as ET


PACKAGE = "org.pixelstream"
PREFS = f"/data/data/{PACKAGE}/shared_prefs/session.xml"


def adb(serial, *args, timeout=8):
    command = ["adb"]
    if serial:
        command += ["-s", serial]
    return subprocess.run(command + list(args), check=True, capture_output=True,
                          text=True, timeout=timeout).stdout


def session(serial):
    try:
        text = adb(serial, "shell", "run-as", PACKAGE, "cat", PREFS)
        root = ET.fromstring(text)
        values = {node.attrib.get("name"): node.attrib.get("value", node.text or "") for node in root}
        return values.get("active") == "true", html.unescape(values.get("url", ""))
    except (FileNotFoundError, subprocess.CalledProcessError, subprocess.TimeoutExpired, ET.ParseError):
        return False, ""


def get_frame(url, timeout):
    request = urllib.request.Request(url, headers={"Cache-Control": "no-cache"})
    with urllib.request.urlopen(request, timeout=timeout) as response:
        body = response.read()
        sequence = response.headers.get("X-Frame-Sequence")
        if response.status != 200 or not sequence:
            raise RuntimeError("frame endpoint did not return a sequence-numbered HTTP 200")
        if len(body) < 4 or not body.startswith(b"\xff\xd8") or not body.endswith(b"\xff\xd9"):
            raise RuntimeError("frame endpoint returned invalid JPEG data")
        return int(sequence), body


def wait_for_new_session(serial, previous_url, deadline):
    while time.monotonic() < deadline:
        active, url = session(serial)
        if active and url and url != previous_url:
            return url
        time.sleep(1)
    raise TimeoutError("no fresh active Android streaming session appeared; start streaming and approve capture")


def verify_advancing_frames(url, count, timeout, deadline):
    seen = set()
    last_sequence = -1
    while time.monotonic() < deadline and len(seen) < count:
        try:
            sequence, jpeg = get_frame(url, timeout)
            if sequence > last_sequence:
                seen.add(sequence)
                last_sequence = sequence
                print(f"Validated JPEG frame sequence {sequence} ({len(jpeg)} bytes)")
        except (OSError, ValueError, RuntimeError, urllib.error.URLError) as error:
            detail = f"HTTP {error.code}" if isinstance(error, urllib.error.HTTPError) else type(error).__name__
            print(f"Waiting for valid frame ({detail})", file=sys.stderr)
        time.sleep(0.35)
    if len(seen) < count:
        raise TimeoutError(f"received {len(seen)} advancing valid JPEG frames; expected {count}")


def launch_roku(roku_ip, stream_url, timeout):
    params = urllib.parse.urlencode({
        "contentId": stream_url,
        "mediaType": "video",
        "mode": "framebuffer",
        "dev": "true",
    })
    request = urllib.request.Request(
        f"http://{roku_ip}:8060/launch/dev?{params}",
        data=b"",
        method="POST",
    )
    with urllib.request.urlopen(request, timeout=timeout) as response:
        if response.status < 200 or response.status >= 300:
            raise RuntimeError(f"Roku development launch returned HTTP {response.status}")
        print(f"Roku development launch accepted (HTTP {response.status}); confirm playback on the TV")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--roku", required=True, help="Roku LAN IPv4 address")
    parser.add_argument("--serial", help="ADB device serial (defaults to the only connected device)")
    parser.add_argument("--wait", type=int, default=180, help="session/frame wait timeout in seconds")
    parser.add_argument("--frames", type=int, default=3, help="number of advancing JPEGs to validate")
    parser.add_argument("--request-timeout", type=float, default=5.0)
    launch_group = parser.add_mutually_exclusive_group()
    launch_group.add_argument("--cold-launch", action="store_true",
                              help="wait for a new Android session and launch the Roku app")
    launch_group.add_argument("--existing-session", action="store_true",
                              help="reuse the currently active Android URL for a Roku warm launch")
    args = parser.parse_args()
    if args.wait < 1 or args.frames < 2:
        parser.error("--wait must be positive and --frames must be at least 2")

    baseline_active, baseline_url = session(args.serial)
    if args.existing_session and baseline_active and baseline_url:
        url = baseline_url
    else:
        url = ""
    if baseline_active and not args.existing_session:
        print("Waiting for a new Android session; the currently active session will not be reused")
    deadline = time.monotonic() + args.wait
    try:
        if not url:
            url = wait_for_new_session(args.serial, baseline_url, deadline)
        print("Found a fresh Android streaming session; validating frames")
        verify_advancing_frames(url, args.frames, args.request_timeout, deadline)
        launch_roku(args.roku, url, args.request_timeout)
    except (TimeoutError, RuntimeError, urllib.error.URLError, subprocess.CalledProcessError) as error:
        detail = f"HTTP {error.code}" if isinstance(error, urllib.error.HTTPError) else type(error).__name__
        print(f"Android-to-Roku workstation validation failed ({detail})", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
