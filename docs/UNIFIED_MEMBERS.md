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
  DeepSeek/Kimi; the in-page bridge now prefers the reply stream
  intercepted inside the page, with DOM reading as fallback. The hook
  reads only the page's own reply stream — never cookies or storage.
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

