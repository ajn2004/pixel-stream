"""Local workstation integration test for live HLS publication."""

import os
import re
import shutil
import subprocess
import time
import unittest
from urllib.error import HTTPError, URLError
from urllib.request import urlopen


SCRIPT = os.path.join(os.path.dirname(__file__), "..", "tools", "test_stream.sh")


@unittest.skipUnless(shutil.which("ffmpeg"), "FFmpeg is required")
class LiveHlsIntegrationTests(unittest.TestCase):
    def test_playlist_media_sequence_advances_while_http_is_serving(self):
        env = os.environ.copy()
        env.update({
            "PIXELSTREAM_DURATION": "14",
            "PIXELSTREAM_SEGMENT_DURATION": "1",
            "PIXELSTREAM_PLAYLIST_SIZE": "3",
            "PIXELSTREAM_PORT": str(19000 + os.getpid() % 1000),
        })
        process = subprocess.Popen(
            [SCRIPT], stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
            text=True, bufsize=1, env=env,
        )
        try:
            first_line = process.stdout.readline().strip()
            self.assertIn("HLS test stream", first_line, first_line)
            match = re.search(r"(http://\S+/stream\.m3u8)", first_line)
            self.assertIsNotNone(match, first_line)
            playlist_url = match.group(1)
            deadline = time.monotonic() + 25
            sequences = []
            while time.monotonic() < deadline and process.poll() is None:
                try:
                    with urlopen(playlist_url, timeout=2) as response:
                        self.assertEqual(response.status, 200)
                        body = response.read().decode("utf-8")
                    media_sequence = re.search(r"^#EXT-X-MEDIA-SEQUENCE:(\d+)$",
                                                body, re.MULTILINE)
                    self.assertIsNotNone(media_sequence, body)
                    sequences.append(int(media_sequence.group(1)))
                    if sequences[-1] > sequences[0]:
                        return
                except HTTPError as error:
                    error.close()
                except (URLError, TimeoutError, ConnectionError):
                    pass
                time.sleep(0.4)
            output = process.stdout.read()
            self.fail(
                "HLS media sequence did not advance while the HTTP server was "
                f"active; observed {sequences}. Process output:\n{output}"
            )
        finally:
            if process.poll() is None:
                process.terminate()
            try:
                process.wait(timeout=5)
            except subprocess.TimeoutExpired:
                process.kill()
                process.wait(timeout=5)
            process.stdout.close()


if __name__ == "__main__":
    unittest.main()
