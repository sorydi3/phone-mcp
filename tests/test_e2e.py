"""end-to-end coverage of the three surfaces against a real device/emulator.

verifies the requirements: view (dump/find with on-device filtering and query),
interact (tap/swipe/global/set-text), the token gate, and parity across the
intents, http, and mcp surfaces.
"""

import ipaddress
import json
import re
import time
from urllib.error import URLError
from concurrent.futures import ThreadPoolExecutor

import adb
import pytest


# ---- http surface ----

def _button(title):
    return next(n for n in adb.prompt_ui().iter("node") if n.get("text", "").lower() == title.lower())


def _prompt_button(name):
    """allow, session or deny, by its exact resource id: the explanation above the buttons
    names them too."""
    return next(n for n in adb.prompt_ui().iter("node") if n.get("resource-id") == f"{adb.PKG}:id/prompt_{name}")


def _approve_once(call, *args, **kwargs):
    """Only for a single expected prompt on the isolated test device."""
    with ThreadPoolExecutor(1) as pool:
        request = pool.submit(call, *args, **kwargs)
        adb.tap_node(adb.wait_prompt())
        return request.result()


def _approved_http(method, path, token, body=None, timeout=15):
    return _approve_once(adb.http, method, path, token, body, timeout=timeout)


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
        # not through the ui: that takes longer than half a request may.
        adb.hook("bind", address=LOOPBACK)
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
        adb.hook("bind", address=LOOPBACK)
        adb.wait_listening(LOOPBACK)
        assert adb.finish_conn(held, b"\r\n") == b""
    finally:
        held.kill()
    after = adb.broadcast("STATUS", token=token)["data"]
    assert after["tokens"] == before and after["pairing"] is False, after
    assert adb.http_pair(code)[0] == 401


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

PAIR_BYTES = 4096  # Host.MAX_PAIR_BYTES


@pytest.mark.parametrize("body", NOT_JSON_OBJECTS, ids=["cut", "word", "array", "no-value", "deep"])
def test_malformed_json(same_process, token, body):
    s, b = adb.http_body("/v1/status", token, body)
    assert s == 400 and b["ok"] is False and "json" in b["error"], b
    assert adb.http_body("/v1/status", "WRONGTOKEN", body)[0] == 401  # auth comes first
    if len(body) <= PAIR_BYTES:  # a longer one is not even read
        assert adb.http_body("/pair", "", body)[0] == 400
    s, b = adb.http_body("/mcp", token, body)
    assert s == 400 and b["error"]["code"] == (-32600 if body == b"[]" else -32700), b


@pytest.mark.parametrize("number", [b"NaN", b"Infinity", b"-Infinity", b"1e999"])
def test_non_finite_number_is_malformed(same_process, token, number):
    # nested in an array too: org.json only checks some of the places by itself.
    for body in (b'{"x":%s}' % number, b'{"x":[{"y":[%s]}]}' % number):
        s, b = adb.http_body("/v1/status", token, body)
        assert s == 400 and b["ok"] is False and "json" in b["error"], b
    for rid in (number, b"[%s]" % number):
        s, b = adb.http_body("/mcp", token, b'{"jsonrpc":"2.0","id":%s,"method":"ping"}' % rid)
        assert s == 400 and b["error"]["code"] == -32700, b


def test_invalid_legacy_preference_cannot_skip_approval(same_process, token):
    try:
        adb.hook("break_approval", value="true")
        conn = adb.connect(adb.post_bytes("/v1/packages", token, {}))
        adb.wait_prompt()
        adb.tap_node(_button("Don't allow"))
        assert b"permission_denied" in adb.drain(conn)
    finally:
        adb.hook("break_approval", value="false")


@pytest.mark.parametrize("length", ["2000000000", "99999999999", "-1", "x"])
def test_bad_content_length(same_process, length):
    # /pair takes no token, so this is open to anyone who can connect.
    resp = adb.http_bytes(f"POST /pair HTTP/1.1\r\nContent-Length: {length}\r\n\r\n".encode())
    assert resp.startswith(b"HTTP/1.1 400 "), resp


def test_pairing_request_has_a_limit_of_its_own(same_process, token):
    # it is refused by its length alone: the body is never sent.
    resp = adb.http_bytes(b"POST /pair HTTP/1.1\r\nContent-Length: %d\r\n\r\n" % (PAIR_BYTES + 1))
    assert resp.startswith(b"HTTP/1.1 400 "), resp
    # as long as it may be, it is read, and has no good code.
    assert adb.http_body("/pair", "", b'{"code":"none"}'.ljust(PAIR_BYTES))[0] == 401
    # the limit is only for that route.
    assert adb.http_body("/v1/status", token, b"{}".ljust(PAIR_BYTES + 1))[0] == 200


def test_pairing_request_that_is_not_flat_and_small_is_refused(same_process, token):
    code = adb.start_pairing()
    good = json.dumps({"code": code, "label": "flatclient"}).encode()
    fields = [b'"x%d":1' % i for i in range(7)]
    bad = [
        b'{"x":' + b"[" * 4000,
        b'{"x":[' + b"{}," * 1000 + b"{}]}",
        good[:-1] + b',"x":[]}',
        good[:-1] + b',"x":{}}',
        good[:-1] + b"," + b",".join(fields) + b"}",  # one more than there may be
        good + good,
        good[:-1],
    ]
    # all at once, and more of them than a code allows attempts: none is one.
    with ThreadPoolExecutor(6) as pool:
        for body, (s, b) in zip(bad * 2, pool.map(lambda body: adb.http_body("/pair", "", body), bad * 2)):
            assert s == 400 and "json" in b["error"], (body[:60], b)
    s, b = adb.http_body("/pair", "", good[:-1] + b"," + b",".join(fields[1:]) + b"}")
    assert s == 200 and b["data"]["label"] == "flatclient", b
    adb.hook("revoke", id=b["data"]["id"])


def test_pairing_label_is_limited(token):
    code = adb.start_pairing()
    s, b = adb.http_pair(code, "l" * 65)
    assert s == 400 and "label too long" in b["error"], b
    s, b = adb.http("POST", f"/pair?code={code}&label={'l' * 65}", "")
    assert s == 400 and "label too long" in b["error"], b
    b = adb.broadcast("PAIR", code=code, label="l" * 65)
    assert b["ok"] is False and "label too long" in b["error"], b
    # the code is still good, and the longest label fits however it is escaped.
    body = b'{"code":"%s","label":"%s"}' % (code.encode(), b"\\u00e9" * 64)
    s, b = adb.http_body("/pair", "", body)
    assert s == 200 and b["data"]["label"] == "\u00e9" * 64, b
    adb.hook("revoke", id=b["data"]["id"])


@pytest.mark.parametrize("duration", [8_001, 10_000_000])
def test_overlong_gesture_is_an_error(same_process, token, duration):
    _settings_main()
    s, b = _approved_http("POST", "/v1/tap", token, {"x": 10, "y": 10, "duration": duration})
    assert s == 200 and b["ok"] is False and "duration" in b["error"], b


def test_gesture_must_fit_the_broadcast_window(token):
    _settings_main()
    resp = _approve_once(adb.broadcast, "TAP", token=token, x=10, y=10, duration=7_000)
    assert resp["ok"] is False and "duration" in resp["error"], resp


@pytest.mark.parametrize("command", ["TAP", "LONG_PRESS", "SWIPE", "SCROLL"])
def test_default_duration_must_fit_the_time_left(token, command):
    # each lasts less than 1 s, but android's word that it has ended may take another 3.
    _settings_main()
    late = adb.hook("gesture_in_time", command=command, left=3_000)
    assert late["ok"] is False and "time is left" in late["error"], late
    assert adb.hook("gesture_in_time", command=command, left=8_000) == {"ok": True, "error": ""}


def test_scroll_steps_must_fit_the_broadcast_window(token):
    _settings_main()
    t0 = time.monotonic()
    resp = _approve_once(adb.broadcast, "SCROLL", token=token, direction="down", steps=30)
    assert time.monotonic() - t0 < 10  # the broadcast window
    assert resp["ok"] is False and " of 30 times" in resp["error"], resp
    assert "scrolled 0 of" not in resp["error"], resp


def test_http_rejects_bad_token(token):
    s, b = adb.http("POST", "/v1/status", "WRONGTOKEN")
    assert s == 401 and b["ok"] is False


def test_http_dump_compact_is_terse(token):
    _settings_main()
    s, b = _approved_http("POST", "/v1/dump", token, {"filter": "interactive", "format": "compact"})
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
    s, b = _approved_http("POST", "/v1/dump", token, dict(params, format="compact"))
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
    _approved_http("POST", "/v1/global", token, {"nav": "home"})
    assert rows, "no interactive rows on the settings main screen"
    named = [c for c in rows if _label(c)]
    assert len(named) * 2 >= len(rows), \
        f"{len(rows) - len(named)} of {len(rows)} interactive rows are unlabelled: {rows}"
    carried = [t for t in titles if any(t in _label(c) for c in rows)]
    assert len(carried) >= 3, f"row text never reached its clickable row: {titles} vs {rows}"


def test_http_interactive_is_actionable_only(token):
    adb.shell("am", "start", "-a", "android.settings.APPLICATION_SETTINGS")
    time.sleep(1.5)
    s, b = _approved_http("POST", "/v1/dump", token,
                    {"filter": "all", "format": "flat", "fields": "class,actions"})
    assert s == 200 and b["ok"] and b["data"], b
    focus_only = [n for n in b["data"]
                  if n.get("actions") and not set(n["actions"]) & ACTIONABLE]
    if not focus_only:
        pytest.skip("settings has no focus-only nodes on this build")
    s, b = _approved_http("POST", "/v1/dump", token,
                    {"filter": "interactive", "format": "flat", "fields": "class,actions"})
    assert s == 200 and b["ok"] and b["data"], b
    for node in b["data"]:
        assert set(node.get("actions") or []) & ACTIONABLE, node


def test_http_compact_honours_fields(token):
    _settings_main()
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
    _approved_http("POST", "/v1/global", token, {"nav": "home"})
    assert shown and len(shown) <= len(every), (len(shown), len(every))
    for c in shown:
        cx, cy = (int(v) for v in c[0].split(","))
        assert cx >= 0 and cy >= 0, c


def test_http_find_flat(token):
    _settings_main()
    s, b = _approved_http("POST", "/v1/find", token, {"query": "settings", "by": "text"})
    assert s == 200 and b["ok"] and isinstance(b["data"], list), b


def test_http_fields_selection(token):
    _settings_main()
    s, b = _approved_http("POST", "/v1/dump", token, {"format": "flat", "fields": "center"})
    assert s == 200 and b["ok"]
    for node in b["data"]:
        assert set(node.keys()) <= {"center"}


def test_http_tap_and_global(token):
    _settings_main()  # mimic takes no input from clients on its own screen
    s, b = _approved_http("POST", "/v1/tap", token, {"x": 10, "y": 10})
    assert s == 200 and b["ok"] and b["data"]["performed"] is True
    s, b = _approved_http("POST", "/v1/global", token, {"nav": "home"})
    assert s == 200 and b["ok"] and b["data"]["performed"] is True


def test_http_screenshot_returns_png(token):
    _settings_main()  # refused over mimic's clients tab, which can show a token
    s, ct, data = _approve_once(adb.http_raw, "/v1/screenshot", token, {"format": "png", "scale": "0.5"})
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
    s, b = _approved_http("POST", "/v1/launch", token, {"package": pkg})
    assert s == 200 and b["ok"] and b["data"]["launched"] is True, b
    time.sleep(1.5)
    assert pkg in adb.top_activity()
    _approved_http("POST", "/v1/global", token, {"nav": "home"})


def test_http_launch_app(token):
    adb.shell("am", "start", "-n", adb.ACTIVITY)  # foreground first (bal grace)
    time.sleep(1.0)
    s, b = _approved_http("POST", "/v1/launch", token, {"package": "com.android.settings"})
    assert s == 200 and b["ok"] and b["data"]["launched"] is True
    time.sleep(1.5)
    top = adb.top_activity()
    adb.shell("input", "keyevent", "KEYCODE_HOME")  # cleanup
    assert "com.android.settings" in top


def test_http_packages_lists_launchable(token):
    s, b = _approved_http("POST", "/v1/packages", token)
    assert s == 200 and b["ok"] and isinstance(b["data"], list) and b["data"]
    assert {"package", "label", "component"} <= set(b["data"][0].keys())
    assert "com.android.settings" in [e["package"] for e in b["data"]]


def test_http_packages_query_filter(token):
    s, b = _approved_http("POST", "/v1/packages", token, {"query": "settings"})
    assert s == 200 and b["ok"]
    assert all("settings" in (e["package"] + e["label"]).lower() for e in b["data"])


def test_http_packages_fuzzy(token):
    # a typo still finds the app via edit-distance matching.
    s, b = _approved_http("POST", "/v1/packages", token, {"query": "settngs", "fuzzy": True})
    assert s == 200 and b["ok"]
    assert any("settings" in e["label"].lower() for e in b["data"]), b["data"]


def test_cli_packages(token):
    # exercises the real cli/mimic script (regression: it once sent query=PACKAGES).
    rc, out = _approve_once(adb.cli, ["packages"], token)
    assert rc == 0, out
    data = json.loads(out)["data"]
    assert isinstance(data, list) and len(data) > 5
    rc, out = _approve_once(adb.cli, ["packages", "settings"], token)
    data = json.loads(out)["data"]
    assert data and all("settings" in (e["package"] + e["label"]).lower() for e in data)
    rc, out = _approve_once(adb.cli, ["packages", "settngs", "--fuzzy"], token)
    data = json.loads(out)["data"]
    assert any("settings" in e["label"].lower() for e in data), out


def test_set_text_into_focused_field(token):
    # set-text with no target should land in whatever field has input focus.
    adb.shell("am", "start", "-a", "android.intent.action.INSERT", "-t", "vnd.android.cursor.dir/contact")
    time.sleep(2.0)
    s, b = _approved_http("POST", "/v1/find", token, {"query": "EditText", "by": "class"})
    fields = b.get("data") or []
    if not (s == 200 and b["ok"] and fields):
        pytest.skip("no editable field available to focus")
    cx, cy = fields[0]["center"]
    _approved_http("POST", "/v1/click", token, {"x": cx, "y": cy})  # focus it
    time.sleep(0.5)
    s, b = _approved_http("POST", "/v1/set_text", token, {"text": "mimicfocus"})  # no target
    assert s == 200 and b["ok"] and b["data"]["performed"] is True, b
    time.sleep(0.5)
    s, b = _approved_http("POST", "/v1/find", token, {"query": "mimicfocus", "by": "text"})
    assert s == 200 and b["ok"] and len(b["data"]) >= 1, b
    adb.shell("input", "keyevent", "KEYCODE_BACK")
    adb.shell("input", "keyevent", "KEYCODE_BACK")


# ---- wait + launch --wait ----

def test_http_wait_found(token):
    _settings_main()
    s, b = _approved_http("POST", "/v1/wait", token, {"query": "settings", "by": "text", "timeout": 5}, timeout=10)
    assert s == 200 and b["ok"] and isinstance(b["data"], list) and len(b["data"]) >= 1, b


def test_http_wait_timeout(token):
    _settings_main()
    t0 = time.monotonic()
    s, b = _approved_http("POST", "/v1/wait", token, {"query": "zzznope999", "by": "text", "timeout": 2}, timeout=10)
    assert s == 200 and b["ok"] is False and "wait" in (b.get("error") or "").lower(), b
    assert time.monotonic() - t0 >= 1.5  # it actually polled for the timeout


def test_http_launch_wait_foreground(token):
    adb.shell("am", "start", "-n", adb.ACTIVITY)  # foreground first (bal grace)
    time.sleep(1.0)
    s, b = _approved_http("POST", "/v1/launch", token,
                    {"package": "com.android.settings", "wait": True, "timeout": 10}, timeout=15)
    assert s == 200 and b["ok"] and b["data"]["launched"] is True and b["data"]["foreground"] is True, b
    _approved_http("POST", "/v1/global", token, {"nav": "home"})


def test_cli_wait(token):
    _settings_main()
    rc, out = _approve_once(adb.cli, ["wait", "settings", "--by", "text", "--timeout", "5"], token)
    assert rc == 0, out
    data = json.loads(out)["data"]
    assert isinstance(data, list) and len(data) >= 1


# ---- scroll (until found) ----

def _scroll_to_top(token):
    # a never-matching scroll-up runs to the top and stops (end of content), a
    # deterministic anchor regardless of where the list was left.
    _approved_http("POST", "/v1/scroll", token,
             {"direction": "up", "query": "zz_nomatch_top", "steps": 30, "timeout": 20}, timeout=45)
    time.sleep(0.4)


def _visible_names(token):
    # on-screen app names (drop size subtitles and the sticky "All apps" header).
    s, b = _approved_http("POST", "/v1/dump", token, {"format": "flat", "fields": "text", "filter": "visible"})
    if not (s == 200 and b["ok"]):
        return []
    return [e["text"] for e in b["data"]
            if e.get("text") and len(e["text"]) >= 4 and any(c.isalpha() for c in e["text"])
            and "All apps" not in e["text"]]


def test_http_scroll_once_performs(token):
    # a directional scroll with no query just performs a single swipe.
    _settings_main()
    s, b = _approved_http("POST", "/v1/scroll", token, {"direction": "down"})
    assert s == 200 and b["ok"] and b["data"]["performed"] is True, b


def test_http_scroll_until_found_visible(token):
    _settings_main()
    time.sleep(1.0)
    s, b = _approved_http("POST", "/v1/scroll", token,
                    {"direction": "down", "query": "settings", "by": "text", "timeout": 5}, timeout=10)
    assert s == 200 and b["ok"] and isinstance(b["data"], list) and len(b["data"]) >= 1, b


def test_http_scroll_until_not_found(token):
    _settings_main()
    s, b = _approved_http("POST", "/v1/scroll", token,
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
    s, b = _approved_http("POST", "/v1/scroll", token,
                    {"direction": "down", "query": "Settings", "by": "text", "match": "exact",
                     "timeout": 30, "steps": 30}, timeout=60)
    adb.shell("input", "keyevent", "KEYCODE_HOME")  # cleanup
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
    s, b = _approved_http("POST", "/v1/scroll", token,
                    {"direction": "down", "query": target, "by": "text", "match": "exact", "timeout": 10}, timeout=30)
    assert s == 200 and b["ok"] and any(e.get("text") == target for e in b["data"]), b
    assert target in _visible_names(token), "scroll-into-view should not have moved off the visible match"
    # skip_visible: ignores the on-screen match and scrolls past it.
    _scroll_to_top(token)
    _approved_http("POST", "/v1/scroll", token,
             {"direction": "down", "query": target, "by": "text", "match": "exact",
              "skip_visible": True, "timeout": 12, "steps": 12}, timeout=40)
    moved_off = target not in _visible_names(token)
    adb.shell("input", "keyevent", "KEYCODE_HOME")  # cleanup
    assert moved_off, "skip_visible should have scrolled past the visible match"


def test_cli_scroll(token):
    _settings_main()
    rc, out = _approve_once(adb.cli, ["scroll", "down"], token)
    assert rc == 0, out
    assert json.loads(out)["data"]["performed"] is True


def test_mcp_scroll(token):
    _settings_main()
    r = _mcp_call(token, "mimic_scroll", {"direction": "down", "query": "settings", "by": "text", "timeout": 5})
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


# ---- the end of a token ----

HOUR_MS = 60 * 60 * 1000
DAY_MS = 24 * HOUR_MS
LIFETIME_MS = 30 * DAY_MS  # Defaults.TOKEN_LIFETIME_MS
EXPIRED = "unauthorized: token expired. renew this client on the device, or pair again"


def _device_ms():
    return int(adb.shell("date", "+%s")) * 1000


def _lives_for(expires, ms):
    assert abs(expires - _device_ms() - ms) < 5 * 60 * 1000, expires


def test_new_token_says_when_it_expires(token):
    s, b = adb.http_pair(adb.start_pairing(), "datedclient")
    assert s == 200, b
    expires, client_id = b["data"]["expires"], b["data"]["id"]
    _lives_for(expires, LIFETIME_MS)
    s, b = adb.http("POST", "/v1/status", b["data"]["token"])
    assert s == 200 and b["data"]["token_expires"] == expires, b
    adb.recreate()
    adb.select_tab("clients")
    assert adb.find_scrolling(f"renew {client_id}") is not None
    assert adb.find_scrolling("token works until") is not None, "the ui does not say so"
    adb.hook("revoke", id=client_id)


# "clock": the end is so far away that the clock must be wrong.
@pytest.mark.parametrize("ms, why", [(-1000, "expired"), (LIFETIME_MS + 2 * DAY_MS, "clock")])
def test_expired_token_is_refused_on_record_and_works_again_once_renewed(audit, token, ms, why):
    client_token, client_id = _ask_client("endingclient")
    adb.hook("grant", id=client_id, **{"class": "launch"}, target=SETTINGS, allow="false")
    adb.hook("expire", id=client_id, ms=ms)
    for _ in range(2):  # the second time after a restart
        for _ in range(3):
            assert adb.http("POST", "/v1/status", client_token) == (401, {"ok": False, "error": EXPIRED})
        assert adb.http("POST", "/mcp", client_token, {"jsonrpc": "2.0", "id": 1, "method": "ping"})[0] == 401
        assert adb.broadcast("STATUS", token=client_token)["error"] == EXPIRED
        assert adb.http("POST", "/v1/status", token)[0] == 200  # the control
        entries, view = _audit()
        refused = [e for e in entries if e["k"] == "token_expired"]
        # what comes again is only counted.
        assert sorted(e["via"] for e in refused[-3:]) == ["http", "intents", "mcp"], refused
        assert all(e["client"] == client_id and e["why"] == why for e in refused), refused
        assert not any(client_token in line for line in view["lines"])
        adb.hook_then_die("unsaved")
    # not made if it cannot be saved.
    _hook_fails_to_save("renew", id=client_id, fails="PREPARE")
    assert adb.http("POST", "/v1/status", client_token)[0] == 401
    adb.hook_then_die("renew", id=client_id)
    s, b = adb.http("POST", "/v1/status", client_token)
    assert s == 200, b
    _lives_for(b["data"]["token_expires"], LIFETIME_MS)
    assert adb.rules(client_id) == [f"false launch {SETTINGS}"]  # its grants are as they were
    renewed = [e for e in _audit()[0] if e["k"] == "token_renewed" and e["expires"] == b["data"]["token_expires"]]
    assert len(renewed) == 1 and renewed[0]["client"] == client_id, renewed
    adb.hook("revoke", id=client_id)


def test_renewing_in_the_ui(token):
    client_token, client_id = _ask_client("renewclient")
    adb.hook("expire", id=client_id, ms=-1000)
    adb.recreate()
    adb.select_tab("clients")
    assert adb.find_scrolling("token expired on") is not None, "the ui does not say so"
    adb.tap_node(adb.find_scrolling(f"renew {client_id}"))
    time.sleep(1)
    assert adb.http("POST", "/v1/status", client_token)[0] == 200
    adb.hook("revoke", id=client_id)


def test_revoked_client_does_not_come_back_by_renewing(token):
    client_token, client_id = _ask_client("goneclient")
    adb.hook("revoke", id=client_id)
    assert adb.hook("renew", id=client_id) == {"found": False}
    assert adb.http("POST", "/v1/status", client_token)[0] == 401


def test_request_that_waits_when_its_token_expires_does_nothing(approval_on, token):
    client_token, client_id = _ask_client("latetoken")
    conn = adb.connect(adb.post_bytes("/v1/packages", client_token, {}))
    allow = adb.wait_prompt()
    adb.hook("expire", id=client_id, ms=-1000)
    adb.tap_node(allow)
    assert adb.drain(conn) == b""
    assert adb.rules(client_id) == []
    adb.hook("revoke", id=client_id)


def test_renewing_does_not_bring_back_a_request_that_ran_out(approval_on, token):
    # the token runs out while the prompt is up, and is renewed before the user approves. the end
    # is set before the request comes in, since a request goes by the one it came with.
    client_token, client_id = _ask_client("renewedlate")
    adb.hook("expire", id=client_id, ms=15_000)
    ends = time.monotonic() + 15
    conn = adb.connect(adb.post_bytes("/v1/packages", client_token, {}))
    allow = adb.wait_prompt()
    assert time.monotonic() < ends, "the prompt came too late for this to show anything"
    time.sleep(max(0, ends - time.monotonic()) + 1)
    assert adb.hook("renew", id=client_id) == {"found": True}
    adb.tap_node(allow)
    assert adb.drain(conn) == b""
    assert adb.rules(client_id) == []
    # the control: a new request is fine.
    assert adb.http("POST", "/v1/status", client_token)[0] == 200
    adb.hook("revoke", id=client_id)


def test_answer_does_not_go_out_after_the_token_ran_out_and_was_renewed(token):
    # the same, right at the permit: for what a request does, and for its answer.
    _, client_id = _ask_client("lateanswer")
    assert adb.hook("late_renewal", id=client_id) == {
        "before": True, "committed": False, "sent": False, "new": True}
    adb.hook("revoke", id=client_id)


# ---- tokens at rest ----

def test_saved_file_has_no_token_in_it(token):
    client_token, client_id = _ask_client("sealedclient")
    text = adb.hook("file")["text"]
    for part in (client_token, token, client_id, "sealedclient", "clients"):
        assert part not in text, part
    adb.hook("revoke", id=client_id)


# a file of the version before this one: not encrypted, and without an end for any token.
@pytest.mark.parametrize("days, works", [(0, True), (29, True), (31, False)])
def test_plain_file_is_encrypted_and_its_tokens_get_an_end(audit, token, days, works):
    client_token, client_id = _ask_client("plainclient")
    adb.hook("grant", id=client_id, **{"class": "launch"}, target=SETTINGS, allow="false")
    adb.hook_then_die("leave_plain", days=days)
    try:
        for _ in range(2):  # the second time after a restart, which finds an encrypted file
            assert adb.hook("storage") == _storage()
            assert client_token not in adb.hook("file")["text"]
            assert adb.http("POST", "/v1/status", client_token)[0] == (200 if works else 401)
            # from when it was made, and not from the update.
            _lives_for(adb.hook("expires", id=client_id)["expires"], LIFETIME_MS - days * DAY_MS)
            assert adb.rules(client_id) == [f"false launch {SETTINGS}"]
            dated = [e for e in _audit()[0] if e["k"] == "token_dated" and e["client"] == client_id]
            assert len(dated) == 1, dated
            adb.hook_then_die("unsaved")
    finally:
        adb.hook_then_die("repair")
    adb.hook("revoke", id=client_id)


def _refused(*tokens):
    """nobody is let in, and it stays like that."""
    for _ in range(2):  # the second time after a restart
        assert adb.hook("storage")["problem"] == "UNREADABLE"
        for t in tokens:
            assert adb.http("POST", "/v1/status", t)[0] == 401
        _hook_fails_to_save("retry")
        adb.hook_then_die("unsaved")


def test_plain_file_is_not_taken_over_a_second_time(token):
    # the file is encrypted by now. one in plain text that is put there later has a client that
    # somebody made up, or that was revoked: here all of them are good, and still refused.
    client_token, client_id = _ask_client("plainagain")
    adb.hook_then_die("leave_plain", days=0)  # the control: the first time
    try:
        assert adb.hook("storage") == _storage()
        assert adb.http("POST", "/v1/status", client_token)[0] == 200
        adb.hook_then_die("leave_plain", days=0, again="true")
        _refused(token, client_token)
    finally:
        adb.hook_then_die("repair")
    assert adb.http("POST", "/v1/status", token)[0] == 200
    adb.hook("revoke", id=client_id)


@pytest.mark.parametrize("before", ["LAND", "PIN"])
def test_interrupted_encryption_is_done_at_the_next_start(token, before):
    # as if the app had died while it replaced the plain file, when both that and the new one count.
    client_token, client_id = _ask_client("interrupted")
    adb.hook_then_die("interrupted", before=before)
    try:
        assert adb.hook("storage") == _storage()
        assert client_token not in adb.hook("file")["text"]
        assert len(adb.hook("anchor")["prints"]) == 1
        assert adb.http("POST", "/v1/status", client_token)[0] == 200
        # and that was the last time.
        adb.hook_then_die("leave_plain", days=0, again="true")
        _refused(token, client_token)
    finally:
        adb.hook_then_die("repair")
    adb.hook("revoke", id=client_id)


def test_older_file_does_not_bring_back_a_revoked_client(token):
    # an encrypted file that the app itself has written, from before a revocation.
    client_token, client_id = _ask_client("rolledback")
    adb.hook("keep_file")
    adb.hook("revoke", id=client_id)
    adb.hook_then_die("put_file_back")
    try:
        _refused(token, client_token)
        adb.select_tab("clients")
        assert adb.find_scrolling("could not be read") is not None, "the ui does not say so"
        # starting over does not make it count either, if the app dies before that is saved.
        adb.hook_then_die("die_in_save", change="revoke", id=client_id, before="LAND")
        _refused(token, client_token)
    finally:
        adb.hook_then_die("repair")
    assert adb.http("POST", "/v1/status", token)[0] == 200
    assert adb.http("POST", "/v1/status", client_token)[0] == 401


@pytest.mark.parametrize("lose", ["lose_anchor", "lose_file"])
def test_neither_the_file_nor_its_anchor_can_just_be_missing(token, lose):
    adb.hook_then_die(lose)
    try:
        _refused(token)
    finally:
        adb.hook_then_die("repair")
    assert adb.http("POST", "/v1/status", token)[0] == 200


@pytest.mark.parametrize("before", ["PREPARE", "EXPECT", "LAND", "SYNC", "PIN"])
@pytest.mark.parametrize("change", ["revoke", "renew"])
def test_crash_while_saving_leaves_a_file_that_counts(token, change, before):
    # the app dies right before a step. nothing was reported as saved by then, so either state may
    # be found, whole, but one of them has to be, and from then on only that one counts.
    client_token, client_id = _ask_client("crashing")
    adb.hook("expire", id=client_id, ms=-1000 if change == "renew" else LIFETIME_MS)
    adb.hook("keep_file")
    adb.hook_then_die("die_in_save", change=change, id=client_id, before=before)
    landed = before in ("SYNC", "PIN")
    works = landed if change == "renew" else not landed
    assert adb.hook("storage") == _storage()
    assert len(adb.hook("anchor")["prints"]) == 1
    assert adb.http("POST", "/v1/status", token)[0] == 200
    assert adb.http("POST", "/v1/status", client_token)[0] == (200 if works else 401)
    # the journal of the file that counts goes into the log.
    if landed:
        kind = {"revoke": "client_revoked", "renew": "token_renewed"}[change]
        assert len([e for e in _audit()[0] if e["k"] == kind and e["client"] == client_id]) == 1
        # what was there before the crash does not count any more.
        adb.hook_then_die("put_file_back")
        try:
            _refused(token, client_token)
        finally:
            adb.hook_then_die("repair")
    adb.hook("revoke", id=client_id)


@pytest.mark.parametrize("fails", ["EXPECT", "PIN"])
def test_revocation_is_not_reported_if_its_anchor_is_not_saved(token, fails):
    client_token, client_id = _ask_client("unpinned")
    adb.hook("unsaved_revocation", change="revoke", id=client_id, fails=fails)  # checks the report
    assert adb.hook("storage") == _storage("NOT_SAVED")
    assert adb.http("POST", "/v1/status", client_token)[0] == 401
    adb.hook("retry")
    assert adb.hook("unsaved") == SAVED
    adb.hook_then_die("unsaved")
    assert adb.hook("storage") == _storage()
    assert adb.http("POST", "/v1/status", client_token)[0] == 401
    assert adb.http("POST", "/v1/status", token)[0] == 200


# "given": how the approval ended. "before": what the anchor has right after that, which is more than
# the file in place only if it could not be put back, or if nobody can tell whether the rename has
# worked after all: then the file cannot be read either. if there was no rename, that does not matter.
@pytest.mark.parametrize("how, given, before", [
    ("overruled", "OVERRULED", 1), ("unnamed", "FAILED", 1), ("unrestored", "FAILED", 2), ("unsynced", "FAILED", 1),
    ("overruled_unread", "OVERRULED", 1), ("unnamed_unread", "FAILED", 2)])
def test_abandoned_approval_does_not_count_after_the_next_save(token, how, given, before):
    # its file was written, but never put in place. the next save has nothing new to save, and still
    # has to see to it that only the file in place counts.
    _, client_id = _ask_client("abandoned")
    assert adb.hook("abandoned", id=client_id, target=SETTINGS, how=how) == {
        "given": given, "before": before, "after": 1, "counts": False}
    assert adb.hook("unsaved") == SAVED
    assert adb.rules(client_id) == []
    adb.hook_then_die("put_file_back")  # the abandoned one
    try:
        _refused(token)
    finally:
        adb.hook_then_die("repair")
    assert adb.hook("storage") == _storage()
    assert adb.rules(client_id) == []
    adb.hook("revoke", id=client_id)


@pytest.mark.parametrize("empty", ["false", "true"], ids=["clients", "nothing_saved"])
def test_start_does_not_trust_an_anchor_that_was_not_synced(token, empty):
    # it was renamed before the app died, and syncing its directory had failed. a power loss could
    # still bring back the one before it. "rest": tokens in plain text that nobody would replace.
    assert adb.hook("start_unsynced", empty=empty) == {
        "control": True, "always": False, "once": True, "rest": False}
    assert adb.hook("storage") == _storage()
    assert adb.http("POST", "/v1/status", token)[0] == 200


def _renew_all():
    """whatever a test has left: the clock counts, and all tokens work."""
    if adb.hook("clock_behind")["behind"]:
        assert adb.hook("trust_clock") == {"trusted": True}
        time.sleep(1)  # the time seen is saved right after that
    for i in adb.hook("clients")["ids"]:
        assert adb.hook("renew", id=i) == {"found": True}


# as if the clock had been that far ahead when the app last ran. without a number the file that says
# so is damaged.
@pytest.mark.parametrize("ahead", [2 * DAY_MS, 25 * DAY_MS, "damaged"])
def test_clock_that_was_set_back_lets_nobody_in_until_the_user_decides(audit, token, ahead):
    client_token, client_id = _ask_client("clockclient")
    other_token, other_id = _ask_client("otherclock")
    adb.hook_then_die("clock_seen", ahead=ahead)
    try:
        for _ in range(2):  # the second time after a restart
            for t in (token, client_token, other_token):
                assert adb.http("POST", "/v1/status", t) == (401, {"ok": False, "error": EXPIRED})
            assert adb.broadcast("STATUS", token=client_token)["error"] == EXPIRED
            adb.hook_then_die("unsaved")
        refused = [e for e in _audit()[0] if e["k"] == "token_expired" and e["client"] == client_id]
        assert refused and all(e["why"] == "clock" for e in refused), refused
        # renewing a client does not decide it, and changes nothing.
        assert adb.hook("renew", id=client_id) == {"found": False}
        assert adb.hook("clock_behind") == {"behind": True}
        # nor does the user's word if it cannot be saved: the tokens would get more time.
        _hook_fails_to_save("trust_clock", fails="PREPARE")
        assert adb.hook("clock_behind") == {"behind": True}
        assert not [e for e in _audit()[0] if e["k"] in ("token_ended", "token_renewed")]
        assert adb.hook("trust_clock") == {"trusted": True}
        assert adb.hook("trust_clock") == {"trusted": False}  # there is nothing to decide any more
        time.sleep(1)  # the time seen is saved right after that
        for _ in range(2):
            assert adb.hook("clock_behind") == {"behind": False}
            for i, t in ((client_id, client_token), (other_id, other_token)):
                assert adb.http("POST", "/v1/status", t)[0] == 401
                # also if the clock is set back a little now, to before the time at which it ended.
                assert adb.hook("valid_earlier", id=i, ms=HOUR_MS) == {"valid": False, "by_time": True}
            assert adb.http("POST", "/v1/status", token)[0] == 401
            adb.hook_then_die("unsaved")
        ended = [e for e in _audit()[0] if e["k"] == "token_ended" and e["client"] == other_id]
        assert len(ended) == 1, ended
        # each is renewed by itself, and then works, also at that earlier time.
        assert adb.hook("renew", id=client_id) == {"found": True}
        assert adb.http("POST", "/v1/status", client_token)[0] == 200
        assert adb.hook("valid_earlier", id=client_id, ms=HOUR_MS) == {"valid": True, "by_time": True}
        assert adb.http("POST", "/v1/status", other_token)[0] == 401
        assert adb.hook("renew", id=other_id) == {"found": True}
        adb.hook_then_die("unsaved")
        for t in (client_token, other_token):
            assert adb.http("POST", "/v1/status", t)[0] == 200
    finally:
        _renew_all()
    assert adb.http("POST", "/v1/status", token)[0] == 200
    for i in (client_id, other_id):
        adb.hook("revoke", id=i)


@pytest.mark.parametrize("before", ["LAND", "SYNC", "PIN"])
def test_crash_while_the_clock_is_being_trusted_gives_no_token_time(token, before):
    # the tokens may have ended by then, or not, but the clock does not count again before all have.
    client_token, client_id = _ask_client("trustcrash")
    adb.hook_then_die("clock_seen", ahead=2 * DAY_MS)
    try:
        adb.hook_then_die("die_in_save", change="trust_clock", before=before)
        assert adb.hook("storage") == _storage()
        assert adb.hook("clock_behind") == {"behind": True}
        assert adb.http("POST", "/v1/status", client_token)[0] == 401
        assert adb.hook("trust_clock") == {"trusted": True}
        assert adb.http("POST", "/v1/status", client_token)[0] == 401
        assert adb.hook("valid_earlier", id=client_id, ms=HOUR_MS)["valid"] is False
    finally:
        _renew_all()
    adb.hook("revoke", id=client_id)


def test_trusting_the_clock_in_the_ui(token):
    client_token, client_id = _ask_client("trustclient")
    adb.hook_then_die("clock_seen", ahead=2 * DAY_MS)
    try:
        adb.select_tab("clients")
        adb.tap_button("the clock is right")
        assert adb.node_with(adb.ui(), "all of them end now") is not None, "the user is not told what it does"
        adb.tap_button("cancel")
        assert adb.hook("clock_behind") == {"behind": True}
        adb.tap_button("the clock is right")
        adb.tap_button("the clock is right")  # that of the dialog, which covers the other
        time.sleep(1)
        assert adb.hook("clock_behind") == {"behind": False}
        assert adb.http("POST", "/v1/status", client_token)[0] == 401
        adb.tap_node(adb.find_scrolling(f"renew {client_id}"))
        time.sleep(1)
        assert adb.http("POST", "/v1/status", client_token)[0] == 200
    finally:
        _renew_all()
    adb.hook("revoke", id=client_id)


def test_first_request_refreshes_lapsed_coverage(token):
    adb.hook("coverage", fail="false")
    assert adb.http("POST", "/v1/status", token)[0] == 200


def test_checkpoint_failure_preserves_pairing_and_recovers(token):
    code = adb.start_pairing()
    try:
        adb.hook("coverage", fail="true")
        assert adb.http("POST", "/v1/status", token)[0] == 503
        assert adb.http_pair(code)[0] == 503
        assert adb.broadcast("STATUS", token=token)["error"] == "clock checkpoint unavailable; retry shortly"
    finally:
        adb.hook("coverage", fail="false")
    assert adb.http("POST", "/v1/status", token)[0] == 200
    assert adb.http_pair(code)[0] == 200


@pytest.mark.parametrize("action", ["revoke", "renew", "set_mode", "mint", "grant", "deny",
                                    "remove_grant", "remove_denial", "block", "unblock", "off", "on"])
def test_pairing_closes_at_trust_change(token, action):
    _, client = _ask_client("transition")
    package = "org.example.pairing"
    extra = None
    try:
        if action in ("remove_grant", "remove_denial"):
            adb.hook("grant", id=client, **{"class": "launch"}, target=SETTINGS,
                     allow="true" if action == "remove_grant" else "false")
        if action == "unblock":
            adb.hook("block", package=package)
        if action == "on":
            adb.set_surface("mcp", False)
        code = adb.start_pairing()
        if action in ("grant", "deny"):
            adb.hook("grant", id=client, **{"class": "launch"}, target=SETTINGS,
                     allow="true" if action == "grant" else "false")
        elif action.startswith("remove_"):
            adb.hook("revoke_grants", id=client)
        elif action in ("block", "unblock"):
            adb.hook(action, package=package)
        elif action in ("off", "on"):
            adb.set_surface("mcp", action == "on")
        elif action == "mint":
            extra = adb.hook("mint")["id"]
        elif action == "set_mode":
            adb.hook(action, id=client, mode="allow_all")
        else:
            adb.hook(action, id=client)
        _assert_code_closed(token, code, _status(token)["tokens"])
    finally:
        if action in ("off", "on"):
            adb.set_surface("mcp", True)
        if action == "block":
            adb.hook("unblock", package=package)
        if extra:
            adb.hook("revoke", id=extra)
        adb.hook("revoke", id=client)


def test_short_restarts_cannot_reset_elapsed_time(token):
    assert adb.hook("short_restarts") == {
        "advanced": 25 * HOUR_MS, "legacy": HOUR_MS, "reboot": HOUR_MS, "late_boot": 13 * HOUR_MS, "regression": True,
    }


def test_restart_closes_pairing(token):
    before = _status(token)["tokens"]
    code = adb.start_pairing()
    adb.hook_then_die("unsaved")
    _assert_code_closed(token, code, before)


def test_unchanged_surface_preserves_pairing(token):
    code = adb.start_pairing()
    adb.set_surface("http", True)
    assert adb.http_pair(code)[0] == 200


def test_pairing_code_cannot_cross_policy_change(approval_on, token):
    code = adb.start_pairing()
    try:
        adb.set_approval(False)
    finally:
        adb.set_approval(True)
    assert _status(token)["pairing"] is False
    assert adb.http_pair(code)[0] == 401


def test_pairing_code_cannot_cross_clock_recovery(token):
    before = _status(token)["tokens"]
    try:
        assert adb.hook("pair_recovery") == {"window": False, "paired": False}
    finally:
        _renew_all()
    assert _status(token)["tokens"] == before


def test_clients_cannot_be_added_while_the_clock_is_behind(token):
    # least of all by a client that pairs: that must neither work nor end the other tokens.
    assert adb.hook("pair_while_behind") == {
        "paired": False, "window": False, "opened": False, "minted": False, "renewed": False,
        "behind": True, "ended": 0, "unchanged": True}
    assert adb.http("POST", "/v1/status", token)[0] == 200


# "behind": the user has not decided yet, so the token has not ended either.
@pytest.mark.parametrize("how, valid", [("begun", False), ("failed", False), ("behind", True)])
def test_renewal_from_before_the_clock_was_set_back_is_dropped(token, how, valid):
    client_token, client_id = _ask_client("stalerenewal")
    try:
        assert adb.hook("stale_renewal", id=client_id, how=how) == {"renewed": False, "valid": valid, "failures": 0}
        assert adb.http("POST", "/v1/status", client_token)[0] == (200 if valid else 401)
        # the control: one that is begun now is fine.
        assert adb.hook("renew", id=client_id) == {"found": True}
        assert adb.http("POST", "/v1/status", client_token)[0] == 200
    finally:
        _renew_all()
    adb.hook("revoke", id=client_id)


def test_restart_while_blocked_does_not_forget_how_far_the_clock_is_behind(token):
    # it was set back by 48 h, and has caught up with 26 of them while the app ran. what was seen
    # before that is only 22 h ahead by now, which is let pass: the app has to have saved more.
    adb.hook("blocked_for", hours=1, back=0)  # the control: not set back at all
    assert adb.http("POST", "/v1/status", token)[0] == 200
    try:
        assert adb.hook("blocked_for", hours=26, back=48 * HOUR_MS) == {"caught_up": True, "behind": True}
        assert adb.http("POST", "/v1/status", token)[0] == 401
        for _ in range(2):
            adb.hook_then_die("unsaved")
            assert adb.hook("clock_behind") == {"behind": True}
            assert adb.http("POST", "/v1/status", token)[0] == 401
    finally:
        adb.hook_then_die("clock_seen", ahead=0)
    assert adb.http("POST", "/v1/status", token)[0] == 200


@pytest.mark.parametrize("how", ["pause", "stop", "surface", "control"])
@pytest.mark.parametrize("command", ["DUMP", "SCREENSHOT", "PACKAGES"])
def test_delivery_rechecks_approval(approval_on, token, how, command):
    if command == "SCREENSHOT" and int(adb.shell("getprop", "ro.build.version.sdk")) < 30:
        pytest.skip("screenshots require Android 11")
    _, identity = _ask_client("delivery")
    try:
        _settings_main()
        result = _approve_once(adb.hook, "delivery", id=identity, how=how, command=command)
        assert result == {"ok": True, "sent": how == "control"}
        assert adb.rules(identity) == []
    finally:
        adb.hook("revoke", id=identity)


def test_clock_may_be_set_back_a_little(token):
    adb.hook_then_die("clock_seen", ahead=22 * DAY_MS // 24)
    try:
        assert adb.http("POST", "/v1/status", token)[0] == 200
    finally:
        adb.hook_then_die("clock_seen", ahead=0)
    assert adb.http("POST", "/v1/status", token)[0] == 200


def test_lost_key_can_be_started_over(token):
    adb.hook_then_die("damage", how="lost_key")
    try:
        assert adb.hook("storage")["problem"] == "UNREADABLE"
        new_token, _ = _ask_client("firstclient")  # with a new key
        adb.hook_then_die("unsaved")
        assert adb.http("POST", "/v1/status", new_token)[0] == 200
        assert adb.http("POST", "/v1/status", token)[0] == 401
    finally:
        adb.hook_then_die("repair")
    assert adb.http("POST", "/v1/status", token)[0] == 200


def test_copied_secret_is_marked_and_taken_back(token):
    adb.launch()  # in front, which reading the clipboard needs
    assert adb.hook("copy_secret", ms=5000) == {"sensitive": True}
    assert adb.hook("clipboard") == {"text": "test-secret"}
    time.sleep(6)
    assert adb.hook("clipboard") == {"text": ""}
    # what was copied after it stays.
    adb.hook("copy_secret", ms=2000, then="something-else")
    time.sleep(3)
    assert adb.hook("clipboard") == {"text": "something-else"}
    # also if another app has marked it as that very copy: the mark can be read by anyone.
    adb.hook("copy_secret", ms=2000, foreign="replayed-mark", replayed="true")
    time.sleep(3)
    assert adb.hook("clipboard") == {"text": "replayed-mark"}


@pytest.mark.parametrize("foreign", ["", "from-another-app"])
def test_clipboard_is_not_cleared_blindly_from_the_background(token, foreign):
    # android does not tell the app what is on the clipboard while it is not in front. so what
    # another app has copied must stay, and the secret goes when the user comes back.
    adb.launch()
    adb.hook("copy_secret", ms=3000, foreign=foreign)
    adb.shell("input", "keyevent", "KEYCODE_HOME")
    time.sleep(5)
    adb.launch()
    assert adb.hook("clipboard") == {"text": foreign}


# ---- mcp surface ----

def _wire(token, message, verb="POST", extra=None):
    data = json.dumps(message).encode() if message is not None else b""
    headers = {"Content-Type": "application/json; charset=utf-8", "Content-Length": str(len(data)),
               "Accept": "application/json, text/event-stream", **(extra or {})}
    if token:
        headers["x-mimic-token"] = token
    head = f"{verb} /mcp HTTP/1.1\r\n" + "".join(f"{k}: {v}\r\n" for k, v in headers.items())
    raw = adb.drain(adb.connect(head.encode() + b"\r\n" + data))
    response, payload = raw.split(b"\r\n\r\n", 1)
    assert b"mcp-session-id:" not in response.lower()
    return int(response.split()[1]), response.lower(), payload


def test_mcp_headers(token):
    ping = {"jsonrpc": "2.0", "id": "p", "method": "ping"}
    assert _wire("", ping, extra={"Authorization": "Bearer invalid", "Origin": "null"})[0] == 401
    for verb in ("GET", "DELETE"):
        assert _wire("", None, verb)[0] == 401
        status, headers, _ = _wire(token, None, verb, {"Mcp-Session-Id": "unused"})
        assert status == 405 and b"allow: post" in headers
    for extra, expected in [
        ({"Origin": "null"}, 403), ({"Content-Type": "text/plain"}, 415),
        ({"Accept": "text/event-stream"}, 406), ({"Accept": "*/*, application/json;q=0"}, 406),
        ({"MCP-Protocol-Version": "unknown"}, 400),
        ({"MCP-Protocol-Version": "2025-06-18", "Mcp-Session-Id": "unused"}, 200),
    ]:
        assert _wire(token, ping, extra=extra)[0] == expected


def test_mcp_lifecycle(token):
    params = {"protocolVersion": "future", "capabilities": {}, "clientInfo": {"name": "test", "version": "1"}}
    _, reply = adb.mcp(token, "initialize", params, rid="init")
    assert reply["id"] == "init" and reply["result"]["protocolVersion"] == "2025-06-18"
    for method, params in [("notifications/initialized", {}), ("ping", {}), ("tools/call", {"name": "mimic_status"})]:
        status, _, payload = _wire(token, {"jsonrpc": "2.0", "method": method, "params": params})
        assert status == 202 and payload == b""
    for rid in ("007", 0, -7, 9007199254740993):
        assert adb.mcp(token, "ping", rid=rid) == (200, {"jsonrpc": "2.0", "id": rid, "result": {}})


def test_mcp_errors(token):
    for rid in (None, True, 1.5, [], {}):
        status, reply = adb.mcp(token, "ping", rid=rid)
        assert status == 400 and reply["id"] is None and reply["error"]["code"] == -32600
    for method, params in [("unknown", {}), ("initialize", {}), ("ping", []), ("tools/list", {"cursor": 2}),
                           ("tools/call", {"name": "mimic_status", "arguments": []}),
                           ("tools/call", {"name": "mimic_find", "arguments": {"query": 1}}),
                           ("tools/call", {"name": "mimic_find"})]:
        status, reply = adb.mcp(token, method, params, rid="err")
        assert status == 200 and reply["id"] == "err" and "result" not in reply
        assert reply["error"]["code"] == (-32601 if method == "unknown" else -32602)
    for data, code in [(b'[{"jsonrpc":"2.0","id":1,"method":"ping"}]', -32600),
                       (b'{}{}', -32700), (b'{"id":1,"id":2}', -32700), (b'{foo:1}', -32700)]:
        status, reply = adb.http_body("/mcp", token, data)
        assert status == 400 and reply["error"]["code"] == code


def test_mcp_initialize(token):
    s, b = adb.mcp(token, "initialize", {"protocolVersion": "2025-06-18", "capabilities": {}, "clientInfo": {"name": "test", "version": "1"}})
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
    _settings_main()
    time.sleep(1.2)  # screenshot is rate-limited to ~1/sec
    block = _mcp_call(token, "mimic_screenshot", {"scale": 0.5})["content"][0]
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
    s, b = _approve_once(adb.mcp, token, "tools/call", {"name": name, "arguments": args or {}})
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
    _settings_main()
    r = _mcp_call(token, "mimic_tap", {"x": 10, "y": 10})
    assert r["isError"] is False and "perform" in r["content"][0]["text"].lower()
    r = _mcp_call(token, "mimic_global", {"nav": "home"})
    assert r["isError"] is False


def test_mcp_dump_and_find(token):
    _settings_main()
    r = _mcp_call(token, "mimic_dump", {"filter": "interactive", "format": "compact"})
    assert r["isError"] is False and isinstance(r["content"][0]["text"], str)
    r = _mcp_call(token, "mimic_find", {"query": "the", "by": "text"})
    assert r["isError"] is False


def test_mcp_packages(token):
    r = _mcp_call(token, "mimic_packages", {"query": "settings"})
    assert r["isError"] is False
    assert "com.android.settings" in r["content"][0]["text"]


def test_mcp_wait(token):
    _settings_main()
    r = _mcp_call(token, "mimic_wait", {"query": "settings", "by": "text", "timeout": 5})
    assert r["isError"] is False and isinstance(r["content"][0]["text"], str)


def test_mcp_poll_views_match_find(token):
    _settings_main()

    def payload(name, args):
        result = _mcp_call(token, "mimic_" + name, args)
        assert not result["isError"]
        return result["content"][0]["text"]

    args = {"by": "text", "query": "(?i)settings", "match": "regex", "filter": "visible",
            "format": "compact", "fields": "text,class", "max_depth": -1}
    expected = payload("find", args)
    assert "settings" in expected.lower() and "\t" in expected
    assert payload("wait", args) == expected
    assert payload("scroll", dict(args, direction="down")) == expected
    assert payload("find", dict(args, query="(", format="flat")) == "[]"
    invalid = _mcp_call(token, "mimic_wait", dict(args, query="(", timeout=1))
    assert invalid["isError"] and 'wait: "(" not found' in invalid["content"][0]["text"]
    # Match the root alone. A compact row without columns is still a hit.
    root = dict(args, by="class", query=".", max_depth=0, fields="children", filter="all")
    assert payload("wait", dict(root, timeout=1)) == ""
    for fmt in ("flat", "tree"):
        view = dict(args, format=fmt)
        assert json.loads(payload("wait", view)) == json.loads(payload("find", view))


def test_mcp_unknown_tool_is_error(token):
    s, b = adb.mcp(token, "tools/call", {"name": "mimic_nope"})
    assert s == 200 and b["error"]["code"] == -32602 and "result" not in b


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
    _settings_main()
    resp = _approve_once(adb.broadcast, "DUMP", token=token, format="tree")
    assert resp["ok"] and isinstance(resp["data"], dict)


# ---- authorization (per-token approval, on by default) ----
def test_approval_allow_all_still_prompts(approval_on, token):
    client, identity = _ask_client("legacy")
    try:
        adb.hook("set_mode", id=identity, mode="allow_all")
        for _ in range(2):
            s, b = _approved_http("POST", "/v1/packages", client, {})
            assert s == 200 and b["ok"] and isinstance(b["data"], list)
        assert adb.rules(identity) == []
    finally:
        adb.hook("revoke", id=identity)


def _wait_for_service(token):
    # The pairing UI dump can temporarily unbind accessibility.
    deadline = time.monotonic() + 10
    while not _status(token)["service_enabled"]:
        assert time.monotonic() < deadline, "service did not reconnect after pairing"
        time.sleep(0.25)


@pytest.mark.emulator_smoke
def test_token_alone_needs_approval(approval_on, token):
    # a freshly paired token (mode ask) is valid but runs nothing until the user
    # answers on the device. intents gives up after ~8s, so this needs no tap.
    s, b = adb.http_pair(adb.start_pairing(), "askclient")
    assert s == 200, b
    _wait_for_service(token)

    # Verify the receiver is ready before timing the approval deadline.
    status = adb.broadcast("STATUS", token=token)
    assert status and status["ok"] and status["data"]["service_enabled"] is True

    def timed_request():
        start = time.monotonic()
        result = adb.broadcast("PACKAGES", token=b["data"]["token"])
        return result, time.monotonic() - start

    with ThreadPoolExecutor(1) as pool:
        pending = pool.submit(timed_request)
        adb.wait_prompt(timeout=6)
        resp, elapsed = pending.result(timeout=12)
    assert 7 <= elapsed <= 10, elapsed
    adb.wait_prompt(shown=False)
    assert resp is not None and resp["ok"] is False, resp
    assert "permission_required: approval timed out or was cancelled" in resp["error"], resp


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


def _assert_code_closed(token, code, tokens_before):
    assert _status(token)["pairing"] is False
    assert adb.http_pair(code)[0] == 401
    assert _status(token)["tokens"] == tokens_before


@pytest.mark.parametrize("revoke", ["listener", "surface"])
def test_pairing_revoked_after_its_first_check(token, revoke):
    before = _status(token)["tokens"]
    code = adb.start_pairing()
    for attempt in (_wrong_code(code), code):
        assert adb.hook("late_pair", revoke=revoke, code=attempt) == {"revoked": True, "minted": False}
    _assert_code_closed(token, code, before)


def test_pairing_not_revoked_mints(token):
    # the control for the test above: the same path does mint when nothing revokes it.
    before = _status(token)["tokens"]
    code = adb.start_pairing()
    assert adb.hook("late_pair", revoke="none", code=code) == {"revoked": False, "minted": True}
    assert _status(token)["tokens"] == before + 1


def test_pairing_request_does_not_survive_surface_restart(token):
    # over the wire: accepted before every surface it could serve went off and on.
    before = _status(token)["tokens"]
    try:
        adb.set_surface("mcp", False)
        time.sleep(1)
        code = adb.start_pairing()
        request = adb.post_bytes("/pair", "", {"code": code})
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
    _assert_code_closed(token, code, before)


@pytest.mark.parametrize("revoke", ["surface", "client", "none"])
def test_one_time_answer_needs_a_live_request(approval_on, token, revoke):
    # the user allows once, but before the answer is acted on, http goes off
    # and on, or the client is revoked. "none" is the control: the same without
    # either, so it shows the answer counts.
    ask_token, ask_id = _ask_client("raceclient")
    adb.launch()  # our own ui in front, not settings
    conn = adb.connect(adb.post_bytes("/v1/launch", ask_token, {"package": "com.android.settings"}))
    allow = adb.wait_prompt()
    adb.hook("hold")
    adb.tap_node(allow)
    time.sleep(1)  # let the answer reach the lock
    adb.hook("release", **{"surface": {"surface": "http"}, "client": {"client": ask_id}, "none": {}}[revoke])
    answer = adb.drain(conn)
    time.sleep(1.5)
    top = adb.top_activity()
    adb.shell("input", "keyevent", "KEYCODE_HOME")  # cleanup
    if revoke == "none":
        assert b'"launched":true' in answer, answer
        assert adb.rules(ask_id) == []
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
    assert _approved_http("POST", "/v1/packages", token, {})[1]["ok"]  # others keep working


@pytest.mark.parametrize("revoked", [True, False], ids=["revoked", "control"])
def test_command_needs_a_live_client(approval_on, token, revoked):
    # Only the still-live client can reach the prompt.
    client_token, client_id = _ask_client("lateclient")
    adb.shell("input", "keyevent", "KEYCODE_HOME")
    adb.launch()  # our own ui in front, not settings
    args = dict(id=client_id, revoke=str(revoked).lower(), package=SETTINGS)
    ran = adb.hook("late_run", **args) if revoked else _approve_once(adb.hook, "late_run", **args)
    time.sleep(1.5)
    top = adb.top_activity()
    adb.shell("input", "keyevent", "KEYCODE_HOME")  # cleanup
    assert ran == {"revoked": revoked, "ran": not revoked}
    assert ("com.android.settings" in top) is not revoked, top
    assert adb.http("POST", "/v1/status", client_token)[0] == (401 if revoked else 200)


@pytest.mark.parametrize("during", ["client", "surface", "new"])
def test_revoked_client_stays_revoked_while_another_pairs(token, during):
    before = _status(token)["tokens"]
    assert adb.hook("race_pair", during=during) == {
        "paired": during == "new", "newer": during == "new",
        "victim": during != "client", "failures": 0,
    }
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


# ---- a change is on disk before it is reported as done ----
# the app is killed by SIGKILL the moment the change returns, so one that is still on its
# way to the disk is lost. (clearing everything would end the session's token too, so
# that is only checked in the source, by check_access.py.)

SETTINGS = "com.android.settings"
SETTINGS_ACTION = "android.settings.SETTINGS"


def test_revocation_survives_a_crash(token):
    gone_token, gone_id = _ask_client("crashclient")
    kept_token, _ = _ask_client("keptclient")
    adb.hook("grant", id=gone_id, **{"class": "launch"}, target=SETTINGS, allow="true")
    assert adb.http("POST", "/v1/status", gone_token)[0] == 200
    before = _status(token)["tokens"]
    adb.hook_then_die("revoke", id=gone_id)
    assert adb.http("POST", "/v1/status", gone_token)[0] == 401
    assert adb.rules(gone_id) == []
    # the control: only that client is gone.
    assert adb.http("POST", "/v1/status", kept_token)[0] == 200
    assert _status(token)["tokens"] == before - 1


def test_new_client_survives_a_crash(token):
    before = _status(token)["tokens"]
    adb.hook_then_die("late_pair", revoke="none", code=adb.start_pairing())
    assert _status(token)["tokens"] == before + 1
    adb.hook_then_die("mint")
    assert _status(token)["tokens"] == before + 2


def test_mode_and_grant_changes_survive_a_crash(token):
    _, client_id = _ask_client("modeclient")
    adb.hook_then_die("set_mode", id=client_id, mode="allow_all")
    assert adb.hook("mode", id=client_id) == {"mode": "allow_all"}
    adb.hook_then_die("set_mode", id=client_id, mode="ask")
    assert adb.hook("mode", id=client_id) == {"mode": "ask"}
    adb.hook_then_die("grant", id=client_id, **{"class": "launch"}, target=SETTINGS, allow="true")
    assert adb.rules(client_id) == [f"true launch {SETTINGS}"]
    adb.hook_then_die("revoke_grants", id=client_id)
    assert adb.rules(client_id) == []


def _hook_fails_to_save(op, **extras):
    resp = adb._am_broadcast(["-n", adb.HOOKS], {"op": op, **extras})
    assert resp is not None and resp["ok"] is False and "NotSaved" in resp["error"], resp


def test_change_that_cannot_be_saved_is_not_reported_as_done(token):
    client_token, client_id = _ask_client("unsavedclient")
    other_token, other_id = _ask_client("otherclient")
    before = _status(token)["tokens"]
    try:
        adb.hook("break_storage", value="true")
        # what gives access is taken back.
        _hook_fails_to_save("mint")
        code = adb.start_pairing()
        assert adb.http_pair(code)[0] == 500
        assert _status(token)["tokens"] == before
        _hook_fails_to_save("set_mode", id=other_id, mode="allow_all")
        assert adb.hook("mode", id=other_id) == {"mode": "ask"}
        # what takes it away is in force all the same.
        _hook_fails_to_save("revoke", id=client_id)
        assert adb.http("POST", "/v1/status", client_token)[0] == 401
        # the two clients and the mode that were not made are listed besides.
        assert adb.hook("unsaved") == {"unsaved": True, "failures": 3}
        adb.recreate()
        adb.select_tab("clients")
        assert adb.find_scrolling("not saved") is not None, "the ui does not say so"
    finally:
        adb.hook("break_storage", value="false")
    # trying again saves it, though the client is already gone from memory.
    adb.hook_then_die("revoke", id=client_id)
    assert adb.hook("unsaved") == SAVED
    assert adb.http("POST", "/v1/status", client_token)[0] == 401
    assert adb.http("POST", "/v1/status", other_token)[0] == 200


SAVED = {"unsaved": False, "failures": 0}


def _denied_client(label):
    """a client that may do anything but launch settings; returns (token, id)."""
    client_token, client_id = _ask_client(label)
    adb.hook("grant", id=client_id, **{"class": "launch"}, target=SETTINGS, allow="false")
    adb.hook("set_mode", id=client_id, mode="allow_all")
    return client_token, client_id


# the steps of replacing the one file (StateFile): write the new one beside it, put that in
# its place, make sure of the name. a restart finds all of the old state or all of the new.

@pytest.mark.parametrize("change, fails", [
    ("revoke", "PREPARE"), ("revoke", "LAND"), ("revoke", "SYNC"),
    # with SYNC this would revoke the session's token too.
    ("clear", "PREPARE"), ("clear", "LAND"),
])
def test_unsaved_revocation_is_undone_whole_or_not_at_all(approval_on, token, change, fails):
    # a client is revoked, another is denied something, neither is reported as saved, and the
    # app dies. until the new file is in place, the client is back, as the user was warned,
    # and exactly as it was: without its denial it could do more than before. after that,
    # both changes are there.
    client_token, client_id = _denied_client("wholeclient")
    _, other_id = _ask_client("otherclient")
    adb.hook_then_die("unsaved_revocation", change=change, id=client_id, other=other_id, fails=fails)
    if fails == "SYNC":
        assert adb.http("POST", "/v1/status", client_token)[0] == 401
        assert adb.rules(client_id) == []
        assert adb.rules(other_id) == ["false launch other.app"]
        return
    assert adb.hook("mode", id=client_id) == {"mode": "allow_all"}
    assert adb.rules(client_id) == [f"false launch {SETTINGS}"]
    s, b = adb.http("POST", "/v1/launch", client_token, {"package": SETTINGS})
    assert s == 200 and b["ok"] is False and "permission_denied" in b["error"], b
    assert adb.rules(other_id) == []
    # the control: once it is saved, the client and its denial go for good.
    adb.hook_then_die("revoke", id=client_id)
    assert adb.http("POST", "/v1/status", client_token)[0] == 401
    assert adb.rules(client_id) == []
    assert adb.http("POST", "/v1/status", token)[0] == 200


@pytest.mark.parametrize("change, before", [("allow_all", "ASK"), ("approve", "ASK"), ("drop_denial", "DENY")])
@pytest.mark.parametrize("fails", ["", "PREPARE", "LAND", "SYNC"])
def test_access_is_given_only_once_it_is_saved(token, change, before, fails):
    # "during" is what another request would get after each step, before the app knows how
    # it went. fails: the step that fails, or none, which is the control.
    _, client_id = (_denied_client if change == "drop_denial" else _ask_client)("offerclient")
    made = fails in ("", "SYNC")  # the new file is in place, so a restart would find it
    try:
        result = adb.hook("offered", change=change, id=client_id, target=SETTINGS, fails=fails)
        assert result["during"] and set(result["during"]) == {before}, result
        assert result["after"] == ("ALLOW" if made else before), result
        # if the change was not made the file is as it was, so nothing is unsaved, but the
        # user still has to be told.
        assert result["failures"] == (0 if made else 1), result
        assert result["unsaved"] is (fails == "SYNC"), result
        # it is made, but a power loss could undo it: the user is told at once, and once.
        assert result["warnings"] == (1 if fails == "SYNC" else 0), result
        if fails:
            adb.hook("retry")  # storage works again
            assert adb.hook("unsaved") == SAVED
            assert adb.hook("mode", id=client_id) == {"mode": "ask" if change == "approve" else "allow_all"}
            assert adb.rules(client_id) == ([f"true launch {SETTINGS}"] if change == "approve" else [])
    finally:
        adb.hook("revoke", id=client_id)  # which also drops what failed for it
    assert adb.hook("unsaved") == SAVED


def test_revoking_an_approval_never_drops_a_denial_with_it(token):
    # the ids of two denials come out as those of approvals at first. if they were kept,
    # revoking the approval would drop the denial too, at once and before it is saved.
    _, client_id = _ask_client("collisionclient")
    ids = adb.hook("colliding_ids", id=client_id)
    assert set(ids) == {"approved.app", "denied.app", "offered.app", "refused.app"}, ids
    assert len(set(ids.values())) == 4, ids
    for app in ("approved.app", "offered.app"):
        assert adb.hook("revoke_grant", id=client_id, rule=ids[app]) == {"found": True}
    denials = ["false launch denied.app", "false launch refused.app"]
    assert sorted(adb.rules(client_id)) == denials
    adb.hook_then_die("unsaved")
    assert sorted(adb.rules(client_id)) == denials
    # the control: a denial does go by its own id.
    adb.hook("revoke_grant", id=client_id, rule=ids["denied.app"])
    assert adb.rules(client_id) == ["false launch refused.app"]
    adb.hook("revoke", id=client_id)


def test_client_ids_are_never_given_out_twice(token):
    # the ids of new clients first come out as that of a client that was there at the start
    # and is revoked since, of one in force, and of one still being saved.
    _, gone_id = _ask_client("goneclient")
    assert len(gone_id) == 32, gone_id  # clients must not rely on this
    adb.hook_then_die("unsaved")
    made = adb.hook("colliding_clients", id=gone_id)
    assert set(made) == {"afterrevoked", "besidesaved", "offered", "besideoffered"}, made
    ids = [c["id"] for c in made.values()]
    assert len({gone_id, *ids}) == 5, made
    # so revoking one leaves the others alone.
    for label in list(made):
        client = made.pop(label)
        assert adb.hook("revoke", id=client["id"]) == {"found": True}
        assert adb.http("POST", "/v1/status", client["token"])[0] == 401
        for other in made.values():
            assert adb.http("POST", "/v1/status", other["token"])[0] == 200


def test_new_client_does_not_take_the_id_of_a_recovered_one(token):
    # the file cannot be read at the start. "save again" reads it, but before its clients are
    # in force a new one is given the id of one of them, which is not known to be taken yet.
    client_token, client_id = _denied_client("recoveredclient")
    before = adb.hook("clients")["ids"]
    assert before.count(client_id) == 1
    adb.hook_then_die("damage", how="cut")
    try:
        assert adb.hook("storage")["problem"] == "UNREADABLE"
        result = adb.hook("colliding_recovery", id=client_id)
        # the new client fails before anything is written, and the user is told.
        assert result == {"recovered": True, "result": "failed", "written": 0, "failures": 1}
        for _ in range(2):  # the second time after a restart, so also on disk
            assert adb.hook("clients")["ids"] == before
            assert adb.hook("storage") == _storage()
            assert adb.http("POST", "/v1/status", client_token)[0] == 200
            assert adb.rules(client_id) == [f"false launch {SETTINGS}"]
            adb.hook_then_die("unsaved")
        # the control: another new client is made as usual.
        new_id = adb.hook("mint")["id"]
        assert adb.hook("clients")["ids"] == [*before, new_id]
        adb.hook("revoke", id=new_id)
    finally:
        if adb.hook("storage")["problem"] == "UNREADABLE":
            adb.hook_then_die("repair")
        # by id, so if this test fails, a duplicate goes too and does not break the others.
        adb.hook("revoke", id=client_id)


@pytest.mark.parametrize("by", ["legacy", "pair"])
@pytest.mark.parametrize("during", ["", "PREPARE", "LAND"])
def test_new_client_cancelled_while_it_is_saved_gets_no_token(token, by, during):
    # "revoke all" comes after a step of saving the new client, or not at all (the control).
    # it takes the session's own token too, so that is put back at the end.
    adb.hook_then_die("old_format", how="whole", beside="true")
    try:
        made = not during
        result = adb.hook("cancelled_mint", by=by, during=during)
        # cancelled is not failed: there is nothing to tell the user, or to save again.
        assert result == {"minted": made, "valid": made, "failures": 0}
        assert adb.http("POST", "/v1/status", token)[0] == (200 if made else 401)
        assert adb.hook("unsaved") == SAVED
    finally:
        adb.hook_then_die("repair")
    assert adb.http("POST", "/v1/status", token)[0] == 200


@pytest.mark.parametrize("change, before", [("allow_all", "ask"), ("approve", "ask"), ("drop_denial", "allow_all")])
@pytest.mark.parametrize("fails", ["PREPARE", "LAND"])
def test_access_that_was_not_saved_is_not_there_after_a_restart(token, change, before, fails):
    # there is nothing to put back after a failure, so nothing that can fail in turn.
    _, client_id = (_denied_client if change == "drop_denial" else _ask_client)("failedclient")
    denials = [f"false launch {SETTINGS}"] if change == "drop_denial" else []
    adb.hook_then_die("offered", change=change, id=client_id, target=SETTINGS, fails=fails)
    assert adb.hook("mode", id=client_id) == {"mode": before}
    assert adb.rules(client_id) == denials


@pytest.mark.parametrize("denied", [SETTINGS, "*"], ids=["same_app", "all_apps"])
@pytest.mark.parametrize("again", ["false", "true"], ids=["first_save", "save_again"])
@pytest.mark.parametrize("during", ["PREPARE", "LAND"])
def test_later_denial_beats_an_approval_being_saved(token, denied, again, during):
    # an approval for one app outranks a denial for all of them, so it must not come into
    # force, or be left on disk, after such a denial.
    _, client_id = _ask_client("overruledclient")
    adb.hook_then_die("overruled", id=client_id, target=SETTINGS, denied=denied, again=again, during=during)
    assert adb.rules(client_id) == [f"false launch {denied}"]


def test_denial_for_all_apps_cancels_failed_approvals_it_covers(token):
    _, client_id = _ask_client("coveredclient")
    _, other_id = _ask_client("uncoveredclient")
    try:
        for i in (client_id, other_id):
            adb.hook("offered", change="approve", id=i, target=SETTINGS, fails="PREPARE")
        assert adb.hook("unsaved") == {"unsaved": False, "failures": 2}
        # the control: a denial for another kind of action covers neither.
        adb.hook("grant", id=client_id, **{"class": "read"}, target="*", allow="false")
        assert adb.hook("unsaved")["failures"] == 2
        adb.hook("grant", id=client_id, **{"class": "launch"}, target="*", allow="false")
        assert adb.hook("unsaved")["failures"] == 1
        adb.hook_then_die("retry")
        assert adb.rules(client_id) == ["false read *", "false launch *"]
        assert adb.rules(other_id) == [f"true launch {SETTINGS}"]
    finally:
        for i in (client_id, other_id):
            adb.hook("revoke", id=i)  # which also drops what failed for it


@pytest.mark.parametrize("during, breaks, reported", [
    ("PREPARE", "false", {"allowed": True, "denied": True}),  # the controls
    ("LAND", "false", {"allowed": True, "denied": True}),
    ("PREPARE", "true", {"allowed": False, "denied": False}),
    ("LAND", "true", {"allowed": True, "denied": False}),
])
def test_denial_while_allow_all_is_saved(token, during, breaks, reported):
    # a denial comes while allow-all is being saved, and then storage breaks. before the new
    # file is in place, allow-all is not made, and a restart does not find it. after that,
    # allow-all is made, and the denial is a later change that is reported as not saved. a
    # restart always finds what was reported as saved, and nothing else.
    _, client_id = _ask_client("meanwhileclient")
    args = {"id": client_id, "target": SETTINGS, "during": during, "breaks": breaks}
    # the denial is in force in any case.
    assert adb.hook("denied_meanwhile", **args) == {**reported, "after": "DENY"}
    adb.hook_then_die("unsaved")
    assert adb.hook("mode", id=client_id) == {"mode": "allow_all" if reported["allowed"] else "ask"}
    assert adb.rules(client_id) == ([f"false launch {SETTINGS}"] if reported["denied"] else [])
    adb.hook("revoke", id=client_id)


@pytest.mark.parametrize("breaks", ["false", "true"])
def test_denial_cannot_come_between_the_last_check_and_the_rename(token, breaks):
    # the file with allow-all has passed its last check, and is not in place yet. a denial at
    # that moment has to wait: in force already, it would be missing from the file. so it is a
    # change after allow-all, and if it cannot be saved then, that is reported.
    _, client_id = _ask_client("renameclient")
    denied = breaks == "false"
    result = adb.hook("denied_at_rename", id=client_id, target=SETTINGS, breaks=breaks)
    assert result == {"waited": True, "allowed": True, "denied": denied, "after": "DENY"}
    adb.hook_then_die("unsaved")
    assert adb.hook("mode", id=client_id) == {"mode": "allow_all"}
    assert adb.rules(client_id) == ([f"false launch {SETTINGS}"] if denied else [])
    adb.hook("revoke", id=client_id)


def test_retry_does_not_lose_an_offer_that_is_just_failing(token):
    _, client_id = _ask_client("retryclient")
    result = adb.hook("race_retry", id=client_id)
    assert result["races"] > 0 and result["lost"] == 0, result
    assert result["given"] == result["races"], result  # each retry found the failed offer
    assert adb.hook("unsaved") == SAVED
    adb.hook("revoke", id=client_id)


def _storage(problem="", file=True, old=False):
    return {"problem": problem, "file": file, "old": old}


# before there was one file, clients and grants were in two preference files. those are not
# imported: without the one file, they only keep everybody out until the user starts over.

@pytest.mark.parametrize("how", ["whole", "cut", "grants", "backup"])
def test_old_format_is_not_imported_and_lets_nobody_in(token, how):
    # whatever is in them: good files, damaged ones, the grants without the clients, or only
    # the backups that android keeps while it writes.
    client_token, client_id = _denied_client("oldclient")
    adb.hook_then_die("old_format", how=how)
    try:
        for _ in range(2):  # a restart does not get over it either
            for t in (token, client_token):
                assert adb.http("POST", "/v1/status", t)[0] == 401
            # nothing is written or deleted.
            assert adb.hook("storage") == _storage("OLD_FORMAT", file=False, old=True)
            _hook_fails_to_save("retry")
            assert adb.hook("storage") == _storage("OLD_FORMAT", file=False, old=True)
            adb.hook_then_die("unsaved")
        adb.select_tab("clients")
        assert adb.find_scrolling("not imported") is not None, "the ui does not say so"
        assert adb.find_scrolling("save again") is None, "there is nothing to save again"
    finally:
        adb.hook_then_die("repair")
    # the control: it was only for want of the one file.
    assert adb.hook("storage") == _storage()
    assert adb.http("POST", "/v1/status", token)[0] == 200
    assert adb.rules(client_id) == [f"false launch {SETTINGS}"]
    adb.hook("revoke", id=client_id)


@pytest.mark.parametrize("by", ["new_client", "revoke_all"])
def test_old_format_can_be_started_over(token, by):
    adb.hook_then_die("old_format", how="whole")
    try:
        if by == "revoke_all":
            code = adb.start_pairing()
            adb.select_tab("clients")
            adb.tap_button("revoke all")
            time.sleep(1)
            assert adb.hook("storage") == _storage()
            assert adb.http_pair(code)[0] == 401
        new_token, _ = _ask_client("firstclient")
        for _ in range(2):  # the second time after a restart
            assert adb.hook("storage") == _storage()  # the old files are gone
            assert _status(new_token)["tokens"] == 1
            assert adb.http("POST", "/v1/status", token)[0] == 401
            adb.hook_then_die("unsaved")
    finally:
        adb.hook_then_die("repair")
    assert adb.http("POST", "/v1/status", token)[0] == 200


def test_old_format_stays_until_starting_over_is_saved(token):
    adb.hook_then_die("old_format", how="whole")
    try:
        _hook_fails_to_save("clear", fails="PREPARE")
        assert adb.hook("storage") == _storage("NOT_SAVED", file=False, old=True)
        adb.hook_then_die("unsaved")
        assert adb.hook("storage") == _storage("OLD_FORMAT", file=False, old=True)
        # the new file is in place, but a power loss might undo that.
        _hook_fails_to_save("clear", fails="SYNC")
        assert adb.hook("storage") == _storage("NOT_SAVED", old=True)
        adb.hook("retry")
        assert adb.hook("storage") == _storage()
        assert adb.http("POST", "/v1/status", token)[0] == 401
    finally:
        adb.hook_then_die("repair")
    assert adb.http("POST", "/v1/status", token)[0] == 200


def test_old_files_that_cannot_be_deleted_do_not_matter(token):
    adb.hook_then_die("old_format", how="whole")
    try:
        adb.hook("clear", fails="CLEAR")  # reported as done
        new_token, _ = _ask_client("firstclient")
        for _ in range(2):  # the second time after a restart
            assert adb.hook("storage") == _storage(old=True)
            assert _status(new_token)["tokens"] == 1
            assert adb.http("POST", "/v1/status", token)[0] == 401
            adb.hook_then_die("unsaved")
    finally:
        adb.hook_then_die("repair")
    assert adb.http("POST", "/v1/status", token)[0] == 200


@pytest.mark.parametrize("how", ["whole", "cut"])
def test_old_files_beside_the_one_file_are_ignored(token, how):
    gone_token, gone_id = _ask_client("goneclient")
    adb.hook_then_die("old_format", how=how, beside="true")
    try:
        assert adb.hook("storage") == _storage(old=True)
        assert adb.http("POST", "/v1/status", token)[0] == 200
        # saving works, and what is revoked does not come back from the old files.
        adb.hook_then_die("revoke", id=gone_id)
        assert adb.hook("storage") == _storage(old=True)
        assert adb.http("POST", "/v1/status", gone_token)[0] == 401
        assert adb.http("POST", "/v1/status", token)[0] == 200
    finally:
        adb.hook_then_die("repair")
    adb.hook("revoke", id=gone_id)  # the repair brought it back


@pytest.mark.parametrize("how", ["empty", "cut", "changed", "resealed", "lost_key", "no_expiry", "no_ended",
                                 "same_id", "same_subject", "same_client"])
def test_damaged_storage_lets_nobody_in_and_says_so(token, how):
    # "changed" is still valid json. "resealed" has a hash that is right, but not what the key has
    # encrypted; with "lost_key" the file is fine, and the key is gone. the last five are as the app
    # would write them, hash and all, but a client has no end, or does not say if it has ended, an approval and a denial have the
    # same id, or are about the same thing, or two clients have the same id. good files in the old format are there too, and must not be
    # used instead.
    client_token, client_id = _denied_client("damagedclient")
    adb.hook_then_die("damage", how=how)
    try:
        for t in (token, client_token):
            assert adb.http("POST", "/v1/status", t)[0] == 401
        # nothing is overwritten or deleted.
        assert adb.hook("storage") == _storage("UNREADABLE", old=True)
        _hook_fails_to_save("retry")
        assert adb.hook("storage")["problem"] == "UNREADABLE"
        adb.select_tab("clients")
        assert adb.find_scrolling("could not be read") is not None, "the ui does not say so"
    finally:
        adb.hook("repair")
        adb.hook("retry")  # reads it again
    assert adb.hook("storage") == _storage()
    assert adb.http("POST", "/v1/status", token)[0] == 200
    assert adb.rules(client_id) == [f"false launch {SETTINGS}"]
    adb.hook("revoke", id=client_id)


def test_storage_recovery_closes_pairing(token):
    before = _status(token)["tokens"]
    adb.hook_then_die("damage", how="cut")
    try:
        assert adb.hook("storage")["problem"] == "UNREADABLE"
        code = adb.start_pairing()
    finally:
        adb.hook("repair")
        adb.hook("retry")
    _assert_code_closed(token, code, before)


def test_other_token_expiring_preserves_pairing(token):
    other, client = _ask_client("expiring")
    try:
        adb.hook("expire", id=client, ms=-1)
        code = adb.start_pairing()
        assert adb.http("POST", "/v1/status", other)[0] == 401
        assert adb.http_pair(code)[0] == 200
    finally:
        adb.hook("revoke", id=client)


def test_damaged_storage_can_be_started_over(token):
    adb.hook_then_die("damage", how="cut")
    try:
        new_token, _ = _ask_client("firstclient")
        assert adb.hook("storage")["problem"] == ""
        adb.hook_then_die("unsaved")
        assert adb.http("POST", "/v1/status", new_token)[0] == 200
        assert adb.http("POST", "/v1/status", token)[0] == 401
        assert adb.hook("storage") == _storage(old=True)  # the old files were not used
    finally:
        adb.hook_then_die("repair")
    assert adb.http("POST", "/v1/status", token)[0] == 200


def test_unsaved_answer_is_shown_and_can_be_retried(token):
    # the file is in order, so only the record of the failure can show it.
    _, client_id = _ask_client("toldclient")
    result = adb.hook("offered", change="approve", id=client_id, target=SETTINGS, fails="PREPARE")
    assert result["unsaved"] is False and result["failures"] == 1, result
    adb.recreate()
    adb.select_tab("clients")
    assert adb.find_scrolling(f"allow assistant {client_id}") is not None, "the ui does not say so"
    button = adb.find_scrolling("save again")
    assert button is not None, "the ui does not offer to try again"
    adb.tap_node(button)
    time.sleep(1)
    assert adb.hook("unsaved") == SAVED
    assert adb.rules(client_id) == [f"true launch {SETTINGS}"]
    assert adb.node_with(adb.ui(), "save again") is None


def test_revoking_in_the_ui(token):
    # the ui saves off its main thread, and rebuilds the list once that is done.
    client_token, client_id = _ask_client("uiclient")
    adb.revoke_in_ui(client_id)
    time.sleep(1)
    assert adb.http("POST", "/v1/status", client_token)[0] == 401
    assert adb.node_with(adb.ui(), f"revoke {client_id}") is None
    assert adb.http("POST", "/v1/status", token)[0] == 200


def test_revoking_in_the_ui_does_not_wait_for_another_save(token):
    _, slow_id = _ask_client("slowclient")
    _, queued_id = _ask_client("queuedclient")
    _, grant_id = _ask_client("grantclient")
    gone_token, gone_id = _ask_client("goneclient")
    adb.hook("grant", id=grant_id, **{"class": "launch"}, target=SETTINGS, allow="true")
    rule_id = adb.hook("rules", id=grant_id)["ids"][0]
    adb.select_tab("clients")

    def tap(needle):
        node = adb.find_scrolling(needle)
        assert node is not None, f"not in the ui: {needle}"
        adb.tap_node(node)

    adb.hook("block_save", id=slow_id)
    try:
        # the ui's own background thread is now stuck too, behind that save.
        tap(f"mode {queued_id}")
        tap(f"revoke {rule_id}")
        assert adb.rules(grant_id) == []
        assert adb.http("POST", "/v1/status", gone_token)[0] == 200
        tap(f"revoke {gone_id}")
        assert adb.http("POST", "/v1/status", gone_token)[0] == 401
        # the control: what gives access does wait.
        assert adb.hook("mode", id=queued_id) == {"mode": "ask"}
    finally:
        blocked = adb.hook("release_save")["blocked"]
    assert blocked, "the save ended too early for this to show anything"
    time.sleep(2)
    # then everything is saved, in the end.
    assert adb.hook("unsaved") == SAVED
    adb.hook_then_die("unsaved")
    assert adb.http("POST", "/v1/status", gone_token)[0] == 401
    assert adb.rules(grant_id) == []
    for i in (slow_id, queued_id):
        assert adb.hook("mode", id=i) == {"mode": "allow_all"}


@pytest.mark.parametrize("later", ["nothing", "pairing", "home", "replaced"])
def test_delayed_legacy_token_does_not_replace_a_newer_credential(token, later):
    # a legacy token is revealed, but the disk takes its time. meanwhile the user starts
    # pairing, or leaves the app, or its activity is replaced. the token is saved in the end,
    # but may not be shown then, or be copied over the pairing code. "nothing" is the
    # control: the token is late, but still the latest.
    before = set(adb.hook("clients")["ids"])
    _, slow_id = _ask_client("slowclient")
    known = before | {slow_id}
    adb.select_tab("clients")
    adb.scroll_top()
    code = adb.tap_start_pairing()
    assert adb.hook("clipboard") == {"text": code}
    try:
        adb.hook("block_save", id=slow_id)
        try:
            adb.tap_node(adb.node_with(adb.ui(), "reveal legacy token"))
            if later == "pairing":
                code = adb.tap_start_pairing()
            elif later == "home":
                adb.shell("input", "keyevent", "KEYCODE_HOME")
                time.sleep(1)
            elif later == "replaced":
                adb.recreate()
            assert set(adb.hook("clients")["ids"]) == known  # not saved yet
            assert adb.shown_token() is None
        finally:
            blocked = adb.hook("release_save")["blocked"]
        assert blocked, "the save ended too early for this to show anything"
        time.sleep(2)
        assert len(set(adb.hook("clients")["ids"]) - known) == 1, "no token was made"
        if later in ("home", "replaced"):
            adb.select_tab("clients")  # in front again, which reading the clipboard needs
            adb.scroll_top()
        shown = adb.shown_token()
        if later == "nothing":
            assert shown is not None
            assert adb.hook("clipboard") == {"text": shown}
            assert adb.http("POST", "/v1/status", shown)[0] == 200
        else:
            assert shown is None
            assert adb.hook("clipboard") == {"text": code}
        if later == "pairing":
            assert adb.http_pair(code)[0] == 200
    finally:
        for i in set(adb.hook("clients")["ids"]) - before:
            adb.hook("revoke", id=i)


# ---- a launch is authorized as the app it starts ----

@pytest.fixture
def launcher(approval_on, token):
    """a client with a legacy allow for launching mimic. Approval is still required. our
    own ui is in front, so that settings shows only if something starts it."""
    client_token, client_id = _ask_client("launchclient")
    adb.hook("grant", id=client_id, **{"class": "launch"}, target=adb.PKG, allow="true")
    adb.shell("input", "keyevent", "KEYCODE_HOME")
    adb.launch()
    yield client_token, client_id
    adb.shell("input", "keyevent", "KEYCODE_HOME")


def _settings_component(token):
    s, b = _approved_http("POST", "/v1/packages", token, {"query": SETTINGS})
    assert s == 200 and b["ok"], b
    return next(e["component"] for e in b["data"] if e["package"] == SETTINGS)


def _settings_in_front():
    time.sleep(1.5)
    return SETTINGS in adb.top_activity()


def _launch_approved(client_token, args):
    """launch what has to be approved, and approve it; returns (the prompt's ui, the answer)."""
    conn = adb.connect(adb.post_bytes("/v1/launch", client_token, args))
    allow = adb.wait_prompt()
    shown = adb.prompt_ui()
    adb.tap_node(allow)
    return shown, adb.drain(conn)


@pytest.mark.parametrize("approval", [True, False], ids=["approval", "no_approval"])
def test_launch_shows_destination_and_is_never_remembered(launcher, approval):
    # Legacy allow and preference values cannot bypass consent.
    client_token, client_id = launcher
    adb.hook("set_mode", id=client_id, mode="allow_all")
    adb.set_approval(approval)
    try:
        # the end of a long uri counts too, and what would turn the text around is spelled out.
        uri = "https://example.com/" + "a" * 300 + "\u202eend"
        args = {"action": SETTINGS_ACTION, "uri": uri, "package": SETTINGS}
        for _ in range(2):  # again the second time
            shown, _answer = _launch_approved(client_token, args)
            for part in (SETTINGS_ACTION, "a" * 300 + "\\u202eend", f"package: {SETTINGS}"):
                assert adb.node_with(shown, part) is not None, f"not in the prompt: {part}"
            assert adb.node_with(shown, "remember for") is None
        assert adb.rules(client_id) == [f"true launch {adb.PKG}"]
        s, b = adb.http("POST", "/v1/launch", client_token, {**args, "uri": "https://example.com/" + "a" * 3000})
        assert s == 200 and b["ok"] is False and "too long" in b["error"], b
    finally:
        adb.set_approval(True)


def test_launch_by_package_starts_the_launcher_entry(launcher):
    # the debug build also has an activity of CATEGORY_INFO, which android's own
    # getLaunchIntentForPackage prefers.
    client_token, _ = launcher
    for category, name in (("INFO", "TestInfo"), ("LAUNCHER", "MainActivity")):
        found = adb.shell("cmd", "package", "resolve-activity", "--brief", "-a", "android.intent.action.MAIN",
                          "-c", f"android.intent.category.{category}", adb.PKG)
        assert name in found, found
    adb.shell("input", "keyevent", "KEYCODE_HOME")
    time.sleep(1)
    try:
        s, b = _approved_http("POST", "/v1/launch", client_token, {"package": adb.PKG})
        assert s == 200 and b["ok"], b
        time.sleep(1.5)
        assert "MainActivity" in adb.top_activity()
    finally:
        adb.recreate()  # TestInfo would stay on top of the ui


@pytest.mark.parametrize("allow_all", [False, True], ids=["ask", "allow_all"])
def test_launch_package_and_component_must_match(launcher, token, allow_all):
    # package names an app the client may launch, component another one.
    client_token, client_id = launcher
    if allow_all:
        adb.hook("set_mode", id=client_id, mode="allow_all")
    s, b = adb.http("POST", "/v1/launch", client_token,
                    {"package": adb.PKG, "component": _settings_component(token)})
    assert s == 200 and b["ok"] is False and "does not match" in b["error"], b
    assert not _settings_in_front()
    assert adb.prompt_allow() is None
    assert adb.rules(client_id) == [f"true launch {adb.PKG}"]


def test_launch_component_is_authorized_as_its_own_package(launcher, token):
    client_token, client_id = launcher
    request = adb.post_bytes("/v1/launch", client_token, {"component": _settings_component(token)})
    conn = adb.connect(request)
    allow = adb.wait_prompt()  # the grant for mimic does not cover it
    assert adb.node_with(adb.prompt_ui(), SETTINGS) is not None, "the prompt names another app"
    assert not _settings_in_front()
    adb.tap_node(allow)
    assert b'"launched":true' in adb.drain(conn)
    assert _settings_in_front()
    assert adb.rules(client_id) == [f"true launch {adb.PKG}"]


@pytest.mark.parametrize("form", ["package", "component", "both", "action", "action+package"])
@pytest.mark.parametrize("allow", [True, False], ids=["granted", "denied"])
def test_launch_every_form_goes_by_the_app_it_starts(launcher, token, form, allow):
    # A legacy allow still needs one-time consent. A denial wins immediately.
    client_token, client_id = launcher
    component = _settings_component(token)
    adb.hook("grant", id=client_id, **{"class": "launch"}, target=SETTINGS, allow="true" if allow else "false")
    args = {
        "package": {"package": SETTINGS},
        "component": {"component": component},
        "both": {"package": SETTINGS, "component": component},
        "action": {"action": SETTINGS_ACTION},
        "action+package": {"action": SETTINGS_ACTION, "package": SETTINGS},
    }[form]
    if allow:
        shown, answer = _launch_approved(client_token, args)
        assert adb.node_with(shown, SETTINGS_ACTION if form.startswith("action") else SETTINGS) is not None
        assert b'"launched":true' in answer, answer
        assert _settings_in_front()
        return
    s, b = adb.http("POST", "/v1/launch", client_token, args)
    assert s == 200 and b["ok"] is allow, b
    if not allow:
        assert "permission_denied" in b["error"] and SETTINGS in b["error"], b
    assert _settings_in_front() is allow


@pytest.mark.parametrize("args", [{"action": SETTINGS_ACTION}, {"uri": "https://example.com"}],
                         ids=["action", "uri"])
def test_launch_stays_in_the_package_it_names(launcher, args):
    # the client may launch mimic, which handles neither: another app that does must not
    # start instead.
    client_token, _ = launcher
    _, answer = _launch_approved(client_token, {**args, "package": adb.PKG})
    assert b"launch failed" in answer, answer
    time.sleep(1.5)
    assert adb.PKG in adb.top_activity()


def test_launch_target_is_not_a_wildcard(launcher):
    # "*" is how a grant for every app is stored.
    client_token, client_id = launcher
    for args in ({"package": "*"}, {"component": "*/x"}):
        s, b = adb.http("POST", "/v1/launch", client_token, args)
        assert s == 200 and b["ok"] is False and "bad package" in b["error"], b
    assert adb.rules(client_id) == [f"true launch {adb.PKG}"]


CHOOSE_ACTION = f"{adb.PKG}.test.CHOOSE"  # two activities in the debug build


def test_launch_refuses_what_android_would_ask_the_user_to_choose(launcher):
    # android would start its chooser, from which any of the matches could follow. the
    # client may launch anything, so only the refusal stops it.
    client_token, client_id = launcher
    adb.hook("set_mode", id=client_id, mode="allow_all")
    s, b = _approved_http("POST", "/v1/launch", client_token, {"action": CHOOSE_ACTION})
    assert s == 200 and b["ok"] is False and "no single app" in b["error"], b
    time.sleep(1.5)
    top = adb.top_activity()
    assert "MainActivity" in top, top  # neither the chooser nor a match
    assert adb.prompt_allow() is None
    assert adb.rules(client_id) == [f"true launch {adb.PKG}"]
    # the control: named, one of the two does start.
    try:
        _, answer = _launch_approved(client_token, {"component": f"{adb.PKG}/{adb.CLASSES}.TestChoiceA"})
        assert b'"launched":true' in answer, answer
        time.sleep(1.5)
        assert "TestChoiceA" in adb.top_activity()
    finally:
        adb.recreate()  # it shares mimic's task, and would stay on top of its ui


# ---- a command on the screen is for the app it was authorized for ----

FRONT_CHANGED = "refused: the app in front changed; look at the screen again"


@pytest.mark.parametrize("command", ["SCREENSHOT", "TAP", "SCROLL", "GLOBAL"])
def test_command_is_refused_once_another_app_is_in_front(token, command):
    # Consent binds the command to the app that was shown.
    _, client_id = _ask_client("latefrontclient")
    adb.hook("set_mode", id=client_id, mode="allow_all")
    _settings_main()
    result = _approve_once(adb.hook, "late_front", command=command, id=client_id)
    assert result == {"admitted": True, "ok": False, "error": FRONT_CHANGED}, result
    adb.hook("revoke", id=client_id)


def test_wait_ends_when_another_app_comes_to_the_front(token):
    _settings_main()
    conn = adb.connect(adb.post_bytes("/v1/wait", token, {"query": "zzznope999", "timeout": 15}))
    adb.tap_node(adb.wait_prompt())
    time.sleep(1.5)
    adb.shell("input", "keyevent", "KEYCODE_HOME")
    t0 = time.monotonic()
    assert FRONT_CHANGED.encode() in adb.drain(conn)
    assert time.monotonic() - t0 < 5  # long before the timeout


@pytest.mark.parametrize("leave", [True, False], ids=["left", "control"])
def test_approval_is_for_the_app_that_was_in_front(approval_on, token, leave):
    # the app under the prompt changes before the user answers.
    client_token, client_id = _ask_client("frontclient")
    _settings_main()
    conn = adb.connect(adb.post_bytes("/v1/dump", client_token, {}))
    adb.wait_prompt()
    if leave:
        adb.shell("input", "keyevent", "KEYCODE_HOME")
        time.sleep(1.5)
    adb.tap_node(adb.wait_prompt())
    answer = adb.drain(conn)
    assert (b"paused or approval expired" in answer) is leave, answer
    assert (b'"ok":true' in answer) is not leave, answer
    adb.hook("revoke", id=client_id)
    adb.shell("input", "keyevent", "KEYCODE_HOME")


# ---- prompts and what they come up over ----

OWN_SCREEN = "refused: only the user can operate Phone MCP's own screen"


def test_prompt_does_not_come_up_under_a_gesture(token):
    # another request's prompt, exactly between the checks of a tap and its dispatch.
    _settings_main()
    assert adb.hook("gesture_meets_prompt") == {"waited": True, "performed": True, "after": OWN_SCREEN}


BUSY = "permission_required: the device is busy with another request, so the user was not asked; run this again"


@pytest.mark.parametrize("ms, interrupt", [(4000, False), (2000, True)], ids=["long", "interrupted"])
def test_prompt_waits_until_a_gesture_has_ended(token, ms, interrupt):
    # an interrupt, as from a revocation, ends the request but not the gesture.
    _settings_main()
    result = adb.hook("gesture_runs_on", ms=ms, interrupt="true" if interrupt else "false")
    assert result == {"performed": True, "kept": interrupt, "early": False}


def test_no_prompt_while_it_is_unknown_whether_a_gesture_has_ended(token):
    # the wait for android's word timed out. once it comes, all is well again. until then the
    # session controls must not change under the finger either.
    _settings_main()
    assert adb.hook("gesture_unreported") == {
        "performed": False, "refused": BUSY, "reshaped": False, "reshaped_after": True, "asked": True}


def test_no_prompt_while_a_scroll_has_not_been_lifted(token):
    # the drag was completed, but the hold that lifts the finger could not be dispatched. a
    # later gesture ends it.
    _settings_main()
    assert adb.hook("scroll_not_lifted") == {
        "performed": False, "refused": BUSY, "kept": True, "reshaped": False, "tapped": True, "asked": True}


def test_intent_in_line_behind_a_prompt_gives_up_in_time(approval_on, token):
    first_token, first_id = _ask_client("firstclient")
    second_token, second_id = _ask_client("secondclient")
    first = adb.connect(adb.post_bytes("/v1/packages", first_token, {}))
    adb.wait_prompt()
    t0 = time.monotonic()
    resp = adb.broadcast("PACKAGES", token=second_token)
    assert time.monotonic() - t0 < 10  # the broadcast window
    assert resp == {"ok": False, "error": BUSY}, resp
    # the first one's prompt is still there, and the other's never comes.
    adb.tap_node(adb.wait_prompt())
    assert b'"ok":true' in adb.drain(first)
    time.sleep(1)
    assert adb.prompt_allow() is None
    adb.hook("revoke", id=first_id)
    adb.hook("revoke", id=second_id)


def test_prompt_is_not_taken_for_mimics_own_screen(approval_on, token):
    first_token, first_id = _ask_client("firstclient")
    second_token, second_id = _ask_client("secondclient")
    _settings_main()
    first = adb.connect(adb.post_bytes("/v1/packages", first_token, {}))
    adb.wait_prompt()
    time.sleep(1)  # uiautomator suspends the accessibility service
    # one that would be asked about, and one that may do anything.
    for client in (second_token, token):
        for cmd, args in (("dump", {}), ("screenshot", {}), ("tap", {"x": 10, "y": 10})):
            s, b = adb.http("POST", f"/v1/{cmd}", client, args)
            assert s == 200 and b == {"ok": False, "error": OWN_SCREEN}, (cmd, b)
    adb.tap_node(adb.wait_prompt())
    assert b'"ok":true' in adb.drain(first)
    time.sleep(1)
    assert adb.prompt_allow() is None  # nothing was left in line
    assert adb.rules(second_id) == []
    adb.hook("revoke", id=first_id)
    adb.hook("revoke", id=second_id)
    adb.shell("input", "keyevent", "KEYCODE_HOME")


def test_shown_credential_is_masked(token):
    code = adb.start_pairing()
    time.sleep(1)
    for action in ("dump", "wait", "scroll", "screenshot"):
        status, result = adb.http("POST", f"/v1/{action}", token, {"query": "creds", "direction": "down"})
        assert status == 200 and not result["ok"] and "own screen" in result["error"]
        assert code not in str(result) and adb.prompt_allow() is None
    s, b = adb.http_pair(code, "maskclient")
    assert s == 200, b
    adb.hook("revoke", id=b["data"]["id"])


def test_gesture_looks_again_right_before_it_is_dispatched(token):
    # the app is left at that same point.
    _settings_main()
    assert adb.hook("gesture_meets_home") == {"left": True, "result": FRONT_CHANGED}


@pytest.mark.parametrize("session", [True, False], ids=["session", "once"])
def test_waiting_prompt_does_not_interrupt_an_approved_command(approval_on, token, session):
    first_token, first_id = _ask_client("firstclient")
    second_token, second_id = _ask_client("secondclient")
    _settings_main()
    first = adb.connect(adb.post_bytes("/v1/wait", first_token, {"query": "zzznope999", "timeout": 4}))
    adb.wait_prompt()
    second = adb.connect(adb.post_bytes("/v1/packages", second_token, {}))
    time.sleep(1)  # let it get in line
    adb.tap_node(_prompt_button("session" if session else "allow"))
    # it runs for its whole time. the other prompt would put mimic in front, and end it. do
    # not look at the ui meanwhile: uiautomator suspends the accessibility service.
    answer = adb.drain(first)
    assert b"not found within" in answer, answer
    assert adb.rules(first_id) == []
    # then it is the other one's turn.
    adb.tap_node(adb.wait_prompt())
    answer = adb.drain(second)
    assert b'"ok":true' in answer, answer
    adb.hook("revoke", id=first_id)
    adb.hook("revoke", id=second_id)
    adb.shell("input", "keyevent", "KEYCODE_HOME")


# ---- the blocklist, and password fields ----

SEEDED = "com.x8bit.bitwarden"  # need not be installed

ON_SCREEN = [("dump", {}), ("find", {"query": "a"}), ("wait", {"query": "a", "timeout": 2}), ("screenshot", {}),
             ("tap", {"x": 10, "y": 10}), ("long_press", {"x": 10, "y": 10}),
             ("swipe", {"x": 10, "y": 10, "x2": 10, "y2": 20}), ("click", {"by": "text", "query": "a"}),
             ("set_text", {"text": "a"}), ("scroll", {"direction": "down"}), ("global", {"nav": "back"})]


@pytest.fixture
def settings_unblocked(token):
    """leaves settings off the blocklist, whatever the test did."""
    yield
    adb.hook("unblock", package=SETTINGS)
    adb.shell("input", "keyevent", "KEYCODE_HOME")


@pytest.mark.parametrize("approval", [True, False], ids=["approval", "no_approval"])
def test_blocked_app_is_out_of_reach(settings_unblocked, token, approval):
    # the session's client may do anything, and has a grant for this app besides.
    client_token, client_id = _ask_client("blockedclient")
    adb.hook("set_mode", id=client_id, mode="allow_all")
    for cls in ("read", "interact", "type", "launch", "screenshot"):
        adb.hook("grant", id=client_id, **{"class": cls}, target=SETTINGS, allow="true")
    adb.set_approval(approval)
    try:
        _settings_main()
        s, b = _approved_http("POST", "/v1/dump", client_token, {})
        assert s == 200 and b["ok"], b  # the control
        adb.hook("block", package=SETTINGS)
        refused = {"ok": False, "error": "blocked"}  # and nothing else
        for cmd, args in ON_SCREEN:
            assert adb.http("POST", f"/v1/{cmd}", client_token, args) == (200, refused), cmd
        r = adb.mcp(client_token, "tools/call", {"name": "mimic_dump"})[1]["result"]
        assert r["isError"] is True and r["content"][0]["text"] == "blocked", r
        assert adb.broadcast("DUMP", token=client_token) == refused
        adb.shell("input", "keyevent", "KEYCODE_HOME")
        time.sleep(1)
        for args in ({"package": SETTINGS}, {"component": f"{SETTINGS}/.Settings"}, {"action": SETTINGS_ACTION}):
            assert adb.http("POST", "/v1/launch", client_token, args) == (200, refused), args
        assert not _settings_in_front()
    finally:
        adb.set_approval(True)
        adb.hook("revoke", id=client_id)


@pytest.mark.parametrize("length", [10, 3000], ids=["short", "too_long"])
def test_blocked_app_is_refused_before_its_intent_is_looked_at(token, length):
    # "too long to show" would tell it from an app that is not blocked.
    uri = "https://example.com/" + "a" * length
    s, b = adb.http("POST", "/v1/launch", token, {"uri": uri, "package": SEEDED})
    assert s == 200 and b == {"ok": False, "error": "blocked"}, b


@pytest.mark.emulator_smoke
def test_seeded_app_is_blocked_without_a_prompt_or_a_hint(approval_on, token):
    # not even that it is not installed, which any other package gets to hear.
    client_token, client_id = _ask_client("seedclient")
    s, b = adb.http("POST", "/v1/launch", client_token, {"package": SEEDED})
    assert s == 200 and b == {"ok": False, "error": "blocked"}, b
    assert adb.prompt_allow() is None
    adb.hook("revoke", id=client_id)


@pytest.mark.parametrize("command", ["DUMP", "SCREENSHOT", "TAP", "SCROLL", "GLOBAL"])
def test_blocked_after_admission_is_still_refused(settings_unblocked, token, command):
    # the command was admitted while settings was allowed. what counts is the moment it acts.
    _, client_id = _ask_client("lateblockclient")
    adb.hook("set_mode", id=client_id, mode="allow_all")
    _settings_main()
    # Even a dump that already read the root must discard its response.
    result = _approve_once(adb.hook, "late_block", command=command, package=SETTINGS, id=client_id)
    assert result["admitted"] is True, result
    assert not result["ok"] and result["error"] in ("blocked", "paused or approval expired"), result
    adb.hook("revoke", id=client_id)


def test_blocked_app_cannot_be_opened_from_the_launcher(settings_unblocked, token):
    # an icon is no launch of ours. it goes by its name.
    adb.shell("input", "keyevent", "KEYCODE_HOME")
    time.sleep(1)
    w, h = adb.screen_size()
    adb.shell("input", "swipe", str(w // 2), str(int(h * 0.8)), str(w // 2), str(int(h * 0.2)), "200")  # all apps
    time.sleep(1.5)
    query = {"by": "text", "query": "Settings", "match": "exact"}
    s, b = _approved_http("POST", "/v1/find", token, dict(query, filter="visible"))
    if not (b["ok"] and b["data"]):
        pytest.skip("no settings icon on screen")
    x, y = b["data"][0]["center"]
    adb.hook("block", package=SETTINGS)
    refused = {"ok": False, "error": "blocked"}
    assert _approved_http("POST", "/v1/click", token, query) == (200, {"ok": False, "error": "cannot verify target"})
    assert adb.http("POST", "/v1/tap", token, {"x": x, "y": y}) == (200, refused)
    assert not _settings_in_front()
    # the control: it does open once it is not blocked.
    adb.hook("unblock", package=SETTINGS)
    s, b = _approved_http("POST", "/v1/click", token, query)
    assert s == 200 and b["ok"], b
    assert _settings_in_front()


def test_blocklist_changes_survive_a_crash_and_revoke_all_keeps_them(settings_unblocked, token):
    blocked = lambda pkg: adb.hook("blocked", package=pkg)["blocked"]
    assert blocked(SEEDED) and not blocked(SETTINGS)
    try:
        adb.hook_then_die("block", package=SETTINGS)
        assert blocked(SETTINGS)
        # unblocking that cannot be saved is not in force.
        _hook_fails_to_save("unblock", package=SEEDED, fails="PREPARE")
        assert blocked(SEEDED)
        adb.hook_then_die("unblock", package=SEEDED)
        assert not blocked(SEEDED) and blocked(SETTINGS)
        # "old_format" keeps a copy of the file, so the session's client comes back.
        adb.hook_then_die("old_format", how="whole", beside="true")
        try:
            adb.hook_then_die("clear")
            assert adb.http("POST", "/v1/status", token)[0] == 401
            assert not blocked(SEEDED) and blocked(SETTINGS)
        finally:
            adb.hook_then_die("repair")
    finally:
        adb.hook("block", package=SEEDED)
    assert blocked(SEEDED)


def test_unblocking_in_the_ui_needs_a_confirmation(token):
    adb.select_tab("blocked")
    adb.tap_node(adb.find_scrolling(f"unblock {SEEDED}"))
    assert adb.node_with(adb.ui(), "blocked by default") is not None, "no warning"
    adb.tap_node(adb.node_with(adb.ui(), "keep blocked"))
    assert adb.hook("blocked", package=SEEDED) == {"blocked": True}


def test_clients_cannot_operate_mimics_own_screen(token):
    # or they could take an app off the blocklist there.
    adb.select_tab("blocked")
    for cmd, args in (("tap", {"x": 10, "y": 10}), ("click", {"by": "text", "query": "unblock"}),
                      ("scroll", {"direction": "down"})):
        s, b = adb.http("POST", f"/v1/{cmd}", token, args)
        assert s == 200 and b["ok"] is False and "own screen" in b["error"], (cmd, b)


# android's InputType: a class and a variation.
@pytest.mark.parametrize("kind, password", [(0x81, "true"), (0x81, "false"), (0xE1, "false"), (0x91, "false"),
                                            (0x12, "false"), (0, "true")],
                         ids=["password", "shown", "web", "visible", "pin", "flag_only"])
def test_password_field_is_masked(token, kind, password):
    result = adb.hook("redacted", type=kind, password=password, editable="false")
    assert result["neutral"] is True, result
    for out in result["outputs"]:
        assert "hunter2" not in out and "[password]" in out, out
    assert result["found"] == 0 and result["shows"] is True, result
    assert result["typed"] == "refused: password field", result


def test_plain_noneditable_is_not_masked(token):
    # the control for the test above.
    result = adb.hook("redacted", type=0x1, password="false", editable="false")
    assert result["neutral"] is False, result
    assert all("hunter2" in out for out in result["outputs"]), result
    assert result["found"] == 2 and result["shows"] is False, result
    assert result["typed"] != "refused: password field", result


def test_plain_editable_needs_context(token):
    result = adb.hook("redacted", type=0x1, password="false", editable="true")
    assert result["neutral"] is False and result["spanish"] is True, result
    # The same editable without any connection must fail closed.
    assert all("hunter2" not in out and "[password]" in out for out in result["outputs"]), result
    assert result["found"] == 0 and result["shows"] is True, result
    assert result["typed"] == "refused: password field", result


# ---- the audit log ----

AUDIT_ERROR = "audit_unavailable: the device could not record this command, so it was not run"


def _audit():
    """the newest entries, oldest first, and the state of the whole log."""
    view = adb.hook("audit")
    return [json.loads(line.split(" ", 1)[1]) for line in view["lines"]], view


def _since(n):
    entries, view = _audit()
    assert view["problem"] == "", view
    return [e for e in entries if e["n"] > n]


@pytest.fixture
def audit(token):
    """a new log, so that nothing of an earlier test is in it, and one after the test too."""
    adb.hook("clear_audit")
    yield
    adb.hook("break_audit", value="false")
    adb.hook("clear_audit")


def test_audit_log_has_what_was_decided_and_nothing_secret(audit, approval_on, token):
    code = adb.start_pairing()
    wrong = _wrong_code(code)
    assert adb.http_pair(wrong, "wrongclient")[0] == 401
    s, b = adb.http_pair(code, "auditclient")
    assert s == 200, b
    client_token, client_id = b["data"]["token"], b["data"]["id"]
    adb.http("POST", "/v1/status", client_token)
    adb.hook("grant", id=client_id, **{"class": "type"}, target=adb.PKG, allow="false")
    adb.launch()
    time.sleep(1)  # uiautomator suspends the accessibility service
    adb.http("POST", "/v1/set_text", client_token, {"text": "typedsecret", "query": "querysecret"})
    adb.http("POST", "/v1/launch", client_token, {"package": SEEDED})
    adb.http("POST", "/v1/nosuch%20thing", client_token, {})
    adb.hook("set_mode", id=client_id, mode="allow_all")
    assert _mcp_call(client_token, "mimic_packages")["isError"] is not True
    assert adb.mcp(client_token, "tools/call", {"name": "mimic_nosuch"})[1]["error"]["code"] == -32602
    assert _approve_once(adb.broadcast, "PACKAGES", token=client_token)["ok"]
    adb.hook("block", package="com.example.audited")
    adb.hook("unblock", package="com.example.audited")
    adb.hook("revoke", id=client_id)
    entries, view = _audit()
    assert view["problem"] == "" and [e["n"] for e in entries] == list(range(1, view["last"] + 1)), view
    kinds = [e["k"] for e in entries]
    for kind in ("pairing_opened", "pairing_refused", "client_added", "rule_added", "mode_changed", "app_blocked",
                 "app_unblocked", "client_revoked"):
        assert kinds.count(kind) == 1, (kind, kinds)
    commands = [(e["via"], e["cmd"], e.get("class"), e.get("target"), e["outcome"]) for e in entries
                if e["k"] == "command" and e["client"] == client_id]
    assert commands == [
        ("http", "STATUS", None, None, "exempt"),
        ("http", "SET_TEXT", "type", adb.PKG, "refused"),
        ("http", "LAUNCH", "launch", SEEDED, "blocked"),
        ("http", "unknown", None, None, "invalid"),
        ("mcp", "PACKAGES", "packages", "*", "approved"),
        ("mcp", "unknown", None, None, "invalid"),
        ("intents", "PACKAGES", "packages", "*", "approved"),
    ]
    assert [e["why"] for e in entries if e["k"] == "pairing_closed"] == ["code_used"]
    requests = [e["request"] for e in entries if e["k"] == "command"]
    assert len(set(requests)) == len(requests), requests
    assert all(e["label"] == "auditclient" and e["t"] > 0 for e in entries if e.get("client") == client_id)
    for secret in (code, wrong, client_token, token, "typedsecret", "querysecret", "nosuch"):
        assert not any(secret in line for line in view["lines"]), secret


def test_audit_log_has_the_users_answers(audit, approval_on, token):
    client_token, client_id = _ask_client("answerclient")
    conn = adb.connect(adb.post_bytes("/v1/packages", client_token, {}))
    adb.tap_node(adb.wait_prompt())
    assert b'"ok":true' in adb.drain(conn)
    entries = _since(0)
    asked = [(e["outcome"], e["scope"]) for e in entries if e["k"] == "command" and e["client"] == client_id]
    assert asked == [("approved", "once")], entries
    rule = [e for e in entries if e["k"] == "rule_added"]
    assert rule == [], entries
    adb.hook("revoke", id=client_id)


def test_mcp_approval_denial(approval_on, token):
    client_token, client_id = _ask_client("mcpdenial")
    try:
        call = {"jsonrpc": "2.0", "id": 7, "method": "tools/call", "params": {"name": "mimic_packages"}}
        conn = adb.connect(adb.post_bytes("/mcp", client_token, call))
        adb.wait_prompt()
        adb.tap_node(_button("Don't allow"))
        reply = json.loads(adb.drain(conn).split(b"\r\n\r\n", 1)[1])
        assert reply["id"] == 7 and "error" not in reply
        assert reply["result"]["isError"] is True
        assert "permission_denied" in reply["result"]["content"][0]["text"]
    finally:
        adb.hook("revoke", id=client_id)


def test_audit_log_has_the_users_denial(audit, approval_on, token):
    client_token, client_id = _ask_client("refusedclient")
    conn = adb.connect(adb.post_bytes("/v1/packages", client_token, {}))
    adb.wait_prompt()
    adb.tap_node(_button("Don't allow"))
    assert b"permission_denied" in adb.drain(conn)
    entries = [e for e in _since(0) if e.get("client") == client_id and e["k"] in ("command", "rule_added")]
    assert [(e["k"], e.get("outcome") or e["answer"]) for e in entries] == [
        ("command", "user_denied")], entries
    adb.hook("revoke", id=client_id)


def test_denial_applies_once_and_does_not_create_a_rule(audit, approval_on, token):
    client, identity = _ask_client("denyclient")
    try:
        for _ in range(2):
            conn = adb.connect(adb.post_bytes("/v1/packages", client, {}))
            adb.wait_prompt()
            adb.tap_node(_button("Don't allow"))
            assert b"permission_denied" in adb.drain(conn)
            assert adb.rules(identity) == []
    finally:
        adb.hook("revoke", id=identity)


@pytest.mark.parametrize("expires", [True, False], ids=["expires", "control"])
def test_approval_whose_command_is_too_late_is_not_remembered(audit, approval_on, token, expires):
    _, client_id = _ask_client("lateclient")
    with ThreadPoolExecutor(1) as pool:
        asked = pool.submit(adb.hook, "late_approval", id=client_id, command="PACKAGES",
                            **({"left": 0} if expires else {}))
        adb.tap_node(adb.wait_prompt())
        result = asked.result()
    # the approval was in the log in time, whatever came after that.
    late = "too little time is left to run this; run it again, or use http"
    assert result == {"logged": True, "ok": not expires, "error": late if expires else "", "failures": 0}, result
    granted = []
    assert adb.rules(client_id) == granted
    entries = [e for e in _since(0) if e.get("client") == client_id]
    outcomes = [e["outcome"] for e in entries if e["k"] == "command"]
    assert outcomes == (["approved", "expired"] if expires else ["approved"]), entries
    assert len([e for e in entries if e["k"] == "rule_added"]) == len(granted), entries
    # nor does it come later.
    adb.hook_then_die("audit")
    assert adb.rules(client_id) == granted
    adb.hook("revoke", id=client_id)


LATE_GESTURES = {
    "tap": {"command": "TAP", "x": 10, "y": 10},
    "long_press": {"command": "LONG_PRESS", "x": 10, "y": 10},
    "swipe": {"command": "SWIPE", "x": 10, "y": 10, "x2": 10, "y2": 10},
    "click_coords": {"command": "CLICK", "x": 10, "y": 10},
    "scroll": {"command": "SCROLL", "direction": "down"},
    "scroll_query": {"command": "SCROLL", "direction": "down", "query": "zzznope999"},
    # the timeout is over first, as when it was cut to the time left.
    "scroll_timeout": {"command": "SCROLL", "direction": "down", "query": "zzznope999", "timeout": 0},
}


def _late_gesture(client_id, args, left):
    """approve a command once, and have it admitted with `left` ms to go (None: at once)."""
    _settings_main()
    with ThreadPoolExecutor(1) as pool:
        asked = pool.submit(adb.hook, "late_approval", id=client_id, **args, **({} if left is None else {"left": left}))
        adb.tap_node(adb.wait_prompt())
        result = asked.result()
    assert result["logged"] is True and result["failures"] == 0, result
    return result


def _command_entries(client_id):
    return [e for e in _since(0) if e["k"] == "command" and e["client"] == client_id]


@pytest.mark.parametrize("gesture", LATE_GESTURES)
def test_approval_whose_gesture_does_not_fit_is_not_remembered(audit, approval_on, token, gesture):
    # there is time to start the command, but not for a gesture and the 3 s after it.
    _, client_id = _ask_client("lategesture")
    result = _late_gesture(client_id, LATE_GESTURES[gesture], left=2_000)
    assert result["ok"] is False and "time is left" in result["error"], result
    # the hook has tried to save again whatever had failed.
    assert adb.rules(client_id) == []
    entries = _command_entries(client_id)
    assert [e["outcome"] for e in entries] == ["approved", "expired"], entries
    assert len({e["request"] for e in entries}) == 1, entries
    assert not [e for e in _since(0) if e["k"] == "rule_added"]
    adb.hook_then_die("audit")
    assert adb.rules(client_id) == []
    assert not [e for e in _since(0) if e["k"] == "rule_added"]
    adb.hook("revoke", id=client_id)


@pytest.mark.parametrize("args, left", [
    (LATE_GESTURES["tap"], None),
    # some of these fit, but not all.
    ({"command": "SCROLL", "direction": "down", "steps": 30}, 6_000),
], ids=["in_time", "partial"])
def test_approved_gesture_is_one_time(audit, approval_on, token, args, left):
    _, client_id = _ask_client("intimegesture")
    result = _late_gesture(client_id, args, left)
    if left is None:
        assert result["ok"] is True, result
    else:
        assert " of 30 times" in result["error"] and "scrolled 0 of" not in result["error"], result
    granted = adb.rules(client_id)
    assert granted == []
    assert [e["outcome"] for e in _command_entries(client_id)] == ["approved"]
    adb.hook_then_die("audit")
    assert adb.rules(client_id) == granted
    adb.hook("revoke", id=client_id)


def test_allowed_gesture_that_does_not_fit_is_logged_as_expired(audit, approval_on, token):
    # Legacy allow_all still prompts.
    _, client_id = _ask_client("lateallowed")
    adb.hook("set_mode", id=client_id, mode="allow_all")
    _settings_main()
    result = _late_gesture(client_id, LATE_GESTURES["tap"], 2_000)
    assert result["logged"] is True and "time is left" in result["error"], result
    entries = _command_entries(client_id)
    assert [e["outcome"] for e in entries] == ["approved", "expired"], entries
    assert len({e["request"] for e in entries}) == 1, entries
    adb.hook("revoke", id=client_id)


def test_exports_that_hang_are_limited_and_hold_nothing_up(audit, token):
    assert adb.hook("audit_exports") == {
        "busy": True, "refused": 3, "saved": True, "opened": 2, "written": 2, "again": True}
    # those that were refused never got as far as to copy the log.
    assert [e["k"] for e in _since(0)].count("log_exported") == 3


def test_command_that_cannot_be_logged_does_not_run(audit, approval_on, token):
    client_token, client_id = _ask_client("unloggedclient")
    ask_token, ask_id = _ask_client("unloggedasker")
    adb.hook("set_mode", id=client_id, mode="allow_all")
    adb.launch()
    adb.hook("break_audit", value="true")
    refused = {"ok": False, "error": AUDIT_ERROR}
    assert _approved_http("POST", "/v1/launch", client_token, {"package": SETTINGS}) == (200, refused)
    assert not _settings_in_front()
    assert _approve_once(adb.broadcast, "PACKAGES", token=client_token) == refused
    r = _mcp_call(client_token, "mimic_packages")
    assert r["isError"] is True and r["content"][0]["text"] == AUDIT_ERROR, r
    # an approval does not help, and is not remembered.
    conn = adb.connect(adb.post_bytes("/v1/packages", ask_token, {}))
    adb.tap_node(adb.wait_prompt())
    assert AUDIT_ERROR.encode() in adb.drain(conn)
    assert adb.rules(ask_id) == []
    # what takes access away works all the same, and so does status.
    assert adb.http("POST", "/v1/status", client_token)[1]["ok"]
    adb.hook("revoke", id=client_id)
    assert adb.http("POST", "/v1/status", client_token)[0] == 401
    adb.hook("block", package="com.example.unlogged")
    assert adb.hook("blocked", package="com.example.unlogged") == {"blocked": True}
    adb.set_surface("intents", False)
    assert adb.broadcast("STATUS", token=token) is None
    adb.set_surface("intents", True)
    # once it can be written again, it says that something is missing.
    adb.hook("break_audit", value="false")
    assert _approved_http("POST", "/v1/packages", token, {})[1]["ok"]
    gaps = [e for e in _since(0) if e["k"] == "gap"]
    assert len(gaps) == 1 and gaps[0]["lost"] >= 7, gaps
    # the launch, the broadcast, the tool, and the approval; the rest happened all the same.
    assert gaps[0]["commands_not_run"] == 4 and gaps[0]["events"] == gaps[0]["lost"] - 4, gaps
    assert gaps[0]["uncertain"] is False, gaps
    adb.hook("unblock", package="com.example.unlogged")
    adb.hook("revoke", id=ask_id)


@pytest.mark.parametrize("how", ["changed", "removed", "shortened"])
def test_tampering_with_the_audit_log_shows(audit, token, how):
    # not status: the same of that is written only once a minute.
    _approved_http("POST", "/v1/packages", token, {})
    _approved_http("POST", "/v1/packages", token, {})
    before = _audit()[1]
    assert before["problem"] == "" and before["last"] >= 3, before
    adb.hook("damage_audit", how=how)
    assert _audit()[1]["problem"] != ""
    # nothing is added to it, so nothing runs.
    assert _approved_http("POST", "/v1/packages", token, {}) == (200, {"ok": False, "error": AUDIT_ERROR})
    # nor after a restart, until the user clears it. the new log says what became of the old.
    adb.hook_then_die("audit")
    assert _approved_http("POST", "/v1/packages", token, {})[1]["error"] == AUDIT_ERROR
    adb.hook("clear_audit")
    entries, view = _audit()
    assert view["problem"] == "" and entries[0]["k"] == "log_cleared" and entries[0]["old_state"] == "damaged", entries
    assert _approved_http("POST", "/v1/packages", token, {})[1]["ok"]


def test_unfinished_audit_entry_is_cut_off_and_on_record(audit, token):
    adb.http("POST", "/v1/status", token)
    adb.hook_then_die("damage_audit", how="unfinished")
    assert _approved_http("POST", "/v1/packages", token, {})[1]["ok"]
    assert [e["cut_bytes"] for e in _since(0) if e["k"] == "log_repaired"] == [len('0123 {"n":')]


def test_shortened_audit_log_is_noticed_by_the_next_command(audit, token):
    # nobody looks at it in between, and what is left of it is whole.
    for _ in range(2):
        _approved_http("POST", "/v1/packages", token, {})
    adb.hook("damage_audit", how="shortened")
    for _ in range(3):
        assert _approved_http("POST", "/v1/packages", token, {})[1]["error"] == AUDIT_ERROR
    adb.hook_then_die("audit")
    assert _audit()[1]["problem"] != ""


def test_access_given_right_before_a_crash_gets_into_the_audit_log(audit, token):
    _, client_id = _ask_client("journalclient")
    adb.hook_then_die("die_before_audit", id=client_id)
    assert adb.hook("mode", id=client_id) == {"mode": "allow_all"}
    adb.hook_then_die("audit")  # and only once, however often the app starts
    changes = [e for e in _since(0) if e["k"] == "mode_changed" and e["client"] == client_id]
    assert [(e["mode"], e.get("recovered")) for e in changes] == [("allow_all", True)], changes
    adb.hook("revoke", id=client_id)


def test_revocation_is_saved_while_the_audit_log_is_stuck(audit, token):
    client_token, client_id = _ask_client("stuckclient")
    adb.hook("stall_audit", ms=60_000)
    t0 = time.monotonic()
    adb.hook_then_die("revoke", id=client_id)
    assert time.monotonic() - t0 < 60, "the log was not stuck any more"
    assert adb.http("POST", "/v1/status", client_token)[0] == 401
    # the entry was not written before the app died, but it is not lost.
    gone = [e for e in _since(0) if e["k"] == "client_revoked" and e["client"] == client_id]
    assert [e.get("recovered") for e in gone] == [True], gone


def test_revocation_in_the_ui_is_saved_behind_a_change_whose_entry_is_stuck(audit, token):
    # the ui saves one change after the other. the first one here gives access, and its entry
    # cannot be written: that may not keep the revocation behind it from getting to disk.
    gone_token, gone_id = _ask_client("behindclient")
    _, first_id = _ask_client("firstclient")
    adb.select_tab("clients")
    # the one below first: when its row changes, the one above stays where it is.
    first = adb.find_scrolling(f"mode {first_id}")
    assert first is not None
    root = adb.ui()
    first, gone = adb.node_with(root, f"mode {first_id}"), adb.node_with(root, f"revoke {gone_id}")
    assert first is not None and gone is not None, "the two clients do not fit on the screen together"
    adb.hook("stall_audit", ms=60_000)
    t0 = time.monotonic()
    adb.tap_node(first)
    adb.tap_node(gone)
    assert adb.http("POST", "/v1/status", gone_token)[0] == 401  # in force at once
    # a save that waited for the log would have done so for 5 seconds.
    assert time.monotonic() - t0 < 4, "too slow to show anything"
    adb.hook_then_die("unsaved")
    assert time.monotonic() - t0 < 60, "the log was not stuck any more"
    assert adb.http("POST", "/v1/status", gone_token)[0] == 401
    assert adb.hook("mode", id=first_id) == {"mode": "allow_all"}
    entries = _since(0)
    for kind, client_id in (("mode_changed", first_id), ("client_revoked", gone_id)):
        found = [e.get("recovered") for e in entries if e["k"] == kind and e["client"] == client_id]
        assert found == [True], (kind, entries)
    adb.hook("revoke", id=first_id)


# a switch, what it is before, what it is turned to (more access), and how its entry says so.
SWITCHES = [
    ("intents", "false", "true", "surface", {"surface": "intents", "on": True}),
    ("http", "false", "true", "surface", {"surface": "http", "on": True}),
    ("mcp", "false", "true", "surface", {"surface": "mcp", "on": True}),
    ("all", "false", "true", "kill_switch", {"surfaces_on": True}),
    ("approval", "true", "false", "require_approval", {"on": False}),
    ("address", LOOPBACK, VPN_IP, "bind_address", {"address": VPN_IP}),
]


def _switched(kind, fields):
    return [e for e in _since(0) if e["k"] == kind and all(e.get(k) == v for k, v in fields.items())]


@pytest.fixture
def switches(token):
    """put them back as the session has them."""
    before = _status(token)["require_approval"]
    yield
    for name in ("intents", "http", "mcp"):
        adb.hook("switch", name=name, value="true")
    adb.hook("switch", name="approval", value="true" if before else "false")
    adb.hook("switch", name="address", value=LOOPBACK)
    adb.wait_http()
    adb.recreate()  # its switches show what they were when it was made


@pytest.mark.parametrize("name, before, after, kind, fields", SWITCHES, ids=[s[0] for s in SWITCHES])
def test_switch_turned_right_before_a_crash_gets_into_the_audit_log(
        audit, switches, token, name, before, after, kind, fields):
    adb.hook("switch", name=name, value=before)
    adb.hook("clear_audit")
    assert _switched(kind, fields) == []
    # the switch is on disk, and its entry is not, since the log is stuck.
    adb.hook("stall_audit", ms=60_000)
    t0 = time.monotonic()
    adb.hook_then_die("switch", name=name, value=after)
    assert time.monotonic() - t0 < 60, "the log was not stuck any more"
    found = _switched(kind, fields)
    assert [e.get("recovered") for e in found] == [True] and found[0]["made_at"] > 0, found
    # it did land, and the app says the same of the switches as they are now.
    status = _status(token)
    assert {"approval": not status["require_approval"], "address": status["bind_saved"] == VPN_IP,
            "all": status["http"] or status["mcp"] or status["intents"]}.get(name, status.get(name)) is True, status
    # and it is there only once, however often the app starts.
    adb.hook_then_die("audit")
    assert len(_switched(kind, fields)) == 1


def test_switch_that_was_logged_before_a_crash_is_not_logged_again(audit, switches, token):
    adb.hook("switch", name="approval", value="true")
    adb.hook("clear_audit")
    adb.hook("switch", name="approval", value="false")
    assert len(_switched("require_approval", {"on": False})) == 1
    # the entry is written, and the record of it is still there.
    assert adb.hook("journals")["switches"] == ["require_approval"]
    adb.hook_then_die("audit")
    found = _switched("require_approval", {"on": False})
    assert len(found) == 1 and "recovered" not in found[0], found
    time.sleep(1)
    assert adb.hook("journals")["switches"] == []


def test_cleared_audit_entries_do_not_come_back(audit, switches, token):
    _, client_id = _ask_client("clearedclient")
    adb.hook("set_mode", id=client_id, mode="allow_all")
    adb.hook("switch", name="approval", value="true")
    adb.hook("switch", name="approval", value="false")
    # both journals have something in them that is in the log too.
    before = adb.hook("journals")
    assert "mode_changed" in before["clients"] and "require_approval" in before["switches"], before
    adb.hook("clear_audit")
    assert adb.hook("journals") == {"clients": [], "switches": []}
    # nothing is saved in between.
    adb.hook_then_die("audit")
    kinds = [e["k"] for e in _since(0)]
    assert kinds[0] == "log_cleared" and not {"client_added", "mode_changed", "require_approval"} & set(kinds), kinds
    adb.hook("revoke", id=client_id)


def test_cleared_audit_entries_do_not_come_back_after_a_crash_in_clearing(audit, switches, token):
    _, client_id = _ask_client("cutclearclient")
    adb.hook("switch", name="approval", value="true")
    adb.hook("switch", name="approval", value="false")
    adb.hook("set_mode", id=client_id, mode="allow_all")
    # the new log counts by then, but nothing has been taken out of the journals.
    adb.hook_then_die("die_in_clear")
    entries = _since(0)
    kinds = [e["k"] for e in entries]
    assert kinds[0] == "log_cleared" and entries[0]["retired"], entries[0]
    assert not {"client_added", "mode_changed", "require_approval"} & set(kinds), kinds
    # what comes after is logged as ever, also over a crash.
    adb.hook("set_mode", id=client_id, mode="ask")
    adb.hook_then_die("die_before_audit", id=client_id)
    changes = [(e["mode"], e.get("recovered")) for e in _since(0) if e["k"] == "mode_changed"]
    assert changes == [("ask", None), ("allow_all", True)], changes
    adb.hook("revoke", id=client_id)


OLD_KINDS = {"client_added", "mode_changed", "require_approval"}


def _journaled(label):
    """make changes that are in both journals and in the log; returns the client's id."""
    _, client_id = _ask_client(label)
    adb.hook("switch", name="approval", value="true")
    adb.hook("switch", name="approval", value="false")
    adb.hook("set_mode", id=client_id, mode="allow_all")
    before = adb.hook("journals")
    assert "mode_changed" in before["clients"] and "require_approval" in before["switches"], before
    return client_id


def test_clearing_the_audit_log_waits_for_the_journals_of_a_start(audit, switches, token):
    client_id = _journaled("startclient")
    # what is in the journals reaches the log only after it was asked to clear itself.
    assert adb.hook("clear_during_start") == {"waited": True}
    kinds = [e["k"] for e in _since(0)]
    assert kinds[0] == "log_cleared" and not OLD_KINDS & set(kinds), kinds
    assert adb.hook("journals") == {"clients": [], "switches": []}
    adb.hook_then_die("audit")
    kinds = [e["k"] for e in _since(0)]
    assert not OLD_KINDS & set(kinds), kinds
    adb.hook("revoke", id=client_id)


def _turn_over():
    """drop all that is in the log by now, to make room for other entries."""
    last = _audit()[1]["last"]
    view = adb.hook("turn_over_audit")
    assert view["problem"] == "" and view["dropped"] >= last, (last, view)


def test_logged_changes_are_not_recovered_once_their_entries_were_dropped(audit, switches, token):
    client_id = _journaled("droppedclient")
    _turn_over()
    try:
        # the clients' journal cannot be cleaned, so this start and the next go by the log alone.
        adb.hook("break_storage", value="true")
        for _ in range(2):
            assert "mode_changed" in adb.hook("journals")["clients"]
            adb.hook_then_die("audit")
            entries = _since(0)
            assert not OLD_KINDS & {e["k"] for e in entries}, entries
            _turn_over()
    finally:
        adb.hook("break_storage", value="false")
    # now it can, and the log does not have to remember them any longer.
    adb.hook_then_die("audit")
    time.sleep(1)
    assert adb.hook("journals") == {"clients": [], "switches": []}
    _turn_over()
    kept = [e["kept"] for e in _since(0) if e["k"] == "log_segment" and "kept" in e]
    assert kept == [], kept
    adb.hook("revoke", id=client_id)


def test_lost_change_is_still_recovered_once_after_the_audit_log_turned_over(audit, token):
    # the control for the test above: what the log never had is not taken for dropped.
    _, client_id = _ask_client("lostclient")
    adb.hook("break_audit", value="true")
    adb.hook("set_mode", id=client_id, mode="allow_all")
    adb.hook("break_audit", value="false")
    _turn_over()
    for _ in range(2):
        adb.hook_then_die("audit")
        changes = [(e["mode"], e.get("recovered")) for e in _since(0) if e["k"] == "mode_changed"]
        assert changes == [("allow_all", True)], changes
    adb.hook("revoke", id=client_id)


def test_changes_from_before_an_unfinished_clear_do_not_come_back_after_rotation(audit, switches, token):
    client_id = _journaled("unfinishedclient")
    try:
        # the new log counts, but the clients' journal still has the old changes.
        adb.hook("break_storage", value="true")
        adb.hook("clear_audit", fails="true")
        for _ in range(2):
            assert "mode_changed" in adb.hook("journals")["clients"]
            # the first entry, which says that they are not to come back, is dropped.
            _turn_over()
            adb.hook_then_die("audit")
            entries = _since(0)
            assert not OLD_KINDS & {e["k"] for e in entries}, entries
    finally:
        adb.hook("break_storage", value="false")
    adb.hook("clear_audit")
    assert adb.hook("journals") == {"clients": [], "switches": []}
    adb.hook("revoke", id=client_id)


@pytest.mark.parametrize("then", ["journal", "rotation", "entry"])
def test_change_whose_lookup_failed_is_recovered_without_a_restart(audit, token, then):
    _, client_id = _ask_client("lookupclient")
    result = adb.hook("failed_lookup", id=client_id, then=then)
    # nothing is let through while the log may lack a change, and then it is there first.
    assert result == {"failing": True, "admitted": False, "after": True, "failing_after": False}, result
    entries = _since(0)
    assert [e.get("recovered") for e in entries if e["k"] == "lost_change"] == [True], entries
    kinds = [e["k"] for e in entries]
    assert kinds.index("lost_change") < kinds.index("command"), kinds
    if then != "rotation":  # that has dropped it
        assert [e.get("recovered") for e in entries if e["k"] == "logged_change"] == [None], entries
    adb.hook_then_die("audit")  # and it is there once, and the segments have their size again
    assert [e["k"] for e in _since(0)].count("lost_change") == 1
    adb.hook("revoke", id=client_id)


@pytest.mark.parametrize("how", ["json", "entry", "type"])
def test_audit_log_is_not_cleared_while_a_damaged_switch_journal_is_on_disk(audit, token, how):
    adb.hook_then_die("damage_switches", how=how, locked="true")
    try:
        time.sleep(1)  # the start has tried to replace it, too
        assert adb.hook("switches_damaged") == {"damaged": True}
        for _ in range(2):
            adb.hook("clear_audit", fails="true")
            assert adb.hook("switches_damaged") == {"damaged": True}
    finally:
        adb.hook("unlock_switches")
    adb.hook("clear_audit")
    assert adb.hook("switches_damaged") == {"damaged": False}
    assert adb.hook("journals")["switches"] == []
    adb.hook_then_die("audit")
    kinds = [e["k"] for e in _since(0)]
    assert kinds[0] == "log_cleared" and "journal_unreadable" not in kinds, kinds


@pytest.mark.parametrize("how", ["json", "entry", "type"])
def test_damaged_switch_journal_is_on_record_and_replaced(audit, token, how):
    adb.hook_then_die("damage_switches", how=how)
    time.sleep(1)
    assert adb.hook("switches_damaged") == {"damaged": False}
    assert _approved_http("POST", "/v1/packages", token, {})[1]["ok"]
    adb.hook_then_die("audit")
    assert [e["k"] for e in _since(0)].count("journal_unreadable") == 1


def test_nothing_is_dropped_from_the_audit_log_before_the_journals_are_read(token):
    result = adb.hook("audit_kept_until_known")
    unknown, known = result["unknown"], result["known"]
    assert unknown["problem"] == "" and unknown["dropped"] == 0 and unknown["files"] > 4, unknown
    assert known["problem"] == "" and known["dropped"] > 0 and known["files"] == 4, known
    assert result["found"] == ["change:0123"], result


@pytest.mark.parametrize("how", ["shortened", "lengthened", "removed"])
def test_damage_to_a_full_audit_file_is_noticed_before_a_new_one_is_begun(token, how):
    result = adb.hook("audit_damage_at_rotation", how=how)
    assert result["refused"] is True and result["added"] == 0, result
    # it stays on record, though the file is whole again.
    assert result["problem"] != "", result


def test_full_audit_file_that_is_whole_is_followed_by_a_new_one(token):
    # the control for the test above.
    assert adb.hook("audit_damage_at_rotation", how="nothing") == {"refused": False, "added": 1, "problem": ""}


def test_gap_in_the_audit_log_survives_a_restart(audit, token):
    adb.hook("break_audit", value="true")
    assert _approved_http("POST", "/v1/packages", token, {})[1]["error"] == AUDIT_ERROR
    adb.hook("block", package="com.example.gap")
    adb.hook_then_die("unsaved")
    adb.hook("break_audit", value="false")
    assert _approved_http("POST", "/v1/packages", token, {})[1]["ok"]
    gaps = [e for e in _since(0) if e["k"] == "gap"]
    assert gaps and gaps[0]["commands_not_run"] == 1 and gaps[0]["events"] >= 1, gaps
    adb.hook("unblock", package="com.example.gap")


def test_missing_change_is_counted_once_however_often_its_recovery_fails(audit, switches, token):
    _, client_id = _ask_client("recountclient")
    adb.hook("switch", name="approval", value="false")
    before = _audit()[1]["last"]
    adb.hook("break_audit", value="true")
    # one in the clients' journal, and two in that of the switches.
    adb.hook("set_mode", id=client_id, mode="allow_all")
    adb.hook("switch", name="approval", value="true")
    adb.hook("switch", name="approval", value="false")
    starts = 3
    for _ in range(starts):
        adb.hook_then_die("audit")  # which has tried to add them once more by then
    adb.hook("audit")  # and so has the last start
    adb.hook("break_audit", value="false")
    for _ in range(2):  # and nothing of it is told again after another start
        entries = _since(before)
        gaps = [e for e in entries if e["k"] == "gap"]
        # the changes, and one app_started for each start.
        assert [(e["events"], e["commands_not_run"], e["uncertain"]) for e in gaps] == [(3 + starts, 0, False)], entries
        # they were not lost after all, and are there once.
        found = [(e["k"], e.get("mode", e.get("on")), e.get("recovered")) for e in entries
                 if e["k"] in ("mode_changed", "require_approval")]
        assert sorted(found, key=str) == sorted([
            ("mode_changed", "allow_all", True), ("require_approval", True, True), ("require_approval", False, True),
        ], key=str), entries
        adb.hook_then_die("audit")
    adb.hook("revoke", id=client_id)


def test_changes_that_were_counted_are_remembered_as_far_as_there_is_room(token):
    result = adb.hook("audit_counted")

    def gaps(name):
        assert result[name]["problem"] == "", result[name]
        entries = [json.loads(line.split(" ", 1)[1]) for line in result[name]["lines"]]
        return [(e["events"], e["uncertain"]) for e in entries if e["k"] == "gap"]

    # 150 that fit, one that does not, and one made after that. none is counted again by a later
    # process, and as that cannot tell for those that did not fit, the log says that it is unsure.
    assert gaps("crowded") == [(152, True)]
    # once the journals are rid of them there is room again, and no doubt.
    assert gaps("room") == [(152, True), (1, False)]
    # and clearing does not forget one that a journal may still have.
    assert gaps("cleared") == []


# what the log says it has lost, as (commands that did not run, events), for each entry about that.
@pytest.mark.parametrize("how, gaps", [
    ("crash", [(2, 1)]), ("unwritable", [(2, 1)]), ("missed", [(2, 1), (1, 0)]), ("rotation", []), ("clear", []),
    ("torn", [(2, 1)]),
])
def test_loss_that_the_audit_log_tells_of_is_not_told_again_after_a_crash(token, how, gaps):
    result = adb.hook("audit_told", how=how)
    assert result["problem"] == "", result
    entries = [json.loads(line.split(" ", 1)[1]) for line in result["lines"]]
    found = [e for e in entries if e["k"] == "gap"]
    assert [(e["commands_not_run"], e["events"]) for e in found] == gaps, entries
    assert all(e["lost"] == e["commands_not_run"] + e["events"] and e["uncertain"] is False for e in found), found
    # what was cut off is told once as well, and so is the rest of the entry that was cut short.
    cut = [e["cut_bytes"] for e in entries if e["k"] == "log_repaired"]
    assert cut == ([4, result["torn"]] if how == "torn" else []), entries
    if how == "clear":
        first = entries[0]
        assert (first["k"], first["old_state"], first["old_lost"]) == ("log_cleared", "damaged", 3), first


# how many of the two dropped segments get into an export, and whether that is known to be none.
@pytest.mark.parametrize("how, retired", [("middle", 0), ("newest", 0), ("running", 0), ("head", 1), ("heads", 2)])
def test_damage_does_not_silently_bring_dropped_audit_entries_back(token, how, retired):
    for view in adb.hook("audit_bounds", how=how)["views"]:
        assert view["problem"] != "" and view["kept"] == 4, view
        assert (view["retired"], view["bounded"]) == (retired, retired == 0), view


def test_old_audit_files_that_cannot_be_deleted_are_counted_and_limited(token):
    result = adb.hook("audit_undeletable")
    one = result["one"]
    assert one["problem"] == "" and one["undeleted"] == 1, one
    assert sum('"k":"log_undeleted"' in line for line in one["lines"]) == 1, one
    assert result["refused"] is True
    assert result["full"]["problem"] == "" and result["full"]["undeleted"] == 4, result["full"]
    assert result["after"]["problem"] == "" and result["after"]["undeleted"] == 0, result["after"]


@pytest.mark.parametrize("how, most", [("few", 5), ("many", 5), ("damaged", 5), ("rotation", 8)])
def test_audit_files_that_cannot_be_deleted_do_not_pile_up(token, how, most):
    # 4 segments are kept there, and 4 old files put up with.
    result = adb.hook("audit_ceiling", how=how)
    assert result["most"] == most, result
    # clearing never claims to have worked, and nothing is written, though there is space.
    assert (result["succeeded"] == 0) == (how != "rotation"), result
    assert result["room"] is True and result["appended"] is False and result["cleared"] is False, result
    # once they can be deleted, both work again; damage only goes with clearing.
    assert result["appended_after"] is (how != "damaged"), result
    assert result["cleared_after"] is True and result["files"] == 1 and result["problem"] == "", result


def test_repeated_refusals_and_status_are_counted_in_the_audit_log(audit, token):
    for _ in range(5):
        assert adb.http("POST", "/v1/status", token)[0] == 200
    for _ in range(3):
        assert _approved_http("POST", "/v1/packages", token, {})[1]["ok"]
    ran = [e["outcome"] for e in _since(0) if e["k"] == "command"]
    assert ran == ["exempt", "approved", "approved", "approved"], ran
    time.sleep(62)
    repeated = [(e["cmd"], e["more"]) for e in _since(0) if e["k"] == "command_repeated"]
    assert repeated == [("STATUS", 4)], repeated


def test_repeated_requests_that_cannot_be_asked_about_are_counted(audit, approval_on, token):
    client_token, client_id = _ask_client("unaskedclient")
    adb.disable_accessibility()
    try:
        deadline = time.monotonic() + 10
        while _status(token)["service_enabled"]:
            assert time.monotonic() < deadline, "the service is still on"
            time.sleep(0.25)
        for _ in range(5):
            r = adb.http("POST", "/v1/packages", client_token, {})[1]
            assert r["ok"] is False and "enable the Phone MCP accessibility service" in r["error"], r
    finally:
        adb.enable_accessibility()
    ran = [e["outcome"] for e in _since(0) if e["k"] == "command" and e["client"] == client_id]
    assert ran == ["not_asked"], ran
    time.sleep(62)
    repeated = [(e["cmd"], e["outcome"], e["more"]) for e in _since(0) if e["k"] == "command_repeated"
                and e["client"] == client_id]
    assert repeated == [("PACKAGES", "not_asked", 4)], repeated
    adb.hook("revoke", id=client_id)


def test_decision_that_follows_another_entry_is_never_only_counted(audit, token):
    _, client_id = _ask_client("followclient")
    adb.hook("follow_ups", id=client_id)
    commands = [e for e in _since(0) if e["k"] == "command" and e["client"] == client_id]
    assert [e["outcome"] for e in commands] == ["allowed", "not_asked"] * 3, commands
    assert len({e["request"] for e in commands}) == 3, commands


def test_entries_of_one_request_can_be_told_from_others(audit, token):
    _settings_main()
    conn = adb.connect(adb.post_bytes("/v1/dump", token, {"format": "compact"}))
    adb.wait_prompt()
    adb.tap_node(adb.node_with(adb.prompt_ui(), "Allow 10 minutes"))
    assert b'"ok":true' in adb.drain(conn)
    # Exercise both transports concurrently under the same read session.
    # two at a time over http: a request counts until just after its answer has been sent.
    with ThreadPoolExecutor(2) as pool, ThreadPoolExecutor(1) as other:
        http = [pool.submit(adb.http, "POST", "/v1/dump", token, {"format": "compact"}, 20) for _ in range(8)]
        intents = [other.submit(adb.broadcast, "DUMP", token=token, format="compact") for _ in range(4)]
        assert all(f.result()[1]["ok"] for f in http) and all(f.result()["ok"] for f in intents)
    commands = [e for e in _since(0) if e["k"] == "command"]
    commands = [e for e in commands if e["outcome"] == "allowed"]
    assert sorted(e["via"] for e in commands) == ["http"] * 8 + ["intents"] * 4, commands
    assert len({e["request"] for e in commands}) == 12, commands
    adb.hook_then_die("audit")


def test_command_does_not_wait_for_a_slow_audit_log_for_long(audit, token):
    adb.hook("stall_audit", ms=9000)
    t0 = time.monotonic()
    assert _approved_http("POST", "/v1/packages", token, {}, timeout=20)[1]["error"] == AUDIT_ERROR
    assert 4 < time.monotonic() - t0 < 8
    time.sleep(6)
    commands = [e for e in _since(0) if e["k"] == "command"]
    # it did get there, but too late.
    assert [e["outcome"] for e in commands] == ["approved", "expired"], commands
    assert len({e["request"] for e in commands}) == 1, commands
    # over intents there is an answer before the broadcast ends, and nothing runs after it.
    adb.launch()
    adb.hook("stall_audit", ms=12000)
    r = _approve_once(adb.broadcast, "LAUNCH", token=token, package=SETTINGS)
    assert r is not None and r["ok"] is False, r
    time.sleep(12)
    assert not _settings_in_front()


def test_revoking_does_not_wait_for_a_slow_audit_log_to_count(audit, token):
    client_token, client_id = _ask_client("stalledclient")
    adb.hook("stall_audit", ms=9000)
    with ThreadPoolExecutor(1) as pool:
        revoked = pool.submit(adb.hook, "revoke", id=client_id)
        time.sleep(2)
        assert adb.http("GET", "/v1/status", client_token)[0] == 401
        # and it is saved by then, too.
        assert revoked.done() and revoked.result() == {"found": True}


def test_end_of_a_pairing_window_is_on_record(audit, token):
    adb.start_pairing()
    code = adb.start_pairing()
    for _ in range(5):
        assert adb.http_pair(_wrong_code(code))[0] == 401
    assert adb.http_pair(code)[0] == 401
    ends = [e["why"] for e in _since(0) if e["k"] == "pairing_closed"]
    assert ends == ["replaced", "attempts_used_up"], ends


def test_old_audit_entries_are_dropped_and_the_rest_can_be_checked(token):
    result = adb.hook("audit_rotation")
    whole = result["whole"]
    assert result["files"] == 4
    assert whole["problem"] == "" and whole["dropped"] > 0 and whole["last"] > 100, whole
    # what was not dropped on purpose is missed.
    assert result["middle"]["problem"] != "" and result["oldest"]["problem"] != "", result


def test_audit_log_is_cleared_only_with_a_confirmation(audit, token):
    adb.http("POST", "/v1/status", token)
    old = _audit()[1]
    adb.select_tab("audit")
    time.sleep(1)
    adb.tap_button("clear log")
    adb.tap_button("keep log")
    assert _audit()[1]["hash"] == old["hash"]
    adb.tap_button("clear log")
    dialog = [n for n in adb.ui().iter("node") if (n.get("text") or "").lower() == "clear log"
              and (n.get("class") or "").endswith("Button")]
    adb.tap_node(dialog[-1])
    time.sleep(1)
    entries, view = _audit()
    assert view["problem"] == "" and view["last"] == len(entries), view
    first = entries[0]
    assert (first["n"], first["k"], first["old_state"]) == (1, "log_cleared", "whole"), first
    assert (first["old_last"], first["old_hash"]) == (old["last"], old["hash"]), first


def test_clients_cannot_get_at_the_audit_log(audit, token):
    for path in ("/audit", "/v1/audit", "/v1/clear_audit", "/v1/export_audit"):
        s, b = adb.http("POST", path, token, {})
        assert b["ok"] is False and "data" not in b, (path, b)
    assert not [t for t in adb.mcp(token, "tools/list")[1]["result"]["tools"] if "audit" in t["name"]]
    adb.select_tab("audit")
    time.sleep(1.5)
    for action in ("dump", "screenshot"):
        s, b = adb.http("POST", f"/v1/{action}", token, {})
        assert s == 200 and not b["ok"] and "own screen" in b["error"], b
        assert "data" not in b and adb.prompt_allow() is None


# ---- request limits ----
# the numbers are Host's and Defaults' in Protocol.kt.

def test_slow_request_is_given_up(same_process, token):
    # nothing more comes, or a byte now and then, which never leaves the socket idle.
    t0 = time.monotonic()
    answer = adb.drain(adb.connect(b"GET /healthz HTTP/1.1\r\n"))
    assert answer.startswith(b"HTTP/1.1 408 "), answer
    assert 4 < time.monotonic() - t0 < 9
    t0 = time.monotonic()
    conn = adb.connect(b"GET /healthz HTTP/1.1\r\nx: ")
    try:
        while time.monotonic() - t0 < 14:
            conn.sendall(b"a")
            time.sleep(1)
    except OSError:
        pass  # closed
    finally:
        conn.close()
    assert 8 < time.monotonic() - t0 < 14, "a slow request was not given up"


def test_waiting_for_the_user_is_not_limited_like_reading(approval_on, token):
    client_token, client_id = _ask_client("slowanswer")
    conn = adb.connect(adb.post_bytes("/v1/packages", client_token, {}))
    adb.wait_prompt()
    time.sleep(12)  # longer than a request may take to come in
    adb.tap_node(adb.wait_prompt())
    assert b'"ok":true' in adb.drain(conn)
    adb.hook("revoke", id=client_id)


def test_requests_of_a_client_are_limited(token):
    client_token, client_id = _ask_client("eagerclient")
    with ThreadPoolExecutor(3) as pool:
        codes = [r[0] for r in pool.map(lambda _: adb.http("POST", "/v1/status", client_token), range(300))]
    assert set(codes) == {200, 429} and codes.count(200) >= 40, codes
    # the count is for the client, whichever surface it uses, and for no other.
    assert adb.mcp(client_token, "ping")[0] in (200, 429)
    assert adb.http("POST", "/v1/status", token)[0] == 200
    time.sleep(2)
    assert adb.http("POST", "/v1/status", client_token)[0] == 200
    adb.hook("revoke", id=client_id)


def test_client_waiting_for_approvals_leaves_room_for_others(approval_on, token):
    client_token, client_id = _ask_client("greedyclient")
    waiting = [adb.connect(adb.post_bytes("/v1/packages", client_token, {})) for _ in range(3)]
    try:
        adb.wait_prompt()
        time.sleep(1)
        s, b = adb.http("POST", "/v1/status", client_token)
        assert s == 429 and "in progress" in b["error"], b
        assert adb.http("POST", "/v1/status", token)[0] == 200
    finally:
        adb.hook("revoke", id=client_id)
        for conn in waiting:
            conn.close()


def test_headers_are_limited_together(same_process, token):
    # each line is far from too long, and there are not too many.
    def request(lines):
        return b"GET /healthz HTTP/1.1\r\n" + b"".join(b"x%d: %s\r\n" % (i, b"a" * 1000) for i in range(lines)) + b"\r\n"
    assert adb.http_bytes(request(31)).startswith(b"HTTP/1.1 200 ")
    # only just too much, so that all of it is read before the connection is closed.
    assert adb.http_bytes(request(33)).startswith(b"HTTP/1.1 400 ")


def test_queued_request_is_turned_away_in_time(approval_on, token):
    # two clients keep all workers waiting for the user, for far longer than the line may take.
    clients = [_ask_client(f"queueclient{i}") for i in range(2)]
    waiting = [adb.connect(adb.post_bytes("/v1/packages", t, {})) for t, _ in clients for _ in range(3)]
    try:
        adb.wait_prompt()
        t0 = time.monotonic()
        answer = adb.http_bytes(b"GET /healthz HTTP/1.1\r\n\r\n")
        assert answer.startswith(b"HTTP/1.1 503 "), answer
        assert 9 < time.monotonic() - t0 < 14
    finally:
        for _, client_id in clients:
            adb.hook("revoke", id=client_id)
        for conn in waiting:
            conn.close()


HEALTHZ = b"GET /healthz HTTP/1.1\r\n\r\n"


@pytest.fixture
def busy_workers(approval_on, token):
    """two clients that keep all workers waiting for the user, until the function given is called."""
    clients = [_ask_client(f"busyclient{i}") for i in range(2)]
    waiting = [adb.connect(adb.post_bytes("/v1/packages", t, {})) for t, _ in clients for _ in range(3)]

    def free():
        for _, client_id in clients:
            adb.hook("revoke", id=client_id)
    try:
        adb.wait_prompt()
        time.sleep(1)
        yield free
    finally:
        free()
        for conn in waiting:
            conn.close()


def test_queued_requests_are_told_while_others_are_turned_away(busy_workers):
    # the whole line, and then far more connections than can be told that there is no room.
    t0 = time.monotonic()
    line = [adb.connect(HEALTHZ) for _ in range(12)]
    flood = []
    try:
        with ThreadPoolExecutor(len(line)) as pool:
            answers = [pool.submit(lambda s: (adb.drain(s), time.monotonic() - t0), s) for s in line]
            time.sleep(max(0.0, 8.5 - (time.monotonic() - t0)))
            while time.monotonic() - t0 < 12:
                flood += [adb.connect(HEALTHZ) for _ in range(10)]
                time.sleep(0.3)
            for answer, took in (a.result() for a in answers):
                assert answer.startswith(b"HTTP/1.1 503 "), (took, answer)
                assert 9 < took < 14, took
    finally:
        for conn in flood:
            conn.close()


def test_worker_does_not_take_a_request_that_waited_too_long(busy_workers):
    # the timer that ends the wait is late itself, and a worker gets to the request first.
    adb.hook("stall_watchdog", ms=25_000)
    t0 = time.monotonic()
    conn = adb.connect(HEALTHZ)
    try:
        time.sleep(11)
        busy_workers()
        answer = adb.drain(conn)
        took = time.monotonic() - t0
        assert answer.startswith(b"HTTP/1.1 503 "), (took, answer)
        assert took < 24, "the timer was not late any more"
    finally:
        time.sleep(max(0.0, 26 - (time.monotonic() - t0)))


def test_one_vpn_peer_leaves_room_for_another(vpn, token):
    # a second address of this device stands in for the other peer.
    other = "100.100.77.8"
    assert adb.root(f"ip addr add {other}/32 dev {VPN_IF}").returncode == 0
    ask = "printf 'GET /healthz HTTP/1.1\\r\\n\\r\\n'; sleep 1"
    # half requests, begun in one go, since a worker gives each of them up after 5 seconds.
    hold = f"for i in 1 2 3 4; do (printf 'GET /healthz HTTP/1.1\\r\\n'; sleep 4) | nc -s {VPN_IP} {VPN_IP} {adb.PORT} & done"
    r = adb.root(f"{hold}; sleep 1; ({ask}) | nc -w 3 -s {VPN_IP} {VPN_IP} {adb.PORT}; echo; echo ====; "
                 f"({ask}) | nc -w 3 -s {other} {VPN_IP} {adb.PORT}")
    if "nc:" in r.stderr:
        pytest.skip(f"this device's nc cannot pick its address: {r.stderr}")
    same, _, second = r.stdout.partition("====")
    assert "HTTP/1.1 429 " in same, r
    assert "HTTP/1.1 200 " in second, r


def test_server_that_is_full_says_so(same_process, token):
    # half requests take up all workers and the whole line. they are given up on their own.
    held = [adb.connect(b"GET /healthz HTTP/1.1\r\n") for _ in range(6 + 12)]
    try:
        time.sleep(0.5)
        answer = adb.http_bytes(b"GET /healthz HTTP/1.1\r\n\r\n")
        assert answer.startswith(b"HTTP/1.1 503 ") and b"Retry-After: 1\r\n" in answer, answer
    finally:
        for conn in held:
            conn.close()
    time.sleep(1)
    adb.wait_http()


# ---- general-tab global kill switch ----
# runs last: it disables then restores every surface, so its state changes do not
# disturb the other tests.

def _http_unreachable(token):
    try:
        adb.http("POST", "/v1/status", token, timeout=3)
        return False
    except URLError as exc:
        if not isinstance(exc.reason, ConnectionError):
            raise
        return True
    except ConnectionError:
        return True


def test_global_kill_switch(token):
    # the general-tab "enable Phone MCP" kill switch disables every surface -- the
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
    code = adb.start_pairing()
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
    _assert_code_closed(token, code, b["data"]["tokens"])
    s, b = adb.http("POST", "/v1/status", token)
    assert s == 200 and b["ok"] and b["data"]["http"] and b["data"]["mcp"], b


def _session_button(title, *, click=True, expected_status=None):
    assert expected_status is None or not click, "status polling requires inspection"
    deadline = time.monotonic() + 6
    while True:
        response = adb.hook("session_button", title=title, inspect=str(not click).lower())
        if response["found"]:
            assert response["clicked"] == click and title.lower() in response["description"].lower(), response
            if expected_status is None or expected_status in response["status"]:
                return response
        elif title != "Session":
            pill = adb.hook("session_button", title="Session", inspect="true")
            if pill["found"]:
                _user_tap(pill)
        assert time.monotonic() < deadline, (title, expected_status, response)
        time.sleep(0.25)


def _user_tap(button):
    adb.shell("input", "tap", str(button["button_x"]), str(button["button_y"]))
    time.sleep(0.4)


MAPS = "com.google.android.apps.maps"


def _maps_main():
    adb.shell("am", "start", "-W", "-a", "android.intent.action.MAIN",
              "-c", "android.intent.category.LAUNCHER", "-p", MAPS)
    _wait_activity(MAPS)


def _wait_activity(package, suffix=""):
    deadline = time.monotonic() + 8
    previous = None
    while True:
        activity = adb.top_activity()
        if activity == previous and activity.startswith(package + "/") and activity.endswith(suffix):
            return activity
        previous = activity
        assert time.monotonic() < deadline, ("activity did not settle", package, suffix, activity)
        time.sleep(0.25)


def _settings_home():
    adb.shell("am", "start", "-W", "-a", "android.settings.SETTINGS")
    return _wait_activity(SETTINGS)


def _settings_display(*extras):
    # Keep Settings home underneath for Navigate up.
    home = _settings_home()
    adb.shell("am", "start", "-W", "-a", "android.settings.DISPLAY_SETTINGS", *extras)
    _wait_activity(SETTINGS, "DisplaySettingsActivity")
    return home


def _start_session(token, client, identity, target, launch, *, ask_type=False):
    adb.hook("set_mode", id=identity, mode="allow_all")
    adb.hook("grant", id=identity, **{"class": "launch"}, target=target, allow="true")
    # A saved denial would prevent the edit preview from appearing.
    if not ask_type:
        adb.hook("grant", id=identity, **{"class": "type"}, target=target, allow="false")
    _wait_for_service(token)
    launch()
    # UIAutomator can leave the reconnected service without window roots.
    # Rebind once during setup, before issuing any approval request.
    if not adb.hook("screen_ready", target=target)["ready"]:
        adb.disable_accessibility()
        adb.enable_accessibility()
        _wait_for_service(token)
        launch()
        assert adb.hook("screen_ready", target=target)["ready"], (
            "accessibility could not verify target windows after rebind"
        )
    conn = adb.connect(adb.post_bytes("/v1/dump", client, {"format": "compact"}))
    try:
        adb.wait_prompt()
    except AssertionError:
        conn.settimeout(1)
        raw = adb.drain(conn)
        body = json.loads(raw.partition(b"\r\n\r\n")[2])
        raise AssertionError(f"session request without prompt: {body.get('error')}")
    button = adb.node_with(adb.prompt_ui(), "Allow 10 minutes")
    assert "unsaved" in button.get("text").lower()
    adb.tap_prompt_button(button)
    assert b'"ok":true' in adb.drain(conn)
    assert adb.http("POST", "/v1/dump", client, {})[1]["ok"]


@pytest.fixture
def session_pair(token):
    if int(adb.shell("getprop", "ro.build.version.sdk")) < 29:
        pytest.skip("overlay inspection requires Android 10")
    client, identity = _ask_client("sessionchecks")
    try:
        yield client, identity
    finally:
        adb.hook("session_button", title="Session")
        adb.hook("session_button", title="Stop")
        adb.hook("revoke", id=identity)
        adb.hook_then_die("audit")


@pytest.fixture
def session_client(token, request, session_pair):
    toolbar = getattr(request, "param", None) == "toolbar"
    maps = toolbar and adb.shell("pm", "path", MAPS).startswith("package:")
    settings_launch = _settings_display if toolbar else _settings_home
    launch = _maps_main if maps else settings_launch
    _start_session(token, *session_pair, MAPS if maps else SETTINGS, launch,
                   ask_type=getattr(request, "param", None) == "ask_type")
    return session_pair


@pytest.mark.emulator_smoke
def test_talkback_pause_resume_and_stop(session_client):
    client, identity = session_client
    active = _session_button("Pause")
    assert active["front"] == SETTINGS
    assert active["status"].startswith("Active · ") and f"sessionchecks ({identity})" in active["status"]
    assert "paused" in adb.http("POST", "/v1/dump", client, {})[1]["error"]
    paused = _session_button("Resume")
    assert paused["front"] == SETTINGS and paused["status"].startswith("Paused · ")
    assert adb.http("POST", "/v1/dump", client, {})[1]["ok"]
    _session_button("Stop")
    assert adb.rules(identity) == [f"false type {SETTINGS}"]
    assert adb.hook("mode", id=identity) == {"mode": "ask"}
    assert _approved_http("POST", "/v1/dump", client, {})[1]["ok"]


@pytest.mark.emulator_smoke
def test_talkback_back_pauses_before_navigation(session_client):
    client, _ = session_client
    _session_button("More")
    assert _session_button("Back")["front"] == SETTINGS
    assert "paused" in adb.http("POST", "/v1/packages", client, {})[1]["error"]


@pytest.mark.emulator_smoke
def test_talkback_kill_disables_all_surfaces(session_client):
    client, _ = session_client
    try:
        # in sight at once, without opening More.
        _session_button("Turn off")
        time.sleep(1)
        assert _http_unreachable(client)
        assert adb.broadcast("STATUS", token=client) is None
    finally:
        adb.hook("switch", name="all", value="true")
        adb.wait_http()
    assert adb.broadcast("STATUS", token=client) is not None, "intents should be restored"
    # Restoring the surfaces must not restore the old Settings grant.
    _settings_main()
    _deny_preview(client, "dump", {}, eligible=True)


@pytest.mark.emulator_smoke
def test_scroll_stays_below_expanded_controls(session_pair, token):
    client, identity = session_pair
    rotation = [adb.shell("settings", "get", "system", key).strip() for key in ("accelerometer_rotation", "user_rotation")]

    def wait_for_rotation(orientation):
        deadline = time.monotonic() + 8
        while True:
            size = adb.current_screen_size()
            if size:
                w, h = size
                if (w > h if orientation == "landscape" else h > w):
                    return
            assert time.monotonic() < deadline, f"display did not rotate to {orientation}"
            time.sleep(.25)

    def landscape():
        home = _settings_home()
        adb.shell("settings", "put", "system", "accelerometer_rotation", "0")
        adb.shell("settings", "put", "system", "user_rotation", "1")
        wait_for_rotation("landscape")
        _wait_activity(SETTINGS, home)

    try:
        _start_session(token, client, identity, SETTINGS, landscape)
        _session_button("More")
        _session_button("Back", click=False)
        for direction in ("down", "up"):
            _, result = adb.http("POST", "/v1/scroll", client, {"direction": direction}, timeout=15)
            assert result["ok"] and result["data"]["performed"], (direction, result)
        # The overlay can still show the setup dump until its posted refresh runs.
        _session_button("Pause", click=False, expected_status="· scroll")
        _session_button("Stop")
    finally:
        for key, value in zip(("accelerometer_rotation", "user_rotation"), rotation):
            adb.shell("settings", "put", "system", key, "0" if value == "null" else value)
        wait_for_rotation("portrait")


def test_scroll_with_a_query_says_that_it_shares_the_screen(session_client, token):
    query = _deny_preview(token, "scroll", {"direction": "down", "query": "battery"}, eligible=True)
    assert "copy the matching screen text" in query and "Shares matching screen text" in query
    plain = _deny_preview(token, "scroll", {"direction": "down"}, eligible=True)
    assert "Shares the action result" in plain and "screen text" not in plain


@pytest.mark.parametrize("direction", ["left", "right", "", None, "diagonal"])
def test_session_refuses_nonvertical_delegation(session_client, direction):
    client, _ = session_client
    args = {} if direction is None else {"direction": direction}
    conn = adb.connect(adb.post_bytes("/v1/scroll", client, args))
    adb.wait_prompt()
    assert adb.node_with(adb.prompt_ui(), "Allow 10 minutes") is None
    adb.tap_node(_button("Don't allow"))
    assert b"permission_denied" in adb.drain(conn)


def test_other_client_denial_does_not_displace_session(session_client, token):
    client, identity = session_client
    conn = adb.connect(adb.post_bytes("/v1/packages", token, {}))
    adb.wait_prompt()
    adb.tap_node(_button("Don't allow"))
    assert b"permission_denied" in adb.drain(conn)
    assert adb.http("POST", "/v1/dump", client, {})[1]["ok"]
    _session_button("Stop")
    assert adb.hook("mode", id=identity) == {"mode": "ask"}


def test_session_expires_after_ten_minutes(session_client):
    client, _ = session_client
    # Keep the display interactive without touching the grant or changing the clock.
    end = time.monotonic() + 601
    while time.monotonic() < end:
        adb.shell("input", "keyevent", "KEYCODE_WAKEUP")
        time.sleep(min(10, max(0, end - time.monotonic())))
    assert _approved_http("POST", "/v1/dump", client, {})[1]["ok"]


def test_masked_intent_shows_destination(launcher):
    client, _ = launcher
    uri = "https://alice:private@example.org/shopping/12345?token=hideMe&sort=price"
    conn = adb.connect(adb.post_bytes("/v1/launch", client, {"package": SETTINGS, "uri": uri}))
    adb.wait_prompt()
    shown = adb.prompt_ui()
    for part in ("https://", "example.org/shopping/12345", "sort=price", "6 characters"):
        assert adb.node_with(shown, part) is not None
    for part in ("alice:private", "hideMe", "exactly this"):
        assert adb.node_with(shown, part) is None
    adb.tap_node(_button("Don't allow"))
    assert b"permission_denied" in adb.drain(conn)


@pytest.mark.parametrize("action,field", [("set_text", "text"), ("find", "query"), ("packages", "query")])
def test_oversized_approval_value_is_refused(token, action, field):
    _settings_main()
    status, result = adb.http("POST", f"/v1/{action}", token, {field: "x" * 2001})
    assert status == 200 and not result["ok"] and "2000" in result["error"]
    assert adb.prompt_allow() is None


def test_revoke_paused_client_releases_next_client(session_client, token):
    _, identity = session_client
    _session_button("Pause")
    adb.hook("revoke", id=identity)
    assert _approved_http("POST", "/v1/dump", token, {})[1]["ok"]


def test_saved_denial_precedes_coordinate_hit_testing(session_client):
    client, identity = session_client
    adb.hook("grant", id=identity, **{"class": "interact"}, target=SETTINGS, allow="false")
    # Outside all windows, so a premature hit test would return a different error.
    response = adb.http("POST", "/v1/tap", client, {"x": 99999, "y": 99999})[1]
    assert "permission_denied" in response["error"], response
    assert adb.prompt_allow() is None


def test_selector_miss_needs_prompt(session_client):
    client, _ = session_client
    query = {"by": "text", "query": "^noSuchRow123xyz$", "match": "regex"}
    denied = adb.http("POST", "/v1/set_text", client, dict(query, text="abc"))[1]
    assert "permission_denied" in denied["error"]
    conn = adb.connect(adb.post_bytes("/v1/click", client, query))
    acknowledge = adb.wait_prompt()
    shown = adb.prompt_ui()
    assert adb.node_with(shown, "Target not found") is not None
    assert adb.node_with(shown, query["query"]) is not None
    assert acknowledge.get("text") == "Acknowledge"
    assert adb.node_with(shown, "Don't allow") is not None
    assert adb.node_with(shown, "Allow once") is None
    assert adb.node_with(shown, "Allow 10 minutes") is None
    adb.tap_node(acknowledge)
    assert b"cannot verify target" in adb.drain(conn)


def test_unclickable_root_never_falls_back_to_tap(token):
    _settings_main()
    query = {"by": "class", "query": "android.widget.FrameLayout", "max_depth": 0}
    assert _approved_http("POST", "/v1/click", token, query) == (
        200, {"ok": False, "error": "cannot verify target"})


def _deny_preview(client, action, args, *, eligible=False):
    with adb.connect(adb.post_bytes("/v1/" + action, client, args)) as conn:
        assert adb.wait_prompt().get("text") == "Allow once"
        shown = adb.prompt_ui()
        assert (adb.node_with(shown, "Allow 10 minutes") is not None) == eligible
        adb.tap_prompt_button(_button("Don't allow"))
        assert b"permission_denied" in adb.drain(conn)
    return "\n".join(node.get("text", "") for node in shown.iter("node"))


@pytest.mark.emulator_smoke
def test_session_navigation_and_cross_app_read(session_client):
    client, _ = session_client
    for direction in ("down", "up"):
        _, result = adb.http("POST", "/v1/scroll", client, {"direction": direction})
        assert result["ok"] and result["data"]["performed"], result
    _, result = adb.http("POST", "/v1/global", client, {"nav": "back"})
    assert result["ok"] and result["data"]["performed"], result

    # Explicit Home also handles Settings returning to another Settings activity.
    adb.shell("input", "keyevent", "KEYCODE_HOME")
    front = _session_button("Resume", click=False)["front"]
    assert front and front not in (SETTINGS, adb.PKG)
    _, result = adb.http("POST", "/v1/dump", client, {})
    assert not result["ok"] and "paused" in result["error"], result
    assert _session_button("Resume")["front"] == front
    assert front in _deny_preview(client, "dump", {}, eligible=True)


@pytest.mark.emulator_smoke
@pytest.mark.parametrize("session_client", ["ask_type"], indirect=True)
def test_session_requires_consequence_previews(session_client):
    client, _ = session_client
    w, h = adb.screen_size()
    x, y = w // 2, h // 2
    tap = _deny_preview(client, "tap", {"x": x, "y": y})
    assert f"Tap ({x}, {y})" in tap and "irreversible" in tap
    capture = _deny_preview(client, "screenshot", {})
    assert "entire screen" in capture and "cannot be recalled" in capture
    # Match a real Settings label without including the full label in the selector.
    _, screen = adb.http("POST", "/v1/dump", client, {
        "format": "flat", "fields": "text", "filter": "visible",
    })
    assert screen["ok"], screen
    labels = [node["text"] for node in screen["data"] if node.get("text")]
    title = next(label for label in labels if label.isalpha() and 5 <= len(label) <= 20)
    edit = _deny_preview(client, "set_text", {
        "by": "text", "match": "regex", "query": f"^{title[:-1]}.$", "text": "123456",
    })
    assert f"control “{title}”" in edit and SETTINGS in edit
    assert "123456" not in edit and "[hidden • 6 characters]" in edit
    assert "Undo is not guaranteed" in edit


def _activity_view(name, *needles, timeout=10):
    """wait until a view of the Activity tab shows all of needles. the app itself says what it
    shows: uiautomator can unbind the accessibility service, which ends the session."""
    deadline = time.monotonic() + timeout
    while True:
        view = adb.hook("activity_view", name=name)
        if view["found"] and all(needle in view["text"] for needle in needles):
            return view
        assert time.monotonic() < deadline, (name, needles, view)
        time.sleep(0.25)


@pytest.mark.emulator_smoke
def test_audit_refreshes_live_and_on_resume(session_client):
    # no uiautomator in here, so that only the revocation can end the session.
    _, identity = session_client
    adb.hook("clear_audit")
    adb.launch()
    adb.tap_node(_activity_view("tab_audit"))
    _activity_view("session_receipt", identity, "In progress")
    adb.tap_node(_activity_view("details", "Technical details"))
    assert "client_revoked" not in _activity_view("audit_list", "log_cleared")["text"]
    # The precondition: the session is still running right before it is revoked.
    _activity_view("session_receipt", identity, "In progress")

    assert adb.hook("revoke", id=identity) == {"found": True}
    _activity_view("audit_list", "client_revoked", identity)
    assert "In progress" not in _activity_view("session_receipt", identity, "Ended ")["text"]

    adb.shell("input", "keyevent", "KEYCODE_HOME")
    package = "com.example.auditresume"
    try:
        adb.hook("block", package=package)
        assert any(e.get("target") == package for e in _audit()[0])
        # SINGLE_TOP resumes the existing activity without selecting a tab.
        adb.shell("am", "start", "-W", "-f", "0x20000000", "-n", adb.ACTIVITY)
        assert "app_unblocked" not in _activity_view("audit_list", package)["text"]
    finally:
        adb.hook("unblock", package=package)
    # A log-only change must also refresh after the observer is reattached.
    _activity_view("audit_list", "app_unblocked")


@pytest.mark.emulator_smoke
def test_stopped_session_receipt(session_client):
    _, identity = session_client
    _session_button("Stop")
    adb.select_tab("audit")
    receipt = adb.find_scrolling("Session receipts")
    assert receipt is not None
    text = receipt.get("text")
    assert f"Assistant sessionchecks ({identity}) · {SETTINGS}" in text
    assert "Ended " in text and "In progress" not in text
    assert "Screenshots 0 · screen text requests 2" in text
    assert "Approvals 1 · denials 0 · failures 0" in text


@pytest.mark.emulator_smoke
def test_overlay_tap_and_own_screen_refusal(session_client):
    client, _ = session_client
    controls = _session_button("Pause", click=False)
    assert controls["front"] == SETTINGS
    # Really touch the overlay: that can make it the active window, over the app beneath.
    adb.tap_node({"bounds": controls["status_bounds"]})
    assert _session_button("Pause", click=False)["front"] == SETTINGS
    w, h = adb.screen_size()
    point = {"x": w // 2, "y": h // 2}
    with ThreadPoolExecutor(1) as pool:
        # Reading and answering the prompt takes longer than the default 5 seconds.
        request = pool.submit(adb.http, "POST", "/v1/tap", client, point, timeout=30)
        allow = adb.wait_prompt()
        shown = adb.prompt_ui()
        assert adb.node_with(shown, SETTINGS) is not None
        assert adb.node_with(shown, "Screenshots off") is not None
        assert adb.node_with(shown, "Allow 10 minutes") is None
        adb.tap_prompt_button(allow)
        _, result = request.result()
        assert result["ok"] and result["data"]["performed"], result

    # End the grant so the own-screen check cannot pass merely due to auto-pause.
    _session_button("Stop")
    adb.launch()
    _, result = adb.http("POST", "/v1/tap", client, point)
    assert not result["ok"] and result["error"] == OWN_SCREEN, result
    assert adb.prompt_allow() is None


def _toolbar_point(client, front, h):
    deadline = time.monotonic() + 8
    while True:
        screen = _session_nodes(client)
        if front == MAPS:
            labels = {(n.get(key) or "").strip().lower() for n in screen for key in ("text", "desc")}
            if labels.intersection({"accept & continue", "accept and continue", "skip",
                                    "welcome to google maps", "agree & continue"}):
                return None
        for node in screen:
            label = (node.get("desc") or node.get("text") or "").lower()
            match = label in ("navigate up", "back") if front == SETTINGS else "search here" in label
            if match:
                l, t, r, b = node["bounds"]
                if 0 < (t + b) // 2 < h // 6:
                    if front == MAPS:
                        assert not any(n.get("class", "").endswith("EditText") for n in screen)
                        if l <= 419 < r and t <= 197 < b:
                            return {"x": 419, "y": 197}
                    return {"x": (l + r) // 2, "y": (t + b) // 2}
        # A signed-out Maps toolbar can still have a usable search target.
        if front == MAPS and "sign in" in labels:
            return None
        assert time.monotonic() < deadline, ("missing upper toolbar", front)
        time.sleep(0.2)


@pytest.mark.emulator_smoke
@pytest.mark.parametrize("session_client", ["toolbar"], indirect=True)
def test_session_toolbar_tap(session_client, token, capsys):
    client, identity = session_client
    front = _session_button("Session", click=False)["front"]
    assert front in (SETTINGS, MAPS)
    target = "Maps" if front == MAPS else "Settings-fallback-no-Maps"
    w, h = adb.screen_size()
    if front == MAPS:
        point = _toolbar_point(client, front, h)
        if point is None:
            # Switching apps pauses the Maps grant. Stop it and approve a new
            # Settings session without interacting with any Maps setup UI.
            _session_button("Stop")
            _start_session(token, client, identity, SETTINGS, _settings_display)
            front = SETTINGS
            target = "Settings-fallback-onboarding"
    if front == SETTINGS:
        with capsys.disabled():
            print(f"Toolbar tap target={target}", flush=True)
        point = _toolbar_point(client, front, h)
    before = adb.top_activity()
    assert before.startswith(front + "/")

    pill = _session_button("Session", click=False)
    assert pill["front"] == front and " · Active · " in pill["description"], pill
    # In 0c79a46 the full-width TOP window had at least 70dp of
    # controls (48dp buttons + 10dp outer and 12dp label padding).
    # The current pill center is 32dp offset + 4dp padding + 24dp.
    density = int(adb.shell("wm", "density").split()[-1]) / 160
    old_top = pill["button_y"] - round(60 * density)
    assert 0 <= point["x"] < w and old_top <= point["y"] < old_top + int(70 * density), (
        point, old_top, density)
    with capsys.disabled():
        print(f"Toolbar tap target={target} point={point} activity={before}", flush=True)
    with ThreadPoolExecutor(1) as pool:
        tap = pool.submit(adb.http, "POST", "/v1/tap", client, point, timeout=30)
        allow = adb.wait_prompt()
        assert adb.node_with(adb.prompt_ui(), front) is not None
        adb.tap_prompt_button(allow)
        _, result = tap.result()
        assert result["ok"] and result["data"]["performed"], result
    deadline = time.monotonic() + 6
    while True:
        if front == SETTINGS:
            after = adb.top_activity()
            if after.startswith(SETTINGS + "/") and after != before:
                break
        elif any(n.get("class", "").endswith("EditText") for n in _session_nodes(client)):
            break
        assert time.monotonic() < deadline, ("toolbar tap had no effect", before, point)
        time.sleep(0.25)


@pytest.mark.emulator_smoke
def test_session_rejects_control_and_prompt_input(session_client, token):
    client, _ = session_client
    pill = _session_button("Session", click=False)
    _, result = adb.http("POST", "/v1/tap", client, {"x": pill["button_x"], "y": pill["button_y"]})
    assert result == {"ok": False, "error": OWN_SCREEN}, result
    active = _session_button("Pause", click=False)
    x, y = active["button_x"], active["button_y"]
    for action, args in (("tap", {"x": x, "y": y}),
                         ("swipe", {"x": x, "y": y // 2, "x2": x, "y2": y})):
        _, result = adb.http("POST", "/v1/" + action, client, args)
        assert result == {"ok": False, "error": OWN_SCREEN}, result
        assert adb.prompt_allow() is None

    # The expanded panel can cover the toolbar until it collapses.
    w, h = adb.screen_size()
    point = {"x": w // 2, "y": h // 2}
    _session_button("Pause")
    assert _session_button("Resume", click=False)["status"].startswith("Paused")
    _, result = adb.http("POST", "/v1/tap", client, point)
    assert not result["ok"] and "paused" in result["error"] and result["error"] != OWN_SCREEN, result
    _session_button("Resume")
    with ThreadPoolExecutor(1) as pool:
        pending = pool.submit(adb.http, "POST", "/v1/tap", client, point, timeout=30)
        adb.wait_prompt()
        for name in ("allow", "deny"):
            x, y = adb._center(_prompt_button(name))
            _, result = adb.http("POST", "/v1/tap", token, {"x": x, "y": y})
            assert result == {"ok": False, "error": OWN_SCREEN}, result
            assert adb.prompt_allow() is not None and not pending.done()
        adb.tap_prompt_button(_prompt_button("deny"))
        _, result = pending.result()
        assert not result["ok"] and "permission_denied" in result["error"], result


def _session_nodes(client, filters="visible"):
    _, result = adb.http("POST", "/v1/dump", client, {
        "format": "flat", "fields": "text,label,desc,bounds,class", "filter": filters,
    })
    assert result["ok"], result
    return result["data"]


def _fresh_settings(action):
    # NEW_TASK | CLEAR_TASK. SETTINGS alone can bring a nested task to front.
    adb.shell("am", "start", "-W", "-f", "0x10008000", "-a", "android.settings." + action)
    return _wait_activity(SETTINGS)


def _settings_rows(root):
    # UIAutomator exposes the title on a child of the clickable preference.
    rows = []
    for node in root.iter("node"):
        if (node.get("package") != SETTINGS or node.get("clickable") != "true"
                or node.get("enabled") != "true"):
            continue
        texts = [n.get("text") for n in node.iter("node") if n.get("text")]
        bounds = list(map(int, re.findall(r"-?\d+", node.get("bounds"))))
        rows.append((texts[0] if texts else node.get("content-desc", ""), bounds))
    return rows


def _bottom_row(rows, w, h):
    # Top-level destinations only. Exclude containers, toggles and external links.
    destinations = {"Network & internet", "Connected devices", "Apps", "Notifications",
                    "Battery", "Storage", "Sound & vibration", "Display", "Accessibility",
                    "Location", "System", "About emulated device", "About phone"}
    for title, (l, t, r, b) in rows:
        if title not in destinations or r - l <= .8 * w or not 0 < b - t < .16 * h:
            continue
        # A partly clipped preference is fine if the tap is well inside it.
        top = max(t, int(.86 * h))
        bottom = min(b, int(.95 * h))
        if bottom - top >= .02 * h and l < w // 2 < r:
            return title, {"x": w // 2, "y": (top + bottom) // 2}


def _prepare_bottom(w, h):
    activity = _fresh_settings("SETTINGS")
    screens = []
    # The API 34 log shows TopLevelStorage/Display controllers. If the
    # initial viewport ends on a gap, inspect the next viewport.
    for position in ("initial", "scrolled"):
        if position == "scrolled":
            x = str(w // 2)
            adb.shell("input", "swipe", x, str(h * 3 // 4), x, str(h // 3), "500")
        rows = _settings_rows(adb.ui(require_fresh=True))
        screens.append((activity, position, rows))
        target = _bottom_row(rows, w, h)
        if target:
            _wait_activity(SETTINGS, activity)
            settled = _settings_rows(adb.ui(require_fresh=True))
            assert _bottom_row(settled, w, h) == target, ("unstable Settings row", screens, settled)
            return activity, target, screens
    raise AssertionError(("no bottom Settings destination", w, h, screens))


@pytest.mark.emulator_smoke
def test_session_bottom_navigation(session_pair, token):
    client, identity = session_pair
    w, h = adb.screen_size()
    expected, (title, point), screens = _prepare_bottom(w, h)
    _start_session(token, client, identity, SETTINGS, lambda: _wait_activity(SETTINGS, expected))
    pill = _session_button("Session", click=False)
    assert pill["front"] == SETTINGS and " · Active · " in pill["description"], pill
    assert pill["width"] < w // 3 and pill["bottom"] < h // 3
    # Use a Settings navigation row in the old strip's footprint. Stay clear
    # of switches and the OS navigation area. Never approve a system-bar tap.
    windows = adb.hook("input_windows")["windows"]
    bars = [v for v in windows if v["type"] == 3 and v["bounds"][2] - v["bounds"][0] >= w // 2]
    assert bars, windows
    for bar in bars:
        l, t, r, b = bar["bounds"]
        if bar["rootless"] and b > t:
            _, result = adb.http("POST", "/v1/tap", client, {"x": (l + r) // 2, "y": (t + b) // 2})
            assert not result["ok"] and "try again" in result["error"], result
            assert adb.prompt_allow() is None
    bottom = min([v["bounds"][1] for v in bars if v["bounds"][1] > h * .8] + [int(h * .96)])
    rows = _session_nodes(client, "interactive,visible")
    x, y = point["x"], point["y"]
    assert .86 * h < y < bottom - 10, (point, bars, screens)
    # Flat interactive dumps combine title and summary in the parent label.
    assert any((row.get("label") or row.get("text", "")).split(" / ")[0] == title
               and l < x < r and t < y < b
               for row in rows for l, t, r, b in [row["bounds"]]), (title, point, screens, rows)
    before = adb.top_activity()
    assert before == expected, (before, screens)
    _, result = _approved_http("POST", "/v1/tap", client, point, timeout=30)
    assert result["ok"] and result["data"]["performed"], result
    deadline = time.monotonic() + 6
    while True:
        after = adb.top_activity()
        if after.startswith(SETTINGS + "/") and after != before:
            break
        assert time.monotonic() < deadline, ("bottom tap had no effect", title, point, screens, after)
        time.sleep(.2)


def _keyboard_bounds():
    deadline = time.monotonic() + 6
    previous = None
    while True:
        imes = [v["bounds"] for v in adb.hook("input_windows")["windows"] if v["type"] == 2]
        bounds = imes[0] if len(imes) == 1 else None
        if bounds and bounds == previous and bounds[3] > bounds[1]:
            return bounds
        previous = bounds
        assert time.monotonic() < deadline, ("no stable visible keyboard", imes)
        time.sleep(.25)


def _labels(nodes):
    return list(dict.fromkeys(value[:60] for n in nodes
                              for key in ("text", "content-desc", "label", "desc")
                              if (value := n.get(key))))[:24]


def _device_name_target(client):
    w, h = adb.screen_size()
    screens = []
    for position in range(4):
        if position:
            adb.shell("input", "swipe", str(w // 2), str(h * 3 // 4), str(w // 2), str(h // 3), "500")
            time.sleep(.5)
        previous = None
        deadline = time.monotonic() + 8
        while True:
            nodes = _session_nodes(client)
            targets = [n["bounds"] for n in nodes
                       if "Device name" in (n.get("text"), n.get("desc"))]
            if not targets:
                targets = [n["bounds"] for n in nodes
                           if (n.get("label") or "").split(" / ")[0] == "Device name"]
            labels = _labels(nodes)
            snapshot = (len(nodes), labels, targets)
            if labels and snapshot == previous:
                screens.append((position, snapshot))
                if targets:
                    assert len(targets) == 1, ("ambiguous Device name", screens)
                    return targets[0]
                break
            previous = snapshot
            assert time.monotonic() < deadline, ("unsettled Device info", screens, snapshot)
            time.sleep(.25)
    raise AssertionError(("missing Device name", screens))


def _space_point(nodes, ime, display, method):
    l, t, r, b = ime
    if not (0 <= l < r and 0 <= t < b):
        return None
    keys = [n for n in nodes if any((n.get(k) or "").strip().casefold() == "space"
                                    for k in ("desc", "text"))]
    if keys:
        if len(keys) == 1 and len(keys[0].get("bounds") or []) == 4:
            x, y, right, bottom = keys[0]["bounds"]
            if l <= x < right <= r and t <= y < bottom <= b:
                return (x + right) // 2, (y + bottom) // 2
        return None

    # Pixel 6, API 34 Gboard, run 52804071067. The old 8/9 tap at
    # (540,2302) hit DeadZone at local y=28: navigation starts at 2274.
    # With bottom 2400, floor(height/9)=98 implies height 882..890.
    # Aim halfway across, half a row above navigation (header + 4 rows).
    if (display == (1080, 2400) and (l, r, b) == (0, 1080, 2400)
            and 882 <= b - t <= 890 and method.startswith("com.google.android.inputmethod.latin/")):
        key_bottom = b - 126  # 48 dp at 420 dpi, matching the logged dead zone
        return (l + r) // 2, key_bottom - (key_bottom - t) // 10


def _space_target(client, bounds, pill, pause):
    display = adb.current_screen_size()
    method = adb.shell("settings", "get", "secure", "default_input_method").strip()
    deadline = time.monotonic() + 6
    previous = None
    while True:
        nodes = _session_nodes(client)
        editors = [n for n in nodes if n.get("class", "").endswith("EditText")]
        editor = editors[0] if len(editors) == 1 else {}
        # Flat dumps omit focus. Check the IME client's served view for
        # android:id/edit and the View.toString() input-focus flag (.F...).
        state = adb.shell("dumpsys", "input_method")
        served = re.findall(r"mServedView=([^}\n]+)", state)
        # Run 52807572440 shows .F...... and .F.P..ID for the same
        # focused view. Keep its identity, excluding transient draw flags.
        # dumpsys can repeat mServedView for the same editor (run 52810817791).
        focused_ids = re.findall(
            r"EditText\{(\S+) V\S+ \SF\S* [^}\n]*android:id/edit\b",
            "\n".join(served))
        focused = sorted(set(focused_ids))
        imes = [v["bounds"] for v in adb.hook("input_windows")["windows"] if v["type"] == 2]
        point = _space_point(nodes, bounds, display, method)
        box = editor.get("bounds") or []
        snapshot = dict(tap=point, ime=imes, focused=focused, editor=box, text=editor.get("text"))
        changed = [k for k in snapshot if previous is None or snapshot[k] != previous[k]]
        checks = dict(target=point is not None, ime_count=len(imes) == 1,
                      ime_bounds=imes == [bounds], focus=len(focused) == 1,
                      editor_count=len(editors) == 1, editor_text=isinstance(editor.get("text"), str),
                      editor_above=len(box) == 4 and box[1] < box[3] <= bounds[1],
                      pill_above=pill["bottom"] <= bounds[1], pause_above=pause["bottom"] <= bounds[1],
                      snapshot_identical=not changed)
        info = dict(tap=point, ime=imes, expected=bounds, editor=box, editors=len(editors),
                    focused=focused, served=served, pill=pill, pause=pause,
                    display=display, method=method, labels=_labels(nodes))
        # Format explicitly so pytest cannot elide failed checks in JUnit.
        if not checks["pill_above"] or not checks["pause_above"] or time.monotonic() >= deadline:
            raise AssertionError(f"unverified keyboard target {checks=} {changed=} {info=}")
        if all(checks.values()):
            return point, editor["text"], info
        previous = snapshot
        time.sleep(.25)


@pytest.mark.emulator_smoke
def test_session_keyboard_and_user_controls(session_pair, token):
    client, identity = session_pair
    # Edit the emulator name locally, then cancel without saving.
    key = "show_ime_with_hard_keyboard"
    original = adb.shell("settings", "get", "secure", key).strip()

    try:
        adb.shell("settings", "put", "secure", key, "1")
        _start_session(token, client, identity, SETTINGS, lambda: _fresh_settings("DEVICE_INFO_SETTINGS"))
        l, t, r, b = _device_name_target(client)
        adb.shell("input", "tap", str((l + r) // 2), str((t + b) // 2))

        # The editor is a Settings dialog. The IME is a separate window;
        # appRoot resolves through it to the focused application.
        nodes = []

        def field():
            nonlocal nodes
            nodes = _session_nodes(client)
            return next((n for n in nodes if n.get("class", "").endswith("EditText")), None)

        deadline = time.monotonic() + 6
        previous = None
        while True:
            editor = field()
            if editor and editor["bounds"] == previous:
                break
            previous = editor["bounds"] if editor else None
            assert time.monotonic() < deadline, ("Device name editor did not settle", _labels(nodes))
            time.sleep(.25)
        l, t, r, b = editor["bounds"]
        adb.shell("input", "tap", str((l + r) // 2), str((t + b) // 2))
        bounds = _keyboard_bounds()
        pill = _session_button("Session", click=False)
        assert pill["front"] == SETTINGS and " · Active · " in pill["description"], pill
        assert pill["bottom"] <= bounds[1], (pill, bounds)
        _user_tap(pill)
        pause = _session_button("Pause", click=False)
        space, before, info = _space_target(client, bounds, pill, pause)
        adb.shell("input", "tap", *map(str, space))
        deadline = time.monotonic() + 4
        while True:
            editor = field()
            assert editor, ("Device name editor disappeared after space", info, _labels(nodes))
            after = editor.get("text", "")
            if after.count(" ") == before.count(" ") + 1:
                break
            assert time.monotonic() < deadline, ("bottom-row space did not reach the editor", info, _labels(nodes))
            time.sleep(.2)
        _user_tap(_session_button("Pause", click=False))
        assert "paused" in adb.http("POST", "/v1/dump", client, {})[1]["error"]
        assert _session_button("Resume", click=False)["status"].startswith("Paused")
        _user_tap(_session_button("Stop", click=False))
        assert adb.rules(identity) == [f"false type {SETTINGS}"]
        assert adb.hook("mode", id=identity) == {"mode": "ask"}
    finally:
        if original == "null":
            adb.shell("settings", "delete", "secure", key)
        else:
            adb.shell("settings", "put", "secure", key, original)
        # Discard the unsaved dialog even if the IME is still open.
        _fresh_settings("SETTINGS")
