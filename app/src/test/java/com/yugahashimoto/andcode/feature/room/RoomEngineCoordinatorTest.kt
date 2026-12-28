package com.yugahashimoto.andcode.feature.room

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Coordinator routing and the removed fixed handoff limit (owner order
 * 2026-12-27), split out of [RoomEngineTest] so neither class trips
 * detekt's LargeClass limit.
 */
class RoomEngineCoordinatorTest {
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
    fun `no fixed limit by default exceeds old hop and turn caps`() =
        runTest {
            assertEquals(0, RoomPolicy().maxHops)
            assertEquals(0, RoomPolicy().maxTurnsPerUserMessage)
            val fake =
                gateway(
                    "a" to
                        listOf(
                            RoomTurnResult.Reply("@b step 1"),
                            RoomTurnResult.Reply("@b step 3"),
                            RoomTurnResult.Reply("@b step 5"),
                            RoomTurnResult.Reply("@b step 7"),
                            RoomTurnResult.Reply("finished step 9"),
                        ),
                    "b" to
                        listOf(
                            RoomTurnResult.Reply("@a step 2"),
                            RoomTurnResult.Reply("@a step 4"),
                            RoomTurnResult.Reply("@a step 6"),
                            RoomTurnResult.Reply("@a step 8"),
                        ),
                )
            val engine = RoomEngine(listOf(member("a"), member("b")), gateway = fake)
            val outcome = engine.submitUserMessage("@a start")
            assertEquals(RoomStopReason.COMPLETED, outcome.reason)
            assertEquals(9, outcome.turnsUsed)
            assertEquals(8, outcome.hopsUsed)
        }

    @Test
    fun `positive turn limit still stops the run`() =
        runTest {
            val fake =
                gateway(
                    "a" to listOf(RoomTurnResult.Reply("@b one")),
                    "b" to listOf(RoomTurnResult.Reply("@a two")),
                )
            val engine =
                RoomEngine(
                    listOf(member("a"), member("b")),
                    policy = RoomPolicy(maxTurnsPerUserMessage = 2),
                    gateway = fake,
                )
            val outcome = engine.submitUserMessage("@a start")
            assertEquals(RoomStopReason.TURN_LIMIT, outcome.reason)
            assertEquals(2, outcome.turnsUsed)
            assertEquals(2, fake.requests.size)
        }

    @Test
    fun `coordinator inspects every reply and directs the next member`() =
        runTest {
            val fake =
                gateway(
                    "منفذ" to listOf(RoomTurnResult.Reply("نفذت [FINAL] @coderev راجع")),
                    "منسق" to
                        listOf(
                            RoomTurnResult.Reply("@coderev راجع التنفيذ"),
                            RoomTurnResult.Reply("تمام، انتهى العمل"),
                        ),
                    "coderev" to listOf(RoomTurnResult.Reply("راجعت: سليم [FINAL] @منفذ أصلح")),
                )
            val engine =
                RoomEngine(
                    listOf(
                        member("منسق", role = "منسّق"),
                        member("منفذ", role = "منفذ"),
                        member("coderev", role = "مراجع كود"),
                    ),
                    gateway = fake,
                )
            val outcome = engine.submitUserMessage("@منفذ نفذ المهمة")
            assertEquals(RoomStopReason.COMPLETED, outcome.reason)
            // Implementer -> coordinator -> code reviewer -> coordinator -> end.
            // Neither member's own mention nor [FINAL] bypassed the coordinator.
            assertEquals(
                listOf("منفذ", "منسق", "coderev", "منسق"),
                fake.requests.map { it.member.mentionSlug },
            )
            assertEquals(4, outcome.turnsUsed)
            assertEquals(3, outcome.hopsUsed)
            val coordinatorPacket = fake.requests[1].contextPacket
            assertTrue(coordinatorPacket.contains("Role instructions: Coordinator:"))
            assertTrue(coordinatorPacket.contains("inspect the reply"))
            assertTrue(fake.requests[0].contextPacket.contains("Role instructions: Implementer:"))
            assertTrue(fake.requests[2].contextPacket.contains("Role instructions: Code reviewer:"))
        }

    @Test
    fun `planner role also coordinates`() =
        runTest {
            val fake =
                gateway(
                    "impl" to listOf(RoomTurnResult.Reply("@rev check this")),
                    "planner" to listOf(RoomTurnResult.Reply("done, no next step")),
                    "rev" to listOf(RoomTurnResult.Reply("checked")),
                )
            val engine =
                RoomEngine(
                    listOf(
                        member("planner", role = "مخطط"),
                        member("impl", role = "Implementer"),
                        member("rev", role = "Code reviewer"),
                    ),
                    gateway = fake,
                )
            val outcome = engine.submitUserMessage("@impl go")
            assertEquals(RoomStopReason.COMPLETED, outcome.reason)
            assertEquals(listOf("impl", "planner"), fake.requests.map { it.member.mentionSlug })
        }

    @Test
    fun `coordinator reply without mention ends cycle with no delegate continuation`() =
        runTest {
            val fake =
                gateway(
                    "coord" to listOf(RoomTurnResult.Reply("the plan is ready")),
                    "impl" to listOf(RoomTurnResult.Reply("implemented")),
                )
            val engine =
                RoomEngine(
                    listOf(
                        member("coord", role = "Coordinator"),
                        member("impl", role = "Implementer"),
                    ),
                    gateway = fake,
                )
            val outcome = engine.submitUserMessage("سلّم لـ @coord المهمة")
            assertEquals(RoomStopReason.COMPLETED, outcome.reason)
            assertEquals(1, outcome.turnsUsed)
            assertEquals(HandoffKind.DELEGATE, fake.requests[0].kind)
            assertEquals(listOf("coord"), fake.requests.map { it.member.mentionSlug })
        }

    @Test
    fun `without coordinator member mentions route directly as before`() =
        runTest {
            val fake =
                gateway(
                    "impl" to listOf(RoomTurnResult.Reply("@rev check this")),
                    "rev" to listOf(RoomTurnResult.Reply("checked")),
                )
            val engine =
                RoomEngine(
                    listOf(
                        member("impl", role = "Implementer"),
                        member("rev", role = "Code reviewer"),
                    ),
                    gateway = fake,
                )
            val outcome = engine.submitUserMessage("@impl go")
            assertEquals(RoomStopReason.COMPLETED, outcome.reason)
            assertEquals(listOf("impl", "rev"), fake.requests.map { it.member.mentionSlug })
        }

    @Test
    fun `same member repeating same normalized reply stops as duplicate loop`() =
        runTest {
            val fake =
                gateway(
                    "a" to
                        listOf(
                            RoomTurnResult.Reply("@b same answer"),
                            RoomTurnResult.Reply("@B SAME   ANSWER"),
                        ),
                    "b" to listOf(RoomTurnResult.Reply("@a go again")),
                )
            val engine = RoomEngine(listOf(member("a"), member("b")), gateway = fake)
            val outcome = engine.submitUserMessage("@a start")
            assertEquals(RoomStopReason.DUPLICATE, outcome.reason)
            assertEquals(3, outcome.turnsUsed)
            assertTrue(outcome.summary.contains("repeated the same reply"))
            assertTrue(engine.transcript().any { it.text.contains("not routing it again") })
        }

    @Test
    fun `external member never coordinates and its reply routes nothing`() =
        runTest {
            val fake =
                gateway(
                    "coord" to listOf(RoomTurnResult.Reply("coordinating")),
                    "ext" to listOf(RoomTurnResult.Reply("@impl do it [FINAL]")),
                    "impl" to listOf(RoomTurnResult.Reply("implemented")),
                )
            val engine =
                RoomEngine(
                    listOf(
                        member("ext", leader = true, toolId = "external:muse", role = "Coordinator"),
                        member("coord", role = "Coordinator"),
                        member("impl", role = "Implementer"),
                    ),
                    gateway = fake,
                )
            // No mention goes to the real coordinator, not the external leader.
            assertEquals(RoomStopReason.COMPLETED, engine.submitUserMessage("hello room").reason)
            // External speech is data: its mention and [FINAL] route nothing.
            assertEquals(RoomStopReason.COMPLETED, engine.submitUserMessage("@ext what do you think").reason)
            assertEquals(listOf("coord", "ext"), fake.requests.map { it.member.mentionSlug })
        }

    @Test
    fun `role prompt is injected into the member packet`() {
        val reviewer = member("rev", role = "مراجع واجهات")
        val packet =
            RoomContextBuilder.build(
                member = reviewer,
                roomSummary = "",
                delta = emptyList(),
                membersById = mapOf(reviewer.id to reviewer),
                taskText = "review the screen",
                kind = HandoffKind.ASK,
                charBudget = 6_000,
            )
        assertTrue(packet.contains("Role instructions: UI reviewer:"))
        assertTrue(packet.contains("RTL"))

        val freeText = member("owner", role = "صاحب الموقع")
        val freePacket =
            RoomContextBuilder.build(
                member = freeText,
                roomSummary = "",
                delta = emptyList(),
                membersById = mapOf(freeText.id to freeText),
                taskText = "hello",
                kind = HandoffKind.ASK,
                charBudget = 6_000,
            )
        assertFalse(freePacket.contains("Role instructions:"))
    }

    @Test
    fun `coordinator directing two members runs both before ending`() =
        runTest {
            val fake =
                gateway(
                    "coord" to
                        listOf(
                            RoomTurnResult.Reply("@a @b اشتغلوا"),
                            RoomTurnResult.Reply("تمام، انتهى"),
                        ),
                    "a" to listOf(RoomTurnResult.Reply("a done")),
                    "b" to listOf(RoomTurnResult.Reply("b done")),
                )
            val engine =
                RoomEngine(
                    listOf(
                        member("coord", role = "coordinator"),
                        member("a", role = "implementer"),
                        member("b", role = "code-reviewer"),
                    ),
                    gateway = fake,
                )
            val outcome = engine.submitUserMessage("@coord وزّع")
            assertEquals(RoomStopReason.COMPLETED, outcome.reason)
            // Both directed members run, then one inspection ends the
            // cycle; the waiting member never runs after "done", and no
            // second inspection turn follows the end.
            assertEquals(
                listOf("coord", "a", "b", "coord"),
                fake.requests.map { it.member.mentionSlug },
            )
        }

    @Test
    fun `external second directed member returns to coordinator`() =
        runTest {
            val fake =
                gateway(
                    "coord" to
                        listOf(
                            RoomTurnResult.Reply("@a @ext اشتغلوا"),
                            RoomTurnResult.Reply("تمام، انتهى"),
                        ),
                    "a" to listOf(RoomTurnResult.Reply("a done")),
                    "ext" to listOf(RoomTurnResult.Reply("ext done")),
                )
            val engine =
                RoomEngine(
                    listOf(
                        member("coord", role = "coordinator"),
                        member("a", role = "implementer"),
                        member("ext", toolId = "external:muse", role = "reviewer"),
                    ),
                    gateway = fake,
                )
            val outcome = engine.submitUserMessage("@coord وزّع")
            assertEquals(RoomStopReason.COMPLETED, outcome.reason)
            assertEquals(
                listOf("coord", "a", "ext", "coord"),
                fake.requests.map { it.member.mentionSlug },
            )
        }

    @Test
    fun `external first directed member does not jump the waiting member`() =
        runTest {
            val fake =
                gateway(
                    "coord" to
                        listOf(
                            RoomTurnResult.Reply("@ext @a اشتغلوا"),
                            RoomTurnResult.Reply("تمام، انتهى"),
                        ),
                    "ext" to listOf(RoomTurnResult.Reply("ext done")),
                    "a" to listOf(RoomTurnResult.Reply("a done")),
                )
            val engine =
                RoomEngine(
                    listOf(
                        member("coord", role = "coordinator"),
                        member("ext", toolId = "external:muse", role = "reviewer"),
                        member("a", role = "implementer"),
                    ),
                    gateway = fake,
                )
            val outcome = engine.submitUserMessage("@coord وزّع")
            assertEquals(RoomStopReason.COMPLETED, outcome.reason)
            assertEquals(
                listOf("coord", "ext", "a", "coord"),
                fake.requests.map { it.member.mentionSlug },
            )
        }

    @Test
    fun `coordinator directing two members then a third runs the third once`() =
        runTest {
            val fake =
                gateway(
                    "coord" to
                        listOf(
                            RoomTurnResult.Reply("@a @b اشتغلوا"),
                            RoomTurnResult.Reply("@c أكمل"),
                            RoomTurnResult.Reply("تمام، انتهى"),
                        ),
                    "a" to listOf(RoomTurnResult.Reply("a done")),
                    "b" to listOf(RoomTurnResult.Reply("b done")),
                    "c" to listOf(RoomTurnResult.Reply("c done")),
                )
            val engine =
                RoomEngine(
                    listOf(
                        member("coord", role = "coordinator"),
                        member("a", role = "implementer"),
                        member("b", role = "code-reviewer"),
                        member("c", role = "ui-reviewer"),
                    ),
                    gateway = fake,
                )
            val outcome = engine.submitUserMessage("@coord وزّع")
            assertEquals(RoomStopReason.COMPLETED, outcome.reason)
            // One merged inspection of both replies directs c exactly
            // once: no stale second inspection cancels, drops, or
            // repeats that directing.
            assertEquals(
                listOf("coord", "a", "b", "coord", "c", "coord"),
                fake.requests.map { it.member.mentionSlug },
            )
            assertEquals(1, fake.requests.count { it.member.mentionSlug == "c" })
        }

    @Test
    fun `coordinator directing two external members then a third runs the third once`() =
        runTest {
            val fake =
                gateway(
                    "coord" to
                        listOf(
                            RoomTurnResult.Reply("@ext1 @ext2 اشتغلوا"),
                            RoomTurnResult.Reply("@c أكمل"),
                            RoomTurnResult.Reply("تمام، انتهى"),
                        ),
                    "ext1" to listOf(RoomTurnResult.Reply("ext1 done")),
                    "ext2" to listOf(RoomTurnResult.Reply("ext2 done")),
                    "c" to listOf(RoomTurnResult.Reply("c done")),
                )
            val engine =
                RoomEngine(
                    listOf(
                        member("coord", role = "coordinator"),
                        member("ext1", toolId = "external:muse", role = "reviewer"),
                        member("ext2", toolId = "external:claude", role = "reviewer"),
                        member("c", role = "implementer"),
                    ),
                    gateway = fake,
                )
            val outcome = engine.submitUserMessage("@coord وزّع")
            assertEquals(RoomStopReason.COMPLETED, outcome.reason)
            assertEquals(
                listOf("coord", "ext1", "ext2", "coord", "c", "coord"),
                fake.requests.map { it.member.mentionSlug },
            )
            assertEquals(1, fake.requests.count { it.member.mentionSlug == "c" })
        }

    @Test
    fun `all mention stays read only through coordinator directing`() =
        runTest {
            val fake =
                gateway(
                    "coord" to
                        listOf(
                            RoomTurnResult.Reply("@impl نفّذ"),
                            RoomTurnResult.Reply("تمام، انتهى"),
                        ),
                    "impl" to listOf(RoomTurnResult.Reply("نفذت")),
                )
            val engine =
                RoomEngine(
                    listOf(
                        member("coord", role = "coordinator"),
                        member("impl", role = "implementer"),
                    ),
                    gateway = fake,
                )
            val outcome = engine.submitUserMessage("@all راجعوا")
            assertEquals(RoomStopReason.COMPLETED, outcome.reason)
            assertTrue(fake.requests.isNotEmpty())
            assertTrue(
                "every turn of an @all chain stays read-only",
                fake.requests.all { it.readOnly },
            )
        }

    @Test
    fun `repeated final reply is not a loop`() =
        runTest {
            val fake =
                gateway(
                    "a" to
                        listOf(
                            RoomTurnResult.Reply("done"),
                            RoomTurnResult.Reply("done"),
                        ),
                    "b" to listOf(RoomTurnResult.Reply("@a again")),
                )
            val engine = RoomEngine(listOf(member("a"), member("b")), gateway = fake)
            val outcome = engine.submitUserMessage("@a @b check")
            assertEquals(RoomStopReason.COMPLETED, outcome.reason)
            assertEquals(listOf("a", "b", "a"), fake.requests.map { it.member.mentionSlug })
        }

    @Test
    fun `repeated routing reply drops only that routing not the queue`() =
        runTest {
            val fake =
                gateway(
                    "a" to
                        listOf(
                            RoomTurnResult.Reply("@b same answer"),
                            RoomTurnResult.Reply("@b same answer"),
                        ),
                    "b" to listOf(RoomTurnResult.Reply("@a @e go")),
                    "c" to listOf(RoomTurnResult.Reply("c done")),
                    "e" to listOf(RoomTurnResult.Reply("e done")),
                )
            val engine =
                RoomEngine(
                    listOf(member("a"), member("b"), member("c"), member("e")),
                    gateway = fake,
                )
            val outcome = engine.submitUserMessage("@a @c start")
            // a's repeat is not routed again, but e, already queued, runs.
            assertEquals(RoomStopReason.DUPLICATE, outcome.reason)
            assertEquals(
                listOf("a", "c", "b", "a", "e"),
                fake.requests.map { it.member.mentionSlug },
            )
        }
}
