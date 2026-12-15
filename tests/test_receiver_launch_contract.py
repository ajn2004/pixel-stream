"""Regression guards for the BrightScript receiver launch contract."""

import pathlib
import unittest


ROOT = pathlib.Path(__file__).resolve().parents[1]
MAIN = (ROOT / "roku/source/main.brs").read_text()
SCENE = (ROOT / "roku/components/MainScene.brs").read_text()
MANIFEST = (ROOT / "roku/manifest").read_text()


class ReceiverLaunchContractTests(unittest.TestCase):
    def test_url_validation_and_deep_link_parameters_are_present(self):
        resolve = SCENE.split("function ResolveLaunch", 1)[1].split(
            "function ValidateStreamUrl", 1
        )[0]
        validate = SCENE.split("function ValidateStreamUrl", 1)[1].split(
            "function IsFramebufferUrl", 1
        )[0]
        self.assertIn('"url", "streamUrl", "contentId"', resolve)
        self.assertIn("args.DoesExist(\"mode\")", resolve)
        self.assertIn("ValidateStreamUrl(candidate)", resolve)
        self.assertIn("Len(url) > 2048", validate)
        self.assertIn('Left(url, 7) <> "http://"', validate)
        self.assertIn('Left(url, 8) <> "https://"', validate)
        self.assertIn('Instr(1, authority, "@") > 0', validate)
        self.assertIn("IsFramebufferUrl(candidate)", resolve)

    def test_launch_request_is_applied_once_for_cold_and_warm_launch(self):
        self.assertIn('m.top.observeField("launchSequence"', SCENE)
        self.assertIn("scene.launchArgs = inputArgs", MAIN)
        self.assertIn("scene.launchSequence = scene.launchSequence + 1", MAIN)
        self.assertIn('type(msg) = "roInputEvent"', MAIN)
        self.assertIn("supports_input_launch=1", MANIFEST)

    def test_diagnostics_do_not_log_argument_values(self):
        debug = MAIN.split("sub DebugLaunchArgs", 1)[1]
        self.assertIn('key + "=<redacted>"', debug)
        self.assertNotIn("args[key]", debug)

    def test_frame_requests_preserve_queries_and_format_sequence(self):
        request = SCENE.split("sub requestFrame()", 1)[1].split(
            "sub onFrameLoaded()", 1
        )[0]
        self.assertIn('separator = "&"', request)
        self.assertIn("m.frameSeq.ToStr()", request)
        self.assertNotIn("StrI(m.frameSeq)", request)


if __name__ == "__main__":
    unittest.main()
