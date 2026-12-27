# design

## overview

a single android app, package `com.khimaros.mimic`. one accessibility core is
exposed over three independent **surfaces**, each separately toggleable:

- **MimicService** -- the `AccessibilityService` (singleton) holding the live
  framework connection. it implements view (read the node tree) and interact
  (dispatch gestures, perform node/global actions). all real work lives here.
- **Commands** -- a transport-agnostic core. each surface parses its own
  transport into a uniform `(name) -> String?` argument getter, calls
  `Commands.run`, and gets back a structured `Result`. this keeps the three
  surfaces thin and identical in behavior.
- **CommandReceiver** (intents surface) -- an exported `BroadcastReceiver`. it
  authenticates a broadcast, runs the command, and returns a base64-json
  envelope in the broadcast result data.
- **HostService** (http + mcp surfaces) -- a foreground service running a token-
  gated http server on `127.0.0.1`. `/v1/<cmd>` is the rest surface; `/mcp` is an
  in-app mcp (json-rpc) endpoint. both share one socket. only two routes work
  without a token: `POST /pair` (redeem a one-time code for a token) and `GET
  /healthz`, which returns `{"ok":true}` and nothing else. the cli and `SKILL.md`
  are not served; clients copy them from the repo.
  it posts an ongoing notification while serving (tapping it opens the app), and
  self-stops -- dropping the notification -- whenever no surface (http or mcp) is
  enabled, so a stale "serving" notice never lingers.
- **MainActivity** -- an onboarding ui in three bottom tabs using Android 12+
  Material You dynamic colors (`Palette.kt` + `values-v31`/`values-night-v31`
  built-in platform tokens, zero external dependencies, dark OLED and light
  fallbacks on API < 31). general:
  accessibility + draw-over status (each with a "grant" button), require-approval,
  launch-on-boot, and a global "enable mimic" kill switch at the bottom. clients:
  start pairing or reveal a legacy token (both auto-copied to the clipboard), and a
  live list of clients -- each with its mode, its grants, and revoke. surfaces: the
  three surface toggles, the bind interface, and the copyable address. the kill
  switch and the three surface toggles drive the same prefs and stay in sync (off
  disables every surface and snapshots them; on restores the set, or the http/mcp
  server by default). it observes `TokenStore` so the client list updates when a
  client pairs over http without a reopen.
- **BootReceiver** -- restarts the host surfaces after a reboot when launch-on-
  boot is set; it performs no accessibility action, so it stays enabled.

everything runs in one process, so the surfaces call the `MimicService` singleton
directly with no ipc.

```
  clients                         app process (com.khimaros.mimic)
  -------                         ------------------------------------
  am/termux-am/adb broadcast --> CommandReceiver --\
  curl/agent  -> 127.0.0.1/v1 --> HostService(rest) --> Commands --> MimicService
  mcp client  -> 127.0.0.1/mcp --> HostService(mcp)  --/   (auth:        (framework
                                          \--- TokenStore ---/ TokenStore)   apis)
```

## surfaces

`AppState` holds an independent on/off pref per surface; a fresh install has all
three off.

- **intents**: toggling flips the `CommandReceiver` component
  enabled/disabled via `PackageManager`, so a stopped intents surface receives no
  broadcasts at all (not merely a runtime flag). started by `am`, `termux-am`, or
  `adb shell am broadcast`.
- **http** and **mcp**: toggling starts/stops the foreground `HostService`, which
  runs while either is on; each route also checks its own toggle, so the two can
  be enabled independently while sharing the socket. the bind interface is a pref
  (`AppState.bindAddress`, loopback by default). `Net.isBindCandidate`
  limits what the pref can hold, on write and on read: loopback, or an ipv4
  address in `100.64.0.0/10`, the range tailscale uses. `Net.isBindAllowed` is the
  allowlist for the socket: loopback, or such an address that is on a vpn tunnel
  interface (`tunN` or `tailscaleN`), and on no other kind of interface, at that
  moment. anything else (lan, cellular, all interfaces) becomes loopback. the
  two are separate so a saved address survives the vpn being down.

  that answer goes stale, so `HostService.reconcile` keeps the listener in line with
  it: on the saved address while allowed, on loopback while not, and back again
  once it is. it runs at start, on every network callback
  (`ConnectivityManager`, which needs the install-time `ACCESS_NETWORK_STATE`), and
  every `Host.BIND_RECHECK_MS` while a vpn address is saved, because android does
  not report every interface to every app. moving closes the old listener and
  clears its state before binding, and a listener that dies on its own is cleared
  and retried.

  each `Listener` is one generation: the listening socket, every connection it
  accepted, and its own workers. closing it retires all of them, so a connection
  opened on the old address cannot be used after a move, even if that address is
  still a valid one. retiring closes the sockets and interrupts the workers, which
  also takes down a prompt the request was waiting on (see revocation, below).

  nothing a client sends may crash the app, since the accessibility service shares
  the process. `parseRequest` limits line, header, and body size before the token
  check. bodies are parsed only by `parseJsonObject`; one that is not a json object,
  or has a non-finite number in it (which org.json may read but will not write),
  gets a 400 on `/v1`, and the json-rpc parse error on `/mcp`. arguments android
  refuses are a failed result, and anything else unexpected is a 500.

  `HostService.boundAddress` is where the server is listening now, null if nowhere.
  the ui labels, the copied address, the notification, and `bind` in status use it;
  status gives the saved choice separately as `bind_saved`.

  none of this proves tailscale: carriers and other vpns share the range, and
  android does not tell an app which vpn owns a tunnel. the name check rules out
  carrier interfaces only, so the ui shows the interface name and says the vpn is
  unidentified. it is also a check on the address, not on the interface each
  connection arrives by. a vpn bind is plain http, encrypted only by that vpn.

why three: `am` from a non-shell uid (plain termux, or termux inside proot) sends
a broadcast but cannot wait for the result, so reads fail there. the localhost
http/mcp surfaces are reachable from proot, native termux, and the host (via
`adb forward`), and return data reliably. intents remain ideal when a shell-uid
`am` is available (adb, including wireless, or rooted `su`).

### revocation

a request loses its right to act when its listener is retired, its surface is
switched off, or its client is revoked, which can happen at any moment, including
between a check and the action it was for. `Access` closes that gap with one
process-wide lock, taken both by whatever revokes (`Listener.retire`, the surface
setters in `AppState`, `TokenStore.revoke` and `clear`) and by a request each time it
is about to act:

- an `Access.Arrival` is made when a connection is accepted or a broadcast received,
  before any queueing. it records its listener's generation and a counter per
  surface that goes up on every change, so switching a surface off and on again does
  not revive a request from before.
- an `Access.Permit` is that arrival's right to act for a surface: http for `/v1`,
  mcp for `/mcp`, intents for broadcasts, and either of http and mcp for `/pair`.
  once a token is matched, `Permit.forClient` narrows it to that client, and it ends
  when the client is revoked.
- `Permit.commit` checks and acts under the lock. redeeming a pairing code (the
  attempt count, the code, the new token), and remembering an approval together with
  admitting its command, each happen in one commit: all of it, or none. a command
  that needs no prompt is admitted in the commit that decides so, from the client's
  mode and grants at that moment.
- `Permit.await` is for the approval prompt: it waits without the lock, and
  revocation interrupts it, which takes the prompt down.
- `Permit.deliver` sends a response that is already serialized. its commit is the
  **response-admission point**: a request revoked before it sends nothing. the sending
  itself blocks, so it is done without the lock, and a revocation meanwhile cancels it
  before returning: for http and mcp by closing the socket, so what is not yet written
  never is. bytes already handed to the transport cannot be recalled. a broadcast
  result goes to android in a single call right after admission, so there is nothing
  to cancel, and a revocation after admission does not stop it. the answer to `/pair`
  carries a token, so it is sent on the new client's own permit.

the clients and their grants that are in force are one immutable value in `Storage`, which
is replaced only under the same lock; otherwise a pairing could put back the list it read
before a revocation, and the revoked client with it. requests go only by that value.

the disk has a copy, all of it in one app-private file, `access.json`: a line with the
sha-256 of the rest, then json with the clients, their modes, and their grants. the pairing
window is not in it: a restart closes it. the file is only ever replaced as a whole
(`StateFile`): the new content is written beside it and synced, renamed over it, and the
directory is synced. **a save either lands whole or not at all**: a restart finds one state
that was saved, never a client without its denials, and a save that fails has nothing to put
back. the rename is the point where it lands. if only the directory sync after it fails, a
restart of the app finds the new state but a power loss might not, so the change counts as
made, and is reported as not safely saved. that includes a file system that cannot sync a
directory at all (`EINVAL`): there, every change is reported so. for a change that gives
access, `Storage.give` itself shows that toast, so it comes wherever the change was made: in
the ui, by a remembered approval over another app, or by a client that pairs.

a change reports success (in the ui, or by sending a client its token) only once it is on
disk, so a crash cannot undo it. what happens before that depends on the change:

- one that takes access away (revoking, clearing, ask mode, a remembered denial, dropping
  an approval) is in force at once, and then saved. if that fails it stays in force, but
  a restart may undo it.
- one that gives access (a new token, allow-all, a remembered approval, dropping a denial)
  is an offer: it is saved first, and in force only after that, so it lets no concurrent
  request through if it fails. a remembered approval admits just the command it was given
  for until then. a later change to the same thing overrules an offer that is still being
  saved, or that failed and could be saved again. a denial for all apps also overrules
  the offers for single apps that it covers, since a rule for one app would outrank it
  (an approval already in force does, as always).
  an offer is written together with everything in force, so it cannot land without a
  denial from before it. access can be taken away at any moment, so that is checked again
  just before the rename, and the lock is held for both, so nothing comes between them: if
  anything has changed, the new file is dropped and written again with the change in it.
  so a denial that comes while allow-all is being written is in the same file, or, if that
  cannot be written, allow-all does not land either. what is taken away once the offer has landed is a later change on top of it, with its own save
  and its own report, like any other.
  an overruled offer is neither made nor failed, and `Storage.give` says so: a token that
  "revoke all" cancelled while it was being saved is not shown, copied, or sent (a pairing
  request is dropped like any revoked one).

a grant is revoked by its id, and whether that takes access away or gives it depends on the
grant, so an id must mean one grant. ids are 128 random bits, and one that any grant in force
has, or that was given out before since the app started (also to an offer), is drawn again.
revoking drops exactly the grant that was looked at.

a client is revoked, and its grants are found, by its id, so that has to mean one client. ids
are made in the same way, and those loaded at the start are not given out again either, even
once their clients are revoked. if the saved clients could not be read, a new client may get
its id before "save again" recovers them, so its id is compared again with the clients in
force when it is saved, under the same monitor that recovery needs. if a recovered client has
it, the new one fails like one that cannot be saved: nothing is written, no token is given
out, the failure is listed, and it must be added again. clients must treat an id as an opaque
string: it is 32 hex characters now, and was 6 before. a short one that is already saved
stays valid, and is not replaced. (only the e2e suite looks at the length, to notice if ids get shorter again.)

a file that is damaged, cut short, of an unknown version, or that cannot be read lets nobody
in, and so does one that is ambiguous (two clients with the same id, two grants with the same
id, or two grants of one client for the same action and app): no client is in force, a toast
and the clients tab say so, and the file is left alone.
"save again" reads it once more; "revoke all" or a new client starts over and replaces it.
only a file that does not exist counts as empty.

**there is no migration.** `access.json` is the only state file. upstream mimic, and this
fork before it, had two preference files, `auth` (clients) and `perms` (grants). they are
never read: every client has to be paired again. if there is no `access.json` but either of
them (or the backup android keeps of it while writing) exists, whatever is in it, that is
treated like a damaged file: nobody is let in, and a toast and the clients tab say that data
in an old format was found and is not imported. there is nothing to "save again" then.
"revoke all" or a new client starts over: `access.json` is written, and once it and the
directory are synced the old files are deleted. that is tried once. if it fails, or the app
dies before it, they are leftovers: once `access.json` exists, readable or not, they are
ignored, so they cannot bring back a client, or get in the way of a start or a save.

`Storage` uses the disk without the lock, and refuses to on the main thread or with the
lock held. the one exception is the rename: the main thread may have to wait for it, but
not for writing or syncing. the first read is no exception: until it is done, the ui lists
nothing and can change nothing, or start pairing.
the ui makes a change in two steps: what is in memory at once, on the main thread (access
is taken away, or an offer is announced), and the save on one background thread. so a
revocation never waits behind another save, and overrules the offers made before it even if their save has not begun. the client list is not rebuilt
until all changes are saved, except in a new activity, which has none yet.

a legacy token is shown and copied only once it is saved, which may be late. so the activity
counts what makes an earlier credential outdated: starting to pair, revealing a token,
"revoke all", and being paused (it may be replaced then). if the count has gone up since the
token was asked for, it is neither shown nor copied, so it cannot take the place of a newer
code or token on the clipboard. its client is made all the same, and is in the list: nobody
has the token, so the user can revoke it and reveal another.

two things are tracked when a save fails: whether the file differs from what is in force
(access taken away, but not saved), and offers that were not made, for which the file is in
order but the user did not get what they asked for. an offer is either being saved or
listed as failed, and moves between the two in one step under the lock, so a "save again"
at the moment it fails cannot lose it. a toast tells of any failure in the ui or of a
remembered answer, and the clients tab lists both, with "save again", until saved, dismissed
(offers), or overruled by a later change. the list is in memory: after a restart it is
gone, and what is on disk is in force. a pairing whose token cannot be saved gets a 500, is
listed until dismissed, and must be done again.

the surface toggles, the approval switch, and the bind address are not covered: they are
still written in the background, and a crash right after a change can undo it. making
these security settings, the kill switch above all, durable is a separate follow-up.

nothing under the lock blocks, but for that rename, since the main thread takes it. the
interfaces are read before it is taken and the generation is checked after, under it. a
revoked http or mcp request is dropped unanswered; a broadcast gets an error. a command
already admitted counts as started: retiring its listener interrupts it, but switching off
only its surface, or revoking its client, lets it finish and drops the result, and an
action already handed to android, such as a tap in progress, cannot be undone.

## command core and protocol

commands have surface-agnostic short names (`Cmd`): `DUMP`, `FIND`, `TAP`,
`LONG_PRESS`, `SWIPE`, `CLICK`, `SET_TEXT`, `GLOBAL`, `SCROLL`, `WAIT`, `PACKAGES`,
`LAUNCH`, `SCREENSHOT`, `STATUS` (plus the `PAIR` handshake). arguments are uniform
string keys (`Extras`): view -> `format` (tree|flat|compact), `filter`
(interactive|text|visible|all, comma-combinable), `max_depth`, `package`, `fields`, and for query
`by` (text|id|class|desc), `query`, `match` (exact|contains|regex); interact ->
`x`,`y`,`x2`,`y2`,`duration`,`nav`,`text`; scroll -> `direction`
(up|down|left|right), plus a query (scroll until found), `steps`/`timeout`, and
`skip_visible`;
launch -> `package`,`component`,`action`,`uri`; packages -> `query`; screenshot ->
`format` (png|jpeg), `quality`, `scale`. `SET_TEXT` with no `by`/`query` targets the
input-focused node.

`PACKAGES`, `LAUNCH`, and `STATUS` do not need the accessibility service; the rest
do. launching uses the service (or app) context to `startActivity` and is subject
to android background-activity-launch rules. `PACKAGES` lists launcher activities
via `queryIntentActivities`. both rely on package visibility (android 11+): the
manifest declares `<queries>` for launchable apps and uri handlers, so launchable
apps are visible without the broad `QUERY_ALL_PACKAGES` permission. `SCREENSHOT` uses the framework's
`takeScreenshot` (config `canTakeScreenshot`, api 30+, rate-limited ~1/sec) and
returns image bytes -- `Commands.Result.data` is a `ByteArray`. http sends it raw
(`image/png|jpeg`), mcp wraps it in an image content block, and json consumers
(intents, `toJson`) get base64.

each surface maps its transport onto this:

- intents: action = `com.khimaros.mimic.action.<CMD>`, arguments = `--es` extras.
  reply = `base64(json)` in the ordered-broadcast result data (no quotes/newlines,
  so a single regex extracts it from `am` output; needs no storage permission).
- rest: `POST /v1/<cmd>` with a json body of arguments (or query params), token in
  the `x-mimic-token` header only (never the url). reply = plain json.
- mcp: `tools/call` with `{name, arguments}`; the tool name maps to a command and
  the arguments object to the getter. reply = mcp tool content.

the json envelope is `{"ok": bool, "error": string?, "data": <payload>}`.

## view model

a node is serialized from `AccessibilityNodeInfo` into:

```
{ "class": "android.widget.Button", "text": "submit", "desc": "submit form",
  "label": "submit",                                    // omitted when text/desc has it
  "id": "com.app:id/submit", "bounds": [l,t,r,b], "center": [cx,cy],
  "actions": ["click","focus"], "children": [ ... ] }   // children: tree only
```

filtering and query run **on the device**, before serialization, so the returned
payload is small -- the primary lever for keeping agent context small:

- `filter=interactive` keeps nodes carrying an action mimic can perform (click,
  long-click, edit, scroll, check -- focusability alone is not one, so a
  focusable container is not offered as somewhere to tap); `filter=text` keeps
  text-bearing nodes; `filter=visible` keeps user-visible nodes (tree mode keeps
  ancestors of matches for shape). filters are comma-combinable and ANDed:
  `filter=interactive,visible` is the element table of what is on screen *and*
  actionable, with no off-screen coordinates in it.
- `max_depth` caps depth; `package` restricts to one app.
- `FIND` returns a flat match list; `format=compact` emits one terse line per node,
  a tab-delimited column per field (`cx,cy<tab>class<tab>label<tab>id` by default);
  `fields` drops unneeded attributes, and in compact it chooses the columns and
  their order.

`label` is the node's name. android's dominant pattern puts a row's name in child
`TextView`s of a clickable `LinearLayout`, so a node that carries an action but no
text of its own borrows the text of its descendants. descent stops at a descendant
that is itself clickable -- that text names the child, not this node -- and is
bounded by `LABEL_MAX_DEPTH`/`LABEL_MAX_PARTS` so a scroll container cannot absorb
the screen into one label. a row's title *and* summary both make the label, since
the summary is often what tells two rows apart. `text`/`desc` stay the node's own,
and json omits `label` when they already carry it, so nothing is serialized twice:
a node with `text` names itself, a node with only `label` borrowed it.

interaction is **stateless**: `CLICK by=id` re-resolves the node at call time, so a
tree read earlier cannot cause a click on a stale coordinate.

`SCROLL` drags across the middle half of the screen (clear of the edge gestures);
`direction` names the content reveal (down reveals lower content, the finger moving
up). the drag is slow and ends with a brief hold so the finger lifts at ~zero
velocity: the list does not fling, so it moves a fixed distance under one viewport
and consecutive screens overlap -- no row is skipped between steps. with a query it
polls find-then-scroll until a matching node is **visible on screen** -- the
accessibility tree can include off-screen rows (a settings list exposes all of
them), so the match forces `filter=visible`, otherwise scroll would stop on a node
still below the fold. it stops at the timeout, a scroll cap (`SCROLL_MAX_STEPS`), or
when a step no longer changes a text-only fingerprint of the screen (the end of the
content), and returns the visible matches like `FIND`/`WAIT`. an already-visible
match satisfies it at once (scroll-into-view); `skip_visible` instead ignores the
matches already shown and stops on the next occurrence in the scroll direction.
without a query it performs `steps` drags and reports `performed`.

## mcp

`HostService` answers `/mcp` with a minimal mcp server (streamable http, json-rpc
2.0): `initialize`, `tools/list`, `tools/call`, `ping`; notifications get a 202.
each POST is handled statelessly and answered with `application/json`. the tools
(`mimic_dump`, `mimic_find`, `mimic_tap`, `mimic_packages`, ...) wrap the same
`Commands` core, with json-schema input. auth is at the http layer (token header),
so tool calls carry no token themselves.

tool result text is shaped for a model, not for a parser: a success returns a
plain affirmative ("launched the app", "performed") rather than the raw
`{"launched":true}` flag, and `isError` carries the success/failure bit (the error
message is the text on failure). this keeps a model from misreading a successful
action as a failure.

## authentication

two independent gates protect the device: the user must enable the accessibility
service in settings, and every command on every surface must carry the secret
token (the localhost socket is reachable by any local app, so the token, not the
loopback bind, is the real gate). there is no setting that turns the token gate
off, and `STATUS` is behind it on every surface, intents included; only pairing and
`/healthz` are not.

`TokenStore` keeps a set of per-client tokens in an app-private file (see revocation,
above; unreadable by other apps without root) and verifies a candidate in constant
time against every one. each record carries the secret, a non-
secret, opaque `id`, a label, a kind, and a creation time.

a client gets a token two ways. **pairing**: the user taps "start pairing", which
opens a short in-memory window (`PAIRING_WINDOW_MS`) and shows a one-time,
attempt-limited 6-digit code; redeeming the code -- over any surface, including
the unauthenticated `POST /pair` so it works from proot/termux where `am` cannot
return a result -- mints a fresh token and closes the window. **legacy token**:
the ui mints a long-lived token to paste into clients that cannot pair (mcp
config). minting outside pairing and revocation are gui-only, so a remote client
can neither create extra tokens nor revoke peers. the ui lists active clients and
revokes one by `id` (others keep working) or all at once.

## authorization

a further gate sits above the token: per-token approval (`AppState.
requireApproval`, on by default, so a fresh install cannot be driven by a token
alone; the user can turn it off in the ui). when on, `Commands.runGuarded` -- which every
surface calls with the verified token record -- resolves a decision for the
command's (`ActionClass`, target app) before running it. `Permissions` stores
allow/deny rules per token id; an exact (class, app) rule beats a (class, `*`)
wildcard, and with no rule the token's `mode` decides (`allow_all` -> allow,
`ask` -> prompt). the target is the launched package for launch, the foreground
app (`rootInActiveWindow.packageName`) for reads/input/screenshot, and `*` for the
listing; `status`/`pair` are exempt from approval (`status` still needs a token).

a launch is resolved once, before it is authorized (`Commands.resolveLaunch`), and the
result is used for the decision, the prompt, the remembered rule, and `startActivity`, so
what starts is what was approved:

- `component`: that component, authorized as its package. a `package` that differs is an
  error, whatever the client's grants.
- `action`/`uri` with `package`: confined to that package.
- `action`/`uri` alone: pinned to the one activity android would start, and authorized as
  its package. if android would show its chooser, or no app is visible to mimic, nothing
  is launched, and the client is told to name a package.
- `package`: its launcher activity.

that an app is missing or has nothing to launch is reported only after authorization.

an `ask` decision calls `MimicService.promptPermission`, which posts an allow/deny
overlay to the main thread and blocks the request thread on a latch until the user
answers or the surface timeout elapses (`PROMPT_TIMEOUT_HTTP_MS` is generous so the
one call returns the real result; intents is capped under the broadcast window).
the overlay is a `TYPE_ACCESSIBILITY_OVERLAY` (no extra permission); when the
optional `SYSTEM_ALERT_WINDOW` is granted it upgrades to `TYPE_APPLICATION_OVERLAY`.
remembering "this app"/"all apps" writes a rule; on timeout the request returns
`permission_required` so the client retries after approval. every token defaults to
`ask`; a headless client that cannot answer a prompt is set to `allow_all` from its
row in the ui so it never blocks.

## clients

- `cli/mimic` -- a posix shell script. it auto-selects a transport: the localhost
  http surface if reachable (works in proot/termux/host), else `adb shell am` if a
  device is connected (shell uid, returns results, incl. wireless), else
  `termux-am`, else bare `am`. reads the token from
  `${MIMIC_HOME:-$HOME/.config/mimic}/token`.
- mcp clients (claude code/desktop, agents) point at `http://127.0.0.1:8473/mcp`
  with an `x-mimic-token` header (over `adb forward` from a host).
- `SKILL.md` -- documents the surfaces, the cli, and mcp config, and how to use
  `filter`/`FIND`/`format=compact` to keep context small.

## build

gradle (kotlin dsl) builds the apk with zero external dependencies (json via the
built-in `org.json`, http via `java.net`). `mise` pins the jdk and gradle; a
top-level `Makefile` wraps `build`/`install`/`test-e2e`/`precommit`. python e2e
tests drive a device over `adb` and skip when none is attached.
