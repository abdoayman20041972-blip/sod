# Unified members: vault, background sign-in, one interface

Owner design (2026-12-26): sign in once per dedicated account per
service; tool installation, session creation and renewal, and health
checks happen in the background; every member looks the same in front,
whatever link method runs behind it.

## What is implemented on this branch (foundation; member wiring follows)

- **Account vault** (`feature/room/vault/AccountVault.kt`,
  `data/room/AccountVaultStore.kt`): Keystore-backed encrypted storage
  outside PRoot, one pinned account per member, generation-checked
  writes so a rotated credential is never resurrected by a stale writer,
  single-flight renewal guard, no password stored by default (silent
  re-sign-in with password + TOTP is an explicit per-account opt-in),
  and failure classes that never blur (expired / human challenge / rate
  limited / network / blocked / unknown). No automatic retry after a
  challenge, a 401/403, or a 429. No account rotation, ever.
- **Uniform state + "needs you" inbox** (`RoomNeedsYou.kt`,
  `RoomCoordinator.memberHealth/needsYouItems`): ready / working /
  getting ready / needs you / signed out / paused / not responding, in
  owner language with no link-method vocabulary. READY requires a
  recent real round-trip test message, never a sign-in or ping alone.
- **Web members**: free ChatGPT added beside free Claude/GLM/Qwen/
  DeepSeek/Kimi; the in-page bridge is DOM-only (PR28 review removed the
  fetch/stream hook): it types the packet, confirms the send from page
  evidence, and reads only the new assistant block after a baseline —
  never the network, cookies, or storage, and a missing baseline fails
  loudly instead of importing an older reply.
- **Reverse bridges** (`feature/room/bridge/`, clients built and unit-tested; room wiring is the next step): DeepSeek (HTTP + PoW)
  and Qwen chat-account clients with classified failures, built for a
  token captured from the owner's own in-app sign-in and kept in the
  vault. Instinct via Telegram Secretary/Business bridge (Bot API over
  HTTPS) with a Telethon-in-PRoot fallback script generator. Muse via
  mused with in-app install planning, per-member config dir, and
  session-cookie import over stdin.

## What still needs the owner's dedicated accounts and device

Nothing below is claimed working until tried on a real device with a
dedicated account that can be lost:

- First sign-in for every dedicated account in every service, and any
  later human challenge (interactive captcha, Google device approval,
  passkey, Apple code). These surface in the one "needs you" frame;
  they cannot be hidden or automated away.
- Whether Telegram Secretary mode accepts a bot conversation
  (Instinct's bot) — the spike that decides Secretary vs Telethon.
- mused actually running in PRoot on the device, two members on two
  Muse accounts at once, and its pinned release checksum.
- DeepSeek/Qwen token capture from the in-app sign-in and live replies.
- WebView multi-profile support, OEM process killing, and background
  limits on the owner's phone.
- Google sign-in does not work inside an embedded WebView; email/code
  sign-in or an external browser is required where a service offers it.

Using an ordinary account inside a third-party tool can violate the
provider's terms and can get that account restricted or banned without
warning. Dedicated accounts only, never a main account.


## Instinct/mused hardening (review blockers 16–20)

Implemented in the bridge/launcher layer; the wiring obligations below are
part of the contract and must be honored when the room wiring lands.

- **mused binary trust (16):** the pin now carries the binary's own
  SHA-256 (`MusedReleasePin.BINARY_SHA256`, anchored in the published
  archive digest). Discovery, cookie import, and launch accept only a
  binary whose bytes hash to the pin; a planted or replaced ELF in the
  shared rootfs is refused and never receives the session cookie. Sōd
  writes a version sidecar (`<binary>.sod-pin`) beside its install so a
  pin bump upgrades an old install instead of freezing it, and a
  newer-than-pin binary is refused rather than silently downgraded. The
  sidecar is bookkeeping, never a trust anchor.
- **Rootfs isolation limit (17):** the launcher masks `/root` and `/home`
  with empty binds, binds back only the member's own home (and the
  verified binary when it lives under `/root`), and gives the member a
  private `/tmp`; no workspace or device-storage binds. Explicit limit:
  this is organizational isolation, not a security boundary against a
  compromised member. Everything runs under one Android UID with PRoot
  fake root; `/proc` stays bound so `/proc/*/environ` of sibling
  processes remains readable, and shared rootfs system locations stay
  writable. The binary-hash gate is what keeps a planted binary from
  being trusted. Nested-bind behavior still needs the device trial.
- **Telegram peer identity (18):** Secretary resolves the peer with
  `getChat` before the first send (private chat, id match, expected
  Instinct bot username; Bot API Chat has no `is_bot`, replies
  additionally require `from.is_bot` with `from.id == peerChatId`) and
  Telethon resolves `get_entity` requiring a bot account with the exact
  configured username. In both, the resolved identity is shown to the
  owner and nothing is sent until the owner confirms it
  (`verifyPeerIdentity`/`confirmPeerIdentity`, resp. `verify_peer`/
  `confirm_peer`). Wiring must display the identity, persist the
  confirmed identity (Secretary) and re-verify on every start.
- **Home-key equality (19):** installer, login importer, and launcher all
  derive the mused home through `MusedPaths.guestHome` from the same id;
  wiring must pass the same id as member id and profile id. An id that
  cannot name a home refuses everywhere instead of being rewritten onto
  another member's home.
- **Lifecycle (20):** `GuestHomeWipe.wipeMusedMemberHome(fileSystem,
  memberId)` / `GuestHomeWipe.wipeGuestHome(fileSystem, guestHome)` is
  the ready API for member/room deletion — wiring must call it (for every
  external member home) so session files do not stay live after deletion.
  Member homes/config dirs are owner-only (700), the Telethon session
  file 600 under `umask 077`. Duplicate Secretary bot tokens/business
  connections between members are refused via `InstinctTokenRegistry`
  (wiring passes the member id and calls `release` on deletion). Reply
  collection requires exact chat + connection + peer-bot sender.
  Partial multi-chunk sends disclose delivered/total chunk counts.
  Telethon is pinned by version and SHA-256 (`pinnedRequirements()` +
  `installCommand()`, pip `--require-hashes`); the script refuses other
  versions and never emits raw exception text.
