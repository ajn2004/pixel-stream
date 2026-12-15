import email.message
import importlib.util
import pathlib
import socket
import unittest
from unittest.mock import Mock, patch


SPEC = importlib.util.spec_from_file_location(
    "probe_dial", pathlib.Path(__file__).parents[1] / "tools" / "probe_dial.py")
dial = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(dial)


class DialDiscoveryTests(unittest.TestCase):
    def test_find_dial_devices_sends_ssdp_and_fetches_description(self):
        ssdp = (b"HTTP/1.1 200 OK\r\n"
                b"LOCATION: http://192.0.2.20:8060/device.xml\r\n\r\n")
        fake_socket = Mock()
        fake_socket.recvfrom.side_effect = [
            (ssdp, ("192.0.2.20", 1900)),
            socket.timeout,
        ]
        with patch.object(dial.socket, "socket", return_value=fake_socket), \
                patch.object(dial.time, "monotonic", side_effect=[0, 0, 2]), \
                patch.object(dial, "fetch_application_url",
                             return_value="http://192.0.2.20:8060/apps/") as fetch:
            devices = dial.find_dial_devices(1)

        fake_socket.sendto.assert_called_once_with(dial.SEARCH, dial.GROUP)
        fetch.assert_called_once_with("http://192.0.2.20:8060/device.xml",
                                      "192.0.2.20")
        self.assertEqual(devices[0]["application_url"],
                         "http://192.0.2.20:8060/apps/")

    def test_ssdp_then_device_description_handshake(self):
        ssdp = (
            b"HTTP/1.1 200 OK\r\n"
            b"LOCATION: http://192.0.2.20:8060/device.xml\r\n"
            b"USN: uuid:roku:test\r\n\r\n"
        )
        parsed = dial.parse_ssdp_response(ssdp)
        self.assertEqual(parsed["location"], "http://192.0.2.20:8060/device.xml")

        response = Mock()
        response.headers = email.message.Message()
        response.headers["Application-URL"] = "http://192.0.2.20:8060/apps/"
        response.__enter__ = Mock(return_value=response)
        response.__exit__ = Mock(return_value=False)
        opener = Mock(return_value=response)
        base = dial.fetch_application_url(
            parsed["location"], "192.0.2.20", opener=opener)

        self.assertEqual(base, "http://192.0.2.20:8060/apps/")
        opener.assert_called_once_with(parsed["location"], timeout=4)

    def test_rejects_missing_or_malformed_ssdp_location(self):
        self.assertIsNone(dial.parse_ssdp_response(
            b"HTTP/1.1 200 OK\r\nUSN: uuid:roku:test\r\n\r\n"))
        self.assertIsNone(dial.parse_ssdp_response(
            b"HTTP/1.1 500 Error\r\nLOCATION: http://192.0.2.20/\r\n"))

    def test_rejects_missing_application_url_header(self):
        response = Mock()
        response.headers = email.message.Message()
        response.__enter__ = Mock(return_value=response)
        response.__exit__ = Mock(return_value=False)
        with self.assertRaisesRegex(ValueError, "no Application-URL"):
            dial.fetch_application_url(
                "http://192.0.2.20/device.xml", "192.0.2.20",
                opener=Mock(return_value=response))

    def test_rejects_invalid_or_foreign_advertised_endpoints(self):
        for location in (
            "http://192.0.2.99/device.xml",
            "file:///device.xml",
            "http://user@192.0.2.20/device.xml",
        ):
            with self.subTest(location=location):
                with self.assertRaises(ValueError):
                    dial.fetch_application_url(location, "192.0.2.20",
                                               opener=Mock())

        response = Mock()
        response.headers = email.message.Message()
        response.headers["Application-URL"] = "http://192.0.2.99/apps/"
        response.__enter__ = Mock(return_value=response)
        response.__exit__ = Mock(return_value=False)
        with self.assertRaisesRegex(ValueError, "not .* SSDP sender"):
            dial.fetch_application_url(
                "http://192.0.2.20/device.xml", "192.0.2.20",
                opener=Mock(return_value=response))


if __name__ == "__main__":
    unittest.main()
