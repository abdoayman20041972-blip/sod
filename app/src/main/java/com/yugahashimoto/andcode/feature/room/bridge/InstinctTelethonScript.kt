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
 * the member's isolated PRoot home and launches it with [launchCommand].
 * Credentials arrive only through environment variables ([ENV_API_ID],
 * [ENV_API_HASH], [ENV_SESSION_PATH]) injected from the vault — never in the
 * script text, never on the command line, never echoed back. The session
 * file Telethon creates is full account access: it must live in the member's
 * isolated home with the same protection as a credential, on a dedicated
 * account only (ban risk is real for userbots; the owner accepted it for
 * dedicated accounts, never the main one).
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
 *   -> {"id":"5","type":"send","text":"<packet>"}
 *   <- {"id":"5","type":"reply","text":"...","message_count":2}
 *   <- {"id":"5","type":"error","kind":"RATE_LIMITED","message":"...","retry_after_seconds":42}
 *   -> {"type":"shutdown"}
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

    /** Environment variables the launcher must inject from the vault. */
    fun requiredEnv(): List<String> = listOf(ENV_API_ID, ENV_API_HASH, ENV_SESSION_PATH)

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
        require(scriptGuestPath.startsWith("/") && scriptGuestPath.none { it.isWhitespace() || it in ";|&\$`\"'\\<>(){}[]!#*?~" }) {
            "scriptGuestPath must be a plain absolute guest path"
        }
        require(pythonExecutable.isNotBlank() && pythonExecutable.none { it.isWhitespace() || it in ";|&\$`\"'\\<>(){}[]!#*?~" }) {
            "pythonExecutable must be a plain executable name or path"
        }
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


        class Relay:
            def __init__(self, client, tg_errors):
                self.client = client
                self.errors = tg_errors
                self.peer = None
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

            async def resolve_peer(self):
                if self.peer is None:
                    self.peer = await self.client.get_entity(PEER_USERNAME)
                return self.peer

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
                emit({"id": request_id, "type": "ready", "authorized": True})

            async def handle_login_password(self, request_id, command):
                password = str(command.get("password") or "")
                if not password:
                    error(request_id, "UNKNOWN", "login_password needs the 2FA password.")
                    return
                await self.client.sign_in(password=password)
                self.phone = None
                self.phone_code_hash = None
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
                from telethon import events
                peer = await self.resolve_peer()
                queue = asyncio.Queue()

                async def on_message(event):
                    message = event.message
                    if message.out or not (message.text or "").strip():
                        return
                    await queue.put((message.id, message.text.strip()))

                self.client.add_event_handler(on_message, events.NewMessage(chats=peer))
                self.client.add_event_handler(on_message, events.MessageEdited(chats=peer))
                try:
                    sent_ids = set()
                    for chunk in chunk_text(text):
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
                        elif kind == "send":
                            await self.handle_send(request_id, command)
                        else:
                            error(request_id, "UNKNOWN", "Unknown command type: " + str(kind))
                    except Exception as exc:
                        retry_after = getattr(exc, "seconds", None)
                        error(request_id, self.classify(exc),
                              type(exc).__name__ + ": " + str(exc)[:300],
                              retry_after=retry_after if isinstance(retry_after, int) else None)


        async def main():
            api_id = os.environ.get("__ENV_API_ID__", "").strip()
            api_hash = os.environ.get("__ENV_API_HASH__", "").strip()
            session_path = os.environ.get("__ENV_SESSION_PATH__", "").strip()
            if not api_id.isdigit() or not api_hash or not session_path:
                error(None, "SESSION_EXPIRED",
                      "Missing Telegram API credentials/session path in the environment.")
                return 2
            try:
                from telethon import TelegramClient
                from telethon import errors as tg_errors
            except ImportError:
                error(None, "UNKNOWN",
                      "Telethon is not installed inside PRoot (pip install telethon).")
                return 2
            client = TelegramClient(session_path, int(api_id), api_hash)
            await client.connect()
            relay = Relay(client, tg_errors)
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
