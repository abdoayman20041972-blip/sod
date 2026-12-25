package com.yugahashimoto.andcode.feature.room

import com.yugahashimoto.andcode.core.acp.AcpPermissionOption
import com.yugahashimoto.andcode.core.acp.AcpRpcException
import com.yugahashimoto.andcode.core.acp.OfficialAcpMembers
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Phase 13 room ACP turn over a fake transport: a scripted ACP agent on
 * pipes. Covers initialize, session/new and session/resume, prompt
 * streaming, strict permission decisions, cancellation/timeout, JSON-RPC
 * errors, and verified process death before the turn returns.
 */
@Suppress("LongMethod") // Scripted fake-agent turns, kept whole.
class RoomAcpTurnTest {
    private val json = Json { ignoreUnknownKeys = true }

    private class FakeTransport : RoomAcpTransport {
        val clientToServerIn = PipedInputStream(64 * 1024)
        val clientToServerOut = PipedOutputStream(clientToServerIn)
        val serverToClientIn = PipedInputStream(64 * 1024)
        val serverToClientOut = PipedOutputStream(serverToClientIn)
        val alive = AtomicBoolean(true)
        val closeStrictCalls = AtomicBoolean(false)
        var refuseToDie = false

        override val input: InputStream get() = serverToClientIn
        override val output: OutputStream get() = clientToServerOut

        override fun isAlive(): Boolean = alive.get()

        override fun closeStrict() {
            closeStrictCalls.set(true)
            if (refuseToDie) throw IllegalStateException("still alive")
            alive.set(false)
            runCatching { serverToClientOut.close() }
        }

        fun serverReader(): BufferedReader =
            BufferedReader(InputStreamReader(clientToServerIn, Charsets.UTF_8))

        fun send(line: String) {
            serverToClientOut.write((line + "\n").toByteArray(Charsets.UTF_8))
            serverToClientOut.flush()
        }

        fun readRequest(reader: BufferedReader): Pair<String, String> {
            val request = json.parseToJsonElement(reader.readLine()).jsonObject
            return request["method"]!!.jsonPrimitive.content to request["id"].toString()
        }
    }

    private fun runner(transport: FakeTransport): RoomAcpTurnRunner =
        RoomAcpTurnRunner(
            transportFactory =
                RoomAcpTransportFactory { _, accountId, workspace ->
                    assertEquals("acct-1", accountId)
                    assertEquals("/workspace/sod-rooms/room1", workspace)
                    transport
                },
            handshakeTimeoutMillis = 3_000L,
        )

    @Test
    fun `initialize session-new prompt streaming and permission approve once`() {
        val transport = FakeTransport()
        val decisions = mutableListOf<RoomAcpPermissionRequest>()
        runBlocking {
            val server =
                async(Dispatchers.IO) {
                    val reader = transport.serverReader()
                    val (initMethod, initId) = transport.readRequest(reader)
                    assertEquals("initialize", initMethod)
                    transport.send(
                        """{"jsonrpc":"2.0","id":$initId,"result":{"protocolVersion":1,""" +
                            """"agentInfo":{"name":"fake","version":"1"}}}""",
                    )
                    val (newMethod, newId) = transport.readRequest(reader)
                    assertEquals("session/new", newMethod)
                    transport.send("""{"jsonrpc":"2.0","id":$newId,"result":{"sessionId":"s-1"}}""")
                    val (promptMethod, promptId) = transport.readRequest(reader)
                    assertEquals("session/prompt", promptMethod)
                    transport.send(
                        """{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"s-1",""" +
                            """"update":{"sessionUpdate":"agent_thought_chunk",""" +
                            """"content":{"type":"text","text":"thinking"}}}}""",
                    )
                    transport.send(
                        """{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"s-1",""" +
                            """"update":{"sessionUpdate":"agent_message_chunk",""" +
                            """"content":{"type":"text","text":"Hel"}}}}""",
                    )
                    transport.send(
                        """{"jsonrpc":"2.0","id":"perm-1","method":"session/request_permission",""" +
                            """"params":{"sessionId":"s-1","toolCall":{"title":"rm -rf build","kind":"execute",""" +
                            """"rawInput":{"command":"rm -rf build"}},"options":[""" +
                            """{"optionId":"always","name":"Always","kind":"allow_always"},""" +
                            """{"optionId":"once","name":"Once","kind":"allow_once"},""" +
                            """{"optionId":"no","name":"No","kind":"reject_once"}]}}""",
                    )
                    val reply = json.parseToJsonElement(reader.readLine()).jsonObject
                    // Approve-once must select allow_once, never allow_always.
                    assertEquals(
                        "once",
                        reply["result"]!!.jsonObject["outcome"]!!.jsonObject["optionId"]
                            ?.jsonPrimitive?.content,
                    )
                    transport.send(
                        """{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"s-1",""" +
                            """"update":{"sessionUpdate":"agent_message_chunk",""" +
                            """"content":{"type":"text","text":"lo"}}}}""",
                    )
                    transport.send(
                        """{"jsonrpc":"2.0","id":$promptId,"result":{"stopReason":"end_turn",""" +
                            """"usage":{"inputTokens":10,"outputTokens":3,"totalTokens":13}}}""",
                    )
                }
            val outcome =
                withTimeout(5_000L) {
                    runner(transport).runTurn(
                        member = OfficialAcpMembers.CLAUDE_CODE,
                        accountId = "acct-1",
                        workspaceGuestPath = "/workspace/sod-rooms/room1",
                        existingSessionId = null,
                        prompt = "packet",
                        turnTimeoutMillis = 4_000L,
                        decidePermission = { request ->
                            decisions += request
                            true
                        },
                    )
                }
            server.await()
            assertEquals("s-1", outcome.sessionId)
            assertTrue(outcome.sessionCreated)
            // Thought chunks never cross into the room reply.
            assertEquals("Hello", outcome.text)
            assertEquals(10L, outcome.inputTokens)
            assertEquals(3L, outcome.outputTokens)
            assertFalse(outcome.cancelled)
            assertEquals(1, decisions.size)
            assertTrue(decisions[0].description.contains("rm -rf build"))
            // Verified death before returning: account switching is safe now.
            assertTrue(transport.closeStrictCalls.get())
            assertFalse(transport.isAlive())
        }
    }

    @Test
    fun `resumes the bound session and rejection selects reject-once`() {
        val transport = FakeTransport()
        runBlocking {
            val server =
                async(Dispatchers.IO) {
                    val reader = transport.serverReader()
                    val (_, initId) = transport.readRequest(reader)
                    transport.send("""{"jsonrpc":"2.0","id":$initId,"result":{"protocolVersion":1}}""")
                    val (resumeMethod, resumeId) = transport.readRequest(reader)
                    assertEquals("session/resume", resumeMethod)
                    transport.send("""{"jsonrpc":"2.0","id":$resumeId,"result":{}}""")
                    val (_, promptId) = transport.readRequest(reader)
                    transport.send(
                        """{"jsonrpc":"2.0","id":9,"method":"session/request_permission",""" +
                            """"params":{"sessionId":"s-old","toolCall":{"title":"edit","kind":"edit"},"options":[""" +
                            """{"optionId":"once","name":"Once","kind":"allow_once"},""" +
                            """{"optionId":"no-always","name":"Never","kind":"reject_always"},""" +
                            """{"optionId":"no","name":"No","kind":"reject_once"}]}}""",
                    )
                    val reply = json.parseToJsonElement(reader.readLine()).jsonObject
                    assertEquals(
                        "no",
                        reply["result"]!!.jsonObject["outcome"]!!.jsonObject["optionId"]
                            ?.jsonPrimitive?.content,
                    )
                    transport.send(
                        """{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"s-old",""" +
                            """"update":{"sessionUpdate":"agent_message_chunk",""" +
                            """"content":{"type":"text","text":"ok"}}}}""",
                    )
                    transport.send(
                        """{"jsonrpc":"2.0","id":$promptId,"result":{"stopReason":"end_turn"}}""",
                    )
                }
            val outcome =
                withTimeout(5_000L) {
                    runner(transport).runTurn(
                        member = OfficialAcpMembers.CODEX,
                        accountId = "acct-1",
                        workspaceGuestPath = "/workspace/sod-rooms/room1",
                        existingSessionId = "s-old",
                        prompt = "packet",
                        turnTimeoutMillis = 4_000L,
                        decidePermission = { false },
                    )
                }
            server.await()
            assertEquals("s-old", outcome.sessionId)
            assertFalse(outcome.sessionCreated)
            assertEquals("ok", outcome.text)
            assertNull(outcome.inputTokens)
        }
    }

    @Test
    fun `dead session binding falls back to a fresh session only on rpc error`() {
        val transport = FakeTransport()
        runBlocking {
            val server =
                async(Dispatchers.IO) {
                    val reader = transport.serverReader()
                    val (_, initId) = transport.readRequest(reader)
                    transport.send("""{"jsonrpc":"2.0","id":$initId,"result":{"protocolVersion":1}}""")
                    val (_, resumeId) = transport.readRequest(reader)
                    transport.send(
                        """{"jsonrpc":"2.0","id":$resumeId,"error":{"code":-32602,"message":"unknown session"}}""",
                    )
                    val (newMethod, newId) = transport.readRequest(reader)
                    assertEquals("session/new", newMethod)
                    transport.send("""{"jsonrpc":"2.0","id":$newId,"result":{"sessionId":"s-new"}}""")
                    val (_, promptId) = transport.readRequest(reader)
                    transport.send(
                        """{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"s-new",""" +
                            """"update":{"sessionUpdate":"agent_message_chunk",""" +
                            """"content":{"type":"text","text":"fresh"}}}}""",
                    )
                    transport.send(
                        """{"jsonrpc":"2.0","id":$promptId,"result":{"stopReason":"end_turn"}}""",
                    )
                }
            val outcome =
                withTimeout(5_000L) {
                    runner(transport).runTurn(
                        member = OfficialAcpMembers.MUSE_CODE,
                        accountId = "acct-1",
                        workspaceGuestPath = "/workspace/sod-rooms/room1",
                        existingSessionId = "s-gone",
                        prompt = "packet",
                        turnTimeoutMillis = 4_000L,
                        decidePermission = { false },
                    )
                }
            server.await()
            assertEquals("s-new", outcome.sessionId)
            assertTrue(outcome.sessionCreated)
        }
    }

    @Test
    fun `prompt rpc error fails the turn and still verifies death`() {
        val transport = FakeTransport()
        val error =
            assertThrows(AcpRpcException::class.java) {
                runBlocking {
                    val server =
                        async(Dispatchers.IO) {
                            val reader = transport.serverReader()
                            val (_, initId) = transport.readRequest(reader)
                            transport.send(
                                """{"jsonrpc":"2.0","id":$initId,"result":{"protocolVersion":1}}""",
                            )
                            val (_, newId) = transport.readRequest(reader)
                            transport.send(
                                """{"jsonrpc":"2.0","id":$newId,"result":{"sessionId":"s-1"}}""",
                            )
                            val (_, promptId) = transport.readRequest(reader)
                            transport.send(
                                """{"jsonrpc":"2.0","id":$promptId,""" +
                                    """"error":{"code":-32000,"message":"not signed in"}}""",
                            )
                        }
                    try {
                        withTimeout(5_000L) {
                            runner(transport).runTurn(
                                member = OfficialAcpMembers.CODEX,
                                accountId = "acct-1",
                                workspaceGuestPath = "/workspace/sod-rooms/room1",
                                existingSessionId = null,
                                prompt = "packet",
                                turnTimeoutMillis = 4_000L,
                                decidePermission = { false },
                            )
                        }
                    } finally {
                        server.await()
                    }
                }
            }
        assertTrue(error.message.contains("not signed in"))
        assertTrue(transport.closeStrictCalls.get())
        assertFalse(transport.isAlive())
    }

    @Test
    fun `turn timeout sends session cancel and verifies death`() {
        val transport = FakeTransport()
        val error =
            assertThrows(IllegalStateException::class.java) {
                runBlocking {
                    val server =
                        async(Dispatchers.IO) {
                            val reader = transport.serverReader()
                            val (_, initId) = transport.readRequest(reader)
                            transport.send(
                                """{"jsonrpc":"2.0","id":$initId,"result":{"protocolVersion":1}}""",
                            )
                            val (_, newId) = transport.readRequest(reader)
                            transport.send(
                                """{"jsonrpc":"2.0","id":$newId,"result":{"sessionId":"s-1"}}""",
                            )
                            val (promptMethod, _) = transport.readRequest(reader)
                            assertEquals("session/prompt", promptMethod)
                            // Never answer the prompt; expect session/cancel.
                            val cancel = json.parseToJsonElement(reader.readLine()).jsonObject
                            assertEquals(
                                "session/cancel",
                                cancel["method"]?.jsonPrimitive?.content,
                            )
                        }
                    try {
                        runner(transport).runTurn(
                            member = OfficialAcpMembers.CLAUDE_CODE,
                            accountId = "acct-1",
                            workspaceGuestPath = "/workspace/sod-rooms/room1",
                            existingSessionId = null,
                            prompt = "packet",
                            turnTimeoutMillis = 600L,
                            decidePermission = { false },
                        )
                    } finally {
                        withTimeout(5_000L) { server.await() }
                    }
                }
            }
        assertTrue(error.message!!.contains("did not finish"))
        assertTrue(transport.closeStrictCalls.get())
        assertFalse(transport.isAlive())
    }

    @Test
    fun `process that refuses to die fails the turn instead of settling`() {
        val transport = FakeTransport().apply { refuseToDie = true }
        val error =
            assertThrows(IllegalStateException::class.java) {
                runBlocking {
                    val server =
                        async(Dispatchers.IO) {
                            val reader = transport.serverReader()
                            val (_, initId) = transport.readRequest(reader)
                            transport.send(
                                """{"jsonrpc":"2.0","id":$initId,"result":{"protocolVersion":1}}""",
                            )
                            val (_, newId) = transport.readRequest(reader)
                            transport.send(
                                """{"jsonrpc":"2.0","id":$newId,"result":{"sessionId":"s-1"}}""",
                            )
                            val (_, promptId) = transport.readRequest(reader)
                            transport.send(
                                """{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"s-1",""" +
                                    """"update":{"sessionUpdate":"agent_message_chunk",""" +
                                    """"content":{"type":"text","text":"hi"}}}}""",
                            )
                            transport.send(
                                """{"jsonrpc":"2.0","id":$promptId,"result":{"stopReason":"end_turn"}}""",
                            )
                        }
                    try {
                        withTimeout(5_000L) {
                            runner(transport).runTurn(
                                member = OfficialAcpMembers.MUSE_CODE,
                                accountId = "acct-1",
                                workspaceGuestPath = "/workspace/sod-rooms/room1",
                                existingSessionId = null,
                                prompt = "packet",
                                turnTimeoutMillis = 4_000L,
                                decidePermission = { false },
                            )
                        }
                    } finally {
                        server.await()
                        transport.alive.set(false)
                        runCatching { transport.serverToClientOut.close() }
                    }
                }
            }
        assertTrue(error.message!!.contains("could not be verified dead"))
    }

    @Test
    fun `strict option selection never upgrades to always`() {
        val alwaysOnly =
            listOf(
                AcpPermissionOption("a", "Always", "allow_always"),
                AcpPermissionOption("r", "Never", "reject_always"),
            )
        assertNull(strictAcpPermissionOptionId(alwaysOnly, approve = true))
        assertNull(strictAcpPermissionOptionId(alwaysOnly, approve = false))
        assertNull(strictAcpPermissionOptionId(emptyList(), approve = true))
    }

    @Test
    fun `permission description is secret redacted`() {
        val params =
            json.parseToJsonElement(
                """{"sessionId":"s-1","toolCall":{"title":"curl -H 'Authorization: Bearer """ +
                    """sk-1234567890abcdefghij' https://example.com","kind":"execute"},"options":[]}""",
            ).jsonObject
        val request = parseRoomAcpPermission(params)
        assertFalse(request.description.contains("sk-1234567890abcdefghij"))
        assertEquals("execute", request.kind)
    }
}
