"""end-to-end coverage of the three surfaces against a real device/emulator.

verifies the requirements: view (dump/find with on-device filtering and query),
interact (tap/swipe/global/set-text), the token gate, and parity across the
intents, http, and mcp surfaces.
"""

import ipaddress
import json
import re
import time
from concurrent.futures import ThreadPoolExecutor

import adb
import pytest


# ---- http surface ----

def test_http_status(token):
    s, b = adb.http("POST", "/v1/status", token)
    assert s == 200 and b["ok"]
    assert b["data"]["service_enabled"] is True
    assert b["data"]["http"] is True
    assert b["data"]["bind"] == "127.0.0.1"  # listening on loopback by default
    assert b["data"]["bind_saved"] == "127.0.0.1"
    assert b["data"]["require_auth"] is True  # token always required
    assert b["data"]["require_approval"] is True  # fine-grained on by default


def test_http_healthz_unauthenticated(token):
    s, b = adb.http("GET", "/healthz", "")  # no token
    assert s == 200 and b == {"ok": True}  # liveness only: no name, no version


@pytest.mark.parametrize("path", ["/", "/cli/mimic", "/mimic", "/SKILL.md", "/skill"])
def test_no_unauthenticated_bootstrap(token, path):
    assert adb.http_text(path)[0] == 401  # no token: not even a "no such route"
    assert adb.http("GET", path, token)[0] == 404  # and gone, not just gated


def test_http_ignores_token_in_query(token):
    s, _ = adb.http_text(f"/v1/status?token={token}")  # valid token, wrong place
    assert s == 401


def test_bind_options_are_loopback_or_vpn_tunnel(token):
    # the spinner must not offer a lan address, all interfaces, or a carrier cgnat
    # address: 100.64.0.0/10 counts only on a vpn tunnel interface.
    adb.select_tab("surfaces")
    spinner = adb.find_scrolling("this device only")
    assert spinner is not None, "bind spinner not found"
    adb.tap_node(spinner)
    texts = [n.get("text") or "" for n in adb.ui().iter("node")]
    adb.shell("input", "keyevent", "KEYCODE_BACK")  # close the dropdown
    options = dict(m.groups() for t in texts if (m := re.match(r"(\d+\.\d+\.\d+\.\d+) \((.*)\)$", t)))
    assert "127.0.0.1" in options, texts
    cgnat = ipaddress.ip_network("100.64.0.0/10")
    for ip, label in options.items():
        if ip == "127.0.0.1":
            continue
        assert ipaddress.ip_address(ip) in cgnat, options
        assert re.fullmatch(r"(tun|tailscale)\d+, vpn", label), options


# ---- the listener follows the interfaces ----
# these need root to add interfaces, so they skip on a normal phone. status is read
# over intents, since `adb forward` only reaches a loopback listener.

LOOPBACK = "127.0.0.1"
VPN_IP = "100.100.77.7"
VPN_IF = "tun77"
OTHER_IF = "mimictest0"  # any name that is not a tunnel's


@pytest.fixture
def vpn(token):
    """a stand-in vpn tunnel, chosen in the ui, with the server listening on it."""
    if not adb.has_root():
        pytest.skip("needs root (e.g. a userdebug emulator) to add interfaces")
    if adb.root(adb.add_link_cmd(VPN_IF, VPN_IP)).returncode != 0:
        adb.root(adb.del_link_cmd(VPN_IF))
        pytest.skip("this device cannot add a dummy interface")
    try:
        adb.choose_bind(VPN_IP)
        adb.wait_listening(VPN_IP)
        _assert_reported(token, VPN_IP)
        yield
    finally:
        adb.root(adb.del_link_cmd(VPN_IF))
        adb.root(adb.del_link_cmd(OTHER_IF))
        adb.choose_bind("this device only")
        adb.wait_listening(LOOPBACK)


def _assert_reported(token, ip):
    """status and the ui give the address in use, not the saved one."""
    data = adb.broadcast("STATUS", token=token)["data"]
    assert data["bind"] == ip and data["bind_saved"] == VPN_IP, data
    adb.select_tab("surfaces")
    line = adb.find_scrolling("address:")
    assert line is not None and line.get("text") == f"address: http://{ip}:{adb.PORT}"
    for label in ("local http", "mcp server"):
        node = adb.find_scrolling(label)
        assert node is not None and f"http://{ip}:{adb.PORT}/" in node.get("text"), label


def test_listener_leaves_when_vpn_disappears(vpn, token):
    assert adb.root(adb.del_link_cmd(VPN_IF)).returncode == 0
    adb.wait_listening(LOOPBACK)
    _assert_reported(token, LOOPBACK)
    # the choice is kept, so the server returns with the vpn.
    assert adb.root(adb.add_link_cmd(VPN_IF, VPN_IP)).returncode == 0
    adb.wait_listening(VPN_IP)
    _assert_reported(token, VPN_IP)


def test_listener_leaves_when_address_is_reassigned(vpn, token):
    assert '"ok":true' in adb.root(adb.healthz_cmd(VPN_IP)).stdout  # it does answer
    # the vpn goes and another interface takes its address in one step, then a
    # request follows at once: no recheck has to have run for it to go unanswered.
    moved = adb.root(" && ".join([
        adb.del_link_cmd(VPN_IF),
        adb.add_link_cmd(OTHER_IF, VPN_IP),
        "echo moved",
        adb.healthz_cmd(VPN_IP),
    ]))
    assert moved.stdout.strip() == "moved", moved
    adb.wait_listening(LOOPBACK)
    _assert_reported(token, LOOPBACK)


def test_address_also_on_another_interface_is_refused(vpn, token):
    assert adb.root(adb.add_link_cmd(OTHER_IF, VPN_IP)).returncode == 0
    adb.wait_listening(LOOPBACK)  # the tunnel is still up, but not the only one
    _assert_reported(token, LOOPBACK)
    # still listed as the saved choice, but no longer as a vpn address.
    options = adb.open_bind_options()
    adb.shell("input", "keyevent", "KEYCODE_BACK")  # close the dropdown
    assert adb.node_with(options, f"({VPN_IF}, vpn)") is None


def test_open_connection_dies_with_its_listener(vpn, token):
    # half a request is in when the user switches to loopback. the vpn stays up, so
    # its address is still an allowed one: only the revocation can stop the rest.
    head = b"GET /healthz HTTP/1.1\r\n"
    control = adb.open_conn(VPN_IP, head)
    assert b'"ok":true' in adb.finish_conn(control, b"\r\n")  # normally answered
    held = adb.open_conn(VPN_IP, head)
    try:
        adb.choose_bind("this device only")
        adb.wait_listening(LOOPBACK)
        assert VPN_IP not in adb.connected()
        assert adb.finish_conn(held, b"\r\n") == b""
    finally:
        held.kill()


def test_request_awaiting_approval_dies_with_its_listener(vpn, approval_on, token):
    # paired over intents, since `adb forward` cannot reach the vpn listener.
    paired = adb.broadcast("PAIR", code=adb.start_pairing(), label="heldclient")
    ask_token, ask_id = paired["data"]["token"], paired["data"]["id"]
    held = adb.open_conn(VPN_IP, (
        f"POST /v1/packages HTTP/1.1\r\nx-mimic-token: {ask_token}\r\n\r\n").encode())
    try:
        time.sleep(2)
        assert VPN_IP in adb.connected(), "the request did not wait for approval"
        # the address stops being allowed but stays routable, so the close is seen.
        assert adb.root(adb.add_link_cmd(OTHER_IF, VPN_IP)).returncode == 0
        adb.wait_listening(LOOPBACK)
        # closed now, with no answer, and not when the 120s prompt times out.
        assert VPN_IP not in adb.connected()
        assert adb.finish_conn(held) == b""
        assert adb.rules(ask_id) == []
        adb.wait_prompt(shown=False)
    finally:
        held.kill()


def test_pairing_dies_with_its_listener(vpn, token):
    before = adb.broadcast("STATUS", token=token)["data"]["tokens"]
    code = adb.start_pairing()
    held = adb.open_conn(VPN_IP, f"POST /pair?code={code} HTTP/1.1\r\n".encode())
    try:
        adb.choose_bind("this device only")
        adb.wait_listening(LOOPBACK)
        assert adb.finish_conn(held, b"\r\n") == b""
    finally:
        held.kill()
    after = adb.broadcast("STATUS", token=token)["data"]
    assert after["tokens"] == before and after["pairing"] is True, after
    assert adb.http_pair(code)[0] == 200  # the code was not used up


# ---- malformed input is refused and does not crash the app ----

@pytest.fixture
def same_process(token):
    """the app must be the same process, still answering, after the test."""
    before = adb.app_pid()
    assert before
    yield
    time.sleep(0.5)
    assert adb.http("GET", "/healthz", "")[0] == 200
    assert adb.app_pid() == before, "the app crashed and was restarted"


# the last one overflows the stack of a recursive parser.
NOT_JSON_OBJECTS = [b"{", b"nope", b"[]", b'{"x": }', b'{"x":' + b"[" * 200_000]


@pytest.mark.parametrize("body", NOT_JSON_OBJECTS, ids=["cut", "word", "array", "no-value", "deep"])
def test_malformed_json(same_process, token, body):
    s, b = adb.http_body("/v1/status", token, body)
    assert s == 400 and b["ok"] is False and "json" in b["error"], b
    assert adb.http_body("/v1/status", "WRONGTOKEN", body)[0] == 401  # auth comes first
    assert adb.http_body("/pair", "", body)[0] == 401  # no code in it
    s, b = adb.http_body("/mcp", token, body)
    assert s == 200 and b["error"]["code"] == -32700, b  # the json-rpc parse error


@pytest.mark.parametrize("number", [b"NaN", b"Infinity", b"-Infinity", b"1e999"])
def test_non_finite_number_is_malformed(same_process, token, number):
    # nested in an array too: org.json only checks some of the places by itself.
    for body in (b'{"x":%s}' % number, b'{"x":[{"y":[%s]}]}' % number):
        s, b = adb.http_body("/v1/status", token, body)
        assert s == 400 and b["ok"] is False and "json" in b["error"], b
    for rid in (number, b"[%s]" % number):
        s, b = adb.http_body("/mcp", token, b'{"jsonrpc":"2.0","id":%s,"method":"ping"}' % rid)
        assert s == 200 and b["error"]["code"] == -32700, b


def test_unexpected_error_is_a_500(same_process, token):
    # no request is known to cause one, so a pref of the wrong type does: reading it
    # throws, outside anything that handles bad arguments.
    call = {"name": "mimic_packages", "arguments": {}}
    try:
        adb.hook("break_approval", value="true")
        for s, b in (adb.http("POST", "/v1/packages", token, {}), adb.mcp(token, "tools/call", call)):
            assert s == 500 and b == {"ok": False, "error": "internal error"}, b
    finally:
        adb.hook("break_approval", value="false")
    s, b = adb.http("POST", "/v1/packages", token, {})
    assert s == 200 and b["ok"], b


@pytest.mark.parametrize("length", ["2000000000", "99999999999", "-1", "x"])
def test_bad_content_length(same_process, length):
    # /pair takes no token, so this is open to anyone who can connect.
    resp = adb.http_bytes(f"POST /pair HTTP/1.1\r\nContent-Length: {length}\r\n\r\n".encode())
    assert resp.startswith(b"HTTP/1.1 400 "), resp


def test_overlong_gesture_is_an_error(same_process, token):
    s, b = adb.http("POST", "/v1/tap", token, {"x": 10, "y": 10, "duration": 10_000_000})
    assert s == 200 and b["ok"] is False, b


def test_http_rejects_bad_token(token):
    s, b = adb.http("POST", "/v1/status", "WRONGTOKEN")
    assert s == 401 and b["ok"] is False


def test_http_dump_compact_is_terse(token):
    s, b = adb.http("POST", "/v1/dump", token, {"filter": "interactive", "format": "compact"})
    assert s == 200 and b["ok"]
    assert isinstance(b["data"], str)
    for line in b["data"].splitlines():
        # the documented default columns: cx,cy<TAB>class<TAB>label<TAB>id.
        assert len(line.split("\t")) == 4, line
        assert "," in line.split("\t", 1)[0]


# ---- the element table an agent acts on ----
# an agent surveys a screen with `dump --filter interactive --format compact` and
# taps a row by its label. these cover what that table has to carry to be usable.

# the actions a node must support to be worth offering as a target.
ACTIONABLE = {"click", "long", "edit", "scroll", "check"}


def _settings_main():
    """the settings main screen: clickable rows whose labels live in children."""
    adb.shell("am", "start", "-a", "android.settings.SETTINGS")
    time.sleep(2.5)
    if "settings" not in adb.top_activity().lower():
        pytest.skip("settings main screen unavailable")


def _compact(token, **params):
    s, b = adb.http("POST", "/v1/dump", token, dict(params, format="compact"))
    assert s == 200 and b["ok"], b
    return [line.split("\t") for line in b["data"].splitlines() if line]


def _label(cols):
    return cols[2] if len(cols) > 2 else ""


def test_http_interactive_rows_carry_their_label(token):
    # a settings row is a clickable LinearLayout holding its name in child
    # TextViews -- the dominant android pattern. unless the row inherits that
    # text, an agent sees 25 indistinguishable containers and the only named node
    # on the screen is the scroll container, so it taps that instead.
    _settings_main()
    titles = [_label(c) for c in _compact(token, filter="text")]
    titles = [t for t in titles if len(t) >= 4]
    rows = _compact(token, filter="interactive")
    adb.http("POST", "/v1/global", token, {"nav": "home"})
    assert rows, "no interactive rows on the settings main screen"
    named = [c for c in rows if _label(c)]
    assert len(named) * 2 >= len(rows), \
        f"{len(rows) - len(named)} of {len(rows)} interactive rows are unlabelled: {rows}"
    carried = [t for t in titles if any(t in _label(c) for c in rows)]
    assert len(carried) >= 3, f"row text never reached its clickable row: {titles} vs {rows}"


def test_http_interactive_is_actionable_only(token):
    # a focusable-only container is not somewhere to tap: every node offered as
    # interactive must support an action mimic can actually perform. mimic's own
    # ui is the subject because it reliably holds focusable-only nodes (a
    # ScrollView whose content fits, and a focusable TextView) -- the settings
    # main screen happens to have none, so it cannot fail this check.
    adb.shell("am", "start", "-n", adb.ACTIVITY)
    time.sleep(1.5)
    s, b = adb.http("POST", "/v1/dump", token,
                    {"filter": "all", "format": "flat", "fields": "class,actions"})
    assert s == 200 and b["ok"] and b["data"], b
    focus_only = [n for n in b["data"]
                  if n.get("actions") and not set(n["actions"]) & ACTIONABLE]
    assert focus_only, "no focusable-only node on screen; the check cannot fail here"
    s, b = adb.http("POST", "/v1/dump", token,
                    {"filter": "interactive", "format": "flat", "fields": "class,actions"})
    assert s == 200 and b["ok"] and b["data"], b
    for node in b["data"]:
        assert set(node.get("actions") or []) & ACTIONABLE, node


def test_http_compact_honours_fields(token):
    # compact is the format SKILL.md recommends to agents, so it must be able to
    # carry the field that tells a button from a scroll container.
    cols = _compact(token, filter="interactive", fields="center,label,actions")
    assert cols
    for c in cols:
        assert len(c) == 3, c
        assert "," in c[0]
        assert c[2], c  # the actions column names at least one action


def test_http_filters_combine(token):
    # the tree holds rows below the fold, whose centres are off-screen and never
    # meaningful to tap. combining filters is how an agent asks for only the rows
    # it can reach, without a second dump to join against.
    _settings_main()
    every = _compact(token, filter="interactive")
    shown = _compact(token, filter="interactive,visible")
    adb.http("POST", "/v1/global", token, {"nav": "home"})
    assert shown and len(shown) <= len(every), (len(shown), len(every))
    for c in shown:
        cx, cy = (int(v) for v in c[0].split(","))
        assert cx >= 0 and cy >= 0, c


def test_http_find_flat(token):
    adb.shell("am", "start", "-n", adb.ACTIVITY)  # our own ui is in front
    time.sleep(1.0)  # the window must actually be up, or find has nothing to read
    s, b = adb.http("POST", "/v1/find", token, {"query": "surface", "by": "text"})
    assert s == 200 and b["ok"] and isinstance(b["data"], list), b


def test_http_fields_selection(token):
    s, b = adb.http("POST", "/v1/dump", token, {"format": "flat", "fields": "center"})
    assert s == 200 and b["ok"]
    for node in b["data"]:
        assert set(node.keys()) <= {"center"}


def test_http_tap_and_global(token):
    s, b = adb.http("POST", "/v1/tap", token, {"x": 10, "y": 10})
    assert s == 200 and b["ok"] and b["data"]["performed"] is True
    s, b = adb.http("POST", "/v1/global", token, {"nav": "home"})
    assert s == 200 and b["ok"] and b["data"]["performed"] is True


def test_http_screenshot_returns_png(token):
    s, ct, data = adb.http_raw("/v1/screenshot", token, {"format": "png", "scale": "0.5"})
    assert s == 200, ct
    assert ct.startswith("image/png")
    assert data[:8] == b"\x89PNG\r\n\x1a\n"  # png magic bytes
    assert len(data) > 1000


def _launchable_third_party():
    listed = adb.shell("pm", "list", "packages", "-3").split()
    for entry in listed:
        pkg = entry.replace("package:", "").strip()
        if not pkg:
            continue
        resolved = adb.shell(
            "cmd", "package", "resolve-activity", "--brief",
            "-a", "android.intent.action.MAIN",
            "-c", "android.intent.category.LAUNCHER", pkg,
        )
        if "/" in resolved and "No activity" not in resolved:
            return pkg
    return None


def test_http_launch_third_party_app(token):
    # the visibility fix (<queries>) lets `launch` resolve non-system apps.
    pkg = _launchable_third_party()
    if not pkg:
        pytest.skip("no launchable third-party app installed")
    adb.shell("am", "start", "-n", adb.ACTIVITY)  # foreground first (bal grace)
    time.sleep(1.0)
    s, b = adb.http("POST", "/v1/launch", token, {"package": pkg})
    assert s == 200 and b["ok"] and b["data"]["launched"] is True, b
    time.sleep(1.5)
    assert pkg in adb.top_activity()
    adb.http("POST", "/v1/global", token, {"nav": "home"})


def test_http_launch_app(token):
    adb.shell("am", "start", "-n", adb.ACTIVITY)  # foreground first (bal grace)
    time.sleep(1.0)
    s, b = adb.http("POST", "/v1/launch", token, {"package": "com.android.settings"})
    assert s == 200 and b["ok"] and b["data"]["launched"] is True
    time.sleep(1.5)
    top = adb.top_activity()
    adb.http("POST", "/v1/global", token, {"nav": "home"})  # cleanup
    assert "com.android.settings" in top


def test_http_packages_lists_launchable(token):
    s, b = adb.http("POST", "/v1/packages", token)
    assert s == 200 and b["ok"] and isinstance(b["data"], list) and b["data"]
    assert {"package", "label", "component"} <= set(b["data"][0].keys())
    assert "com.android.settings" in [e["package"] for e in b["data"]]


def test_http_packages_query_filter(token):
    s, b = adb.http("POST", "/v1/packages", token, {"query": "settings"})
    assert s == 200 and b["ok"]
    assert all("settings" in (e["package"] + e["label"]).lower() for e in b["data"])


def test_http_packages_fuzzy(token):
    # a typo still finds the app via edit-distance matching.
    s, b = adb.http("POST", "/v1/packages", token, {"query": "settngs", "fuzzy": True})
    assert s == 200 and b["ok"]
    assert any("settings" in e["label"].lower() for e in b["data"]), b["data"]


def test_cli_packages(token):
    # exercises the real cli/mimic script (regression: it once sent query=PACKAGES).
    rc, out = adb.cli(["packages"], token)
    assert rc == 0, out
    data = json.loads(out)["data"]
    assert isinstance(data, list) and len(data) > 5
    rc, out = adb.cli(["packages", "settings"], token)
    data = json.loads(out)["data"]
    assert data and all("settings" in (e["package"] + e["label"]).lower() for e in data)
    rc, out = adb.cli(["packages", "settngs", "--fuzzy"], token)
    data = json.loads(out)["data"]
    assert any("settings" in e["label"].lower() for e in data), out


def test_set_text_into_focused_field(token):
    # set-text with no target should land in whatever field has input focus.
    adb.shell("am", "start", "-a", "android.intent.action.INSERT", "-t", "vnd.android.cursor.dir/contact")
    time.sleep(2.0)
    s, b = adb.http("POST", "/v1/find", token, {"query": "EditText", "by": "class"})
    fields = b.get("data") or []
    if not (s == 200 and b["ok"] and fields):
        pytest.skip("no editable field available to focus")
    cx, cy = fields[0]["center"]
    adb.http("POST", "/v1/click", token, {"x": cx, "y": cy})  # focus it
    time.sleep(0.5)
    s, b = adb.http("POST", "/v1/set_text", token, {"text": "mimicfocus"})  # no target
    assert s == 200 and b["ok"] and b["data"]["performed"] is True, b
    time.sleep(0.5)
    s, b = adb.http("POST", "/v1/find", token, {"query": "mimicfocus", "by": "text"})
    assert s == 200 and b["ok"] and len(b["data"]) >= 1, b
    adb.shell("input", "keyevent", "KEYCODE_BACK")
    adb.shell("input", "keyevent", "KEYCODE_BACK")


# ---- wait + launch --wait ----

def test_http_wait_found(token):
    adb.shell("am", "start", "-n", adb.ACTIVITY)  # our ui shows the bottom tabs
    time.sleep(1.0)
    s, b = adb.http("POST", "/v1/wait", token, {"query": "general", "by": "text", "timeout": 5}, timeout=10)
    assert s == 200 and b["ok"] and isinstance(b["data"], list) and len(b["data"]) >= 1, b


def test_http_wait_timeout(token):
    adb.shell("am", "start", "-n", adb.ACTIVITY)
    time.sleep(1.0)
    t0 = time.monotonic()
    s, b = adb.http("POST", "/v1/wait", token, {"query": "zzznope999", "by": "text", "timeout": 2}, timeout=10)
    assert s == 200 and b["ok"] is False and "wait" in (b.get("error") or "").lower(), b
    assert time.monotonic() - t0 >= 1.5  # it actually polled for the timeout


def test_http_launch_wait_foreground(token):
    adb.shell("am", "start", "-n", adb.ACTIVITY)  # foreground first (bal grace)
    time.sleep(1.0)
    s, b = adb.http("POST", "/v1/launch", token,
                    {"package": "com.android.settings", "wait": True, "timeout": 10}, timeout=15)
    assert s == 200 and b["ok"] and b["data"]["launched"] is True and b["data"]["foreground"] is True, b
    adb.http("POST", "/v1/global", token, {"nav": "home"})


def test_cli_wait(token):
    adb.shell("am", "start", "-n", adb.ACTIVITY)
    time.sleep(1.0)
    rc, out = adb.cli(["wait", "general", "--by", "text", "--timeout", "5"], token)
    assert rc == 0, out
    data = json.loads(out)["data"]
    assert isinstance(data, list) and len(data) >= 1


# ---- scroll (until found) ----

def _scroll_to_top(token):
    # a never-matching scroll-up runs to the top and stops (end of content), a
    # deterministic anchor regardless of where the list was left.
    adb.http("POST", "/v1/scroll", token,
             {"direction": "up", "query": "zz_nomatch_top", "steps": 30, "timeout": 20}, timeout=45)
    time.sleep(0.4)


def _visible_names(token):
    # on-screen app names (drop size subtitles and the sticky "All apps" header).
    s, b = adb.http("POST", "/v1/dump", token, {"format": "flat", "fields": "text", "filter": "visible"})
    if not (s == 200 and b["ok"]):
        return []
    return [e["text"] for e in b["data"]
            if e.get("text") and len(e["text"]) >= 4 and any(c.isalpha() for c in e["text"])
            and "All apps" not in e["text"]]


def test_http_scroll_once_performs(token):
    # a directional scroll with no query just performs a single swipe.
    adb.shell("am", "start", "-n", adb.ACTIVITY)
    time.sleep(1.0)
    s, b = adb.http("POST", "/v1/scroll", token, {"direction": "down"})
    assert s == 200 and b["ok"] and b["data"]["performed"] is True, b


def test_http_scroll_until_found_visible(token):
    # a target already on screen is returned immediately (zero scrolls needed).
    adb.shell("am", "start", "-n", adb.ACTIVITY)
    time.sleep(1.0)
    s, b = adb.http("POST", "/v1/scroll", token,
                    {"direction": "down", "query": "general", "by": "text", "timeout": 5}, timeout=10)
    assert s == 200 and b["ok"] and isinstance(b["data"], list) and len(b["data"]) >= 1, b


def test_http_scroll_until_not_found(token):
    adb.shell("am", "start", "-n", adb.ACTIVITY)
    time.sleep(1.0)
    s, b = adb.http("POST", "/v1/scroll", token,
                    {"direction": "down", "query": "zzznope999", "by": "text", "timeout": 3, "steps": 3}, timeout=15)
    assert s == 200 and b["ok"] is False and "not found" in (b.get("error") or "").lower(), b


def test_http_scroll_traverses_recycler(token):
    # the real traversal: a recycling list (all-apps) holds only on-screen rows in
    # the tree, so an off-screen app cannot match until scrolled into view. search
    # for "Settings" -- present on every device and sorted near the end -- so on a
    # populated list this scrolls through many screens, and on a short one it is
    # simply found. either way the returned match must be on-screen.
    adb.shell("am", "start", "-a", "android.settings.MANAGE_APPLICATIONS_SETTINGS")
    time.sleep(2.5)
    if "settings" not in adb.top_activity().lower():
        pytest.skip("all-apps settings screen unavailable")
    _scroll_to_top(token)
    s, b = adb.http("POST", "/v1/scroll", token,
                    {"direction": "down", "query": "Settings", "by": "text", "match": "exact",
                     "timeout": 30, "steps": 30}, timeout=60)
    adb.http("POST", "/v1/global", token, {"nav": "home"})  # cleanup
    assert s == 200 and b["ok"] and isinstance(b["data"], list) and b["data"], b
    # the returned match is on-screen (filter=visible), so its text equals "Settings".
    assert any(e.get("text") == "Settings" for e in b["data"]), b["data"]


def test_http_scroll_skip_visible(token):
    # default scroll-into-view returns a match already on screen without moving;
    # skip_visible ignores it and scrolls past to look further in the direction.
    adb.shell("am", "start", "-a", "android.settings.MANAGE_APPLICATIONS_SETTINGS")
    time.sleep(2.5)
    if "settings" not in adb.top_activity().lower():
        pytest.skip("all-apps settings screen unavailable")
    _scroll_to_top(token)
    names = _visible_names(token)
    if not names:
        pytest.skip("no on-screen app label to target")
    target = names[0]
    # default: returns the visible match and leaves it on screen (no scrolling).
    s, b = adb.http("POST", "/v1/scroll", token,
                    {"direction": "down", "query": target, "by": "text", "match": "exact", "timeout": 10}, timeout=30)
    assert s == 200 and b["ok"] and any(e.get("text") == target for e in b["data"]), b
    assert target in _visible_names(token), "scroll-into-view should not have moved off the visible match"
    # skip_visible: ignores the on-screen match and scrolls past it.
    _scroll_to_top(token)
    adb.http("POST", "/v1/scroll", token,
             {"direction": "down", "query": target, "by": "text", "match": "exact",
              "skip_visible": True, "timeout": 12, "steps": 12}, timeout=40)
    moved_off = target not in _visible_names(token)
    adb.http("POST", "/v1/global", token, {"nav": "home"})  # cleanup
    assert moved_off, "skip_visible should have scrolled past the visible match"


def test_cli_scroll(token):
    adb.shell("am", "start", "-n", adb.ACTIVITY)
    time.sleep(1.0)
    rc, out = adb.cli(["scroll", "down"], token)
    assert rc == 0, out
    assert json.loads(out)["data"]["performed"] is True


def test_mcp_scroll(token):
    adb.shell("am", "start", "-n", adb.ACTIVITY)
    time.sleep(1.0)
    r = _mcp_call(token, "mimic_scroll", {"direction": "down", "query": "general", "by": "text", "timeout": 5})
    assert r["isError"] is False and isinstance(r["content"][0]["text"], str)


# ---- pairing and per-client tokens ----

def _wrong_code(code):
    return ("2" if code[0] != "2" else "1") + code[1:]


def test_pair_over_http_mints_token(token):
    # the fix: a client with no token pairs over http (proot/termux can't return
    # an `am` broadcast result). the minted token then authenticates.
    code = adb.start_pairing()
    s, b = adb.http_pair(code, "pairclient")
    assert s == 200 and b["ok"], b
    minted, cid = b["data"]["token"], b["data"]["id"]
    assert minted and cid
    s, b = adb.http("POST", "/v1/status", minted)
    assert s == 200 and b["ok"]


def test_pair_code_is_one_time(token):
    code = adb.start_pairing()
    s, _ = adb.http_pair(code)
    assert s == 200
    s, b = adb.http_pair(code)  # window closed on first redeem
    assert s == 401 and b["ok"] is False


def test_pair_rejects_bad_code(token):
    code = adb.start_pairing()
    s, b = adb.http_pair(_wrong_code(code))
    assert s == 401 and b["ok"] is False
    s, b = adb.http_pair(code)  # real code still valid after a bad attempt
    assert s == 200 and b["ok"]


def test_pair_appears_in_list_without_reopen(token):
    # pairing happens over http and never touches the ui; a foreground app must
    # still show the new client live, without an exit/reopen to force onResume.
    code = adb.start_pairing()  # leaves the app in the foreground
    s, b = adb.http_pair(code, "liveclient")
    assert s == 200, b
    cid = b["data"]["id"]
    time.sleep(0.8)  # let the token-store change post back to the ui thread
    assert adb.node_with(adb.ui(), f"revoke {cid}") is not None, \
        "paired client did not appear in the list without reopening the app"


def test_gui_revoke_invalidates_one_token(token):
    c1 = adb.start_pairing()
    s, b = adb.http_pair(c1, "clientone")
    assert s == 200, b
    t1, id1 = b["data"]["token"], b["data"]["id"]
    c2 = adb.start_pairing()
    s, b = adb.http_pair(c2, "clienttwo")
    assert s == 200, b
    t2 = b["data"]["token"]
    assert adb.http("POST", "/v1/status", t1)[0] == 200
    assert adb.http("POST", "/v1/status", t2)[0] == 200
    adb.revoke_in_ui(id1)
    assert adb.http("POST", "/v1/status", t1)[0] == 401  # revoked
    assert adb.http("POST", "/v1/status", t2)[0] == 200  # untouched


# ---- mcp surface ----

def test_mcp_initialize(token):
    s, b = adb.mcp(token, "initialize", {"protocolVersion": "2025-06-18", "capabilities": {}})
    assert "result" in b
    assert b["result"]["serverInfo"]["name"] == "mimic"


def test_mcp_tools_list(token):
    s, b = adb.mcp(token, "tools/list")
    names = [t["name"] for t in b["result"]["tools"]]
    assert {"mimic_dump", "mimic_find", "mimic_wait", "mimic_tap", "mimic_status",
            "mimic_screenshot", "mimic_packages"} <= set(names)


def test_mcp_filter_schema_allows_combination(token):
    # the schema is what an mcp client shows the model, so it must not say a
    # combined filter is illegal.
    s, b = adb.mcp(token, "tools/list")
    tools = {t["name"]: t for t in b["result"]["tools"]}
    f = tools["mimic_dump"]["inputSchema"]["properties"]["filter"]
    assert "enum" not in f, f
    assert "," in f["description"], f


def test_mcp_screenshot_image_block(token):
    import base64
    time.sleep(1.2)  # screenshot is rate-limited to ~1/sec
    s, b = adb.mcp(token, "tools/call", {"name": "mimic_screenshot", "arguments": {"scale": "0.5"}})
    block = b["result"]["content"][0]
    assert block["type"] == "image" and block["mimeType"] == "image/png"
    assert base64.b64decode(block["data"])[:8] == b"\x89PNG\r\n\x1a\n"


def test_mcp_tools_call_status(token):
    s, b = adb.mcp(token, "tools/call", {"name": "mimic_status", "arguments": {}})
    assert b["result"]["isError"] is False
    assert "service_enabled" in b["result"]["content"][0]["text"]


def test_mcp_rejects_bad_token(token):
    s, b = adb.http("POST", "/mcp", "WRONGTOKEN", {"jsonrpc": "2.0", "id": 1, "method": "tools/list"})
    assert s == 401


def _mcp_call(token, name, args=None):
    s, b = adb.mcp(token, "tools/call", {"name": name, "arguments": args or {}})
    return b["result"]


def test_mcp_launch_success_reads_as_success(token):
    # the reported bug: a successful launch must not read as a failure. isError is
    # false and the text is a plain affirmative, not raw {"launched":true}.
    adb.shell("am", "start", "-n", adb.ACTIVITY)  # foreground first (bal grace)
    time.sleep(1.0)
    r = _mcp_call(token, "mimic_launch", {"package": "com.android.settings"})
    assert r["isError"] is False, r
    text = r["content"][0]["text"].lower()
    assert "launch" in text and "no launch" not in text and "fail" not in text, text
    time.sleep(1.5)
    top = adb.top_activity()
    _mcp_call(token, "mimic_global", {"nav": "home"})
    assert "com.android.settings" in top


def test_mcp_launch_failure_is_error(token):
    r = _mcp_call(token, "mimic_launch", {"package": "com.example.nope"})
    assert r["isError"] is True
    assert "no launch intent" in r["content"][0]["text"]


def test_mcp_tap_and_global(token):
    r = _mcp_call(token, "mimic_tap", {"x": 10, "y": 10})
    assert r["isError"] is False and "perform" in r["content"][0]["text"].lower()
    r = _mcp_call(token, "mimic_global", {"nav": "home"})
    assert r["isError"] is False


def test_mcp_dump_and_find(token):
    r = _mcp_call(token, "mimic_dump", {"filter": "interactive", "format": "compact"})
    assert r["isError"] is False and isinstance(r["content"][0]["text"], str)
    r = _mcp_call(token, "mimic_find", {"query": "the", "by": "text"})
    assert r["isError"] is False


def test_mcp_packages(token):
    r = _mcp_call(token, "mimic_packages", {"query": "settings"})
    assert r["isError"] is False
    assert "com.android.settings" in r["content"][0]["text"]


def test_mcp_wait(token):
    adb.shell("am", "start", "-n", adb.ACTIVITY)
    time.sleep(1.0)
    r = _mcp_call(token, "mimic_wait", {"query": "general", "by": "text", "timeout": 5})
    assert r["isError"] is False and isinstance(r["content"][0]["text"], str)


def test_mcp_unknown_tool_is_error(token):
    r = _mcp_call(token, "mimic_nope", {})
    assert r["isError"] is True and "unknown tool" in r["content"][0]["text"]


# ---- intents surface (over adb shell am, shell uid returns results) ----

def test_intents_status(token):
    resp = adb.broadcast("STATUS", token=token)
    assert resp and resp["ok"] and resp["data"]["service_enabled"] is True


def test_intents_status_requires_token(token):
    resp = adb.broadcast("STATUS")  # no token extra
    assert resp is not None and resp["ok"] is False
    assert "unauthorized" in resp["error"] and "data" not in resp


def test_intents_unauthorized(token):
    resp = adb.broadcast("DUMP")  # no token extra
    assert resp is not None and resp["ok"] is False
    assert "unauthorized" in resp["error"]


def test_intents_dump(token):
    resp = adb.broadcast("DUMP", token=token, format="tree")
    assert resp["ok"] and isinstance(resp["data"], dict)


# ---- authorization (per-token approval, on by default) ----
# the session token is set to allow-all, so most tests raise no prompt. the ones that
# do answer it through uiautomator, which sees it only as an application overlay
# (install() grants that); the accessibility overlay it falls back to, and denying
# and revoking grants, are verified by hand.

def test_approval_allow_all_mode_bypasses(approval_on, token):
    # the session token is set to allow-all at setup, so even with approval on a
    # gated command runs without an on-device prompt.
    s, b = adb.http("POST", "/v1/packages", token, {})
    assert s == 200 and b["ok"] and isinstance(b["data"], list)


def test_token_alone_needs_approval(approval_on, token):
    # a freshly paired token (mode ask) is valid but runs nothing until the user
    # answers on the device. intents gives up after ~8s, so this needs no tap.
    s, b = adb.http_pair(adb.start_pairing(), "askclient")
    assert s == 200, b
    resp = adb.broadcast("PACKAGES", token=b["data"]["token"])
    assert resp is not None and resp["ok"] is False, resp
    assert "permission_required" in resp["error"], resp


def test_auth_cannot_be_disabled(token):
    adb.select_tab("general")
    assert adb.find_scrolling("require authentication") is None  # no such switch
    s, b = adb.http("POST", "/v1/packages", "")  # no token
    assert s == 401 and b["ok"] is False


# ---- a revoked request changes nothing ----
# a request can be revoked at any moment (its listener retired, its surface switched
# off, its client revoked), and what matters is the state afterwards, not that the
# connection closed. the debug build's TestHooks put the revocation exactly between a
# check and the action after it. do not send an intent while the lock is held: its
# receiver needs the lock on the main thread, which is also what releases it.

CODE_ATTEMPTS = 5  # Defaults.CODE_ATTEMPTS


def _status(token):
    s, b = adb.http("POST", "/v1/status", token)
    assert s == 200, b
    return b["data"]


def _ask_client(label):
    """pair a client that needs approval for everything; returns (token, id)."""
    s, b = adb.http_pair(adb.start_pairing(), label)
    assert s == 200, b
    return b["data"]["token"], b["data"]["id"]


def _assert_code_untouched(token, code, tokens_before):
    now = _status(token)
    assert now["tokens"] == tokens_before and now["pairing"] is True, now
    # the good code comes on the last attempt, so it fails if any was used before.
    for _ in range(CODE_ATTEMPTS - 1):
        assert adb.http_pair(_wrong_code(code))[0] == 401
    assert adb.http_pair(code)[0] == 200
    assert _status(token)["tokens"] == tokens_before + 1


@pytest.mark.parametrize("revoke", ["listener", "surface"])
def test_pairing_revoked_after_its_first_check(token, revoke):
    before = _status(token)["tokens"]
    code = adb.start_pairing()
    for attempt in (_wrong_code(code), code):
        assert adb.hook("late_pair", revoke=revoke, code=attempt) == {"revoked": True, "minted": False}
    _assert_code_untouched(token, code, before)


def test_pairing_not_revoked_mints(token):
    # the control for the test above: the same path does mint when nothing revokes it.
    before = _status(token)["tokens"]
    code = adb.start_pairing()
    assert adb.hook("late_pair", revoke="none", code=code) == {"revoked": False, "minted": True}
    assert _status(token)["tokens"] == before + 1


def test_pairing_request_does_not_survive_surface_restart(token):
    # over the wire: accepted before every surface it could serve went off and on.
    before = _status(token)["tokens"]
    code = adb.start_pairing()
    request = adb.post_bytes("/pair", "", {"code": code})
    try:
        adb.set_surface("mcp", False)
        time.sleep(1)
        conn = adb.connect(request[:10])
        time.sleep(1)  # let the server accept it
        adb.hook("hold")
        conn.sendall(request[10:])
        time.sleep(1)  # let the request reach the lock
        adb.hook("release", surface="http")
        assert adb.drain(conn) == b""
    finally:
        adb.set_surface("mcp", True)
    adb.wait_http()
    _assert_code_untouched(token, code, before)


@pytest.mark.parametrize("revoke", ["surface", "client", "none"])
def test_remembered_answer_needs_a_live_request(approval_on, token, revoke):
    # the user allows and remembers, but before the answer is acted on, http goes off
    # and on, or the client is revoked. "none" is the control: the same without
    # either, so it shows the answer counts.
    ask_token, ask_id = _ask_client("raceclient")
    adb.launch()  # our own ui in front, not settings
    conn = adb.connect(adb.post_bytes("/v1/launch", ask_token, {"package": "com.android.settings"}))
    allow = adb.wait_prompt()
    adb.hook("hold")
    adb.tap_node(allow)  # "remember for this app" is preselected
    time.sleep(1)  # let the answer reach the lock
    adb.hook("release", **{"surface": {"surface": "http"}, "client": {"client": ask_id}, "none": {}}[revoke])
    answer = adb.drain(conn)
    time.sleep(1.5)
    top = adb.top_activity()
    adb.http("POST", "/v1/global", token, {"nav": "home"})  # cleanup
    if revoke == "none":
        assert b'"launched":true' in answer, answer
        assert adb.rules(ask_id) == ["true launch com.android.settings"]
        assert "com.android.settings" in top
    else:
        assert answer == b""
        assert adb.rules(ask_id) == []
        assert "com.android.settings" not in top
    # only revoking the client ends its token.
    assert adb.http("POST", "/v1/status", ask_token)[0] == (401 if revoke == "client" else 200)


def test_revoking_a_client_revokes_its_pending_approval(approval_on, token):
    ask_token, ask_id = _ask_client("goneclient")
    conn = adb.connect(adb.post_bytes("/v1/packages", ask_token, {}))
    adb.wait_prompt()
    assert adb.hook("revoke", id=ask_id) == {"found": True}
    adb.wait_prompt(shown=False, timeout=5)  # well before it would time out
    assert adb.drain(conn) == b""
    assert adb.rules(ask_id) == []
    assert adb.http("POST", "/v1/status", ask_token)[0] == 401
    assert adb.http("POST", "/v1/packages", token, {})[1]["ok"]  # others keep working


@pytest.mark.parametrize("revoked", [True, False], ids=["revoked", "control"])
def test_command_needs_a_live_client(approval_on, token, revoked):
    # no prompt here: the client may do anything, and is revoked after its token was
    # matched and before its command is admitted.
    client_token, client_id = _ask_client("lateclient")
    adb.http("POST", "/v1/global", token, {"nav": "home"})
    adb.launch()  # our own ui in front, not settings
    ran = adb.hook("late_run", id=client_id, revoke="true" if revoked else "false",
                   package="com.android.settings")
    time.sleep(1.5)
    top = adb.top_activity()
    adb.http("POST", "/v1/global", token, {"nav": "home"})  # cleanup
    assert ran == {"revoked": revoked, "ran": not revoked}
    assert ("com.android.settings" in top) is not revoked, top
    assert adb.http("POST", "/v1/status", client_token)[0] == (401 if revoked else 200)


def test_revoked_client_stays_revoked_while_another_pairs(token):
    # both edit the one token list. "lost" is the control: the new client is there.
    before = _status(token)["tokens"]
    result = adb.hook("race_pair")
    assert result["races"] > 0 and result["back"] == 0 and result["lost"] == 0, result
    assert _status(token)["tokens"] == before


def test_token_changes_wait_for_the_lock(token):
    # why the race above cannot happen, without relying on luck. each is true only if
    # the change waited for the lock and then took effect.
    before = _status(token)["tokens"]
    assert adb.hook("locked_changes") == {"mint": True, "mode": True, "revoke": True}
    assert _status(token)["tokens"] == before


@pytest.mark.parametrize("at, outcome", [("before", "refused"), ("after", "cancelled")])
@pytest.mark.parametrize("revoke", ["client", "listener", "surface"])
def test_pairing_answer_is_not_sent_once_revoked(token, revoke, at, outcome):
    # around the response-admission point: revoked before it, sending never starts;
    # after it, but before the first byte, sending is cut off.
    before = _status(token)["tokens"]
    result = adb.hook("late_answer", revoke=revoke, at=at, code=adb.start_pairing())
    assert result == {"outcome": outcome, "delivered": False}
    # the client was made, so only revoking the client itself takes it off the list.
    assert _status(token)["tokens"] == before + (0 if revoke == "client" else 1)


def test_pairing_answer_is_sent_if_not_revoked(token):
    # the control for the test above.
    before = _status(token)["tokens"]
    result = adb.hook("late_answer", revoke="none", at="after", code=adb.start_pairing())
    assert result == {"outcome": "sent", "delivered": True}
    assert _status(token)["tokens"] == before + 1


@pytest.mark.parametrize("surface", ["http", "mcp"])
def test_surface_off_revokes_its_pending_approval(approval_on, token, surface):
    # the other surface keeps the listener up, so the listener does not revoke it.
    ask_token, ask_id = _ask_client("pendingclient")
    call = {"jsonrpc": "2.0", "id": 1, "method": "tools/call",
            "params": {"name": "mimic_packages", "arguments": {}}}
    path, body = ("/v1/packages", {}) if surface == "http" else ("/mcp", call)
    conn = adb.connect(adb.post_bytes(path, ask_token, body))
    try:
        adb.wait_prompt()
        adb.set_surface(surface, False)
        adb.wait_prompt(shown=False)
        assert adb.drain(conn) == b""
        assert adb.http_body(path, token, b"{}")[0] == 403
        if surface == "http":
            assert "result" in adb.mcp(token, "ping")[1]
        else:
            assert adb.http("POST", "/v1/status", token)[0] == 200
    finally:
        adb.set_surface(surface, True)
    time.sleep(1)
    assert adb.prompt_allow() is None  # on again, but the request is not back
    assert adb.rules(ask_id) == []


def test_intents_off_and_on_revokes_its_pending_approval(approval_on, token):
    ask_token, ask_id = _ask_client("intentclient")
    with ThreadPoolExecutor(1) as pool:
        pending = pool.submit(adb.broadcast, "PACKAGES", token=ask_token)
        try:
            adb.wait_prompt(timeout=7)  # the prompt gives up by itself after 8s
            adb.set_surface("intents", False)
        finally:
            adb.set_surface("intents", True)
        resp = pending.result(timeout=20)
    # not the timeout's "permission_required". android may drop the result of a
    # receiver that was disabled meanwhile.
    assert resp is None or (resp["ok"] is False and "revoked" in resp["error"]), resp
    assert adb.prompt_allow() is None
    assert adb.rules(ask_id) == []


# ---- general-tab global kill switch ----
# runs last: it disables then restores every surface, so its state changes do not
# disturb the other tests.

def _http_unreachable(token):
    try:
        adb.http("POST", "/v1/status", token, timeout=3)
        return False
    except Exception:
        return True


def test_global_kill_switch(token):
    # the general-tab "enable mimic" kill switch disables every surface -- the
    # intents receiver and the http/mcp server (whose notification then clears) --
    # and restores them when turned back on.
    adb.select_tab("surfaces")
    adb.ensure_switch("intents", True)
    adb.ensure_switch("local http", True)
    adb.ensure_switch("mcp server", True)
    time.sleep(1.0)
    assert adb.broadcast("STATUS") is not None, "intents should be alive before the kill"
    s, b = adb.http("POST", "/v1/status", token)
    assert s == 200 and b["ok"] and b["data"]["http"] and b["data"]["mcp"] and b["data"]["intents"], b
    assert adb.host_notifications() > 0, "host notification absent while serving"
    # kill everything.
    adb.set_master(False)
    time.sleep(1.5)
    assert adb.broadcast("STATUS") is None, "intents receiver should be disabled after the kill"
    assert adb.host_notifications() == 0, "host notification should clear after the kill"
    assert _http_unreachable(token), "http server should be down after the kill"
    # restore: the snapshot brings the surfaces back.
    adb.set_master(True)
    time.sleep(1.5)
    assert adb.broadcast("STATUS") is not None, "intents should be restored"
    s, b = adb.http("POST", "/v1/status", token)
    assert s == 200 and b["ok"] and b["data"]["http"] and b["data"]["mcp"], b
