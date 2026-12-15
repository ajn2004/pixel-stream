"""Local tests for latest-frame HTTP serving."""

import os
import shutil
import subprocess
import sys
import time
import unittest
from urllib.error import HTTPError
from urllib.request import urlopen


SCRIPT = os.path.join(os.path.dirname(__file__), "..", "tools", "test_framebuffer.py")


@unittest.skipUnless(shutil.which("ffmpeg"), "FFmpeg is required")
class FramebufferTests(unittest.TestCase):
    def test_latest_jpeg_is_served_without_caching(self):
        port = 20000 + os.getpid() % 1000
        process = subprocess.Popen(
            [sys.executable, SCRIPT, "--width", "320", "--height", "240",
             "--fps", "5", "--port", str(port)],
            stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True,
        )
        try:
            process.stdout.readline()
            deadline = time.monotonic() + 12
            while time.monotonic() < deadline:
                try:
                    with urlopen(f"http://127.0.0.1:{port}/frame.jpg", timeout=2) as response:
                        frame = response.read()
                        self.assertEqual(response.headers.get_content_type(), "image/jpeg")
                        self.assertIn("no-store", response.headers["Cache-Control"])
                        first_sequence = int(response.headers["X-Frame-Sequence"])
                    time.sleep(0.5)
                    with urlopen(f"http://127.0.0.1:{port}/frame.jpg", timeout=2) as response:
                        second_sequence = int(response.headers["X-Frame-Sequence"])
                    self.assertTrue(frame.startswith(b"\xff\xd8") and frame.endswith(b"\xff\xd9"))
                    self.assertGreater(second_sequence, first_sequence)
                    return
                except HTTPError as error:
                    error.close()
                    time.sleep(0.1)
                except OSError:
                    time.sleep(0.1)
            self.fail("framebuffer endpoint did not become available")
        finally:
            process.terminate()
            process.wait(timeout=5)
            process.stdout.close()


if __name__ == "__main__":
    unittest.main()
