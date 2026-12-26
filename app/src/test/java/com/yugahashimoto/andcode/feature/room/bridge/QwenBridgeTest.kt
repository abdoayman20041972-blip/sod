package com.yugahashimoto.andcode.feature.room.bridge

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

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

    private fun bridge() = QwenBridge(baseUrl = server.url("/").toString())

    private val session =
        BridgeSession(
            token = "test-access-token",
            cookies = "ssxmod_itna=abc; token=test-access-token",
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
        assertEquals("TokenExpired: token expired", error)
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
            assertEquals("ssxmod_itna=abc; token=test-access-token", createRequest.getHeader("Cookie"))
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
            val result = bridge().send(BridgeSession(), "hello")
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
    fun `waf html on chat creation is classified human challenge`() =
        runBlocking {
            server.enqueue(
                MockResponse()
                    .setHeader("Content-Type", "text/html")
                    .setBody("<html><script>baxiaCommon</script></html>"),
            )
            val result = bridge().send(session, "hello")
            assertTrue(result is BridgeResult.Failure)
            assertEquals(
                BridgeFailureKind.HUMAN_CHALLENGE,
                (result as BridgeResult.Failure).kind,
            )
        }

    @Test
    fun `silent empty 200 stream is classified human challenge`() =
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
                BridgeFailureKind.HUMAN_CHALLENGE,
                (result as BridgeResult.Failure).kind,
            )
        }

    @Test
    fun `error envelope without chat id is classified from its detail`() =
        runBlocking {
            server.enqueue(
                MockResponse()
                    .setHeader("Content-Type", "application/json")
                    .setBody(
                        """{"success":false,"data":{"code":"Bad_Request",""" +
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
            val result = QwenBridge(baseUrl = "http://127.0.0.1:1").send(session, "hello")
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
                            "\"content\":\"leaked sk-ant-replysecret1234567890 here\"}}]}\n\n" +
                            "data: [DONE]\n\n",
                    ),
            )

            val result =
                bridge().send(
                    session,
                    "use sk-ant-promptsecret1234567890 and my token test-access-token please",
                )

            assertTrue(result is BridgeResult.Reply)
            val reply = (result as BridgeResult.Reply).text
            assertTrue(!reply.contains("sk-ant-replysecret1234567890"))
            assertTrue(reply.contains("<redacted>"))
            server.takeRequest()
            val completionBody = server.takeRequest().body.readUtf8()
            assertTrue(!completionBody.contains("sk-ant-promptsecret1234567890"))
            assertTrue(!completionBody.contains("test-access-token"))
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
            val result = bridge().send(BridgeSession(token = "bad\ntoken-value"), "hello")
            assertTrue(result is BridgeResult.Failure)
            result as BridgeResult.Failure
            assertEquals(BridgeFailureKind.UNKNOWN, result.kind)
            assertTrue(!result.message.contains("token-value"))
        }
}
