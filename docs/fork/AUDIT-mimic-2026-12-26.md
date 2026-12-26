# Audit: khimaros/mimic (phone-as-MCP)

Date: 2026-12-26
Commit read: 30013eb (2026-12-22), versionName 0.9.0
Repo: https://github.com/khimaros/mimic — GPL-3.0, created 2026-06-21, 11 commits, 9 stars, 7 forks, 9 releases (GitHub, checked 2026-12-26)

Scope: read README/DESIGN/ROADMAP, AndroidManifest, accessibility config,
build.gradle.kts, release workflow, and the main Kotlin sources (AppState,
TokenStore, Permissions, Protocol, Commands, HostService, Mcp, MimicService,
NodeTree, Net, CommandReceiver, BootReceiver, MainActivity) plus e2e tests.
Not built, not installed, not run on device. CLI shell script and Palette.kt
not line-audited.

## Verdict

Do not build from scratch first. Trial mimic in a locked-down configuration,
then fork only for the gaps below. Its architecture is exactly the shape we
wanted: one transport-agnostic command core exposed over intents, HTTP REST
and a streamable-HTTP MCP endpoint, with on-device UI-tree filtering.

## What is good

- Surfaces off on fresh install; HTTP/MCP bind 127.0.0.1:8473 by default;
  LAN/0.0.0.0 bind is opt-in and flagged in the UI.
- Auth on by default. Per-client tokens (24 random bytes), constant-time
  compare, GUI-only mint/revoke, individual revocation.
- Pairing: 6-digit code, 2-minute window, 5 attempts, one-time.
- Fine-grained authorization exists: per (token, action class, target app)
  allow/deny/ask with on-device approval overlay and remember scopes
  (once / this app / all apps). Action classes split read / interact / type /
  launch / screenshot / packages.
- Global kill switch, per-surface toggles, foreground-service notification
  while serving, intents receiver disabled at component level when off.
- Zero external dependencies (org.json, java.net, platform UI). No analytics
  or telemetry code in the sources read. allowBackup=false.
- Semantic interaction: click by text/id/class/desc re-resolved at call time,
  compact interactive+visible dump for small agent context, scroll-until-found,
  wait-for-node, screenshot via accessibility API (API 30+).
- Signed releases with SHA256SUMS, pinned GitHub Actions, CI lint + tests,
  device e2e suite (roadmap claims 48/48 on emulator, earlier milestones on
  Pixel 8 Pro — author-reported, not verified by us).
- Small and forkable: ~13 Kotlin files, minSdk 26, targetSdk 34.

## Gaps and risks (ranked for our use)

1. **Approval is OFF by default.** With require-approval off, any valid token
   has full control (read, tap, type, launch, screenshot). Must turn approval
   ON before first real use. Auth can also be switched off entirely — never.
2. **Plain HTTP, no TLS.** Loopback + adb forward is safe. For Pi/Rosco access
   over Tailscale the server must bind a non-loopback interface; token and
   screen content then travel plaintext inside the WireGuard tunnel (acceptable)
   only if bound to the Tailscale interface address specifically. Binding LAN
   or 0.0.0.0 exposes plaintext token + screen data to the local network.
   Unverified: whether the bind spinner lists the Tailscale (tun) IPv4 on the
   moto g77.
3. **No hard blocklist.** No pre-seeded deny for banking/authenticator/payment
   apps; protection depends on approval prompts and remembered rules.
   `launch` accepts arbitrary component/action/URI (deep links, exported
   activities) and its approval target is the generic "(intent)" for
   action/URI launches.
4. **Approval target race.** The target app is resolved before the prompt;
   if the foreground app changes while the prompt waits (up to 120 s), the
   approved action runs against the new foreground app without re-checking.
5. **No audit log.** Commands are not recorded on-device. For agent control
   this is the missing monitoring layer; a fork should log
   timestamp/client/action/target/result (no screen content).
6. **Token storage and lifetime.** Tokens are permanent (no expiry/rotation)
   and stored plaintext in app-private SharedPreferences (backup disabled,
   unreadable by other apps without root, but not Keystore-encrypted).
   Pairing codes and legacy tokens are auto-copied to the clipboard without
   the sensitive-clip flag.
7. **Hand-rolled HTTP server.** No header/body size limits, no socket
   timeouts, 4 worker threads: slow or oversized requests can stall the
   surface (DoS) if network-exposed. Token also accepted via `?token=`
   query string (leaks into logs/history). Unauthenticated `/healthz`,
   `/cli/mimic`, `/SKILL.md` allow fingerprinting/bootstrap by anyone who can
   reach the port.
8. **No password-field redaction.** NodeTree serializes node text without
   checking `isPassword`; read/screenshot can capture sensitive content.
   Per-app approval mitigates, a fork should redact.
9. **Intents surface:** exported broadcast receiver when enabled; STATUS is
   unauthenticated and leaks bind/auth/approval state to any app. Keep
   intents OFF; we do not need it.
10. **MCP implementation is minimal/hand-rolled:** stateless JSON-RPC,
    initialize/tools/list/tools/call/ping, no SSE or sessions, echoes the
    client's protocolVersion. Probably fine for Claude Code/Codex, but client
    compatibility is unproven until tested live.
11. **Young, single-author project:** 11 commits, 9 stars, v0.9.0, GPL-3.0
    (a distributed fork must stay GPL; personal use is fine). Docs drift:
    ROADMAP says legacy tokens default to allow-all; code defaults every
    token to ask (code wins, safer).

## Recommended trial configuration

- Install signed release APK, verify SHA256SUMS.
- Enable accessibility service; surfaces: MCP on (HTTP on only if CLI needed),
  intents OFF.
- Require auth ON, require approval ON, start-on-boot OFF initially.
- Bind: loopback first (adb forward test). For Pi access, bind only the
  Tailscale interface address if listed; never LAN/0.0.0.0.
- Separate tokens per client (Rosco-via-Pi, Claude, Codex); default mode ask.
- Grant read-only first (read/packages) for a harmless app; deny screenshot,
  type and interact until behaviour is observed; explicitly deny banking /
  authenticator / payment apps at first prompt.
- Test ladder: status -> dump Settings -> launch harmless app -> click ->
  screenshot; then Claude Code and Codex as MCP clients from the Pi;
  verify revoke and kill switch actually cut access.

## Fork backlog if trial succeeds

Audit log; hard blocklist (banking/auth/payments) that approval cannot
override; password-field redaction; foreground re-check after approval;
token expiry + Keystore-backed storage + sensitive clipboard flag;
Tailscale-only bind guard; HTTP request limits/timeouts, header-only token;
remove query-string token.

## Open questions

- Does the bind spinner expose the Tailscale interface on the moto g77?
- Do Claude Code / Codex on the Pi accept the hand-rolled MCP endpoint
  (custom x-mimic-token header, stateless JSON responses)?
- Battery/foreground-service behaviour on the moto g77 over a full day.
- Locked-screen behaviour (launch blocked by background-activity rules;
  dump of lock screen?).
