import importlib.util
import pathlib
import unittest


SPEC = importlib.util.spec_from_file_location(
    "discover", pathlib.Path(__file__).parents[1] / "tools" / "discover.py")
discover = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(discover)


class ParseResponseTests(unittest.TestCase):
    def test_parses_case_insensitive_headers(self):
        response = (b"HTTP/1.1 200 OK\r\n"
                    b"lOcAtIoN: http://192.0.2.1:8060/\r\n"
                    b"st: roku:ecp\r\n"
                    b"USN: uuid:roku:ecp:serial\r\n\r\n")
        self.assertEqual(discover.parse_response(response, "192.0.2.1"), {
            "location": "http://192.0.2.1:8060/",
            "usn": "uuid:roku:ecp:serial",
            "source": "192.0.2.1",
        })

    def test_rejects_non_200(self):
        self.assertIsNone(discover.parse_response(
            b"HTTP/1.1 404 Nope\r\nLocation: http://192.0.2.1/\r\nST: roku:ecp\r\n"))

    def test_rejects_missing_location_and_non_roku(self):
        self.assertIsNone(discover.parse_response(b"HTTP/1.1 200 OK\r\nST: roku:ecp\r\n"))
        self.assertIsNone(discover.parse_response(
            b"HTTP/1.1 200 OK\r\nLocation: http://host/\r\nST: upnp:rootdevice\r\n"))


if __name__ == "__main__":
    unittest.main()
