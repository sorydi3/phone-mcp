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
- **MainActivity** -- an onboarding ui in four bottom tabs using Android 12+
  Material You dynamic colors (`Palette.kt` + `values-v31`/`values-night-v31`
  built-in platform tokens, zero external dependencies, dark OLED and light
  fallbacks on API < 31). general:
  accessibility + draw-over status (each with a "grant" button), require-approval,
  launch-on-boot, and a global "enable mimic" kill switch at the bottom. clients:
  start pairing or reveal a legacy token (both auto-copied to the clipboard), and a
  live list of clients -- each with its mode, its grants, and revoke. surfaces: the
  three surface toggles, the bind interface, and the copyable address. blocked: the
  apps no client can reach. the kill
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
sha-256 of the rest, then json with the clients, their modes, their grants, and the user's
changes to the blocklist (see blocked apps, below). the pairing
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
- `package`: its launcher activity, looked up as such. android's `getLaunchIntentForPackage`
  is not used: it prefers an activity of `CATEGORY_INFO`, if the app has one.

only an app's launcher entry (`package`, or a `component` that the app offers to launchers,
as `PACKAGES` lists them) goes by the mode and the grants. **any other component, action, or
uri is put to the user every time**, also for an `allow_all` client, with a grant for the
app, or with approval turned off. the prompt shows all of the intent (`Commands.describe`):
action, uri, package, and component, scrolling if it is long, with invisible and
text-reversing characters written out. one of more than `INTENT_SHOWN_MAX` characters is
refused, not cut short. the answer is for that one time and is not remembered, but a saved
denial for the app still denies. so these launches need the accessibility service, which
shows the prompt, and a headless client cannot do them.

that an app is missing or has nothing to launch is reported only after authorization.

### the app in front

a command on the screen is authorized for the app in front at that moment, and is bound to it
(`app` in `Commands` and `MimicService`). every read, gesture, node action, global action, and
screenshot checks again, right before it, that this app is still in front, and is refused
otherwise: after an approval, at every poll of `WAIT`, at every step of `SCROLL`. it does
not matter whether the client may use the other app too. the error does not name it. so
`LAUNCH` without `wait`, then `WAIT`, can be refused while the app is still opening; and so can
a command that needed no prompt and is running while another client's comes up (one that the
user approved in a prompt is not interrupted: see prompts, below).

- a gesture has to start in a window of that app, not in another app's half of a split
  screen or its floating window. android's own bars and shade, and the keyboard, count as
  part of any app. android gives a whole gesture to the window it started in, so one that is
  long, or the end of a scroll's drag, does not reach an app that comes up meanwhile.
- right before a gesture is dispatched, after all other checks, the app in front and every
  window (its id, layer, and bounds) are looked at once more (`requireSteady`). if a window
  changed, all is checked again, up to `GESTURE_TRIES` times. what other apps do in the instant
  after that cannot be excluded; that a prompt of mimic's comes up then is (see prompts).
- if android does not tell enough, for `SCREEN_KNOWN_MS`, the command is refused: no windows, an
  app's window without an app, an active window that is not among the windows, or a gesture
  that starts in no known window.
- a screenshot is of the whole screen, so in split screen it shows the other app as well.
- before android 13, mimic cannot make android look again, and goes by what its events said.

### blocked apps

`Blocklist` is above all of that: no client can launch, read, or act on an app in it,
whatever its mode and grants, and also with approval turned off. `Blocklist.SEED` has
authenticators, password managers, and spanish and other eu banking and payment apps; the
user adds and removes entries on the **blocked** tab. it cannot know every such app, or a
changed package name.

- `runGuarded` checks at admission, before any grant or prompt: the app a launch resolved
  to, or else every window on screen.
- `MimicService` checks again right before each gesture, node action, global action, read,
  and screenshot, and after a screenshot was taken; `Commands.start` right before
  `startActivity`. so a blocked app that comes to the front after admission, while a prompt
  or `wait` is waiting, or between two scrolls, is refused too. all windows count, not only
  the active one (split screen, picture-in-picture). if android cannot say which app an app
  window is of, the command is refused. a gap of an instant between check and act remains:
  android has no way to do both in one step.
- the client hears only `blocked`. an intent that is too long for the prompt is refused as
  such only after this check, or that error would tell the two apart. the prompt is not
  shown. the name that a prompt or an error would have in it is checked itself, right before,
  so an app that was in front for a moment, or was blocked just now, is not named either.
- a screenshot is thrown away, and taken again up to `SCREENSHOT_TRIES` times, if the windows
  were not the same before and after, or android reported a change to any between.

the user's changes to the seed (`added`, `removed`) are in `access.json`, under the same
hash, so apps seeded by a later version are blocked as well. blocking takes access away and
is in force at once; unblocking gives access and is an offer. a file without a blocklist
(from before there was one) means the seed alone. "revoke all" keeps the list. if the file
cannot be read, the list cannot be changed, and starting over goes back to the seed.

unblocking needs a confirmation in the ui, with a warning for seeded apps. no command
changes the list, and **mimic takes no input on its own screen** (its ui and its prompts):
otherwise a client allowed to control any app could unblock one, or approve itself, there.
reading mimic's own screen is still up to the grants. the field that shows a token or a pairing
code counts as a password field: it is masked, and there are no screenshots while it is visible
(all of the top of the clients tab, also when the field is empty).

**opening one through android.** a client that may control the launcher or the shade can tap
an icon, a card in recents, a notification, or an entry in a chooser, and android opens the
app: that is no launch of mimic's. such a click or gesture is refused if the text there, or
of what it is in, has the name of an installed blocked app in it as a whole word
(`MimicService.requireNotOpening`: home apps, `com.android.systemui`, android's choosers).
that is the best that can be done from outside, and it has gaps:

- an icon, card, or notification without the app's name, or with another one (a renamed
  shortcut, a folder, some launchers' recents), is not recognized. nor is an app without a
  launcher entry, whose name mimic cannot see.
- `back` and `recents` (twice, on many phones) may bring one up: which app comes is not
  known before.
- links, "open" buttons, and share sheets inside other apps may open one, and so may an app
  that the user approved an intent for.
- a word can match by chance, and what is harmless is then refused.

what holds in each of these cases: the app may come to the front, but while it is on screen
every read, act, and screenshot is refused, by the check above.

also not covered:

- what other apps show about a blocked one, such as its notifications in the shade or its
  thumbnail in recents; and `PACKAGES` still lists blocked apps.
- a system overlay that android gives no content for. it cannot be touched, but the rest of
  the screen can be used, and a screenshot has it in it.
- a screenshot in which something changed inside a window, or in which a window came and
  went, and android said so too late (more than `SCREEN_EVENTS_MS`).

**how sure the seeded package names are.** a wrong one protects nothing. none has been looked
up in a store, or on a phone, for this list: this was written offline. "high" is a name long
known and in wide use, from memory. "medium" is from memory too, and less sure. check your
own with `adb shell pm list packages`, or on the blocked tab against the app's store page.

| confidence | package names |
| --- | --- |
| reported as the current app by the slice 2 review, not checked here | `es.unicajabanco.app` (Unicaja), `com.rsi.nba` (Ruralvía) |
| old app, kept since it may still be installed | `es.univia.unicajamovil` (Unicaja), `com.rsi` (Ruralvía), `com.agilebits.onepassword` (1Password 7) |
| high, authenticators | `com.google.android.apps.authenticator2`, `com.authy.authy`, `com.azure.authenticator` |
| high, password managers | `com.onepassword.android`, `com.x8bit.bitwarden`, `com.kunzisoft.keepass.free`, `com.kunzisoft.keepass.libre`, `keepass2android.keepass2android`, `keepass2android.keepass2android_nonet`, `com.android.keepass`, `com.lastpass.lpandroid`, `com.dashlane`, `proton.android.pass` |
| high, banks and payment | `es.lacaixa.mobile.android.newwapicon`, `com.imaginbank.app`, `com.bbva.bbvacontigo`, `es.bancosantander.apps`, `net.inverline.bancosabadell.officelocator.android`, `com.bankinter.launcher`, `www.ingdirect.nativeframe`, `de.ingdiba.bankingapp`, `com.revolut.revolut`, `de.number26.android`, `com.transferwise.android`, `com.paypal.android.p2pmobile` |
| medium | `com.kunzisoft.keepass.pro`, `com.ing.mobile`, `com.kutxabank.android`, `com.grupocajamar.wefferent`, `es.openbank.mobile`, `es.evobanco.bancamovil` (EVO is being merged into Bankinter, so this app may be on its way out) |

### password fields

a node is a password field if `isPassword` is set or its input type is one of the password
variations (android clears `isPassword` while the user has the password shown).

- `NodeTree` masks its text and description as `[password]` where it reads them, so that
  covers every format, borrowed labels, and queries, and does not go into its children. an
  empty field looks the same. it can still be found by id or class.
- `SET_TEXT` into one is refused, and so are a tap, long press, swipe, or click on one: it
  would bring up "paste", or drop dragged text there. the user has to tap it.
- while one has the focus, the on-screen keyboard and "paste" are refused, for gestures and
  for clicks on nodes. if no text field is known to have the focus, but a password field is
  on screen, it is taken to have it.
- a node is asked for again right before it is clicked or typed into. if android no longer has
  it, that is refused.
- a screenshot is refused while one is visible or focused in any window.

not covered: an app that draws its own password or pin entry, without telling android; a
"paste" button without android's word for it; and what fills in a password without typing,
such as an autofill suggestion.

### prompts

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

prompts, gestures, and approved commands are kept apart by two locks in `MimicService`, both
of the process, since android may replace the service while requests are running:

- `promptTurn`: a request has it from before its prompt until the command approved in it has
  ended. so the next prompt cannot come up over the app that this command is for. a long
  command (`WAIT`, `SCROLL` with a query) makes the next prompt wait for that long.
- `screen`: a gesture has it from its checks until it has ended, and a prompt takes it before it
  comes up. a prompt counts as up (`promptsUp`) from then until its window is removed, and
  gestures are refused meanwhile, whatever android's list of windows says. so a tap meant for
  an app cannot land on "allow".

a request has one deadline for the wait for its turn, the wait for `screen`, and the user's
answer: `PROMPT_TIMEOUT_HTTP_MS` from when its command begins, or `PROMPT_TIMEOUT_INTENTS_MS`
from when the broadcast arrived. if less than `PROMPT_MIN_MS` of it would be left for the user,
the prompt is not shown, and the client hears that the device is busy (`BUSY_ERROR`). over
intents, a wait is also cut to what is left of `INTENTS_WINDOW_MS`, counted from when the
broadcast arrived, and a command that only gets its turn after that does not run.

over intents, a gesture is dispatched only if its duration, given or default, and
`GESTURE_MARGIN_MS` fit in what is left of that window (`endBy`). the wait for `screen` is cut to
leave room for both, and the time is looked at again after the last checks, right before the
dispatch. so a gesture can last about 6 seconds at most, and no gesture or scroll step starts in the
last 3, also not one that the user has just approved. a scroll step that has started may still
dispatch its continuation (the hold that lifts the finger, see below) in that time, to finish: its
duration was counted before the drag. `SCROLL` begins no step that does not fit; if it runs out
of time it fails, and says how many scrolls were done. this covers gestures and waits. reading a
very large screen, or a screenshot that is slow or has to be taken again, has no such limit.

a gesture keeps `screen` until android says that it was completed or cancelled. a client may ask
for `GESTURE_MAX_MS` at most, and the wait is for the gesture's own duration and
`GESTURE_MARGIN_MS`. a revocation interrupts the request, but not the gesture, so not this wait
either: the request stops afterwards. if android has said nothing by then, the gesture counts as
`unended`, and no prompt comes up until android does say so, a later gesture has ended (android
cancels the earlier one for it), or the service is disconnected.

a scroll is two gestures: a drag that leaves the finger down, and a hold that continues it and
lifts the finger. completing the drag does not end the scroll, so it counts as `unended` until the
hold has ended. if the hold cannot be dispatched, the scroll fails and is still `unended` when
`screen` is let go: prompts are refused then, but other gestures are not, since the next one ends it.

while a prompt is up, no command on the screen is authorized at all (`MimicService.front`): the
prompt is in front, and is of mimic's own package, so the user would be asked about mimic's
screen, or a grant for that would cover the prompt. a client that already has access to
mimic's screen cannot read a prompt either.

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
