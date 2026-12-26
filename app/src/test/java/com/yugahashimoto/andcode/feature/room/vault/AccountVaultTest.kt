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
    fun noAutoRetryAfter401Or403ClassFailure() {
        // SESSION_EXPIRED is the 401/403 class: the request itself is
        // never resent automatically; only silent renewal may run, and
        // the member works again after a verifying round-trip.
        assertFalse(mayAutoRetry(FailureClass.SESSION_EXPIRED))
        assertFalse(mayAutoRetry(FailureClass.UNKNOWN))
    }

    @Test
    fun readinessRequiresRecentRealRoundTrip() {
        val now = 100_000_000L
        assertFalse(ReadinessGate.isReady(null, now, hasSecret = true))
        assertFalse(ReadinessGate.isReady(meta(verifiedAt = null), now, hasSecret = true))
        assertTrue(ReadinessGate.isReady(meta(verifiedAt = now - 1_000L), now, hasSecret = true))
        assertFalse(
            ReadinessGate.isReady(
                meta(verifiedAt = now - ReadinessGate.DEFAULT_MAX_AGE_MILLIS - 1L),
                now,
                hasSecret = true,
            ),
        )
        assertEquals(
            MemberHealthState.READY,
            ReadinessGate.idleState(meta(verifiedAt = now), now, hasSecret = true),
        )
        assertEquals(
            MemberHealthState.PAUSED,
            ReadinessGate.idleState(meta(verifiedAt = now), now, enabled = false, hasSecret = true),
        )
    }

    @Test
    fun readinessRequiresStoredSecret() {
        val now = 100_000_000L
        // Verified on paper but nothing stored behind it: never ready.
        assertFalse(ReadinessGate.isReady(meta(verifiedAt = now), now, hasSecret = false))
        assertEquals(
            MemberHealthState.PREPARING,
            ReadinessGate.idleState(meta(verifiedAt = now), now, hasSecret = false),
        )
    }

    @Test
    fun expiredCredentialIsSignedOutNotReady() {
        val now = 100_000_000L
        val expired = meta(verifiedAt = now - 1_000L).copy(expiresAtMillis = now - 1L)
        assertFalse(ReadinessGate.isReady(expired, now, hasSecret = true))
        assertEquals(
            MemberHealthState.SIGNED_OUT,
            ReadinessGate.idleState(expired, now, hasSecret = true),
        )
        val stillValid = meta(verifiedAt = now - 1_000L).copy(expiresAtMillis = now + 60_000L)
        assertTrue(ReadinessGate.isReady(stillValid, now, hasSecret = true))
    }

    @Test
    fun noMetaIsNeverReady() {
        val now = 100_000_000L
        // No vault entry means no captured credential and no round-trip
        // behind the word: preparing, never a false READY — even with a
        // stray secret flag, readiness needs metadata AND secret.
        assertEquals(MemberHealthState.PREPARING, ReadinessGate.idleState(null, now))
        assertEquals(MemberHealthState.PREPARING, ReadinessGate.idleState(null, now, hasSecret = true))
        assertEquals(MemberHealthState.PAUSED, ReadinessGate.idleState(null, now, enabled = false))
        assertEquals(MemberHealthState.PREPARING, ReadinessGate.idleState(meta(), now, hasSecret = false))
        assertEquals(MemberHealthState.PREPARING, ReadinessGate.idleState(meta(), now, hasSecret = true))
        // The full health resolution agrees: no meta, no secret, not ready.
        assertEquals(
            MemberHealthState.PREPARING,
            resolveMemberHealth(
                enabled = true,
                needsYouFailure = null,
                working = false,
                meta = null,
                hasSecret = false,
                vaultUnreadable = false,
                nowMillis = now,
            ),
        )
    }

    @Test
    fun vaultIdentityFollowsTheMemberTool() {
        assertEquals(VaultIdentity("glm", CredentialKind.API_KEY), vaultIdentityForMember("glm-api"))
        assertEquals(VaultIdentity("deepseek", CredentialKind.WEBVIEW_ONLY), vaultIdentityForMember("web:deepseek"))
        assertEquals(VaultIdentity("qwen", CredentialKind.WEB_COOKIE), vaultIdentityForMember("bridge:qwen"))
        assertEquals(VaultIdentity("muse", CredentialKind.MUSED_HOME), vaultIdentityForMember("external:muse"))
        assertEquals(
            VaultIdentity("instinct", CredentialKind.MTPROTO_SESSION),
            vaultIdentityForMember("external:instinct"),
        )
        assertEquals(VaultIdentity("openai", CredentialKind.OAUTH_CLI), vaultIdentityForMember("codex"))
        assertEquals(VaultIdentity("openai", CredentialKind.OAUTH_CLI), vaultIdentityForMember("acp:codex"))
        assertEquals(VaultIdentity("claude-code", CredentialKind.OAUTH_CLI), vaultIdentityForMember("claude-code"))
        assertEquals(
            VaultIdentity("zhipu", CredentialKind.OAUTH_CLI),
            vaultIdentityForMember("opencode", providerId = "zhipu"),
        )
        // Manual members hold no vault credential: a pasted reply can
        // never stamp anything, and neither can an unknown tool or an
        // any-provider tool with no provider chosen.
        assertEquals(null, vaultIdentityForMember("manual:claude"))
        assertEquals(null, vaultIdentityForMember("something-else"))
        assertEquals(null, vaultIdentityForMember("opencode"))
        assertEquals(null, vaultIdentityForMember("opencode", providerId = " "))
    }

    @Test
    fun identityMatchNeedsProviderAndKindBoth() {
        val entry = meta().copy(providerId = "deepseek", kind = CredentialKind.WEB_COOKIE)
        assertTrue(entry.matchesIdentity(VaultIdentity("deepseek", CredentialKind.WEB_COOKIE)))
        assertFalse(entry.matchesIdentity(VaultIdentity("qwen", CredentialKind.WEB_COOKIE)))
        assertFalse(entry.matchesIdentity(VaultIdentity("deepseek", CredentialKind.WEBVIEW_ONLY)))
    }

    @Test
    fun needsYouExpiresAfterTtl() {
        val item =
            NeedsYouItem(
                memberId = "m1",
                memberName = "Member",
                failure = FailureClass.RATE_LIMITED,
                whatHappened = "limited",
                afterYouFinish = "queued send",
                createdAtMillis = 1_000_000L,
            )
        assertFalse(isNeedsYouExpired(item, 1_000_000L + NEEDS_YOU_TTL_MILLIS))
        assertTrue(isNeedsYouExpired(item, 1_000_001L + NEEDS_YOU_TTL_MILLIS))
        assertTrue(isNeedsYouExpired(item, 999_999L))
    }

    @Test
    fun finishYourselfOnlyWhenOwnerCanFinish() {
        assertTrue(needsYouActionable(FailureClass.SESSION_EXPIRED))
        assertTrue(needsYouActionable(FailureClass.HUMAN_CHALLENGE))
        assertFalse(needsYouActionable(FailureClass.RATE_LIMITED))
        assertFalse(needsYouActionable(FailureClass.BLOCKED))
        assertFalse(needsYouActionable(FailureClass.NETWORK))
        assertFalse(needsYouActionable(FailureClass.UNKNOWN))
    }

    @Test
    fun workingIsMatchedByMemberIdNotSlug() {
        // Same slug in two rooms, different members: only the working
        // member id counts, and only in its room when one is named.
        val working = listOf("room-a" to "member-1")
        assertTrue(isMemberWorking(working, "member-1", "room-a"))
        assertTrue(isMemberWorking(working, "member-1"))
        assertFalse(isMemberWorking(working, "member-2", "room-a"))
        assertFalse(isMemberWorking(working, "member-1", "room-b"))
    }

    @Test
    fun disabledMemberIsPausedWhateverStaleItemItCarries() {
        val now = 100_000_000L
        assertEquals(
            MemberHealthState.PAUSED,
            resolveMemberHealth(
                enabled = false,
                needsYouFailure = FailureClass.HUMAN_CHALLENGE,
                working = true,
                meta = meta(verifiedAt = now),
                hasSecret = true,
                vaultUnreadable = false,
                nowMillis = now,
            ),
        )
    }

    @Test
    fun corruptOrDegradedVaultIsNotRespondingNeverReady() {
        val now = 100_000_000L
        assertEquals(
            MemberHealthState.NOT_RESPONDING,
            resolveMemberHealth(
                enabled = true,
                needsYouFailure = null,
                working = false,
                meta = null,
                hasSecret = false,
                vaultUnreadable = true,
                nowMillis = now,
            ),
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
