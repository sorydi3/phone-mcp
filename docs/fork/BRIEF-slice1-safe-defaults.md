# Brief: Slice 1 — safe defaults (🤖 Claude implement)

Repo: ~/phone-mcp/mimic on the Pi, branch `hardening/slice1-safe-defaults`.
Context: docs/fork/AUDIT-mimic-2026-12-26.md and
docs/fork/HARDENING-PLAN-mimic-fork.md. This is a hardened fork of
khimaros/mimic v0.9.0 (GPL-3.0). Goal: a fresh install cannot be driven by a
token alone, and cannot be exposed on a LAN.

## Changes required

1. **Approval on by default.** `AppState.requireApproval` defaults to true.
   Update any UI copy, docs (README/DESIGN/REQUIREMENTS/SKILL.md/ROADMAP)
   and e2e expectations that say approval is off by default.
2. **Auth cannot be disabled.** Remove the require-auth toggle from the UI
   and make `AppState.requireAuth` always return true (ignore/remove the
   pref). Every command on every surface requires a valid token, except
   pairing redemption and the minimal health check below.
3. **Bind allowlist.** The HTTP/MCP server may bind only:
   - `127.0.0.1`, or
   - an IPv4 address in Tailscale CGNAT range `100.64.0.0/10`
     (100.64.x.x – 100.127.x.x).
   Enforce in code (not only UI): validate in `AppState.bindAddress` /
   `setBindAddress` with fallback to loopback, and in `HostService` before
   binding. Remove LAN addresses and `0.0.0.0` from the bind spinner in
   `MainActivity`; keep the non-loopback warning for Tailscale binds and
   make its wording accurate (plain HTTP inside the tailnet).
4. **Header-only token.** `HostService` accepts the token only via the
   `x-mimic-token` header. Remove `?token=` query support everywhere
   (server, CLI if it uses it, docs, tests).
5. **No unauthenticated bootstrap.** Remove the unauthenticated routes
   `/`, `/cli/mimic`, `/mimic`, `/SKILL.md`, `/skill`. `/healthz` may stay
   unauthenticated but returns only `{"ok":true}` (no server name/version).
   Note: the CLI bootstrap flow in README/SKILL.md must be updated to match
   (copy cli/mimic from the repo instead).
6. **Intents STATUS requires auth.** Keep the intents surface
   component-disabled by default (full removal is a later slice), but
   `STATUS` over intents must require a valid token like every other
   command. Pairing redemption stays unauthenticated by design.

## Constraints

- No installs, no network calls, no new dependencies. The Pi has no Java or
  Android SDK: do not try to build. Verification is static only.
- Do not change applicationId, version, signing, or the MCP tool catalog.
- Keep the diff minimal and idiomatic to the existing code style
  (lowercase comments, zero deps).
- Update docs/tests in the same commit wherever behaviour changed.

## Verification (static, report evidence)

- grep shows: no `?token=` handling, no unauthenticated cli/skill routes,
  no `0.0.0.0` bind option, requireApproval default true, requireAuth
  cannot return false.
- Read through every changed Kotlin file for compile plausibility
  (imports, unused references, layout ids removed from UI code).
- `git diff --stat` and a per-file summary in your final report.
- Commit on the branch with a clear message; leave the tree clean.
- State explicitly what remains unverified (compile, device behaviour)
  because no Android toolchain exists on this host.
