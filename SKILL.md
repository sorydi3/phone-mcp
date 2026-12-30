---
name: mimic
description: Drive an android device from a shell with the `mimic` cli -- read the on-screen accessibility tree (filtered/queried on-device to stay small) and tap, swipe, click, type, scroll, and navigate. Use for ui automation on a connected/termux android device. Covers setup, every subcommand, and how to keep agent context small.
---

# mimic cli

`mimic` is a shell command that reads and acts on an android device's
accessibility tree: dump/query the ui, then tap, swipe, click, type, scroll, and
navigate. it talks to the **Phone MCP** app (`com.sorydi3.phonemcp`) over whatever transport is
available and auto-selects one, so you just run `mimic <command>`.

## setup (one time)

1. install and open the **Phone MCP** app; enable its accessibility
   service when prompted.
2. turn on at least one surface (the **local http** surface is the most portable).
3. tap **start pairing** in the app, then pair the cli with the shown code:
   ```
   mimic pair 491431     # one-time code; pairs over http or intents
   ```
   this mints a per-client token saved at `~/.config/mimic/token` and used
   automatically. (for a client that cannot pair, tap **reveal legacy token** and
   `mimic set-token <token>`.) the code is one-time and only valid while the
   pairing window is open.

check it works:
```
mimic status            # -> {"ok":true,"data":{"service_enabled":true,...}}
```

## output (json)

every command prints a json envelope on stdout and exits nonzero on error:

```
{"ok": true, "data": <payload>}
{"ok": false, "error": "..."}
```

parse it as json -- that is the intended interface, and it needs no extra tools.
`data` is the payload: an object/array for tree/flat dumps and status, a string
for `--format compact` (newline-joined lines; json-escaped, so a parser restores
the tabs/newlines), and `{"performed":true}` for actions.

don't have the cli yet? copy it from a checkout of the Phone MCP repo (the app does not
serve it). from the repo root:
```
cp cli/mimic ~/.local/bin/mimic && chmod +x ~/.local/bin/mimic
```
to update the cli or this skill doc, copy them again from a checkout that matches
the installed app version.

## keep context small (do this for agent use)

the full tree is large. narrow it **on the device** instead of dumping
everything and filtering locally:

- **reach for `find` first.** you usually know what you want:
  ```
  mimic find "sign in"
  ```
- **filter when you must dump:** `--filter interactive` keeps nodes carrying an
  action (click, long-click, edit, scroll, check); `--filter text` keeps
  text-bearing nodes; `--filter visible` keeps what is on screen. **combine them
  with a comma** -- every one must pass:
  ```
  mimic dump --filter interactive,visible --format compact
  ```
  that is the survey to reach for: what is on screen *and* actionable. without
  `visible` the tree also holds rows below the fold, whose coordinates are
  off-screen (often negative) and never meaningful to tap.
- **use the compact format:** `data` becomes a single newline-joined string of
  `cx,cy<TAB>class<TAB>label<TAB>id` lines -- the cheapest representation, and the
  leading `cx,cy` is exactly where to tap.
- **trim further:** `--fields center,label,id`, `--max-depth N`, `--package PKG`.
  in compact, `--fields` picks the columns and their order, so
  `--fields center,label,actions` tells you where to tap, what it is called, and
  what it supports.

### labels come from the row, not just the node

android's dominant pattern puts a row's name in child `TextView`s of a clickable
container, so mimic gives a node with an action but no text of its own the text of
its descendants. a settings screen reads as:

```
504,439	LinearLayout	Network & internet / Mobile, Wi-Fi, hotspot
504,608	LinearLayout	Connected devices / Bluetooth, pairing
```

rather than a column of unnamed `LinearLayout`s. the title and its summary are
joined with ` / `, since the summary is often what tells two rows apart. in json,
`text`/`desc` stay the node's own and `label` appears only when it was borrowed --
so a node with `text` named itself, and a node with only `label` took it from its
children.

to act on a row, tap its `cx,cy` -- that is what the first column is for. a
joined label is not a queryable string (no single node holds it), so
`click --text` wants a substring that one node really has:

```
mimic click --text "Network & internet"     # the title: a real node's text
mimic tap 504 439                           # or just the coordinates
```

`click` walks up from the matched node to the nearest clickable ancestor, so
clicking the title hits the row. If that control changes or fails, the click stops.
It never retries on a parent or taps the coordinates.

## commands

```
mimic status                          service enabled? which surfaces are on?

view (filtering/query run on-device):
  mimic dump [--filter interactive|text|visible|all]   comma-combine to require
                                                       several: interactive,visible
            [--format tree|flat|compact]
            [--max-depth N] [--package PKG]
            [--fields class,text,desc,label,id,bounds,center,actions]
                                                       in compact these are the
                                                       columns, in the order given
  mimic find QUERY [--by text|id|class|desc]
                  [--match exact|contains|regex]
                  [+ any dump option]
  mimic wait QUERY [--by ...] [--match ...] [--timeout SECONDS] [+ any dump option]
                  poll the active window until a node matches; returns the matches,
                  or fails on timeout (default 10s). prefer this over sleeping.
                  long waits need the http surface (intents is capped ~8s).

interact (stateless -- targets re-resolve every call):
  mimic tap        X Y [--duration MS]
  mimic longpress  X Y [--duration MS]
  mimic swipe      X1 Y1 X2 Y2 [--duration MS]
  mimic click      X Y | --id ID | --text T | --class C | --desc D [--match M]
  mimic text       VALUE [--id ID | --text T | --class C | --desc D] [--match M]
                   (no target -> types into the currently focused field)
  mimic scroll     up|down|left|right [QUERY] [--match M] [--timeout S] [--steps N]
                            [--by ...] [--skip-visible] [+ any dump option with QUERY]
                   with QUERY: scroll until a node matching it is on screen, then
                   return the match (already-visible -> returns at once; this is
                   scroll-into-view). it matches only visible nodes -- scrolling
                   past off-screen tree rows -- and stops at the end of the content
                   or the timeout. --skip-visible ignores matches already shown and
                   finds the next occurrence in the scroll direction (e.g. an
                   earlier chat message). without a QUERY: one scroll (or --steps
                   N). direction is the content reveal: down reveals lower content,
                   right reveals further right.
  mimic back | home | recents | notifications

discover and launch apps:
  mimic packages [QUERY] [--fuzzy]      list launchable apps as {package,label,component};
                                        --fuzzy tolerates typos (edit distance)
  mimic launch PACKAGE [--wait]         launch an app; --wait blocks until it is foreground
  mimic launch --component PKG/.ACT     launch an explicit activity (e.g. from packages)
  mimic launch --action ACTION [--uri URI] [--package PKG]
  mimic launch --uri URI                open a uri (ACTION_VIEW)
                  (every launch requires one-time approval, including packages and listed components)
                  (launch --wait [--timeout S] returns {"launched":true,"foreground":bool})
                  (--package with --component must name the same app; an --action/--uri
                  that several apps handle, with no default, needs --package)

screenshot (LAST RESORT -- see below):
  mimic screenshot [PATH] [--format png|jpeg] [--quality 1-100] [--scale 0-1]

setup (tap "start pairing" in the app first):
  mimic pair [CODE] [LABEL]             exchange a one-time code for a per-client token
  mimic set-token [TOKEN]               save a legacy token revealed in the app
```

## screenshot is a last resort

prefer the text tree (`dump`/`find`) for almost everything -- it is far cheaper
in tokens, gives you exact tap coordinates and ids, and is reliable. only reach
for `screenshot` when the tree is genuinely insufficient: canvas/`SurfaceView`
content, webview/game pixels, images, or visual state the accessibility tree does
not expose. `mimic screenshot` writes a png to a unique `/tmp` file (or `PATH`) and
prints the path; pass `--scale 0.5` / `--format jpeg` to shrink it. it is
rate-limited by android to about one per second.

note: `launch` is subject to android background-activity-launch rules -- it is
reliable when the device is unlocked and the app was recently foreground; a
purely background launch may be blocked by the system.

output is the json envelope on stdout (see "output (json)" above); a failed
command prints its error to stderr and exits nonzero.

## recipes

```
# what can i interact with on this screen?
mimic dump --filter interactive,visible --format compact

# the same, plus what each row supports (click? scroll?)
mimic dump --filter interactive,visible --format compact --fields center,label,actions

# fill in a form (never a password: ask the user to type it)
mimic click --id com.example.app:id/username
mimic text "alice" --id com.example.app:id/username
mimic click --text "next" --match contains

# scroll to a control, then re-survey
mimic scroll down "battery"               # keep scrolling until "battery" appears
mimic find EditText --by class            # the editable fields now on screen

# find by regex, then tap its coordinates from the compact line
mimic find "^\\$[0-9]+" --match regex --format compact
mimic tap 712 980

# open an app, then a url
mimic launch com.android.settings
mimic launch --uri https://example.com
```

## transports (usually automatic)

the cli auto-selects, best first: the localhost **http** surface if it answers,
else **adb** if a device is connected (works over usb or wireless debugging),
else **termux-am**, else bare **am**. override if needed:

- `MIMIC_TRANSPORT=http|intents`  force a transport.
- `MIMIC_HOST=host:port`          http endpoint (default `127.0.0.1:8473`).
- `MIMIC_AM="adb shell am"`       a specific `am` for the intents transport.
- `MIMIC_HOME=/path`              token directory (default `~/.config/mimic`).

note: plain `am` run as a normal app (termux, or termux inside proot) can send a
command but cannot return its result -- if reads come back empty, turn on the
app's **http** surface and the cli will use it.

## troubleshooting

- `no token`: run `mimic pair` or `mimic set-token`.
- `clock checkpoint unavailable; retry shortly` (HTTP 503) means the phone could
  not save its clock record in time. Retry the same request. The pairing attempt
  was not spent. If it persists, check free space and tap **save again** under
  **Settings > Assistants**.
- `unauthorized: token expired`: tokens work for 30 days. ask the user to tap **renew** for this client under
  **Settings > Assistants** in the app (the same token then works again), or to pair again. `status` has `token_expires`
  (milliseconds since 1970), so you can tell them in time. if the device's clock was set back by a day or
  more, every client gets this, and pairing fails too: ask the user to look there.
- `unauthorized`: the token is not known, or was revoked; pair again.
- `no response`: the selected surface is off, or on-device `am` cannot return a
  result -- enable the http surface in the app.
- `accessibility service not enabled`: enable it in accessibility settings.
- `no node matched query`: widen the query or `--match contains`; confirm with
  `mimic find`.
- `permission_required` means the request needs on-device approval. If it timed
  out, retry when the user can answer. After 15 minutes of continuous keep-awake use, the next eligible interactive
  action requires fresh approval even during a session.
  A ten-minute session covers eligible reads, vertical scrolling and Back for one client
  and app. Back may discard unsaved edits. Other gated actions need approval each time.
  Legacy allows cannot bypass approval. Stop clears allows and keeps denials.
  Pause suspends access until the user resumes. Turn off disables every surface.
  The cap survives restart. A cap-only answer applies once and saves no rule.
  HTTP and MCP wait up to 120 seconds, intents up to 8 seconds.
  Authenticated status reports the caller’s `keep_awake.active` and `remaining_ms`.
  `permission_denied` means the user (or a saved rule)
  rejected it; do not retry blindly.
- `permission_required: the device is busy`: another request's prompt or command was in the way,
  so the user was not asked. run the command again a little later.
- `duration is at most 8000 ms`: the limit for one gesture. over intents it is about 6000 ms.
- `too little time is left for a gesture`: over intents, a gesture needs its duration and 3 more
  seconds, out of 9 that also cover the wait for an approval. nothing was done, and an approval just
  given for it is not remembered: run it again, and the user may be asked again, or use http.
- `scrolled N of M times, and no time is left`: over intents, only a few `--steps` fit in one
  command. N were done: run it again for the rest, or use http. if N is 0, an approval just given for
  it is not remembered.
- `refused: another gesture is still going on`: try again.
- `paused: session interrupted` or `paused or approval expired` means access stopped.
  Ask the user to check the foreground app and resume or start a new session.
- `cannot verify target` or `Control changed since approval` means the target was
  unavailable or changed. Inspect a fresh dump before requesting approval again.
- `Value too long for approval` means an argument exceeded 2000 characters.
  Shorten it with the user's agreement. Existing field contents may be abbreviated.
- `blocked`: the app to launch, or one on screen, is off limits to every client (banks,
  password managers, and the like). no approval changes that; do not try to get around it.
- `refused: password field`: password fields read as `[password]`, and cannot be tapped, typed
  into, or be in a screenshot. ask the user to fill them in.
- `refused: only the user can operate Phone MCP's own screen`: go to another app first. it also
  comes up while another client's approval prompt is showing.
- `cannot tell which apps are on screen`: usually a transition; try again.
- `refused: the app in front changed`: a command is only for the app that was in front when it
  was allowed. dump the screen again before going on. after `launch`, use `--wait` before
  `wait` or anything else on the new app.
- `refused: that part of the screen belongs to another app`: split screen, or something
  floating on top. use coordinates inside the app in front.
- `refused: that element is no longer on screen`: find it again.
- `refused: the screen kept changing during the screenshot`: let it settle, then try again.
- `too little time is left to run this`: over intents, the wait for an approval or for the device took
  up the 9 seconds there are. nothing was done: run it again, or use http.
- `audit_unavailable`: the device cannot write or check its audit log, so it refuses every command but `status`. try
  once more; if it stays, ask the user to free some space, or to look at the app's **Activity** tab.
- `rate_limited` (http 429): more than 10 requests per second, more than 3 at the same time, or more
  than 4 open connections from one vpn address. wait a second, and run commands one after another.
- `busy` (http 503): too many requests are waiting, or this one waited for 10 seconds. nothing was
  done; try again in a second. if very many come at once, some connections are closed without an answer.
- `malformed or oversized request` (http 400): all headers together may have 32 KiB, the body 1 MiB,
  or 4 KiB for `/pair`.
- `label too long` when pairing: 64 characters at most. the code is still good, so try again with a shorter one.
- `the request took too long to arrive` (http 408): send the whole request within 5 to 10 seconds.
  waiting for the user's approval does not count.

## mcp client config

the app hosts an mcp server, so an agent can use the same view/interact commands
as mcp tools without the cli. point any mcp client at the **streamable http**
endpoint and send the auth header:

- transport / type: `http` (streamable http; some clients call it `streamable-http`)
- url: `http://127.0.0.1:8473/mcp`
- headers: `x-mimic-token: <token>`

most clients take a json entry; the exact keys vary by client, but the shape is:

```json
{
  "mcpServers": {
    "mimic": {
      "type": "http",
      "url": "http://127.0.0.1:8473/mcp",
      "headers": { "x-mimic-token": "PASTE_TOKEN" }
    }
  }
}
```

if the client runs on a different host than the phone, forward the port with
`adb forward tcp:8473 tcp:8473`, or, with both on the same tailnet, set the bind
interface to the phone's tailscale address in the app and use that ip (the app shows
and copies the address). mimic only offers 100.64.0.0/10 addresses on a vpn tunnel,
but it cannot tell tailscale from another vpn, so first check that the ip matches
the one in the tailscale app. no other interface can be bound. while the vpn is down
the server falls back to `127.0.0.1`: in `status`, `bind` is the address in use (null
if the server is off) and `bind_saved` is the chosen one.
the tools are `mimic_dump`, `mimic_find`, `mimic_wait`, `mimic_tap`,
`mimic_long_press`, `mimic_swipe`, `mimic_scroll`, `mimic_click`, `mimic_set_text`,
`mimic_global`, `mimic_packages`, `mimic_launch`, `mimic_status`; their arguments
mirror the cli flags. action tools answer with a plain success message and an
`isError` flag, not a raw json blob.

the rest api and raw intent protocol are documented in [DESIGN.md](DESIGN.md).
