# Slice 5 · Phone MCP over Streamable HTTP

Target revision **2025-06-18**, the version declared at base 66514ec. This is a
stateless JSON endpoint at `/mcp`.

## Signed v0.10.0 closeout · 2026-12-28 to 2026-12-29

- Claude and Codex on the Pi paired separately with the user's phone. Both
  returned live `mimic_status` results.
- An approved `mimic_dump` succeeded. A denied dump returned
  `permission_denied` with `isError: true`.
- `mimic_tap` executed after one-time approval. Both clients have tap enabled
  with approval required every time. The Pi’s existing home-ops queue limits Claude’s
  `phone-mcp` jobs to `mimic_status`, `mimic_dump`, `mimic_find` and `mimic_tap`.
  Codex’s `enabled_tools` allows the same four. Both restrictions apply outside
  the phone. The MCP server exposes additional tools. On-device approvals and
  the blocklist remain the enforcement boundary.
- Only MCP was enabled, bound to Tailscale. Local HTTP and intents were off,
  authentication and approvals were on, and the phone listed two tokens.
- Android reported 0% battery usage for Phone MCP over 7h53m, including
  7h44m in the background. The user explicitly waived the full-day observation
  gate for tap. The kill switch was proven on an earlier debug build. The token
  revocation test remains open and has not been run.

References for this review include the MCP [message rules](https://modelcontextprotocol.io/specification/2025-06-18/basic),
[lifecycle](https://modelcontextprotocol.io/specification/2025-06-18/basic/lifecycle),
[transport](https://modelcontextprotocol.io/specification/2025-06-18/basic/transports)
and [tool errors](https://modelcontextprotocol.io/specification/2025-06-18/server/tools).

## Findings and decisions

| Area | Disposition | Wire behavior and rationale |
|---|---|---|
| Version echo | Fixed | Require nonempty protocolVersion, object capabilities and clientInfo with string name and version. Return 2025-06-18 for that proposal or any other version. Clients unable to use it should disconnect. Only tools are advertised. |
| Version header | Fixed with compatibility exception | Send MCP-Protocol-Version on subsequent requests. Explicit unsupported or empty values get HTTP 400, including on initialize. Omission uses the sole implemented profile so existing headerless calls work. This differs from the suggested 2025-03-26 fallback. |
| Lifecycle | Accepted limitation | Clients initialize, send notifications/initialized, then use tools. No per-token phase or ID history is kept across connections. Concurrent callers cannot change one another's negotiation state. |
| Missing ID | Fixed | Valid notifications including initialized get empty 202. Even an ID-less tools/call is discarded before dispatch. Invalid notification params get empty 400. An initialized message with an ID is an unknown request. |
| IDs and envelopes | Fixed | Echo strings and signed 64-bit integer literals. Explicit null, boolean, fraction, object, array, out-of-range numeric IDs, wrong jsonrpc or missing method get 400 / -32600 with null ID. Use strings for larger IDs. No server requests are sent, so unsolicited responses are rejected. |
| Parser and batching | Fixed | Single UTF-8 object. Parse failures, duplicate keys, trailing data, excessive nesting (over 64) and nonfinite numbers get 400 / -32700. Arrays including batches and other non-object values get 400 / -32600. No batch member runs. |
| ping and tools/list | Verified in source | Empty ping result and one page of tools. Omit cursor because none is issued. Optional params and _meta must be objects when present. Extension fields are tolerated. |
| Unknown method and tool | Fixed | HTTP 200 with the original ID and JSON-RPC error -32601 for unknown method or -32602 for unknown tool, invalid params or schema mismatch. Required keys, types, enums and additionalProperties are checked before dispatch. Integer arguments use integer literals. Invalid calls are logged without raw arguments. |
| Execution | Fixed | Valid calls use runGuarded. Denial, blocked access, unmet approval and command failures produce result.isError true with text. Success returns text or image with isError false. Unexpected runtime exceptions in tool execution return -32603. Revocation and interruption still abort delivery. |
| Media types | Fixed with compatibility exception | Send Content-Type application/json (parameters allowed) and Accept application/json, text/event-stream. Unsupported or absent content type gets 415. Excluding JSON gets 406. Missing Accept, JSON alone or matching wildcards work for existing JSON clients. No SSE output. |
| GET and DELETE | Fixed | Authenticated requests get 405 and Allow POST. No stream or session exists to resume or terminate. No Mcp-Session-Id is issued. An unsolicited session header is ignored and grants nothing. |
| Origin and authentication | Fixed origin check, retained private auth | All Origin values get 403 after authentication. Native clients omit Origin. Only x-mimic-token authenticates. Authorization alone gets 401, and alongside the token it is ignored. No OAuth discovery or Bearer support. |

Bounded HTTP framing, duplicate singleton header rejection and overload handling
can fail before authentication. Once framed, normal requests pass token and rate
checks, concurrency admission and the MCP surface permit before MCP diagnostics.
Transport errors use HTTP status, independently of JSON-RPC method errors.
Clients must send Content-Length for bodies. The listener does not decode chunked requests.

## Codex on the Pi · read-only starter example

The [Codex configuration reference](https://developers.openai.com/codex/config-reference/)
documents env_http_headers. This disabled example belongs in the Pi user's
`~/.codex/config.toml`. Replace the reserved hostname with the verified phone
tailnet name. Plain HTTP relies on the VPN. Restrict connectivity to the Pi.

```toml
[mcp_servers.phone_read]
enabled = false
url = "http://phone.example.invalid:8473/mcp"
env_http_headers = { "x-mimic-token" = "PHONE_MCP_CODEX_TOKEN" }
enabled_tools = ["mimic_status", "mimic_dump"]
```

**For a new client.** On the phone, keep approvals
on, open a pairing window and pair a new client labelled Codex Pi through the
trusted Pi pairing flow. Restrict its phone grants to the intended read-only
scope. Supply its secret privately to the Codex process through the named
environment variable. Keep secrets out of TOML, command arguments, logs and
chat. Enable the entry only when ready. The client tool list is a convenience,
not an authorization boundary.

**Do not reuse Claude's token.** Reuse shares grants, remembered approvals,
audit identity, limits, expiration and revocation. A compromised client could
exercise the other's rights. Even a read-only dump can expose private content.

## Rosco via Pi and remaining proof

Proposed route: Rosco submits an authenticated, allowlisted read job to the Pi
queue. A Pi worker validates the target and arguments, calls Phone MCP with a
separate Rosco credential, and returns only the needed fields. Keep the phone
secret on the Pi. If the worker uses REST instead, the independent HTTP surface
must be explicitly enabled and restricted. Leave it off for MCP-only use.
The Pi queue exists. The proposed Rosco bridge is not deployed.

Host checks run with `python3 tests/check_access.py` and
`python3 tests/check_release_workflow.py`. They inspect source. Device contracts
in `tests/test_e2e.py` require an isolated test device and can change device
state. The full device e2e suite was not run during closeout.
