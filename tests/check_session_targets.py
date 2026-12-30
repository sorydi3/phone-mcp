"""Device-free regression checks. Run with python tests/check_session_targets.py."""

import unittest
from subprocess import CompletedProcess
from unittest.mock import call, patch
from xml.etree import ElementTree as ET

import adb
import test_e2e as smoke


def hierarchy(*rows):
    root = ET.Element("hierarchy")
    for title, top, bottom in rows:
        row = ET.SubElement(root, "node", package=smoke.SETTINGS, clickable="true", enabled="true",
                            bounds=f"[0,{top}][1080,{bottom}]")
        ET.SubElement(row, "node", text=title, package=smoke.SETTINGS, enabled="true",
                      bounds=f"[40,{top}][800,{bottom}]")
    return root


# Run 52790194691, smoke.xml. Only the clickable preferences, with
# interactive labels split back into UIAutomator title children.
CONNECTED = hierarchy(("Pair new device", 598, 753), ("See all", 888, 1043),
                      ("Connection preferences", 1043, 1249))
NAME = hierarchy(("Device name", 600, 800))
HOME = hierarchy(("Storage", 2040, 2260))


def editor(text):
    return ET.fromstring(f'<node package="{smoke.SETTINGS}" class="android.widget.EditText" '
                         f'enabled="true" bounds="[30,400][900,560]" text="{text}"/>')


class SessionTargets(unittest.TestCase):
    def setUp(self):
        for name in ("adb", "_wait_activity", "_wait_for_service", "_start_session",
                     "_session_button", "_approved_http", "_keyboard_bounds"):
            mock = patch.object(smoke, name)
            mock.start()
            self.addCleanup(mock.stop)
        smoke.adb._center = adb._center
        smoke.adb.screen_size.return_value = (1080, 2400)
        smoke._wait_activity.return_value = smoke.SETTINGS + "/.Settings"

    def test_connected_devices_never_approved(self):
        smoke.adb.ui.return_value = CONNECTED
        with self.assertRaisesRegex(AssertionError, "Connection preferences.*1249"):
            smoke.test_session_bottom_navigation(("client", "id"), "token")
        smoke._start_session.assert_not_called()

    def test_scrolled_target_and_flat_label(self):
        smoke.adb.ui.side_effect = [CONNECTED, HOME, HOME]
        smoke._session_button.return_value = dict(front=smoke.SETTINGS, description=" · Active · ",
                                                  width=120, bottom=300)
        bar = dict(type=3, bounds=[0, 2337, 1080, 2400], rootless=True)
        smoke.adb.hook.return_value = {"windows": [bar]}
        smoke.adb.prompt_allow.return_value = None
        row = dict(label="Storage / 40% used", bounds=[0, 2040, 1080, 2260])
        smoke.adb.http.side_effect = [(400, dict(ok=False, error="try again")), (200, dict(ok=True, data=[row]))]
        smoke.adb.top_activity.side_effect = [smoke._wait_activity.return_value, smoke.SETTINGS + "/.Storage"]
        smoke._approved_http.return_value = (200, dict(ok=True, data=dict(performed=True)))
        smoke.test_session_bottom_navigation(("client", "id"), "token")
        smoke._approved_http.assert_called_once_with("POST", "/v1/tap", "client",
                                                     {"x": 540, "y": 2162}, timeout=30)

    def test_unstable_row(self):
        smoke.adb.ui.side_effect = [HOME, CONNECTED]
        with self.assertRaisesRegex(AssertionError, "unstable"):
            smoke._prepare_bottom(1080, 2400)
        self.assertEqual(smoke.adb.ui.call_args_list, [call(require_fresh=True)] * 2)

    def test_missing_then_scroll_and_settle(self):
        moved = hierarchy(("Device name", 710, 910))
        smoke.adb.ui.side_effect = [hierarchy(), HOME, HOME, moved, NAME, NAME,
                                    editor("sdk"), editor("s dk")]
        smoke._keyboard_bounds.return_value = [0, 1400, 1080, 2300]
        swipes = smoke._probe_space("token")[3]
        self.assertEqual(swipes, [("input", "swipe", "540", "1800", "540", "800", "500")])
        self.assertEqual(smoke.adb.shell.call_args_list[1].args, swipes[0])
        smoke.adb.shell.assert_any_call("input", "tap", "420", "700")

    def test_missing_name_bounded_before_approval(self):
        smoke.adb.ui.return_value = HOME
        with self.assertRaisesRegex(AssertionError, "missing Device name.*Storage"):
            smoke.test_session_keyboard_and_user_controls(("client", "id"), "token")
        self.assertEqual(smoke.adb.ui.call_count, 8)
        smoke._start_session.assert_not_called()

    @patch.object(adb.time, "sleep")
    @patch.object(adb, "adb")
    def test_failed_dump_then_fresh_hierarchy(self, run, sleep):
        run.side_effect = [
            CompletedProcess([], 0, "", "ERROR: could not get idle state"), None,
            CompletedProcess([], 0, "UI hierarchy dumped to: file", ""),
            CompletedProcess([], 0, ET.tostring(NAME, encoding="unicode"), ""), None,
        ]
        self.assertIsNotNone(adb.node_with(adb.ui(require_fresh=True), "Device name"))
        first, second = [c.args[-1] for c in run.call_args_list if c.args[1] == "uiautomator"]
        self.assertNotEqual(first, second)
        self.assertEqual(run.call_args_list, [
            call("shell", "uiautomator", "dump", first), call("shell", "rm", "-f", first),
            call("shell", "uiautomator", "dump", second), call("shell", "cat", second),
            call("shell", "rm", "-f", second),
        ])
        sleep.assert_called_once()

    @patch.object(adb.time, "sleep")
    @patch.object(adb, "adb")
    def test_failed_dump_never_reads_stale_xml(self, run, sleep):
        run.return_value = CompletedProcess([], 1, "dumped to: file", "could not get idle state")
        with self.assertRaisesRegex(AssertionError, "no fresh hierarchy.*rc=1.*stderr=.*idle state"):
            adb.ui(require_fresh=True)
        self.assertEqual([c.args[1] for c in run.call_args_list], ["uiautomator", "rm"] * 3)
        self.assertEqual(sleep.call_count, 2)

    @patch.object(adb.time, "sleep")
    @patch.object(adb, "adb")
    def test_unusable_dump_fails_closed(self, run, sleep):
        dump = CompletedProcess([], 0, "dumped to: file", "")
        run.side_effect = [
            dump, CompletedProcess([], 1, "<hierarchy/>", "read failed"), None,
            dump, CompletedProcess([], 0, "<hierarchy>", ""), None,
            dump, CompletedProcess([], 0, "<other/>", ""), None,
        ]
        with self.assertRaisesRegex(AssertionError, "cat rc=1.*read failed.*invalid XML.*unexpected root"):
            adb.ui(require_fresh=True)
        self.assertEqual(sleep.call_count, 2)

    @patch.object(smoke.time, "sleep")
    @patch.object(smoke, "_session_nodes")
    @patch.object(smoke, "_user_tap")
    def test_keyboard_session(self, tap, nodes, sleep):
        smoke.adb.ui.side_effect = [HOME, HOME, NAME, NAME, editor("a b"), editor("a  b")]
        smoke._keyboard_bounds.return_value = [0, 1400, 1080, 2300]
        smoke._start_session.side_effect = lambda *args: args[-1]()
        row = [dict(text="Device name", bounds=[40, 600, 800, 800])]
        field = dict(editor("a b").attrib, bounds=[30, 400, 900, 560])
        nodes.side_effect = [row, row, [field], [field], [field], [field], [dict(field, text="a  b")]]
        pill = dict(front=smoke.SETTINGS, description=" · Active · ", bottom=300)
        pause = dict(bottom=500)
        stop = dict(bottom=600)
        smoke._session_button.side_effect = [pill, pause, pause, dict(status="Paused"), stop]
        smoke.adb.http.return_value = (403, dict(error="paused"))
        smoke.adb.rules.return_value = [f"false type {smoke.SETTINGS}"]
        smoke.adb.hook.return_value = dict(mode="ask")
        smoke.test_session_keyboard_and_user_controls(("client", "id"), "token")
        self.assertEqual([c.args[0] for c in tap.call_args_list], [pill, pause, stop])
        self.assertEqual(sum(c.args[:2] == ("input", "swipe") for c in smoke.adb.shell.call_args_list), 2)
        self.assertEqual(nodes.call_count, 7)

    def test_space_requires_editor_change(self):
        smoke._keyboard_bounds.return_value = [0, 1400, 1080, 2300]
        for value in ("sdk", "s dk"):
            smoke.adb.ui.side_effect = [NAME, NAME, editor("sdk"), editor(value)]
            if value == "sdk":
                with self.assertRaisesRegex(AssertionError, "space probe failed"):
                    smoke._probe_space("token")
            else:
                self.assertEqual(smoke._probe_space("token")[2], ("540", "2200"))


if __name__ == "__main__":
    unittest.main()
