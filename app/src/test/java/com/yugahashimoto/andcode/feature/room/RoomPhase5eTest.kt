package com.yugahashimoto.andcode.feature.room

import com.yugahashimoto.andcode.core.api.OpenCodeModel
import com.yugahashimoto.andcode.core.api.OpenCodeProvider
import com.yugahashimoto.andcode.core.api.ProviderCatalog
import com.yugahashimoto.andcode.data.room.AccountProfileEntity
import com.yugahashimoto.andcode.data.room.MemberEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Phase 5e pure logic: unified searchable catalog, explicit model choice,
 * reusable account-profile descriptors with current-slot conflict detection,
 * slug uniqueness, and session-reset decisions. No account, token, or API
 * key is involved anywhere here — profiles are descriptors only.
 */
class RoomPhase5eTest {
    private fun catalog(): ProviderCatalog =
        ProviderCatalog(
            all =
                listOf(
                    OpenCodeProvider(
                        id = "opencode-go",
                        name = "OpenCode Go",
                        models =
                            mapOf(
                                "deepseek-v4" to OpenCodeModel(id = "deepseek-v4", name = "DeepSeek V4"),
                                "old" to
                                    OpenCodeModel(
                                        id = "old",
                                        name = "Old Model",
                                        status = "deprecated",
                                    ),
                            ),
                    ),
                    OpenCodeProvider(
                        id = "deepseek",
                        name = "DeepSeek",
                        models =
                            mapOf(
                                "deepseek-chat" to
                                    OpenCodeModel(id = "deepseek-chat", name = "DeepSeek Chat"),
                            ),
                    ),
                    OpenCodeProvider(
                        id = "openai",
                        name = "OpenAI",
                        models = mapOf("gpt-x" to OpenCodeModel(id = "gpt-x", name = "GPT X")),
                    ),
                ),
            connected = listOf("opencode-go", "openai"),
        )

    @Test
    fun `catalog flattens connected providers and hides unconnected and deprecated`() {
        val options = catalogModelOptions(catalog(), "opencode")
        // deepseek the provider is not connected, so its models stay hidden;
        // the DeepSeek model under opencode-go is present and findable.
        assertEquals(listOf("deepseek-v4", "gpt-x"), options.map { it.modelId }.sorted())
        assertEquals("opencode-go", options.first { it.modelId == "deepseek-v4" }.providerId)
    }

    @Test
    fun `search finds a model hiding under another provider name`() {
        val options = catalogModelOptions(catalog(), "opencode")
        val found = searchCatalogModels(options, "deepseek")
        assertEquals(listOf("deepseek-v4"), found.map { it.modelId })
        assertEquals(options.size, searchCatalogModels(options, "  ").size)
        assertTrue(searchCatalogModels(options, "nope").isEmpty())
        // Provider names and ids are searchable too.
        assertEquals(listOf("gpt-x"), searchCatalogModels(options, "openai").map { it.modelId })
    }

    @Test
    fun `fixed provider tool sees only its own provider and manual sees none`() {
        assertEquals(
            listOf("gpt-x"),
            catalogModelOptions(catalog(), "codex").map { it.modelId },
        )
        assertTrue(catalogModelOptions(catalog(), "manual:glm").isEmpty())
    }

    @Test
    fun `undecided model choice can never be confirmed for an official tool`() {
        assertNull(normalizeModelChoice("opencode", ModelChoice.Undecided))
        assertNull(normalizeModelChoice("codex", ModelChoice.Undecided))
        // The account default is a separate, explicit choice: null/null.
        assertEquals(
            ProviderModel(null, null),
            normalizeModelChoice("opencode", ModelChoice.AccountDefault),
        )
        // Manual members have no model decision at all.
        assertEquals(
            ProviderModel(null, null),
            normalizeModelChoice("manual:muse", ModelChoice.Undecided),
        )
    }

    @Test
    fun `specific model persists both ids and fixed provider is enforced`() {
        assertEquals(
            ProviderModel("opencode-go", "deepseek-v4"),
            normalizeModelChoice(
                "opencode",
                ModelChoice.Specific("opencode-go", "deepseek-v4"),
            ),
        )
        assertEquals(
            ProviderModel("openai", "gpt-x"),
            normalizeModelChoice("codex", ModelChoice.Specific("openai", "gpt-x")),
        )
        // A model from another provider would silently run something else.
        assertNull(
            normalizeModelChoice("codex", ModelChoice.Specific("opencode-go", "deepseek-v4")),
        )
        assertNull(normalizeModelChoice("opencode", ModelChoice.Specific("", "x")))
    }

    @Test
    fun `editing restores the saved model choice`() {
        assertEquals(
            ModelChoice.Specific("opencode-go", "deepseek-v4"),
            modelChoiceOf("opencode", "opencode-go", "deepseek-v4"),
        )
        assertEquals(ModelChoice.AccountDefault, modelChoiceOf("opencode", null, null))
        // Legacy fixed-provider row: model without provider gets its provider.
        assertEquals(
            ModelChoice.Specific("openai", "gpt-x"),
            modelChoiceOf("codex", null, "gpt-x"),
        )
        assertEquals(ModelChoice.AccountDefault, modelChoiceOf("manual:glm", null, null))
    }

    private fun member(
        id: String,
        slug: String,
        profileId: String = "profile-1",
    ): MemberEntity =
        MemberEntity(
            id = id,
            roomId = "room-1",
            displayName = slug,
            mentionSlug = slug,
            role = "role",
            accountProfileId = profileId,
            toolId = "opencode",
            permission = MemberPermission.WRITE_WITH_APPROVAL.name,
        )

    @Test
    fun `slug validity and uniqueness ignore case and exclude self`() {
        assertTrue(isValidMentionSlug("منفذ-1"))
        assertFalse(isValidMentionSlug("all"))
        assertFalse(isValidMentionSlug("الكل"))
        assertFalse(isValidMentionSlug("has space"))
        assertFalse(isValidMentionSlug(""))
        val members = listOf(member("m1", "Ali"), member("m2", "sara"))
        assertTrue(isSlugTaken(members, "ali"))
        assertTrue(isSlugTaken(members, "SARA"))
        assertFalse(isSlugTaken(members, "Ali", excludingMemberId = "m1"))
        assertFalse(isSlugTaken(members, "omar"))
    }

    private fun profile(
        id: String,
        toolId: String = "opencode",
        configDirRef: String = CONFIG_DIR_CURRENT,
    ): AccountProfileEntity =
        AccountProfileEntity(
            id = id,
            displayName = id,
            toolId = toolId,
            configDirRef = configDirRef,
            sourceLabel = "label",
        )

    @Test
    fun `current slot profiles are not isolated and conflict with each other`() {
        val profiles =
            listOf(
                profile("p1"),
                profile("p2"),
                profile("p3", toolId = "codex"),
                profile("p4", configDirRef = "home:opencode:p4"),
                profile("p5", toolId = "manual:glm", configDirRef = CONFIG_DIR_MANUAL),
            )
        assertFalse(isProfileIsolated(profiles[0]))
        assertFalse(isProfileIsolated(profiles[4]))
        assertTrue(isProfileIsolated(profiles[3]))
        // A new opencode profile would share p1/p2's login slot: warn, not block.
        assertEquals(
            listOf("p1", "p2"),
            currentSlotConflicts(profiles, "opencode").map { it.id },
        )
        // Reusing p1 conflicts only with the other descriptor of the same slot.
        assertEquals(
            listOf("p2"),
            currentSlotConflicts(profiles, "opencode", excludingProfileId = "p1").map { it.id },
        )
        assertTrue(currentSlotConflicts(profiles, "manual:glm").isEmpty())
        // Phase 8: a new official profile gets its own isolated account home.
        assertEquals("home:opencode:p9", configDirRefFor("opencode", "p9"))
        assertEquals(CONFIG_DIR_MANUAL, configDirRefFor("manual:glm", "p9"))
    }

    @Test
    fun `profile users span rooms and exclude the member being edited`() {
        val members =
            listOf(
                member("m1", "a", profileId = "p1"),
                member("m2", "b", profileId = "p1").copy(roomId = "room-2"),
                member("m3", "c", profileId = "p2"),
            )
        assertEquals(listOf("m1", "m2"), profileUsers(members, "p1").map { it.id })
        assertEquals(
            listOf("m2"),
            profileUsers(members, "p1", excludingMemberId = "m1").map { it.id },
        )
    }

    @Test
    fun `only tool or profile change forces a new session`() {
        assertFalse(needsNewSession("opencode", "p1", "opencode", "p1"))
        assertTrue(needsNewSession("opencode", "p1", "codex", "p1"))
        assertTrue(needsNewSession("opencode", "p1", "opencode", "p2"))
    }
}
