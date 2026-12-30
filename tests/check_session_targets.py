"""Device-free regression checks. Run with python tests/check_session_targets.py."""

import unittest
from unittest.mock import patch
from xml.etree import ElementTree as ET

import adb
import test_e2e as smoke


def hierarchy(*rows):
    root = ET.Element("hierarchy")
    for title, top, bottom in rows:
        row = ET.SubElement(root, "node", package=smoke.SETTINGS, clickable="true", enabled="true",
                            bounds=f"[0,{top}][1080,{bottom}]")
        ET.SubElement(row, "node", text=title)
    return root


# Run 52790194691, smoke.xml. Only the clickable preferences, with
# interactive labels split back into UIAutomator title children.
CONNECTED = hierarchy(("Pair new device", 598, 753), ("See all", 888, 1043),
                      ("Connection preferences", 1043, 1249))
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

    def test_space_requires_editor_change(self):
        smoke._keyboard_bounds.return_value = [0, 1400, 1080, 2300]
        for value in ("sdk", "s dk"):
            smoke.adb.ui.side_effect = [hierarchy(("Device name", 600, 800)), editor("sdk"), editor(value)]
            if value == "sdk":
                with self.assertRaisesRegex(AssertionError, "space probe failed"):
                    smoke._probe_space("token")
            else:
                self.assertEqual(smoke._probe_space("token")[2], ("540", "2200"))


if __name__ == "__main__":
    unittest.main()
