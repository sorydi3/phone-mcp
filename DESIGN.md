# design

## overview

a single android app, **Phone MCP**, applicationId `com.sorydi3.phonemcp`. its classes stay
in upstream's `com.khimaros.mimic` (the gradle namespace), and "mimic" below means this app
unless it says upstream; [FORK.md](FORK.md) says why. the two names differ, so a component is
`com.sorydi3.phonemcp/com.khimaros.mimic.CommandReceiver`, never the short
`com.sorydi3.phonemcp/.CommandReceiver`. all that recognizes the app itself (its own screen, its
prompts, the masked fields) goes by `packageName` or `BuildConfig.APPLICATION_ID`. one accessibility core is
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
- **MainActivity** -- three bottom tabs, in a fixed warm off-white and teal palette
  with a dark variant (`Palette.kt` + `values`/`values-night`, zero external
  dependencies). Home: who has access now, with pause and stop, and the latest entry.
  Activity (called the audit tab below): session receipts, and the audit log under
  "technical details"; it follows changes while it is open (`AuditRefresh`, at most one
  read at a time). Settings: accessibility + draw-over status, keep-awake,
  launch-on-boot, a global "enable Phone MCP" kill switch, and three sections.
  Assistants (the clients tab below):
  start pairing or reveal a legacy token (both auto-copied to the clipboard), and a
  live list of clients -- each with its remembered rules, and revoke. Connection: the
  three surface toggles, the bind interface, and the copyable address. Blocked apps: the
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
  clients                         app process (com.sorydi3.phonemcp)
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
  the process. `parseRequest` limits the size of the head (the request line and all
  headers together) and of the body before the token check (see request limits, below).
  with a valid token, bodies are parsed only by `parseJsonObject`; one that is not a json object, or has a non-finite number in it (which org.json may read but will not write),
  gets a 400 on `/v1`, and the json-rpc parse error on `/mcp`. `/pair` takes no token, so its body
  is limited to 4 KiB, and `parsePairing` reads it piece by piece without building anything: a flat
  object with 8 fields at most, of which only `code` and `label` are kept. anything else is a 400,
  and uses up no attempt. arguments android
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
  attempt count, the code, the new token offer), and proposing an approval together with
  admitting its command, each happen in one commit. A remembered grant commits later,
  at the locked rename in Storage.write. a command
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
sha-256 of the rest, then json that has, encrypted (see tokens at rest, below), the clients, their
modes, their grants, and the user's changes to the blocklist (see blocked apps, below). the pairing
window is not in it: a restart closes it. the file is only ever replaced as a whole
(`StateFile`): the new content is written beside it and synced, renamed over it, and the
directory is synced. **a save either lands whole or not at all**: a restart finds one state
that was saved, never a client without its denials, and a save that fails has nothing to put
back. the rename is the point where it lands. if only the directory sync after it fails, a
restart of the app finds the new state but a power loss might not, so the change counts as
made, and is reported as not safely saved. for a change that gives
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
only a file that does not exist, and is not expected to, counts as empty.

**there is no migration from preference files.** (there is one from an `access.json` that is not
encrypted: see tokens at rest.) `access.json` is the only file with state in it. upstream mimic, and this
fork before it, had two preference files, `auth` (clients) and `perms` (grants). they are
never read: every client has to be paired again. if there is no `access.json` but either of
them (or the backup android keeps of it while writing) exists, whatever is in it, that is
treated like a damaged file: nobody is let in, and a toast and the clients tab say that data
in an old format was found and is not imported. there is nothing to "save again" then.
"revoke all" or a new client starts over: `access.json` is written, and once it and the
directory are synced the old files are deleted. that is tried once. if it fails, or the app
dies before it, they are leftovers: once `access.json` exists, readable or not, they are
ignored, so they cannot bring back a client, or get in the way of a start or a save.

**only the file that was saved last counts.** an older copy of `access.json` is as well encrypted as
the last one, so by itself it would be taken for it, and bring back a revoked client. so a second
file, `access.anchor` (`Anchor`), in the app's data directory and not in `files/`, has the sha-256 of
what `access.json` may be ("none" if it is not there). a file that is not in it is treated like a
damaged one: nobody is let in, and the user has to start over. so is an encrypted file without an anchor,
and a missing file whose anchor does not say so. there is no counter: every save is encrypted with a
new iv, so no two have the same hash.

two files cannot be replaced in one step, so a save goes like this, and each step is synced before the
next one begins:

1. `prepare`: the new content is written beside `access.json`.
2. `expect`: the anchor has the old hash and the new one.
3. `land`: the new content is renamed over `access.json`, with the lock held.
4. `sync`: the directory of `access.json` is synced.
5. `pin`: the anchor has only the new hash. only now is the change reported as saved, and only now may
   the audit log forget the journal of the older file.

| the app dies, or power is lost | `access.json` | the anchor has | the next start |
|---|---|---|---|
| before 2 is done | old | old, or both | goes on with the old state |
| after 2, before 3 | old | both | the same, and pins it |
| after 3, before 4 is done | new, or old after a power loss | both | goes on with what is there, and pins it |
| after 4, before 5 is done | new | both, or new | goes on with the new state, and pins it |
| after 5 | new | new | goes on with the new state; the old file is refused |

so there is always a file that counts, and a revocation that was reported as saved cannot be undone by
the old file. one that was not reported may be undone by a crash, as before. the journal is inside
`access.json`, so it always goes with its state: the start that finds the new file puts what is missing
into the audit log, and a file that is refused has no say in the log either.

if step 2 or 3 fails, or the change is overruled before 3, the new content is **given up**: it may give
access that the user was told is not given. the anchor is put back to what it had before, and
`access.json.new` is deleted. from the beginning of step 2 the file counts as not synced, however that
step ends, since a rename may have worked although its sync failed. it counts as synced again only once
the anchor is back, or a new file is pinned. so if the anchor cannot be put back, the next save does not
take an equal state for "nothing to do": it writes a new file and pins that. if the rename was never tried,
the new content cannot be in place, and is taken out without looking. only if the rename was tried and
reported an error is the file read to see which one is there; if that fails too, nobody can tell, and both
stay in the anchor until the next save that works. **every save that is
reported as done leaves an anchor with one hash, on disk for good, and that is of the file in place.**

if 4 or 5 fails, the new state is there, but the change counts as not safely saved, since the old file
would still be accepted; "save again", any later save, or the next start mends that. until then the anchor
keeps every hash that a power loss could bring back. it does not grow by failing: a content that never got
its place is out at once, and all older ones are as soon as the directory of `access.json` is synced. only
renames that work while each sync after them fails add to it, and there is no other limit on that: dropping
one of those could lock everybody out after a power loss. a file that was refused is never put into the
anchor, so starting over does not make it count if the app dies halfway. if that fails, the anchor may be
empty, and then nothing counts. a file system that cannot sync a directory fails at step 2, so there
nothing can be saved at all any more: android's own (ext4, f2fs) can.

**a start does not trust the anchor it finds.** it may say that only the file in place counts, and still
have been renamed without being synced, by a run that died right after. a power loss would then bring back
the one before it, and an older file with it. so a start syncs the anchor's directory first, also when
there is no `access.json`. if that fails it makes the anchor again, and if that fails too the clients are
in force, but the ui says that they are not safely saved.

a first start with nothing saved also deletes an `access.json.new`: an earlier version may have died in its
first save, and left a token there in plain text. it never counted.

what this does not protect from:

- **whoever can replace both files** can go back to an older state, or, by deleting both or bringing a plain
  file and no anchor, to none or one of their own. that takes write access to the app's private data
  (root, or the app itself taken over), which can use the key and the tokens in memory too. the
  anchor is not encrypted: that would not help, since an old one could be put back all the same.
- a restore of the whole data directory, by such means, is the same thing. (`allowBackup` is off.)
- between steps 2 and 5, and after a crash there until the next start, both files count. a new file that
  was given up does only if the anchor could not be put back, and then until the next save or start. its
  content has been deleted by then, if that worked.
- if the anchor alone is lost or damaged, every client is locked out until the user starts over.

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
still written in the background, and a crash right after a change can undo it. (their entries
in the audit log are covered: see there. a change that did land is never missing in it.) making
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

- intents: action = `com.sorydi3.phonemcp.action.<CMD>`, arguments = `--es` extras.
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

See the [2025-06-18 wire contract](docs/fork/MCP-CONFORMANCE.md) for version
negotiation, headers, protocol errors, and stateless operation.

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
the ui mints a token (30 days, like any other) to paste into clients that cannot pair (mcp
config). minting outside pairing and revocation are gui-only, so a remote client
can neither create extra tokens nor revoke peers. the ui lists active clients and
revokes one by `id` (others keep working) or all at once.

### the end of a token

every token, legacy ones included, works for 30 days (`TOKEN_LIFETIME_MS`) from when it was made.
there is no setting for that, and none that lasts forever. the clients tab shows for each client
until when its token works, and when it was last used (since the app started: that is only in memory,
as saving it would take a write per request). a client finds its own end in the answer to pairing
(`expires`) and in `status` (`token_expires`), in milliseconds since 1970.

- an expired token is refused like an unknown one: a 401, or a failed result over intents, on every
  surface and also for `status`. only its holder is told that it has expired. it counts towards the
  rate of its address, as bad tokens do.
- `TokenStore.current` looks at the end too, and so does every commit of a request. one that is under
  way when its token expires starts nothing more, leaves no grant, and gets no answer; the log says
  `revoked`. unlike a revocation, nothing interrupts it: a prompt stays up, and the answer to it has
  no effect. it goes by the end that the token had when the request came in: renewing the token
  meanwhile neither brings the request back nor gives it more time. the client has to send it again.
  (that is by the clock: a request also goes on if that is set back a little before it next acts.)
- **an approval does not outlive the token of its request.** a command that was admitted runs, and the log
  says so, but the approval to remember is saved only after it. if the token has run out by then, or the
  request was revoked, the approval is withdrawn. it could still run out while that is being saved, or
  before the user taps "save again" days later. so the offer itself says whether it stands
  (`Storage.Offer.stands`), and is asked with the lock held, right up to the rename. one that does not is
  dropped for good, so renewing the client later does not bring a grant into force.
  `Permit.approvalStanding` retains the arrival's surface epochs, listener generation and
  policy snapshot as well as the original client and clock era. The last check and rename
  hold the same Access lock as revocation. A switch or retirement before rename wins, even
  after command completion or on retry. A later switch leaves an already committed rule intact.
- **pending decisions** use `Access.trustChanged`. Every published client or policy edit,
  storage recovery, approval setting change, bind change and clock acceptance replaces the
  snapshot. This conservatively drops pending approvals even on unrelated client edits.
- **pairing** has a separate epoch under the Access lock. Revoking one or all clients,
  switching any surface on or off, using the kill switch, retiring a listener, changing
  the bind address or approval setting, editing a mode, grant, denial or blocklist,
  renewing a token, creating a legacy token, detecting or recovering from rollback,
  recovering storage and starting over all close the code and advance this epoch.
  User edits do this when they begin, including remembered answers. A pending paired
  client must still have its epoch at rename. Switching MCP alone leaves HTTP approvals
  alone. Redemption consumes the code without advancing the epoch. Finishing an older
  save leaves a newer code intact. Replacement, expiry, exhausted attempts and process
  restart also end a code. A wrong guess with attempts left, a malformed or rate-limited
  request, another token expiring and a coverage lapse alone leave the window open.
- **renewing** is a button in the client's row, and nothing else: the same token works for 30 days
  from then, with the same mode and grants, also if it had expired. it gives access, so it is an
  offer (see revocation, above): in force only once it is saved, and overruled if the client is
  revoked. if the token may have leaked, revoke the client and pair again instead: only that makes a
  new token.
- the end goes by the device's clock, and setting that back would make tokens last. see below.

**a clock that was set back.** `WallClock` keeps the latest time it has seen. while the clock is behind
that by more than 23 hours (`CLOCK_BACK_MS`), **no token works**: `Record.valid` asks, so that is so for
finding a token, for every commit of a request under way, and for its answer. the refusal is on record with
`why` = `clock`. once the clock is right again, all is as before. besides, an end more than 31 days away
is never taken for one (`CLOCK_SLACK_MS`), which needs no memory.

- **while the app runs**, the time seen goes on with `elapsedRealtime`, which counts from boot, also
  during sleep, and cannot be set. so it makes no difference whether any request comes in.
- **over a process restart**, `clock.seen` version 2 stores the wall high-water mark,
  Android boot count and elapsed time together. On the same boot, load adds the full
  elapsed delta, including time asleep and between processes. It takes the later of
  that result and the device clock. Repeated short runs cannot reset the elapsed baseline.
- **durable coverage** lasts one hour from a synced sample. Load writes a sample on the
  storage worker before publishing clients. The clock writer refreshes it every 30 minutes
  of progress, also while blocked. If sleep, a forward jump or a failed write outruns
  coverage, the request worker asks for a checkpoint before authentication or pairing.
  Workers share an outstanding write and wait up to 1.5 seconds without locks. Failure
  returns a retryable error (HTTP 503) before rate accounting, expiry logging or code
  use. A failed write is retried after 30 seconds, on demand or via **save again**.
  Coverage alone never enables clock recovery.
- **over a reboot**, version 2 adds one hour for the previous boot and all elapsed
  time since this boot, including sleep before the first load. Version 1 migration
  adds one hour because it lacks a boot identifier. Each sampled quick reboot can
  overestimate time by up to an hour. These charges accumulate and can exceed the
  23-hour tolerance even with a correct device clock. Check the time before confirming
  recovery, which ends every token. A decreasing boot count or same-boot elapsed
  regression fails closed.
- **if it is damaged or cannot be read**, the clock counts as behind. if it is missing, this is the first
  start, and the clock is taken for right.
- **the clock may have been wrong before**, and far ahead. setting it right then looks the same, and only
  the user can tell. the clients tab asks just that ("the clock is right", with a confirmation that says what
  it does: `TokenStore.beginTrustClock`). nobody knows how much time the tokens have left by that clock, so
  **all of them end** in one save (`token_ended`), and have to be renewed one by one; they did not work at
  that moment anyway. only after that save is safe on disk, and before any other, does the time seen go
  back. if the app dies in between, the clock is still behind, and the user has to say it again: no crash
  gives a token more time.
- **nothing else decides that.** while the clock is behind, renewing a client, revealing a token, and starting
  to pair are refused, and detecting rollback closes the pairing window (`why` = `clock`). so a client
  that pairs can neither end the other tokens nor have the clock count again. it cannot be decided while
  the saved clients cannot be read: "revoke all" comes first then.
- **a token that has ended says so** (`ended` in `access.json`), besides the time. the time alone would not
  do: it is the moment of the decision, and setting the clock back by a minute would bring the token back.
  only renewing takes it away. a client without that field is damage, like one without `expires`.
- **each such decision begins a new era** (`WallClock.era`, in memory). a renewal or a new client that was
  begun in an earlier one, or while the clock was right and is saved when it is not, is dropped: its end was
  worked out by a clock that does not count any more. so are requests from an earlier era, and approvals
  given for them, even if their client has been renewed since. what waits for "save again" does not outlast
  the app, so the era need not be saved.

A pairing window carries its opening era. After the token-ending save is durable,
the recovery callback closes the window and advances the era under the same Access lock
as opening and redeeming. An old code cannot mint even when the clock is accepted before
the first redemption attempt.

The 23-hour tolerance still applies. Time spent powered off is unknown. A forward jump
within the unsaved hour can be lost on process death. Someone who can rewrite private
app data can replace the clock record.

### tokens at rest

`Vault` encrypts all that is in `access.json` with aes-256-gcm. the key is made by the android
keystore, never leaves it, and works without the user, since the server has to start after a reboot.
the tokens are in the app's memory while it runs.

- it protects the file: a copy of it, from a backup, a flash dump, or a bug that gives the file away,
  is of no use without this device. it does **not** protect from root or from the app itself
  being taken over: either can have the keystore decrypt it.
- **if the key is lost**, or the file was changed, it cannot be read, and that is treated like any other
  damage (see revocation): nobody is let in, the ui says so, and the file is left alone. reading never
  makes a key. starting over does, if the old one is gone or does not work. as long as a file can
  be read, a key that fails is never replaced: the save fails, and is reported.
- if it cannot be encrypted it is not saved. nothing is ever written in plain text instead.
- the keystore is used only by who saves or reads the file: never on the main thread, or with the
  access lock.

**the version before** (up to slice 3) wrote the file as plain json, and its tokens had no end. such a
file is still read, once. what decides that is the anchor (see revocation), and nothing in the file: a
plain file is taken only if there is no anchor yet, or if the anchor has that very file, because
replacing it was interrupted. the first start makes an anchor, also if there is nothing to take over,
and from then on a plain file is refused like a damaged one. if replacing it fails before there is an
anchor (a full disk), the next start takes over whatever plain file is there then.

- each client keeps its token, mode, and grants, and gets an end: 30 days from when its token was
  **made**, not from the update. so a token that is older than that has expired by then, and one without
  a date too. the user can renew it.
- the file is replaced by an encrypted one right away. if that fails, the change counts as not saved:
  a toast and the clients tab say so, and every later save or start tries again. until then the clients
  work, with their ends, and the tokens are still in the file in plain text.
- a toast says that tokens expire now, and the audit log has a `token_dated` entry for each client.
- an older version of the app cannot read the new file, and lets nobody in.
- android does not erase the old file's place in the flash, so whoever can read the raw flash may still
  find tokens there. to be sure, revoke the clients and pair again.

### the clipboard

the ui copies a pairing code or a token when it shows it (`Clipboard`). both are marked as sensitive, so
android 13 and later masks them in its clipboard preview. a token is taken off the clipboard after 60
seconds, and a code after the two minutes that it can be used, **if that can be told to be still there**:
each copy is marked with a random id, and nothing else is ever cleared. any app that reads the clipboard
can put that id on something of its own, so the text has to have the same sha-256 too, which is kept in
memory. the text is read only if the id is right. this is best effort. android 10
and later says what is on the clipboard only to the app in front. pasting a token elsewhere means
leaving mimic, so then **the token stays on the clipboard** until the user comes back to mimic, which clears
it, or copies something else. if the app is killed before, nothing is cleared. something that is copied
in the instant between the look and the clearing is lost: android cannot do both in one step. what another app has
read meanwhile, or a clipboard history has kept, cannot be taken back. the clients tab is `FLAG_SECURE`,
like the audit tab. text that the user selects and copies by hand is not marked or cleared.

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

After 15 minutes of continuous keep-awake use, the next eligible interactive
action requires phone approval even under `allow_all` or with approvals off.
The cap survives restart. A cap-only answer applies once and saves no rule.
HTTP and MCP wait up to 120 seconds, intents up to 8 seconds.
Authenticated status reports the caller’s `keep_awake.active` and `remaining_ms`.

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

**how sure the seeded package names are.** a wrong one protects nothing. no seeded package ID
has been verified against the Play Store. spot checks from memory do not count as
store verification. "high" is a name long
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

WebViews can expose a plain editable with neither flag. On 2026-12-29 a login
dump exposed the test value next to `Contraseña` (`pass_login_label`).
`NodeTree.secret` also checks the node and its ancestors for credential words
in resource names, descriptions, hints, field or container text, associated
labels and adjacent siblings. Editable fields also check their children.
This applies even when Android returns a focused child directly. Visibility
and hit testing include children outside a masked parent's bounds.

Two passes look for labels on either side, scanning up to three levels
inside each sibling. Rows containing inputs do not lend their labels to
other rows. A clickable container can label a neighboring input or input
group only. Inside the container, a title such as “Passwords” still masks
an adjacent static summary, even in Settings. A clickable row displaying
a password or code can have exactly the same two text children.
Sibling text, descriptions and hints longer than 64 characters
are excluded from label inference. Empty nodes, punctuation and ordinary
buttons can intervene. A label can also cross one short helper to an input.

A label covers consecutive inputs, including individually wrapped cells,
while at most one lacks a maximum length of one. A group with more than
four children must contain inputs meeting that same condition to inherit
a nearby label or be masked by its own ID or hint. WebView and scrollable
page metadata alone cannot mask the page unless the node is itself an
input. Outside keyboard windows a detached editable or EditText fails closed.

A traversal caches children, sibling results and decisions for that operation.
Output stops at a mask. Geometry checks pass it down. Only standalone targets
need to walk back up the tree. The internal launch and paste guards still
see names such as 1Password and Paste through masked wrappers. They exclude
platform secrets, mimic's sensitive views and input fields from those names.

An adjacent username, search for “password” or ordinary “Code” field can
still be masked, blocking typing into that field and screenshots.
Standalone `pincode` and `otpcode` match, but longer lowercase names such
as `loginpincode` and `loginotpcode` can go undetected. Keyboard windows skip label inference.
Buttons and known actions such as “Show password” are exempt from nearby
masking, so a value presented as a button may escape detection. Deep or
distant labels, unsupported languages, unlabelled fields and custom PIN pads
can also expose secrets. Separate static text cells can leak later digits
because only inputs extend a code run. Multiple missing length limits can
also end the run early. Block apps where that risk is unacceptable.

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
`ask`; `allow_all` skips ordinary prompts for unknown pairs. explicit intent confirmation
still applies. the keep-awake cap can block unattended commands even with `allow_all`
or approvals off for up to 120 seconds over HTTP or MCP (8 seconds for intents).

prompts, gestures, and approved commands are kept apart by two locks in `MimicService`, both
of the process, since android may replace the service while requests are running:

- `promptTurn`: a request has it from before its prompt until the command approved in it has
  ended. so the next prompt cannot come up over the app that this command is for. a long
  command (`WAIT`, `SCROLL` with a query) makes the next prompt wait for that long.
- `screen`: a gesture has it from its checks until it has ended, and a prompt takes it before it
  comes up. a prompt counts as up (`promptsUp`) from then until its window is confirmed
  gone, which is tried until it is, and gestures are refused meanwhile, whatever android's list
  of windows says. so a tap meant for an app cannot land on "allow". the session controls change
  size only while no gesture has it, and the next gesture waits for their new layout.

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
of time it fails, and says how many scrolls were done. if not even the first gesture of a command
fits, nothing was done (`Result.late`): it is logged as `expired`, and an approval given for it is
dropped (see the audit log). this covers gestures and waits. reading a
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

## interaction badge and screen timeout

`Commands.runGuarded` acquires a ticket inside the admitted command, after
the existing checks and command audit. Only INTERACT, TYPE and LAUNCH count.
WAIT stays READ, including when it asks for permission. An interactive prompt
gets a separate ticket after its window is added, bounded by the original
answer deadline. Removal, denial and cancellation give it no grace. Only
successful execution earns 90 seconds of grace per client. An unsuccessful
retry leaves any earlier deadline alone.

`Access` serializes the set of outstanding tickets and grace deadlines.
Revocation prunes invalid permits before transport cancellation. Retiring a
listener drops its requests. Last surface off, screen off, disabling the
preference and accessibility disconnect or destruction clear ownership.
A stale completion cannot recreate it. Window work runs on the main looper
outside Access. Transition events go to the existing asynchronous audit
writer. Routine starts, finishes and expirations share a one-minute tally.
Badge failures are logged once until a badge attaches with a valid window ID.
Keyguard is sampled outside Access before admission and rendering, and once
per second while holding the screen on. A locked device loses its lease. A low or unknown battery without charging
drops pending and grace tickets and blocks new tickets until recovery.
Status is scoped to the calling client. During execution its remaining time
is an upper bound, since finishing can shorten the lease.

The first ticket sets a common 15-minute elapsed-realtime deadline. Gaps
shorter than 90 seconds retain it, including the handoff from dialog to action.
At the cap all tickets expire. A persisted flag requires a new phone decision
even with remembered access or automatic approval. DENY still wins. The
prompt itself cannot hold the screen at this point. Only the approved callback
with the matching cap generation can re-arm. An old answer or a completion
from a previous generation cannot do so. The deadline is checked on changes
as well as by timer. Physical window removal depends on main-loop scheduling.

The indicator uses `TYPE_ACCESSIBILITY_OVERLAY` without draw-over permission.
`View.keepScreenOn` requests `FLAG_KEEP_SCREEN_ON` for the visible window.
This ties the request to its lifetime, avoids a wake lock and leaves system
settings unchanged. The existing modal approval card carries the request
itself while shown. Window creation or identification failure drops the lease.
There is no invisible power fallback. Android may suppress the overlay,
particularly over secure content. Nothing changes or bypasses FLAG_SECURE.

The badge is one line at the top edge. It shows a fixed command name and
approval state or a generic active message during grace. It identifies the
client by the first six characters of its generated ID, with +N for other
clients. It omits labels, credentials, app names, screen data and parameters. No live
announcements or countdown, and text changes are coalesced at 500 ms.
A touchable Stop could be hit by a dispatched gesture. The local master
switch remains the stop control. The badge takes neither focus nor touches.
Window filtering matches its accessibility window ID and overlay type only, and
likewise for the session controls. Any other overlay of the app's own counts as
a possible approval. The controls stay in the window list that gestures go by.
An unexpected active badge root fails closed. Display screenshots may include
badge pixels and transitions can cause the usual unstable-screen refusal.

## audit log

`AuditLog` records what was decided about access, for the user to look back at. `AuditChain`
keeps the files, in the app-private directory `files/audit/`.

| kind | when | fields |
|---|---|---|
| `command` | a request with a valid token asks for a command | `request`, `client`, `label`, `via` (surface), `cmd`, `class`, `target` (package), `outcome`, `scope` |
| `command_repeated` | the same refusal, or status, came again within a minute | as the first, and `more`, `since`, `last` |
| `client_added`, `client_revoked`, `mode_changed` | a token starts or stops to count, or its mode changes | `change`, `client`, `label`, `made_by`, `mode`, `expires`, `rules_removed` (how many went with a revoked client) |
| `token_renewed` | the user renews a token | `change`, `client`, `label`, `expires`, `before` |
| `token_ended` | a token ends for good, since the user has said that the clock is right although it was set back | as `token_renewed` |
| `token_dated` | a token from a version without an end gets one | `change`, `client`, `label`, `expires` |
| `token_expired`, `token_expired_repeated` | a request comes in with an expired token | `client`, `label`, `via`, `expires`, `why` (`expired`, or `clock` if that was set back, or the end is too far away), and `more`, `since`, `last` |
| `rule_added`, `rule_removed` | an answer is remembered, or a grant dropped | `change`, `client`, `label`, `class`, `target`, `answer` |
| `app_blocked`, `app_unblocked` | the blocklist is edited | `change`, `target` |
| `pairing_opened`, `pairing_refused` | the user starts pairing; a wrong code comes in meanwhile | `attempts_left` |
| `pairing_closed` | the code can no longer be used | `why`: `code_used`, `expired`, `attempts_used_up`, `replaced`, `cancelled`, `clock` (it was set back) |
| `surface`, `kill_switch`, `require_approval`, `bind_address` | the switch or address changes | `change`, `surface`, `on`, `surfaces_on`, `address` |
| `keep_awake` | lease transitions, cap, low battery or window failure | `event`, with counts for `start`, `stop_finished` and `stop_expired` when `event` is `routine`. Process death can lose the pending one-minute tally. |
| `journal_unreadable` | the journal of the switches made no sense at the start | `change`, `journal` |
| `app_started` | the app starts | `clients` (how many), and all of the switches as they are |
| `log_started`, `log_segment`, `log_cleared`, `log_repaired`, `log_exported`, `log_undeleted`, `gap` | the log itself | see below |

outcomes: `exempt` (status), `allowed` (by a rule or the mode, or as approval is off), `denied` (by a
rule), `approved`, `user_denied` (when asked), `no_answer`, `not_asked`, `blocked`, `refused`,
`invalid` (no such command or mcp tool, or its arguments make no sense), `revoked`, `expired` (let
through, but too late, so it did not run, or had no time for its first gesture). all entries of one request have the same `request`, a
random id, since those of others may come between them; the last one counts. it is the decision that
is logged, not how the command went: one that was allowed may still have failed, or been refused at
the last moment because the screen had changed. mcp calls that are no command (`initialize`,
`tools/list`, `ping`) are not logged.

**never in it**: tokens, pairing codes, arguments (typed text, queries, uris), and anything read
off the screen. entries are put together only in `AuditLog`, from a fixed set of values. two of
them can come from a client: its label, cut to 64 letters, digits, and ` ._-@`, and the target,
which is `(invalid)` unless it looks like a package name. an unknown command is `unknown`.
requests with a wrong token and those over a limit are not logged: anyone could push everything
else out of the log with them. an expired token is: only who was a client has one, and repeats are
counted as below, but for an hour, and however many others are being counted. so an expired client adds
about two entries per hour, surface, and `why`, however often it tries. `TokenStore.refusal` puts it on
record; the surfaces only pass on its text, and have nothing to do with the log. the entry comes when the token is used, not when it expires. if a file without ends
cannot be replaced, each start logs `token_dated` again.

those two are also the limit of that promise. a client picks its own label, and may name any package
as a target, so it can put up to 64 or 255 characters of its choice into the log. mimic puts no
secret there, but cannot tell whether a client did.

**repeats.** a client may ask ten times per second. status and refusals (`exempt`, `denied`, `blocked`,
`refused`, `invalid`, `not_asked`) are written at once the first time, and the same again (client, surface,
command, target, outcome) is only counted for a minute, and then written as one `command_repeated`.
what is counted and not yet written is lost if the app ends: up to a minute of repeats (an hour
for an expired token), never the first. a decision that follows another entry of its request, such as `not_asked` after `allowed`, is
always written: the entry before it would mislead without it. what is allowed or approved is always written one by one, since it may not run otherwise. so
a client that **is** allowed a command, or one that varies the target, can still turn the whole log
over: at ten entries per second, in about an hour. that is on record (`oldest`, and "dropped" in the
ui), but the entries are gone. export the log if you need to keep it.

**the chain.** an entry is a line: a hash, a space, and json that starts with the entry's
number. the hash is sha-256 over the hash before it, a line break, and the json (the first goes on
from 64 zeros). a changed, missing, or moved entry breaks every hash after it.

**rotation.** a segment is a file of up to 512 KiB, and 16 are kept: 8 MiB, about 30,000 entries.
the first entry of each says which hash it goes on from (`prev`), which segment is the oldest
that is kept (`oldest`), and the number and hash of the last entry before that one (`after`,
`after_hash`). it is on disk before the oldest file is deleted. so the rest can still be checked,
the ui says how many entries were dropped, and any other file that is gone counts as damage.
an old file that cannot be deleted is no longer part of the log, and is neither shown nor exported,
also if the log is damaged. a running app knows which segment is the oldest that is kept; after a restart
the first entry of the newest one says it, if its hash is right. only if that very entry is damaged is
it not known: then an older segment is asked, or else all of them are taken. that may bring up to 4
dropped segments back, so the ui says so, and the export begins with a line (`# damaged: ...`) that does.
it is tried again at each rotation and start; `log_undeleted` and the ui say how many are left. with
4 of them nothing more is written, also if the newest segment has space left, so every command but
`status` is refused. the log cannot be cleared then either: clearing begins a new chain, which turns up
to 16 segments into old files, so it first tries to delete those that are old already, and leaves the
log as it is if 4 are left. so the files never take more than 16 + 4 segments, however often either is
tried, and since each try begins with deleting, both work again once that does. there is one exception:
nothing is dropped before both
journals have been read (see below). that takes a moment at the start. it lasts longer only while the
saved clients cannot be read, and then no client is let in, so none can make the log grow.
clearing reports a failure if anything of the old log is still there.

**durability.** every entry is written and synced (`fsync`) by itself, before anything goes by
it. a new segment is written beside the others, synced, renamed, and the directory is synced. if
the app dies in the middle of an entry, the unfinished line was never reported as written: it is cut
off at the next start, and `log_repaired` says how many bytes. there is one writer thread. it
takes no lock of the rest of the app, so a change made on the main thread, or under the access
lock, just hands its entry over. **saving a change does not wait for its entry** (`Storage.save`,
`give`): the ui saves one change after the other, so a revocation would wait behind the entry of
whatever came before it, and a crash meanwhile would bring the client back. only a command waits. so
when the ui says that a change is made, it is saved, and its entry may still be on its way (see the
next paragraph). exports to a file have threads of their own, and reading or clearing the log in the
ui has another, so neither holds up the saving of a revocation.

**exports that hang.** the file may be in another app or on a network, which may never answer, and
android has no way to give up on it. each export has a copy of the whole log in memory (8 MiB, and about
three times that while it is made) until it ends. so `AuditExport` runs at most 2 at once and keeps no line: one more is refused before the log
is copied, and a toast says so. if both hang, there is no other export until one ends or the app is
restarted. nothing else waits for them.

**a change and its entry are saved together.** each change to a client, a mode, a grant, or the
blocklist goes into `access.json` in the same write as a note of it, the `journal`, with a random id.
the switches (surfaces, kill switch, approval) and the address are in a preference file, which has a
journal of its own: the value and the note are one edit, and android replaces that file as a whole.
a note stays until the entry is known to be in the log. so if the app dies between the two, the next
start finds the note, looks for its id in the log, and adds the entry if it is not there, with
`recovered` and `made_at`. the kill switch turns up to three surfaces, each with a note of its own, so
a crash in the middle leaves some of them as they were, and the log says which. none is missing for a
change that is on disk, and none is added twice. (one exception: a write that failed, and whose rest
could not be cut off, may be there after all; `gap` says `uncertain` then.) the other way round is possible: a change is in force and handed to the log before it
is saved (what takes access away, and all switches), so after a crash its entry may be there without
the change. `app_started` then shows how the switches really are. an entry that could not be written is
in a journal too, so it is counted in `gap`, and still comes, `recovered`, at the next start.

**recovery that fails.** a start may be unable to look into the log, or to add what is missing. then each
change that it has found in a journal stays `pending` until the log has it, or names it. this is tried
again before every later entry, and when the audit tab is opened. until it works the log may lack a
change that is in force, so every command but `status` is refused, a toast and the ui say so, and
refusals and changes are still logged if they can be. a change that is known to be missing and could not
be added is counted in `gap`, once, however often the app starts before it works (see notes); a lookup
that failed is not, since nothing may be missing.

**a journal that makes no sense.** for the clients' file that means that it is damaged, and nobody is let
in. the preference file has no hash, but a journal that is not what mimic writes is not taken for an
empty one. what was in it cannot be recovered, so `journal_unreadable` says that something may be missing.
that is a change like any other, in the journal that replaces the damaged one. the start replaces it, and
so does clearing, which fails until the replacement is known to be on disk. the switches themselves still
count, as `app_started` shows them.

**clearing and the journals.** a note may outlive its entry until something else is saved. clearing
the log must not let the next start add it again, so `log_cleared`, the first entry of the new log,
has the ids of all changes from before it (`retired`), and is there from the moment on that the new
log counts. a start leaves those out. then both journals are written again without them, and only
then is the log reported as cleared; if that fails, as with clients that cannot be read, the ui says
that it is not cleared completely. each start also takes out what it found in the log or added to it.

the user may clear the log while the app is still starting. the writer does one thing after the other,
so it is enough that it is handed both journals before the clearing: a start hands them over before the
clients are in force, and `Storage.afterRecovery` hands over the clearing with the monitor that
whoever reads the clients' file has. that waits for a save that is under way, but no save waits for the
log.

**notes and rotation.** a note may stay for as long as nothing else is saved, and its entry, or the
`log_cleared` that retires it, may be dropped meanwhile to make room. so the first entry of each new
segment names, in `kept`, every change that the log has had, or that was retired, and that a journal may
still have. it is on disk before anything is dropped, so the next start finds the id, however old it
is. an id is left out only once its journal is safely on disk without it (synced, for the clients'
file). a change that could not be written is not in `kept`: it is still to be added.

**notes.** what has to outlast a restart but cannot be an entry yet is in `files/audit/notes`: damage
that was found, how many entries were lost and since when, and how much was cut off. it is written
before anything is done about it. the losses are totals that are never reset. `gap` and `log_repaired`
have, in `told`, the totals that the log has told of with them (commands, events, doubts, bytes), and so
has the first entry of each segment. what is lost and not told is the difference. so the entry settles
the loss by itself, in one write: if the app dies right after it, or the notes cannot be written then,
the next start reads `told` in the newest segment, and does not tell of the same loss twice.
`log_cleared` settles all losses, and the damage too: that is noted with the number of its chain, and
counts for no later one. (`old_lost` of a damaged log may include losses that it had told of, if its
newest segment could not be read after a restart; and `since` may be too early if entries were lost
while the log could not be read.)

a change that could not be written stays in its journal, so every start finds it missing again. so its
id is in the notes too (`counted`), written together with the count, and one that is there is not
counted again. an id is dropped, when another needs the room, once no journal can have the change without
the log having it. there is room for 150. past that a change is still counted when it is made, but a later
start cannot tell whether it was (`crowded`): it counts none that it does not know, and `gap` says
`uncertain`, once.

the file has two slots of 4 KiB with a hash each, overwritten in turn, so it needs no new space when the disk is full. a file system
that never overwrites in place (f2fs, which many phones use) may refuse even that. the notes are
then only in memory, and lost if the app dies before there is space again: what was lost may then not be
counted, or a change be counted again that the log had told of meanwhile.

**if an entry cannot be written**, commands **fail closed**, and what the user does fails open:

- a command that is allowed or approved is on disk before it runs. if that fails, or takes more than
  5 seconds, it does not run, the client gets `audit_unavailable`, and an approval is not
  remembered. writing takes a while, so the decision is made once more after it, and over intents
  no command of any kind starts once the broadcast window is over (`expired`). an approval is
  remembered in the same step that lets its command through, which looks at the time first: so one
  that comes too late leaves no grant, though the log has it as `approved` and then `expired`. a
  gesture needs more time than that, and may turn out too late only after this step. the approval is
  not in force until it is saved, which is after the command, so it is withdrawn instead
  (`Permissions.withdraw`): it is not saved, not listed as failed, and cannot be retried. a scroll that
  has moved at least once, or a command that failed for another reason, keeps its approval. all this
  is so that nothing that needs permission runs unrecorded: otherwise a client
  could fill the disk, and then act without a trace. the price is that a full disk or a damaged log stops all commands but `status`, which
  can be put right only at the device. a toast says so.
- `status` is the one command that runs without an entry. it needs no permission, gives nothing of the
  screen or the apps away, and a client needs it to see what is wrong. it is logged if possible.
- a refusal, revoking, blocking, the kill switch, and everything else in the
  ui goes ahead. a broken log must not keep the user from taking access away. a denial that the user
  remembers at a prompt is in force, and saved, before its entry is waited for: only the answer to the
  client waits, so neither a slow log nor a revocation meanwhile can lose it. pairing goes
  ahead too: the new client cannot run anything but `status` unrecorded either. such entries are counted, and a
  `gap` entry comes before the next one that can be written: `lost` in all, of which
  `commands_not_run` (admissions that failed, so nothing happened) and `events` (which did happen),
  and the time of the first (`since`). `uncertain` means that some of them may be in the log after
  all, or that some may not be counted: a write failed, and what it left could not be cut off, or
  there were too many missing changes to remember each (see notes).

a log that is found damaged is not written to any more, which would hide the damage, so every command
but `status` is refused until the user clears it. that is remembered over restarts, even if the files look whole
by then. all of it is checked before the first entry after a start, and whenever the audit tab is
opened. while the app runs it also knows where the log ended, and before each entry it checks the
length of the newest file, so entries cut off meanwhile are noticed. if that file is full, this comes
before the next one is begun. a change that keeps the length, or one to an older file, shows only when
all of it is checked.

**who can get at it.** there is no command, route, or tool for it. the audit tab shows the last 200
entries and the state of the chain. "export log" writes all of it to a file that the user picks.
there is no share sheet: it previews the text in a window of another app, where a client may read
it. "clear log" asks first. it starts a new chain, whose first entry, `log_cleared`, says
whether the old one was whole, its last number and hash, and which changes are not to come back (see
above); only then the old files are deleted.
on mimic's own screen the log is masked like a password for clients, and the window is
`FLAG_SECURE` while the tab is open.

**what the chain does not prove.** the hash has no key, so whoever can write the app's private files
(root, or the app itself if it is taken over) can make up a whole new chain, and cutting off the
newest entries, or deleting the whole directory while the app is not running, leaves a chain that is
whole. comparing with an earlier export, or a last hash noted from the ui, shows all three. the notes
can be changed in the same way.

**not measured yet**: how long the sync before each command takes on a real phone, and what a busy
client's entries (up to ten syncs per second) mean for the wear of its flash.

## request limits

the numbers are in `Host` and `Defaults`.

| limit | value | answer |
|---|---|---|
| the request line and all headers together / headers | 32 KiB / 100 | 400 |
| the body | 1 MiB | 400 |
| the body for `/pair` / its fields, none nested | 4 KiB / 8 | 400 |
| the label of a client that pairs, over http and intents | 64 characters | 400, or a failed result |
| a request comes in: without a byte / in all | 5 s / 10 s | 408 |
| a response is taken by the client | 30 s | closed |
| requests served at once, and in line for that | 6, and 12 for up to 10 s | 503, or closed if too many do not fit |
| requests of one client in progress | 3 | 429 |
| connections from one vpn address | 4 | 429 |
| requests of one client, over all surfaces | 10/s, 40 at once | 429, or a failed result over intents |
| requests without a valid token, by address | 10/s, 40 at once | 429 |
| broadcasts in line | 16 | a failed result |

- the time for reading starts when a worker begins to read, and ends with the last byte of the
  request. **waiting for the user's answer is not part of it**: that has its own 120 s
  (`PROMPT_TIMEOUT_HTTP_MS`).
- rest and mcp share the server, so all of it holds for both. intents have no connections: there
  the rate, the line, and the broadcast window apply.
- a client that waits for approvals holds 3 of the 6 workers at most. two clients that do so can
  still take all of them for up to 120 s; others get a 503 then, after 10 s in line. that is on a
  timer, and does not wait for a worker. the timer may be late (the device was asleep, or is very busy),
  so a worker looks at the clock as well before it begins: nothing is served after its 10 s.
- those 503s have threads of their own, as many as there are places in line, so they are sent also while
  the server is flooded. a connection for which there is no place in line shares 4 threads, and 16
  places to wait for those, with all others like it. beyond that it is closed **without an answer**.
- one vpn address has 4 connections at most, with or without a token, so 2 workers are always left
  to other peers. two hostile peers together can still take all of them.
- the size limits apply before the token is checked, and so does the memory they allow: for 6 workers,
  32 KiB of head and 1 MiB of body each, about twice that while a body is decoded. it is not parsed
  before that: json can take many times its size in memory. the one exception is `/pair`, with its
  own limits, which are checked before there is room made for the body.
- the rate of clients and that of addresses are counted apart. at most 256 addresses are kept track
  of, and more are refused for a while; no number of them can take the place of a client.
- 429 and 503 come with `Retry-After: 1`. for connections that are turned away without being read, they
  are sent by those other threads, so neither the thread that accepts nor a worker waits for them.
- all apps on the device share the loopback address, so connections from it are not limited one by
  one, and requests without a token are counted together. a hostile app on the device can
  therefore still get in the way of others, by keeping the workers busy with half requests, or by
  using up the rate for pairing. it cannot use up the rate of a client. android does not say who
  sent a broadcast, so the same goes for the line of broadcasts.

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
