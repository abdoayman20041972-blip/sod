# Agent Client Protocol (ACP) Support

AndCode is adding support for the [Agent Client Protocol (ACP)](https://agentclientprotocol.com/) so any ACP-compliant coding agent CLI can be driven through a single JSON-RPC 2.0 over stdio harness instead of building a bespoke protocol adapter per agent.

## Protocol Layer (`core/acp`)

- **`AcpModels.kt`**: Typed JSON-RPC 2.0 and ACP payloads (`initialize`, `session/new`, `session/prompt`, `session/cancel`, `session/update`, `session/request_permission`).
- **`AcpProtocolCodec.kt`**: Newline-delimited JSON-RPC 2.0 encoder/decoder and `session/update` parser handling `agent_message_chunk`, `agent_thought_chunk`, `tool_call`, `tool_call_update`, `current_mode_update`, and forward-compatible `Unknown` events.
- **`AcpStdioClient.kt`**: Bidirectional JSON-RPC 2.0 over stdio transport with serialized writes, request-ID correlation (`CompletableDeferred`), `session/update` dispatch, `session/request_permission` callbacks, automatic `-32601` fallback for unsupported server requests, and clean EOF failure propagation.
- **`AcpEventTranslator.kt`**: Translates ACP `session/update` notifications and permission requests directly into AndCode's native `OpenCodeEvent` stream (`MessageUpdated`, `MessagePartUpdated`, `PermissionAsked`, `SessionIdle`).
- **`AcpAgentConfig.kt`**: Serializable configuration model for registering arbitrary ACP-compliant CLIs (`fx`, `grok-build`, `kimi`, `gemini`, `goose`, etc.) inside PRoot.

## Lifecycle

1. Launch the ACP agent binary inside the on-device PRoot sandbox with piped `stdin` / `stdout`.
2. Send `initialize` (protocol version `1`, client capabilities, and `and-code` client info).
3. Create a workspace-scoped session with `session/new` (`cwd` + configured MCP servers).
4. Stream user turns via `session/prompt` and consume `session/update` notifications into the chat timeline.
5. Surface `session/request_permission` server requests through AndCode's existing tool-approval UI and respond with the selected option or cancellation.
6. Support mid-turn interruption via `session/cancel`.

## Next Integration Steps

- Add an `AcpRuntimeTarget : RuntimeTarget` backed by `AcpProtocolCodec` and a PRoot stdio process supervisor (mirroring `CodexTarget`).
- Expose custom ACP agent configuration in **Settings → Agents** so users can register any ACP-compatible binary installed in the local Linux environment.

## Phase 13: official ACP room members

The group room gains three official members beside the existing direct
doors — `acp:claude-code`, `acp:codex`, and `acp:muse-code` — without
replacing or silently rerouting the direct `claude-code` / `codex` members.
Muse Code is Meta's coding agent; it is **not** the owner's personal Muse,
has none of personal Muse's memory or chats, and is distinct from the
manual `manual:muse` experimental member, which is unchanged.

None of the three CLIs speaks ACP natively today. Each member runs a
separate ACP adapter process inside PRoot (`claude-agent-acp` from
`@agentclientprotocol/claude-agent-acp`, `codex-acp` from
`@agentclientprotocol/codex-acp` — both maintained by the Agent Client
Protocol project — and `muse-code-acp` from the community
`@bex-co/muse-code-acp`, which is not a Meta product). The adapter is
pinned to the vendor's own unmodified CLI (`CLAUDE_CODE_EXECUTABLE`,
`CODEX_PATH`, `MUSE_CODE_EXECUTABLE`) and runs under the member account's
isolated HOME (`/root/agents/<base-tool>/<account>`, shared with the base
tool's direct door), signed in with the owner's ordinary account. API-key
variables are stripped; an API key is never the foundation.

Sōd does not download or install adapters implicitly (no `npx -y`
download-and-execute). The adapter binary (expected in `/usr/local/bin`)
and the official CLI must already be present inside PRoot; otherwise the
turn fails explicitly naming what is missing, and no other tool, door, or
account is substituted.

Room rules apply unchanged: one process per turn with verified death
before the turn returns (so the next turn may switch accounts), a session
binding per member and account resumed with `session/resume`
(`session/load` is never used — its replay would contaminate the reply),
the secret-redacted context packet, strict in-room approval cards
(approve once only; `allow_always` is never selected; read-only and
timeout reject), turn timeout with `session/cancel`, and the account
default model (no catalog is offered for ACP members, and a specific
model pick is refused rather than silently ignored). Before an ACP turn
the base tool's direct process is stopped and verified dead so one
account HOME never has two tool processes in it at once.

Not yet verified on a real device/account: adapter installation inside
the Alpine PRoot rootfs (Node 22+ for the npm adapters), each adapter's
sign-in flow under an isolated HOME, `session/resume` behaviour per
adapter version, and permission-request shapes per tool. Unit tests cover
the protocol turn against a fake transport; device verification is still
outstanding for all three tools.
