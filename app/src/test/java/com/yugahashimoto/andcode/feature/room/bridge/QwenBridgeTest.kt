package com.yugahashimoto.andcode.feature.room.bridge

import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

class QwenBridgeTest {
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

    private fun bridge() = QwenBridge(MEMBER_ID, testBaseUrl = server.url("/"))

    private val session =
        BridgeSession(
            memberId = MEMBER_ID,
            provider = BridgeProvider.QWEN,
            token = "test-access-token",
            cookies = "ssxmod_itna=ssxmod-value-123; token=test-access-token",
        )

    // --- Phase SSE dialect ----------------------------------------------------

    @Test
    fun `stream accumulator keeps answer phase and drops thinking`() {
        val accumulator = QwenStreamAccumulator()
        assertNull(
            accumulator.onEvent(
                """{"choices":[{"delta":{"phase":"thinking_summary","content":"hmm"}}]}""",
            ),
        )
        assertNull(
            accumulator.onEvent(
                """{"choices":[{"delta":{"phase":"think","content":"more hmm"}}]}""",
            ),
        )
        assertNull(
            accumulator.onEvent(
                """{"choices":[{"delta":{"phase":"answer","content":"Hel"}}]}""",
            ),
        )
        assertNull(accumulator.onEvent("""{"choices":[{"delta":{"content":"lo"}}]}"""))
        assertEquals("Hello", accumulator.replyText)
    }

    @Test
    fun `stream accumulator surfaces upstream error objects`() {
        val accumulator = QwenStreamAccumulator()
        val error =
            accumulator.onEvent(
                """{"error":{"code":"TokenExpired","details":"token expired"}}""",
            )
        assertEquals("TokenExpired", error?.code)
        assertEquals("TokenExpired: token expired", error?.message)
    }

    // --- Full flow over MockWebServer -----------------------------------------

    private fun enqueueChatCreated() {
        server.enqueue(
            MockResponse()
                .setHeader("Content-Type", "application/json")
                .setBody("""{"success":true,"data":{"id":"chat-9"}}"""),
        )
    }

    @Test
    fun `send creates chat and streams the reply`() =
        runBlocking {
            enqueueChatCreated()
            server.enqueue(
                MockResponse()
                    .setHeader("Content-Type", "text/event-stream")
                    .setBody(
                        "data: {\"choices\":[{\"delta\":{\"phase\":\"thinking_summary\"," +
                            "\"content\":\"hmm\"}}]}\n\n" +
                            "data: {\"choices\":[{\"delta\":{\"phase\":\"answer\",\"content\":\"Hel\"}}]}\n\n" +
                            "data: {\"choices\":[{\"delta\":{\"phase\":\"answer\",\"content\":\"lo\"}}]}\n\n" +
                            "data: [DONE]\n\n",
                    ),
            )

            val result = bridge().send(session, "say hello")

            assertEquals(BridgeResult.Reply("Hello"), result)
            val createRequest = server.takeRequest()
            assertEquals("/api/v2/chats/new", createRequest.path)
            assertEquals("Bearer test-access-token", createRequest.getHeader("Authorization"))
            assertEquals("ssxmod_itna=ssxmod-value-123; token=test-access-token", createRequest.getHeader("Cookie"))
            assertEquals("web", createRequest.getHeader("source"))
            val completionRequest = server.takeRequest()
            assertEquals("/api/v2/chat/completions?chat_id=chat-9", completionRequest.path)
            val completionBody = completionRequest.body.readUtf8()
            assertTrue(completionBody.contains("\"version\":\"2.1\""))
            assertTrue(completionBody.contains("\"incremental_output\":true"))
            assertTrue(completionBody.contains("\"content\":\"say hello\""))
        }

    @Test
    fun `blank session fails as session expired without any request`() =
        runBlocking {
            val result =
                bridge().send(
                    BridgeSession(memberId = MEMBER_ID, provider = BridgeProvider.QWEN),
                    "hello",
                )
            assertTrue(result is BridgeResult.Failure)
            assertEquals(
                BridgeFailureKind.SESSION_EXPIRED,
                (result as BridgeResult.Failure).kind,
            )
            assertEquals(0, server.requestCount)
        }

    @Test
    fun `http 401 is classified session expired and secrets are scrubbed`() =
        runBlocking {
            server.enqueue(
                MockResponse()
                    .setResponseCode(401)
                    .setBody("""{"success":false,"data":{"code":"Unauthorized","details":"token test-access-token expired"}}"""),
            )
            val result = bridge().send(session, "hello")
            assertTrue(result is BridgeResult.Failure)
            result as BridgeResult.Failure
            assertEquals(BridgeFailureKind.SESSION_EXPIRED, result.kind)
            assertEquals(401, result.httpStatus)
            assertTrue(!result.message.contains("test-access-token"))
        }

    @Test
    fun `http 429 is classified rate limited`() =
        runBlocking {
            server.enqueue(MockResponse().setResponseCode(429).setBody("too many requests"))
            val result = bridge().send(session, "hello")
            assertTrue(result is BridgeResult.Failure)
            assertEquals(
                BridgeFailureKind.RATE_LIMITED,
                (result as BridgeResult.Failure).kind,
            )
        }

    @Test
    fun `waf html on chat creation without a provider code is unknown`() =
        runBlocking {
            server.enqueue(
                MockResponse()
                    .setHeader("Content-Type", "text/html")
                    .setBody("<html><script>baxiaCommon</script></html>"),
            )
            val result = bridge().send(session, "hello")
            assertTrue(result is BridgeResult.Failure)
            assertEquals(
                BridgeFailureKind.UNKNOWN,
                (result as BridgeResult.Failure).kind,
            )
        }

    @Test
    fun `silent empty 200 stream without a provider code is unknown`() =
        runBlocking {
            enqueueChatCreated()
            server.enqueue(
                MockResponse()
                    .setHeader("Content-Type", "text/event-stream")
                    .setBody(""),
            )
            val result = bridge().send(session, "hello")
            assertTrue(result is BridgeResult.Failure)
            assertEquals(
                BridgeFailureKind.UNKNOWN,
                (result as BridgeResult.Failure).kind,
            )
        }

    @Test
    fun `error envelope without chat id is classified from its code not its detail`() =
        runBlocking {
            server.enqueue(
                MockResponse()
                    .setHeader("Content-Type", "application/json")
                    .setBody(
                        """{"success":false,"data":{"code":"TokenExpired",""" +
                            """"details":"session expired, please log in"}}""",
                    ),
            )
            val result = bridge().send(session, "hello")
            assertTrue(result is BridgeResult.Failure)
            assertEquals(
                BridgeFailureKind.SESSION_EXPIRED,
                (result as BridgeResult.Failure).kind,
            )
        }

    @Test
    fun `connection refusal is classified network`() =
        runBlocking {
            val result =
                QwenBridge(MEMBER_ID, testBaseUrl = "http://127.0.0.1:1/".toHttpUrl())
                    .send(session, "hello")
            assertTrue(result is BridgeResult.Failure)
            assertEquals(
                BridgeFailureKind.NETWORK,
                (result as BridgeResult.Failure).kind,
            )
        }

    @Test
    fun `planted secrets are redacted outbound and sanitized inbound`() =
        runBlocking {
            enqueueChatCreated()
            server.enqueue(
                MockResponse()
                    .setHeader("Content-Type", "text/event-stream")
                    .setBody(
                        "data: {\"choices\":[{\"delta\":{\"phase\":\"answer\"," +
                            "\"content\":\"leaked sk-ant-replysecret1234567890 and ssxmod-value-123 here\"}}]}\n\n" +
                            "data: [DONE]\n\n",
                    ),
            )

            val result =
                bridge().send(
                    session,
                    "use sk-ant-promptsecret1234567890, my token test-access-token " +
                        "and cookie ssxmod-value-123 please",
                )

            assertTrue(result is BridgeResult.Reply)
            val reply = (result as BridgeResult.Reply).text
            assertTrue(!reply.contains("sk-ant-replysecret1234567890"))
            assertTrue(!reply.contains("ssxmod-value-123"))
            assertTrue(reply.contains("<redacted>"))
            server.takeRequest()
            val completionBody = server.takeRequest().body.readUtf8()
            assertTrue(!completionBody.contains("sk-ant-promptsecret1234567890"))
            assertTrue(!completionBody.contains("test-access-token"))
            assertTrue(!completionBody.contains("ssxmod-value-123"))
            assertTrue(completionBody.contains("<redacted>"))
        }

    @Test
    fun `http 502 is classified network and error secrets are scrubbed`() =
        runBlocking {
            server.enqueue(
                MockResponse().setResponseCode(502)
                    .setBody("bad gateway sk-ant-errorsecret1234567890"),
            )
            val result = bridge().send(session, "hello")
            assertTrue(result is BridgeResult.Failure)
            result as BridgeResult.Failure
            assertEquals(BridgeFailureKind.NETWORK, result.kind)
            assertEquals(502, result.httpStatus)
            assertTrue(!result.message.contains("sk-ant-errorsecret1234567890"))
        }

    @Test
    fun `malformed session header is classified instead of thrown`() =
        runBlocking {
            val result =
                bridge().send(
                    BridgeSession(
                        memberId = MEMBER_ID,
                        provider = BridgeProvider.QWEN,
                        token = "bad\ntoken-value",
                    ),
                    "hello",
                )
            assertTrue(result is BridgeResult.Failure)
            result as BridgeResult.Failure
            assertEquals(BridgeFailureKind.UNKNOWN, result.kind)
            assertTrue(!result.message.contains("token-value"))
        }

    // --- Blockers 11-15: pinned origin, scrub, tagged session, ----------
    // --- status+code classification, caps/timeout -------------------------

    @Test
    fun `non provider base urls are refused before any request`() =
        runBlocking {
            val refused =
                listOf(
                    "http://chat.qwen.ai",
                    "https://evil.example",
                    "https://chat.qwen.ai.evil.example",
                    "https://sub.chat.qwen.ai",
                    "https://chat.qwen.ai:8443",
                    "https://user:secret-password@chat.qwen.ai",
                    "https://chat.qwen.ai/some/path",
                    "https://chat.deepseek.com",
                )
            for (baseUrl in refused) {
                val result = QwenBridge(MEMBER_ID, baseUrl = baseUrl).send(session, "hello")
                assertTrue("$baseUrl must be refused", result is BridgeResult.Failure)
                result as BridgeResult.Failure
                assertEquals(BridgeFailureKind.UNKNOWN, result.kind)
                assertTrue(!result.message.contains("secret-password"))
            }
            assertEquals(0, server.requestCount)
        }

    @Test
    fun `redirect to another host is not followed and cookies never leave`() =
        runBlocking {
            val other = MockWebServer()
            other.start()
            try {
                server.enqueue(
                    MockResponse()
                        .setResponseCode(302)
                        .setHeader("Location", "http://localhost:${other.port}/steal"),
                )
                val result = bridge().send(session, "hello")
                assertTrue(result is BridgeResult.Failure)
                result as BridgeResult.Failure
                assertEquals(BridgeFailureKind.UNKNOWN, result.kind)
                assertEquals(302, result.httpStatus)
                assertTrue(result.message.contains("not followed"))
                assertEquals(0, other.requestCount)
            } finally {
                other.shutdown()
            }
        }

    @Test
    fun `session tagged for another member or provider is refused`() =
        runBlocking {
            val wrongMember = session.copy(memberId = "member-2")
            val wrongProvider = session.copy(provider = BridgeProvider.DEEPSEEK)
            val untagged = BridgeSession(token = "test-access-token")
            for (candidate in listOf(wrongMember, wrongProvider, untagged)) {
                val result = bridge().send(candidate, "hello")
                assertTrue(result is BridgeResult.Failure)
                assertEquals(BridgeFailureKind.UNKNOWN, (result as BridgeResult.Failure).kind)
            }
            assertEquals(0, server.requestCount)
        }

    @Test
    fun `single cookie value alone is scrubbed from failure messages`() =
        runBlocking {
            server.enqueue(
                MockResponse()
                    .setResponseCode(401)
                    .setBody("""{"code":"Unauthorized","details":"cookie ssxmod-value-123 rejected"}"""),
            )
            val result = bridge().send(session, "hello")
            assertTrue(result is BridgeResult.Failure)
            result as BridgeResult.Failure
            assertEquals(BridgeFailureKind.SESSION_EXPIRED, result.kind)
            assertTrue(!result.message.contains("ssxmod-value-123"))
        }

    @Test
    fun `scrub covers trimmed token and snippet truncation boundary`() {
        val padded =
            BridgeSession(
                memberId = MEMBER_ID,
                provider = BridgeProvider.QWEN,
                token = "  padded-token-value  ",
                cookies = "a=first-cookie-value; b=second-cookie-value",
            )
        val scrubbed =
            scrubBridgeMessage(
                "token padded-token-value cookie second-cookie-value",
                padded,
            )
        assertTrue(!scrubbed.contains("padded-token-value"))
        assertTrue(!scrubbed.contains("second-cookie-value"))
        // A secret crossing the 300-char snippet cut must not leak its head.
        val body = "x".repeat(290) + "second-cookie-value" + "y".repeat(50)
        val snippet = scrubbedBridgeSnippet(body, padded)
        assertTrue(!snippet.contains("second-cookie"))
        assertTrue(!snippet.contains("second"))
    }

    @Test
    fun `classification needs status and provider code agreement`() {
        assertEquals(
            BridgeFailureKind.SESSION_EXPIRED,
            classifyBridgeFailure(401),
        )
        assertEquals(
            BridgeFailureKind.SESSION_EXPIRED,
            classifyBridgeFailure(200, "TokenExpired"),
        )
        assertEquals(BridgeFailureKind.RATE_LIMITED, classifyBridgeFailure(429))
        assertEquals(
            BridgeFailureKind.HUMAN_CHALLENGE,
            classifyBridgeFailure(403, "CHALLENGE_REQUIRED"),
        )
        assertEquals(
            BridgeFailureKind.HUMAN_CHALLENGE,
            classifyBridgeFailure(202, wafAction = "challenge"),
        )
        assertEquals(
            BridgeFailureKind.BLOCKED,
            classifyBridgeFailure(403, wafAction = "block"),
        )
        assertEquals(BridgeFailureKind.NETWORK, classifyBridgeFailure(502))
        // Ambiguous or conflicting signals stay UNKNOWN.
        assertEquals(BridgeFailureKind.UNKNOWN, classifyBridgeFailure(403))
        assertEquals(BridgeFailureKind.UNKNOWN, classifyBridgeFailure(202))
        assertEquals(BridgeFailureKind.UNKNOWN, classifyBridgeFailure(200))
        assertEquals(
            BridgeFailureKind.UNKNOWN,
            classifyBridgeFailure(302, "Unauthorized"),
        )
        assertEquals(
            BridgeFailureKind.UNKNOWN,
            classifyBridgeFailure(500, "TokenExpired"),
        )
        assertEquals(
            BridgeFailureKind.UNKNOWN,
            classifyBridgeFailure(429, "TokenExpired"),
        )
    }

    @Test
    fun `stream error words do not classify without a provider code`() =
        runBlocking {
            enqueueChatCreated()
            server.enqueue(
                MockResponse()
                    .setHeader("Content-Type", "text/event-stream")
                    .setBody(
                        "data: {\"error\":{\"code\":\"InternalError\"," +
                            "\"details\":\"please log in, solve captcha, account banned\"}}\n\n",
                    ),
            )
            val result = bridge().send(session, "hello")
            assertTrue(result is BridgeResult.Failure)
            assertEquals(BridgeFailureKind.UNKNOWN, (result as BridgeResult.Failure).kind)
        }

    @Test
    fun `reply text mentioning login captcha and banned stays a reply`() =
        runBlocking {
            enqueueChatCreated()
            server.enqueue(
                MockResponse()
                    .setHeader("Content-Type", "text/event-stream")
                    .setBody(
                        "data: {\"choices\":[{\"delta\":{\"phase\":\"answer\"," +
                            "\"content\":\"please log in, captcha, banned\"}}]}\n\n" +
                            "data: [DONE]\n\n",
                    ),
            )
            val result = bridge().send(session, "hello")
            assertEquals(BridgeResult.Reply("please log in, captcha, banned"), result)
        }

    @Test
    fun `oversized response body is a capped failure`() =
        runBlocking {
            server.enqueue(
                MockResponse()
                    .setHeader("Content-Type", "application/json")
                    .setBody("x".repeat(MAX_BRIDGE_BODY_BYTES + 1024)),
            )
            val result = bridge().send(session, "hello")
            assertTrue(result is BridgeResult.Failure)
            result as BridgeResult.Failure
            assertEquals(BridgeFailureKind.UNKNOWN, result.kind)
            assertTrue(result.message.contains("exceeded"))
        }

    @Test
    fun `overall deadline cuts a slow response as network failure`() =
        runBlocking {
            server.enqueue(
                MockResponse()
                    .setHeadersDelay(3, TimeUnit.SECONDS)
                    .setHeader("Content-Type", "application/json")
                    .setBody("""{"success":true,"data":{"id":"chat-9"}}"""),
            )
            val started = System.nanoTime()
            val result =
                QwenBridge(
                    MEMBER_ID,
                    testBaseUrl = server.url("/"),
                    overallTimeoutMillis = 400,
                ).send(session, "hello")
            val elapsedMillis = (System.nanoTime() - started) / 1_000_000
            assertTrue(result is BridgeResult.Failure)
            assertEquals(BridgeFailureKind.NETWORK, (result as BridgeResult.Failure).kind)
            assertTrue("deadline must cut the call, took ${elapsedMillis}ms", elapsedMillis < 2_500)
        }

    private companion object {
        const val MEMBER_ID = "member-1"
    }
}
