package com.yugahashimoto.andcode.feature.room.vault

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AccountVaultTest {
    private fun meta(
        verifiedAt: Long? = null,
        generation: Long = 1,
    ) = VaultEntryMeta(
        memberId = "m1",
        providerId = "claude",
        kind = CredentialKind.WEB_COOKIE,
        capturedAtMillis = 1_000L,
        lastVerifiedAtMillis = verifiedAt,
        generation = generation,
    )

    @Test
    fun failureClassesMapToDistinctOwnerStates() {
        assertEquals(MemberHealthState.SIGNED_OUT, healthStateFor(FailureClass.SESSION_EXPIRED))
        assertEquals(MemberHealthState.NEEDS_YOU, healthStateFor(FailureClass.HUMAN_CHALLENGE))
        assertEquals(MemberHealthState.PAUSED, healthStateFor(FailureClass.RATE_LIMITED))
        assertEquals(MemberHealthState.NOT_RESPONDING, healthStateFor(FailureClass.NETWORK))
        assertEquals(MemberHealthState.PAUSED, healthStateFor(FailureClass.BLOCKED))
    }

    @Test
    fun noAutoRetryAfterChallengeLimitOrBlock() {
        assertFalse(mayAutoRetry(FailureClass.HUMAN_CHALLENGE))
        assertFalse(mayAutoRetry(FailureClass.RATE_LIMITED))
        assertFalse(mayAutoRetry(FailureClass.BLOCKED))
        assertTrue(mayAutoRetry(FailureClass.NETWORK))
        assertTrue(mayRenewSilently(FailureClass.SESSION_EXPIRED))
        assertFalse(mayRenewSilently(FailureClass.HUMAN_CHALLENGE))
    }

    @Test
    fun readinessRequiresRecentRealRoundTrip() {
        val now = 100_000_000L
        assertFalse(ReadinessGate.isReady(null, now))
        assertFalse(ReadinessGate.isReady(meta(verifiedAt = null), now))
        assertTrue(ReadinessGate.isReady(meta(verifiedAt = now - 1_000L), now))
        assertFalse(
            ReadinessGate.isReady(
                meta(verifiedAt = now - ReadinessGate.DEFAULT_MAX_AGE_MILLIS - 1L),
                now,
            ),
        )
        assertEquals(MemberHealthState.PREPARING, ReadinessGate.idleState(null, now))
        assertEquals(MemberHealthState.READY, ReadinessGate.idleState(meta(verifiedAt = now), now))
        assertEquals(
            MemberHealthState.PAUSED,
            ReadinessGate.idleState(meta(verifiedAt = now), now, enabled = false),
        )
    }

    @Test
    fun singleFlightRenewalAdmitsOneRenewalPerMember() {
        val guard = SingleFlightRenewal()
        assertTrue(guard.tryBegin("m1"))
        assertFalse(guard.tryBegin("m1"))
        assertTrue(guard.tryBegin("m2"))
        guard.finish("m1")
        assertTrue(guard.tryBegin("m1"))
    }

    @Test
    fun staleGenerationNeverOverwritesRotatedCredential() {
        assertTrue(acceptsGeneration(null, meta(generation = 1)))
        assertTrue(acceptsGeneration(meta(generation = 2), meta(generation = 3)))
        assertFalse(acceptsGeneration(meta(generation = 3), meta(generation = 3)))
        assertFalse(acceptsGeneration(meta(generation = 3), meta(generation = 2)))
    }

    @Test
    fun noPasswordStoredByDefault() {
        assertFalse(meta().silentResignInOptIn)
    }
}
