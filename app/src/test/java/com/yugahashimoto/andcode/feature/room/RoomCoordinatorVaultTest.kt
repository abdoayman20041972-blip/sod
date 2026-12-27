package com.yugahashimoto.andcode.feature.room

import com.yugahashimoto.andcode.data.room.AccountVaultStore
import com.yugahashimoto.andcode.data.room.VaultEntryState
import com.yugahashimoto.andcode.data.security.InMemorySharedPreferences
import com.yugahashimoto.andcode.feature.room.bridge.ExternalCleanupTarget
import com.yugahashimoto.andcode.feature.room.vault.CredentialKind
import com.yugahashimoto.andcode.feature.room.vault.FailureClass
import com.yugahashimoto.andcode.feature.room.vault.NeedsYouItem
import com.yugahashimoto.andcode.feature.room.vault.VaultEntryMeta
import com.yugahashimoto.andcode.feature.room.vault.VaultIdentity
import com.yugahashimoto.andcode.feature.room.vault.vaultIdentityForMember
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption

/**
 * Live vault wiring in the coordinator: a reply stamps verification
 * only under the replying member's own identity, the GLM key is
 * captured and resolved per member with the legacy profile key as a
 * read-only fallback, and cleanup on member/room deletion removes
 * vault secrets and external session homes (orphans pruned, other
 * rooms' members untouched) — a failed wipe, vault removal included,
 * is an explicit failure with the row kept for retry, never a false
 * success.
 */
class RoomCoordinatorVaultTest {
    private val vault = AccountVaultStore(InMemorySharedPreferences())

    private fun save(memberId: String) {
        assertTrue(
            vault.saveCredential(
                VaultEntryMeta(
                    memberId = memberId,
                    providerId = "deepseek",
                    kind = CredentialKind.WEB_COOKIE,
                    capturedAtMillis = 1_000L,
                ),
                "secret-$memberId",
            ),
        )
    }

    @Test
    fun deletingRoomRemovesItsMembersSecretsAndPrunesOrphans() =
        runBlocking {
            save("room-member-1")
            save("room-member-2")
            save("other-room-member")
            save("orphan-from-old-deletion")
            val order = mutableListOf<String>()

            val cleaned =
                deleteRoomAndVault(
                    members = {
                        order += "read-members"
                        listOf(
                            ExternalCleanupTarget("room-member-1", "profile-1"),
                            ExternalCleanupTarget("room-member-2", "profile-2"),
                        )
                    },
                    deleteRoom = { order += "delete-room" },
                    remainingMemberIds = { setOf("other-room-member") },
                    vault = vault,
                    wipeMemberHome = {
                        order += "wipe-${it.profileId}"
                        true
                    },
                )

            assertTrue(cleaned)

            // Ids are read before the rows go, or there would be no way
            // to know whose secrets to remove.
            assertEquals(listOf("read-members", "wipe-profile-1", "wipe-profile-2", "delete-room"), order)
            assertNull(vault.secretFor("room-member-1"))
            assertNull(vault.secretFor("room-member-2"))
            assertNull(vault.secretFor("orphan-from-old-deletion"))
            assertEquals("secret-other-room-member", vault.secretFor("other-room-member"))
            assertEquals(setOf("other-room-member"), vault.memberIds())
        }

    @Test
    fun failedHomeWipeKeepsRoomAndReportsFailure() =
        runBlocking {
            save("room-member-1")
            var roomDeleted = false

            val cleaned =
                deleteRoomAndVault(
                    members = { listOf(ExternalCleanupTarget("room-member-1", "profile-1")) },
                    deleteRoom = { roomDeleted = true },
                    remainingMemberIds = { emptySet() },
                    vault = vault,
                    wipeMemberHome = { false },
                )

            assertFalse("a failed wipe must not report success", cleaned)
            assertFalse("the room row stays so deletion can be retried", roomDeleted)
        }

    @Test
    fun deletingMemberWipesBeforeRowAndFailedWipeKeepsMember() =
        runBlocking {
            save("member-1")
            val order = mutableListOf<String>()
            val target = ExternalCleanupTarget("member-1", "profile-1")

            val failed =
                deleteMemberAndCleanup(
                    vault = vault,
                    target = target,
                    wipeMemberHome = {
                        order += "wipe-${it.profileId}"
                        false
                    },
                    deleteMemberRow = { order += "delete-row" },
                    remainingMemberIds = { emptySet() },
                )
            assertFalse(failed)
            assertEquals(listOf("wipe-profile-1"), order)

            val deleted =
                deleteMemberAndCleanup(
                    vault = vault,
                    target = target,
                    wipeMemberHome = {
                        order += "wipe-${it.profileId}"
                        true
                    },
                    deleteMemberRow = { order += "delete-row" },
                    remainingMemberIds = { emptySet() },
                )
            assertTrue(deleted)
            assertEquals(listOf("wipe-profile-1", "wipe-profile-1", "delete-row"), order)
            assertNull(vault.secretFor("member-1"))
        }

    private fun member(
        id: String,
        toolId: String,
        providerId: String? = null,
        profileId: String = "profile-1",
    ): RoomMember =
        RoomMember(
            id = id,
            displayName = id,
            mentionSlug = id,
            role = "",
            accountProfileId = profileId,
            toolId = toolId,
            providerId = providerId,
        )

    private fun needsYou(memberId: String) {
        assertTrue(
            vault.saveNeedsYou(
                NeedsYouItem(
                    memberId = memberId,
                    memberName = memberId,
                    failure = FailureClass.SESSION_EXPIRED,
                    whatHappened = "signed out",
                    afterYouFinish = "queued send",
                    createdAtMillis = 1_500L,
                ),
            ),
        )
    }

    @Test
    fun replyStampsVerificationOnlyUnderTheMembersOwnIdentity() {
        // GLM member with a vault-captured key: its reply stamps and
        // clears the inbox item the reply disproved.
        val glm = member("glm-1", RoomTools.GLM_API_TOOL)
        assertTrue(captureGlmApiKey(vault, glm.id, glm.toolId, "key-1", nowMillis = 1_000L))
        needsYou(glm.id)
        assertTrue(verifyMemberReply(vault, glm, nowMillis = 2_000L))
        assertEquals(2_000L, vault.metaFor(glm.id)?.lastVerifiedAtMillis)
        assertNull(vault.needsYouFor(glm.id, nowMillis = 2_000L))

        // Same member id shape, entry pinned to another provider: the
        // reply must not stamp it, though the inbox still clears.
        save("web-1")
        needsYou("web-1")
        assertFalse(verifyMemberReply(vault, member("web-1", "web:qwen"), nowMillis = 2_000L))
        assertNull(vault.metaFor("web-1")?.lastVerifiedAtMillis)
        assertNull(vault.needsYouFor("web-1", nowMillis = 2_000L))

        // A manual member has no vault identity: a stale entry under its
        // id is never stamped by a hand-carried reply.
        save("manual-1")
        assertFalse(verifyMemberReply(vault, member("manual-1", "manual:claude"), nowMillis = 2_000L))
        assertNull(vault.metaFor("manual-1")?.lastVerifiedAtMillis)

        // No entry at all (manual, or a pre-vault GLM member on the
        // legacy profile key): nothing to stamp, inbox clears, success.
        needsYou("manual-2")
        assertTrue(verifyMemberReply(vault, member("manual-2", "manual:claude"), nowMillis = 2_000L))
        assertEquals(VaultEntryState.Absent, vault.entryState("manual-2"))
        assertTrue(
            verifyMemberReply(vault, member("glm-legacy", RoomTools.GLM_API_TOOL), nowMillis = 2_000L),
        )
        assertEquals(VaultEntryState.Absent, vault.entryState("glm-legacy"))

        // The any-provider tool stamps only under its own provider.
        assertTrue(
            vault.captureCredential(
                "oc-1",
                VaultIdentity("zhipu", CredentialKind.OAUTH_CLI),
                "secret-oc",
                nowMillis = 1_000L,
            ),
        )
        assertFalse(
            verifyMemberReply(vault, member("oc-1", "opencode", providerId = "other"), nowMillis = 2_000L),
        )
        assertNull(vault.metaFor("oc-1")?.lastVerifiedAtMillis)
        assertTrue(
            verifyMemberReply(vault, member("oc-1", "opencode", providerId = "zhipu"), nowMillis = 2_000L),
        )
        assertEquals(2_000L, vault.metaFor("oc-1")?.lastVerifiedAtMillis)
    }

    @Test
    fun glmKeyIsCapturedPerMemberAndLegacyKeyIsReadOnlyFallback() {
        val legacy = mapOf("profile-1" to "legacy-shared-key")
        val first = member("glm-a", RoomTools.GLM_API_TOOL)
        val second = member("glm-b", RoomTools.GLM_API_TOOL)

        // Two members sharing one profile each capture their own key
        // (trimmed); neither overwrites the other or the legacy key.
        assertTrue(captureGlmApiKey(vault, first.id, first.toolId, "  key-a  ", nowMillis = 1_000L))
        assertTrue(captureGlmApiKey(vault, second.id, second.toolId, "key-b", nowMillis = 1_000L))
        assertEquals("key-a", resolveGlmApiKey(vault, first) { legacy[it] })
        assertEquals("key-b", resolveGlmApiKey(vault, second) { legacy[it] })

        // A pre-vault member on the same profile still resolves the
        // legacy key; a member with neither vault nor legacy gets null.
        assertEquals(
            "legacy-shared-key",
            resolveGlmApiKey(vault, member("glm-c", RoomTools.GLM_API_TOOL)) { legacy[it] },
        )
        assertNull(
            resolveGlmApiKey(vault, member("glm-d", RoomTools.GLM_API_TOOL, profileId = "profile-2")) {
                legacy[it]
            },
        )

        // Blank keeps the saved key; a non-GLM setup captures nothing.
        assertTrue(captureGlmApiKey(vault, first.id, first.toolId, "  ", nowMillis = 2_000L))
        assertEquals("key-a", resolveGlmApiKey(vault, first) { legacy[it] })
        assertTrue(captureGlmApiKey(vault, "web-9", "web:glm", "key-x", nowMillis = 2_000L))
        assertEquals(VaultEntryState.Absent, vault.entryState("web-9"))

        // Once an entry exists the vault is the only source: an entry
        // pinned to another identity refuses the GLM capture and never
        // falls back to the legacy key.
        save("glm-stale")
        val stale = member("glm-stale", RoomTools.GLM_API_TOOL)
        assertFalse(captureGlmApiKey(vault, stale.id, stale.toolId, "key-new", nowMillis = 2_000L))
        assertNull(resolveGlmApiKey(vault, stale) { legacy[it] })

        // A non-GLM member never receives a key through this door.
        assertNull(resolveGlmApiKey(vault, member("web-9", "web:glm")) { legacy[it] })

        // A degraded vault refuses the capture, so setup can refuse too.
        val degraded = AccountVaultStore(InMemorySharedPreferences(), degraded = true)
        assertFalse(
            captureGlmApiKey(degraded, "glm-e", RoomTools.GLM_API_TOOL, "key-e", nowMillis = 1_000L),
        )
        assertNull(
            resolveGlmApiKey(degraded, member("glm-e", RoomTools.GLM_API_TOOL)) { legacy[it] },
        )
    }

    @Test
    fun failedVaultRemoveKeepsMemberAndRoomForRetry() =
        runBlocking {
            // A degraded vault answers false from remove/removeAll: the
            // real file may still hold the secret, so deletion must
            // report failure with the row kept, never SUCCESS.
            val degraded = AccountVaultStore(InMemorySharedPreferences(), degraded = true)
            var memberRowDeleted = false
            val memberDeleted =
                deleteMemberAndCleanup(
                    vault = degraded,
                    target = ExternalCleanupTarget("member-1", "profile-1"),
                    wipeMemberHome = { true },
                    deleteMemberRow = { memberRowDeleted = true },
                    remainingMemberIds = { emptySet() },
                )
            assertFalse("a failed vault remove must not report success", memberDeleted)
            assertFalse("the member row stays so deletion can be retried", memberRowDeleted)

            var roomDeleted = false
            val roomCleaned =
                deleteRoomAndVault(
                    members = { listOf(ExternalCleanupTarget("member-1", "profile-1")) },
                    deleteRoom = { roomDeleted = true },
                    remainingMemberIds = { emptySet() },
                    vault = degraded,
                    wipeMemberHome = { true },
                )
            assertFalse("a failed vault remove must not report success", roomCleaned)
            assertFalse("the room row stays so deletion can be retried", roomDeleted)
        }

    @Test
    fun deletingMemberWipesProfileSecretsOnlyWhenProfileUnshared() =
        runBlocking {
            // Unshared profile: its legacy GLM key / WebView profile are
            // wiped before the row goes, so a future member reusing the
            // profile inherits neither.
            val wipedProfiles = mutableListOf<String>()
            var rowDeleted = false
            val deleted =
                deleteMemberAndCleanup(
                    vault = vault,
                    target = ExternalCleanupTarget("member-1", "profile-1"),
                    wipeMemberHome = { true },
                    deleteMemberRow = { rowDeleted = true },
                    remainingMemberIds = { emptySet() },
                    wipeProfileSecrets = {
                        wipedProfiles += it.profileId
                        true
                    },
                )
            assertTrue(deleted)
            assertTrue(rowDeleted)
            assertEquals(listOf("profile-1"), wipedProfiles)

            // Shared profile: a sibling still signs in with those
            // secrets, so they are not touched.
            wipedProfiles.clear()
            val sharedDeleted =
                deleteMemberAndCleanup(
                    vault = vault,
                    target =
                        ExternalCleanupTarget(
                            "member-2",
                            "profile-1",
                            wipeProfileHomes = false,
                            removeExternalConfig = false,
                        ),
                    wipeMemberHome = { true },
                    deleteMemberRow = {},
                    remainingMemberIds = { emptySet() },
                    wipeProfileSecrets = {
                        wipedProfiles += it.profileId
                        true
                    },
                )
            assertTrue(sharedDeleted)
            assertEquals(emptyList<String>(), wipedProfiles)

            // A failed profile-secret wipe keeps the row for a retry.
            rowDeleted = false
            val failed =
                deleteMemberAndCleanup(
                    vault = vault,
                    target = ExternalCleanupTarget("member-3", "profile-3"),
                    wipeMemberHome = { true },
                    deleteMemberRow = { rowDeleted = true },
                    remainingMemberIds = { emptySet() },
                    wipeProfileSecrets = { false },
                )
            assertFalse(failed)
            assertFalse(rowDeleted)
        }

    @Test
    fun legacyGlmKeyAndWebViewProfileWipeRouting() =
        runBlocking {
            // The legacy key is removed and verified; other profiles
            // keep theirs, and a degraded store fakes nothing.
            val legacy = InMemorySharedPreferences()
            legacy.edit().putString("profile-1", "legacy-key").putString("profile-2", "other")
                .commit()
            assertFalse(wipeLegacyGlmKey(legacy, "profile-1", degraded = true))
            assertEquals("legacy-key", legacy.getString("profile-1", null))
            assertTrue(wipeLegacyGlmKey(legacy, "profile-1", degraded = false))
            assertNull(legacy.getString("profile-1", null))
            assertEquals("other", legacy.getString("profile-2", null))

            // The profile name matches the web card's derivation.
            assertEquals("sod-profile-1", webViewProfileName("profile-1"))
            assertEquals("sod-abc123", webViewProfileName("abc_123!"))

            // Only the tool that created a store wipes it.
            val calls = mutableListOf<String>()

            suspend fun route(toolId: String): Boolean =
                wipeProfileSecretsFor(
                    toolId = toolId,
                    profileId = "profile-1",
                    wipeLegacyGlmKey = {
                        calls += "legacy-$it"
                        true
                    },
                    wipeWebViewProfile = {
                        calls += "web-$it"
                        true
                    },
                )
            assertTrue(route(RoomTools.GLM_API_TOOL))
            assertTrue(route("web:claude"))
            assertTrue(route("external:muse"))
            assertEquals(listOf("legacy-profile-1", "web-profile-1"), calls)
        }

    @Test
    fun externalSetupChangeIsDetectedAgainstStoredSetup() {
        val old =
            ExternalMemberConfig(
                profileId = "profile-1",
                preset = ExternalPreset.INSTINCT,
                endpoint = "@peer",
                telegramApiId = "123",
                telegramApiHash = "hash-1",
            )

        fun changed(
            endpoint: String = "",
            apiId: String = "",
            apiHash: String = "",
            preset: ExternalPreset = ExternalPreset.INSTINCT,
            stored: ExternalMemberConfig? = old,
        ): Boolean = externalSetupChanged(stored, preset, endpoint, apiId, apiHash)

        // Blank fields keep the stored setup; re-entering it verbatim
        // (or with stray spaces the store would trim) is no change.
        assertFalse(changed())
        assertFalse(changed(endpoint = "@peer", apiId = "123", apiHash = "hash-1"))
        assertFalse(changed(endpoint = "  @peer  "))
        // Any effective difference is a change: the old session must go.
        assertTrue(changed(endpoint = "@other"))
        assertTrue(changed(apiId = "456"))
        assertTrue(changed(apiHash = "hash-2"))
        assertTrue(changed(preset = ExternalPreset.MUSE))
        // Binding a first setup counts; still no setup does not.
        assertTrue(changed(endpoint = "@peer", stored = null))
        assertFalse(changed(stored = null))
    }

    /** A temp runtime layout: workspace/, environment/rootfs, metadata.json. */
    private fun runtimeLayout(
        metadata: String? = """{"version":"1","installedAt":1}""",
        rootfs: Boolean = true,
    ): File {
        val runtime = Files.createTempDirectory("sod-runtime").toFile()
        File(runtime, "workspace").mkdirs()
        if (rootfs) File(runtime, "environment/rootfs").mkdirs()
        if (metadata != null) File(runtime, "metadata.json").writeText(metadata)
        return runtime
    }

    private fun guestHomeDir(
        runtime: File,
        tool: String,
        segment: String,
    ): File = File(runtime, "environment/rootfs/root/agents/$tool/$segment")

    @Test
    fun symlinkedHomeIsUnlinkedNeverFollowedIntoSiblingSession() {
        val runtime = runtimeLayout()
        val sibling = guestHomeDir(runtime, "external-muse", "profile-2")
        sibling.mkdirs()
        File(sibling, "session").writeText("sibling-live-session")
        // The deleted member's home is a symlink into the sibling's.
        val home = guestHomeDir(runtime, "external-muse", "profile-1")
        home.parentFile.mkdirs()
        Files.createSymbolicLink(home.toPath(), sibling.toPath())
        var wiperCalled = false

        val wiped =
            wipeMemberHomeGuarded(
                workspaceHostDir = File(runtime, "workspace"),
                target = ExternalCleanupTarget("member-1", "profile-1"),
                wipeMemberHome = {
                    wiperCalled = true
                    true
                },
            )

        assertTrue(wiped)
        assertTrue(wiperCalled)
        assertFalse(Files.exists(home.toPath(), LinkOption.NOFOLLOW_LINKS))
        assertEquals("sibling-live-session", File(sibling, "session").readText())
    }

    @Test
    fun symlinksInsideHomeAreDeletedAsLinksOnly() {
        val runtime = runtimeLayout()
        val sibling = guestHomeDir(runtime, "external-instinct", "profile-2")
        sibling.mkdirs()
        File(sibling, "session").writeText("sibling-live-session")
        val home = guestHomeDir(runtime, "external-muse", "profile-1")
        home.mkdirs()
        File(home, "own-session").writeText("own")
        Files.createSymbolicLink(File(home, "link").toPath(), sibling.toPath())

        val wiped =
            wipeMemberHomeGuarded(
                workspaceHostDir = File(runtime, "workspace"),
                target = ExternalCleanupTarget("member-1", "profile-1"),
                wipeMemberHome = { true },
            )

        assertTrue(wiped)
        assertFalse(home.exists())
        assertEquals("sibling-live-session", File(sibling, "session").readText())
    }

    @Test
    fun symlinkedIntermediateComponentRefusesWithoutTouchingTarget() {
        val runtime = runtimeLayout()
        val elsewhere = File(runtime, "elsewhere")
        val siblingHome = File(elsewhere, "profile-1")
        siblingHome.mkdirs()
        File(siblingHome, "session").writeText("sibling-live-session")
        val agents = File(runtime, "environment/rootfs/root/agents")
        agents.mkdirs()
        Files.createSymbolicLink(File(agents, "external-muse").toPath(), elsewhere.toPath())
        var wiperCalled = false

        val wiped =
            wipeMemberHomeGuarded(
                workspaceHostDir = File(runtime, "workspace"),
                target = ExternalCleanupTarget("member-1", "profile-1"),
                wipeMemberHome = {
                    wiperCalled = true
                    true
                },
            )

        assertFalse("a symlinked intermediate must fail explicitly", wiped)
        assertFalse("the canonicalizing wiper must not run", wiperCalled)
        assertEquals("sibling-live-session", File(siblingHome, "session").readText())
    }

    @Test
    fun corruptRuntimeStateFailsExplicitlyInsteadOfFalseSuccess() {
        val target = ExternalCleanupTarget("member-1", "profile-1")
        // Corrupt metadata with a rootfs (and a live home) present:
        // the runtime layer would answer rootfs == null and skip the
        // wipe; the guard must fail and leave everything for a retry.
        val corrupt = runtimeLayout(metadata = "{not json")
        val home = guestHomeDir(corrupt, "external-muse", "profile-1")
        home.mkdirs()
        File(home, "session").writeText("live")
        var wiperCalled = false
        assertFalse(
            wipeMemberHomeGuarded(File(corrupt, "workspace"), target) {
                wiperCalled = true
                true
            },
        )
        assertFalse(wiperCalled)
        assertEquals("live", File(home, "session").readText())

        // Metadata without rootfs, and rootfs without metadata, are
        // likewise corrupt, never a skipped wipe reported as success.
        val noRootfs = runtimeLayout(rootfs = false)
        assertFalse(wipeMemberHomeGuarded(File(noRootfs, "workspace"), target) { true })
        val noMetadata = runtimeLayout(metadata = null)
        assertFalse(wipeMemberHomeGuarded(File(noMetadata, "workspace"), target) { true })

        // No runtime at all: no home can exist, the wiper still runs
        // for the saved setup/claims and its answer stands.
        val noRuntime = runtimeLayout(metadata = null, rootfs = false)
        wiperCalled = false
        assertTrue(
            wipeMemberHomeGuarded(File(noRuntime, "workspace"), target) {
                wiperCalled = true
                true
            },
        )
        assertTrue(wiperCalled)
    }

    @Test
    fun pendingGlmCaptureSurvivesPruneWithStaleSnapshot() {
        // Creation captures the key before the member row exists; a
        // prune whose known-member snapshot predates the row must not
        // delete the captured key as an orphan.
        vault.beginPendingCapture("glm-new")
        try {
            assertTrue(
                captureGlmApiKey(vault, "glm-new", RoomTools.GLM_API_TOOL, "key-new", 1_000L),
            )
            val pruned = vault.pruneOrphansChecked(knownMemberIds = emptySet())
            assertEquals(emptySet<String>(), pruned.removed)
            assertEquals(
                "key-new",
                resolveGlmApiKey(vault, member("glm-new", RoomTools.GLM_API_TOOL)) { null },
            )
        } finally {
            vault.endPendingCapture("glm-new")
        }
        // Once creation ends without a row, it is a true orphan again.
        assertEquals(setOf("glm-new"), vault.pruneOrphans(emptySet()))
    }

    @Test
    fun enrollmentProducerCoversEveryLinkMethodNotOnlyGlm() {
        // Web, external, and official members enroll a profile
        // reference under their own identity at setup, so health can
        // leave NOT_ENROLLED and a verified reply can stamp READY.
        val cases =
            listOf(
                Triple("web-member", "web:chatgpt", null),
                Triple("muse-member", "external:muse", null),
                Triple("instinct-member", "external:instinct", null),
                Triple("codex-member", "codex", null),
                Triple("opencode-member", "opencode", "openrouter"),
            )
        for ((memberId, toolId, providerId) in cases) {
            assertTrue(
                enrollMemberCredential(vault, memberId, toolId, providerId, "profile-1", 1_000L),
            )
            val entry = vault.entryState(memberId)
            assertTrue("$toolId must enroll", entry is VaultEntryState.Present)
            assertTrue((entry as VaultEntryState.Present).hasSecret)
            // Idempotent: a second setup edit never overwrites.
            assertTrue(
                enrollMemberCredential(vault, memberId, toolId, providerId, "profile-2", 2_000L),
            )
            assertEquals(
                "profile:profile-1",
                vault.secretFor(memberId, vaultIdentityForMember(toolId, providerId)!!),
            )
        }
        // Manual members have no identity and enroll nothing; GLM-API
        // members enroll only through the captured key itself, never a
        // reference that would be handed back as the key.
        assertTrue(
            enrollMemberCredential(vault, "manual-member", "manual:chatgpt", null, "profile-1", 1_000L),
        )
        assertTrue(vault.entryState("manual-member") is VaultEntryState.Absent)
        assertTrue(
            enrollMemberCredential(
                vault,
                "glm-member",
                RoomTools.GLM_API_TOOL,
                null,
                "profile-1",
                1_000L,
            ),
        )
        assertTrue(vault.entryState("glm-member") is VaultEntryState.Absent)
        // A mismatched existing entry is refused, never overwritten:
        // the account-change wipe must clear it first.
        assertFalse(
            enrollMemberCredential(vault, "web-member", "web:claude", null, "profile-1", 3_000L),
        )
    }
}
