"""shared adb + surface helpers for the e2e tests and verify_device.py.

drives the device over `adb`: install, enable accessibility, reveal the token and
toggle surfaces through the ui, then exercise the intents, http, and mcp surfaces.
"""

import base64
import http.client as http_client
import json
import os
import pathlib
import re
import shlex
import socket
import subprocess
import tempfile
import time
import urllib.error
import urllib.request
import uuid
import xml.etree.ElementTree as ET

PKG = "com.sorydi3.phonemcp"  # the applicationId
CLASSES = "com.khimaros.mimic"  # the namespace. it differs, so "PKG/.Class" names no class
ACTIVITY = f"{PKG}/{CLASSES}.MainActivity"
SERVICE = f"{PKG}/{CLASSES}.MimicService"
RECEIVER = f"{PKG}/{CLASSES}.CommandReceiver"
HOOKS = f"{PKG}/{CLASSES}.TestHooks"  # debug builds only
ACTION = PKG + ".action."
PORT = 8473
BASE = f"http://127.0.0.1:{PORT}"

APK = pathlib.Path(__file__).resolve().parents[1] / "app/build/outputs/apk/debug/app-debug.apk"
CLI = pathlib.Path(__file__).resolve().parents[1] / "cli/mimic"

_DATA_RE = re.compile(r'data="([^"]*)"')
_CODE_RE = re.compile(r"(\d{6})")
_TOKEN_RE = re.compile(r"([A-Za-z0-9_-]{24,})")


def adb(*args):
    return subprocess.run(["adb", *args], capture_output=True, text=True)


def shell(*parts):
    return adb("shell", " ".join(shlex.quote(p) for p in parts)).stdout


def device_available():
    try:
        out = subprocess.run(["adb", "get-state"], capture_output=True, text=True)
    except FileNotFoundError:
        return False
    return out.returncode == 0 and out.stdout.strip() == "device"


def wake():
    """turn the screen on if it slept. does not dismiss a keyguard -- see locked()."""
    if "mScreenState=OFF" in shell("dumpsys", "nfc"):
        shell("input", "keyevent", "KEYCODE_WAKEUP")
        time.sleep(1.0)


def locked():
    """is a keyguard covering the screen? the ui harness drives the app through
    uiautomator, which sees the lock screen rather than the app, so every fixture
    would otherwise fail with an unrelated 'widget not found'."""
    return "isKeyguardShowing=true" in shell("dumpsys", "window")


# ---- setup ----

def install():
    adb("install", "-r", "-g", str(APK)).check_returncode()
    # Settings hides application overlays on API 34. Explicitly select
    # the app's accessibility overlay on the isolated smoke emulator.
    mode = "ignore" if os.environ.get("MIMIC_ACCESSIBILITY_OVERLAY") == "1" else "allow"
    adb("shell", "appops", "set", PKG, "SYSTEM_ALERT_WINDOW", mode).check_returncode()
    if mode == "ignore":
        state = shell("appops", "get", PKG, "SYSTEM_ALERT_WINDOW")
        assert "SYSTEM_ALERT_WINDOW: ignore" in state, state


def enable_accessibility():
    current = shell("settings", "get", "secure", "enabled_accessibility_services").strip()
    if SERVICE not in current:
        merged = SERVICE if current in ("", "null") else f"{current}:{SERVICE}"
        shell("settings", "put", "secure", "enabled_accessibility_services", merged)
    shell("settings", "put", "secure", "accessibility_enabled", "1")
    time.sleep(1.5)


def disable_accessibility():
    """switch the service off, and leave those of other apps as they are."""
    others = [s for s in shell("settings", "get", "secure", "enabled_accessibility_services").strip().split(":")
              if s not in ("", "null", SERVICE)]
    if others:
        shell("settings", "put", "secure", "enabled_accessibility_services", ":".join(others))
    else:
        shell("settings", "delete", "secure", "enabled_accessibility_services")
    time.sleep(1.0)


def launch():
    shell("am", "start", "-n", ACTIVITY)
    time.sleep(1.5)


def forward():
    """map the host port to the device's, and prove THIS device got it.

    the host side of a forward is global across adb servers, but `adb forward`
    reports success either way -- so when another server (another phone, or an
    emulator on another lane) already holds the port, every http request quietly
    goes to THAT device. the suite then installs onto one device and tests
    another, which shows up as unauthorized-everywhere if the tokens differ and,
    far worse, as a green run if they happen not to."""
    adb("forward", f"tcp:{PORT}", f"tcp:{PORT}")
    # match on the serial, not just the port: a server adopts every running
    # emulator whatever --one-device says, so "some device here holds it" is not
    # "the device under test holds it".
    serial = adb("get-serialno").stdout.strip()
    held = [ln.split() for ln in adb("forward", "--list").stdout.splitlines()]
    port = f"tcp:{PORT}"
    if not any(len(p) >= 2 and p[0] == serial and p[1] == port for p in held):
        owner = next((p[0] for p in held if len(p) >= 2 and p[1] == port), "another adb server")
        raise AssertionError(
            f"host port {PORT} is forwarded to {owner}, not to {serial}, so http "
            f"requests would reach a different device than the one under test. "
            f"free it with `adb forward --remove {port}` on whichever server holds it."
        )


# ---- ui automation ----

def ui(*, require_fresh=False):
    if not require_fresh:
        shell("uiautomator", "dump", "/sdcard/mimic_e2e.xml")
        return ET.fromstring(adb("shell", "cat", "/sdcard/mimic_e2e.xml").stdout)

    # Only retry this pre-approval observation. A failed dump can exit zero.
    failures = []
    for attempt in range(3):
        if attempt:
            time.sleep(0.3)
        path = f"/sdcard/mimic_e2e_{uuid.uuid4().hex}.xml"
        try:
            dump = adb("shell", "uiautomator", "dump", path)
            detail = f"dump rc={dump.returncode} stderr={dump.stderr!r} stdout={dump.stdout!r}"
            if dump.returncode == 0 and "dumped to:" in dump.stdout:
                read = adb("shell", "cat", path)
                detail += f" cat rc={read.returncode} stderr={read.stderr!r}"
                if read.returncode == 0:
                    try:
                        root = ET.fromstring(read.stdout)
                    except ET.ParseError as error:
                        detail += f" invalid XML: {error}"
                    else:
                        if root.tag == "hierarchy":
                            return root
                        detail += f" unexpected root {root.tag!r}"
            failures.append(detail)
        finally:
            adb("shell", "rm", "-f", path)
    raise AssertionError(("no fresh hierarchy, labels unavailable", failures))


def select_tab(name):
    """Open a main tab or a Settings section by its stable resource ID."""
    launch()
    route = ["settings", name] if name in ("clients", "blocked", "surfaces") else [name]
    for section in route:
        target = next((n for n in ui().iter("node")
                       if n.get("resource-id") == f"{PKG}:id/tab_{section}"), None)
        assert target is not None, f"tab not found: {section}"
        tap_node(target)


def node_with(root, needle):
    # case-insensitive: platform buttons render their text upper-cased.
    needle = needle.lower()
    for n in root.iter("node"):
        blob = ((n.get("text") or "") + " " + (n.get("content-desc") or "")).lower()
        if needle in blob:
            return n
    return None


def _center(node):
    l, t, r, b = map(int, re.findall(r"\d+", node.get("bounds")))
    return (l + r) // 2, (t + b) // 2


def tap_node(node):
    x, y = _center(node)
    shell("input", "tap", str(x), str(y))
    time.sleep(0.6)


def find_scrolling(needle):
    """scroll the screen (top first) until a node matching needle is on-screen."""
    w, h = screen_size()
    for _ in range(5):  # to the top
        shell("input", "swipe", str(w // 2), str(int(h * 0.3)), str(w // 2), str(int(h * 0.85)), "150")
        time.sleep(0.15)
    for _ in range(10):
        node = node_with(ui(), needle)
        if node is not None:
            t, b = (lambda v: (v[1], v[3]))(list(map(int, re.findall(r"\d+", node.get("bounds")))))
            if 0 <= (t + b) // 2 <= h - 120:
                return node
        shell("input", "swipe", str(w // 2), str(int(h * 0.7)), str(w // 2), str(int(h * 0.3)), "150")
        time.sleep(0.3)
    return None


def tap_button(text):
    """scroll down to the button with exactly this text and tap it: a message in the ui
    may have the same words in it."""
    w, h = screen_size()
    for _ in range(12):
        for n in ui().iter("node"):
            if (n.get("class") or "").endswith("Button") and (n.get("text") or "").strip().lower() == text.lower():
                _, t, _, b = map(int, re.findall(r"\d+", n.get("bounds")))
                if 0 <= (t + b) // 2 <= h - 120:
                    return tap_node(n)
        shell("input", "swipe", str(w // 2), str(int(h * 0.7)), str(w // 2), str(int(h * 0.3)), "150")
        time.sleep(0.3)
    raise AssertionError(f"button not found: {text}")


def ensure_switch(label, desired=True):
    node = find_scrolling(label)
    if node is None:
        ids = [n.get("resource-id") for n in ui().iter("node") if n.get("resource-id")]
        raise AssertionError(f"switch not found: {label}, visible IDs: {ids}")
    if (node.get("checked") == "true") != desired:
        tap_node(node)


def scroll_top():
    """scroll the onboarding screen to the top so top widgets are in the dump."""
    w, h = screen_size()
    for _ in range(3):
        shell("input", "swipe", str(w // 2), str(int(h * 0.3)), str(w // 2), str(int(h * 0.85)), "200")
        time.sleep(0.2)


def reveal_token():
    """reveal a legacy token in the ui (the manual-config path) and return it.
    first clears any clients/grants accumulated across prior runs (data survives
    a -r reinstall) so the onboarding screen stays short and predictable."""
    select_tab("clients")
    clear = find_scrolling("revoke all")
    if clear is not None:
        tap_node(clear)
        time.sleep(0.4)
    scroll_top()
    before = _creds_text()
    tap_node(node_with(ui(), "reveal legacy token"))
    text = _await_creds_change(before)
    m = _TOKEN_RE.search(text)
    assert m, f"token not found in ui: {text!r}"
    return m.group(1)


def shown_token():
    """the legacy token that the ui shows, or None."""
    m = _TOKEN_RE.search(_creds_text())
    return m.group(1) if m else None


def _creds_text():
    """the creds field uniquely contains "x-mimic-token"; the token is the only
    long base64url run in it."""
    node = node_with(ui(), "x-mimic-token")
    return (node.get("text") if node is not None else "") or ""


def _await_creds_change(before, timeout=5.0):
    """wait for the creds field to show a token the reveal tap actually produced.

    the field can still be showing a token from an earlier reveal -- one that the
    "revoke all" above has just invalidated. reading it without requiring a CHANGE
    cannot tell the new token from the stale one, so a tap that missed returns a
    revoked token and every later test fails as an unexplained 401."""
    deadline = time.monotonic() + timeout
    while True:
        text = _creds_text()
        if text and text != before:
            return text
        assert time.monotonic() < deadline, (
            f"credentials field never changed after tapping reveal (still {before!r}); "
            "the tap likely missed -- returning this token would fail every later "
            "test as unauthorized"
        )
        time.sleep(0.3)


def start_pairing():
    """open a pairing window in the ui and return the one-time code."""
    select_tab("clients")
    scroll_top()
    return tap_start_pairing()


def tap_start_pairing():
    """the same, with the top of the clients tab already showing: opening the tab may
    pause the activity, or start a new one."""
    tap_node(node_with(ui(), "start pairing"))
    creds = node_with(ui(), "pairing code")
    text = creds.get("text") if creds is not None else ""
    m = _CODE_RE.search(text or "")
    assert m, f"pairing code not found in ui: {text!r}"
    return m.group(1)


def http_pair(code, label="e2e"):
    """exchange a one-time code for a per-client token over the unauthenticated
    POST /pair route. returns (status, json)."""
    return http("POST", "/pair", "", {"code": code, "label": label})


def screen_size():
    m = re.search(r"(\d+)x(\d+)", shell("wm", "size"))
    return (int(m.group(1)), int(m.group(2))) if m else (1080, 2400)


def current_screen_size():
    """Display coordinates after rotation, when reported by WindowManager."""
    m = re.search(r"\bcur=(\d+)x(\d+)", shell("dumpsys", "window", "displays"))
    return (int(m[1]), int(m[2])) if m else None


def set_approval(value):
    """Exercise the legacy preference without relying on a removed UI toggle."""
    hook("switch", name="approval", value=str(value).lower())


def set_master(value):
    """toggle the global 'enable Phone MCP' kill switch (general tab); off disables
    every surface."""
    select_tab("settings")
    ensure_switch("enable Phone MCP", value)


def host_notifications():
    """count active mimic host-service notifications (0 when the server is off)."""
    return shell("dumpsys", "notification", "--noredact").count("pkg=" + PKG)


def revoke_in_ui(token_id):
    """tap the revoke button for a given client id (gui-only token management).
    the clients list updates live when a client pairs over http, so just open the
    clients tab and scroll the row into view."""
    select_tab("clients")
    needle = f"revoke {token_id}"
    w, h = screen_size()
    for _ in range(8):
        node = node_with(ui(), needle)
        if node is not None:
            l, t, r, b = map(int, re.findall(r"\d+", node.get("bounds")))
            if 0 <= (t + b) // 2 <= h - 100:  # comfortably on-screen
                tap_node(node)
                return
        shell("input", "swipe", str(w // 2), str(int(h * 0.7)), str(w // 2), str(int(h * 0.3)), "300")
        time.sleep(0.4)
    raise AssertionError(f"revoke button not reachable for client {token_id}")


# ---- listener and interfaces (needs root) ----
# a dummy interface named like a vpn tunnel stands in for a vpn: the app goes by the
# interface name, so this drives the real check without a vpn app. android's
# connectivity service does not track it, so the app gets no network callback and
# these exercise its timed recheck, the slower of the two paths.

def root(command):
    """run a shell command as root (aosp `su`, as on a userdebug emulator)."""
    return adb("shell", "su 0 sh -c " + shlex.quote(command))


def has_root():
    return root("id -u").stdout.strip() == "0"


def add_link_cmd(name, ip):
    return f"ip link add {name} type dummy && ip addr add {ip}/32 dev {name} && ip link set {name} up"


def del_link_cmd(name):
    return f"ip link del {name}"


def _local_addresses(state):
    """local ipv4 addresses of the sockets on port PORT in a kernel tcp state."""
    out = root("cat /proc/net/tcp /proc/net/tcp6").stdout
    found = set()
    for cols in (line.split() for line in out.splitlines()):
        if len(cols) < 4 or cols[3] != state or not cols[1].endswith(f":{PORT:04X}"):
            continue
        # little-endian hex; an ipv4 address is the last 4 bytes of a mapped ipv6.
        raw = bytes.fromhex(cols[1].split(":")[0][-8:])
        found.add(".".join(str(b) for b in reversed(raw)))
    return found


def listening():
    """the ipv4 addresses the kernel has port PORT open on, whatever the app says."""
    return _local_addresses("0A")


def connected():
    """the ipv4 addresses the server has established connections on."""
    return _local_addresses("01")


def wait_listening(ip, timeout=20):
    """wait until ip is the only address listened on."""
    deadline = time.monotonic() + timeout
    while (now := listening()) != {ip}:
        assert time.monotonic() < deadline, f"expected a listener on {ip} only, got {now}"
        time.sleep(0.5)


def healthz_cmd(ip):
    """device-side GET /healthz against ip; prints the raw response, if any."""
    return f"(printf 'GET /healthz HTTP/1.1\\r\\n\\r\\n'; sleep 1) | nc -w 3 {ip} {PORT}"


def open_conn(ip, data):
    """connect to ip from the device, send data, and leave the connection open.
    returns the process: its stdin sends more, its stdout is what the server sent."""
    p = subprocess.Popen(["adb", "shell", f"su 0 nc {ip} {PORT}"],
                         stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL)
    p.stdin.write(data)
    p.stdin.flush()
    deadline = time.monotonic() + 10
    while ip not in connected():
        if time.monotonic() >= deadline:
            p.kill()
            raise AssertionError(f"no connection to {ip} was established")
        time.sleep(0.3)
    return p


def finish_conn(p, data=b"", timeout=15):
    """send the rest of a request and return all the server sent, once it closes."""
    try:
        return p.communicate(data, timeout=timeout)[0]
    finally:
        p.kill()


def recreate():
    """restart the activity, not the process, so it lists the interfaces again."""
    shell("am", "start", "--activity-clear-task", "-n", ACTIVITY)
    time.sleep(1.5)


def open_bind_options():
    """open the bind spinner (surfaces tab) and return the dropdown's ui dump."""
    recreate()
    select_tab("surfaces")
    # the address line sits right below the spinner, so finding it shows both.
    assert find_scrolling("address:") is not None, "address line not found"
    spinner = next((n for n in ui().iter("node") if (n.get("class") or "").endswith("Spinner")), None)
    assert spinner is not None, "bind spinner not found"
    tap_node(spinner)
    return ui()


def choose_bind(needle):
    root_node = open_bind_options()
    option = node_with(root_node, needle)
    assert option is not None, f"bind option not offered: {needle}"
    tap_node(option)


# ---- surfaces ----

def broadcast(action, **extras):
    """intents surface over `adb shell am` (shell uid returns results)."""
    return _am_broadcast(["-n", RECEIVER, "-a", ACTION + action], extras)


def hook(op, **extras):
    """drive the debug build's TestHooks receiver and return its data."""
    resp = _am_broadcast(["-n", HOOKS], {"op": op, **extras})
    assert resp is not None and resp["ok"], f"test hook {op} failed: {resp}"
    return resp["data"]


def hook_then_die(op, **extras):
    """run a hook and kill the app the moment it reports success, then bring the app
    back. whatever the hook had not written to disk by then is gone."""
    before = app_pid()
    assert before
    # an answer means that the hook failed, and the app was not killed.
    resp = _am_broadcast(["-n", HOOKS], {"op": op, "die": "true", **extras})
    assert resp is None, f"test hook {op} failed: {resp}"
    # android leaves an accessibility service that died alone until it is switched off
    # and on again.
    disable_accessibility()
    enable_accessibility()
    launch()
    wait_http()
    assert app_pid() not in ("", before), "the app was not killed"


def set_surface(name, value):
    """switch intents|http|mcp without the ui, which an approval prompt covers."""
    hook("surface", surface=name, value="true" if value else "false")


def rules(token_id):
    """the remembered answers for a client, as "<allow> <class> <target>"."""
    return hook("rules", id=token_id)["rules"]


def _am_broadcast(target, extras):
    parts = ["am", "broadcast", *target]
    for k, v in extras.items():
        parts += ["--es", k, str(v)]
    out = shell(*parts)
    m = _DATA_RE.search(out)
    if not m:
        return None
    return json.loads(base64.b64decode(m.group(1)).decode())


def cli(args, token, timeout=30):
    """run the real cli/mimic shell script over the http surface and return
    (returncode, stdout). exercises the script itself, not just the surfaces."""
    home = tempfile.mkdtemp()
    (pathlib.Path(home) / "token").write_text(token)
    env = {**os.environ, "MIMIC_HOME": home, "MIMIC_TRANSPORT": "http", "MIMIC_HOST": f"127.0.0.1:{PORT}"}
    p = subprocess.run(["sh", str(CLI), *args], capture_output=True, text=True, env=env, timeout=timeout)
    return p.returncode, p.stdout


def http(method, path, token, body=None, timeout=5):
    data = json.dumps(body).encode() if body is not None else None
    req = urllib.request.Request(BASE + path, data=data, method=method)
    req.add_header("x-mimic-token", token)
    if data:
        req.add_header("content-type", "application/json")
    try:
        with urllib.request.urlopen(req, timeout=timeout) as r:
            return r.status, json.loads(r.read().decode())
    except urllib.error.HTTPError as e:
        return e.code, json.loads(e.read().decode())


def http_body(path, token, body):
    """POST a body exactly as given (bytes), returning (status, json)."""
    req = urllib.request.Request(BASE + path, data=body, method="POST")
    if path == "/mcp":
        req.add_header("content-type", "application/json")
    req.add_header("x-mimic-token", token)
    try:
        with urllib.request.urlopen(req, timeout=10) as r:
            return r.status, json.loads(r.read().decode())
    except urllib.error.HTTPError as e:
        return e.code, json.loads(e.read().decode())


def http_bytes(data):
    """send raw bytes to the server and return its raw response."""
    return drain(connect(data))


def connect(data):
    """connect to the server, send data, and leave the connection open."""
    s = socket.create_connection(("127.0.0.1", PORT), timeout=20)
    s.sendall(data)
    return s


def drain(s, data=b""):
    """send the rest of a request and return all the server sent, once it closes."""
    out = b""
    with s:
        try:
            s.sendall(data)
            while chunk := s.recv(4096):
                out += chunk
        except (ConnectionResetError, BrokenPipeError):
            pass  # closed without reading what was sent
    return out


def post_bytes(path, token, body):
    """a whole POST request, to send by hand."""
    data = json.dumps(body).encode()
    return (f"POST {path} HTTP/1.1\r\nx-mimic-token: {token}\r\n"
            "Content-Type: application/json\r\n"
            f"Content-Length: {len(data)}\r\n\r\n").encode() + data


def wait_http(timeout=15):
    """wait until the server answers, e.g. after it was restarted."""
    deadline = time.monotonic() + timeout
    while True:
        try:
            if http("GET", "/healthz", "")[0] == 200:
                return
        except (OSError, http_client.HTTPException):
            pass
        assert time.monotonic() < deadline, "the server did not come back"
        time.sleep(0.5)


def prompt_ui():
    """uiautomator may unbind the service, cancelling the pending prompt."""
    root = ET.Element("hierarchy")
    result = subprocess.run(
        ["adb", "shell", "content", "query", "--uri", f"content://{PKG}.prompt"],
        capture_output=True, text=True, check=True, timeout=5)
    match = re.fullmatch(r"Row: 0 snapshot=([A-Za-z0-9+/=]+)", result.stdout.strip())
    if not match:
        raise AssertionError(f"prompt provider query failed: {result.stderr.strip()}")
    for attrs in json.loads(base64.b64decode(match[1], validate=True))["nodes"]:
        ET.SubElement(root, "node", attrs)
    return root


def tap_prompt_button(button):
    """The debug provider also reports buttons below the ScrollView viewport."""
    resource = button.get("resource-id")
    label = button.get("text")
    w, h = current_screen_size() or screen_size()
    for _ in range(4):
        # Wait for the overlay to settle and use its current screen coordinates.
        time.sleep(0.5)
        current = next((n for n in prompt_ui().iter("node")
                        if n.get("resource-id") == resource and n.get("text") == label), None)
        assert current is not None, f"prompt button changed: {resource}"
        x, y = _center(current)
        if 0 < x < w and 0 < y < h - 120:
            # A short stationary press sends distinct down and up events.
            adb("shell", "input", "swipe", str(x), str(y), str(x), str(y), "100").check_returncode()
            try:
                wait_prompt(shown=False, timeout=4)
            except AssertionError:
                print(f"{resource} at {x},{y} on {w}x{h}, bounds {current.get('bounds')}")
                for line in shell("dumpsys", "input").splitlines():
                    if "touchableRegion" in line or "FocusedWindow" in line:
                        print(line)
                raise
            return
        shell("input", "swipe", str(w // 2), str(h * 2 // 3), str(w // 2), str(h // 3), "350")
    raise AssertionError(f"{resource} outside {w}x{h}: {current.get('bounds')}")


def prompt_allow():
    """the prompt's allow or acknowledge button, or None if no prompt is showing."""
    return next((node for node in prompt_ui().iter("node")
                 if node.get("resource-id") == f"{PKG}:id/prompt_allow"
                 and node.get("text", "").lower() in ("allow once", "acknowledge")), None)


def wait_prompt(shown=True, timeout=10):
    """wait until the approval prompt shows (and return its primary button) or is gone."""
    deadline = time.monotonic() + timeout
    while True:
        try:
            node = prompt_allow()
        except (subprocess.SubprocessError, AssertionError):
            # A failed provider query is never evidence that a prompt closed.
            if time.monotonic() >= deadline:
                raise
        else:
            if (node is not None) == shown:
                return node
            assert time.monotonic() < deadline, "no approval prompt" if shown else "the approval prompt stayed up"
        time.sleep(0.3)


def app_pid():
    """the app's process id: it changes if the app crashed and was restarted."""
    return shell("pidof", PKG).strip()


def mcp(token, method, params=None, rid=1):
    body = {"jsonrpc": "2.0", "id": rid, "method": method}
    if params is not None:
        body["params"] = params
    return http("POST", "/mcp", token, body)


def top_activity():
    out = adb("shell", "dumpsys activity activities").stdout
    m = re.search(r"topResumedActivity=\S+ u\d+ (\S+)", out)
    return m.group(1) if m else ""


def http_text(path):
    """GET a route with no token header, returning (status, body text)."""
    req = urllib.request.Request(BASE + path, method="GET")
    try:
        with urllib.request.urlopen(req, timeout=5) as r:
            return r.status, r.read().decode()
    except urllib.error.HTTPError as e:
        return e.code, e.read().decode()


def http_raw(path, token, body):
    """POST and return (status, content_type, raw bytes) -- for binary responses."""
    req = urllib.request.Request(BASE + path, data=json.dumps(body).encode(), method="POST")
    req.add_header("x-mimic-token", token)
    req.add_header("content-type", "application/json")
    try:
        with urllib.request.urlopen(req, timeout=10) as r:
            return r.status, r.headers.get("content-type", ""), r.read()
    except urllib.error.HTTPError as e:
        return e.code, e.headers.get("content-type", ""), e.read()
