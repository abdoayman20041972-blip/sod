package com.yugahashimoto.andcode.feature.room.bridge

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Base64

class DeepSeekBridgeTest {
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

    private fun bridge() = DeepSeekBridge(baseUrl = server.url("/").toString())

    private val session = BridgeSession(token = "test-user-token", cookies = "aws-waf-token=abc")

    // --- DeepSeekHashV1 proof of work -------------------------------------

    @Test
    fun `pow hash of empty input matches the DeepSeekHashV1 digest`() {
        assertEquals(
            "e594808bc5b7151ac160c6d39a02e0a8e261ed588578403099e3561dc40c26b3",
            DeepSeekPow.hashHex(ByteArray(0)),
        )
    }

    @Test
    fun `pow hash absorbs inputs longer than one rate block`() {
        assertEquals(
            "c396d2681a0d7a5498f39922282034b164b3494c243d4c4d2e277a13686704fd",
            DeepSeekPow.hashHex(ByteArray(200) { 'a'.code.toByte() }),
        )
    }

    @Test
    fun `pow solver finds the known captured-challenge answer`() {
        // Captured challenge shape from a working MIT client; the answer
        // was verified by recomputing the hash independently.
        val answer =
            DeepSeekPow.solve(
                challengeHex = "168efa309e5a73033fc82dde4333bbc6515da440ef961574f73f99cbe7b397ad",
                salt = "a40318e6b7af56bf27cf",
                expireAt = 1790959021012L,
                difficulty = 144000L,
            )
        assertEquals(58595L, answer)
    }

    @Test
    fun `pow solver returns null for malformed or unsolvable challenges`() {
        assertNull(DeepSeekPow.solve("not-hex", "salt", 1L, 100L))
        assertNull(DeepSeekPow.solve("00".repeat(32), "", 1L, 100L))
        assertNull(DeepSeekPow.solve("00".repeat(32), "salt", 1L, 0L))
        // Valid digest shape, but the matching nonce is 7, outside [0, 7).
        assertNull(
            DeepSeekPow.solve(
                challengeHex = "68091bc52aaa803a26670e035abc22e61d89620e6d3234bff791b18f9015f350",
                salt = "testsalt",
                expireAt = 1790959021012L,
                difficulty = 7L,
            ),
        )
    }

    // --- SSE patch dialect --------------------------------------------------

    @Test
    fun `stream accumulator keeps response fragments and drops thinking`() {
        val accumulator = DeepSeekStreamAccumulator()
        assertNull(accumulator.onEvent("ready", """{"response_message_id":2}"""))
        assertNull(
            accumulator.onEvent(
                "",
                """{"v":{"response":{"message_id":2,"fragments":[""" +
                    """{"id":1,"type":"THINK","content":"hmm"},""" +
                    """{"id":2,"type":"RESPONSE","content":"Hel"}]}}}""",
            ),
        )
        assertNull(
            accumulator.onEvent(
                "",
                """{"p":"response/fragments/1/content","o":"APPEND","v":"lo"}""",
            ),
        )
        // A patch without p continues the previous path.
        assertNull(accumulator.onEvent("", """{"v":" world"}"""))
        assertNull(accumulator.onEvent("close", "{}"))
        assertEquals("Hello world", accumulator.replyText)
    }

    @Test
    fun `stream accumulator surfaces upstream error events`() {
        val accumulator = DeepSeekStreamAccumulator()
        val error = accumulator.onEvent("error", """{"code":40003,"msg":"invalid token"}""")
        assertEquals("code 40003: invalid token", error)
    }

    // --- Full flow over MockWebServer ---------------------------------------

    private fun enqueueSessionAndChallenge() {
        server.enqueue(
            MockResponse()
                .setHeader("Content-Type", "application/json")
                .setBody("""{"code":0,"msg":"","data":{"biz_code":0,"biz_data":{"id":"chat-1"}}}"""),
        )
        server.enqueue(
            MockResponse()
                .setHeader("Content-Type", "application/json")
                .setBody(
                    """{"code":0,"data":{"biz_data":{"algorithm":"DeepSeekHashV1",""" +
                        """"challenge":"68091bc52aaa803a26670e035abc22e61d89620e6d3234bff791b18f9015f350",""" +
                        """"salt":"testsalt","expire_at":1790959021012,"difficulty":100,""" +
                        """"signature":"sig","target_path":"/api/v0/chat/completion"}}}""",
                ),
        )
    }

    @Test
    fun `send creates session solves pow and streams the reply`() =
        runBlocking {
            enqueueSessionAndChallenge()
            server.enqueue(
                MockResponse()
                    .setHeader("Content-Type", "text/event-stream")
                    .setBody(
                        "event: ready\ndata: {\"response_message_id\":2}\n\n" +
                            "data: {\"v\":{\"response\":{\"fragments\":[" +
                            "{\"id\":1,\"type\":\"THINK\",\"content\":\"hmm\"}," +
                            "{\"id\":2,\"type\":\"RESPONSE\",\"content\":\"Hel\"}]}}}\n\n" +
                            "data: {\"p\":\"response/fragments/1/content\",\"o\":\"APPEND\",\"v\":\"lo\"}\n\n" +
                            "event: close\ndata: {}\n\n",
                    ),
            )

            val result = bridge().send(session, "say hello")

            assertEquals(BridgeResult.Reply("Hello"), result)
            val createRequest = server.takeRequest()
            assertEquals("/api/v0/chat_session/create", createRequest.path)
            assertEquals("Bearer test-user-token", createRequest.getHeader("Authorization"))
            assertEquals("aws-waf-token=abc", createRequest.getHeader("Cookie"))
            val challengeRequest = server.takeRequest()
            assertEquals("/api/v0/chat/create_pow_challenge", challengeRequest.path)
            val completionRequest = server.takeRequest()
            assertEquals("/api/v0/chat/completion", completionRequest.path)
            val powHeader = completionRequest.getHeader("x-ds-pow-response")
            assertTrue(!powHeader.isNullOrBlank())
            val powPayload =
                Json.parseToJsonElement(
                    String(Base64.getDecoder().decode(powHeader), Charsets.UTF_8),
                ).jsonObject
            assertEquals(7L, powPayload.getValue("answer").jsonPrimitive.long)
            assertEquals("testsalt", powPayload.getValue("salt").jsonPrimitive.content)
            assertTrue(completionRequest.body.readUtf8().contains("\"chat_session_id\":\"chat-1\""))
        }

    @Test
    fun `blank token fails as session expired without any request`() =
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
    fun `http 401 is classified session expired`() =
        runBlocking {
            server.enqueue(MockResponse().setResponseCode(401).setBody("""{"code":40003,"msg":"invalid token"}"""))
            val result = bridge().send(session, "hello")
            assertTrue(result is BridgeResult.Failure)
            result as BridgeResult.Failure
            assertEquals(BridgeFailureKind.SESSION_EXPIRED, result.kind)
            assertEquals(401, result.httpStatus)
            assertTrue(!result.message.contains("test-user-token"))
        }

    @Test
    fun `aws waf 202 challenge is classified human challenge`() =
        runBlocking {
            server.enqueue(
                MockResponse()
                    .setResponseCode(202)
                    .setHeader("x-amzn-waf-action", "challenge")
                    .setBody("<html>challenge</html>"),
            )
            val result = bridge().send(session, "hello")
            assertTrue(result is BridgeResult.Failure)
            assertEquals(
                BridgeFailureKind.HUMAN_CHALLENGE,
                (result as BridgeResult.Failure).kind,
            )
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
    fun `captcha envelope on completion is classified human challenge`() =
        runBlocking {
            enqueueSessionAndChallenge()
            server.enqueue(
                MockResponse()
                    .setHeader("Content-Type", "application/json")
                    .setBody("""{"code":40303,"msg":"CHALLENGE_REQUIRED","data":{"provider":"hcaptcha"}}"""),
            )
            val result = bridge().send(session, "hello")
            assertTrue(result is BridgeResult.Failure)
            assertEquals(
                BridgeFailureKind.HUMAN_CHALLENGE,
                (result as BridgeResult.Failure).kind,
            )
        }

    @Test
    fun `connection refusal is classified network`() =
        runBlocking {
            val result = DeepSeekBridge(baseUrl = "http://127.0.0.1:1").send(session, "hello")
            assertTrue(result is BridgeResult.Failure)
            assertEquals(
                BridgeFailureKind.NETWORK,
                (result as BridgeResult.Failure).kind,
            )
        }

    @Test
    fun `planted secrets are redacted outbound and sanitized inbound`() =
        runBlocking {
            enqueueSessionAndChallenge()
            server.enqueue(
                MockResponse()
                    .setHeader("Content-Type", "text/event-stream")
                    .setBody(
                        "data: {\"v\":{\"response\":{\"fragments\":[" +
                            "{\"id\":1,\"type\":\"RESPONSE\"," +
                            "\"content\":\"leaked sk-ant-replysecret1234567890 here\"}]}}}\n\n" +
                            "event: close\ndata: {}\n\n",
                    ),
            )

            val result =
                bridge().send(
                    session,
                    "use sk-ant-promptsecret1234567890 and my token test-user-token please",
                )

            assertTrue(result is BridgeResult.Reply)
            val reply = (result as BridgeResult.Reply).text
            assertTrue(!reply.contains("sk-ant-replysecret1234567890"))
            assertTrue(reply.contains("<redacted>"))
            server.takeRequest()
            server.takeRequest()
            val completionBody = server.takeRequest().body.readUtf8()
            assertTrue(!completionBody.contains("sk-ant-promptsecret1234567890"))
            assertTrue(!completionBody.contains("test-user-token"))
            assertTrue(completionBody.contains("<redacted>"))
        }

    @Test
    fun `http 500 is classified network and error secrets are scrubbed`() =
        runBlocking {
            server.enqueue(
                MockResponse().setResponseCode(500)
                    .setBody("upstream exploded sk-ant-errorsecret1234567890"),
            )
            val result = bridge().send(session, "hello")
            assertTrue(result is BridgeResult.Failure)
            result as BridgeResult.Failure
            assertEquals(BridgeFailureKind.NETWORK, result.kind)
            assertEquals(500, result.httpStatus)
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
