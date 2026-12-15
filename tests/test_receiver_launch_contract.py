"""Regression guards for the BrightScript receiver launch contract."""

import pathlib
import re
import unittest


ROOT = pathlib.Path(__file__).resolve().parents[1]
MAIN = (ROOT / "roku/source/main.brs").read_text()
SCENE = (ROOT / "roku/components/MainScene.brs").read_text()
MANIFEST = (ROOT / "roku/manifest").read_text()


class ReceiverLaunchContractTests(unittest.TestCase):
    def test_approval_decision_is_committed_once_before_dialog_dismissal(self):
        decision = SCENE.split("sub decideApproval", 1)[1].split(
            "function IsAuthenticatedFramebufferUrl", 1
        )[0]
        self.assertLess(
            decision.index("m.approvalPending = false"),
            decision.index("m.top.dialog = invalid"),
        )
        self.assertEqual(decision.count("m.top.controlReply ="), 2)
        approved = decision.split("if approved then", 1)[1].split(
            "else", 1
        )[0]
        self.assertNotIn('m.pendingSession = ""', approved)
        self.assertIn("dialog.unobserveField(\"buttonSelected\")", decision)
        self.assertIn("m.top.dialog.isSameNode(m.approvalDialog)", SCENE)

    def test_decline_cancel_and_timeout_release_control_session(self):
        self.assertIn('if kind <> "APPROVED" or not sent then', MAIN)
        self.assertIn('SendControl(connections[key].socket, "ERROR"', MAIN)
        self.assertIn("connections[key].socket.Close()", MAIN)
        self.assertIn('decideApproval(false, true)', SCENE)

    def test_scenegraph_nodes_are_not_compared_with_equality_operators(self):
        for path in (ROOT / "roku").rglob("*.brs"):
            source = path.read_text()
            for line_number, line in enumerate(source.splitlines(), 1):
                if re.search(r"\bif\s+(?:m\.(?:top|player|frame[A-Za-z]+|approvalDialog)|dialog|node|poster)\s*(?:=|<>)\s*(?:m\.|dialog\b|node\b|poster\b)", line, re.IGNORECASE):
                    self.fail(f"Possible SceneGraph node equality at {path}:{line_number}: {line}")

    def test_control_reply_handoff_is_registered_after_show_and_diagnosed(self):
        self.assertLess(MAIN.index("screen.Show()"), MAIN.index('scene.observeField("controlReply", port)'))
        self.assertIn('LCase(fieldName) = "controlreply"', MAIN)
        self.assertIn('print "PixelStream control: controlReply dataType=" + replyType', MAIN)
        self.assertIn("sessionMatch=", MAIN)
        self.assertIn("socketExists=", MAIN)
        self.assertIn("SendStr(Mid(payload, sentTotal + 1))", MAIN)
        self.assertIn("sentTotal = sentTotal + sent", MAIN)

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

    def test_authenticated_stream_endpoint_has_separate_types_and_diagnostics(self):
        stream = SCENE.split('if kind = "STREAM"', 1)[1].split(
            "sub onApprovalSelected", 1
        )[0]
        validator = SCENE.split("function IsAuthenticatedFramebufferUrl", 1)[1].split(
            "sub stopControlledSession", 1
        )[0]
        self.assertIn('urlType <> "String" and urlType <> "roString"', stream)
        self.assertIn("Len(url) = 0 or Len(url) > 2048", stream)
        for reason in (
            "scheme", "path", "authority", "port", "IPv4",
            "token presence", "token length", "token encoding",
        ):
            self.assertIn(f"reason={reason}", validator)
        self.assertNotIn('print "PixelStream control: authenticated endpoint rejected reason=" + url', validator)

    def test_control_error_reason_is_preserved_through_json_encoding(self):
        send = MAIN.split("function SendControl(", 1)[1].split(
            "function SendControlLine", 1
        )[0]
        self.assertIn("SafeControlReason(reason)", send)
        self.assertNotIn("Connection was not accepted", send)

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
