# requirements

product requirements for Phone MCP, called "mimic" below (see [FORK.md](FORK.md)). it is never
okay to regress on these in a release.

## scope

an android app that registers as an accessibility service and exposes a small set
of capabilities to external automation, over one or more local surfaces:

- **view**: read the accessibility node tree of the active window(s).
- **interact**: drive the ui (tap, long press, swipe, click, set text, and the
  global navigation actions back, home, recents, and notifications).
- **launch**: start an app or activity (by package, component, or action/uri).
- **list**: enumerate launchable apps (package, label, launcher component).
- **capture**: take a screenshot (a last resort; the text tree is preferred).

nothing else: no notification reading, and no contact, phone, or storage access.
the one networking facility is a local http server, bound to loopback (127.0.0.1)
by default so data stays on-device; the user may opt to bind a vpn tunnel address
(meant for tailscale) to reach it from another machine, still gated by the token.
it never binds a lan or cellular address, or all interfaces. the permission surface stays as small as the accessibility framework and
that local server require.

## R1 view

- R1.1 return the node tree of the active window as machine-readable json.
- R1.2 each node carries at least: a role/class, text, content-description,
  resource-id, screen bounds, center coordinates, and which actions it supports
  (clickable, long-clickable, editable, scrollable, focusable, checkable).
- R1.2a a node that supports an action but carries no text or content-description
  of its own takes a label from its descendants, so an actionable row is never
  anonymous -- android's dominant pattern puts a row's name in child text views
  of a clickable container, and a dump of unnamed containers is one an agent
  cannot choose from. the node's own text/content-description are never
  overwritten, so a borrowed label stays distinguishable from a real one.
- R1.3 support server-side filtering to reduce returned size: interactive-only,
  text-bearing-only, visible-only, depth limit, and package scope. filtering
  happens on the device so the wire payload stays small. filters combine and all
  must pass, so one dump can ask for what is interactive *and* visible without a
  second dump to join against. interactive means the node carries an action the
  service can perform; focusability alone does not make it a target.
- R1.4 support server-side query: find nodes by text, resource-id, class, or
  content-description, with exact, contains, or regex matching.
- R1.5 support output shaping: tree vs flat vs compact form, and selection of
  which fields are included. field selection applies to every format -- in
  compact the chosen fields are the columns, in the order asked for -- so the
  cheapest format can still carry whichever attribute the caller needs.
- R1.6 support waiting for a node matching a query to appear in the active window,
  polling server-side with a configurable timeout and a sensible default; return
  the matches when found, or a clear timeout failure. (preferable to a client-side
  sleep.) the timeout is capped under the broadcast window on the intents surface.

## R2 interact

- R2.1 tap, long press, and swipe by absolute screen coordinates.
- R2.2 click a node located by text, resource-id, or coordinates.
- R2.3 set the text of an editable node located by text or resource-id; with no
  target given, set the text of the node that currently holds input focus.
- R2.4 perform global navigation: back, home, recents, notifications.
- R2.5 interaction is stateless: a target is re-resolved on every call from
  coordinates, text, or resource-id. no reliance on ephemeral node ids that go
  stale when the screen changes.
- R2.6 launch an app or activity by package, explicit component, or action/uri.
  this is subject to android background-activity-launch rules. optionally block
  until the launched app owns the active window, reporting whether it reached the
  foreground within the timeout.
- R2.7 capture a screenshot (png/jpeg, optional downscale) via the accessibility
  framework. http returns raw image bytes, mcp an image content block, intents
  base64; the cli writes it to a file. it is a last resort relative to the tree,
  and is rate-limited by android to about one per second.
- R2.8 list launchable apps as {package, label, launcher component}, optionally
  filtered by a substring of either; the component is ready to pass to launch.
  only apps visible through the manifest queries are returned, so no broad
  package-visibility permission is required.
- R2.9 scroll the active window in a direction (up/down/left/right, naming the
  content reveal). optionally keep scrolling until a node matching a query is
  visible on screen (the tree may hold off-screen rows, so the match is restricted
  to visible nodes), returning the on-screen matches, and stopping at a timeout, a
  scroll cap, or when a scroll no longer changes the screen (the end of the
  content). a match already on screen satisfies it immediately (scroll-into-view),
  with an option to instead skip the already-visible matches and stop on the next
  occurrence. without a query, perform a bounded number of scrolls. on the intents
  surface, the timeout and the scrolls are kept within the broadcast window; if not
  all of the scrolls fit, it fails and says how many were done.

## R3 surfaces and protocol

- R3.1 the same view/interact command core is reachable over three independently
  toggleable surfaces:
  - **intents**: ordered broadcast intents invoked with `am`/`termux-am`/adb
    `broadcast`; results returned in the broadcast result data as base64-json.
  - **http**: a token-gated rest api (`/v1/<cmd>`), json in/out.
  - **mcp**: an in-app model context protocol server (streamable http, json-rpc)
    on the same port (`/mcp`), exposing the commands as mcp tools.
- R3.1a the http/mcp server binds loopback (127.0.0.1) by default. the only other
  address it may bind is an ipv4 address in 100.64.0.0/10 (the range tailscale
  uses) on a vpn tunnel interface and on no other kind of interface, to reach it
  from another machine; this is
  enforced in code, not only in the ui, and anything else, a carrier cgnat address
  included, falls back to loopback. it keeps being enforced while the server runs:
  when the vpn goes away or another interface takes the address, the server leaves
  it for loopback without the app being opened, and answers no new request on it
  meanwhile. leaving an address, for any reason, closes the connections made on it:
  no request from one starts a command afterwards, including one that was waiting
  for approval. status, the ui, and the copied address give the address in use, never a
  saved one that is not. neither the range nor the interface proves
  tailscale, and the ui and docs must not claim that it does. the server rebinds on change and the token
  still gates every request. action results returned to mcp clients are unambiguous: a clear
  affirmative on success, the error text with isError on failure.
- R3.1b no request may crash the app. a malformed or oversized http request, or a
  `/v1` body that is not a json object, gets a 400.
- R3.1c a request whose listener was closed or whose surface was switched off changes
  nothing afterwards: it uses no pairing code or attempt, gets no token, leaves no
  remembered approval, and starts no command. this holds for each surface on its own,
  while the others stay on, and switching it back on does not revive the request.
  Listener retirement, bind changes, the kill switch and any actual surface change
  in either direction invalidate the device-wide pairing code and pending redemptions.
  An unrelated surface switch leaves an otherwise valid approval pending.
- R3.1d no client can keep the server from answering others by being slow or eager: the time to
  read a request and to send a response, the requests served and waiting, and the rate and the
  requests in progress of each client are limited, and whoever is over a limit is told so (408,
  429, 503). none of these limits cuts short the wait for the user's approval. the rate of a
  client is counted over all surfaces together, and requests without a token cannot use it up. no
  single vpn peer can take all workers, with or without a token. a request that waits in line gets its
  503 in time, also if no worker is free or many others are being turned away, and is never served after
  that time. one that does not even fit in the line gets a 503 too, unless too many of those come at
  once: then its connection is just closed. what is read before the token check is limited in total.
  (an app on the device without a token can still slow the server down, since they all share one
  address, and so can several vpn peers, or two clients that wait for approvals, together.)
- R3.2 the intents result must survive `am`/`termux-am` output parsing and need
  no storage permission; the localhost surfaces return plain json.
- R3.3 every command reports a clear status and error message on failure
  (service not enabled, bad token, target not found, bad arguments).
- R3.4 because `am` from a non-shell uid cannot return a result, the cli must
  also work over the localhost http surface (reachable from proot, native
  termux, or the host via `adb forward`) and over adb when connected.

## R4 authentication and pairing

- R4.1 the accessibility service must be enabled by the user in system settings.
  this is the first, non-bypassable gate.
- R4.2 every command on every surface must carry a secret token. requests without
  a valid token are rejected, so other apps on the device cannot read the screen
  or inject input (the localhost socket is reachable by any local app). this
  cannot be turned off, and covers status. the only exceptions are redeeming a
  pairing code and a liveness check (`/healthz`) that returns only `{"ok":true}`.
- R4.2a over http the token is accepted only in the `x-mimic-token` header, never in
  the url, where it would leak into logs and history.
- R4.3 tokens are per-client: each client holds its own secret, so one can be
  revoked without disturbing the others. a client obtains a token two ways:
  - **pairing**: the user taps "start pairing" in the app, which opens an
    explicit, time-limited window and shows a one-time, attempt-limited 6-digit
    code. the client exchanges the code -- over whichever surface is reachable,
    including http -- for a freshly minted token. the code is valid only inside an
    open window and only once; outside a window every code is rejected.
  - **legacy token**: for clients that cannot run the handshake (mcp config and
    the like), the app can reveal a token to paste in by hand.
- R4.3a every token expires 30 days after it was made. an expired one is refused on every surface,
  and that is in the audit log. the ui shows each client's end, and a client can ask for its own.
  only the user can renew a token, at the device. that does not bring back a request whose token ran
  out while it was in progress. setting the clock back by more than a day does not
  make one last: while the clock is that far behind the latest time that the app has seen, also before a
  restart, no token works, for new requests and for those in progress. that ends when the clock is right
  again, or when the user says at the device, asked for just that, that it is right now: all tokens end
  then, for good, whatever the clock says later, until the user renews them. meanwhile clients are neither
  added nor renewed, and pairing cannot decide it. a renewal begun before that decision does not count
  after it. accepting the clock also closes any pairing window. repeated short process
  restarts must not reset elapsed time or multiply the rollback allowance. a pending
  approval must still have its original live surface, listener, token, clock era and
  policy at the file rename, including on retry. tokens from a version without an end
  get one, counted from when they were made, and
  the user is told.
- R4.4 tokens are stored only in app-private storage (unreadable by other apps
  without root) and compared in constant time against every issued token. they are encrypted there
  with a key that does not leave the android keystore, and never saved otherwise. if the key is lost
  R8.8 applies. a file that an earlier version has left in plain text is replaced at the first start.
  that happens once: a plain file that turns up later is refused, as in R8.8.
- R4.4a R8.8 also applies to saved clients that are not the ones saved last, so putting back an older file
  does not undo a revocation that was reported as saved. a crash at any point while saving leaves
  a state that is accepted. once a save is reported as done, no other content is accepted: neither an
  older one, nor one of a change that failed or was overruled, also after a power loss. this does not hold against whoever can write all of the app's private data.
- R4.5 the user can revoke a specific client, or all of them, from the app; a
  revoked client is rejected immediately while the rest keep working. that includes
  its requests in progress: none of them starts a command, leaves a grant, or begins a
  response after that, even if the user approves its prompt, and nothing done at the
  same time (another client pairing) brings it back. what was already started or sent
  cannot be undone. minting a token outside pairing (the legacy token) and all
  revocation are gui-only, so they require physical access to the device -- a remote
  client cannot mint extra tokens or revoke peers.
  Revoking one or all clients, changing approval settings, modes, grants, denials or
  the blocklist, renewing a token or creating a legacy token invalidates pairing when
  the user acts. Clock rollback detection or recovery, storage recovery and starting
  over do the same. A paired client awaiting rename must still pass this check.
  Replacement, use, expiry, exhausted attempts and process restart end the code.
  An older save finishing, a wrong guess with attempts left, malformed or rate-limited
  requests, another token expiring and a coverage lapse alone preserve the current code.

## R5 clients

- R5.1 a self-contained posix shell cli (`mimic`) usable from termux with no extra
  runtime. it auto-selects a working transport (localhost http, else adb, else
  termux-am/am) and stores the token mode 600.
- R5.2 a `SKILL.md` documenting the surfaces, the cli, and mcp client config, with
  explicit guidance on using filtering/query to minimize context for agents.
- R5.3 the cli and `SKILL.md` are distributed from the repo. the app does not serve
  them, so an unauthenticated client learns nothing from the port.

## R6 build and test

- R6.1 the project builds with `make` (gradle under the hood).
- R6.2 end-to-end tests in python, run with `make test-e2e`, drive a real device
  or emulator over adb and skip gracefully when none is attached.
- R6.3 `make precommit` runs the checks expected before a commit.

## R7 app lifecycle and ui

- R7.1 a simple, dark onboarding screen walks the user through the steps that
  only a human can do: enable the accessibility service, pair a client or reveal a
  legacy token, choose the bind interface, and turn on the surfaces.
- R7.2 each surface (intents, http, mcp) has its own independent on/off toggle
  and acts as a local kill-switch. stopping the intents surface disables the
  receiver component outright; stopping http/mcp stops the localhost server. a
  fresh install has every surface off.
- R7.3 an opt-in "start on boot" restores the surfaces after a reboot.
- R7.4 the ui lists active clients (label, id, kind) and updates live as clients
  pair; it copies the code and token to the clipboard when shown and the bind
  address on demand, so the common path needs no manual selection. a token that is
  ready only after the user has asked for a newer code or token, or has left the
  screen, is neither shown nor copied. a copied code or token is marked as sensitive, and is
  taken off the clipboard after a while, or when the app is next in front if it cannot see the
  clipboard then. nothing else is ever cleared.
- R7.5 the bind interface is chosen in the ui from loopback and each detected
  vpn tunnel address, shown with its interface name; a non-loopback choice is
  flagged as plain http over a vpn that mimic cannot identify.
- R7.6 the Settings tab offers a global kill switch that disables every surface at
  once (the intents receiver and the http/mcp server) and restores them when turned
  back on; it is kept in sync with the per-surface toggles. while the server runs it
  posts an ongoing notification that opens the app when tapped; the notification
  clears when the server stops or no surface is enabled.

## R8 authorization (fine-grained, per-token)

- R8.1 a global "fine-grained permissions" mode, on by default: every command is
  authorized per token before it runs, so a fresh install cannot be driven by a
  token alone. turning it off skips per-token rules. the keep-awake cap can still
  block unattended commands for up to 120 seconds (R8.3).
- R8.2 authorization is keyed by (token, action class, target app). classes:
  read (dump/find/wait), interact (tap/long-press/swipe/click/scroll/global), type
  (set-text), launch, screenshot, packages; status and pair are exempt. the target
  is the launched app for launch, the foreground app for reads/input/screenshot,
  and all apps for the package listing. the app a launch is authorized as is the app
  it starts, however it is asked for; a package and component that disagree are
  refused.
- R8.3 each token has a mode: ask (prompt on an unknown class/app) or allow-all
  (allow unknown pairs by default). every client defaults to ask. explicit
  intent confirmation still applies. After 15 minutes of continuous keep-awake use, the next eligible interactive
  action requires phone approval even under `allow_all` or with approvals off.
  The cap survives restart. A cap-only answer applies once and saves no rule.
  HTTP and MCP wait up to 120 seconds, intents up to 8 seconds.
  Authenticated status reports the caller’s `keep_awake.active` and `remaining_ms`.
- R8.4 on an unknown (class, app) the user is prompted over the foreground app
  (allow or deny, with remember scope: once, this app, or all apps). the request
  blocks until the answer or a per-surface timeout (the localhost surfaces wait
  long enough for a human; intents is capped under the broadcast window), then
  returns the real result or, on timeout, a clear permission_required for retry.
- R8.5 the prompt is drawn as an accessibility overlay (needs no extra
  permission); if the optional "draw over other apps" permission is granted, a
  more robust application overlay is used instead.
- R8.6 grants are stored per token and revocable individually in the ui (and drop
  with the token when it is revoked). the ui lists each client's grants and mode.
  remembering and revoking grants happen at the device (prompt or ui), never from
  a remote client.
- R8.7 a change to tokens, modes, or grants is on disk before it is reported as done,
  so a crash cannot bring back a revoked client or grant. one that gives access has no
  effect before that. tokens, modes, and grants are saved as one: a save lands whole or
  not at all, so a restart never finds a mix of two states, whatever failed. any change
  that cannot be saved is reported at the device, and can be tried again (a new client
  must be added again). one that is made, but might not survive a power loss, is reported
  too. a new token that is revoked before it is saved is never shown or given out.
- R8.8 saved tokens, modes, and grants that are damaged, ambiguous (two clients or two
  grants with one id, or two grants for the same thing), or cannot be read let no client
  in, and the device says so. they are not overwritten until the user starts over.
- R8.9 clients and grants saved in the older format (upstream mimic's) are not migrated:
  every client must be paired again. if only such data is found, R8.8 applies: no client
  is let in, and the device says that it was found and is not imported. it is deleted only
  when the user starts over. next to data in the current format it is ignored.
- R8.10 no client can launch, read, screenshot, or act on a blocked app, whatever its mode
  and grants, and also with fine-grained permissions off. this is checked when a command is
  admitted, and again against what is on screen right before each act, read, or screenshot.
  no prompt is shown, and the error says only `blocked`.
- R8.11 authenticators, password managers, and major es/eu banking and payment apps are
  blocked by default. the user can add and remove apps, only in the ui; removing one takes a
  confirmation, with a warning if it is a default. no client can do it, including by
  operating mimic's own screen. changes are durable as in R8.7, and "revoke all" keeps them.
- R8.12 the text and description of a password field are masked wherever a client could see
  them or test for them. typing or pasting into one is refused by every route that can be
  recognized (set-text, the on-screen keyboard, "paste", by gesture or by node), also if it is
  not known what has the focus; and so is a screenshot while one is visible or focused.
- R8.13 a command on the screen acts only on the app it was authorized for. if another app is
  in front at any read or act, also after an approval or in the middle of a long command, it
  is refused, and has to be asked for again.
- R8.14 a client can launch only an app's launcher entry by its mode and grants. any other
  component, action, or uri needs the user's approval every time, whatever the mode, the
  grants, and the approval switch, with the full intent in the prompt.
- R8.15 a click or gesture on a launcher, recents, the notification shade, or a chooser is
  refused if what is there has the name of a blocked app. this is best effort: R8.10 holds if
  the app is opened anyway.
- R8.16 no error or prompt names a blocked app.
- R8.17 no prompt comes up while a gesture is running, or may be, also if its request was
  revoked, or if a scroll could not lift the finger. gestures are limited to 8 seconds. over
  intents, no gesture or scroll step is started unless its duration and a safety margin fit in
  what is left of the broadcast window. this is a limit on what is dispatched, not a guarantee
  that android completes the gesture, or reports its end, within the window.
- R8.18 the time a request waits behind others counts towards its approval timeout. if there is
  too little left for the user to answer, they are not asked, and the client is told to retry.
- R8.19 while a prompt is up, no other command on the screen is authorized or prompted for. a
  token or pairing code on mimic's own screen is masked like a password.

## R9 audit log

- R9.1 the device keeps a log of security events: pairing, tokens made and revoked, modes, grants
  and denials, blocklist edits, surface switches, the kill switch, and for every command of a
  client the decision (client id and label, surface, command, class, target package, outcome,
  time, and an id that all entries of one request share). unknown commands and mcp tools are
  refused, and count as commands here. repeats of status and of the same refusal, also because
  the user could not be asked, are counted and written together. a decision that follows another
  entry of its request is always written.
- R9.2 mimic never puts tokens, pairing codes, typed text, or other arguments in it, or anything read
  off the screen. (a label and a target are a client's own choice, within a fixed form.)
- R9.3 entries are only added. each has a hash over the one before it, so that a changed or missing
  entry shows. the log is limited in size: the oldest entries are dropped, that is on record, and
  the rest can still be checked. old files that cannot be deleted are limited in number too, however
  often the log is rotated or cleared: at the limit nothing is written or cleared until they can be
  deleted. dropped entries are not shown or exported, also if the log is damaged. if the damage hides
  which those are, the ui and the export say so. the docs say what the chain does not prove.
- R9.4 no command that needs permission runs unless its admission is safely in the log. `status` is
  exempt, as from approval: it runs also if it cannot be logged. a log that cannot be written, or
  is damaged, stops all other commands, and never what takes access away. the device tells the user.
  damage counts until the user clears the log, also after a restart. an approval whose command is
  refused, as it could not be logged or its time was up by then, is not remembered. nor is one whose
  command did nothing because its first gesture no longer fit in the time left. a command that was let
  through and did nothing for lack of time is on record as `expired`, with the id of its request.
- R9.4a a change that gives access is saved together with a record of it, in one step, so that a crash
  cannot leave access that is not in the log: what is missing there is added at the next start, once.
  what was in the log is not added again, also if its entry has been dropped since to make room.
  this holds for tokens, modes, grants, and the blocklist, and also for the surfaces, the kill switch,
  the server address, and turning approval off. the same goes for what takes access away. entries that
  could not be written are counted, and that is on record, once, also after a crash, and however many
  starts fail to add a change that is missing. if there are more of those than can be told apart, or the
  count itself cannot be saved, it may be off; the first of these is on record. if it cannot be found out at the start what
  is missing, or it cannot be added, that is tried again until it works, and commands are refused as
  in R9.4 meanwhile. a record of the switches that cannot be read is itself on record.
- R9.4b saving a change, above all a revocation, never waits for the log, nor for another change that
  does. a denial that the user has remembered is in force, and saved, before its request waits for the log.
- R9.5 the user can view, export, and clear it in the ui. exports that hang hold up nothing else, and
  are limited in number: one too many is refused before the log is copied, and the ui says so. clearing takes a confirmation, and is the
  first entry of the new log. nothing from before it comes back, also not after a
  crash or a restart, if it is cleared while the app starts, or once that first entry has been dropped.
  if that cannot be made sure, the ui says that the log is not cleared completely. no client can read or clear it on any surface, nor read it off mimic's own screen.
