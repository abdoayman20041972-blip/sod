package com.yugahashimoto.andcode.feature.room

import com.yugahashimoto.andcode.data.room.RunEntity
import com.yugahashimoto.andcode.runtime.RateLimitGroup
import com.yugahashimoto.andcode.runtime.RateLimitWindow
import com.yugahashimoto.andcode.runtime.SubscriptionRateLimit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Phase 5d pure logic: double-send lock, room deep links, quota freshness. */
class RoomPhase5dTest {
    @Test
    fun `identical submission is claimed once in flight and inside the window`() {
        var now = 1_000L
        val guard = RoomSubmissionGuard(windowMillis = 10_000L, clock = { now })
        val fingerprint = RoomFingerprints.submission("room-1", "@منفذ أكمل")

        assertTrue(guard.tryClaim("room-1", fingerprint))
        // Double tap while the first submission is in flight.
        assertFalse(guard.tryClaim("room-1", fingerprint))
        guard.release("room-1", fingerprint)
        // Finished, but the same message again inside the window is a duplicate.
        now += 5_000L
        assertFalse(guard.tryClaim("room-1", fingerprint))
        // After the window the owner may genuinely repeat the message.
        now += 6_000L
        assertTrue(guard.tryClaim("room-1", fingerprint))
    }

    @Test
    fun `different message or different room is never blocked`() {
        val guard = RoomSubmissionGuard(clock = { 1_000L })
        val first = RoomFingerprints.submission("room-1", "hello")
        assertTrue(guard.tryClaim("room-1", first))
        assertTrue(guard.tryClaim("room-1", RoomFingerprints.submission("room-1", "hello again")))
        assertTrue(guard.tryClaim("room-2", first))
        // Whitespace-only differences are the same message.
        assertEquals(first, RoomFingerprints.submission("room-1", "  hello\n"))
    }

    @Test
    fun `resume dedup key claims once regardless of follow-up text`() {
        val guard = RoomSubmissionGuard(clock = { 1_000L })
        val key = RoomFingerprints.key("resume:run-1")
        assertTrue(guard.tryClaim("room-1", key))
        assertFalse(guard.tryClaim("room-1", key))
        assertTrue(guard.tryClaim("room-1", RoomFingerprints.key("resume:run-2")))
    }

    @Test
    fun `room deep link parses exactly one room id`() {
        val roomId = "123e4567-e89b-12d3-a456-426614174000"
        assertEquals(roomId, RoomDeepLink.parse(RoomDeepLink.uri(roomId)))
        assertEquals(roomId, RoomDeepLink.parse("sod://room/$roomId"))
        assertNull(RoomDeepLink.parse("sod://room/"))
        assertNull(RoomDeepLink.parse("sod://room/$roomId/extra"))
        assertNull(RoomDeepLink.parse("sod://room/$roomId?send=1"))
        assertNull(RoomDeepLink.parse("sod://chat/$roomId"))
        assertNull(RoomDeepLink.parse("https://room/$roomId"))
        assertNull(RoomDeepLink.parse(null))
        assertNull(RoomDeepLink.parse(""))
    }

    @Test
    fun `quota freshness comes from the snapshot, else the check, else unknown`() {
        val runs =
            listOf(
                RunEntity(
                    id = "run-1",
                    roomId = "room-1",
                    memberId = "member-1",
                    state = RuntimeRoomAgentGateway.RUN_COMPLETED,
                    startedAtMillis = 1L,
                ),
            )
        val snapshot =
            SubscriptionRateLimit(
                groups =
                    listOf(
                        RateLimitGroup(
                            id = "primary",
                            fiveHour = RateLimitWindow(usedPercent = 40f, resetsAtEpochSeconds = 99L),
                        ),
                    ),
                updatedAtMs = 5_000L,
            )

        val reported =
            RoomUsage.summarize(
                "member-1",
                null,
                runs,
                snapshot,
                quotaCheckedAtMillis = 9_000L,
                accountProfileId = "acct-1",
                toolId = "codex",
                quotaAccountProfileId = "acct-1",
            )
        assertEquals(40f, reported.quotaUsedPercent)
        assertEquals(99L, reported.quotaResetsAtEpochSeconds)
        // The snapshot's own time wins over the later check: no false freshness.
        assertEquals(5_000L, reported.quotaUpdatedAtMillis)

        val notReported =
            RoomUsage.summarize(
                "member-1",
                null,
                runs,
                null,
                quotaCheckedAtMillis = 9_000L,
                accountProfileId = "acct-1",
                toolId = "codex",
                quotaAccountProfileId = "acct-1",
            )
        assertNull(notReported.quotaUsedPercent)
        assertEquals(9_000L, notReported.quotaUpdatedAtMillis)

        val unknown = RoomUsage.summarize("member-1", null, runs, null)
        assertNull(unknown.quotaUsedPercent)
        assertNull(unknown.quotaUpdatedAtMillis)
    }
}
