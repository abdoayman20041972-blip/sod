package com.yugahashimoto.andcode.feature.room

import com.yugahashimoto.andcode.data.room.AccountProfileEntity
import com.yugahashimoto.andcode.data.room.RunEntity
import com.yugahashimoto.andcode.runtime.RateLimitGroup
import com.yugahashimoto.andcode.runtime.RateLimitWindow
import com.yugahashimoto.andcode.runtime.SubscriptionRateLimit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Phase 10: five members of the same tool and model in one room, each on
 * its own account. Identity is (memberId, accountProfileId, toolId); one
 * member's exhaustion or failure never rotates work onto another account,
 * never shows another account's quota, and never resumes another
 * account's session.
 */
class RoomPhase10Test {
    private fun member(
        index: Int,
        toolId: String = "codex",
        modelId: String = "gpt-test",
    ) = RoomMember(
        id = "member-$index",
        displayName = "Member $index",
        mentionSlug = "m$index",
        role = "role $index",
        accountProfileId = "acct-$index",
        toolId = toolId,
        providerId = "openai",
        modelId = modelId,
    )

    private fun profile(member: RoomMember) =
        AccountProfileEntity(
            id = member.accountProfileId,
            displayName = member.accountProfileId,
            toolId = member.toolId,
            configDirRef = "home:${member.toolId}:${member.accountProfileId}",
            sourceLabel = "test",
        )

    private class RecordingGateway(
        private val results: Map<String, RoomTurnResult>,
    ) : RoomAgentGateway {
        val requests = mutableListOf<RoomTurnRequest>()

        override suspend fun runTurn(request: RoomTurnRequest): RoomTurnResult {
            requests += request
            return results[request.member.id]
                ?: RoomTurnResult.Reply("done ${request.member.mentionSlug}")
        }
    }

    @Test
    fun `five members same tool and model run as five identities`() =
        runTest {
            val members = (1..5).map { member(it) }
            assertNull(rosterProblem(members))
            val gateway = RecordingGateway(emptyMap())
            val engine =
                RoomEngine(
                    members,
                    policy = RoomPolicy(maxTurnsPerUserMessage = 10),
                    gateway = gateway,
                )
            val outcome = engine.submitUserMessage("@m1 @m2 @m3 @m4 @m5 go")
            assertEquals(RoomStopReason.COMPLETED, outcome.reason)
            assertEquals(5, gateway.requests.size)
            // Same tool, same model — five distinct identities and accounts.
            assertEquals(
                (1..5).map { MemberIdentity("member-$it", "acct-$it", "codex") },
                gateway.requests.map { it.member.identity },
            )
            assertTrue(gateway.requests.all { it.member.modelId == "gpt-test" })
        }

    @Test
    fun `mention case resolves to the one canonical member`() {
        val parsed = MentionParser.parse("@M3 hi", setOf("m1", "m2", "m3", "m4", "m5"))
        assertEquals(listOf("m3"), parsed.mentions.map { it.slug })
        assertTrue(parsed.unknownSlugs.isEmpty())
        // Slugs that differ only by case are one member too many.
        val clash =
            listOf(member(1), member(2).copy(mentionSlug = "M1"))
        assertTrue(rosterProblem(clash) != null)
    }

    @Test
    fun `exhausted member fails alone and nothing rotates to another account`() =
        runTest {
            val members = (1..5).map { member(it) }
            val gateway =
                RecordingGateway(
                    mapOf(
                        "member-3" to
                            RoomTurnResult.Failure("quota exhausted for this account"),
                    ),
                )
            val engine =
                RoomEngine(
                    members,
                    policy = RoomPolicy(maxTurnsPerUserMessage = 10),
                    gateway = gateway,
                )
            val outcome = engine.submitUserMessage("@الكل go")
            assertEquals(RoomStopReason.COMPLETED, outcome.reason)
            // Every member ran exactly once, under its own account: the
            // exhausted member was not retried on a sibling's account and
            // no sibling ran twice to cover for it.
            assertEquals(
                listOf("acct-1", "acct-2", "acct-3", "acct-4", "acct-5"),
                gateway.requests.map { it.member.accountProfileId },
            )
            assertTrue(
                engine.transcript().any { it.text.contains("@m3 failed") },
            )
        }

    @Test
    fun `quota snapshot is shown only to the active account's member`() {
        val members = (1..5).map { member(it) }
        val snapshot =
            SubscriptionRateLimit(
                groups =
                    listOf(
                        RateLimitGroup(
                            id = "codex",
                            fiveHour = RateLimitWindow(usedPercent = 80f),
                        ),
                    ),
                updatedAtMs = 7_000L,
            )
        // The tool is signed in as acct-2: only m2 may see that quota.
        members.forEach { candidate ->
            assertEquals(
                candidate.id == "member-2",
                quotaBelongsToMember(candidate, profile(candidate), activeAccountId = "acct-2"),
            )
        }
        val runs =
            members.map { owner ->
                RunEntity(
                    id = "run-${owner.id}",
                    roomId = "room-1",
                    memberId = owner.id,
                    state = RuntimeRoomAgentGateway.RUN_COMPLETED,
                    startedAtMillis = 1L,
                    accountProfileId = owner.accountProfileId,
                    toolId = owner.toolId,
                )
            }
        val ownerUsage =
            RoomUsage.summarize(
                memberId = "member-2",
                modelId = "gpt-test",
                runs = runs,
                rateLimits = snapshot,
                accountProfileId = "acct-2",
                toolId = "codex",
                quotaAccountProfileId = "acct-2",
            )
        assertEquals(80f, ownerUsage.quotaUsedPercent)
        assertEquals(1, ownerUsage.turns)
        // The same snapshot attributed to a different account shows nothing.
        val siblingUsage =
            RoomUsage.summarize(
                memberId = "member-3",
                modelId = "gpt-test",
                runs = runs,
                rateLimits = snapshot,
                quotaCheckedAtMillis = 9_000L,
                accountProfileId = "acct-3",
                toolId = "codex",
                quotaAccountProfileId = "acct-2",
            )
        assertNull(siblingUsage.quotaUsedPercent)
        assertNull(siblingUsage.quotaUpdatedAtMillis)
        assertEquals(1, siblingUsage.turns)
    }

    @Test
    fun `session fingerprint binds member account tool runtime and session`() {
        val first = member(1)
        val second = member(2)
        val fingerprint =
            RoomFingerprints.session(first.identity, "runtime-codex", "session-1")
        // Same session id under a sibling account is a different binding.
        assertNotEquals(
            fingerprint,
            RoomFingerprints.session(second.identity, "runtime-codex", "session-1"),
        )
        // Same member after an account-profile change is a different binding.
        assertNotEquals(
            fingerprint,
            RoomFingerprints.session(
                first.copy(accountProfileId = "acct-9").identity,
                "runtime-codex",
                "session-1",
            ),
        )
        assertEquals(
            fingerprint,
            RoomFingerprints.session(first.identity, "runtime-codex", "session-1"),
        )
        // Turn fingerprints are identity-bound the same way.
        assertNotEquals(
            RoomFingerprints.turn("room-1", first.identity, "packet"),
            RoomFingerprints.turn("room-1", second.identity, "packet"),
        )
    }

    @Test
    fun `resolved account never substitutes another profile's home`() {
        val owner = member(1)
        assertEquals("acct-1", resolvedAccountId(profile(owner), owner))
        // Deleted profile, another tool's profile, and a ref naming a
        // sibling's home all resolve to nothing — never to the active one.
        assertNull(resolvedAccountId(null, owner))
        assertNull(
            resolvedAccountId(profile(owner).copy(toolId = "opencode"), owner),
        )
        assertNull(
            resolvedAccountId(
                profile(owner).copy(configDirRef = "home:codex:acct-2"),
                owner,
            ),
        )
    }

    @Test
    fun `same tool turns queue instead of overlapping account switches`() =
        runTest {
            val gate = MemberTurnGate()
            val order = mutableListOf<String>()
            val firstEntered = CompletableDeferred<Unit>()
            val releaseFirst = CompletableDeferred<Unit>()
            val first =
                async {
                    gate.withTurn(member(1).identity) {
                        order += "m1-start"
                        firstEntered.complete(Unit)
                        releaseFirst.await()
                        order += "m1-end"
                    }
                }
            firstEntered.await()
            val second =
                async {
                    gate.withTurn(member(2).identity) {
                        order += "m2"
                    }
                }
            // m2 is queued behind m1's tool lock; it cannot switch the
            // account under m1's live turn.
            assertFalse(second.isCompleted)
            releaseFirst.complete(Unit)
            withTimeout(5_000) {
                first.await()
                second.await()
            }
            assertEquals(listOf("m1-start", "m1-end", "m2"), order)
        }

    @Test
    fun `manual members queue only on themselves`() =
        runTest {
            val gate = MemberTurnGate()
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val first =
                async {
                    gate.withTurn(member(1, toolId = "manual:muse").identity) {
                        entered.complete(Unit)
                        release.await()
                    }
                }
            entered.await()
            // A different manual member has no shared process to protect.
            val second =
                async {
                    gate.withTurn(member(2, toolId = "manual:muse").identity) { "ran" }
                }
            assertEquals("ran", withTimeout(5_000) { second.await() })
            release.complete(Unit)
            withTimeout(5_000) { first.await() }
        }

    @Test
    fun `five named accounts of one provider derive member names automatically`() {
        // Owner flow: pick the provider (OpenCode) at the top, then pick
        // one of five accounts he named himself. The member name is the
        // mention name, derived from the account name; nothing else to type.
        val accountNames = listOf("الأول", "الثاني", "الثالث", "الرابع", "الخامس")
        val taken = mutableListOf<String>()
        val setups =
            accountNames.mapIndexed { index, accountName ->
                val slug = suggestedSlugForAccountName(accountName, taken)!!
                taken += slug
                withAutoNames(
                    MemberSetup(
                        memberName = "",
                        mentionSlug = slug,
                        role = "",
                        toolId = "opencode",
                        modelChoice = ModelChoice.AccountDefault,
                        profileChoice =
                            ProfileChoice.Existing(
                                profileId = "acct-${index + 1}",
                                displayName = accountName,
                                sourceLabel = "test",
                            ),
                    ),
                )
            }
        assertEquals(accountNames, setups.map { it.mentionSlug })
        assertEquals(accountNames, setups.map { it.memberName })
        assertEquals(accountNames, setups.map { it.role })
        assertTrue(setups.all { it.toolId == "opencode" })
        // Each member stays bound to the account explicitly picked for it.
        assertEquals(
            listOf("acct-1", "acct-2", "acct-3", "acct-4", "acct-5"),
            setups.map { (it.profileChoice as ProfileChoice.Existing).profileId },
        )
        // A second member from the same-named account gets a distinct slug,
        // never the same mention name as its sibling.
        assertEquals("الأول-2", suggestedSlugForAccountName("الأول", taken))
    }
}
