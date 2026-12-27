package com.yugahashimoto.andcode.feature.room

import com.yugahashimoto.andcode.feature.room.vault.FailureClass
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
        toolId: String = "opencode",
        role: String = "role of $slug",
    ) = RoomMember(
        id = "id-$slug",
        displayName = slug,
        mentionSlug = slug,
        role = role,
        accountProfileId = "acct-$slug",
        toolId = toolId,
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
                    "a" to List(10) { RoomTurnResult.Reply("@b your turn $it") },
                    "b" to List(10) { RoomTurnResult.Reply("@a your turn $it") },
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
    fun `circuit breaker is per member and others continue`() =
        runTest {
            // Phase 10: three different members failing once each must not
            // trip a shared breaker and stop the fourth member.
            val fake =
                gateway(
                    "a" to listOf(RoomTurnResult.Failure("x")),
                    "b" to listOf(RoomTurnResult.Failure("x")),
                    "c" to listOf(RoomTurnResult.Failure("x")),
                    "d" to listOf(RoomTurnResult.Reply("still here")),
                )
            val engine =
                RoomEngine(
                    listOf(member("a"), member("b"), member("c"), member("d")),
                    policy = RoomPolicy(circuitBreakerFailures = 3),
                    gateway = fake,
                )
            val outcome = engine.submitUserMessage("@الكل go")
            assertEquals(RoomStopReason.COMPLETED, outcome.reason)
            assertEquals(4, fake.requests.size)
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

    @Test
    fun `handoff crosses tools ask returns and delegate owns until final`() =
        runTest {
            val fake =
                gateway(
                    "قائد" to
                        listOf(
                            RoomTurnResult.Reply("delegate @كودكس نفذ المهمة"),
                            RoomTurnResult.Reply("راجعت النتيجة [FINAL]"),
                        ),
                    "كودكس" to
                        listOf(
                            RoomTurnResult.Reply("@جيميناي ما رأيك؟"),
                            RoomTurnResult.Reply("نفذت [FINAL]"),
                        ),
                    "جيميناي" to listOf(RoomTurnResult.Reply("رأيي: تمام")),
                )
            val engine =
                RoomEngine(
                    listOf(
                        // No leader and no coordinator role: the old
                        // mention/resume routing, unchanged.
                        member("قائد", toolId = "opencode"),
                        member("كودكس", toolId = "codex"),
                        member("جيميناي", toolId = "antigravity"),
                    ),
                    gateway = fake,
                )
            val outcome = engine.submitUserMessage("@قائد وزع العمل")
            assertEquals(RoomStopReason.COMPLETED, outcome.reason)
            assertEquals(
                listOf("قائد", "كودكس", "جيميناي", "كودكس", "قائد"),
                fake.requests.map { it.member.mentionSlug },
            )
            assertEquals(HandoffKind.DELEGATE, fake.requests[1].kind)
            assertEquals(HandoffKind.ASK, fake.requests[2].kind)
        }

    @Test
    fun `global stop ends the chain after the current turn`() =
        runTest {
            lateinit var engine: RoomEngine
            val stoppingGateway =
                object : RoomAgentGateway {
                    var calls = 0

                    override suspend fun runTurn(request: RoomTurnRequest): RoomTurnResult {
                        calls++
                        if (calls == 1) engine.stop()
                        return RoomTurnResult.Reply("@reviewer تابع")
                    }
                }
            engine =
                RoomEngine(
                    listOf(member("منفذ", toolId = "codex"), member("reviewer", toolId = "antigravity")),
                    gateway = stoppingGateway,
                )
            val outcome = engine.submitUserMessage("@منفذ ابدأ")
            assertEquals(RoomStopReason.STOPPED_BY_USER, outcome.reason)
            assertEquals(1, stoppingGateway.calls)
        }

    @Test
    fun `manual member turn uses the manual timeout not the tool timeout`() =
        runTest {
            val slowGateway =
                object : RoomAgentGateway {
                    override suspend fun runTurn(request: RoomTurnRequest): RoomTurnResult {
                        delay(200)
                        return RoomTurnResult.Reply("يدوي [FINAL]")
                    }
                }
            val engine =
                RoomEngine(
                    listOf(member("جلم", toolId = "manual:glm")),
                    policy =
                        RoomPolicy(
                            turnTimeoutMillis = 50,
                            manualTurnTimeoutMillis = 5_000,
                        ),
                    gateway = slowGateway,
                )
            val outcome = engine.submitUserMessage("@جلم اسأل")
            assertEquals(RoomStopReason.COMPLETED, outcome.reason)
        }

    @Test
    fun `classified failure reaches onMemberFailure with remaining queued count`() =
        runTest {
            val recorded = mutableListOf<Triple<String, FailureClass, Int>>()
            val messages = mutableListOf<String>()
            val fake =
                gateway(
                    "b" to listOf(RoomTurnResult.Reply("@a check")),
                    "a" to
                        listOf(
                            RoomTurnResult.Failure(
                                "session expired",
                                failure = FailureClass.SESSION_EXPIRED,
                            ),
                            RoomTurnResult.Reply("done"),
                        ),
                )
            val engine =
                RoomEngine(
                    listOf(member("a"), member("b")),
                    gateway = fake,
                    onMemberFailure = { member, failure, redactedMessage, queuedCount ->
                        recorded += Triple(member.id, failure, queuedCount)
                        messages += redactedMessage
                    },
                )
            engine.submitUserMessage("@b @a go")
            // b's reply queued a second a-turn behind the first, so one
            // a-turn remained queued when the first a-turn failed.
            assertEquals(listOf(Triple("id-a", FailureClass.SESSION_EXPIRED, 1)), recorded)
            assertEquals(listOf("session expired"), messages)
        }

    @Test
    fun `cancelled and empty failures are not recorded in needs you`() =
        runTest {
            val recorded = mutableListOf<FailureClass>()
            val fake =
                gateway(
                    "a" to
                        listOf(
                            RoomTurnResult.Failure(
                                "Manual task for @a was cancelled by the owner.",
                                recordInNeedsYou = false,
                            ),
                            RoomTurnResult.Failure(
                                "Manual reply for @a was empty; nothing was imported.",
                                recordInNeedsYou = false,
                            ),
                        ),
                )
            val engine =
                RoomEngine(
                    listOf(member("a")),
                    gateway = fake,
                    onMemberFailure = { _, failure, _, _ -> recorded += failure },
                )
            engine.submitUserMessage("@a one")
            engine.submitUserMessage("@a two")
            assertTrue(recorded.isEmpty())
        }

    @Test
    fun `timeout is recorded as network failure and other members continue`() =
        runTest {
            val recorded = mutableListOf<Triple<String, FailureClass, Int>>()
            val slowForA =
                object : RoomAgentGateway {
                    override suspend fun runTurn(request: RoomTurnRequest): RoomTurnResult {
                        if (request.member.mentionSlug == "a") delay(60_000)
                        return RoomTurnResult.Reply("done")
                    }
                }
            val engine =
                RoomEngine(
                    listOf(member("a"), member("b")),
                    policy = RoomPolicy(turnTimeoutMillis = 1_000),
                    gateway = slowForA,
                    onMemberFailure = { member, failure, _, queuedCount ->
                        recorded += Triple(member.id, failure, queuedCount)
                    },
                )
            val outcome = engine.submitUserMessage("@a @b go")
            assertEquals(RoomStopReason.TIMEOUT, outcome.reason)
            assertEquals(listOf(Triple("id-a", FailureClass.NETWORK, 0)), recorded)
            assertTrue(engine.transcript().any { it.authorMemberId == "id-b" })
        }
}
