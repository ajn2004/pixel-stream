#!/usr/bin/env python3
"""Serve the most recently completed real-time FFmpeg JPEG frame."""

import argparse
import http.server
import shutil
import signal
import subprocess
import sys
import threading
from urllib.parse import parse_qsl, urlencode, urlsplit


class LatestFrame:
    def __init__(self):
        self.lock = threading.Lock()
        self.data = None
        self.sequence = 0

    def publish(self, data):
        with self.lock:
            self.data = data
            self.sequence += 1

    def snapshot(self):
        with self.lock:
            return self.data, self.sequence


def jpeg_frames(stream):
    """Extract complete JPEGs from FFmpeg's image2pipe without retaining history."""
    buffer = bytearray()
    while True:
        chunk = stream.read(8192)
        if not chunk:
            return
        buffer.extend(chunk)
        while True:
            start = buffer.find(b"\xff\xd8")
            if start < 0:
                buffer.clear()
                break
            end = buffer.find(b"\xff\xd9", start + 2)
            if end < 0:
                if start:
                    del buffer[:start]
                if len(buffer) > 32 * 1024 * 1024:
                    buffer.clear()
                break
            frame = bytes(buffer[start:end + 2])
            del buffer[:end + 2]
            yield frame


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--width", type=int, default=1280)
    parser.add_argument("--height", type=int, default=720)
    parser.add_argument("--quality", type=int, default=5,
                        help="FFmpeg MJPEG qscale, 2 (best) through 31")
    parser.add_argument("--fps", type=float, default=15)
    parser.add_argument("--port", type=int, default=8766)
    parser.add_argument("--verbose", action="store_true",
                        help="log HTTP requests and served-frame details")
    args = parser.parse_args()
    if not (160 <= args.width <= 3840 and 120 <= args.height <= 2160):
        parser.error("resolution must be between 160x120 and 3840x2160")
    if not (2 <= args.quality <= 31):
        parser.error("quality must be 2..31")
    if not (1 <= args.fps <= 30):
        parser.error("frame rate must be 1..30")
    if not (1024 <= args.port <= 65535):
        parser.error("port must be 1024..65535")
    ffmpeg = shutil.which("ffmpeg")
    if not ffmpeg:
        parser.error("FFmpeg is required")

    latest = LatestFrame()
    size = f"{args.width}x{args.height}"
    fps = f"{args.fps:g}"
    filters = (
        f"drawtext=text='%{{localtime\\:%Y-%m-%d_%H-%M-%S.%3N}}  frame\\:%{{n}}':"
        "x=24:y=24:fontsize=32:fontcolor=white:"
        "box=1:boxcolor=black@0.7"
    )
    command = [
        ffmpeg, "-hide_banner", "-loglevel", "warning", "-re",
        "-f", "lavfi", "-i", f"testsrc2=size={size}:rate={fps}",
        "-vf", filters, "-an", "-c:v", "mjpeg", "-q:v", str(args.quality),
        "-f", "image2pipe", "pipe:1",
    ]
    process = subprocess.Popen(command, stdout=subprocess.PIPE,
                               stderr=None, bufsize=0)
    stop = threading.Event()

    def terminate(*_):
        stop.set()
        if process.poll() is None:
            process.terminate()

    signal.signal(signal.SIGINT, terminate)
    signal.signal(signal.SIGTERM, terminate)

    def capture():
        try:
            for frame in jpeg_frames(process.stdout):
                if stop.is_set():
                    break
                latest.publish(frame)
        finally:
            stop.set()

    reader = threading.Thread(target=capture, name="jpeg-reader", daemon=True)
    reader.start()

    class Handler(http.server.BaseHTTPRequestHandler):
        def log_response(self, status, sequence, size):
            if not args.verbose:
                return
            parsed = urlsplit(self.path)
            safe_query = urlencode([
                (key, value if key == "seq" else "<redacted>")
                for key, value in parse_qsl(parsed.query, keep_blank_values=True)
            ])
            safe_path = parsed.path + (("?" + safe_query) if safe_query else "")
            print(
                f"HTTP {self.client_address[0]} \"{self.command} {safe_path}\" "
                f"{status} frame_sequence={sequence} response_bytes={size}",
                file=sys.stderr, flush=True,
            )

        def do_GET(self):
            if self.path.split("?", 1)[0] != "/frame.jpg":
                body = b"Not found\n"
                self.send_response(404)
                self.send_header("Content-Type", "text/plain")
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)
                self.log_response(404, 0, len(body))
                return
            data, sequence = latest.snapshot()
            if data is None:
                body = b"Frame not ready\n"
                self.send_response(503)
                self.send_header("Content-Type", "text/plain")
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)
                self.log_response(503, 0, len(body))
                return
            self.send_response(200)
            self.send_header("Content-Type", "image/jpeg")
            self.send_header("Content-Length", str(len(data)))
            self.send_header("Cache-Control", "no-store, no-cache, must-revalidate, max-age=0")
            self.send_header("Pragma", "no-cache")
            self.send_header("X-Frame-Sequence", str(sequence))
            self.end_headers()
            self.wfile.write(data)
            self.log_response(200, sequence, len(data))

        def log_message(self, *_):
            pass

    class Server(http.server.ThreadingHTTPServer):
        daemon_threads = True
        allow_reuse_address = True

    try:
        server = Server(("0.0.0.0", args.port), Handler)
    except OSError:
        terminate()
        process.wait()
        raise
    server.timeout = 0.5
    print(f"Framebuffer stream: http://0.0.0.0:{args.port}/frame.jpg "
          f"({size} at {fps} FPS)", flush=True)
    try:
        while not stop.is_set() and process.poll() is None:
            server.handle_request()
    finally:
        server.server_close()
        terminate()
        process.wait()
        reader.join(timeout=2)
        if process.stdout:
            process.stdout.close()
    return process.returncode if process.returncode not in (0, -signal.SIGTERM) else 0


if __name__ == "__main__":
    sys.exit(main())
