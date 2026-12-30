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


class SessionStatus(unittest.TestCase):
    stale = dict(found=True, clicked=False, description="Pause", status="Active · Settings · read screen")

    @patch.object(smoke, "time")
    @patch.object(adb, "hook")
    def test_waits_for_scroll_without_clicking(self, hook, clock):
        updated = dict(self.stale, status="Active · Settings · scroll")
        hook.side_effect = [self.stale, updated]
        clock.monotonic.side_effect = [0, 1]
        self.assertEqual(smoke._session_button("Pause", click=False, expected_status="· scroll"), updated)
        self.assertEqual(hook.call_args_list, [call("session_button", title="Pause", inspect="true")] * 2)

    @patch.object(smoke, "time")
    @patch.object(adb, "hook")
    def test_stale_status_times_out(self, hook, clock):
        hook.return_value = self.stale
        clock.monotonic.side_effect = [0, 1, 6]
        with self.assertRaisesRegex(AssertionError, "read screen"):
            smoke._session_button("Pause", click=False, expected_status="· scroll")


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

    @patch.object(smoke.time, "sleep")
    def test_missing_name_bounded_in_session(self, sleep):
        smoke.adb.http.return_value = (200, dict(ok=True, data=[dict(text="Storage")]))
        with self.assertRaisesRegex(AssertionError, "missing Device name.*Storage"):
            smoke.test_session_keyboard_and_user_controls(("client", "id"), "token")
        smoke._start_session.assert_called_once()
        smoke.adb.ui.assert_not_called()
        self.assertEqual(smoke.adb.http.call_count, 8)
        self.assertEqual(sum(c.args[:2] == ("input", "swipe") for c in smoke.adb.shell.call_args_list), 3)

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

    def keyboard_session(self, after, key=None, focus=".F......"):
        smoke.adb.ui.side_effect = AssertionError("unexpected hierarchy")
        ime = [0, 1515, 1080, 2400]
        smoke._keyboard_bounds.return_value = ime
        smoke.adb.current_screen_size.return_value = (1080, 2400)

        def shell(*args):
            if args == ("dumpsys", "input_method"):
                return ("mServedView=android.widget.EditText{c35c1a2 VFED.VCL. "
                        + focus + " 53,0-887,126 #1020003 android:id/edit aid=1073741826}")
            if args[-1] == "default_input_method":
                return "com.google.android.inputmethod.latin/.LatinIME"
            return "null"

        smoke.adb.shell.side_effect = shell

        def start(*args):
            args[-1]()
            smoke._wait_activity.assert_called_once_with(smoke.SETTINGS)
            smoke.adb.shell.assert_called_with("am", "start", "-W", "-f", "0x10008000", "-a",
                                               "android.settings.DEVICE_INFO_SETTINGS")
            smoke.adb.http.assert_not_called()

        smoke._start_session.side_effect = start
        missing = [dict(text="Android version")]
        moved = [dict(label="Device name / a b", bounds=[40, 710, 800, 910])]
        row = [dict(label="Device name / a b", bounds=[40, 600, 800, 800])]
        field = {"class": "android.widget.EditText", "text": "a b", "bounds": [30, 400, 900, 560]}
        ready = [field, key] if key else [field]
        dumps = [missing, missing, moved, row, row, [field], [field], ready, ready, [dict(field, text=after)]]
        smoke.adb.http.side_effect = [(200, dict(ok=True, data=d)) for d in dumps] + [(403, dict(error="paused"))]
        pill = dict(front=smoke.SETTINGS, description=" · Active · ", bottom=300)
        pause = dict(bottom=500)
        stop = dict(bottom=600)
        smoke._session_button.side_effect = [pill, pause, pause, dict(status="Paused"), stop]
        smoke.adb.rules.return_value = [f"false type {smoke.SETTINGS}"]
        smoke.adb.hook.side_effect = lambda name, **kwargs: (
            dict(windows=[dict(type=2, bounds=ime)]) if name == "input_windows" else dict(mode="ask"))
        smoke.test_session_keyboard_and_user_controls(("client", "id"), "token")
        return [pill, pause, stop]

    @patch.object(smoke.time, "sleep")
    @patch.object(smoke, "_user_tap")
    def test_keyboard_session_scroll_and_settle(self, tap, sleep):
        expected = self.keyboard_session("a  b")
        self.assertEqual([c.args[0] for c in tap.call_args_list], expected)
        self.assertEqual([c for c in smoke.adb.shell.call_args_list if c.args[0] == "input"], [
            call("input", "swipe", "540", "1800", "540", "800", "500"),
            call("input", "tap", "420", "700"),
            call("input", "tap", "465", "480"),
            call("input", "tap", "540", "2199"),
        ])
        smoke.adb.shell.assert_called_with("am", "start", "-W", "-f", "0x10008000", "-a",
                                           "android.settings.SETTINGS")

    @patch.object(smoke.time, "sleep")
    @patch.object(smoke, "_user_tap")
    def test_space_requires_editor_change(self, tap, sleep):
        with patch.object(smoke.time, "monotonic", side_effect=[0] * 11 + [10]):
            with self.assertRaisesRegex(AssertionError, "bottom-row space"):
                self.keyboard_session("a b")

        self.assertEqual(smoke.adb.shell.call_args_list.count(call("input", "tap", "540", "2199")), 1)

    @patch.object(smoke.time, "sleep")
    @patch.object(smoke, "_user_tap")
    def test_space_node_preferred(self, tap, sleep):
        self.keyboard_session("a  b", dict(desc="Space", bounds=[300, 2100, 700, 2200]))
        self.assertIn(call("input", "tap", "500", "2150"), smoke.adb.shell.call_args_list)

    @patch.object(smoke.time, "sleep")
    @patch.object(smoke, "_user_tap")
    def test_no_space_without_focus(self, tap, sleep):
        with patch.object(smoke.time, "monotonic", side_effect=[0] * 9 + [10]):
            with self.assertRaisesRegex(AssertionError, "unverified keyboard target.*focus': False"):
                self.keyboard_session("a b", focus="........")
        self.assertEqual(sum(c.args[:2] == ("input", "tap") for c in smoke.adb.shell.call_args_list), 2)

    @patch.object(smoke.time, "sleep")
    @patch.object(smoke, "_session_nodes")
    def test_space_target_checks(self, nodes, sleep):
        ime = [0, 1517, 1080, 2400]
        field = {"class": "android.widget.EditText", "text": "a b", "bounds": [123, 736, 957, 862]}
        view = ("mServedView=android.widget.EditText{c26f783 VFED.VCL. .F...... "
                "53,0-887,126 #1020003 android:id/edit aid=1073741827}")
        method = "com.google.android.inputmethod.latin/.LatinIME"
        smoke.adb.current_screen_size.return_value = (1080, 2400)
        control = dict(bottom=500)

        def sample(frames, views, windows, times):
            nodes.side_effect = frames
            smoke.adb.shell.side_effect = [method, *views]
            smoke.adb.hook.side_effect = [dict(windows=[dict(type=2, bounds=b) for b in boxes])
                                          for boxes in windows]
            with patch.object(smoke.time, "monotonic", side_effect=times):
                return smoke._space_target("client", ime, control, control)

        # A repeated served view must not change the stable focus identity.
        duplicate = view + "\n" + view
        other = view.replace("c26f783", "a5362c1")
        _, _, info = sample([[field]] * 2, [duplicate, view], [[ime]] * 2, [0, 1, 2])
        self.assertEqual(info["focused"], ["c26f783"])
        self.assertEqual(list(nodes.side_effect), [])

        with self.assertRaisesRegex(AssertionError, "snapshot_identical': False.*changed=.*focused"):
            sample([[field]] * 2, [view, other], [[ime]] * 2, [0, 1, 6])

        for check, fields, served, boxes in [
            ("ime_count", [field], view, []),
            ("ime_count", [field], view, [ime, ime]),
            ("ime_bounds", [field], view, [[0, 1516, 1080, 2400]]),
            ("focus", [field], view.replace("android:id/edit", "android:id/other"), [ime]),
            ("focus", [field], view + "\n" + other, [ime]),
            ("editor_count", [field, field], view, [ime]),
            ("editor_text", [dict(field, text=None)], view, [ime]),
            ("editor_above", [dict(field, bounds=[123, 736, 957, 1518])], view, [ime]),
            ("target", [field, dict(desc="Space", bounds=[0, 0, 10, 10])], view, [ime]),
        ]:
            with self.subTest(check=check, boxes=boxes):
                with self.assertRaisesRegex(AssertionError, f"'{check}': False"):
                    sample([fields] * 3, [served] * 3, [boxes] * 3, [0, 1, 2, 6])

        with self.assertRaisesRegex(AssertionError, "snapshot_identical': False.*changed=.*text"):
            sample([[field], [dict(field, text="b")], [field]], [view] * 3, [[ime]] * 3, [0, 1, 2, 6])

        # Lost focus resets stability. Redraw flags and clock labels do not.
        point, before, _ = sample(
            [[field], [field], [field, dict(text="12:59")], [field, dict(text="13:00")]],
            [view, view.replace(".F......", "........"), view, view.replace(".F......", ".F.P..ID")],
            [[ime]] * 4, [0, 1, 2, 3, 4])
        self.assertEqual((point, before), ((540, 2199), "a b"))
        self.assertEqual(list(nodes.side_effect), [])

    def test_unknown_space_geometry(self):
        ime = [0, 1515, 1080, 2400]
        method = "com.google.android.inputmethod.latin/.LatinIME"
        self.assertIsNone(smoke._space_point([], ime, None, method))
        self.assertIsNone(smoke._space_point([], ime, (1080, 2400), "other"))
        outside = dict(text="Space", bounds=[10, 100, 100, 200])
        self.assertIsNone(smoke._space_point([outside], ime, (1080, 2400), method))


if __name__ == "__main__":
    unittest.main()
