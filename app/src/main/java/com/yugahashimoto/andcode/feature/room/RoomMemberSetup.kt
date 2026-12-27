package com.yugahashimoto.andcode.feature.room

import com.yugahashimoto.andcode.core.api.ProviderCatalog
import com.yugahashimoto.andcode.data.room.AccountProfileEntity
import com.yugahashimoto.andcode.data.room.MemberEntity
import com.yugahashimoto.andcode.runtime.local.AgentPaths
import kotlinx.coroutines.CancellationException

/*
 * Phase 5e member setup: the pure decisions behind the member setup screen,
 * kept free of Android/Compose so they are unit-testable.
 *
 * Invariants carried from the owner-approved design: a member is an ordinary
 * account plus its official, unmodified tool (or a manual experimental
 * service); an account profile is a neutral descriptor with no token, key, or
 * credential; nothing rotates or falls back between accounts.
 *
 * Owner decision (2026-12-25, then two steps 2026-12-26): step one is
 * room name, provider, account, and model; step two is function (roles),
 * the editable member/mention name, and the plan/build permission. The
 * account is picked by the name the owner wrote for it, or a new account is
 * created simply by writing a new name; a new internal profile is named
 * after the room automatically, with no field for it. There is no profile
 * screen, no source field, and no warning. The mention name starts derived
 * from the account/room and stays editable, checked for format and
 * duplication. The account default model is preselected and changing it
 * is optional.
 */

/** How this member's internal account profile is resolved on save. */
sealed interface ProfileChoice {
    /** Keep the member's current internal profile exactly as it is. */
    data class Existing(
        val profileId: String,
        val displayName: String,
        val sourceLabel: String,
    ) : ProfileChoice

    /** Create the member's internal profile automatically on save. */
    data class New(
        val displayName: String,
        val sourceLabel: String,
    ) : ProfileChoice
}

/** Internal source value of an automatically created profile; never shown. */
const val AUTO_PROFILE_SOURCE_LABEL = "auto"

/**
 * Resolves the account name from the setup screen to its internal profile:
 * a name the owner already wrote for this tool reuses that account (same
 * isolated HOME, same sign-in; the member's current profile wins when names
 * repeat), and any other name creates the account simply by being written —
 * the new profile is named [newProfileName] (the room name, automatically)
 * when given. Null only for a blank name, which cannot confirm.
 */
fun resolveAccountChoice(
    accountName: String,
    toolId: String,
    profiles: List<AccountProfileEntity>,
    currentProfileId: String? = null,
    newProfileName: String = "",
): ProfileChoice? {
    val name = accountName.trim()
    if (name.isEmpty()) return null
    val matches =
        profiles.filter { profile ->
            profile.toolId == toolId &&
                profile.displayName.trim().equals(name, ignoreCase = true)
        }
    val chosen = matches.firstOrNull { it.id == currentProfileId } ?: matches.firstOrNull()
    return chosen?.let { profile ->
        ProfileChoice.Existing(
            profileId = profile.id,
            displayName = profile.displayName,
            sourceLabel = profile.sourceLabel,
        )
    } ?: ProfileChoice.New(
        displayName = newProfileName.trim().ifBlank { name },
        sourceLabel = AUTO_PROFILE_SOURCE_LABEL,
    )
}

/**
 * The member's model decision. The setup screen preselects [AccountDefault]
 * (owner decision 2026-12-25), so confirming never requires a model step;
 * picking a specific model stays available on the same screen.
 * [AccountDefault] persists as null/null and the gateway names the connected
 * account's default model at turn time. [Undecided] only survives for a
 * legacy member whose saved model names no provider the tool can resolve —
 * that edit still asks, rather than silently dropping the saved model.
 */
sealed interface ModelChoice {
    data object Undecided : ModelChoice

    data object AccountDefault : ModelChoice

    data class Specific(
        val providerId: String,
        val modelId: String,
    ) : ModelChoice
}

/** The plan/build choice the setup screen starts from: the member's saved
 * permission when editing (plan = [MemberPermission.READ_ONLY], build =
 * [MemberPermission.WRITE_WITH_APPROVAL]), build for a new member. */
fun initialMemberPermission(savedPermission: String?): MemberPermission =
    savedPermission
        ?.let { runCatching { MemberPermission.valueOf(it) }.getOrNull() }
        ?: MemberPermission.WRITE_WITH_APPROVAL

/** Everything the setup screen collects for one member, create/add/edit alike. */
data class MemberSetup(
    val memberName: String,
    val mentionSlug: String,
    val role: String,
    val toolId: String,
    val modelChoice: ModelChoice,
    val profileChoice: ProfileChoice,
    val permission: MemberPermission = MemberPermission.WRITE_WITH_APPROVAL,
    val isLeader: Boolean = false,
    val enabled: Boolean = true,
    /**
     * Phase 11: the owner's GLM official free API key, only for a
     * [RoomTools.GLM_API_TOOL] member. Transient wizard input: the
     * coordinator captures it into the encrypted account vault under the
     * member's own id; it is never persisted in the room database and
     * never logged (see the redacted [toString]). Blank on edit keeps
     * the saved key.
     */
    val glmApiKey: String = "",
    /**
     * Phase 12 external setup entered in the wizard: mused guest path (blank
     * discovers) or Telegram peer, plus the dedicated account's MTProto API
     * credentials for Instinct. Saved encrypted under the account profile by
     * the coordinator; never persisted on the member row or audited.
     */
    val externalEndpoint: String = "",
    val telegramApiId: String = "",
    val telegramApiHash: String = "",
) {
    override fun toString(): String =
        "MemberSetup(memberName=$memberName, mentionSlug=$mentionSlug, toolId=$toolId, " +
            "glmApiKey=${if (glmApiKey.isEmpty()) "absent" else "present"})"
}

/** Why a member setup was refused; [Success] carries nothing extra. */
enum class MemberSetupResult {
    SUCCESS,
    SLUG_TAKEN,
    INVALID_SLUG,
    INVALID_MODEL_CHOICE,
    PROFILE_NOT_FOUND,
    PROFILE_TOOL_MISMATCH,
    MEMBER_NOT_FOUND,
    ROOM_RUNNING,

    /**
     * Deletion/account-change cleanup did not complete (guest-home wipe,
     * external setup, or vault removal failed). Nothing was reported
     * deleted; the member row stays so the owner can retry.
     */
    FAILED,

    /**
     * The entered credential (the GLM key) could not be captured into
     * the vault, so the setup was refused before any row changed; the
     * owner re-enters the key and retries instead of believing it saved.
     */
    CREDENTIAL_SAVE_FAILED,
}

/** Why deleting a whole room was refused; [SUCCESS] carries nothing extra. */
enum class RoomDeleteResult {
    SUCCESS,
    ROOM_NOT_FOUND,
    ROOM_RUNNING,
    FAILED,
}

/**
 * Guarded whole-room deletion, extracted so the coordinator's exact logic
 * is unit-testable without Android: refusal first, then the room slot is
 * claimed for the whole deletion and always released, and any failure in
 * the delete itself answers [RoomDeleteResult.FAILED] instead of throwing
 * into the UI. Cancellation still propagates.
 */
suspend fun deleteRoomGuarded(
    roomExists: suspend () -> Boolean,
    roomRunning: Boolean,
    claimSlot: () -> Boolean,
    releaseSlot: () -> Unit,
    delete: suspend () -> Unit,
): RoomDeleteResult {
    val refusal = roomDeleteRefusal(roomExists = roomExists(), roomRunning = roomRunning)
    if (refusal != null) return refusal
    if (!claimSlot()) return RoomDeleteResult.ROOM_RUNNING
    return try {
        if (!roomExists()) {
            RoomDeleteResult.ROOM_NOT_FOUND
        } else {
            delete()
            RoomDeleteResult.SUCCESS
        }
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (_: Exception) {
        RoomDeleteResult.FAILED
    } finally {
        releaseSlot()
    }
}

/** Pure delete-room gate: a running room is never deleted under its live turn. */
fun roomDeleteRefusal(
    roomExists: Boolean,
    roomRunning: Boolean,
): RoomDeleteResult? =
    when {
        !roomExists -> RoomDeleteResult.ROOM_NOT_FOUND
        roomRunning -> RoomDeleteResult.ROOM_RUNNING
        else -> null
    }

/**
 * Why an owner-written mention name cannot be confirmed, or null when it can:
 * the parser must be able to route it and no other member may answer to it.
 */
fun mentionSlugError(
    slug: String,
    members: List<MemberEntity>,
    excludingMemberId: String? = null,
): MemberSetupResult? =
    when {
        !isValidMentionSlug(slug.trim()) -> MemberSetupResult.INVALID_SLUG
        isSlugTaken(members, slug.trim(), excludingMemberId) -> MemberSetupResult.SLUG_TAKEN
        else -> null
    }

/**
 * Whether setup step one may advance: room name (when creating), account,
 * tool-specific setup, and model are settled there; role, mention name, and
 * plan/build wait for step two and never block advancing.
 */
@Suppress("LongParameterList") // The step-one fields, checked together.
fun memberSetupFirstStepReady(
    roomName: String,
    accountName: String,
    roomNameRequired: Boolean,
    externalSetupValid: Boolean,
    modelReady: Boolean,
): Boolean =
    canConfirmMemberSetup(roomName, accountName, roomNameRequired) &&
        externalSetupValid &&
        modelReady

/** The persisted provider/model pair for a confirmed [ModelChoice]. */
data class ProviderModel(
    val providerId: String?,
    val modelId: String?,
)

/**
 * Normalizes a confirmed model choice for [toolId], or null when the choice
 * cannot be confirmed: [ModelChoice.Undecided] for an official tool, or a
 * specific model naming a provider a fixed-provider tool does not run.
 * Manual members have no model at all. A fixed-provider tool's specific model
 * always persists with that tool's own provider, so the room shows the model
 * that actually runs.
 */
fun normalizeModelChoice(
    toolId: String,
    choice: ModelChoice,
): ProviderModel? {
    // Manual, web, GLM API, and external members have no model picked in the app.
    if (isExperimentalTool(toolId) || RoomTools.isExternal(toolId)) return ProviderModel(null, null)
    if (RoomTools.isAcp(toolId)) {
        // ACP members run the account's own default model: the adapter owns
        // model selection and the room has no verified catalog for it, so a
        // specific pick is refused instead of silently ignored, and the
        // default must still be chosen explicitly.
        return when (choice) {
            ModelChoice.AccountDefault -> ProviderModel(null, null)
            else -> null
        }
    }
    return when (choice) {
        ModelChoice.Undecided -> null
        ModelChoice.AccountDefault -> ProviderModel(null, null)
        is ModelChoice.Specific -> {
            val fixedProvider = RoomTools.fixedProviderId(toolId)
            when {
                choice.providerId.isBlank() || choice.modelId.isBlank() -> null
                fixedProvider != null && choice.providerId != fixedProvider -> null
                else -> ProviderModel(choice.providerId, choice.modelId)
            }
        }
    }
}

/** The setup screen's starting model choice for an existing member. */
fun modelChoiceOf(
    toolId: String,
    providerId: String?,
    modelId: String?,
): ModelChoice =
    when {
        isExperimentalTool(toolId) || RoomTools.isExternal(toolId) || RoomTools.isAcp(toolId) ->
            ModelChoice.AccountDefault
        providerId != null && modelId != null -> ModelChoice.Specific(providerId, modelId)
        modelId != null -> {
            // Legacy fixed-provider rows may carry a model without a provider;
            // the gateway fills the tool's own provider in, and so does edit.
            RoomTools.fixedProviderId(toolId)
                ?.let { ModelChoice.Specific(it, modelId) }
                ?: ModelChoice.Undecided
        }
        else -> ModelChoice.AccountDefault
    }

/** One selectable model in the unified picker, with its provider named. */
data class CatalogModelOption(
    val providerId: String,
    val providerName: String,
    val modelId: String,
    val modelName: String,
)

/**
 * Every model the connected account offers [toolId], flattened across
 * providers into one searchable list. Flattening is the point: a model such
 * as DeepSeek can sit under a provider named `opencode`/`opencode-go`, so a
 * provider-first picker hides it from anyone searching by model name. Only
 * connected providers are listed (the account the owner actually signed in
 * with), deprecated models are dropped, and a fixed-provider tool sees only
 * its own provider.
 */
fun catalogModelOptions(
    catalog: ProviderCatalog,
    toolId: String,
): List<CatalogModelOption> {
    if (isExperimentalTool(toolId) || RoomTools.isExternal(toolId) || RoomTools.isAcp(toolId)) return emptyList()
    val fixedProvider = RoomTools.fixedProviderId(toolId)
    return catalog.all
        .filter { provider ->
            provider.id in catalog.connected &&
                provider.models.isNotEmpty() &&
                (fixedProvider == null || provider.id == fixedProvider)
        }
        .flatMap { provider ->
            provider.models.values
                .filter { it.status != "deprecated" }
                .map { model ->
                    CatalogModelOption(
                        providerId = provider.id,
                        providerName = provider.name,
                        modelId = model.id,
                        modelName = model.name,
                    )
                }
        }
        .sortedWith(compareBy({ it.providerName.lowercase() }, { it.modelName.lowercase() }))
}

/** Case-insensitive substring search over provider and model names and ids. */
fun searchCatalogModels(
    options: List<CatalogModelOption>,
    query: String,
): List<CatalogModelOption> {
    val needle = query.trim().lowercase()
    if (needle.isEmpty()) return options
    return options.filter { option ->
        needle in option.modelName.lowercase() ||
            needle in option.modelId.lowercase() ||
            needle in option.providerName.lowercase() ||
            needle in option.providerId.lowercase()
    }
}

/** A mention slug the parser can route: letters/digits/-/_ and not "@all". */
fun isValidMentionSlug(slug: String): Boolean =
    slug.matches(Regex("[\\p{L}\\p{N}_-]+")) &&
        slug != MentionParser.ALL_SLUG_AR &&
        !slug.equals(MentionParser.ALL_SLUG_EN, ignoreCase = true)

/**
 * True when another member of the room already answers to [slug]. Comparison
 * ignores case so `@Ali` and `@ali` cannot both exist and confuse routing;
 * [excludingMemberId] lets a member keep its own slug while editing.
 */
fun isSlugTaken(
    members: List<MemberEntity>,
    slug: String,
    excludingMemberId: String? = null,
): Boolean =
    members.any { member ->
        member.id != excludingMemberId &&
            member.mentionSlug.equals(slug, ignoreCase = true)
    }

/** Fallback mention slug when a name yields nothing routable. */
private const val FALLBACK_SLUG = "member"

/**
 * Derives the starting member/mention name shown in the editable field on
 * step two of the setup screen. Runs of characters the parser cannot route
 * collapse to one hyphen, edge hyphens/underscores drop, and a name with
 * nothing routable —
 * or one landing on the reserved @all — falls back to a plain slug. When
 * the result is already taken in the room, a numeric suffix keeps it unique.
 */
fun deriveMentionSlug(
    name: String,
    takenSlugs: Collection<String> = emptyList(),
): String {
    val base =
        name.trim().lowercase()
            .replace(Regex("[^\\p{L}\\p{N}_-]+"), "-")
            .trim('-', '_')
            .takeIf { isValidMentionSlug(it) }
            ?: FALLBACK_SLUG
    val taken = takenSlugs.map { it.lowercase() }.toSet()
    if (base.lowercase() !in taken) return base
    var suffix = 2
    while ("$base-$suffix".lowercase() in taken) suffix++
    return "$base-$suffix"
}

/**
 * The simple setup screen's whole validation: a room name when creating the
 * room (the profile and mention names derive from it), and an account name
 * — an existing one picked, or a new one written. Function, model, and
 * everything else is optional or preselected, so none of it can block
 * confirming.
 */
fun canConfirmMemberSetup(
    roomName: String,
    accountName: String,
    roomNameRequired: Boolean,
): Boolean = accountName.isNotBlank() && (!roomNameRequired || roomName.isNotBlank())

/**
 * The stored role text: the preset roles picked on the setup screen (in
 * preset order) plus the owner's free-text function, joined plainly. The
 * member may carry several roles at once; none is required.
 */
/**
 * Stored role text: the selected presets' stable ids, comma-joined with
 * the owner's free-text function. Ids, never localized chip labels, so a
 * preset survives a UI-language change.
 */
fun joinMemberRoles(
    selectedPresets: List<String>,
    customRole: String,
): String =
    (selectedPresets + customRole.trim())
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .distinct()
        .joinToString(", ")

/**
 * Splits a stored role back into the preset ids it names and the free-text
 * remainder, so editing a member re-checks its chips and keeps its custom
 * function in the free field. A segment names a preset only exactly
 * ([RoomRoles.roleForSegment]: stable id, or a legacy localized label in
 * any locale); free text containing a preset word stays free text.
 */
fun splitMemberRoles(role: String): Pair<Set<String>, String> {
    val parts = role.split(Regex("[,،;؛\n]")).map { it.trim() }.filter { it.isNotEmpty() }
    val selected = parts.mapNotNull { RoomRoles.roleForSegment(it)?.id }.toSet()
    val custom = parts.filter { RoomRoles.roleForSegment(it) == null }.joinToString(", ")
    return selected to custom
}

/** Config reference of today's single sign-in slot per official tool. */
const val CONFIG_DIR_CURRENT = "current"

/** Config reference of a manual member: no sign-in inside the app at all. */
const val CONFIG_DIR_MANUAL = "manual"

/**
 * Config reference of a phase 11 web member: the sign-in lives in the
 * member's WebView (its own profile where the provider supports it).
 */
const val CONFIG_DIR_WEB = "web"

/** Config reference of the GLM API-key member: the key lives encrypted, not here. */
const val CONFIG_DIR_GLM_API = "glm-api"

/**
 * The config reference a new profile for [toolId] is saved with. Phase 8:
 * every new official profile gets its own isolated HOME keyed by the profile
 * id, so two accounts of the same tool are two sign-ins the owner switches
 * between manually — never an automatic rotation.
 */
fun configDirRefFor(
    toolId: String,
    profileId: String,
): String =
    when {
        RoomTools.isManual(toolId) -> CONFIG_DIR_MANUAL
        RoomTools.isWeb(toolId) -> CONFIG_DIR_WEB
        RoomTools.isGlmApi(toolId) -> CONFIG_DIR_GLM_API
        // Phase 12: the profile is the dedicated external account; its setup
        // (mused path / Telegram peer and API credentials) lives encrypted in
        // ExternalMemberConfigStore under this profile id, never in this ref.
        RoomTools.isExternal(toolId) ->
            "external:${RoomTools.externalPreset(toolId)}:${AgentPaths.sanitizeAccountId(profileId)}"
        else -> AgentPaths.configDirRef(toolId, profileId)
    }

/**
 * True only when the profile names its own isolated HOME (Phase 8). A legacy
 * [CONFIG_DIR_CURRENT] profile names the migrated default-account home: it is
 * isolated from other tools, but every legacy profile of the same tool is
 * still the same sign-in. Internal only: profiles are not shown in the UI.
 */
fun isProfileIsolated(profile: AccountProfileEntity): Boolean =
    AgentPaths.isIsolatedRef(profile.toolId, profile.configDirRef) &&
        // The id itself must already be the sanitized form: two ids that
        // only collide after sanitizing would share one account home.
        profile.id == AgentPaths.sanitizeAccountId(profile.id) &&
        AgentPaths.accountIdOf(profile.toolId, profile.configDirRef) == profile.id

/**
 * Other saved descriptors that claim to be a different account of [toolId]
 * while pointing at the same current sign-in slot. Two such profiles are the
 * same login and the same quota, whatever their names say. Kept as an
 * internal fact only — the owner removed the profile warning from the UI
 * (2026-12-25), and new profiles are isolated, so no new conflicts arise.
 */
fun currentSlotConflicts(
    profiles: List<AccountProfileEntity>,
    toolId: String,
    excludingProfileId: String? = null,
): List<AccountProfileEntity> {
    if (isExperimentalTool(toolId) || RoomTools.isExternal(toolId)) return emptyList()
    return profiles.filter { profile ->
        profile.id != excludingProfileId &&
            profile.toolId == toolId &&
            profile.configDirRef == CONFIG_DIR_CURRENT
    }
}

/** Members (in any room) already using [profileId], minus the one being edited. */
fun profileUsers(
    members: List<MemberEntity>,
    profileId: String,
    excludingMemberId: String? = null,
): List<MemberEntity> = members.filter { it.accountProfileId == profileId && it.id != excludingMemberId }

/**
 * True when an edit must drop the member's session binding so the next turn
 * opens a fresh session: the tool changed, or the account profile changed.
 * A model-only change keeps the session — the model is named per prompt, so
 * it simply applies from the next turn.
 */
fun needsNewSession(
    oldToolId: String,
    oldProfileId: String,
    newToolId: String,
    newProfileId: String,
): Boolean = oldToolId != newToolId || oldProfileId != newProfileId

/**
 * Phase 10 auto naming (owner clarification): the owner picks the provider
 * at the top, then picks one of his named accounts of that provider (for
 * example five OpenCode accounts he named الأول، الثاني، ...). The
 * member's name IS its mention name, and every other name is derived
 * automatically — no separate member-name field to keep in sync.
 *
 * The suggested mention slug for an account name: the name itself when it
 * is a routable slug (Arabic account names are), spaces folded to '-',
 * with a numeric suffix when another member already answers to it. Null
 * when the account name cannot be a slug at all; the owner then types one.
 */
fun suggestedSlugForAccountName(
    accountName: String,
    takenSlugs: Collection<String>,
): String? {
    val candidate = accountName.trim().replace(Regex("\\s+"), "-")
    if (!isValidMentionSlug(candidate)) return null
    if (takenSlugs.none { it.equals(candidate, ignoreCase = true) }) return candidate
    var suffix = 2
    while (takenSlugs.any { it.equals("$candidate-$suffix", ignoreCase = true) }) suffix++
    return "$candidate-$suffix"
}

/**
 * [setup] with the auto-derived names applied: member name = mention slug,
 * and a blank role falls back to the slug instead of blocking the wizard.
 * The account profile choice is untouched — the account is always the one
 * the owner explicitly picked, never rotated or substituted.
 */
fun withAutoNames(setup: MemberSetup): MemberSetup =
    setup.copy(
        memberName = setup.mentionSlug,
        role = setup.role.ifBlank { setup.mentionSlug },
    )
