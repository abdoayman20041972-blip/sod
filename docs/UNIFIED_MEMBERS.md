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
  getting ready / not set up yet / needs you / signed out / paused /
  not responding, in
  owner language with no link-method vocabulary. READY requires a
  recent real round-trip test message, never a sign-in or ping alone.
  The inbox has a live producer: gateway failures carry a classified
  `FailureClass` (401/403/session/sign-in, captcha/challenge/device
  approval, 429/rate limit, network/timeout/5xx, blocked/banned, else
  unknown; classified only where the provider status is known), the
  engine reports each recorded failure — timeouts as network — with
  the redacted message and the member's remaining queued turns, and
  the coordinator persists it at failure time. Owner-cancelled and
  empty-reply outcomes record no item. Derived items (signed out,
  unreadable saved sign-in) and the vault banner take their owner
  sentences from `sod_strings.xml` in every locale, Arabic included;
  no hardcoded English owner sentences remain in the vault/UI layer.
- **Live vault wiring** (`RoomCoordinator`): a member's real reply
  stamps verification only under that member's own vault identity
  (`vaultIdentityForMember(toolId, providerId)` — provider and kind
  must match the stored entry); manual members and pre-vault members
  with no entry get no stamp, only their stale "needs you" item
  clears. The GLM API key is captured per member into the vault
  (`captureCredential`, glm/API_KEY) at create/add/edit and read back
  per member at turn time (`secretFor` bound to the same identity),
  so members sharing a profile no longer overwrite each other's key.
  A key saved before the vault, keyed by profile, remains a read-only
  fallback only while the member has no vault entry, so existing
  members keep working without re-entering it; once an entry exists
  the vault is the only source, and a mismatched or corrupt entry
  fails the turn loudly instead of resurrecting the shared key. A
  refused capture (degraded/corrupt vault) refuses the setup before
  any row changes (`CREDENTIAL_SAVE_FAILED`), never a silent success
  over a dropped key; a freshly captured or rotated key is unverified
  until a real reply stamps it. Enrollment is not GLM-only: at
  create/add/edit every member with a vault identity (web, bridge,
  external, official) enrolls a profile reference under its own
  identity — the session itself stays in the WebView profile, guest
  home, or tool home — so health moves not-set-up-yet -> getting
  ready -> ready on the first verified reply instead of showing
  "getting ready" forever for a member nobody enrolled. A member with
  no entry (pre-vault, manual, enrollment refused) shows the neutral
  not-set-up-yet state, never preparing forever. The legacy profile
  GLM key and the WebView profile are wiped when the last member
  using the profile is deleted or changes account, so a future member
  reusing the profile inherits neither. An orphan prune that fails
  (startup or after a deletion) is never swallowed: it persists an
  owner signal and banners in the room until a successful prune
  clears it.
- **Web members**: free ChatGPT added beside free Claude/GLM/Qwen/
  DeepSeek/Kimi; the in-page bridge is DOM-only (PR28 review removed the
  fetch/stream hook): it types the packet with a unique per-turn marker
  appended (visible in the service conversation), confirms the send
  only from evidence tied to that marker or a new block/generation —
  a cleared composer alone never confirms — and reads only the
  assistant block anchored after the marker's user block (or beyond the
  baseline on the original page). Navigating to an older, longer
  conversation mid-wait imports nothing: the marker is absent there,
  so the turn fails loudly after the grace period. Never the network,
  cookies, or storage, and a missing baseline fails loudly instead of
  importing an older reply.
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
- **Rootfs isolation limit (17) — NOT closed; owner decision + device
  trial required:** the launcher masks `/root` and `/home` with empty
  binds, binds back only the member's own home (and the verified binary
  when it lives under `/root`), and gives the member a private `/tmp`;
  no workspace or device-storage binds. Explicit limit: this is
  organizational isolation, not a security boundary against a compromised
  member. Everything runs under one Android UID with PRoot fake root;
  `/proc` stays bound so `/proc/*/environ` of sibling processes remains
  readable, and shared rootfs system locations stay writable. The
  binary-hash gate is what keeps a planted binary from being trusted.
  Whether this organizational isolation is acceptable for dedicated
  accounts is the owner's decision to make with eyes open, and whether
  PRoot on the owner's device honors the nested binds (mask, then home
  bound back over it) still needs a device trial. Until both happen,
  blocker 17 stays open and nothing here claims it closed.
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
- **Home-key equality (19):** one stable identity keys every external
  home: the dedicated account's **profile id**. Installer
  (`MusedInstallPlan.forProfile`), login importer, launcher, Telethon
  home (`InstinctTelethonScript.guestHome`), saved external setup, and
  deletion all derive from the profile id through `MusedPaths` — never
  the member id, which names a room row, not the account holding the
  session. (Launch once keyed by profile while deletion keyed by member,
  so deleting a member left the real session home alive.) Deletion also
  wipes the legacy member-keyed mused/Telethon homes if they exist. An
  id that cannot name a home refuses everywhere instead of being
  rewritten onto another account's home.
- **Lifecycle (20):** deletion is wired end to end.
  `ExternalMemberCleanup.clean` (called by `RoomCoordinator` through the
  application-wired `memberHomeWiper` on member deletion, room deletion,
  and account/tool change) wipes the mused and Telethon guest homes
  (profile-keyed plus legacy member-keyed), removes the saved external
  setup including Telegram API credentials
  (`ExternalMemberConfigStore.remove`, committed), and releases the
  `InstinctTokenRegistry` claims under the member identity, plus the
  profile identity only when the profile-user count says no sibling
  remains (profile-keyed claims belong to the shared setup). Member
  lifecycle writes (create/add/update/delete member, delete room) are
  serialized under one lock, so the profile-user count and the wipe
  it gates cannot race a member being created on the same profile.
  A profile another member still uses keeps its homes and setup. If any
  part fails — home wipe, setup removal, or vault removal — the result
  is an explicit failure (`MemberSetupResult.FAILED` /
  `RoomDeleteResult.FAILED`) with the member/room row kept for retry,
  never a false SUCCESS over a session that may still be live. The
  primary rootfs delete (`RootfsMusedGuestFileSystem.deleteRecursively`)
  never follows symlinks and never canonicalizes the target: a home
  that is itself a symlink is unlinked only (its sibling target
  survives), a symlinked intermediate component refuses outright, and
  links inside the tree are deleted as links. A null rootfs may skip
  the home wipe only when the runtime was never installed; corrupt
  metadata / a missing rootfs fails explicitly (`HomeWipeRootfsState`,
  fail-closed by default in `ExternalMemberCleanup`, computed from
  disk in `AndCodeApplication`) instead of false-succeeding. Member
  homes/config dirs are owner-only (700), the Telethon session file 600
  under `umask 077`. Duplicate Secretary bot tokens/business connections
  between members are refused via `InstinctTokenRegistry`. Reply
  collection requires exact chat + connection + peer-bot sender. Partial
  multi-chunk sends disclose delivered/total chunk counts. Telethon is
  pinned by version and SHA-256 (`pinnedRequirements()` +
  `installCommand()`, pip `--require-hashes`); the script refuses other
  versions and never emits raw exception text.

## Emulator verification

`RoomWebBridgeInstrumentedTest` (the WebView JS bridge scripts executed
for real against a fake chat DOM) was compiled but not run while PR28
merged, because the emulator job is on demand. This branch exists to run
it on the emulator in CI (the `emulator` label) against main `6485e99`
and record the result on the pull request.
