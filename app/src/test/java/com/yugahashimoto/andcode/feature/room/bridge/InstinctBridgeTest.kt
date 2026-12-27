package com.yugahashimoto.andcode.feature.room.bridge

import com.yugahashimoto.andcode.feature.room.ExternalBoundary
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Instinct bridges: reply collection, failure classification, 24-hour window,
 * Secretary HTTP exchange against MockWebServer, Telethon script generation.
 * No live account is involved; live behaviour is documented as unverified in
 * the bridge sources.
 */
class InstinctBridgeTest {
    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun config() = InstinctSecretaryConfig(FAKE_TOKEN, "conn-1", PEER_CHAT_ID)

    private fun bridge(
        initialLastInboundAtMs: Long? = null,
        onLastInboundChanged: (Long) -> Unit = {},
        quietWindowMs: Long = 250,
        pollTimeoutSec: Int = 0,
        overallTimeoutMs: Long = 10_000,
        confirmedPeer: InstinctPeerIdentity? = CONFIRMED_PEER,
        memberId: String? = null,
        tokenRegistry: InstinctTokenRegistry = InstinctTokenRegistry(),
        config: InstinctSecretaryConfig = config(),
    ) = InstinctSecretaryBridge(
        config = config,
        baseUrl = server.url("/").toString(),
        quietWindowMs = quietWindowMs,
        pollTimeoutSec = pollTimeoutSec,
        overallTimeoutMs = overallTimeoutMs,
        sendSpacingMs = 0,
        initialLastInboundAtMs = initialLastInboundAtMs,
        onLastInboundChanged = onLastInboundChanged,
        memberId = memberId,
        tokenRegistry = tokenRegistry,
        confirmedPeer = confirmedPeer,
    )

    /** getChat response for the genuine Instinct bot peer. */
    private fun enqueuePeerChat(
        chatId: Long = PEER_CHAT_ID,
        username: String = "instinct_telegram_bot",
        type: String = "private",
    ) {
        enqueueJson(
            """{"ok":true,"result":{"id":$chatId,"type":"$type","username":"$username","first_name":"Instinct"}}""",
        )
    }

    private fun enqueueJson(
        body: String,
        code: Int = 200,
    ) {
        server.enqueue(
            MockResponse()
                .setResponseCode(code)
                .setHeader("Content-Type", "application/json")
                .setBody(body),
        )
    }

    private fun businessMessageUpdate(
        updateId: Long,
        messageId: Long,
        text: String,
        edited: Boolean = false,
    ): String {
        val key = if (edited) "edited_business_message" else "business_message"
        val dateSec = System.currentTimeMillis() / 1_000
        return """{"update_id":$updateId,"$key":{"message_id":$messageId,"date":$dateSec,""" +
            """"business_connection_id":"conn-1","chat":{"id":$PEER_CHAT_ID,"type":"private"},""" +
            """"from":{"id":$PEER_CHAT_ID,"is_bot":true,"username":"instinct_telegram_bot"},""" +
            """"text":"$text"}}"""
    }

    /** `timeout` values of the getUpdates polls made after the sendMessage, in order. */
    private fun pollTimeoutsAfterSend(): List<Int> {
        val requests =
            List(server.requestCount) {
                val request = server.takeRequest()
                request.path.orEmpty() to request.body.readUtf8()
            }
        val sendIndex = requests.indexOfFirst { it.first.endsWith("/sendMessage") }
        assertTrue("sendMessage was recorded", sendIndex >= 0)
        return requests.drop(sendIndex + 1).mapNotNull { (_, body) ->
            Regex(""""timeout":(\d+)""").find(body)?.groupValues?.get(1)?.toInt()
        }
    }

    // ---- Collector -------------------------------------------------------

    private fun event(
        messageId: Long,
        text: String,
        chatId: Long = PEER_CHAT_ID,
        connectionId: String? = "conn-1",
        fromIsBot: Boolean = true,
        senderBusinessBotId: Long? = null,
        edited: Boolean = false,
        dateEpochSec: Long = 1_700_000_000,
        fromId: Long? = PEER_CHAT_ID,
    ) = BusinessMessageEvent(
        messageId = messageId,
        chatId = chatId,
        businessConnectionId = connectionId,
        fromId = fromId,
        fromIsBot = fromIsBot,
        senderBusinessBotId = senderBusinessBotId,
        text = text,
        edited = edited,
        dateEpochSec = dateEpochSec,
    )

    @Test
    fun `collector gathers multiple messages in order and dedupes`() {
        val collector = InstinctReplyCollector(PEER_CHAT_ID, "conn-1", sentMessageIds = setOf(100))
        assertTrue(collector.accept(event(102, "second")))
        assertTrue(collector.accept(event(101, "first")))
        assertTrue(collector.accept(event(101, "first"))) // redelivery replaces, not duplicates
        assertEquals(2, collector.messageCount)
        assertEquals("first\n\nsecond", collector.text())
    }

    @Test
    fun `collector applies edits to collected messages only`() {
        val collector = InstinctReplyCollector(PEER_CHAT_ID, "conn-1", sentMessageIds = setOf(100))
        assertTrue(collector.accept(event(101, "draft")))
        assertTrue(collector.accept(event(101, "final", edited = true)))
        assertEquals("final", collector.text())
        // Edit of a pre-send message is backlog, never this turn's reply.
        assertFalse(collector.accept(event(90, "old edit", edited = true)))
        assertEquals("final", collector.text())
    }

    @Test
    fun `collector ignores own, owner, other-chat and other-connection messages`() {
        val collector = InstinctReplyCollector(PEER_CHAT_ID, "conn-1", sentMessageIds = setOf(100))
        assertFalse(collector.accept(event(100, "our packet echo")))
        assertFalse(collector.accept(event(101, "secretary-sent", senderBusinessBotId = 555)))
        assertFalse(collector.accept(event(102, "hand-typed by owner", fromIsBot = false)))
        assertFalse(collector.accept(event(103, "other chat", chatId = 999)))
        assertFalse(collector.accept(event(104, "other account", connectionId = "conn-2")))
        // Sender/connection identity is exact: wrong sender id, missing
        // sender, and missing connection id are all ignored.
        assertFalse(collector.accept(event(106, "other bot", fromId = 888)))
        assertFalse(collector.accept(event(107, "no sender", fromId = null)))
        assertFalse(collector.accept(event(108, "no connection", connectionId = null)))
        assertTrue(collector.isEmpty())
        assertNull(collector.lastInboundAtMs)
        // A blank message from the peer itself is not reply text, but it is
        // still peer activity, so it refreshes the 24-hour window anchor.
        assertFalse(collector.accept(event(105, "   ")))
        assertTrue(collector.isEmpty())
        assertEquals(1_700_000_000_000L, collector.lastInboundAtMs)
    }

    @Test
    fun `collector tracks last inbound for the 24h window`() {
        val collector = InstinctReplyCollector(PEER_CHAT_ID, "conn-1")
        collector.noteInbound(event(50, "old", dateEpochSec = 1_700_000_000))
        collector.noteInbound(event(51, "newer", dateEpochSec = 1_700_100_000))
        collector.noteInbound(event(52, "other chat", chatId = 999, dateEpochSec = 1_700_200_000))
        assertEquals(1_700_100_000_000L, collector.lastInboundAtMs)
    }

    // ---- Classification --------------------------------------------------

    @Test
    fun `classifier maps Bot API errors to bridge failures`() {
        val cases =
            listOf(
                Triple(429, "Too Many Requests: retry after 42", InstinctBridgeFailure.RATE_LIMITED),
                Triple(400, "Bad Request: flood wait", InstinctBridgeFailure.RATE_LIMITED),
                Triple(401, "Unauthorized", InstinctBridgeFailure.SESSION_EXPIRED),
                Triple(404, "Not Found: invalid token", InstinctBridgeFailure.SESSION_EXPIRED),
                Triple(400, "Bad Request: business connection not found", InstinctBridgeFailure.SESSION_EXPIRED),
                Triple(400, "Bad Request: BUSINESS_PEER_USAGE_MISSING", InstinctBridgeFailure.SESSION_EXPIRED),
                Triple(403, "Forbidden: bot was blocked by the user", InstinctBridgeFailure.BLOCKED),
                Triple(400, "Bad Request: chat not found", InstinctBridgeFailure.BLOCKED),
                Triple(400, "Bad Request: captcha required", InstinctBridgeFailure.HUMAN_CHALLENGE),
                Triple(502, "Bad Gateway", InstinctBridgeFailure.NETWORK),
                Triple(400, "Bad Request: message text is empty", InstinctBridgeFailure.UNKNOWN),
            )
        for ((code, description, expected) in cases) {
            assertEquals(
                description,
                expected,
                InstinctBridgeClassifier.classify(code, code, description),
            )
        }
    }

    @Test
    fun `manual wake detection matches window errors only`() {
        assertTrue(InstinctBridgeClassifier.needsManualWake("Bad Request: BUSINESS_PEER_USAGE_MISSING"))
        assertTrue(InstinctBridgeClassifier.needsManualWake("reply window expired"))
        assertFalse(InstinctBridgeClassifier.needsManualWake("Too Many Requests"))
        assertFalse(InstinctBridgeClassifier.needsManualWake(null))
    }

    @Test
    fun `challenge text detection is short-reply only`() {
        assertTrue(InstinctBridgeClassifier.isChallengeText("Please complete the captcha to continue."))
        assertFalse(InstinctBridgeClassifier.isChallengeText("Here is the analysis you asked for."))
        assertFalse(InstinctBridgeClassifier.isChallengeText("captcha ".repeat(100)))
    }

    // ---- Config / chunking ----------------------------------------------

    @Test
    fun `config validation and token redaction`() {
        assertNull(config().setupError())
        assertTrue(InstinctSecretaryConfig("nope", "conn-1", PEER_CHAT_ID).setupError() != null)
        assertTrue(InstinctSecretaryConfig(FAKE_TOKEN, " ", PEER_CHAT_ID).setupError() != null)
        assertTrue(InstinctSecretaryConfig(FAKE_TOKEN, "conn-1", 0).setupError() != null)
        assertFalse(config().toString().contains(FAKE_TOKEN))
    }

    @Test
    fun `packet chunking respects cap and paragraph order`() {
        val packet = "a".repeat(2_000) + "\n\n" + "b".repeat(2_000) + "\n\n" + "c".repeat(9_000)
        val chunks = InstinctSecretaryBridge.chunkPacket(packet, maxChars = 3_800)
        assertTrue(chunks.all { it.length <= 3_800 })
        assertEquals(packet.replace("\n\n", ""), chunks.joinToString("").replace("\n\n", ""))
        assertEquals(listOf("short"), InstinctSecretaryBridge.chunkPacket("short"))
    }

    // ---- 24-hour window --------------------------------------------------

    @Test
    fun `needsManualWake only when anchor is known and stale`() {
        val now = System.currentTimeMillis()
        assertFalse(bridge(initialLastInboundAtMs = null).needsManualWake(now))
        assertFalse(bridge(initialLastInboundAtMs = now - 23 * 3_600_000L).needsManualWake(now))
        assertTrue(bridge(initialLastInboundAtMs = now - 25 * 3_600_000L).needsManualWake(now))
    }

    @Test
    fun `lapsed window fails with manual wake and sends nothing`() =
        runBlocking {
            enqueuePeerChat()
            enqueueJson("""{"ok":true,"result":[]}""") // backlog drain finds no fresh peer message
            val stale = System.currentTimeMillis() - 25 * 3_600_000L
            val result = bridge(initialLastInboundAtMs = stale).exchange("hello instinct")
            val failure = result as InstinctBridgeResult.Failure
            assertEquals(InstinctBridgeFailure.SESSION_EXPIRED, failure.kind)
            assertTrue(failure.needsManualWake)
            assertEquals(2, server.requestCount) // getChat + drain only, no sendMessage
            assertTrue(server.takeRequest().path.orEmpty().endsWith("/getChat"))
            assertTrue(server.takeRequest().path.orEmpty().endsWith("/getUpdates"))
        }

    // ---- Secretary HTTP exchange ----------------------------------------

    @Test
    fun `exchange sends as the account and collects the multi-message reply`() =
        runBlocking {
            // One getChat (the peer gate), then drain, send ack, reply:
            // the queue must stay aligned with the request sequence or
            // each step silently consumes the next step's response.
            enqueuePeerChat()
            enqueueJson("""{"ok":true,"result":[]}""") // drain
            enqueueJson("""{"ok":true,"result":{"message_id":100,"date":1700000000,"chat":{"id":$PEER_CHAT_ID}}}""")
            enqueueJson(
                """{"ok":true,"result":[${businessMessageUpdate(1, 101, "part one")},""" +
                    """${businessMessageUpdate(2, 102, "part two")}]}""",
            )
            repeat(4) { enqueueJson("""{"ok":true,"result":[]}""") } // quiet polls

            var persistedInbound: Long? = null
            val result = bridge(onLastInboundChanged = { persistedInbound = it }).exchange("do the thing")
            val reply = result as InstinctBridgeResult.Reply
            assertEquals("part one\n\npart two", reply.text)
            assertEquals(2, reply.messageCount)
            assertTrue(persistedInbound != null)

            val getChat = server.takeRequest()
            assertTrue(getChat.path.orEmpty().endsWith("/getChat"))
            val drain = server.takeRequest()
            assertTrue(drain.path.orEmpty().endsWith("/getUpdates"))
            assertTrue(drain.body.readUtf8().contains("business_message"))
            val send = server.takeRequest()
            assertTrue(send.path.orEmpty().contains("/bot$FAKE_TOKEN/sendMessage"))
            val sendBody = send.body.readUtf8()
            assertTrue(sendBody.contains(""""business_connection_id":"conn-1""""))
            assertTrue(sendBody.contains(""""chat_id":$PEER_CHAT_ID"""))
            assertTrue(sendBody.contains("do the thing"))
            val poll = server.takeRequest()
            assertTrue(poll.path.orEmpty().endsWith("/getUpdates"))
        }

    @Test
    fun `poll timeout is bounded by the remaining quiet window once replying`() =
        runBlocking {
            enqueuePeerChat()
            enqueueJson("""{"ok":true,"result":[]}""") // drain
            enqueueJson("""{"ok":true,"result":{"message_id":100,"date":1700000000,"chat":{"id":$PEER_CHAT_ID}}}""")
            enqueueJson("""{"ok":true,"result":[${businessMessageUpdate(1, 101, "the answer")}]}""")
            repeat(16) { enqueueJson("""{"ok":true,"result":[]}""") } // quiet polls

            // A 25 s long poll must not hold a finished reply: once text exists,
            // polls are bounded by the 900 ms quiet remainder (timeout 0), and
            // even the first poll is bounded by the 10 s deadline, never 25.
            val result = bridge(quietWindowMs = 900, pollTimeoutSec = 25).exchange("do the thing")
            val reply = result as InstinctBridgeResult.Reply
            assertEquals("the answer", reply.text)
            val timeouts = pollTimeoutsAfterSend()
            assertTrue("polls recorded: $timeouts", timeouts.size >= 2)
            assertTrue("first poll bounded by deadline: $timeouts", timeouts.first() in 1..10)
            assertTrue("quiet polls bounded by quiet window: $timeouts", timeouts.drop(1).all { it == 0 })
        }

    @Test
    fun `poll timeout is bounded by the remaining deadline and expiry is honest`() =
        runBlocking {
            enqueuePeerChat()
            enqueueJson("""{"ok":true,"result":[]}""") // drain
            enqueueJson("""{"ok":true,"result":{"message_id":100,"date":1700000000,"chat":{"id":$PEER_CHAT_ID}}}""")
            repeat(64) { enqueueJson("""{"ok":true,"result":[]}""") } // no reply ever

            val startedAt = System.currentTimeMillis()
            val result = bridge(pollTimeoutSec = 25, overallTimeoutMs = 1_500).exchange("anyone there")
            val elapsedMs = System.currentTimeMillis() - startedAt
            val failure = result as InstinctBridgeResult.Failure
            assertEquals(InstinctBridgeFailure.UNKNOWN, failure.kind)
            assertTrue("deadline respected, elapsed=${elapsedMs}ms", elapsedMs in 1_000..4_000)
            val timeouts = pollTimeoutsAfterSend()
            assertTrue("polls recorded: $timeouts", timeouts.isNotEmpty())
            assertTrue("every poll bounded by deadline: $timeouts", timeouts.all { it <= 1 })
        }

    @Test
    fun `response body read failure is a network failure, not unknown`() =
        runBlocking {
            // Headers arrive, then the connection drops mid-body: the IOException
            // must surface as NETWORK, not be swallowed into an empty envelope.
            server.enqueue(
                MockResponse()
                    .setHeader("Content-Type", "application/json")
                    .setBody("x".repeat(128 * 1_024))
                    .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY),
            )
            val result = bridge().exchange("hello")
            val failure = result as InstinctBridgeResult.Failure
            assertEquals(InstinctBridgeFailure.NETWORK, failure.kind)
        }

    @Test
    fun `rate limited send reports retry-after`() =
        runBlocking {
            enqueuePeerChat()
            enqueueJson("""{"ok":true,"result":[]}""")
            enqueueJson(
                """{"ok":false,"error_code":429,"description":"Too Many Requests: retry after 42",""" +
                    """"parameters":{"retry_after":42}}""",
                code = 429,
            )
            val result = bridge().exchange("hello")
            val failure = result as InstinctBridgeResult.Failure
            assertEquals(InstinctBridgeFailure.RATE_LIMITED, failure.kind)
            assertEquals(42L, failure.retryAfterSeconds)
            assertFalse(failure.message.contains(FAKE_TOKEN))
        }

    @Test
    fun `disabled business connection in backlog fails before sending`() =
        runBlocking {
            enqueuePeerChat()
            enqueueJson(
                """{"ok":true,"result":[{"update_id":7,"business_connection":""" +
                    """{"id":"conn-1","is_enabled":false,"user":{"id":4242,"is_bot":false}}}]}""",
            )
            val result = bridge().exchange("hello")
            val failure = result as InstinctBridgeResult.Failure
            assertEquals(InstinctBridgeFailure.SESSION_EXPIRED, failure.kind)
            assertEquals(2, server.requestCount) // getChat + drain, no send
            assertTrue(failure.message.contains("Nothing was sent"))
        }

    @Test
    fun `verifySetup reports bot and connection state`() =
        runBlocking {
            enqueueJson("""{"ok":true,"result":{"id":555,"is_bot":true,"username":"sod_secretary_bot"}}""")
            enqueueJson(
                """{"ok":true,"result":{"id":"conn-1","is_enabled":true,""" +
                    """"user":{"id":4242,"is_bot":false},"rights":{"can_reply":true}}}""",
            )
            enqueuePeerChat()
            val result = bridge().verifySetup()
            val reply = result as InstinctBridgeResult.Reply
            assertTrue(reply.text.contains("@sod_secretary_bot"))
            assertTrue(reply.text.contains("can_reply=true"))
            assertTrue(reply.text.contains("@instinct_telegram_bot"))
        }

    // ---- Telethon script generation -------------------------------------

    @Test
    fun `generated script carries config, protocol and env contract`() {
        val script = InstinctTelethonScript.generate()
        assertTrue(script.contains("""PEER_USERNAME = "instinct_telegram_bot""""))
        assertTrue(script.contains("QUIET_SECONDS = 1.200"))
        assertTrue(script.contains("FLOOD_CAP_SECONDS = 90"))
        assertTrue(script.contains("MAX_PROMPT_CHARS = 3800"))
        assertTrue(script.contains(InstinctTelethonScript.ENV_API_ID))
        assertTrue(script.contains(InstinctTelethonScript.ENV_API_HASH))
        assertTrue(script.contains(InstinctTelethonScript.ENV_SESSION_PATH))
        assertTrue(script.contains("login_start"))
        assertTrue(script.contains("needs_password"))
        assertTrue(script.contains("FloodWaitError"))
        // Fast replies queued before the last chunk is sent must be kept:
        // no message-id floor, only our own sent ids are skipped.
        assertFalse(script.contains("floor"))
        assertTrue(script.contains("if message_id in sent_ids:"))
        // Shutdown must not hang on a stdin-blocked reader thread.
        assertTrue(script.contains("daemon=True"))
        assertFalse(script.contains("run_in_executor"))
        // Non-object JSON commands are rejected, not crashed on .get.
        assertTrue(script.contains("isinstance(command, dict)"))
        assertFalse(script.contains("__PEER_USERNAME__"))
        assertFalse(script.contains("__QUIET_SECONDS__"))
        assertEquals(
            listOf("SOD_TELEGRAM_API_ID", "SOD_TELEGRAM_API_HASH", "SOD_TELEGRAM_SESSION_PATH"),
            InstinctTelethonScript.requiredEnv(),
        )
    }

    @Test
    fun `generated script reflects custom config`() {
        val script =
            InstinctTelethonScript.generate(
                InstinctTelethonConfig(
                    peerUsername = "@other_bot",
                    quietWindowMs = 900,
                    floodWaitCapSec = 30,
                    maxPromptChars = 2_000,
                ),
            )
        assertTrue(script.contains("""PEER_USERNAME = "other_bot""""))
        assertTrue(script.contains("QUIET_SECONDS = 0.900"))
        assertTrue(script.contains("FLOOD_CAP_SECONDS = 30"))
        assertTrue(script.contains("MAX_PROMPT_CHARS = 2000"))
    }

    @Test
    fun `telethon send command redacts outbound and inbound reply is sanitized`() {
        val secret = "ghp_" + "A".repeat(36)
        val command = InstinctTelethonScript.sendCommand("7", "review this, token $secret please")
        assertTrue(command.contains(""""id":"7""""))
        assertTrue(command.contains(""""type":"send""""))
        assertTrue(command.contains("review this"))
        assertFalse("secret must not reach the script", command.contains(secret))

        val inbound = InstinctTelethonScript.sanitizeInboundReply("  answer, token $secret  ")
        assertTrue(inbound.startsWith("answer"))
        assertFalse("secret must not reach the room", inbound.contains(secret))

        val flooded = InstinctTelethonScript.sanitizeInboundReply("y".repeat(25_000))
        assertTrue(flooded.length <= ExternalBoundary.MAX_REPLY_CHARS + 100)
        assertTrue(flooded.contains("truncated"))
    }

    @Test
    fun `telethon config rejects junk before generation`() {
        assertThrows(IllegalArgumentException::class.java) {
            InstinctTelethonConfig(peerUsername = "bad;rm -rf")
        }
        assertThrows(IllegalArgumentException::class.java) {
            InstinctTelethonConfig(quietWindowMs = 1)
        }
        assertThrows(IllegalArgumentException::class.java) {
            InstinctTelethonScript.launchCommand("relative/path.py")
        }
        assertEquals(
            listOf("python3", "/home/member/instinct_relay.py"),
            InstinctTelethonScript.launchCommand("/home/member/instinct_relay.py"),
        )
    }

    // ---- Peer identity gate, duplicate token, partial send (18, 20) ------

    @Test
    fun `unconfirmed peer identity blocks the first send until owner confirms`() =
        runBlocking {
            enqueuePeerChat()
            val bridge = bridge(confirmedPeer = null)
            val first = bridge.exchange("room packet")
            val failure = first as InstinctBridgeResult.Failure
            assertTrue(failure.needsPeerConfirmation)
            val identity = failure.peerIdentity ?: error("identity surfaced")
            assertEquals(PEER_CHAT_ID, identity.chatId)
            assertEquals("instinct_telegram_bot", identity.username)
            assertTrue(failure.message.contains("@instinct_telegram_bot"))
            assertEquals(1, server.requestCount) // getChat only; nothing sent
            assertTrue(server.takeRequest().path.orEmpty().endsWith("/getChat"))

            // A stale/edited confirmation does not unlock sending.
            assertFalse(bridge.confirmPeerIdentity(identity.copy(chatId = 999)))
            assertTrue(bridge.confirmPeerIdentity(identity))
            assertEquals(identity, bridge.ownerConfirmedPeer)

            enqueueJson("""{"ok":true,"result":[]}""") // drain
            enqueueJson("""{"ok":true,"result":{"message_id":100,"date":1700000000,"chat":{"id":$PEER_CHAT_ID}}}""")
            enqueueJson("""{"ok":true,"result":[${businessMessageUpdate(1, 101, "answer")}]}""")
            repeat(4) { enqueueJson("""{"ok":true,"result":[]}""") }
            val reply = bridge.exchange("room packet") as InstinctBridgeResult.Reply
            assertEquals("answer", reply.text)
        }

    @Test
    fun `peer resolving to a stranger is refused before sending`() =
        runBlocking {
            enqueuePeerChat(username = "some_random_person")
            val result = bridge(confirmedPeer = null).exchange("room packet")
            val failure = result as InstinctBridgeResult.Failure
            assertEquals(InstinctBridgeFailure.BLOCKED, failure.kind)
            assertFalse(failure.needsPeerConfirmation)
            assertTrue(failure.message.contains("some_random_person"))
            assertEquals(1, server.requestCount)
        }

    @Test
    fun `peer resolving to a group chat is refused before sending`() =
        runBlocking {
            enqueuePeerChat(type = "supergroup")
            val result = bridge().exchange("room packet")
            val failure = result as InstinctBridgeResult.Failure
            assertEquals(InstinctBridgeFailure.BLOCKED, failure.kind)
            assertEquals(1, server.requestCount)
        }

    @Test
    fun `confirmed identity that no longer matches getChat needs reconfirmation`() =
        runBlocking {
            // Username changed since confirmation (still a bot, wrong name).
            enqueuePeerChat(username = "instinct_official_bot")
            val result = bridge().exchange("room packet")
            val failure = result as InstinctBridgeResult.Failure
            assertEquals(InstinctBridgeFailure.BLOCKED, failure.kind)
            assertEquals(1, server.requestCount)
        }

    @Test
    fun `duplicate bot token between members is refused with explicit warning`() =
        runBlocking {
            val registry = InstinctTokenRegistry()
            assertNull(registry.claim("member-a", FAKE_TOKEN, "conn-1"))
            // Same member re-claiming is idempotent; another member is refused.
            assertNull(registry.claim("member-a", FAKE_TOKEN, "conn-1"))
            val warning = registry.claim("member-b", FAKE_TOKEN, "conn-2")
            assertTrue(warning!!.contains("already used by another Instinct member"))
            assertFalse(warning.contains(FAKE_TOKEN))
            // Same connection under a different token is refused too.
            val otherToken = "987654321:BBEfakefakefakefakefakefake12"
            assertTrue(registry.claim("member-c", otherToken, "conn-1") != null)
            // Release frees the claim for a recreated member.
            registry.release("member-a")
            assertNull(registry.claim("member-b", FAKE_TOKEN, "conn-1"))

            // Bridge-level: the second member fails before any network call.
            val shared = InstinctTokenRegistry()
            shared.claim("member-a", FAKE_TOKEN, "conn-1")
            val result =
                bridge(memberId = "member-b", tokenRegistry = shared).exchange("room packet")
            val failure = result as InstinctBridgeResult.Failure
            assertTrue(failure.message.contains("already used by another Instinct member"))
            assertEquals(0, server.requestCount)
        }

    @Test
    fun `partial multi-chunk send discloses delivered and total chunks`() =
        runBlocking {
            enqueuePeerChat()
            enqueueJson("""{"ok":true,"result":[]}""") // drain
            enqueueJson("""{"ok":true,"result":{"message_id":100,"date":1700000000,"chat":{"id":$PEER_CHAT_ID}}}""")
            enqueueJson(
                """{"ok":false,"error_code":429,"description":"Too Many Requests: retry after 5",""" +
                    """"parameters":{"retry_after":5}}""",
                code = 429,
            )
            val packet = "a".repeat(3_000) + "\n\n" + "b".repeat(3_000)
            val result = bridge().exchange(packet)
            val failure = result as InstinctBridgeResult.Failure
            assertEquals(InstinctBridgeFailure.RATE_LIMITED, failure.kind)
            assertEquals(1, failure.sentChunks)
            assertEquals(2, failure.totalChunks)
            assertTrue(failure.message.contains("Partial send: 1 of 2"))
        }

    @Test
    fun `telethon script pins version, peer gate, umask and sanitized errors`() {
        val script = InstinctTelethonScript.generate()
        assertTrue(script.contains("TELETHON_PINNED_VERSION = \"1.46.0\""))
        assertTrue(script.contains("os.umask(0o077)"))
        assertTrue(script.contains("os.chmod(candidate, 0o600)"))
        assertTrue(script.contains("os.chmod(parent, 0o700)"))
        assertTrue(script.contains("verify_peer"))
        assertTrue(script.contains("confirm_peer"))
        assertTrue(script.contains("peer_identity"))
        assertTrue(script.contains("getattr(entity, \"bot\", None) is True"))
        assertTrue(script.contains("sender_id"))
        assertTrue(script.contains("Partial send: "))
        // Raw exception text never leaves the script.
        assertFalse(script.contains("str(exc)"))
        assertTrue(script.contains("safe_error_message"))
        assertFalse(script.contains("__TELETHON_VERSION__"))

        val requirements = InstinctTelethonScript.pinnedRequirements()
        assertTrue(requirements.contains("telethon==1.46.0 --hash=sha256:"))
        assertTrue(requirements.contains(InstinctTelethonScript.TELETHON_WHEEL_SHA256))
        assertTrue(requirements.contains("pyaes==1.6.1 --hash=sha256:"))
        assertTrue(requirements.contains("rsa==4.9.1 --hash=sha256:"))
        assertTrue(requirements.contains("pyasn1==0.6.5 --hash=sha256:"))
        assertEquals(
            listOf(
                "python3",
                "-m",
                "pip",
                "install",
                "--require-hashes",
                "--no-deps",
                "-r",
                "/root/agents/instinct-telegram/member-a/requirements.txt",
            ),
            InstinctTelethonScript.installCommand(
                "/root/agents/instinct-telegram/member-a/requirements.txt",
            ),
        )
        assertThrows(IllegalArgumentException::class.java) {
            InstinctTelethonScript.installCommand("relative/requirements.txt")
        }
    }

    @Test
    fun `telethon home is profile-keyed and releaseAll frees claims under both identities`() {
        // Same unified home key as mused: the dedicated account's profile id.
        assertEquals(
            "/root/agents/external-instinct/profile-1",
            InstinctTelethonScript.guestHome("Profile-1"),
        )
        assertEquals(
            "/root/agents/external-instinct/profile-1/instinct.session",
            InstinctTelethonScript.sessionGuestPath("profile-1"),
        )
        assertEquals(
            "/root/agents/external-instinct/profile-1/instinct_relay.py",
            InstinctTelethonScript.scriptGuestPath("profile-1"),
        )
        assertEquals(
            "/root/agents/external-instinct/profile-1/requirements.txt",
            InstinctTelethonScript.requirementsGuestPath("profile-1"),
        )
        assertNull(InstinctTelethonScript.guestHome("../escape"))
        assertNull(InstinctTelethonScript.sessionGuestPath("a b"))

        val registry = InstinctTokenRegistry()
        assertNull(registry.claim("member-a", FAKE_TOKEN, "conn-1"))
        val otherToken = "987654321:BBEfakefakefakefakefakefake12"
        assertNull(registry.claim("profile-1", otherToken, "conn-2"))
        // Deletion cleanup releases under member and profile identity alike.
        registry.releaseAll(listOf("member-a", "profile-1"))
        assertNull(registry.claim("member-b", FAKE_TOKEN, "conn-1"))
        assertNull(registry.claim("member-c", otherToken, "conn-2"))
    }

    private companion object {
        const val PEER_CHAT_ID = 777L
        const val FAKE_TOKEN = "123456789:AAEfakefakefakefakefakefake12"
        val CONFIRMED_PEER =
            InstinctPeerIdentity(PEER_CHAT_ID, "instinct_telegram_bot", "Instinct", "private")
    }
}
