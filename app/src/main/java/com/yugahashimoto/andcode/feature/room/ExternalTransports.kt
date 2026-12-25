package com.yugahashimoto.andcode.feature.room

import com.yugahashimoto.andcode.core.acp.AcpSessionUpdate
import com.yugahashimoto.andcode.core.acp.AcpStdioClient
import com.yugahashimoto.andcode.core.security.SecretRedaction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.util.concurrent.ConcurrentLinkedQueue

/*
 * Phase 12 transports behind [ExternalTransport].
 *
 * Muse: a real local `mused` process inside PRoot speaking ACP over stdio,
 * launched per turn by [MusedProcessLauncher]. The app does not bundle or
 * invent a mused binary: the launcher discovers an owner-installed one at the
 * configured guest path (or the well-known locations) and fails loudly with
 * guidance when none exists. The process runs under the dedicated account's
 * isolated HOME, with API keys and the GitHub token stripped, and with no
 * room-workspace bind, so it cannot write the room's files behind the
 * single-writer queue. Any action it asks to perform goes through the human
 * approve-once card ([ExternalExchangeRequest.askHuman]); read-only turns
 * reject every such request without a card.
 *
 * Instinct: a Telegram relay on a dedicated user account. This build ships
 * no MTProto library, so the client is a bindable layer ([TelegramMtProtoClient])
 * and the shipped binding is [UnboundTelegramMtProtoClient], which fails
 * explicitly. The owner's session setup (peer, API id/hash) is collected
 * inside the app and stored encrypted; no cookie or OTP is stored in code,
 * logs, or the audit trail, and no reply is ever fabricated.
 */

/** A launched mused process, or why none could be launched. */
sealed interface MusedLaunch {
    data class Started(val process: Process, val guestHome: String) : MusedLaunch

    data class Unavailable(val guidance: String) : MusedLaunch
}

/**
 * Starts `mused` for one turn. Implementations own discovery and the PRoot
 * command line; the transport owns the ACP conversation and always destroys
 * the process when the turn ends, times out, or is cancelled.
 */
fun interface MusedProcessLauncher {
    fun launch(config: ExternalMemberConfig): MusedLaunch
}

/** ACP-over-stdio transport for external:muse. One process per turn. */
class MusedAcpTransport(
    private val launcher: MusedProcessLauncher,
    private val clientVersion: String = "sod-phase12",
) : ExternalTransport {
    override val preset: ExternalPreset = ExternalPreset.MUSE

    override suspend fun exchange(request: ExternalExchangeRequest): ExternalExchangeResult {
        val endpointError = ExternalBoundary.endpointError(preset, request.config.endpoint)
        val launch = if (endpointError == null) launcher.launch(request.config) else null
        return when {
            endpointError != null -> ExternalExchangeResult.Failure(endpointError)
            launch is MusedLaunch.Unavailable -> ExternalExchangeResult.Failure(launch.guidance)
            launch is MusedLaunch.Started -> exchangeWithProcess(request, launch)
            else -> ExternalExchangeResult.Failure(ExternalBoundary.unboundGuidance(preset))
        }
    }

    private suspend fun exchangeWithProcess(
        request: ExternalExchangeRequest,
        launch: MusedLaunch.Started,
    ): ExternalExchangeResult {
        val process = launch.process
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val chunks = ConcurrentLinkedQueue<String>()
        lateinit var client: AcpStdioClient
        client =
            AcpStdioClient(
                output = process.outputStream,
                onSessionUpdate = { update ->
                    if (update is AcpSessionUpdate.AgentMessageChunk) chunks += update.text
                },
                onPermissionRequest = { requestId, params ->
                    scope.launch {
                        // Malformed params or a failed card reject the action;
                        // they never approve it and never crash the turn.
                        val approved =
                            runCatching {
                                !request.readOnly &&
                                    request.askHuman(permissionDescription(params))
                            }.getOrDefault(false)
                        val optionId = if (approved) allowOnceOptionId(params) else null
                        runCatching { client.respondPermission(requestId, optionId) }
                    }
                },
            )
        return try {
            client.startReader(scope, process.inputStream)
            client.initialize(clientVersion)
            val session = client.newSession(cwd = launch.guestHome)
            val packet = SecretRedaction.redact(request.packet)
            client.prompt(session.sessionId, packet)
            val reply = chunks.joinToString("").trim()
            if (reply.isEmpty()) {
                ExternalExchangeResult.Failure(
                    "mused finished the turn without reply text; nothing was imported. " +
                        "Check that the configured mused speaks ACP over stdio on the dedicated account.",
                )
            } else {
                ExternalExchangeResult.Reply(ExternalBoundary.sanitizeReply(reply))
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            ExternalExchangeResult.Failure(
                "mused exchange failed: ${SecretRedaction.redact(error.message ?: error.javaClass.simpleName)}. " +
                    "Nothing was imported; check the mused path and that it speaks ACP over stdio.",
            )
        } finally {
            runCatching { client.close() }
            scope.cancel()
            destroyProcess(process)
        }
    }

    private fun destroyProcess(process: Process) {
        runCatching {
            process.destroy()
            if (!process.waitFor(PROCESS_EXIT_WAIT_MS, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                process.destroyForcibly()
            }
        }
    }

    /** Human-readable, secret-redacted summary of what mused wants to do. */
    private fun permissionDescription(params: JsonObject?): String {
        val toolCall = runCatching { params?.get("toolCall")?.jsonObject }.getOrNull()
        val title = toolCall?.get("title")?.jsonPrimitive?.contentOrNull
        val kind = toolCall?.get("kind")?.jsonPrimitive?.contentOrNull
        val text =
            listOfNotNull(
                "External Muse (mused) asks to perform an action.",
                title?.let { "Action: $it" },
                kind?.let { "Kind: $it" },
            ).joinToString("\n")
        return SecretRedaction.redact(text)
    }

    /** The allow-once option mused offered, never an allow-always one. */
    private fun allowOnceOptionId(params: JsonObject?): String? {
        val options = runCatching { params?.get("options")?.jsonArray }.getOrNull() ?: return null
        val parsed =
            options.mapNotNull { element ->
                val obj = runCatching { element.jsonObject }.getOrNull() ?: return@mapNotNull null
                val id = obj["optionId"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                val kind = obj["kind"]?.jsonPrimitive?.contentOrNull.orEmpty()
                id to kind
            }
        return parsed.firstOrNull { it.second == "allow_once" }?.first
            ?: parsed.firstOrNull { it.second.startsWith("allow") && it.second != "allow_always" }?.first
    }

    private companion object {
        const val PROCESS_EXIT_WAIT_MS = 2_000L
    }
}

/**
 * The bindable MTProto layer for the Telegram relay. A real binding signs in
 * with the dedicated account's session (set up by the owner inside the app),
 * sends [text] to [peer], and returns the relay's actual reply text. It must
 * never log the session, OTP, or API hash, and must throw on any failure
 * rather than invent a reply.
 */
interface TelegramMtProtoClient {
    suspend fun sendAndAwaitReply(
        config: ExternalMemberConfig,
        peer: String,
        text: String,
    ): String
}

/**
 * The shipped binding: this build contains no MTProto library, so the relay
 * cannot run yet. Fails explicitly with setup guidance instead of pretending.
 */
object UnboundTelegramMtProtoClient : TelegramMtProtoClient {
    override suspend fun sendAndAwaitReply(
        config: ExternalMemberConfig,
        peer: String,
        text: String,
    ): String =
        throw IllegalStateException(
            "No MTProto client is bound in this build, so the Telegram relay cannot send. " +
                "Your dedicated-account setup is saved; bind an MTProto client to enable " +
                "external:instinct. Nothing was sent.",
        )
}

/** Telegram-relay transport for external:instinct, over a bindable MTProto client. */
class TelegramRelayTransport(
    private val client: TelegramMtProtoClient = UnboundTelegramMtProtoClient,
) : ExternalTransport {
    override val preset: ExternalPreset = ExternalPreset.INSTINCT

    override suspend fun exchange(request: ExternalExchangeRequest): ExternalExchangeResult {
        val peer = ExternalBoundary.telegramPeer(request.config.endpoint)
        val setupError =
            when {
                peer == null ->
                    ExternalBoundary.endpointError(preset, request.config.endpoint)
                        ?: ExternalBoundary.unboundGuidance(preset)
                request.config.telegramApiId.isBlank() || request.config.telegramApiHash.isBlank() ->
                    "external:instinct needs the dedicated Telegram account's MTProto API id and hash, " +
                        "entered on this member inside the app. Nothing was sent."
                else -> null
            }
        return if (setupError != null || peer == null) {
            ExternalExchangeResult.Failure(setupError ?: ExternalBoundary.unboundGuidance(preset))
        } else {
            exchangeWithPeer(request, peer)
        }
    }

    private suspend fun exchangeWithPeer(
        request: ExternalExchangeRequest,
        peer: String,
    ): ExternalExchangeResult {
        val packet = SecretRedaction.redact(request.packet)
        return try {
            val raw = client.sendAndAwaitReply(request.config, peer, packet)
            val reply = parseTelegramReply(sentPacket = packet, received = raw)
            if (reply.isEmpty()) {
                ExternalExchangeResult.Failure(
                    "The Telegram relay returned no reply text; nothing was imported.",
                )
            } else {
                ExternalExchangeResult.Reply(ExternalBoundary.sanitizeReply(reply))
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            ExternalExchangeResult.Failure(
                "Telegram relay failed: ${SecretRedaction.redact(error.message ?: error.javaClass.simpleName)}",
            )
        }
    }

    companion object {
        /**
         * The relay's reply with any echo of our own packet removed: a relay
         * that quotes the sent packet back must not make the room treat our
         * own words as the external agent's answer.
         */
        fun parseTelegramReply(
            sentPacket: String,
            received: String,
        ): String {
            var text = received.trim()
            val packet = sentPacket.trim()
            if (packet.isNotEmpty() && text.startsWith(packet)) {
                text = text.removePrefix(packet).trim()
            }
            return text
        }
    }
}

/** Well-known guest locations discovery checks for an owner-installed mused. */
val MUSED_DISCOVERY_PATHS =
    listOf(
        "/usr/local/bin/mused",
        "/usr/bin/mused",
        "/root/.local/bin/mused",
    )

/**
 * First existing executable among [candidates] under [rootfs], as a guest
 * path, or null. Pure file checks so discovery is unit-testable; the PRoot
 * launcher in the runtime layer uses the same rule.
 */
fun discoverMusedGuestPath(
    rootfs: File,
    configuredPath: String,
    guestHome: String,
): String? {
    val candidates =
        if (configuredPath.isNotBlank()) {
            listOf(configuredPath.trim())
        } else {
            MUSED_DISCOVERY_PATHS + "$guestHome/.local/bin/mused"
        }
    return candidates.firstOrNull { guestPath ->
        val hostFile = File(rootfs, guestPath.removePrefix("/"))
        hostFile.isFile && hostFile.canExecute()
    }
}
