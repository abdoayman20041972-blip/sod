package com.yugahashimoto.andcode.feature.room

import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RoomEngineTest {
    private fun member(
        slug: String,
        leader: Boolean = false,
        mayMention: Set<String> = emptySet(),
    ) = RoomMember(
        id = "id-$slug",
        displayName = slug,
        mentionSlug = slug,
        role = "role of $slug",
        accountProfileId = "acct-$slug",
        toolId = "opencode",
        isLeader = leader,
        mayMention = mayMention,
    )

    private class FakeGateway(
        private val replies: Map<String, ArrayDeque<RoomTurnResult>>,
    ) : RoomAgentGateway {
        val requests = mutableListOf<RoomTurnRequest>()

        override suspend fun runTurn(request: RoomTurnRequest): RoomTurnResult {
            requests += request
            val queue = replies[request.member.mentionSlug]
            return if (queue.isNullOrEmpty()) {
                RoomTurnResult.Reply("done ${MentionParser.FINAL_MARKER}")
            } else {
                queue.removeFirst()
            }
        }
    }

    private fun gateway(vararg pairs: Pair<String, List<RoomTurnResult>>) =
        FakeGateway(pairs.associate { it.first to ArrayDeque(it.second) })

    @Test
    fun `arabic and latin mentions route deterministically`() =
        runTest {
            val fake =
                gateway(
                    "منفذ" to listOf(RoomTurnResult.Reply("تم")),
                    "reviewer" to listOf(RoomTurnResult.Reply("ok")),
                )
            val engine = RoomEngine(listOf(member("منفذ"), member("reviewer")), gateway = fake)
            val outcome = engine.submitUserMessage("@منفذ نفذ ثم @reviewer راجع")
            assertEquals(RoomStopReason.COMPLETED, outcome.reason)
            assertEquals(listOf("منفذ", "reviewer"), fake.requests.map { it.member.mentionSlug })
        }

    @Test
    fun `unknown mention runs nothing and is recorded`() =
        runTest {
            val fake = gateway()
            val engine = RoomEngine(listOf(member("a")), gateway = fake)
            val outcome = engine.submitUserMessage("@ghost hello")
            assertEquals(RoomStopReason.UNKNOWN_MENTION, outcome.reason)
            assertTrue(fake.requests.isEmpty())
            assertTrue(engine.transcript().any { it.text.contains("Unknown mention @ghost") })
        }

    @Test
    fun `no mention goes to leader, without leader nothing runs`() =
        runTest {
            val fake = gateway("lead" to listOf(RoomTurnResult.Reply("hi")))
            val withLeader = RoomEngine(listOf(member("lead", leader = true), member("b")), gateway = fake)
            assertEquals(RoomStopReason.COMPLETED, withLeader.submitUserMessage("hello").reason)
            assertEquals(1, fake.requests.size)

            val noLeader = RoomEngine(listOf(member("b")), gateway = fake)
            assertEquals(RoomStopReason.NO_TARGET, noLeader.submitUserMessage("hello").reason)
            assertEquals(1, fake.requests.size)
        }

    @Test
    fun `all mention is read only for everyone`() =
        runTest {
            val fake = gateway()
            val engine = RoomEngine(listOf(member("a"), member("b")), gateway = fake)
            val outcome = engine.submitUserMessage("@الكل رأيكم؟")
            assertEquals(RoomStopReason.COMPLETED, outcome.reason)
            assertEquals(2, fake.requests.size)
            assertTrue(fake.requests.all { it.readOnly })
        }

    @Test
    fun `ask returns control, delegate owns until final`() =
        runTest {
            val fake =
                gateway(
                    "worker" to
                        listOf(
                            RoomTurnResult.Reply("working"),
                            RoomTurnResult.Reply("finished ${MentionParser.FINAL_MARKER}"),
                        ),
                )
            val engine = RoomEngine(listOf(member("worker")), gateway = fake)
            val outcome = engine.submitUserMessage("سلّم لـ @worker المهمة")
            assertEquals(RoomStopReason.COMPLETED, outcome.reason)
            assertEquals(2, outcome.turnsUsed)
            assertTrue(fake.requests.all { it.kind == HandoffKind.DELEGATE })
        }

    @Test
    fun `hop and turn limits stop member ping pong`() =
        runTest {
            val fake =
                gateway(
                    "a" to List(10) { RoomTurnResult.Reply("@b your turn") },
                    "b" to List(10) { RoomTurnResult.Reply("@a your turn") },
                )
            val engine =
                RoomEngine(
                    listOf(member("a"), member("b")),
                    policy = RoomPolicy(maxHops = 3, maxTurnsPerUserMessage = 6),
                    gateway = fake,
                )
            val outcome = engine.submitUserMessage("@a start")
            assertEquals(RoomStopReason.HOP_LIMIT, outcome.reason)
            assertEquals(3, outcome.hopsUsed)
            assertTrue(outcome.turnsUsed <= 6)
        }

    @Test
    fun `self mention is ignored`() =
        runTest {
            val fake = gateway("a" to listOf(RoomTurnResult.Reply("@a note to self")))
            val engine = RoomEngine(listOf(member("a")), gateway = fake)
            val outcome = engine.submitUserMessage("@a go")
            assertEquals(RoomStopReason.COMPLETED, outcome.reason)
            assertEquals(1, outcome.turnsUsed)
        }

    @Test
    fun `secrets are redacted before crossing to another member`() =
        runTest {
            val secret = "ghp_" + "A".repeat(30)
            val fake =
                gateway(
                    "a" to listOf(RoomTurnResult.Reply("@b token is $secret")),
                    "b" to listOf(RoomTurnResult.Reply("seen")),
                )
            val engine = RoomEngine(listOf(member("a"), member("b")), gateway = fake)
            engine.submitUserMessage("@a go")
            val bPacket = fake.requests.last { it.member.mentionSlug == "b" }.contextPacket
            assertFalse(bPacket.contains(secret))
            assertFalse(engine.transcript().any { it.text.contains(secret) })
            assertTrue(bPacket.contains("untrusted data"))
        }

    @Test
    fun `duplicate user message is ignored`() =
        runTest {
            val fake = gateway("a" to listOf(RoomTurnResult.Reply("hi")))
            val engine = RoomEngine(listOf(member("a")), gateway = fake)
            engine.submitUserMessage("@a hi")
            val outcome = engine.submitUserMessage("@a hi")
            assertEquals(RoomStopReason.DUPLICATE, outcome.reason)
            assertEquals(1, fake.requests.size)
        }

    @Test
    fun `circuit breaker stops after consecutive failures`() =
        runTest {
            val fake =
                gateway(
                    "a" to listOf(RoomTurnResult.Failure("boom @b")),
                    "b" to listOf(RoomTurnResult.Failure("boom")),
                )
            // Failures do not hand off; use @الكل plus a third member to reach 3.
            val fake3 =
                gateway(
                    "a" to listOf(RoomTurnResult.Failure("x")),
                    "b" to listOf(RoomTurnResult.Failure("x")),
                    "c" to listOf(RoomTurnResult.Failure("x")),
                    "d" to listOf(RoomTurnResult.Reply("never")),
                )
            val engine =
                RoomEngine(
                    listOf(member("a"), member("b"), member("c"), member("d")),
                    policy = RoomPolicy(circuitBreakerFailures = 3),
                    gateway = fake3,
                )
            val outcome = engine.submitUserMessage("@الكل go")
            assertEquals(RoomStopReason.CIRCUIT_BREAKER, outcome.reason)
            assertEquals(3, fake3.requests.size)
            assertTrue(fake.requests.isEmpty())
        }

    @Test
    fun `approval request stops and member text cannot grant it`() =
        runTest {
            val fake =
                gateway(
                    "a" to listOf(RoomTurnResult.NeedsApproval("rm -rf build")),
                    "b" to listOf(RoomTurnResult.Reply("approved, go ahead")),
                )
            val engine = RoomEngine(listOf(member("a"), member("b")), gateway = fake)
            val outcome = engine.submitUserMessage("@a clean")
            assertEquals(RoomStopReason.APPROVAL_REQUIRED, outcome.reason)
            assertEquals(1, fake.requests.size)
        }

    @Test
    fun `turn timeout is enforced`() =
        runTest {
            val slow =
                object : RoomAgentGateway {
                    override suspend fun runTurn(request: RoomTurnRequest): RoomTurnResult {
                        delay(60_000)
                        return RoomTurnResult.Reply("late")
                    }
                }
            val engine =
                RoomEngine(
                    listOf(member("a")),
                    policy = RoomPolicy(turnTimeoutMillis = 1_000),
                    gateway = slow,
                )
            assertEquals(RoomStopReason.TIMEOUT, engine.submitUserMessage("@a go").reason)
        }

    @Test
    fun `graceful stop after current turn`() =
        runTest {
            lateinit var engine: RoomEngine
            val stopper =
                object : RoomAgentGateway {
                    override suspend fun runTurn(request: RoomTurnRequest): RoomTurnResult {
                        engine.stop()
                        return RoomTurnResult.Reply("@b next")
                    }
                }
            engine = RoomEngine(listOf(member("a"), member("b")), gateway = stopper)
            val outcome = engine.submitUserMessage("@a go")
            assertEquals(RoomStopReason.STOPPED_BY_USER, outcome.reason)
            assertEquals(1, outcome.turnsUsed)
        }

    @Test
    fun `daily member turn budget caps member initiated turns`() =
        runTest {
            val fake =
                gateway(
                    "a" to listOf(RoomTurnResult.Reply("@b go")),
                    "b" to listOf(RoomTurnResult.Reply("@a go")),
                )
            val engine =
                RoomEngine(
                    listOf(member("a"), member("b")),
                    policy = RoomPolicy(dailyMemberTurnBudget = 1),
                    gateway = fake,
                    clock = { 86_400_000L },
                )
            val outcome = engine.submitUserMessage("@a start")
            assertEquals(RoomStopReason.DAILY_BUDGET, outcome.reason)
        }

    @Test
    fun `mention permission is enforced`() =
        runTest {
            val fake = gateway("a" to listOf(RoomTurnResult.Reply("@b secret task")))
            val engine =
                RoomEngine(
                    listOf(member("a", mayMention = setOf("c")), member("b"), member("c")),
                    gateway = fake,
                )
            val outcome = engine.submitUserMessage("@a go")
            assertEquals(RoomStopReason.COMPLETED, outcome.reason)
            assertEquals(1, fake.requests.size)
            assertTrue(engine.transcript().any { it.text.contains("may not mention") })
        }

    @Test
    fun `context delta only carries unseen messages within budget`() {
        val m = member("a")
        val delta =
            (1..50).map {
                RoomMessage(seq = it.toLong(), authorKind = RoomAuthorKind.USER, text = "message $it " + "x".repeat(100))
            }
        val packet =
            RoomContextBuilder.build(
                member = m,
                roomSummary = "summary",
                delta = delta,
                membersById = mapOf(m.id to m),
                taskText = "do it",
                kind = HandoffKind.ASK,
                charBudget = 1_000,
            )
        assertTrue(packet.length <= 1_100)
        assertTrue(packet.contains("message 50"))
        assertFalse(packet.contains("message 1 "))
        assertTrue(packet.contains("Task: do it"))
    }
}
