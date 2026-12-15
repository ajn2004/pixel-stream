"""Tests for authenticated endpoint validation and the independent control client."""

import json
import socket
import threading
import time
import unittest
from contextlib import redirect_stdout
from io import StringIO

from tools.control_protocol_client import run, validate_stream_url


TOKEN = "0123456789abcdef" * 3
VALID_URL = f"http://192.168.1.42:8766/frame.jpg?token={TOKEN}"


class ControlProtocolClientTests(unittest.TestCase):
    def test_accepts_android_generated_framebuffer_url(self):
        validate_stream_url(VALID_URL)

    def test_rejects_malformed_authenticated_framebuffer_urls(self):
        malformed = (
            VALID_URL.replace("http://", "https://"),
            VALID_URL.replace("/frame.jpg", "/other.jpg"),
            VALID_URL.replace(":8766", ":8767"),
            VALID_URL.replace("192.168.1.42", "roku.local"),
            VALID_URL.replace("token=", "other="),
            f"http://192.168.1.42:8766/frame.jpg?token={TOKEN[:-1]}",
            f"http://192.168.1.42:8766/frame.jpg?token={'g' * 48}",
            f"http://user:pass@192.168.1.42:8766/frame.jpg?token={TOKEN}",
            f"http://[::1]:8766/frame.jpg?token={TOKEN}",
        )
        for value in malformed:
            with self.subTest(value=value[:48]):
                with self.assertRaises(ValueError):
                    validate_stream_url(value)

    def test_client_sends_stream_and_validates_started(self):
        server = socket.socket()
        server.bind(("127.0.0.1", 0))
        server.listen(1)
        port = server.getsockname()[1]
        failure = []

        def peer():
            try:
                connection, _ = server.accept()
                with connection:
                    reader = connection.makefile("rb")
                    hello = json.loads(reader.readline())
                    self.assertEqual("HELLO", hello["type"])
                    connection.sendall(b'{"v":1,"type":"READY","service":"pixelstream"}\n')
                    connect = json.loads(reader.readline())
                    self.assertEqual("CONNECT", connect["type"])
                    session = connect["session"]
                    approval = {"v": 1, "type": "APPROVED", "session": session}
                    connection.sendall(json.dumps(approval).encode() + b"\n")
                    stream = json.loads(reader.readline())
                    self.assertEqual("STREAM", stream["type"])
                    self.assertEqual(session, stream["session"])
                    self.assertEqual(VALID_URL, stream["url"])
                    started = {"v": 1, "type": "STARTED", "session": session}
                    connection.sendall(json.dumps(started).encode() + b"\n")
                    time.sleep(0.15)
            except BaseException as error:
                failure.append(error)
            finally:
                server.close()

        thread = threading.Thread(target=peer)
        thread.start()
        try:
            with redirect_stdout(StringIO()):
                run("127.0.0.1", port, 2, 0.05, VALID_URL)
        finally:
            thread.join(2)
            server.close()
        self.assertFalse(thread.is_alive())
        self.assertEqual([], failure)


if __name__ == "__main__":
    unittest.main()
