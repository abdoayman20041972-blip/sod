# Sōd

> **Sōd** (from the ancient Hebrew *sod*, סוד — "council of counsel" and "secret") is an experimental fork of [AndCode](https://github.com/yuga-hashimoto/and-code) by yuga-hashimoto, used under its MIT license (see [LICENSE](LICENSE); original copyright and attribution are retained).
>
> The goal of this fork is a **group room** where multiple AI coding agents — signed in with their normal subscription accounts, not API keys — deliberate together on Android and hand tasks to each other by @-mention, on top of AndCode's on-device Linux runtime. Security hardening from the fork plan (optional device-services flavor, GitHub token scoping, stricter approvals, secret redaction between agents, scoped storage, per-agent HOME isolation) is being implemented branch by branch.
>
> **Status: experimental.** This fork is under active development and is not affiliated with AndCode or its author. The upstream README follows below for reference; download links and badges there refer to the original project, not to Sōd releases.

## Sōd build flavors: `standard` (default) and `full`

Sōd ships two distribution flavors of its own, on top of the upstream `github`/`fdroid`/`play` flavors (which are kept unchanged for their original purposes):

| | `standard` (default) | `full` (opt-in) |
|---|---|---|
| Accessibility service | **Not declared** | Declared, as upstream |
| Notification Listener service | **Not declared** | Declared, as upstream |
| All-files access (`MANAGE_EXTERNAL_STORAGE`) | **Not declared**; app-scoped/SAF storage only | Declared, as upstream |
| Agent device control (screen/notifications) | Unavailable; the app and its tools say so instead of failing | Available after the user grants it in Android Settings |
| Firebase Analytics/Crashlytics | Not included | Not included |
| applicationId | `io.github.abdoayman20041972blip.sod` | `io.github.abdoayman20041972blip.sod.full` (installs beside `standard`, labelled "Sōd Full") |

Play Protect blocks sideloaded apps that merely *declare* an Accessibility or Notification Listener service, which is why the default build strips both declarations from its manifest rather than shipping them disabled. **The `full` build may be blocked by Play Protect for the same reason** — install it only if you actually need agent device control, and do not disable Play Protect to force it in.

Build either flavor from source (the `andcode.noFirebase` property skips the Firebase Gradle plugins, since neither flavor contains Firebase code):

```bash
./gradlew -Pandcode.noFirebase=true :app:assembleStandardRelease
./gradlew -Pandcode.noFirebase=true :app:assembleFullRelease
```

## Sōd GitHub token scopes

When you connect GitHub, Sōd requests only these OAuth scopes:

| Scope | Why it is kept |
|---|---|
| `read:user` | Identify the connected account. |
| `read:org` | Organization membership visibility for organization repositories. |
| `repo` | Clone, push, pull-request, and issue access for public and private repositories. |
| `workflow` | Create or modify GitHub Actions workflow files under `.github/workflows/`. |

Sōd no longer requests `gist` or `notifications`, because no app feature calls those APIs; creating/managing gists and reading or marking notifications through the token are unavailable. The `workflow` scope is kept by the project owner's decision so agents can create or modify GitHub Actions workflow files from inside the app. That scope is powerful and its risk is explicit: workflow files define code GitHub executes on its own runners, potentially with repository secrets, so anyone holding this token — including an agent following malicious instructions it read — can make GitHub run code. It is retained for agent automation work, not because it is harmless.

By the project owner's decision, the connected token **remains available to agents** for repository work (`GH_TOKEN` / `OPENCODE_GITHUB_TOKEN` and the Git credential helper inside the Linux runtime); there is no per-session approval gate. Reducing the scopes limits the damage if the token is exposed, but it does not remove it: `repo` is still broad write access to the account's public and private repositories, and an agent — or malicious instructions an agent reads — can read the token from its environment. Sōd scrubs common credential shapes from tool cards, Git clone output, GitHub sign-in errors, selected OAuth logs, and crash reports, but that is defense in depth at display/log boundaries, not isolation.

To review or remove access: disconnect GitHub in Sōd Settings to delete the stored token from the app, and revoke the OAuth app's authorization in your GitHub account settings (Settings → Applications → Authorized OAuth Apps) so the issued token itself stops working. Reconnecting after this change requests the reduced scope set above; a token issued earlier keeps its old scopes until it is revoked and replaced.


## Sōd strict approvals

Tool approvals from every agent pass through a central policy (`ApprovalPolicy`) before the
app-wide or per-schedule auto-accept switch may answer them:

- **Dangerous actions always ask a human** and are never auto-approved or remembered with
  "Always allow": broad/recursive deletion, force push, edits to `.github/workflows/`,
  download-and-execute (`curl … | sh`), reading or sending credential/token files, and
  device-level commands (`adb install`, secure-settings changes, reboot). The approval card
  labels them and shows the full command with credential shapes scrubbed.
- **Shell, network, sensitive-path, and device-control requests are approved once at a time**;
  "Always allow" is only offered for routine workspace requests.
- **Safer defaults:** Claude Code defaults to *Ask* (falling back to *Plan*, never to silent
  auto-approval, when its permission bridge is unavailable) and Antigravity defaults to *Plan*.
  Accept-edits and full-access modes remain available as conscious opt-ins in settings.
- **Workspace startup commands** (`.and-code/startup-commands.json`) no longer run silently on
  runtime start. They run only after you approve that exact file content from the approval
  notification; any change asks again, and their environment never contains the GitHub token.

Honest limits: classification is pattern-based on the request text, so a disguised shell command
can evade it — this is a gate on the approval channel, not a sandbox, and one approved shell
command can do anything it contains. Full-access agent modes, once consciously enabled, bypass
per-tool approvals by design. Device control in the `full` flavor is gated by its own opt-in
settings rather than per-action approval cards. Imported MCP server definitions can still carry
server commands that run when that MCP server is enabled.

---

<p align="center">
  <a href="https://github.com/yuga-hashimoto/and-code/actions/workflows/android.yml"><img src="https://github.com/yuga-hashimoto/and-code/actions/workflows/android.yml/badge.svg" alt="CI" /></a>
  <a href="https://github.com/yuga-hashimoto/and-code/releases/latest"><img src="https://img.shields.io/github/v/release/yuga-hashimoto/and-code" alt="Release" /></a>
  <a href="LICENSE"><img src="https://img.shields.io/github/license/yuga-hashimoto/and-code" alt="License: MIT" /></a>
  <a href="https://github.com/yuga-hashimoto/and-code/releases/latest"><img src="https://img.shields.io/github/downloads/yuga-hashimoto/and-code/total" alt="Downloads" /></a>
  <a href="https://github.com/yuga-hashimoto/and-code/discussions"><img src="https://img.shields.io/github/discussions/yuga-hashimoto/and-code" alt="Discussions" /></a>
  <a href="https://snyk.io/test/github/yuga-hashimoto/and-code"><img src="https://snyk.io/test/github/yuga-hashimoto/and-code/badge.svg" alt="Known Vulnerabilities" /></a>
</p>

**Run Claude Code, OpenAI Codex, OpenCode, and Google Antigravity locally on Android through a native GUI — no terminal or PC required.**

AndCode brings official AI coding agents to your phone in a touch-first Kotlin/Jetpack Compose app. Run agents directly on-device via an auto-configured PRoot Linux runtime, or connect remotely to an OpenCode server on your PC/Mac/Linux with mid-conversation handoff.

<p align="center">
  <a href="https://f-droid.org/packages/com.yugahashimoto.andcode/"><img src="https://f-droid.org/badge/get-it-on.png" alt="Get it on F-Droid" height="72" /></a>
  <a href="https://apps.obtainium.imranr.dev/redirect?r=obtainium://app/%7B%22id%22%3A%22com.yugahashimoto.andcode%22%2C%22url%22%3A%22https%3A%2F%2Fgithub.com%2Fyuga-hashimoto%2Fand-code%22%2C%22author%22%3A%22yuga-hashimoto%22%2C%22name%22%3A%22AndCode%22%2C%22additionalSettings%22%3A%22%7B%5C%22apkFilterRegEx%5C%22%3A%5C%22%5Eand-code-v%5B0-9.%5D%2B-release%5C%5C%5C%5C.apk%24%5C%22%7D%22%7D"><img src="docs/badges/badge_obtainium.png" alt="Get it on Obtainium" height="72" /></a>
</p>

<p align="center">
  <a href="https://github.com/yuga-hashimoto/and-code/releases/latest"><strong>Download APK (GitHub Releases)</strong></a>
  &nbsp;·&nbsp;
  <a href="https://yuga-hashimoto.github.io/and-code/"><strong>Website</strong></a>
  &nbsp;·&nbsp;
  <a href="https://github.com/yuga-hashimoto/and-code/discussions"><strong>Discussions</strong></a>
</p>

<p align="center">
  <a href="README.md">English</a> | <a href="README.ja.md">日本語</a> | <a href="README.zh-CN.md">简体中文</a> | <a href="README.es.md">Español</a> | <a href="README.fr.md">Français</a> | <a href="README.pt-BR.md">Português (Brasil)</a> | <a href="README.ru.md">Русский</a> | <a href="README.ar.md">العربية</a> | <a href="README.bn.md">বাংলা</a> | <a href="README.fa.md">فارسی</a> | <a href="README.tr.md">Türkçe</a>
</p>

> Independent, local-first MIT client — bring your own account or API key. Not affiliated with OpenCode, Anthropic, Google, or OpenAI. No AndCode backend relays your prompts or tokens. See [Legal & Third-Party Software](#legal--third-party-software).

<div align="center">

### Screenshots

<table>
  <tr>
    <td align="center"><img src="screenshots/navigation-drawer.jpg" width="180" alt="Navigation drawer with agents, projects, and recent chats"><br><em>Navigation drawer</em></td>
    <td align="center"><img src="screenshots/model-picker.jpg" width="180" alt="Model and runtime picker with searchable favorite models"><br><em>Model &amp; runtime picker</em></td>
    <td align="center"><img src="screenshots/repository-chat.jpg" width="180" alt="Chat with an agent inspecting the AndCode repository"><br><em>Repository chat</em></td>
  </tr>
  <tr>
    <td align="center"><img src="screenshots/image-generation.jpg" width="180" alt="Agent-generated image displayed inside a conversation"><br><em>Image generation</em></td>
    <td align="center"><img src="screenshots/schedules.jpg" width="180" alt="Scheduled prompt with a daily run enabled"><br><em>Schedules</em></td>
    <td align="center"><img src="screenshots/run-result.jpg" width="180" alt="Completed scheduled run with an option to open the chat"><br><em>Run result</em></td>
  </tr>
</table>

</div>

---

## Table of Contents

- [Why AndCode?](#why-andcode)
- [Supported Agents](#supported-agents)
- [Features](#features)
- [Antigravity](#antigravity)
- [Codex](#codex)
- [Remote OpenCode](#remote-opencode)
- [Screens](#screens)
- [Quick Start](#quick-start)
- [Security](#security)
- [On-Device Runtime Details](#on-device-runtime-details)
- [Handoff (Runtime Switching Mid-Conversation)](#handoff-runtime-switching-mid-conversation)
- [Connecting to OpenCode Desktop](#connecting-to-opencode-desktop)
- [Building from Source](#building-from-source)
- [Documentation](#documentation)
- [Testing](#testing)
- [Contributing](#contributing)
- [Legal & Third-Party Software](#legal--third-party-software)
- [License](#license)

## Why AndCode?

| Capability | AndCode | Termux / SSH | Mobile Code Editors (e.g. Acode) |
|------------|:-------:|:------------:|:--------------------------------:|
| Touch-first native agent GUI (approvals, diffs, PR badges) | ✓ | — | — |
| One-tap setup for 4 official CLIs (OpenCode, Claude Code, Codex, Antigravity) | ✓ | Manual | Manual |
| Inline live preview card with auto-reload & agent-driven browser | ✓ | — | — |
| Mid-conversation handoff between phone & PC/Mac/Linux | ✓ | — | — |
| Built-in opt-in Android device control MCP (`and-code-android`) | ✓ | — | — |
| Cron scheduled prompts, voice/wake word & home widget | ✓ | Manual | — |

## Supported Agents

| Agent | On-Device | Remote PC | Status |
|-------|:---------:|:---------:|--------|
| [OpenCode](https://github.com/sst/opencode) | ✓ | ✓ | Stable |
| [Claude Code](https://github.com/anthropics/claude-code) | ✓ | — | Beta |
| [Google Antigravity](https://github.com/google-antigravity/antigravity-cli) | ✓ | — | Beta |
| [OpenAI Codex](https://github.com/openai/codex) | ✓ | — | Beta |

On-device agents run inside a Linux environment via PRoot. OpenCode, Claude Code, and Codex use Alpine Linux; Google Antigravity additionally installs a Debian Bookworm rootfs alongside Alpine, since the official `agy` binary links against glibc.

## Features

- **Native Android GUI** — Touch-first interface for coding agents; no CLI or terminal required for day-to-day use
- **On-device runtime** — Alpine Linux, Git, bash, curl, ripgrep, and coding agents auto-installed on your Android device via PRoot
- **Repository & workspace** — Open git repositories on-device, browse the file tree, and view files with syntax highlighting
- **Device files** — Grant all-files access and the whole phone (`/sdcard`, SD cards, USB drives) becomes browsable in the folder picker and reachable by the agent, opened in place instead of copied into the app
- **Git support** — Browse status and review diffs from the GUI; use the embedded runtime terminal for other Git operations
- **Diff viewer** — Review code changes inline before accepting
- **Embedded terminal** — An interactive shell (real PTY) inside the on-device runtime: streamed output, stdin, Ctrl+C, colours, and it opens in the workspace you came from. Dev servers started in it (Vite, `python -m http.server`, …) show up as chips that open the page in the in-app browser. Full-screen programs such as `vim` are not supported yet
- **Inline live preview** — A loopback dev server or a static site from the workspace can be pinned inside the conversation as a live, interactive card (requested by the agent's `browser_preview` tool or a localhost link). It auto-reloads as files change, can be minimized to a floating button or cancelled, and expands to the full-screen Guest Browser. A public page can be previewed only after the agent-control opt-in
- **Agent-driven browser** — Turn on **Let the agent control the Guest Browser** and the agent can operate the same browser for you: open or preview a page, hand it to you to sign in (`browser_handoff`), and attach a photo from `/sdcard` (`browser_upload`). Password fields are refused, and control is off by default
- **Pull request badges** — Pull requests opened in a chat stay pinned above the composer with their diff size and state (draft, open, conflict, merged, closed); tap to open them on GitHub
- **Tool approvals** — Approve or reject dangerous tool operations
- **Session management** — Create, resume, rename, and delete sessions
- **Scheduled tasks** — Run prompts automatically on a one-time or recurring (cron) schedule, with run history
- **Agent-managed settings** — Ask any agent to change AndCode's settings (theme, fonts, model picks, voice, auto-archive, ...) or to register an MCP server with all agents, via the built-in `and-code-settings` MCP server. Security-sensitive switches stay user-only
- **Android device control MCP (opt-in)** — Enable the built-in `and-code-android` MCP server to let agents automate UI interactions (Accessibility), read notifications, or run wireless ADB dev/QA loops directly on-device (off by default)
  - **Agent display (opt-in, Android 11+)** — With **Run agent apps in the background** on, the apps an agent opens run on an invisible display, so you keep using your own screen; see [docs/AGENT_DISPLAY.md](docs/AGENT_DISPLAY.md)
- **Dynamic models** — Models, providers, and agents fetched live from your connected agent instance
- **Real-time streaming** — SSE-based live responses, tool execution, and approval requests
- **Structured timeline** — Collapsible reasoning, tool calls, and command output
- **Voice + Wake Word** — Push-to-talk with Android speech recognition + wake word detection
- **Text-to-speech** — Read responses aloud
- **Digital assistant** — Register as Android's default assistant (home gesture / corner swipe)
- **Home screen widget** — Fire off a prompt straight from the launcher without opening the app first
- **Secure storage** — Connection credentials encrypted with Android Keystore
- **Localized UI** — Switch between [supported languages](docs/TRANSLATION.md#currently-supported-languages) from Settings

## Antigravity

Google Antigravity (`agy`) runs on-device inside the same PRoot environment. Unlike OpenCode and Claude Code which run in Alpine Linux, Antigravity uses a Debian Bookworm rootfs for glibc compatibility with the official CLI binary.

- **OAuth sign-in** — Authenticate via the browser URL + one-time code flow; credentials are stored only in the Linux rootfs (`~/.gemini`), never in Android preferences
- **Model selection** — Live model catalog fetched from the signed-in `agy` instance (Gemini, Claude, GPT-OSS variants)
- **Permission modes** — Three-tier control: Plan, Accept Edits, and Full Access (`--dangerously-skip-permissions`)
- **MCP servers** — Read/write `~/.gemini/config/mcp_config.json` directly, matching the official CLI's config format
- **Sandbox launcher** — PTY-based process with explicit terminal geometry; `AGY_CLI_DISABLE_AUTO_UPDATE=1` keeps updates app-controlled

## Codex

OpenAI's Codex CLI runs on-device inside the same Alpine/PRoot sandbox as OpenCode and Claude Code, talking to the app over its `app-server` JSON-RPC protocol.

- **Sign-in** — ChatGPT account (browser flow) or an OpenAI API key, through the same sign-in dialog as other providers
- **MCP servers** — Managed with the official `codex mcp` subcommand, so the app never edits `~/.codex/config.toml` by hand
- **Image generation** — Images from the built-in `image_gen` tool are shown inline in the chat
- **Setup** — Installable from the setup guide or Settings → Agents → Codex; no separate rootfs, since Codex's musl-linked binary runs directly in the shared Alpine environment

See [docs/CODEX.md](docs/CODEX.md) for implementation details.

## Remote OpenCode

In addition to on-device agents, AndCode can connect to OpenCode running on your PC/Mac/Linux as an additional feature:

- **Remote connection** — Connect over LAN or Tailscale
- **Runtime switching** — Seamlessly switch between local and remote execution, even mid-conversation (handoff)
- **Discovery** — Find PCs via QR code or mDNS (zero-config LAN discovery)

## Screens

| Screen | Description |
|--------|-------------|
| Chat | Home screen and conversation view — recent sessions, collapsible reasoning/tools, voice input, model switching, approvals, handoff |
| Workspaces | Local runtime setup, PC connections, working folders, file browser, code viewer, embedded terminal |
| Schedules | Create, edit, enable/disable, and review the run history of one-time or recurring (cron) prompts |
| Settings | Agents & providers, GitHub, MCP servers, model visibility, voice/TTS, digital assistant, language |

## Quick Start

### Option A: On-Device (no PC needed)

1. Install the APK from [Releases](https://github.com/yuga-hashimoto/and-code/releases/latest)
2. Open the app → tap **Workspaces** → **This Android device** → **Set up on this device**
3. Wait for the runtime to download and install (~2 min on a good connection)
4. Select your coding agent and start chatting

### Option B: Remote PC

1. Start OpenCode on your PC:

```bash
OPENCODE_SERVER_PASSWORD='your-strong-password' \
  opencode serve --hostname 0.0.0.0 --port 4096 --mdns
```

2. Install the APK on your Android device
3. Open the app → **Workspaces** → **Add connection**
4. Enter your PC's IP (or use **LAN search** / **QR code** for auto-discovery)

```text
Name:     Mac mini
URL:      http://192.168.1.10:4096
Username: opencode
Password: your-strong-password
```

> Tailscale works too: `http://100.x.y.z:4096` or `http://your-mac.tailnet-name.ts.net:4096`

### QR Code Setup

Generate a QR code on your PC:

```bash
npx qrcode "opencode://connect?name=Mac%20mini&url=http%3A%2F%2F192.168.1.10%3A4096&username=opencode&password=your-password&insecure=true"
```

Then scan it from **Workspaces** → **Add via QR** in the app.

## Security

- **Never** expose port 4096 directly to the internet
- Use LAN or Tailscale for connectivity
- Use an HTTPS reverse proxy on public networks
- The app never auto-approves dangerous operations
- Plaintext HTTP on LAN requires explicit per-connection opt-in
- PRoot is a compatibility runtime, not a full security sandbox. Full-access / bypass-permissions modes let the official CLI run commands and edit files without asking; the app warns before you turn one on, but you should still back up important files and only point an agent at repositories, prompts, and MCP servers you trust
- QR codes generated for the `opencode://connect` flow can embed a plaintext connection password — only scan codes from a source you trust, and treat a printed/displayed QR code the same as sharing that password

## On-Device Runtime Details

The setup process (triggered from Workspaces):

1. Verifies the native PRoot runner bundled in the APK
2. Downloads Alpine Linux minirootfs from the official CDN
3. Downloads the agent binary from GitHub Releases
4. Validates SHA-256 checksums for both
5. Extracts to a private app directory
6. Installs Git, bash, curl, ripgrep, and CA certificates inside Alpine
7. Starts the agent server on `127.0.0.1:4097`
8. Switches the app to the local runtime

Pinned versions (updatable via app releases without agent changes; see [`local-runtime-manifest.json`](app/src/main/assets/local-runtime-manifest.json)):

- Alpine Linux 3.24.1
- OpenCode 1.19.6
- Google Antigravity CLI 1.5.27 (Debian Bookworm rootfs)
- Architectures: arm64-v8a, x86_64

## Group Room (Phase 5, in progress)

Sōd's group room puts several agents in one room where they hand work to each
other with `@` mentions. Design rules, set by the project owner:

- **Ordinary accounts, not API keys.** A member is an ordinary account plus its
  official, unmodified tool (Antigravity, OpenCode, Codex, Claude Code) signed
  in inside the on-device Linux environment. The app does not distinguish free
  from subscribed accounts; what matters is what the account actually provides,
  shown with an honest source label (including "unpublished" when a provider
  does not publish a quota number). The app never holds an account token.
- **Roles are assigned by the owner** per member. Multiple accounts per tool
  live in isolated config directories and are chosen manually; there is no
  automatic rotation or fallback when a quota runs out.
- **Deterministic routing, one writer.** The app parses `@` mentions itself
  (Arabic and Latin, `@الكل`/`@all` read-only). Turns run strictly one at a
  time. `delegate @member` / `سلّم لـ @member` hands over ownership until the
  member replies `[FINAL]`; a plain mention asks and returns control.
- **Hard limits:** 3 handoffs and 6 turns per user message, 10-minute turn
  timeout, circuit breaker after 3 consecutive failures, optional daily
  member-turn budget, graceful stop with a recorded summary.
- **Member messages are untrusted.** They never grant approval or change
  permissions, and secrets are redacted before any text crosses between
  members or is stored in the room transcript.

Status: Phase 5a is the pure engine, room data model, and unit tests with
fake agents. Phase 5b added the real gateway over the app's manual runtime
registry, one OpenCode member on the connected ordinary account, a minimal
room screen with an in-room approval card (approve once / reject, never
remembered, timeout means reject), and a foreground service while a member
works. Phase 5c (this branch) generalizes the same gateway to every official
tool in the app and to many members per room, each with an owner-written
mention name and role: OpenCode, Codex (ChatGPT account), Antigravity
(Google account), and Claude Code (only does anything when the account
actually provides it — no subscription is assumed, and a write turn fails
honestly when its permission bridge cannot ask the owner). `@` handoff works
between different tools: a plain mention asks and returns control to the
asker, `delegate @member` / `سلّم لـ @member` hands over ownership until
`[FINAL]`, then control returns to the delegator. The room shows a live task
card, approval cards, a global stop that ends the current turn and the chain,
and an honest usage counter: turns plus tokens/cost/quota exactly as each
tool reports them, or "quota not reported by the tool" — never invented
numbers. OpenCode members pick provider/model from the connected account's
catalog, which includes ordinary-account doors such as GitHub Copilot device
OAuth when connected; Codex/Antigravity/Claude Code members pick from their
own tool's catalog and only ever run that tool's own provider.

Phase 13 adds official ACP members beside the direct doors —
`acp:claude-code`, `acp:codex`, and `acp:muse-code` (Meta's Muse Code
coding agent, not personal Muse or its memory; `manual:muse` is
unchanged) — driven over the Agent Client Protocol through an adapter
process inside PRoot, pinned to the vendor's unmodified CLI and the
account's isolated HOME, with the room's strict approvals, redaction,
per-member/account session, and verified process death before any
account switch. Adapters are never downloaded implicitly: a missing
adapter or CLI fails the turn explicitly. See `docs/ACP.md`; device and
real-account verification of the three adapters is still outstanding.

Manual experimental members cover everything without an official door in the
app, through one generic pattern with a selectable service list: Muse
(backup account only), Instinct over Telegram, ordinary Claude and ChatGPT
chat, GLM (Z.ai chat), Qwen, DeepSeek, Kimi, MiniMax, Doubao, Trae, Manus,
Genspark, Perplexity, and v0. The room prepares a secret-redacted task
packet; the owner explicitly copies/sends it and pastes the reply back. No
cookies, OTPs, tokens, session automation, MTProto, or JS injection, and the
imported reply is untrusted member text that can never grant approval.

Candidate doors, as researched 2026-12-23 (quota figures are only stated
where a provider publishes them; otherwise "unconfirmed"):

| Candidate | Door | In this batch |
|---|---|---|
| OpenCode (incl. Copilot device OAuth, ChatGPT/Claude/Google account doors where the catalog offers them) | Official, ordinary account | Official member, provider/model from catalog |
| Codex | Official CLI, ChatGPT account | Official member |
| Antigravity | Official CLI, Google account | Official member |
| Claude Code | Official CLI, account permitting | Official member, honest failure without bridge/account |
| GLM | Official plan inside OpenCode, but by pasted plan key, not account OAuth | Manual via Z.ai chat; key exception is a pending owner decision, not assumed |
| DeepSeek | No plan/subscription/account CLI; paid API or free chat | Manual, labelled |
| Kimi | Kimi Code CLI is official OAuth but paid-only (Plus); free chat exists | Manual now; official door dormant/documented |
| Qwen | Free Qwen OAuth closed 2026-04-15; Qwen Code is subscription; Qoder CLI has a limited free Alibaba account tier | Manual now; Qoder is a documented official candidate, not built in this batch |
| MiniMax / StepFun | Official CLIs are paid | MiniMax manual via web; StepFun not built |
| CodeBuddy (Tencent) | Account sign-in CLI with a limited free tier | Documented strong official candidate, not built in this batch |
| Copilot CLI, Junie Lite, Kiro Free, Mistral Vibe, Grok Build, Devin CLI, Warp, Amp | Official account CLIs, free/limited tiers | Documented deferred candidates; none is installed in the app yet |
| Muse, Instinct, ordinary Claude/ChatGPT, Doubao/Trae, Manus, Genspark, Perplexity, v0 | No official door in the app | Manual experimental, labelled |
| Token/cookie/proxy/session automation, third-party Claude-subscription plugins, Antigravity sign-in inside third parties, Gemini CLI free tier and Qwen free OAuth (both closed), Roo/Continue | Rejected | Not built |

Limits, honestly: every new CLI binary would need a PRoot/ARM64 smoke test
on the owner's device before it could join as an official member, which is
why the deferred CLIs above are documented rather than half-wired. Some free
tiers train on submitted data by default — check each service's settings
before sending sensitive code through a manual member. Where a tool's own
mode decides without asking (Antigravity accept-edits for write turns,
Codex's own approval policy), no in-room card appears for that action; the
card governs every permission request the tool actually raises, read-only
turns reject all of them, and nothing is ever "always allowed". Phase 8 adds
per-account HOME isolation: every (tool, account) pair gets its own HOME
under `/root/agents/<tool>/<account>`, pre-existing sign-ins are migrated
into the default account home, new account profiles get their own home, and
switching accounts of the same tool is a manual owner pick (recorded in the
audit log, tool process restarted) — never an automatic rotation. API-key
variables are stripped from member environments by default. Honest limit:
isolation is partial, not a security boundary — every process runs under the
app's single Android UID with PRoot's fake root, so a process that knows
another account's path could still read it; credential homes are excluded
from the file browser, sharing, and export, and touching one is an
approval-gated sensitive path.
Device verification of 5b/5c (a full file task approved inside the room,
cross-tool handoff, manual import) is still outstanding.

Phase 5d added interrupted-turn resume (import a completed reply from the
member's session, or one follow-up; never an automatic re-send), a
double-send guard, approval/interruption notifications with room deep links,
and GitHub sign-in. Phase 5e added the member wizard (tool/account profile,
member, explicit model or account default), reusable account-profile
descriptors, and member edit/delete. Phase 5f adds the audit trail and the
conversation redesign: secret redaction now reports count and kinds and
covers JWT, Google (`AIza`/`ya29.`), GitLab, Slack, AWS, Telegram bot, PEM
private-key, and English/Arabic prose credential shapes; the packet header
(member name/role) and question options are scrubbed, and the repository
enforces redaction on every free-text write. An append-only
`room_audit_events` table (database v3) records room/member creation, edits
and deletion, submissions, turn delivery, stops, approval decisions with
their risk class, manual copy/import/cancel, redactions (count/kinds only),
and audit exports — never packet, reply, or message text. The audit sheet
filters by category/member, shows the approval records that used to be
write-only, and exports redacted Markdown/JSON. The conversation is one
timeline of per-member coloured bubbles (initials, name, tool/model, time,
delivery/redaction badges, Markdown) with cards in-flow, members/usage and
audit in top-bar sheets, auto-scroll only when already at the bottom (with a
new-messages button otherwise), `@mention` completion, a pre-send secret
warning, an approval countdown, and a folded manual packet copied with the
clipboard sensitive flag.


Phase 6 (`feat/phase6-secret-redaction`, stacked on the group room) widens
secret redaction from the room to every crossing. A literal known-secret
layer scrubs values the app already holds in encrypted settings (GitHub
token, provider/TTS keys) wherever they appear, read at check time only —
the room still stores no token and no API key, and members still run on
their ordinary accounts, never on API keys or subscriptions as a
foundation. New shapes cover credential headers (`x-api-key` and friends),
more provider tokens, Stripe/SendGrid keys, Discord/Slack webhook URLs, CLI
flags (`--api-key value`), quoted/multi-word assignments, connection
strings for any scheme (`postgres://user:pass@host`), OAuth URL fragments,
labelled seed phrases, PGP private-key blocks, and a conservative
high-entropy pass that leaves git SHAs, UUIDs, and long identifiers alone.
Boundaries now enforced at the crossing itself: official and manual room
packets and every member reply/failure, session handoff between agents
(redacted and framed as untrusted context), the manual-packet and
audit-export clipboard copy, audit export (per-field plus a final
whole-text pass), diagnostics copy/share and the crash-report copy,
notifications (titles, questions, errors, room approvals), agent-invoked
clipboard read/write, share, notification post/reply in device control, and
dynamic log lines (throwables are logged as a redacted class+message, never
verbatim). Explicit limit, also stated in the room UI and inside exports:
redaction is best-effort pattern matching, not a wall — a split,
re-encoded, photographed, or paraphrased secret can still pass, and an
agent that can read a credential from disk can leak it in a shape no
pattern sees. What it stops is the accidental plain-text leak, and it makes
a deliberate one visible in the audit trail. Owner-initiated copies of
their own chat/code and workspace-file shares are not rewritten; review
packets and exports before sharing them.

## Handoff (Runtime Switching Mid-Conversation)

Open the model & runtime picker in a chat and choose another agent — the screen stays on the same conversation, and the next message carries the transcript context to the new agent. The same switch is offered from rate-limit, region-locked, and authentication error cards, so a chat can continue on another provider or device without retyping everything (e.g., start on-device while commuting, continue on your PC at home). The carried transcript is also kept when the new session is reopened from the drawer.

## Connecting to OpenCode Desktop

Add server config to `~/.config/opencode/opencode.json`:

```json
{
  "server": {
    "port": 4096,
    "hostname": "0.0.0.0",
    "mdns": true
  }
}
```

Restart the desktop app, then discover it from the Android app via **LAN search**.

## Building from Source

Requirements: JDK 17, Android SDK, Python 3, network access (first build only)

```bash
./gradlew detekt spotlessCheck :app:lintGithubDebug :app:testGithubDebugUnitTest :app:assembleGithubDebug :app:assembleGithubRelease
```

Output APKs:

```text
app/build/outputs/apk/github/debug/app-github-debug.apk
app/build/outputs/apk/github/release/app-github-release-unsigned.apk
```

Install to device:

```bash
adb install -r app/build/outputs/apk/github/debug/app-github-debug.apk
```

## Documentation

- [On-Device Runtime Design](docs/LOCAL_RUNTIME.md)
- [Antigravity Local Runtime](docs/ANTIGRAVITY.md)
- [Antigravity Agent Parity Design](docs/superpowers/specs/2026-07-27-antigravity-agent-parity-design.md)
- [Codex Local Runtime](docs/CODEX.md)
- [CI Guide](docs/CI.md)
- [Release Guide](docs/RELEASE.md)
- [Translation Guide](docs/TRANSLATION.md)
- [Device Validation Matrix](docs/device-matrix.md)

## Testing

This project is tested with BrowserStack.

Security scanning is provided by [Snyk](https://snyk.io/).

## Contributing

Contributions are welcome — code, bug reports, device compatibility reports, and translations! Join [GitHub Discussions](https://github.com/yuga-hashimoto/and-code/discussions) to share workflows or ask questions, see [CONTRIBUTING.md](CONTRIBUTING.md) for setup and workflow, and check [docs/TRANSLATION.md](docs/TRANSLATION.md) if you'd like to help translate the app.

## Legal & Third-Party Software

- **Not affiliated.** AndCode is an independent project. It is not affiliated with, endorsed by, sponsored by, or officially supported by OpenCode, Anthropic, Google, or OpenAI.
- **Official CLIs run on-device.** OpenCode, Claude Code, Google Antigravity, and OpenAI Codex are the official, unmodified binaries from their respective projects, downloaded from their official distribution channels and executed inside the PRoot Linux environment on your device (or, for OpenCode, on your own PC/Mac/Linux machine). AndCode does not fork, patch, or re-implement their agent logic.
- **You bring your own account or API access.** AndCode does not sell, resell, or otherwise provide Claude, Antigravity, Codex, OpenCode-model, or GitHub access. You authenticate with your own account or provider configuration, subject to that provider's current terms of service.
- **AndCode does not relay prompts or tokens through its own servers.** There is no AndCode backend that prompts, files, or OAuth tokens pass through. Requests go directly from the on-device CLI (or your PC's OpenCode server) to the provider you configured. See [docs/AUTHENTICATION_AND_DATA_FLOW.md](docs/AUTHENTICATION_AND_DATA_FLOW.md).
- **OAuth tokens are not reused across tools.** Claude Code, Antigravity, and Codex each keep their own OAuth credentials inside the Linux/Debian rootfs the way their official CLI normally would; AndCode never copies them into Android app settings, another agent's credential store, or an external service.
- **See also:** [PRIVACY.md](PRIVACY.md), [TERMS.md](TERMS.md), [THIRD_PARTY_SERVICES.md](THIRD_PARTY_SERVICES.md), [TRADEMARKS.md](TRADEMARKS.md), and [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md) (OSS licenses for bundled runtime components and dependencies). All of these are also reachable offline from **Settings → Legal & Privacy** in the app.

Runtime generation reuses generic Termux package resolution/extraction logic redesigned for coding agents, inspired by the MIT-licensed Hermes Agent Android implementation. See [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md) for the full list of bundled third-party components and their licenses.

## License

The **AndCode source code** in this repository is [MIT licensed](LICENSE). That license covers AndCode's own Kotlin/Android code only — it does **not** extend to the third-party CLIs, runtimes, or packages AndCode installs or launches (Claude Code, Google Antigravity, OpenAI Codex, OpenCode, PRoot, Alpine/Debian packages, and others), each of which is distributed under its own upstream license. See [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md) and [TRADEMARKS.md](TRADEMARKS.md).
