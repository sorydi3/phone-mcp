# mimic fork hardening plan

Date: 2026-12-26
Base: khimaros/mimic @ 30013eb, v0.9.0, GPL-3.0
Audit: AUDIT-mimic-2026-12-26.md

Decision (user, 2026-12-26): fork and harden first, before any trial on the
real phone.

## Fork identity

- Own applicationId (working name: `com.sorydi3.phonemcp`) so the fork never
  collides with upstream-signed installs/updates.
- Own release signing key, backed up offline; losing it means reinstall.
- Keep GPL-3.0, upstream attribution, and a clear fork notice in README.
- GitHub fork via connector failed 2026-12-26 (403, integration cannot fork).
  Options: user forks in browser, or push to a new sorydi3 repo (no fork
  relationship). Local work does not depend on this choice.
- As built: applicationId `com.sorydi3.phonemcp`, label Phone MCP, version
  0.10.0; the Kotlin package stays upstream's (see FORK.md). The signing key
  is in use. Offline backup is pending (see SIGNING.md). Signed v0.10.0 was
  installed and passed [limited live checks](MCP-CONFORMANCE.md). The full
  device e2e suite was not run.

## Slice 0 — baseline before changes

- Build unmodified debug APK, run lint, record APK hash and toolchain versions.
- Confirm no network egress in code paths (static review) and list every
  permission in the merged manifest.
- Done when: clean build from a fresh checkout with documented commands.

## Slice 1 — safe defaults (the big one)

- `requireApproval` defaults ON for fresh installs.
- Auth cannot be disabled while bound to a non-loopback address; ideally
  remove the auth-off toggle entirely.
- Bind allowlist: loopback, or a 100.64.0.0/10 address on a VPN tunnel
  interface only (carrier CGNAT uses the range too; neither check proves
  Tailscale). Remove LAN and 0.0.0.0 options from the UI and reject them in code.
  Keep checking while running: fall back to loopback when the VPN goes away or
  another interface has the address, and report the address actually in use.
- Token via header only; remove `?token=` query support.
- Remove unauthenticated `/cli/mimic` and `/SKILL.md` bootstrap routes
  (or require auth); `/healthz` returns no server name/version.
- Intents surface: remove, or keep component-disabled with STATUS requiring
  auth. Default: remove — we have no use for it.
- Done when: fresh install cannot be driven by a token alone without an
  on-device approval, and cannot bind a LAN address.

## Slice 2 — hard limits approval cannot override

- Hard blocklist of packages (banking, authenticators, payment, password
  managers; user-editable list, seeded with known apps): read, interact,
  type, screenshot and launch all denied, no prompt shown.
- Password-field redaction in NodeTree: `isPassword` nodes serialize text as
  a fixed mask; label inheritance must not leak their content either.
- Foreground re-check after approval: if the target package changed while
  the prompt waited, deny and require a new request.
- Launch restricted to package launcher intents; arbitrary component /
  action / URI launches removed or always-ask with the full intent shown.
- Done when: tests prove blocklisted package, password node, and
  foreground-switch cases are denied/masked.

## Slice 3 — monitoring and abuse limits

- On-device audit log: timestamp, client label/id, action class, target
  package, decision (allow/deny/ask outcome), result. No screen content,
  no typed text. Viewable in app, exportable, size-capped with rotation.
- HTTP hardening: max header size, max body size, socket read timeout,
  per-token rate limit, auth failure backoff.
- Pairing/token race fixes: synchronize redeem; attempts decrement atomically.
- Done when: a scripted burst of bad/oversized requests cannot stall the
  server, and every command in a test session appears in the audit log.
- As built: the log has the decision about a command, not its result. Bad
  tokens are rate-limited by address and not logged, and there is no further
  backoff: tokens are 192 random bits, and a pairing code allows 5 attempts.
  Repeated refusals and status calls are counted, not logged one by one, and
  `status` runs even if it cannot be logged.

## Slice 4 — token lifecycle

- Token expiry (default 30 days, renewable in GUI), last-used timestamp
  shown per client.
- Tokens encrypted at rest with an Android Keystore key.
- Clipboard copies marked sensitive (`EXTRA_IS_SENSITIVE`); ideally show
  token once with manual copy instead of auto-copy.
- Done when: expired token is rejected, prefs file contains no plaintext
  token, clipboard preview is masked.
- As built: all of `access.json` is encrypted, not only the tokens. Existing
  tokens expire 30 days after they were made, not after the update. Last use is
  kept in memory only. Tokens are still copied automatically, marked sensitive,
  and cleared after 60 s, but only if the app can tell that they are still there
  (best effort: from the background it cannot, and clears them when it is next in
  front). A second file, `access.anchor`, has the hash of the last `access.json`,
  so an older or a plain one put back later is refused. Replacing both files is
  not detected; that takes write access to the app's private data. While the
  clock is set back by a day or more no token works, and clients can be neither
  added nor renewed, until it is right again or the user confirms on the clients
  tab that it is right now, which ends every token for good until renewed.

## Slice 5 — MCP conformance and client proof

- Validate protocolVersion against supported set instead of echoing.
- Contract tests: initialize, tools/list, tools/call (read + denied +
  approval-required), unknown tool, malformed JSON.
- Live proof from the Pi: Claude Code and Codex as MCP clients over
  Tailscale, read-only grant first; Rosco path via Pi queue/REST.
- Done when: both clients list tools and complete a read-only dump of a
  harmless app, and a denied action returns a clear error.

## Trial gate (only after slices 0–3 at minimum)

Install on moto g77, accessibility on, MCP surface only, approval on,
Tailscale bind only, separate tokens per client, read-only grants first,
blocklist seeded with banking/auth apps before first token is minted.
Verify revoke + kill switch cut access immediately. One full day of
battery/foreground-service observation before interact/type grants.

Trial results: Android reported 0% usage over 7h53m, short of a full day.
The user explicitly waived the full-day gate for tap and enabled it with
approval required each time. The kill switch was proven on an earlier debug
build. The token revocation test remains open and has not been run.

## Out of scope for v1 fork

SSE/streaming MCP, multi-window view, pinch/multi-point gestures,
Play Store distribution, iOS anything.
