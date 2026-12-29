# roadmap

## milestone 1: minimal view + interact via intents (done; verified on device)

- [x] project planning docs (requirements, design, readme, contributing)
- [x] gradle + mise build scaffolding, makefile, .gitignore
- [x] accessibility service singleton and node-tree serialization
- [x] server-side tree filtering (interactive/text/visible/depth/package)
- [x] server-side query (by text/id/class/desc; exact/contains/regex)
- [x] output shaping (tree/flat/compact, field selection)
- [x] stateless interaction (tap/long-press/swipe/click/set-text/global nav)
- [x] command broadcast receiver with base64-json result data
- [x] token auth (salted hash, constant-time compare)
- [x] pairing handshake (6-digit expiring code -> secret token)
- [x] start/stop kill-switch by enabling/disabling the receiver component
- [x] launch-on-boot re-arm (boot receiver)
- [x] dark onboarding ui (service status, pairing, start/stop, boot toggle)
- [x] `mimic` posix shell cli
- [x] SKILL.md (raw intents + cli + context-reduction guidance)
- [x] python e2e tests over adb (`make test-e2e`)
- [x] debug apk builds clean with zero external dependencies

## milestone 2: surfaces + mcp (done; verified on device)

- [x] extract a transport-agnostic Commands core
- [x] localhost HostService: token-gated http server on 127.0.0.1
- [x] rest surface (`/v1/<cmd>`, json in/out)
- [x] in-app mcp server (`/mcp`, json-rpc tools over streamable http)
- [x] token stored app-private and revealable in the ui (was salted hash)
- [x] three independent surface toggles (intents/http/mcp) in the ui
- [x] cli auto-selects transport: http -> adb (incl. wireless) -> termux-am -> am
- [x] cli remote-shell quoting so spaced values survive the adb hop
- [x] docs updated (requirements, design, readme, skill)
- [x] whole app rebuilds clean with zero external dependencies
- [x] python e2e (`make test-e2e`) updated for the new ui + surfaces
- [x] app reconciles the host server with prefs on resume (fix found by e2e)
- [x] compact format sanitizes whitespace in labels (fix found by e2e)
- [x] http surface serves the cli + SKILL for bootstrap/update (`mimic update`)
      (removed in the fork's slice 1)
- [x] activity launcher (LAUNCH) on all surfaces + cli `launch` + mcp mimic_launch

## milestone 3: screenshot, output, pairing controls (done; verified on device)

- [x] cli outputs raw json by default (no deps); `--pretty` opt-in needs jq and
      errors clearly when absent; SKILL speaks json, README documents `--pretty`
- [x] screenshot (SCREENSHOT) via takeScreenshot: http raw image, mcp image block,
      intents base64; cli `screenshot [PATH]` writes a /tmp file and prints it
- [x] "clear paired" in the ui forgets the token (rejects all clients)
- [x] on-device verification: 18/18 e2e pass on a real pixel 8 pro (all surfaces,
      bootstrap, launch, and png+jpeg screenshot)

## milestone 4: per-client tokens, one-time pairing, revocation (done; verified on device)

- [x] one-time pairing codes valid only during an explicit, time-boxed pairing
      window ("start pairing"); no window means every code is rejected
- [x] redeeming a code mints a fresh per-client token (id + label), returned over
      the active transport and stored permanently client-side
- [x] cli `pair` works over the active transport (http included), fixing the
      proot/termux case where `am` cannot return the broadcast result
- [x] legacy tokens for manual mcp/other config, minted from the gui (copy-paste)
- [x] revoke a specific client token, or all, from the gui (token management is
      gui-only: minting outside pairing and revocation need physical access)
- [x] gui lists active clients (label, id, kind) each with a revoke button
- [x] the clients list updates live when a client pairs over http (no reopen)
- [x] `mimic text` with no target types into the currently focused field
- [x] docs updated (requirements R2/R4, design, readme, skill)
- [x] python e2e: pair over http mints a working token, one-time code cannot be
      reused, gui revoke invalidates one token only

## milestone 5: bind interface, copy ux, package listing (done; verified on device)

- [x] configurable http/mcp bind interface; the server rebinds live and falls back to
      loopback if an address is gone (limited to loopback or a vpn tunnel in the
      fork's slice 1)
- [x] ui copies the code/token on reveal and the address on demand; lists clients
      live; flags a non-loopback bind as network-exposed
- [x] `packages` lists launchable apps (package, label, component) over cli, mcp,
      intents -- permissionless via the existing manifest <queries>
- [x] mcp action results read as plain success/failure (isError + affirmative
      text), fixing a model misreading a successful launch as a failure
- [x] mcp e2e coverage (launch success/failure, tap/global, dump/find, packages,
      unknown tool) plus focused-field set-text and bind-default status
- [x] 33/33 e2e pass on a real pixel 8 pro

## milestone 6: per-token fine-grained authorization (done; verified on device)

- [x] global "require approval" toggle (on by default since the fork's slice 1)
- [x] per-token mode (ask | allow-all); paired clients default to ask, legacy to
      allow-all (headless clients cannot answer prompts)
- [x] action classes (medium): read, interact, type, launch, screenshot, packages;
      status/pair are exempt
- [x] target app resolved per action: foreground package for read/interact/type/
      screenshot, the launched package for launch, all for packages
- [x] allow/deny prompt over the active app via an accessibility overlay (no extra
      permission), with remember scope: once | this app | all apps; upgrades to an
      application overlay when the optional draw-over permission is granted
- [x] hybrid wait: block up to a per-surface limit (http/mcp 120s so a human can
      answer in-call, intents ~8s under the broadcast window), else return a clear
      permission_required for the client to retry
- [x] grants stored per token; resolution prefers an exact (class, app) rule over
      a (class, *) wildcard, else falls back to the token mode
- [x] ui lists each client's grants and mode; revoke a single grant or change mode
- [x] `packages` gains a `--fuzzy` (edit-distance) flag; fixed a cli regression
      that sent query=PACKAGES (the cli script now has e2e coverage)
- [x] docs updated (requirements R8, design, readme, skill) + python e2e (allow-all
      bypass, ask blocks then times out). the interactive allow/deny/remember and
      grant-revoke ui are verified by hand: the service overlay is not visible to
      uiautomator, so it cannot be driven in e2e.

## milestone 7: tabbed ui, wait, launch --wait (done)

- [x] split the onboarding screen into bottom tabs (general: accessibility +
      draw-over status + require-approval + boot; clients: pairing + per-client
      list with grants; surfaces: intents/http/mcp + bind) -- plain framework
      widgets, no androidx/material
- [x] `wait QUERY` polls the active window until a node matches, with a
      configurable timeout (default 10s) and a clear timeout failure; over cli,
      mcp, and intents (capped under the broadcast window)
- [x] `launch --wait` blocks until the launched app owns the active window,
      reporting `foreground`
- [x] docs updated (requirements R1.6/R2.6, readme, skill) + python e2e (wait
      found/timeout, launch --wait foreground, cli + mcp wait); harness is
      tab-aware

## milestone 8: scroll until found (done; verified on emulator)

- [x] `scroll DIRECTION` drags across the middle of the screen (avoiding edge
      gestures); direction names the content reveal (up/down/left/right)
- [x] the drag stays under one viewport and ends with a brief hold so it does not
      fling -- it moves a fixed distance, consecutive screens overlap, and no row
      is skipped between steps (a fling was skipping rows; caught on-device)
- [x] with a query, keep scrolling until a matching node is visible on screen,
      returning the matches (like find/wait); match forces filter=visible so it
      does not stop on an off-screen tree row; stop at the timeout, a scroll cap,
      or when a step no longer changes the screen (end of content); end-detection
      polls for the tree to settle so a slow update under load is not read as the end
- [x] a match already on screen returns at once (scroll-into-view); `--skip-visible`
      ignores already-shown matches and finds the next occurrence in the direction
- [x] without a query, perform `--steps` scrolls (default 1) and report performed
- [x] exposed on every surface (cli `scroll`, mcp `mimic_scroll`, intents capped
      under the broadcast window); authorized as the `interact` class
- [x] docs updated (requirements R2.9, design, readme, skill) + python e2e (scroll
      once, until-found-visible, not-found bounded, traverses-recycler, skip-visible,
      cli + mcp)
- [x] verified: full e2e suite 48/48 green on an android-34 emulator (the dev
      pixel having been unplugged); scroll robustness confirmed on the pixel too

## milestone 9: global kill switch + notification (done; verified on emulator)

- [x] the foreground host notification opens the app when tapped (content intent)
- [x] a global "enable mimic" kill switch at the bottom of the general tab disables
      every surface (intents receiver + http/mcp server) and restores them (off
      snapshots the on-surfaces; on restores them, or http/mcp by default); kept in
      sync with the per-surface toggles
- [x] the notification disappears when the server stops or no surface is enabled
      (HostService self-stops + removes the notification on a surfaceless start)
- [x] docs updated (requirements R7.6, design, readme) + python e2e (kill switch
      disables intents + http + notification, then restores them)

## fork slice 1: safe defaults

see [the brief](docs/fork/BRIEF-slice1-safe-defaults.md).

- [x] approval on by default
- [x] auth cannot be disabled: toggle removed, every command needs a valid token
- [x] bind allowlist (loopback, or 100.64.0.0/10 on a vpn tunnel interface), enforced
      in `HostService` before binding; the range is also checked in `AppState`
- [x] ui and docs say the range and interface are not proof of tailscale
- [x] listener follows the interfaces while running: leaves an address whose vpn is
      gone or that another interface also has, and returns when that clears
- [x] connections and pending requests are revoked with the listener that took them
- [x] switching off one surface revokes its pending requests, and on again does not
      revive them
- [x] pairing, remembered approvals, and command admission share one lock with
      revocation (`Access`), so a revoked request changes nothing
- [x] so do all changes to the token list, and revoking a client revokes its requests
      in progress, one with an approved prompt included
- [x] responses are admitted under that lock and cancelled by revocation
      (`Permit.deliver`)
- [x] malformed or oversized requests get a 400 instead of crashing the app
- [x] status, ui, copied address, and notification give the address in use; status
      has the saved choice as `bind_saved`
- [x] install docs point only to this fork's builds
- [x] token accepted only in the `x-mimic-token` header
- [x] unauthenticated cli/skill/index routes and `mimic update` removed; `/healthz`
      returns only `{"ok":true}`
- [x] intents `STATUS` needs a token
- [x] tokens, modes, and grants are saved in one file that is replaced atomically;
      damaged or ambiguous storage lets nobody in
- [x] grant ids are unique, so revoking one never drops another; so are client ids, which
      are 128 random bits now
- [x] a legacy token that is saved late does not replace a newer code or token on screen or
      on the clipboard
- [x] access given but not safely in storage is told at once; a cancelled token is not shown
- [x] no migration from the old preference files (the fork shipped with
      its own application id): fresh pairing is required. if only old files are found,
      nobody is let in until the user starts over
- [x] docs and python e2e updated
- [ ] build, lint, and e2e on a host with the android sdk and a device
- [ ] follow-up: make the security settings (surface toggles, the kill switch above all,
      approval, bind address) durable too

## fork slice 2: blocked apps and password fields

- [x] blocklist above modes, grants, and the approval switch; checked at admission and right
      before every act, read, and screenshot, against every window on screen
- [x] seeded with authenticators, password managers, and es/eu banks; edited only in the ui,
      saved in `access.json`
- [x] mimic takes no input from clients on its own screen
- [x] password fields masked in every output and query; typing and screenshots refused
- [x] static checks, debug hooks, e2e tests, and docs
- [x] commands on the screen bound to the app they were authorized for, also after an approval
      and between the steps of a long command
- [x] intents other than an app's launcher entry always ask, with the full intent shown
- [x] review findings: keyboard, "paste", and stale nodes for passwords; taps that open a blocked
      app; incomplete window lists; screenshots during a change; names in errors
- [x] re-review findings: launch by package goes to the launcher entry, never `CATEGORY_INFO`;
      gestures and prompts exclude each other; blocked before "too long"; a waiting prompt does
      not interrupt an approved command
- [x] third review findings: a gesture keeps prompts away until it has really ended; one deadline
      for the line and the prompt; a prompt is not taken for mimic's own screen; own token masked
- [x] final review findings: a scroll whose finger was not lifted counts as a gesture that has not
      ended; over intents, default durations and scroll steps count towards the broadcast window
- [ ] run `make test`, build, lint, and e2e on a host with the android sdk and a device
- [ ] check the seeded package names against the play store (see how sure each is in DESIGN.md)

## fork slice 3: audit log and request limits

- [x] append-only log of security events and command decisions, with a hash chain, synced entry by
      entry, in bounded segments whose rotation keeps the rest checkable
- [x] commands fail closed if they cannot be logged; what takes access away does not
- [x] audit tab: recent entries, state of the chain, export to a file, clear with a confirmation
- [x] no route, tool, or intent for it; masked on mimic's own screen
- [x] limits on reading, writing, waiting, rate, and requests in progress (408, 429, 503)
- [x] static checks, debug hooks, e2e tests, and docs
- [x] review findings: 4 connections per vpn peer; exports apart from
      saving; access saved together with its audit entry; 32 KiB for all headers; gaps, damage, and
      repairs outlast a restart; request ids; files that cannot be deleted; a timer for the line;
      clients and addresses counted apart; no command starts late; repeats counted
- [x] findings of the second review: no save waits for the log; switches, the
      address, and revocations are saved together with their entries; the length of a full file is
      checked before the next one is begun; a deadline, and threads of their own, for requests in line;
      cleared entries do not come back; the ui says that `status` still runs
- [x] findings of the third review: clearing waits for the journals of a start;
      what a journal may still have is named in each new segment, so rotation brings nothing back;
      repeats of `not_asked` are counted
- [x] findings of the fourth review: a remembered denial is in force and saved
      before the log is waited for; recovery is tried again until each change is accounted for, with
      commands refused meanwhile; a damaged journal of the switches is on record, and clearing fails
      until it is replaced; the limit on files that cannot be deleted holds for clearing, and at once
- [x] findings of the fifth review: pairing requests are small, flat, and
      parsed without building a tree, and their labels are limited; a loss is told once, whenever the
      app dies; dropped entries stay out of the export of a damaged log, or it says that they may not
- [x] findings of the sixth review: an approval whose command is too late is not
      remembered; a missing change is counted once over any number of starts; at most 2 exports at once
- [x] finding of the seventh review: an approval is not remembered if there was
      no time left for the first gesture of its command, and the log says `expired`
- [ ] run `make test`, build, lint, and e2e on a host with the android sdk and a device
- [ ] measure what the sync before each command costs on a phone, in time and in wear
- [ ] try an export to a real provider that hangs (a debug hook only stands in for one), and pairing
      windows that expire: no test does

## fork identity

- [x] applicationId `com.sorydi3.phonemcp`, and intent actions under it; upstream's namespace kept
- [x] app label, notification, prompts, and messages say Phone MCP; the cli, header, and mcp names stay
- [x] components written in full in the cli, the e2e suite, and the media script
- [x] signing variables and secrets renamed to `PHONEMCP_*`; docs/fork/SIGNING.md
- [x] version 0.10.0, static checks, and docs
- [ ] run `make test`, build, lint, and e2e on a host with the android sdk and a device
- [ ] regenerate docs/media/hero.png (`make media`): it still shows the old name
- [x] 2026-12-28 to 2026-12-29 · created the release key, configured GitHub Actions secrets,
      installed signed v0.10.0 and [verified live MCP calls](docs/fork/MCP-CONFORMANCE.md)
- [ ] [back up the signing key](docs/fork/SIGNING.md) and store the password in a password manager

## fork slice 4: token lifecycle

- [x] every token expires after 30 days; refused and on record then; shown per client, with last use
- [x] renewing in the ui, as an offer that a revocation overrules
- [x] `access.json` encrypted with a key of the android keystore; nobody is let in if that is lost
- [x] plain `access.json` of slices 1 to 3 taken over: ends from when each token was made, encrypted at
      the first start, a toast and an audit entry per client
- [x] `access.anchor`: only the `access.json` that was saved last counts, and a plain one is taken over once
- [x] a content that was given up does not count after the next save, and a start syncs the anchor it finds
- [x] `clock.seen`: no token works while the clock is set back by more than a day
- [x] a request goes by the end its token had when it came in, whatever is renewed meanwhile
- [x] findings of the third review: the time seen is saved while the clock is behind;
      tokens end for good (`ended`), and only by the user's own word that the clock is right; renewals and
      requests from before that are dropped; an approval does not outlive the token of its request; a content
      whose rename was never tried is taken out of the anchor even if the file cannot be read
- [x] codes and tokens marked sensitive on the clipboard, and cleared if known to be still there, by the mark
      and the text; clients tab `FLAG_SECURE`
- [x] static checks, debug hooks, e2e tests, and docs
- [ ] run `make test`, build, lint, and e2e on a host with the android sdk and a device
- [ ] see how long a save takes with the keystore of a real phone

## bounded interactive sessions

- [x] Add the General toggle, per-command ownership, battery guard, 90-second
      grace, 15-minute cap with phone reapproval, status and transition audit.
- [x] Use a passive accessibility badge and the approval window for screen power.
- [ ] Verify on Android with a short screen timeout, both approval window types,
      concurrent clients, revoke and kill during a prompt, low battery, screen off,
      service restart and a sustained session across the cap.
- [ ] Check foreground binding, pass-through taps, large fonts, password fields,
      secure screens and screenshot inclusion on device.

## backlog

- a key from the android keystore for the audit chain, so that root cannot simply make up a new one.
- mcp sse / streaming responses and session ids (currently request/response only).
- optional file-based result delivery for very large intent trees.
- multi-window / window-list view beyond the active window.
- a package's non-launcher activities (only launcher entries are listed for now).
- gesture paths beyond straight-line swipe (multi-point, pinch).
