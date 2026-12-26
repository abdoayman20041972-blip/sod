package com.yugahashimoto.andcode.feature.room.bridge

import com.yugahashimoto.andcode.core.security.SecretRedaction
import com.yugahashimoto.andcode.feature.room.ExternalBoundary
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.Locale

/*
 * Instinct fallback: a Telethon userbot inside PRoot.
 *
 * This is the proven route from the 2026-12-26 linking-methods review:
 * people run Instinct today by signing in to Telegram as a dedicated user
 * account with Telethon, sending the prompt as an ordinary message to the
 * Instinct bot, and collecting its reply. The Secretary bridge
 * ([InstinctSecretaryBridge]) is preferred if its spike passes; this script
 * is the fallback that does not depend on Secretary accepting a bot peer.
 *
 * The Python below is an original reimplementation of the operational ideas
 * (multi-message/edit collection, quiet-window end detection, dedupe, send
 * spacing, flood-wait respect, one serialized thread per account). No code
 * was copied from the reference gateway, which declares no license.
 *
 * Shape: Kotlin generates the script text; the runtime layer writes it into
 * the account's isolated PRoot home ([guestHome], keyed by the dedicated
 * account's profile id — the same home key mused uses) and launches it
 * with [launchCommand]. Deletion wipes that whole home
 * ([GuestHomeWipe.wipeTelethonProfileHome] via [ExternalMemberCleanup]),
 * so the session file cannot outlive the member.
 * Credentials arrive only through environment variables ([ENV_API_ID],
 * [ENV_API_HASH], [ENV_SESSION_PATH]) injected from the vault — never in the
 * script text, never on the command line, never echoed back. The session
 * file Telethon creates is full account access: it must live in the member's
 * isolated home with the same protection as a credential, on a dedicated
 * account only (ban risk is real for userbots; the owner accepted it for
 * dedicated accounts, never the main one). The script sets `umask 077` and
 * chmods the session file 600 / its directory 700 after connect and login.
 * Telethon itself is pinned by version and SHA-256 ([TELETHON_VERSION],
 * [pinnedRequirements], [installCommand]); the script refuses any other
 * version. Exception text never leaves the script raw — only the exception
 * class name and fixed guidance per failure kind — because Telethon
 * exceptions can carry phone numbers and session paths.
 *
 * Protocol: JSON lines. Commands on stdin, events on stdout, diagnostics on
 * stderr. One request at a time — the script serializes sends itself, and
 * the room's single-writer queue serializes turns; a manual chat in the same
 * thread during a request would still pollute the reply, so the dedicated
 * account's Instinct chat must be left alone while Sōd is using it.
 *
 *   -> {"id":"1","type":"ping"}
 *   <- {"id":"1","type":"ready","authorized":true}
 *   -> {"id":"2","type":"login_start","phone":"+20..."}        (only if unauthorized)
 *   <- {"id":"2","type":"login_code_sent"}
 *   -> {"id":"3","type":"login_code","code":"12345"}
 *   <- {"id":"3","type":"needs_password"}                      (only with 2FA)
 *   -> {"id":"4","type":"login_password","password":"..."}
 *   <- {"id":"4","type":"ready","authorized":true}
 *   -> {"id":"5","type":"verify_peer"}
 *   <- {"id":"5","type":"peer_identity","peer_id":777,"username":"instinct_telegram_bot","is_bot":true}
 *   -> {"id":"6","type":"confirm_peer","peer_id":777}
 *   <- {"id":"6","type":"peer_confirmed","peer_id":777}
 *   -> {"id":"7","type":"send","text":"<packet>"}
 *   <- {"id":"7","type":"reply","text":"...","message_count":2}
 *   <- {"id":"7","type":"error","kind":"RATE_LIMITED","message":"...","retry_after_seconds":42}
 *   -> {"type":"shutdown"}
 *
 * Peer identity gate: `send` is refused until `verify_peer` has resolved
 * the configured username to a bot account with exactly that username and
 * the owner has confirmed the displayed identity with `confirm_peer`
 * carrying the same peer id. A mistyped username therefore cannot deliver
 * the room packet to a stranger. Confirmation is per process; wiring
 * re-runs verify + confirm (showing the identity) on every start, or
 * compares against the previously confirmed peer id before confirming.
 *
 * Error kinds reuse [InstinctBridgeFailure] names so the room maps both
 * transports the same way. Login codes/passwords are used once and never
 * stored by the script; the phone number is not persisted either.
 *
 * Boundaries, same as every external member, enforced on the Kotlin side
 * because the script itself must stay credential-free: build every `send`
 * command with [InstinctTelethonScript.sendCommand], which secret-redacts
 * the packet with [SecretRedaction] before the command is generated (never
 * hand-build the JSON), and pass every inbound reply/error text through
 * [InstinctTelethonScript.sanitizeInboundReply]
 * ([ExternalBoundary.sanitizeReply]) before the room sees it.
 *
 * NOT VERIFIED LIVE: no dedicated account was available while writing this.
 * Needs a device trial: Telethon install inside PRoot (pure Python, aarch64
 * fine), first login incl. 2FA path, reply collection against the real
 * Instinct bot, and flood-wait behaviour under room-rate sending.
 */

/** Tunables baked into the generated script; validated so generation cannot emit junk. */
data class InstinctTelethonConfig(
    val peerUsername: String = DEFAULT_PEER_USERNAME,
    val quietWindowMs: Long = InstinctSecretaryBridge.DEFAULT_QUIET_WINDOW_MS,
    val sendSpacingMs: Long = InstinctSecretaryBridge.DEFAULT_SEND_SPACING_MS,
    val floodWaitCapSec: Long = DEFAULT_FLOOD_WAIT_CAP_SEC,
    val replyTimeoutSec: Long = DEFAULT_REPLY_TIMEOUT_SEC,
    val maxPromptChars: Int = InstinctSecretaryBridge.MAX_PROMPT_CHARS,
) {
    init {
        require(PEER_REGEX.matches(peerUsername.removePrefix("@"))) {
            "peerUsername must be a Telegram username"
        }
        require(quietWindowMs in 100..30_000) { "quietWindowMs out of range" }
        require(sendSpacingMs in 0..60_000) { "sendSpacingMs out of range" }
        require(floodWaitCapSec in 1..3_600) { "floodWaitCapSec out of range" }
        require(replyTimeoutSec in 10..3_600) { "replyTimeoutSec out of range" }
        require(maxPromptChars in 100..4_096) { "maxPromptChars out of range" }
    }

    /** Peer username without the leading `@`, as baked into the script. */
    val peer: String get() = peerUsername.removePrefix("@")

    companion object {
        const val DEFAULT_PEER_USERNAME = "instinct_telegram_bot"

        /** Flood waits up to this long are slept through; longer ones fail as RATE_LIMITED. */
        const val DEFAULT_FLOOD_WAIT_CAP_SEC = 90L
        const val DEFAULT_REPLY_TIMEOUT_SEC = 180L
        private val PEER_REGEX = Regex("[A-Za-z0-9_]{5,64}")
    }
}

/** Generates the PRoot Telethon relay script and its launch contract. */
object InstinctTelethonScript {
    const val PROTOCOL_VERSION = 1
    const val ENV_API_ID = "SOD_TELEGRAM_API_ID"
    const val ENV_API_HASH = "SOD_TELEGRAM_API_HASH"
    const val ENV_SESSION_PATH = "SOD_TELEGRAM_SESSION_PATH"

    /**
     * Pinned Telethon release. Verified 2026-12-26 against PyPI: 1.46.0 is
     * the latest release; the digests below are the PyPI-published SHA-256
     * of each distribution file. The generated script refuses to run on
     * any other Telethon version, and [pinnedRequirements] +
     * [installCommand] install exactly these files with pip hash checking,
     * so a compromised or drifted PRoot package index cannot silently
     * substitute the library that holds the account session. Bump version
     * and digests together from PyPI, never from a local download alone.
     */
    const val TELETHON_VERSION = "1.46.0"
    const val TELETHON_WHEEL_SHA256 = "c56e55e4a1f95fde556fe13459a542fc758e8ba501c0bf76f2fc5d8409fa81cb"

    /** Environment variables the launcher must inject from the vault. */
    fun requiredEnv(): List<String> = listOf(ENV_API_ID, ENV_API_HASH, ENV_SESSION_PATH)

    /**
     * Guest root of the isolated Telethon homes, mirroring the mused layout
     * (`/root/agents/<tool>/<profile>`); the segment is the dedicated
     * account's profile id, derived through [MusedPaths.homeSegment] so an
     * id that cannot name a home is refused everywhere, never rewritten.
     */
    const val GUEST_HOME_ROOT = "/root/agents/external-instinct"

    /** Relay script file inside [guestHome]. */
    const val SCRIPT_FILE_NAME = "instinct_relay.py"

    /** Telethon session file inside [guestHome]; full account access. */
    const val SESSION_FILE_NAME = "instinct.session"

    /** Pinned-requirements file inside [guestHome]. */
    const val REQUIREMENTS_FILE_NAME = "requirements.txt"

    /** Guest HOME of [profileId]'s Telethon relay, or null if invalid. */
    fun guestHome(profileId: String): String? =
        MusedPaths.homeSegment(profileId)?.let { "$GUEST_HOME_ROOT/$it" }

    /** Guest path of the relay script for [profileId], or null if invalid. */
    fun scriptGuestPath(profileId: String): String? = guestHome(profileId)?.let { "$it/$SCRIPT_FILE_NAME" }

    /** Guest path for [ENV_SESSION_PATH] for [profileId], or null if invalid. */
    fun sessionGuestPath(profileId: String): String? = guestHome(profileId)?.let { "$it/$SESSION_FILE_NAME" }

    /** Guest path of the pinned requirements for [profileId], or null. */
    fun requirementsGuestPath(profileId: String): String? =
        guestHome(profileId)?.let { "$it/$REQUIREMENTS_FILE_NAME" }

    /**
     * pip requirements content pinning Telethon and its runtime
     * dependencies by version and SHA-256 (PyPI digests, verified
     * 2026-12-26). pyaes ships only an sdist, so its install builds from
     * the hash-verified source; the rest are wheels. Write this into the
     * member's home and install with [installCommand].
     */
    fun pinnedRequirements(): String =
        """
        telethon==$TELETHON_VERSION --hash=sha256:$TELETHON_WHEEL_SHA256
        pyaes==1.6.1 --hash=sha256:02c1b1405c38d3c370b085fb952dd8bea3fadcee6411ad99f312cc129c536d8f
        rsa==4.9.1 --hash=sha256:68635866661c6836b8d39430f97a996acbd61bfa49406748ea243539fe239762
        pyasn1==0.6.5 --hash=sha256:4017b0fce125096b8573b39c989fdb1a4b19cf761e683398184550fea0e66587
        """.trimIndent().plus("\n")

    /**
     * Argv to install the pinned Telethon into PRoot from a requirements
     * file written by [pinnedRequirements]. `--require-hashes` makes pip
     * refuse any file whose digest differs; `--no-deps` keeps pip from
     * resolving anything beyond the pinned list.
     */
    fun installCommand(
        requirementsGuestPath: String,
        pythonExecutable: String = "python3",
    ): List<String> {
        requirePlainGuestPath(requirementsGuestPath, "requirementsGuestPath")
        requirePlainExecutable(pythonExecutable)
        return listOf(
            pythonExecutable,
            "-m",
            "pip",
            "install",
            "--require-hashes",
            "--no-deps",
            "-r",
            requirementsGuestPath,
        )
    }

    private fun requirePlainGuestPath(
        path: String,
        name: String,
    ) {
        require(path.startsWith("/") && path.none { it.isWhitespace() || it in ";|&\$`\"'\\<>(){}[]!#*?~" }) {
            "$name must be a plain absolute guest path"
        }
    }

    private fun requirePlainExecutable(pythonExecutable: String) {
        require(
            pythonExecutable.isNotBlank() &&
                pythonExecutable.none { it.isWhitespace() || it in ";|&\$`\"'\\<>(){}[]!#*?~" },
        ) {
            "pythonExecutable must be a plain executable name or path"
        }
    }

    /**
     * The `send` command line for [packet] (JSON, no trailing newline).
     * The packet is secret-redacted with [SecretRedaction] before the
     * command is generated, so a credential in room context can never reach
     * the script, the dedicated account, or Instinct. This is the only way
     * a send command may be built.
     */
    fun sendCommand(
        requestId: String,
        packet: String,
    ): String =
        buildJsonObject {
            put("id", requestId)
            put("type", "send")
            put("text", SecretRedaction.redact(packet))
        }.toString()

    /**
     * An inbound reply (or error) text as the room may store it:
     * secret-redacted and size-bounded via [ExternalBoundary.sanitizeReply].
     * Apply to every text the script emits before importing it.
     */
    fun sanitizeInboundReply(raw: String): String = ExternalBoundary.sanitizeReply(raw)

    /**
     * Argv to run the generated script inside PRoot. [scriptGuestPath] must
     * be a plain absolute guest path (executed directly, never via a shell).
     */
    fun launchCommand(
        scriptGuestPath: String,
        pythonExecutable: String = "python3",
    ): List<String> {
        requirePlainGuestPath(scriptGuestPath, "scriptGuestPath")
        requirePlainExecutable(pythonExecutable)
        return listOf(pythonExecutable, scriptGuestPath)
    }

    /** The complete Python script text for [config]. Deterministic; no secrets inside. */
    fun generate(config: InstinctTelethonConfig = InstinctTelethonConfig()): String =
        SCRIPT_TEMPLATE
            .replace("__PROTOCOL_VERSION__", PROTOCOL_VERSION.toString())
            .replace("__PEER_USERNAME__", config.peer)
            .replace("__QUIET_SECONDS__", seconds(config.quietWindowMs))
            .replace("__SPACING_SECONDS__", seconds(config.sendSpacingMs))
            .replace("__FLOOD_CAP_SECONDS__", config.floodWaitCapSec.toString())
            .replace("__REPLY_TIMEOUT_SECONDS__", config.replyTimeoutSec.toString())
            .replace("__MAX_PROMPT_CHARS__", config.maxPromptChars.toString())
            .replace("__ENV_API_ID__", ENV_API_ID)
            .replace("__ENV_API_HASH__", ENV_API_HASH)
            .replace("__ENV_SESSION_PATH__", ENV_SESSION_PATH)
            .replace("__TELETHON_VERSION__", TELETHON_VERSION)

    private fun seconds(ms: Long): String = String.format(Locale.US, "%.3f", ms / 1_000.0)

    // Original implementation. Placeholders above are the only substitutions;
    // config values are validated (username charset, numeric ranges) so no
    // quoting escape is needed. Keep `$` out of the Python: Kotlin raw
    // strings still interpolate `${...}`.
    private val SCRIPT_TEMPLATE =
        """
        #!/usr/bin/env python3
        # Sōd Instinct relay (Telethon userbot, PRoot). Generated by
        # InstinctTelethonScript, protocol v__PROTOCOL_VERSION__. Original code.
        # JSON lines: commands on stdin, events on stdout, logs on stderr.
        # Credentials come from the environment only and are never printed.
        # The Telethon session file is full account access: dedicated account
        # only, isolated home, treat like a credential.
        import asyncio
        import json
        import os
        import sys
        import threading
        import time

        PEER_USERNAME = "__PEER_USERNAME__"
        TELETHON_PINNED_VERSION = "__TELETHON_VERSION__"
        QUIET_SECONDS = __QUIET_SECONDS__
        SPACING_SECONDS = __SPACING_SECONDS__
        FLOOD_CAP_SECONDS = __FLOOD_CAP_SECONDS__
        REPLY_TIMEOUT_SECONDS = __REPLY_TIMEOUT_SECONDS__
        MAX_PROMPT_CHARS = __MAX_PROMPT_CHARS__
        CHALLENGE_PHRASES = (
            "captcha",
            "verify you are human",
            "verify that you are human",
            "human verification",
            "complete the verification",
            "prove you are human",
            "are you a robot",
        )


        def emit(payload):
            sys.stdout.write(json.dumps(payload, ensure_ascii=False) + "\n")
            sys.stdout.flush()


        def log(message):
            sys.stderr.write("[instinct-relay] " + message + "\n")
            sys.stderr.flush()


        def error(request_id, kind, message, retry_after=None):
            payload = {"id": request_id, "type": "error", "kind": kind, "message": message}
            if retry_after is not None:
                payload["retry_after_seconds"] = retry_after
            emit(payload)


        def chunk_text(text):
            chunks = []
            current = ""
            for paragraph in text.split("\n\n"):
                rest = paragraph
                while len(rest) > MAX_PROMPT_CHARS:
                    if current:
                        chunks.append(current)
                        current = ""
                    chunks.append(rest[:MAX_PROMPT_CHARS])
                    rest = rest[MAX_PROMPT_CHARS:]
                separator = "\n\n" if current else ""
                if len(current) + len(separator) + len(rest) > MAX_PROMPT_CHARS and current:
                    chunks.append(current)
                    current = rest
                else:
                    current = current + separator + rest
            if current or not chunks:
                chunks.append(current)
            return chunks


        def is_challenge(text):
            trimmed = text.strip()
            return 0 < len(trimmed) <= 500 and any(p in trimmed.lower() for p in CHALLENGE_PHRASES)


        def safe_error_message(kind, exc):
            # Never echo the raw exception text: Telethon exceptions can carry phone
            # numbers, session paths, or account detail. Class name plus a
            # fixed guidance per kind is all that leaves the script.
            guidance = {
                "RATE_LIMITED": "Telegram flood-wait; retry after the stated delay.",
                "SESSION_EXPIRED": "Telegram session is no longer valid; log in again on the dedicated account.",
                "BLOCKED": "Telegram refused the conversation (blocked or write-forbidden).",
                "NETWORK": "Telegram connection failed; check the network and retry.",
                "HUMAN_CHALLENGE": "Telegram is asking for human verification on the dedicated account.",
            }.get(kind, "Telegram relay failed.")
            return guidance + " (" + type(exc).__name__ + ")"


        class PeerIdentityError(Exception):
            pass


        class Relay:
            def __init__(self, client, tg_errors, session_path=""):
                self.client = client
                self.errors = tg_errors
                self.session_path = session_path
                self.peer = None
                self.verified_peer = None
                self.confirmed_peer_id = None
                self.phone = None
                self.phone_code_hash = None
                self.last_send_at = 0.0
                self.lock = asyncio.Lock()

            def classify(self, exc):
                name = type(exc).__name__
                if name in ("FloodWaitError", "PeerFloodError", "FloodPremiumWaitError"):
                    return "RATE_LIMITED"
                if name in ("AuthKeyUnregisteredError", "SessionRevokedError",
                            "SessionExpiredError", "UserDeactivatedError",
                            "UserDeactivatedBanError", "PhoneNumberBannedError"):
                    return "SESSION_EXPIRED"
                if name in ("UserIsBlockedError", "UserBlockedError", "ChatWriteForbiddenError"):
                    return "BLOCKED"
                if isinstance(exc, (ConnectionError, TimeoutError, OSError)):
                    return "NETWORK"
                return "UNKNOWN"

            async def authorized(self):
                return await self.client.is_user_authorized()

            def tighten_session_permissions(self):
                # Session file is full account access: owner-only file and
                # directory, whatever umask the launcher inherited.
                if not self.session_path:
                    return
                for candidate in (self.session_path, self.session_path + ".session"):
                    try:
                        if os.path.exists(candidate):
                            os.chmod(candidate, 0o600)
                    except OSError:
                        pass
                parent = os.path.dirname(os.path.abspath(self.session_path))
                try:
                    os.chmod(parent, 0o700)
                except OSError:
                    pass

            async def resolve_peer(self):
                if self.peer is None:
                    entity = await self.client.get_entity(PEER_USERNAME)
                    self.peer = self.check_peer_identity(entity)
                return self.peer

            def check_peer_identity(self, entity):
                username = (getattr(entity, "username", None) or "")
                is_bot = getattr(entity, "bot", None) is True
                peer_id = getattr(entity, "id", None)
                if not is_bot or not isinstance(peer_id, int):
                    raise PeerIdentityError("resolved peer is not a bot account")
                if username.lower() != PEER_USERNAME.lower():
                    raise PeerIdentityError("resolved peer username does not match the configured Instinct bot")
                return entity

            async def handle_verify_peer(self, request_id, command):
                if not await self.authorized():
                    error(request_id, "SESSION_EXPIRED",
                          "Telegram session is not authorized; log in on the dedicated account first.")
                    return
                peer = await self.resolve_peer()
                self.verified_peer = peer
                emit({"id": request_id, "type": "peer_identity", "peer_id": peer.id,
                      "username": peer.username,
                      "first_name": getattr(peer, "first_name", None),
                      "is_bot": True})

            async def handle_confirm_peer(self, request_id, command):
                peer_id = command.get("peer_id")
                if self.verified_peer is None or peer_id != self.verified_peer.id:
                    error(request_id, "UNKNOWN",
                          "confirm_peer needs verify_peer first and the exact peer_id it displayed.")
                    return
                self.confirmed_peer_id = peer_id
                emit({"id": request_id, "type": "peer_confirmed", "peer_id": peer_id})

            async def handle_login_start(self, request_id, command):
                phone = str(command.get("phone") or "").strip()
                if not phone:
                    error(request_id, "UNKNOWN", "login_start needs a phone number.")
                    return
                sent = await self.client.send_code_request(phone)
                self.phone = phone
                self.phone_code_hash = sent.phone_code_hash
                emit({"id": request_id, "type": "login_code_sent"})

            async def handle_login_code(self, request_id, command):
                code = str(command.get("code") or "").strip()
                if not self.phone or not code:
                    error(request_id, "UNKNOWN", "login_code needs login_start first and a code.")
                    return
                try:
                    await self.client.sign_in(self.phone, code, phone_code_hash=self.phone_code_hash)
                except Exception as exc:
                    if type(exc).__name__ == "SessionPasswordNeededError":
                        emit({"id": request_id, "type": "needs_password"})
                        return
                    raise
                self.phone = None
                self.phone_code_hash = None
                self.tighten_session_permissions()
                emit({"id": request_id, "type": "ready", "authorized": True})

            async def handle_login_password(self, request_id, command):
                password = str(command.get("password") or "")
                if not password:
                    error(request_id, "UNKNOWN", "login_password needs the 2FA password.")
                    return
                await self.client.sign_in(password=password)
                self.phone = None
                self.phone_code_hash = None
                self.tighten_session_permissions()
                emit({"id": request_id, "type": "ready", "authorized": True})

            async def send_chunk(self, peer, chunk):
                # Respect flood-wait: sleep through short waits, fail long ones.
                for attempt in range(3):
                    wait = SPACING_SECONDS - (time.monotonic() - self.last_send_at)
                    if self.last_send_at and wait > 0:
                        await asyncio.sleep(wait)
                    try:
                        message = await self.client.send_message(peer, chunk)
                        self.last_send_at = time.monotonic()
                        return message.id
                    except Exception as exc:
                        seconds = getattr(exc, "seconds", None)
                        if type(exc).__name__ in ("FloodWaitError", "FloodPremiumWaitError") and seconds:
                            if seconds > FLOOD_CAP_SECONDS or attempt == 2:
                                raise
                            log("flood-wait " + str(seconds) + "s; sleeping")
                            await asyncio.sleep(seconds + 1)
                            continue
                        raise
                raise RuntimeError("unreachable")

            async def handle_send(self, request_id, command):
                text = str(command.get("text") or "")
                if not text.strip():
                    error(request_id, "UNKNOWN", "send needs non-empty text.")
                    return
                if not await self.authorized():
                    error(request_id, "SESSION_EXPIRED",
                          "Telegram session is not authorized; log in on the dedicated account first.")
                    return
                if self.confirmed_peer_id is None:
                    error(request_id, "UNKNOWN",
                          "Peer identity not confirmed: run verify_peer, show the identity "
                          "to the owner, then confirm_peer before sending. Nothing was sent.")
                    return
                from telethon import events
                peer = await self.resolve_peer()
                if peer.id != self.confirmed_peer_id:
                    error(request_id, "BLOCKED",
                          "Resolved peer no longer matches the confirmed identity. Nothing was sent.")
                    return
                queue = asyncio.Queue()

                async def on_message(event):
                    message = event.message
                    # Sender/connection check: only the confirmed peer bot,
                    # in its own chat, counts as a reply. Anything else
                    # (owner hand-typed, another bot, another chat) is
                    # ignored even if the handler filter let it through.
                    if message.out or not (message.text or "").strip():
                        return
                    if getattr(event, "sender_id", None) != peer.id:
                        return
                    if getattr(event, "chat_id", None) != peer.id:
                        return
                    await queue.put((message.id, message.text.strip()))

                self.client.add_event_handler(on_message, events.NewMessage(chats=peer))
                self.client.add_event_handler(on_message, events.MessageEdited(chats=peer))
                chunks = chunk_text(text)
                sent_ids = set()
                try:
                    for chunk in chunks:
                        sent_ids.add(await self.send_chunk(peer, chunk))
                    texts = {}
                    deadline = time.monotonic() + REPLY_TIMEOUT_SECONDS
                    quiet_deadline = None
                    while True:
                        now = time.monotonic()
                        if texts and quiet_deadline is not None and now >= quiet_deadline:
                            break
                        limit = deadline
                        if texts and quiet_deadline is not None:
                            limit = min(limit, quiet_deadline)
                        remaining = limit - now
                        if remaining <= 0:
                            break
                        try:
                            message_id, body = await asyncio.wait_for(queue.get(), remaining)
                        except asyncio.TimeoutError:
                            break
                        # Accept anything that is not one of our sent chunks.
                        # No id cutoff: a fast reply to an early chunk arrives
                        # (and is queued) before later chunks are sent, so its
                        # id can be below the last sent id and must not be
                        # dropped. The handler only sees events from after it
                        # was registered, so there is no backlog to filter.
                        if message_id in sent_ids:
                            continue
                        texts[message_id] = body
                        quiet_deadline = time.monotonic() + QUIET_SECONDS
                    if not texts:
                        error(request_id, "UNKNOWN",
                              "No reply from Instinct within " + str(REPLY_TIMEOUT_SECONDS) +
                              "s. The packet was sent; check the dedicated account chat before retrying.")
                        return
                    reply = "\n\n".join(texts[key] for key in sorted(texts))
                    if is_challenge(reply):
                        error(request_id, "HUMAN_CHALLENGE",
                              "Instinct is asking for human verification: " + reply +
                              " Complete it manually, then retry.")
                        return
                    emit({"id": request_id, "type": "reply", "text": reply,
                          "message_count": len(texts)})
                except Exception as exc:
                    # Partial-send disclosure: delivered chunks stay
                    # delivered; the owner must know before retrying.
                    kind = self.classify(exc)
                    message = safe_error_message(kind, exc)
                    if sent_ids:
                        message += (" Partial send: " + str(len(sent_ids)) + " of " +
                                    str(len(chunks)) + " packet chunks were already delivered "
                                    "to the Instinct chat; check it before retrying so the "
                                    "prompt is not duplicated.")
                    retry_after = getattr(exc, "seconds", None)
                    error(request_id, kind, message,
                          retry_after=retry_after if isinstance(retry_after, int) else None)
                finally:
                    self.client.remove_event_handler(on_message)

            async def handle(self, command):
                request_id = command.get("id")
                kind = command.get("type")
                async with self.lock:
                    try:
                        if kind == "ping":
                            emit({"id": request_id, "type": "ready",
                                  "authorized": await self.authorized()})
                        elif kind == "login_start":
                            await self.handle_login_start(request_id, command)
                        elif kind == "login_code":
                            await self.handle_login_code(request_id, command)
                        elif kind == "login_password":
                            await self.handle_login_password(request_id, command)
                        elif kind == "verify_peer":
                            await self.handle_verify_peer(request_id, command)
                        elif kind == "confirm_peer":
                            await self.handle_confirm_peer(request_id, command)
                        elif kind == "send":
                            await self.handle_send(request_id, command)
                        else:
                            error(request_id, "UNKNOWN", "Unknown command type: " + str(kind))
                    except PeerIdentityError:
                        error(request_id, "BLOCKED",
                              "The configured username does not resolve to the expected "
                              "Instinct bot account. Check the peer username on this member. "
                              "Nothing was sent.")
                    except Exception as exc:
                        retry_after = getattr(exc, "seconds", None)
                        kind = self.classify(exc)
                        error(request_id, kind, safe_error_message(kind, exc),
                              retry_after=retry_after if isinstance(retry_after, int) else None)


        async def main():
            # Owner-only by default for the session file and anything else
            # the relay creates inside the member home.
            os.umask(0o077)
            api_id = os.environ.get("__ENV_API_ID__", "").strip()
            api_hash = os.environ.get("__ENV_API_HASH__", "").strip()
            session_path = os.environ.get("__ENV_SESSION_PATH__", "").strip()
            if not api_id.isdigit() or not api_hash or not session_path:
                error(None, "SESSION_EXPIRED",
                      "Missing Telegram API credentials/session path in the environment.")
                return 2
            try:
                import telethon
                from telethon import TelegramClient
                from telethon import errors as tg_errors
            except ImportError:
                error(None, "UNKNOWN",
                      "Telethon is not installed inside PRoot; install the pinned "
                      "requirements from Sōd (hash-checked), not an unpinned pip install.")
                return 2
            if getattr(telethon, "__version__", None) != TELETHON_PINNED_VERSION:
                error(None, "UNKNOWN",
                      "Telethon version mismatch: Sōd pins " + TELETHON_PINNED_VERSION +
                      "; reinstall the pinned hash-checked requirements. Nothing was sent.")
                return 2
            client = TelegramClient(session_path, int(api_id), api_hash)
            await client.connect()
            relay = Relay(client, tg_errors, session_path=session_path)
            relay.tighten_session_permissions()
            emit({"id": None, "type": "ready", "authorized": await relay.authorized()})
            loop = asyncio.get_running_loop()
            queue = asyncio.Queue()

            def reader():
                for line in sys.stdin:
                    loop.call_soon_threadsafe(queue.put_nowait, line)
                loop.call_soon_threadsafe(queue.put_nowait, None)

            # Daemon thread, not an executor worker: on shutdown the reader
            # is usually still blocked on stdin, and a non-daemon thread
            # would keep the process alive until stdin closes.
            threading.Thread(target=reader, name="stdin-reader", daemon=True).start()
            try:
                while True:
                    line = await queue.get()
                    if line is None:
                        break
                    line = line.strip()
                    if not line:
                        continue
                    try:
                        command = json.loads(line)
                    except ValueError:
                        error(None, "UNKNOWN", "Command line was not valid JSON.")
                        continue
                    if not isinstance(command, dict):
                        error(None, "UNKNOWN", "Command line was not a JSON object.")
                        continue
                    if command.get("type") == "shutdown":
                        break
                    await relay.handle(command)
            finally:
                await client.disconnect()
            return 0


        if __name__ == "__main__":
            sys.exit(asyncio.run(main()))
        """.trimIndent().plus("\n")
}
