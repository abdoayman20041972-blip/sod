package com.yugahashimoto.andcode.feature.room

import android.content.Context
import android.content.SharedPreferences
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewFeature
import com.yugahashimoto.andcode.R
import com.yugahashimoto.andcode.core.api.ProviderCatalog
import com.yugahashimoto.andcode.core.notification.RuntimeNotificationHelper
import com.yugahashimoto.andcode.core.runtime.RuntimeWorkTracker
import com.yugahashimoto.andcode.core.security.SecretRedaction
import com.yugahashimoto.andcode.data.room.AccountProfileEntity
import com.yugahashimoto.andcode.data.room.AccountVaultStore
import com.yugahashimoto.andcode.data.room.ExternalMemberConfigStore
import com.yugahashimoto.andcode.data.room.MemberEntity
import com.yugahashimoto.andcode.data.room.RoomEntity
import com.yugahashimoto.andcode.data.room.RoomMessageEntity
import com.yugahashimoto.andcode.data.room.RoomRepository
import com.yugahashimoto.andcode.data.room.RunEntity
import com.yugahashimoto.andcode.data.room.TaskEntity
import com.yugahashimoto.andcode.data.room.VaultEntryState
import com.yugahashimoto.andcode.data.security.EncryptedPreferences
import com.yugahashimoto.andcode.data.security.InMemorySharedPreferences
import com.yugahashimoto.andcode.feature.room.bridge.ExternalCleanupTarget
import com.yugahashimoto.andcode.feature.room.bridge.InstinctTelethonScript
import com.yugahashimoto.andcode.feature.room.bridge.MusedPaths
import com.yugahashimoto.andcode.feature.room.vault.FailureClass
import com.yugahashimoto.andcode.feature.room.vault.HomeWipeRootfsState
import com.yugahashimoto.andcode.feature.room.vault.MemberHealthState
import com.yugahashimoto.andcode.feature.room.vault.NeedsYouDerivedTexts
import com.yugahashimoto.andcode.feature.room.vault.NeedsYouItem
import com.yugahashimoto.andcode.feature.room.vault.homeWipeRootfsState
import com.yugahashimoto.andcode.feature.room.vault.isMemberWorking
import com.yugahashimoto.andcode.feature.room.vault.resolveMemberHealth
import com.yugahashimoto.andcode.feature.room.vault.vaultIdentityForMember
import com.yugahashimoto.andcode.runtime.BackendKind
import com.yugahashimoto.andcode.runtime.LocalAgent
import com.yugahashimoto.andcode.runtime.RuntimeRegistry
import com.yugahashimoto.andcode.runtime.RuntimeTarget
import com.yugahashimoto.andcode.runtime.RuntimeType
import com.yugahashimoto.andcode.runtime.local.AgentAccountStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.UUID

/**
 * App-scoped owner of room runs (Phase 5b/5c). Builds a [RoomEngine] per submission from
 * the persisted room, members and transcript, runs it under a wake-lock lease with the
 * room foreground service up, and persists every message the engine appends — in seq
 * order. Members are official-tool members (OpenCode/Codex/Antigravity/Claude Code on
 * the owner's ordinary account) or manual experimental members the owner carries by
 * hand; a room can hold many of either, each with its own owner-written name and role.
 *
 * One run per room at a time, and the engine itself is sequential, so a room never has
 * two writers on its workspace. Nothing here rotates accounts or falls back to another
 * account/model when a quota runs out: the owner picks the member's account and model,
 * and a failure is reported in the room for the owner to act on.
 */
@Suppress("LongParameterList", "LargeClass", "TooManyFunctions") // App-scoped coordinator: one owner for room runs, members, and audit.
class RoomCoordinator(
    private val context: Context,
    private val repository: RoomRepository,
    private val registry: RuntimeRegistry,
    val approvals: RoomApprovalBroker,
    val manual: RoomManualBroker = RoomManualBroker(),
    /** Phase 11 web members: pending WebView bridge cards, like [manual]. */
    val web: RoomWebBroker = RoomWebBroker(),
    private val ensureLocalRuntime: suspend () -> String?,
    private val runtimeWork: RuntimeWorkTracker,
    /** Host directory bound to the guest `/workspace` inside PRoot. */
    private val workspaceHostDir: File,
    private val scope: CoroutineScope,
    /** Phase 13 ACP door launcher; null fails ACP members explicitly. */
    private val acpTransportFactory: RoomAcpTransportFactory? = null,
    private val clock: () -> Long = System::currentTimeMillis,
    /** Phase 12 external setup store; null means external members cannot be configured. */
    private val externalConfigStore: ExternalMemberConfigStore? = null,
    /** Phase 12 transports by preset, handed to each room gateway. */
    private val externalTransports: Map<ExternalPreset, ExternalTransport> = emptyMap(),
    /**
     * Full external cleanup for one member: wipes the mused/Telethon guest
     * homes (profile-keyed, plus legacy member-keyed), removes the saved
     * external setup, and releases Instinct token claims; false when any
     * part did not complete. Wired by the application over the PRoot
     * rootfs; the default keeps tests and non-external builds explicit
     * no-ops. A false result is never reported as a successful deletion.
     */
    private val memberHomeWiper: (ExternalCleanupTarget) -> Boolean = { true },
) {
    private val mutableRunningRooms = MutableStateFlow<Set<String>>(emptySet())
    val runningRooms: StateFlow<Set<String>> = mutableRunningRooms.asStateFlow()

    private val jobs = mutableMapOf<String, Job>()
    private val engines = mutableMapOf<String, RoomEngine>()

    /** Double-send lock: identical submissions are claimed by fingerprint (5d). */
    private val submissionGuard = RoomSubmissionGuard(clock = clock)

    /**
     * Serializes every member lifecycle write (create room/add/update/
     * delete member/delete room). The profile reference count behind
     * cleanup — "another member still uses this profile, keep its
     * homes/setup/secrets/claims" — is read from a member snapshot and
     * then acted on; without one lock around count-and-act, a member
     * created on the profile between the count and the wipe would have
     * its session wiped under it, and two concurrent deletions could
     * each count the other and leave the profile's secrets behind.
     */
    private val memberLifecycleMutex = Mutex()

    private val notifications by lazy { RuntimeNotificationHelper(context) }

    /**
     * Phase 11 legacy GLM free API keys, encrypted, keyed by profile id.
     * Read-only fallback for members enrolled before the vault: new keys
     * are captured per member into [vault] and never written here, so two
     * members sharing a profile no longer overwrite each other's key.
     */
    private val glmApiKeys by lazy { GlmApiKeyStore(context) }

    /** Encrypted account vault outside PRoot; one pinned account per member. */
    val vault by lazy { AccountVaultStore(context) }

    /**
     * Captures the wizard's GLM key into the vault under [memberId] when
     * the setup carries one; false when the capture was refused (degraded
     * or corrupt vault, or an entry pinned to another identity), so the
     * caller refuses the setup instead of reporting success over a key
     * that was never saved. A blank field keeps the saved vault key (or
     * the legacy profile key); the key never enters the room database,
     * audit, or logs.
     */
    private fun saveGlmApiKey(
        setup: MemberSetup,
        memberId: String,
    ): Boolean = captureGlmApiKey(vault, memberId, setup.toolId, setup.glmApiKey, clock())

    /**
     * Enrolls [memberId] in the vault under its own identity when it has
     * no entry yet — every link method, not only the GLM key: web,
     * bridge, external, and official members store a profile reference
     * (their session lives in the WebView profile / guest home / tool
     * home, never in the vault), so health can move NOT_ENROLLED ->
     * PREPARING -> READY on the first verified reply instead of showing
     * "preparing" forever for a member nobody enrolled. Best-effort: a
     * refused enrollment (degraded/corrupt vault) leaves the member
     * honestly NOT_ENROLLED under the vault banner, never blocks the
     * setup the owner just completed, and never overwrites an entry.
     */
    private fun enrollMember(
        setup: MemberSetup,
        memberId: String,
        providerId: String?,
        profileId: String,
    ) {
        runCatching {
            enrollMemberCredential(vault, memberId, setup.toolId, providerId, profileId, clock())
        }
    }

    /** The GLM key a turn for [member] runs with: its vault key, else the legacy profile key. */
    private fun glmApiKeyForMember(member: RoomMember): String? =
        resolveGlmApiKey(vault, member) { profileId -> glmApiKeys.keyFor(profileId) }

    /**
     * Wipes the profile-keyed secrets that live outside the vault and
     * the guest homes when the last member using [profileId] goes (or
     * changes account): the legacy GLM key a future member reusing the
     * profile would otherwise inherit as its fallback, and the WebView
     * profile whose cookies/storage a future web member on the profile
     * would otherwise sign in with. Only the tool that could have
     * created each store is wiped; false when a wipe did not complete,
     * so deletion/account change fails explicitly instead of reporting
     * the old account gone while its key/session remains.
     */
    private suspend fun wipeProfileSecrets(
        toolId: String,
        profileId: String,
    ): Boolean =
        wipeProfileSecretsFor(
            toolId = toolId,
            profileId = profileId,
            wipeLegacyGlmKey = { profile -> wipeLegacyGlmKey(profile) },
            wipeWebViewProfile = { profile -> wipeWebViewProfile(profile) },
        )

    /** Removes [profileId]'s legacy GLM key, verified gone; see [wipeLegacyGlmKey]. */
    private fun wipeLegacyGlmKey(profileId: String): Boolean {
        val preferences = EncryptedPreferences.open(context, LEGACY_GLM_PREFERENCES_NAME)
        // The in-memory fallback means the encrypted file could not be
        // opened: removing from memory would fake a wipe the real file
        // never saw, so that answers false like a degraded vault.
        return wipeLegacyGlmKey(
            preferences = preferences,
            profileId = profileId,
            degraded = preferences is InMemorySharedPreferences,
        )
    }

    /**
     * Deletes [profileId]'s WebView profile on the UI thread (the
     * ProfileStore contract). False when multi-profile is unsupported:
     * the session then lives in the shared app-wide store, which cannot
     * be wiped per member without nuking every sibling's sign-in, and
     * claiming it deleted would hand the session to the next member.
     */
    private suspend fun wipeWebViewProfile(profileId: String): Boolean =
        withContext(Dispatchers.Main) {
            runCatching {
                if (!WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
                    false
                } else {
                    val store = ProfileStore.getInstance()
                    val profileName = webViewProfileName(profileId)
                    profileName !in store.allProfileNames ||
                        (store.deleteProfile(profileName) && profileName !in store.allProfileNames)
                }
            }.getOrDefault(false)
        }

    /**
     * [memberHomeWiper] behind the symlink/rootfs guard
     * ([wipeMemberHomeGuarded]): a home that is a symlink to a sibling
     * member's live session is unlinked, never followed, and a corrupt
     * runtime state fails explicitly instead of the wiper's null-rootfs
     * skip reading as a successful deletion.
     */
    private fun wipeMemberHome(target: ExternalCleanupTarget): Boolean = wipeMemberHomeGuarded(workspaceHostDir, target, memberHomeWiper)

    init {
        // Approval cards live in the room; the notification only brings the
        // owner to that room (deep link) and is cancelled when the card is
        // decided, timed out, or answered elsewhere. Nothing is decided from
        // the shade.
        var notified = emptyMap<String, PendingRoomApproval>()
        scope.launch {
            approvals.pending.collect { pending ->
                val current = pending.associateBy { it.id }
                (current.keys - notified.keys).forEach { id ->
                    current.getValue(id).let { approval ->
                        runCatching {
                            notifications.notifyRoomApproval(
                                approvalId = approval.id,
                                roomId = approval.roomId,
                                memberSlug = approval.memberSlug,
                                description = approval.description,
                            )
                        }
                    }
                }
                (notified.keys - current.keys).forEach { id ->
                    runCatching { notifications.cancelRoomNotification(id, "approval") }
                }
                notified = current
            }
        }
    }

    /** Live task card per room: who is working now, on what kind of handoff. */
    private val mutableTaskCards = MutableStateFlow<Map<String, RoomTaskCard>>(emptyMap())
    val taskCards: StateFlow<Map<String, RoomTaskCard>> = mutableTaskCards.asStateFlow()

    fun isRunning(roomId: String): Boolean = roomId in mutableRunningRooms.value

    /**
     * Claims the room's single-writer slot; false when a run, a resume,
     * startup reconciliation, or a deletion already holds it. Every writer
     * that must not race another one claims through here, under the same
     * lock [submit] uses.
     */
    private fun claimRoomSlot(roomId: String): Boolean =
        synchronized(jobs) {
            if (roomId in mutableRunningRooms.value) {
                false
            } else {
                mutableRunningRooms.update { it + roomId }
                true
            }
        }

    private fun releaseRoomSlot(roomId: String) {
        synchronized(jobs) { mutableRunningRooms.update { it - roomId } }
    }

    /**
     * The one owner-facing state for [member], whatever link method runs
     * behind it: disabled first, then an unreadable vault, then a live
     * "needs you" item, then live work matched by member id (never by
     * slug, which another room's member may share), then the readiness
     * gate. A pre-vault member with no entry keeps its old usable state
     * instead of "preparing" forever; see [resolveMemberHealth].
     */
    fun memberHealth(
        member: RoomMember,
        roomId: String? = null,
    ): MemberHealthState {
        val now = clock()
        val entry = vault.entryState(member.id)
        return resolveMemberHealth(
            enabled = member.enabled,
            needsYouFailure = vault.needsYouFor(member.id, now)?.failure,
            working =
                isMemberWorking(
                    working = mutableTaskCards.value.values.map { it.roomId to it.memberId },
                    memberId = member.id,
                    roomId = roomId,
                ),
            meta = (entry as? VaultEntryState.Present)?.meta,
            hasSecret = (entry as? VaultEntryState.Present)?.hasSecret == true,
            vaultUnreadable = entry is VaultEntryState.Corrupt,
            nowMillis = now,
        )
    }

    /** Every live "needs you" item for enabled [members], newest first. */
    fun needsYouItems(members: List<RoomMember>): List<NeedsYouItem> {
        val now = clock()
        return members
            .filter { it.enabled }
            .mapNotNull { vault.needsYouFor(it.id, now) }
            .sortedByDescending { it.createdAtMillis }
    }

    /**
     * Records a classified member failure into the "needs you" inbox.
     * The text is redacted here and again in the store before it touches
     * disk: a provider failure message can carry the token that failed.
     * Returns false when the item could not be persisted (for example a
     * degraded vault), so the caller never believes it was recorded.
     */
    fun recordMemberFailure(
        member: RoomMember,
        failure: FailureClass,
        whatHappened: String,
        queuedMessages: Int = 0,
    ): Boolean =
        vault.saveNeedsYou(
            NeedsYouItem(
                memberId = member.id,
                memberName = member.displayName,
                failure = failure,
                whatHappened = SecretRedaction.redact(whatHappened),
                afterYouFinish = context.getString(R.string.sod_needs_you_after),
                createdAtMillis = clock(),
                queuedMessages = queuedMessages,
            ),
        )

    /**
     * Owner-language texts for the derived "needs you" items
     * ([com.yugahashimoto.andcode.feature.room.vault.deriveNeedsYouItems]),
     * from string resources so they follow the app locale; the pure
     * vault layer holds no hardcoded owner sentences.
     */
    fun derivedNeedsYouTexts(): NeedsYouDerivedTexts =
        NeedsYouDerivedTexts(
            signedOutWhatHappened = context.getString(R.string.sod_needs_you_derived_signed_out_what),
            signedOutAfterYouFinish = context.getString(R.string.sod_needs_you_derived_signed_out_after),
            unreadableWhatHappened = context.getString(R.string.sod_needs_you_derived_unreadable_what),
            unreadableAfterYouFinish = context.getString(R.string.sod_needs_you_derived_unreadable_after),
        )

    /**
     * A real reply from [member] just landed — the round-trip proof
     * readiness requires. The stamp is bound to the member's real vault
     * identity ([vaultIdentityForMember] over its tool/provider): a reply
     * is credited only when the stored entry's provider and kind match
     * the member that actually replied. A member with no vault identity
     * (manual) or no entry yet (pre-vault, e.g. a GLM member still on the
     * legacy profile key) gets no stamp; the reply only clears any stale
     * inbox item it just disproved.
     */
    fun markMemberVerified(member: RoomMember): Boolean = verifyMemberReply(vault, member, clock())

    /** Append-only audit event (5f); audit failure never breaks the action it records. */
    @Suppress("LongParameterList") // One structured audit event; see RoomAuditStore.
    private suspend fun audit(
        roomId: String,
        type: RoomAuditType,
        actorKind: String,
        memberId: String? = null,
        memberSlug: String? = null,
        toolId: String? = null,
        redaction: SecretRedaction.RedactionReport? = null,
        detail: String = "",
    ) {
        runCatching {
            repository.audit.append(
                roomId = roomId,
                type = type.name,
                actorKind = actorKind,
                memberId = memberId,
                memberSlug = memberSlug,
                toolId = toolId,
                redaction = redaction,
                detail = detail,
            )
        }
    }

    /** [audit] from a non-suspending call site (stop, packet-redaction callback). */
    @Suppress("LongParameterList") // Mirrors [audit].
    private fun launchAudit(
        roomId: String,
        type: RoomAuditType,
        actorKind: String,
        memberId: String? = null,
        memberSlug: String? = null,
        toolId: String? = null,
        redaction: SecretRedaction.RedactionReport? = null,
        detail: String = "",
    ) {
        scope.launch {
            audit(roomId, type, actorKind, memberId, memberSlug, toolId, redaction, detail)
        }
    }

    /**
     * Creates a room with its first member from the wizard's [setup] (5e).
     * Returns the room id, or null with [onError] naming why the member setup
     * was refused — a refused setup creates no room at all.
     */

    suspend fun createRoom(
        title: String,
        setup: MemberSetup,
        onError: (MemberSetupResult) -> Unit = {},
    ): String? = memberLifecycleMutex.withLock { createRoomLocked(title, setup, onError) }

    @Suppress("ReturnCount") // Each refusal names its own setup error.
    private suspend fun createRoomLocked(
        title: String,
        setup: MemberSetup,
        onError: (MemberSetupResult) -> Unit = {},
    ): String? {
        val model = normalizeModelChoice(setup.toolId, setup.modelChoice)
        if (model == null) {
            onError(MemberSetupResult.INVALID_MODEL_CHOICE)
            return null
        }
        if (!isValidMentionSlug(setup.mentionSlug)) {
            onError(MemberSetupResult.INVALID_SLUG)
            return null
        }
        val roomId = UUID.randomUUID().toString()
        val now = clock()
        // A fresh folder per room by default, so a first experiment cannot write into
        // an existing project by accident.
        val workspacePath = "/workspace/sod-rooms/${roomId.take(8)}"
        // The folder must exist before OpenCode opens a session in it: a session whose
        // cwd was never created fails every prompt with a generic service error.
        check(ensureRoomWorkspaceDir(workspaceHostDir, workspacePath)) {
            "Could not create the room workspace folder $workspacePath"
        }
        // Resolve the profile before creating the room, so a bad profile
        // choice cannot leave an empty room behind.
        val profile = resolveProfile(setup, model)
        if (profile == null) {
            onError(profileError(setup))
            return null
        }
        // The GLM key is captured into the vault before any row exists:
        // a refused capture creates no room at all, never a room whose
        // member silently has no key. The capture is registered as
        // pending until the member row lands, so an orphan prune whose
        // snapshot predates the row cannot delete the just-captured key.
        val memberId = UUID.randomUUID().toString()
        vault.beginPendingCapture(memberId)
        try {
            if (!saveGlmApiKey(setup, memberId)) {
                onError(MemberSetupResult.CREDENTIAL_SAVE_FAILED)
                return null
            }
            repository.upsertRoom(
                RoomEntity(
                    id = roomId,
                    title = title.ifBlank { setup.mentionSlug },
                    workspacePath = workspacePath,
                    state = "active",
                    createdAtMillis = now,
                    updatedAtMillis = now,
                ),
            )
            repository.upsertMember(memberEntity(roomId, memberId, setup, model, profile.id))
            enrollMember(setup, memberId, model.providerId, profile.id)
        } finally {
            vault.endPendingCapture(memberId)
        }
        audit(roomId, RoomAuditType.ROOM_CREATED, "USER", toolId = setup.toolId)
        audit(
            roomId,
            RoomAuditType.MEMBER_ADDED,
            "USER",
            memberId = memberId,
            memberSlug = setup.mentionSlug,
            toolId = setup.toolId,
            detail = "first member",
        )
        return roomId
    }

    /**
     * Adds a member to an existing room from the wizard's [setup] (5e): an
     * official tool on the owner's ordinary account, or a manual experimental
     * member, reusing a saved account profile or saving a new descriptor.
     * The member's session is created at its first mention.
     */

    suspend fun addMember(
        roomId: String,
        setup: MemberSetup,
    ): MemberSetupResult = memberLifecycleMutex.withLock { addMemberLocked(roomId, setup) }

    private suspend fun addMemberLocked(
        roomId: String,
        setup: MemberSetup,
    ): MemberSetupResult {
        val model = normalizeModelChoice(setup.toolId, setup.modelChoice)
        val slugTaken =
            model != null && isValidMentionSlug(setup.mentionSlug) &&
                isSlugTaken(repository.members(roomId), setup.mentionSlug)
        val profile =
            if (model != null && !slugTaken && isValidMentionSlug(setup.mentionSlug)) {
                resolveProfile(setup, model)
            } else {
                null
            }
        return when {
            model == null -> MemberSetupResult.INVALID_MODEL_CHOICE
            !isValidMentionSlug(setup.mentionSlug) -> MemberSetupResult.INVALID_SLUG
            slugTaken -> MemberSetupResult.SLUG_TAKEN
            profile == null -> profileError(setup)
            else -> {
                val memberId = UUID.randomUUID().toString()
                // Capture before the row (and before leadership moves):
                // a refused GLM key adds no member at all. Pending until
                // the row lands, so a concurrent orphan prune with a
                // pre-row snapshot cannot delete the captured key.
                vault.beginPendingCapture(memberId)
                try {
                    if (!saveGlmApiKey(setup, memberId)) {
                        return MemberSetupResult.CREDENTIAL_SAVE_FAILED
                    }
                    if (ExternalBoundary.cappedLeader(setup.toolId, setup.isLeader)) {
                        repository.clearOtherLeaders(roomId, memberId)
                    }
                    repository.upsertMember(memberEntity(roomId, memberId, setup, model, profile.id))
                    enrollMember(setup, memberId, model.providerId, profile.id)
                } finally {
                    vault.endPendingCapture(memberId)
                }
                audit(
                    roomId,
                    RoomAuditType.MEMBER_ADDED,
                    "USER",
                    memberId = memberId,
                    memberSlug = setup.mentionSlug,
                    toolId = setup.toolId,
                )
                MemberSetupResult.SUCCESS
            }
        }
    }

    /**
     * Edits an existing member in place (5e): name, slug (uniqueness checked
     * against the rest of the room), role, permission, enabled, leadership
     * (taking it clears the previous leader), tool, account profile, and
     * provider/model. The edit is read fresh at the next submission, so a
     * model change applies from the next turn and never mid-turn; a tool or
     * profile change also drops the session binding, forcing a new session.
     * While the room is running only edits that cannot disturb the live turn
     * are accepted — tool/profile changes wait for the run to finish.
     */

    suspend fun updateMember(
        roomId: String,
        memberId: String,
        setup: MemberSetup,
    ): MemberSetupResult = memberLifecycleMutex.withLock { updateMemberLocked(roomId, memberId, setup) }

    @Suppress("CyclomaticComplexMethod", "LongMethod") // One branch per member field being updated.
    private suspend fun updateMemberLocked(
        roomId: String,
        memberId: String,
        setup: MemberSetup,
    ): MemberSetupResult {
        val existing = repository.member(memberId)?.takeIf { it.roomId == roomId }
        val model = normalizeModelChoice(setup.toolId, setup.modelChoice)
        val slugTaken =
            existing != null && model != null && isValidMentionSlug(setup.mentionSlug) &&
                isSlugTaken(repository.members(roomId), setup.mentionSlug, excludingMemberId = memberId)
        // Decide the session reset before saving anything: a refused edit
        // must not leave a new profile behind or rename a shared one. A new
        // profile always counts as a profile change.
        val prospectiveProfileId =
            (setup.profileChoice as? ProfileChoice.Existing)?.profileId ?: ""
        // An external setup change under the same tool/profile is also
        // a different account in effect: the saved session (mused
        // cookie, Telethon session) was created against the old
        // endpoint/credentials and must not carry over to the new setup.
        // Compared against the stored setup before anything is saved;
        // blank fields keep the stored value, so re-saving the same
        // setup is not a change and does not force a re-sign-in.
        val externalChanged =
            existing != null &&
                externalConfigStore != null &&
                prospectiveProfileId == existing.accountProfileId &&
                ExternalPreset.fromToolId(setup.toolId)?.let { preset ->
                    externalSetupChanged(
                        old = externalConfigStore?.load(existing.accountProfileId),
                        preset = preset,
                        endpoint = setup.externalEndpoint,
                        telegramApiId = setup.telegramApiId,
                        telegramApiHash = setup.telegramApiHash,
                    )
                } == true
        val sessionChanged =
            existing != null &&
                needsNewSession(
                    existing.toolId,
                    existing.accountProfileId,
                    setup.toolId,
                    prospectiveProfileId,
                )
        val sessionReset = existing != null && (externalChanged || sessionChanged)
        // An external setup change wipes the shared profile's session
        // home, so a sibling member sharing the profile must not be
        // mid-turn in another room either.
        val sharedProfileRunning =
            externalChanged &&
                existing != null &&
                repository.observeAllMembers().first().any {
                    it.accountProfileId == existing.accountProfileId && isRunning(it.roomId)
                }
        val refused =
            updateRefusal(
                existing = existing,
                model = model,
                slug = setup.mentionSlug,
                slugTaken = slugTaken,
                sessionReset = sessionReset,
                roomRunning = isRunning(roomId) || sharedProfileRunning,
            )
        // The external setup is saved only after the session wipe below
        // succeeds: saving it first would make a failed wipe
        // unretryable (the retry would see old == new and skip the
        // wipe, leaving the old session live under the new setup).
        val profile =
            if (refused == null && model != null) {
                resolveProfile(setup, model, bindExternalSetup = false)
            } else {
                null
            }
        return when {
            refused != null -> refused
            profile == null || existing == null || model == null -> profileError(setup)
            else -> {
                // A tool/profile change is a different account: the old
                // account's vault secret, verification, and inbox item
                // must not be inherited by the new one under the same
                // member id. Removed before the edit lands, so a failure
                // halfway leaves a member that needs a fresh sign-in,
                // never a new account holding the old account's secret.
                val vaultCleared = if (sessionReset) vault.remove(memberId) else true
                val hasNewExternalSetup =
                    setup.externalEndpoint.isNotBlank() ||
                        setup.telegramApiId.isNotBlank() ||
                        setup.telegramApiHash.isNotBlank()
                // Account change: the old account's guest homes, saved
                // external setup, and token claims go too — unless another
                // member still uses that profile. When the profile itself
                // is unchanged and new external setup is about to be saved
                // under it, that fresh setup is kept; the old homes still
                // wipe. The legacy GLM key and WebView profile of an
                // unshared old profile go too, so the new account (or a
                // future member reusing the profile) inherits neither.
                var profileSecretsWiped = true
                val homeWiped =
                    if (sessionReset) {
                        val oldProfileId = existing.accountProfileId
                        val otherUsesOldProfile =
                            repository.observeAllMembers().first()
                                .any { it.id != memberId && it.accountProfileId == oldProfileId }
                        if (!otherUsesOldProfile) {
                            profileSecretsWiped =
                                wipeProfileSecrets(existing.toolId, oldProfileId)
                        }
                        runCatching {
                            wipeMemberHome(
                                ExternalCleanupTarget(
                                    memberId = memberId,
                                    profileId = oldProfileId,
                                    // An external setup change stays on
                                    // this profile, so its session home
                                    // wipes even when a sibling shares
                                    // the profile: the setup is
                                    // profile-keyed, and the session was
                                    // created against the old one.
                                    wipeProfileHomes = !otherUsesOldProfile || externalChanged,
                                    // Profile-keyed token claims belong to
                                    // the profile: release them only when
                                    // no sibling still uses it.
                                    releaseProfileClaims = !otherUsesOldProfile,
                                    removeExternalConfig =
                                        !otherUsesOldProfile &&
                                            (oldProfileId != profile.id || !hasNewExternalSetup),
                                ),
                            )
                        }.getOrDefault(false)
                    } else {
                        true
                    }
                val resetCleanupFailed = !vaultCleared || !homeWiped || !profileSecretsWiped
                if (sessionReset && resetCleanupFailed) {
                    // Explicit failure, edit not applied: the member stays
                    // on the old account (without its vault secret) so the
                    // owner can retry instead of believing the old session
                    // was wiped when it may still be live.
                    audit(
                        roomId,
                        RoomAuditType.MEMBER_UPDATED,
                        "USER",
                        memberId = memberId,
                        memberSlug = setup.mentionSlug,
                        toolId = setup.toolId,
                        detail =
                            listOfNotNull(
                                "session reset; vault remove failed".takeUnless { vaultCleared },
                                "session reset; member home wipe failed".takeUnless { homeWiped },
                                "session reset; profile secret wipe failed"
                                    .takeUnless { profileSecretsWiped },
                            ).joinToString("; "),
                    )
                    return MemberSetupResult.FAILED
                }
                // A new GLM key is captured (after any account-change
                // wipe above, so it lands under the new account) before
                // the edit lands: a refused capture leaves the member
                // row untouched for a retry, never an edited member
                // whose key was silently dropped. Leadership moves only
                // once the edit can no longer be refused here.
                if (!saveGlmApiKey(setup, memberId)) {
                    audit(
                        roomId,
                        RoomAuditType.MEMBER_UPDATED,
                        "USER",
                        memberId = memberId,
                        memberSlug = setup.mentionSlug,
                        toolId = setup.toolId,
                        detail = "glm key capture failed; edit not applied",
                    )
                    return MemberSetupResult.CREDENTIAL_SAVE_FAILED
                }
                // The external setup lands only now, after the old
                // session is wiped. A reset with no new setup fields
                // saves nothing: the wipe already removed the old setup
                // (or a sibling still owns it), and recreating an empty
                // one would resurrect a setup the reset just cleared.
                if (!sessionReset || hasNewExternalSetup) {
                    saveExternalSetup(setup, profile.id)
                }
                if (ExternalBoundary.cappedLeader(setup.toolId, setup.isLeader)) {
                    repository.clearOtherLeaders(roomId, memberId)
                }
                repository.upsertMember(
                    memberEntity(roomId, memberId, setup, model, profile.id)
                        .copy(lastSeenSeq = existing.lastSeenSeq),
                )
                // After an account change the old entry was wiped above,
                // so this enrolls the new account; without a reset it
                // enrolls a pre-vault member on first edit. An existing
                // matching entry is left untouched.
                enrollMember(setup, memberId, model.providerId, profile.id)
                if (sessionReset) repository.deleteMemberSessions(memberId)
                audit(
                    roomId,
                    RoomAuditType.MEMBER_UPDATED,
                    "USER",
                    memberId = memberId,
                    memberSlug = setup.mentionSlug,
                    toolId = setup.toolId,
                    detail = if (sessionReset) "session reset" else "",
                )
                MemberSetupResult.SUCCESS
            }
        }
    }

    /** Why an [updateMember] edit is refused before anything is saved, or null. */
    @Suppress("LongParameterList") // The refusal inputs, checked in order.
    private fun updateRefusal(
        existing: MemberEntity?,
        model: ProviderModel?,
        slug: String,
        slugTaken: Boolean,
        sessionReset: Boolean,
        roomRunning: Boolean,
    ): MemberSetupResult? =
        when {
            existing == null -> MemberSetupResult.MEMBER_NOT_FOUND
            model == null -> MemberSetupResult.INVALID_MODEL_CHOICE
            !isValidMentionSlug(slug) -> MemberSetupResult.INVALID_SLUG
            slugTaken -> MemberSetupResult.SLUG_TAKEN
            sessionReset && roomRunning -> MemberSetupResult.ROOM_RUNNING
            else -> null
        }

    /**
     * Deletes a member (5e) after the owner's confirmation in the UI. Its
     * messages stay in the transcript as history under a former-member label,
     * its session bindings go, and no leader is auto-promoted in its place.
     * Refused while the room is running, so a live turn is never orphaned.
     */

    suspend fun deleteMember(
        roomId: String,
        memberId: String,
    ): MemberSetupResult = memberLifecycleMutex.withLock { deleteMemberLocked(roomId, memberId) }

    private suspend fun deleteMemberLocked(
        roomId: String,
        memberId: String,
    ): MemberSetupResult {
        val existing = repository.member(memberId)
        if (existing == null || existing.roomId != roomId) {
            return MemberSetupResult.MEMBER_NOT_FOUND
        }
        if (isRunning(roomId)) return MemberSetupResult.ROOM_RUNNING
        // Cleanup first, row last: vault secret, guest homes (mused +
        // Telethon, profile-keyed and legacy member-keyed), saved external
        // setup, token claims, and — when no other member uses the
        // profile — its legacy GLM key and WebView profile must all be
        // gone before the member is reported deleted, or a future member
        // reusing the profile inherits them. A profile another member
        // still uses keeps its homes/setup/secrets; only this member's
        // legacy homes and claims go. Any failure answers FAILED with
        // the row intact for a retry — never a false SUCCESS over a
        // session that may still be live.
        val profileStillInUse =
            repository.observeAllMembers().first()
                .any { it.id != memberId && it.accountProfileId == existing.accountProfileId }
        val deleted =
            deleteMemberAndCleanup(
                vault = vault,
                target =
                    ExternalCleanupTarget(
                        memberId = memberId,
                        profileId = existing.accountProfileId,
                        wipeProfileHomes = !profileStillInUse,
                        releaseProfileClaims = !profileStillInUse,
                        removeExternalConfig = !profileStillInUse,
                    ),
                wipeMemberHome = ::wipeMemberHome,
                wipeProfileSecrets = { target ->
                    wipeProfileSecrets(existing.toolId, target.profileId)
                },
                deleteMemberRow = { repository.deleteMember(memberId) },
                remainingMemberIds = {
                    repository.observeAllMembers().first().map { it.id }.toSet()
                },
            )
        audit(
            roomId,
            RoomAuditType.MEMBER_DELETED,
            "USER",
            memberId = memberId,
            memberSlug = existing.mentionSlug,
            toolId = existing.toolId,
            detail = if (deleted) "" else "cleanup failed; member kept for retry",
        )
        return if (deleted) MemberSetupResult.SUCCESS else MemberSetupResult.FAILED
    }

    /**
     * Deletes a whole room after the owner's confirmation in the UI: the room
     * and its local members, messages, tasks, runs, approvals, and audit go
     * together. Workspace files and account profile descriptors stay; the
     * members' vault secrets, session homes, legacy GLM keys, and WebView
     * profiles go unless another room's member still uses the profile.
     * Refused while the room is running, so a live turn is never orphaned;
     * the owner stops it first, then deletes.
     */

    suspend fun deleteRoom(roomId: String): RoomDeleteResult = memberLifecycleMutex.withLock { deleteRoomLocked(roomId) }

    private suspend fun deleteRoomLocked(roomId: String): RoomDeleteResult =
        // The room slot is claimed for the whole deletion, so a submission,
        // resume, or startup reconciliation cannot write into the room
        // while its rows are being removed — or resurrect rows after. A
        // failure answers FAILED; it never throws into the UI.
        deleteRoomGuarded(
            roomExists = { repository.room(roomId) != null },
            roomRunning = isRunning(roomId),
            claimSlot = { claimRoomSlot(roomId) },
            releaseSlot = { releaseRoomSlot(roomId) },
            delete = {
                // Members are read before the rows go (inside the room
                // slot): after deletion there is no way to know whose
                // secrets, session homes, legacy GLM keys, or WebView
                // profiles to remove. A profile used outside this room
                // keeps all of them; the rest are wiped.
                val roomMembers = repository.members(roomId)
                val roomMemberIds = roomMembers.map { it.id }.toSet()
                val profilesUsedElsewhere =
                    repository.observeAllMembers().first()
                        .filter { it.id !in roomMemberIds }
                        .map { it.accountProfileId }
                        .toSet()
                val targets =
                    roomMembers.map { member ->
                        ExternalCleanupTarget(
                            memberId = member.id,
                            profileId = member.accountProfileId,
                            wipeProfileHomes =
                                member.accountProfileId !in profilesUsedElsewhere,
                            releaseProfileClaims =
                                member.accountProfileId !in profilesUsedElsewhere,
                            removeExternalConfig =
                                member.accountProfileId !in profilesUsedElsewhere,
                        )
                    }
                val toolByMemberId = roomMembers.associate { it.id to it.toolId }
                val cleaned =
                    deleteRoomAndVault(
                        members = { targets },
                        deleteRoom = { repository.deleteRoom(roomId) },
                        remainingMemberIds = {
                            repository.observeAllMembers().first().map { it.id }.toSet()
                        },
                        vault = vault,
                        wipeMemberHome = ::wipeMemberHome,
                        wipeProfileSecrets = { target ->
                            wipeProfileSecrets(
                                toolByMemberId[target.memberId].orEmpty(),
                                target.profileId,
                            )
                        },
                    )
                // Cleanup failure leaves the room intact and answers
                // FAILED (via the guard), never a false SUCCESS.
                check(cleaned) { "member cleanup did not complete" }
                runCatching { notifications.cancelRoomNotification(roomId, "interrupted") }
            },
        )

    /** Why [resolveProfile] refused [setup]'s profile choice. */
    private suspend fun profileError(setup: MemberSetup): MemberSetupResult {
        val choice =
            setup.profileChoice as? ProfileChoice.Existing
                ?: return MemberSetupResult.PROFILE_NOT_FOUND
        return if (repository.accountProfile(choice.profileId) == null) {
            MemberSetupResult.PROFILE_NOT_FOUND
        } else {
            MemberSetupResult.PROFILE_TOOL_MISMATCH
        }
    }

    /**
     * The account profile [setup] names, saved ready for the member to point
     * at, or null when an existing profile is missing or belongs to another
     * tool. A profile is a neutral descriptor only — display name and the
     * owner-edited source label, no token or credential ever. Reusing one
     * across rooms is the point; editing its name/label here updates the
     * shared descriptor everywhere it is used. A new official profile points
     * at today's single current sign-in slot and claims no isolation.
     */
    private suspend fun resolveProfile(
        setup: MemberSetup,
        model: ProviderModel,
        bindExternalSetup: Boolean = true,
    ): AccountProfileEntity? {
        val profile = resolveProfileDescriptor(setup, model)
        if (profile != null && bindExternalSetup) {
            saveExternalSetup(setup, profile.id)
        }
        return profile
    }

    /**
     * Phase 12: bind the external setup to the dedicated account
     * profile [profileId]. It is saved encrypted, never on the member
     * row and never audited; blank fields keep the previously saved
     * setup. [updateMember] calls this only after the old session is
     * wiped, so a failed wipe stays retryable.
     */
    private fun saveExternalSetup(
        setup: MemberSetup,
        profileId: String,
    ) {
        val preset = ExternalPreset.fromToolId(setup.toolId) ?: return
        val store = externalConfigStore ?: return
        val existing = store.load(profileId)
        val hasNewSetup =
            setup.externalEndpoint.isNotBlank() ||
                setup.telegramApiId.isNotBlank() ||
                setup.telegramApiHash.isNotBlank()
        if (hasNewSetup || existing == null) {
            store.save(
                ExternalMemberConfig(
                    profileId = profileId,
                    preset = preset,
                    endpoint = setup.externalEndpoint.ifBlank { existing?.endpoint.orEmpty() },
                    telegramApiId = setup.telegramApiId.ifBlank { existing?.telegramApiId.orEmpty() },
                    telegramApiHash = setup.telegramApiHash.ifBlank { existing?.telegramApiHash.orEmpty() },
                ),
            )
        }
    }

    private suspend fun resolveProfileDescriptor(
        setup: MemberSetup,
        model: ProviderModel,
    ): AccountProfileEntity? =
        when (val choice = setup.profileChoice) {
            is ProfileChoice.New -> {
                val profileId = UUID.randomUUID().toString()
                val profile =
                    AccountProfileEntity(
                        id = profileId,
                        displayName = choice.displayName.trim(),
                        toolId = setup.toolId,
                        providerId = model.providerId,
                        configDirRef = configDirRefFor(setup.toolId, profileId),
                        sourceLabel = choice.sourceLabel.trim(),
                    )
                repository.upsertAccountProfile(profile)
                profile
            }
            is ProfileChoice.Existing -> {
                val existing = repository.accountProfile(choice.profileId)
                if (existing == null || existing.toolId != setup.toolId) {
                    null
                } else {
                    val updated =
                        existing.copy(
                            displayName = choice.displayName.trim(),
                            sourceLabel = choice.sourceLabel.trim(),
                        )
                    repository.upsertAccountProfile(updated)
                    updated
                }
            }
        }

    private fun memberEntity(
        roomId: String,
        memberId: String,
        setup: MemberSetup,
        model: ProviderModel,
        profileId: String,
    ): MemberEntity {
        // Phase 10: the member's name is its mention name; a blank role
        // derives from it too.
        val auto = withAutoNames(setup)
        return MemberEntity(
            id = memberId,
            roomId = roomId,
            displayName = auto.memberName,
            mentionSlug = auto.mentionSlug,
            role = auto.role.trim(),
            accountProfileId = profileId,
            toolId = setup.toolId,
            providerId = model.providerId,
            modelId = model.modelId,
            // Role ceiling (Phase 12): external members persist read-only and
            // never leader, whatever the wizard sent.
            permission = ExternalBoundary.cappedPermission(setup.toolId, setup.permission).name,
            isLeader = ExternalBoundary.cappedLeader(setup.toolId, setup.isLeader),
            enabled = setup.enabled,
        )
    }

    /**
     * Connected providers/models from [toolId]'s local account, for member setup.
     * For OpenCode this is whatever the connected account provides — including
     * account doors such as GitHub Copilot when connected, and any Chinese
     * provider the owner connected; the room labels the source honestly and
     * never treats an API key as the foundation.
     */
    suspend fun loadProviderCatalog(toolId: String = LocalAgent.OPEN_CODE.id): Result<ProviderCatalog> {
        val target = localCatalogTarget(toolId).getOrElse { return Result.failure(it) }
        ensureLocalRuntime()?.let { reason ->
            return Result.failure(IllegalStateException(reason))
        }
        target.connect().onFailure { return Result.failure(it) }
        return runCatching { target.listProviders() }
    }

    /** The local target whose connected account provides [toolId]'s catalog. */
    private fun localCatalogTarget(toolId: String): Result<RuntimeTarget> {
        val agent =
            LocalAgent.fromId(toolId)
                ?: return Result.failure(
                    IllegalStateException(
                        // ACP members run the account default model; there is
                        // no verified catalog to offer for them either.
                        if (RoomTools.isAcp(toolId)) {
                            "ACP members use the account default model; no catalog is offered."
                        } else {
                            "No catalog for member tool '$toolId'."
                        },
                    ),
                )
        val target =
            registry.targets.value.firstOrNull {
                it.agent == agent &&
                    it.type == RuntimeType.LOCAL &&
                    it.kind == BackendKind.LOCAL
            } ?: return Result.failure(IllegalStateException("Local $toolId runtime is not available."))
        return Result.success(target)
    }

    /**
     * Honest usage per member: turns and tool-reported tokens/cost from finished
     * runs, plus the tool's own quota snapshot where it reports one (refreshed
     * on demand when the tool supports it). Nulls mean "not reported by the
     * tool" and are shown as such, never invented.
     */
    suspend fun usage(roomId: String): Map<String, MemberUsage> {
        val members = repository.members(roomId)
        val runs = repository.runs(roomId)
        val profilesById = repository.accountProfiles().associateBy { it.id }
        // Phase 10: a tool's quota snapshot belongs to whichever account
        // that tool is currently signed in as — one account per tool, not
        // per member. With several members of the same tool on different
        // accounts, the snapshot is shown only to the member(s) bound to
        // that active account; every other member honestly shows no quota
        // instead of another account's numbers. Usage never switches the
        // active account to go read another member's quota.
        val refreshedTools = mutableSetOf<String>()
        val checkedAtByTool = mutableMapOf<String, Long>()
        return members.associate { memberEntity ->
            val member = memberEntity.toRoomMember()
            val profile = profilesById[member.accountProfileId]
            val activeAccountId =
                if (RoomTools.isManual(member.toolId)) {
                    null
                } else {
                    runCatching { AgentAccountStore.activeAccount(member.toolId) }.getOrNull()
                }
            val quotaIsMembersOwn = quotaBelongsToMember(member, profile, activeAccountId)
            val agent = LocalAgent.fromId(member.toolId)
            val target =
                agent?.let { wanted ->
                    registry.targets.value.firstOrNull {
                        it.agent == wanted &&
                            it.type == RuntimeType.LOCAL &&
                            it.kind == BackendKind.LOCAL
                    }
                }
            // Refresh on demand (the room screen asks on open), once per
            // tool and only when the snapshot would be some member's own:
            // a successful refresh stamps the check time even when the tool
            // still reports no quota, so "not reported" is dated, not
            // implied fresh. A failed refresh stamps nothing.
            val refreshTarget = target?.takeIf { quotaIsMembersOwn && it.canRefreshRateLimits }
            if (refreshTarget != null && refreshedTools.add(member.toolId)) {
                runCatching { refreshTarget.refreshRateLimits() }
                    .onSuccess { checkedAtByTool[member.toolId] = clock() }
            }
            member.id to
                RoomUsage.summarize(
                    memberId = member.id,
                    modelId = member.modelId,
                    runs = runs,
                    rateLimits = if (quotaIsMembersOwn) target?.rateLimits?.value else null,
                    quotaCheckedAtMillis =
                        if (quotaIsMembersOwn) checkedAtByTool[member.toolId] else null,
                    accountProfileId = member.accountProfileId,
                    toolId = member.toolId,
                    quotaAccountProfileId =
                        if (quotaIsMembersOwn) member.accountProfileId else null,
                )
        }
    }

    /**
     * Submits a user message; false when the room already has a run in flight
     * or when the identical submission was just claimed (double tap / double
     * resume — [RoomSubmissionGuard]). [dedupKey] claims by key instead of
     * text, for the one follow-up an interrupted run may spawn.
     * [forceReadOnly] keeps every turn of this submission read-only (resume
     * of an interrupted read-only turn).
     */
    fun submit(
        roomId: String,
        text: String,
        forceReadOnly: Boolean = false,
        dedupKey: String? = null,
    ): Boolean {
        if (text.isBlank()) return false
        val fingerprint =
            dedupKey?.let { RoomFingerprints.key(it) }
                ?: RoomFingerprints.submission(roomId, text)
        synchronized(jobs) {
            if (roomId in mutableRunningRooms.value) return false
            if (!submissionGuard.tryClaim(roomId, fingerprint)) return false
            mutableRunningRooms.update { it + roomId }
        }
        // The message text is never audited - only that it was submitted and
        // how much of it the redaction boundary had to scrub.
        launchAudit(
            roomId,
            RoomAuditType.MESSAGE_SUBMITTED,
            "USER",
            redaction = SecretRedaction.redactWithReport(text),
            detail = if (forceReadOnly) "read-only" else "",
        )
        val job =
            scope.launch {
                try {
                    RoomExecutionService.start(context, roomId)
                    runtimeWork.withLease("room:$roomId") {
                        runRoom(roomId, text, forceReadOnly)
                    }
                } catch (cancellation: CancellationException) {
                    throw cancellation
                } catch (error: Exception) {
                    runCatching {
                        repository.appendMessage(
                            roomId = roomId,
                            authorKind = RoomAuthorKind.SYSTEM.name,
                            authorMemberId = null,
                            text = "Room run failed: ${error.message ?: error.javaClass.simpleName}",
                        )
                    }
                } finally {
                    submissionGuard.release(roomId, fingerprint)
                    synchronized(jobs) {
                        jobs.remove(roomId)
                        engines.remove(roomId)
                    }
                    mutableRunningRooms.update { it - roomId }
                    mutableTaskCards.update { it - roomId }
                    if (mutableRunningRooms.value.isEmpty()) {
                        RoomExecutionService.stop(context)
                    }
                }
            }
        synchronized(jobs) { jobs[roomId] = job }
        return true
    }

    /** Stops the room's run now: the member's session is aborted by the gateway. */
    fun stop(roomId: String) {
        val wasRunning = isRunning(roomId)
        synchronized(jobs) { engines[roomId] }?.stop()
        synchronized(jobs) { jobs[roomId] }?.cancel()
        if (wasRunning) launchAudit(roomId, RoomAuditType.RUN_STOPPED, "USER")
    }

    @Suppress("LongMethod") // One room run, kept whole: setup, turns, and teardown.
    private suspend fun runRoom(
        roomId: String,
        text: String,
        forceReadOnly: Boolean = false,
    ) {
        val room = repository.room(roomId) ?: return
        // Rooms created before the folder was materialised get it now, before any turn.
        check(ensureRoomWorkspaceDir(workspaceHostDir, room.workspacePath)) {
            "Could not create the room workspace folder ${room.workspacePath}"
        }
        val memberEntities = repository.members(roomId).filter { it.enabled }
        val members = memberEntities.map { it.toRoomMember() }
        val history = repository.messages(roomId).map { it.toRoomMessage() }
        val policy =
            RoomPolicy(
                maxHops = room.maxHops,
                maxTurnsPerUserMessage = room.maxTurnsPerUserMessage,
                turnTimeoutMillis = room.turnTimeoutMillis,
                approvalTimeoutMillis = room.approvalTimeoutMillis,
                dailyMemberTurnBudget = room.dailyMemberTurnBudget,
            )
        val gateway = gateway(room, policy.approvalTimeoutMillis)

        // Persist in append order: the engine calls back synchronously, a single
        // consumer writes, so seq order on disk matches the transcript.
        val persistQueue = Channel<RoomMessage>(Channel.UNLIMITED)
        val persistJob = launchMessagePersister(roomId, persistQueue)
        val engine =
            RoomEngine(
                members = members,
                policy = policy,
                gateway = gateway,
                clock = clock,
                roomSummary = room.summary,
                initialMessages = history,
                initialLastSeenSeq = memberEntities.associate { it.id to it.lastSeenSeq },
                onMessage = { message ->
                    persistQueue.trySend(message)
                    // A member message is a real reply — the round-trip
                    // proof readiness requires — so it stamps the vault
                    // verification under that member's own identity and
                    // clears any stale inbox item.
                    if (message.authorKind == RoomAuthorKind.MEMBER) {
                        members.firstOrNull { it.id == message.authorMemberId }
                            ?.let { markMemberVerified(it) }
                    }
                },
                onPacketRedaction = { member, report ->
                    launchAudit(
                        roomId,
                        RoomAuditType.REDACTION_APPLIED,
                        "SYSTEM",
                        memberId = member.id,
                        memberSlug = member.mentionSlug,
                        toolId = member.toolId,
                        redaction = report,
                        detail = "context-packet",
                    )
                },
                forceReadOnly = forceReadOnly,
                // Live "needs you" producer: every recorded member
                // failure (classified gateway failure or timeout)
                // lands in the inbox at failure time, redacted, with
                // the member's remaining queued turns counted.
                onMemberFailure = { member, failure, redactedMessage, queuedCount ->
                    // Recording must never break the room run itself; a
                    // refused save (degraded vault) is already signalled
                    // by the vault banner / derived inbox items.
                    runCatching {
                        recordMemberFailure(member, failure, redactedMessage, queuedCount)
                    }
                },
                onTurnStart = { member, kind, readOnly ->
                    mutableTaskCards.update { cards ->
                        cards +
                            (
                                roomId to
                                    RoomTaskCard(
                                        roomId = roomId,
                                        memberId = member.id,
                                        memberSlug = member.mentionSlug,
                                        memberName = member.displayName,
                                        toolId = member.toolId,
                                        kind = kind,
                                        readOnly = readOnly,
                                        startedAtMillis = clock(),
                                    )
                            )
                    }
                },
            )
        synchronized(jobs) { engines[roomId] = engine }
        // Task card record: one per user submission, updated with how it ended.
        val task = newTask(roomId, text)
        runCatching { repository.upsertTask(task) }
        try {
            val outcome = engine.submitUserMessage(text)
            runCatching {
                repository.upsertTask(
                    task.copy(
                        state = outcome.reason.name.lowercase(),
                        resultSummary = outcome.summary,
                        turnsUsed = outcome.turnsUsed,
                    ),
                )
            }
        } finally {
            finishRoomRun(room, persistQueue, persistJob, engine)
        }
    }

    /** Task card record for one user submission, secrets redacted. */
    private fun newTask(
        roomId: String,
        text: String,
    ): TaskEntity =
        TaskEntity(
            id = UUID.randomUUID().toString(),
            roomId = roomId,
            title = SecretRedaction.redact(text.lineSequence().firstOrNull().orEmpty()).take(120),
            brief = SecretRedaction.redact(text).take(2_000),
            state = TASK_RUNNING,
        )

    /** Single consumer writing appended messages in seq order. */
    private fun launchMessagePersister(
        roomId: String,
        persistQueue: Channel<RoomMessage>,
    ): Job =
        scope.launch {
            for (message in persistQueue) {
                runCatching {
                    repository.insertMessageWithSeq(
                        roomId = roomId,
                        seq = message.seq,
                        authorKind = message.authorKind.name,
                        authorMemberId = message.authorMemberId,
                        text = message.text,
                        handoffDepth = message.handoffDepth,
                        createdAtMillis = message.createdAtMillis,
                    )
                }
            }
        }

    /** Drains persistence and records last-seen state, even on user stop. */
    private suspend fun finishRoomRun(
        room: RoomEntity,
        persistQueue: Channel<RoomMessage>,
        persistJob: Job,
        engine: RoomEngine,
    ) {
        // Even on user stop, what the engine already appended must reach disk.
        withContext(NonCancellable) {
            persistQueue.close()
            persistJob.join()
            engine.lastSeenSeqSnapshot().forEach { (memberId, seq) ->
                runCatching { repository.updateLastSeenSeq(memberId, seq) }
            }
            runCatching {
                repository.upsertRoom(room.copy(updatedAtMillis = clock()))
            }
        }
    }

    private fun gateway(
        room: RoomEntity,
        approvalTimeoutMillis: Long,
    ): RuntimeRoomAgentGateway =
        RuntimeRoomAgentGateway(
            registry = registry,
            repository = repository,
            roomId = room.id,
            workspacePath = room.workspacePath,
            approvals = approvals,
            manual = manual,
            web = web,
            glmApiKeyFor = { member -> glmApiKeyForMember(member) },
            ensureLocalRuntime = ensureLocalRuntime,
            approvalTimeoutMillis = approvalTimeoutMillis,
            externalConfig = externalConfigStore,
            externalTransports = externalTransports,
            turnTimeoutMillis = room.turnTimeoutMillis,
            acpTransportFactory = acpTransportFactory,
        )

    /** How an owner's continue/dismiss decision on an interrupted turn ended. */
    enum class ResumeOutcome {
        /** A completed reply was found after the baseline and imported; nothing re-ran. */
        IMPORTED,

        /** No completed reply existed; one follow-up message was sent in the same session. */
        FOLLOW_UP_SENT,

        /** The owner dismissed the turn; nothing was re-sent. */
        DISMISSED,

        /** Room busy, or another tap already claimed this decision. Nothing was sent. */
        BUSY,

        /** The run or its member no longer exists; the card can only be dismissed. */
        NOT_FOUND,
    }

    /**
     * Owner chose "continue" on an interrupted turn (Phase 5d). Never called
     * automatically. The decision is claimed by compare-and-set, so concurrent
     * taps act exactly once. First the honesty check: a reply that completed
     * in the member's session after the recorded baseline is imported instead
     * of re-executing. Otherwise exactly one follow-up message is sent in the
     * same session, telling the member the previous turn was interrupted and
     * may have partly executed; the interrupted run is marked superseded
     * before that send, so a kill in between loses the resume rather than
     * ever double-running it.
     */
    suspend fun resumeInterrupted(runId: String): ResumeOutcome {
        val run = repository.run(runId)
        val room = run?.let { repository.room(it.roomId) }
        // Hold the room slot while deciding, so no other submission can race
        // the import's seq allocation or the follow-up.
        val slotClaimed =
            if (run != null && room != null && run.state == RuntimeRoomAgentGateway.RUN_INTERRUPTED) {
                claimRoomSlot(room.id)
            } else {
                false
            }
        return when {
            run == null || room == null -> ResumeOutcome.NOT_FOUND
            run.state != RuntimeRoomAgentGateway.RUN_INTERRUPTED || !slotClaimed ->
                ResumeOutcome.BUSY
            else -> {
                var slotHeld = true
                try {
                    resumeClaimed(run, room) {
                        slotHeld = false
                        releaseRoomSlot(room.id)
                    }
                } finally {
                    // Once the follow-up submission owns the slot, releasing it here
                    // would mark a running room idle; only release what we still hold.
                    if (slotHeld) {
                        releaseRoomSlot(room.id)
                    }
                }
            }
        }
    }

    /** The claimed half of [resumeInterrupted]; the room slot is already held. */
    private suspend fun resumeClaimed(
        run: RunEntity,
        room: RoomEntity,
        releaseSlot: () -> Unit,
    ): ResumeOutcome {
        val claimed =
            repository.transitionRunState(
                run.id,
                RuntimeRoomAgentGateway.RUN_INTERRUPTED,
                RuntimeRoomAgentGateway.RUN_RESUME_CLAIMED,
            )
        return if (!claimed) {
            ResumeOutcome.BUSY
        } else {
            try {
                resumeClaimedTurn(run, room, releaseSlot)
            } catch (cancellation: CancellationException) {
                withContext(NonCancellable) { revertClaim(run.id) }
                throw cancellation
            } catch (error: Exception) {
                revertClaim(run.id)
                throw error
            }
        }
    }

    /** Imports a completed reply if one exists, else sends one follow-up. */
    private suspend fun resumeClaimedTurn(
        run: RunEntity,
        room: RoomEntity,
        releaseSlot: () -> Unit,
    ): ResumeOutcome {
        val memberEntity =
            repository.members(room.id).firstOrNull { it.id == run.memberId && it.enabled }
        val member = memberEntity?.toRoomMember()
        val imported =
            member?.let { gateway(room, room.approvalTimeoutMillis).importCompletedReply(run, it) }
        return when {
            member == null -> {
                revertClaim(run.id)
                ResumeOutcome.NOT_FOUND
            }
            imported != null -> {
                importInterruptedReply(run, room, member, imported)
                ResumeOutcome.IMPORTED
            }
            else -> sendInterruptedFollowUp(run, room, member, releaseSlot)
        }
    }

    /** Lands an imported completed reply in the room and closes the run. */
    private suspend fun importInterruptedReply(
        run: RunEntity,
        room: RoomEntity,
        member: RoomMember,
        imported: RoomTurnResult.Reply,
    ) {
        repository.appendMessage(
            roomId = room.id,
            authorKind = RoomAuthorKind.MEMBER.name,
            authorMemberId = member.id,
            text = imported.text,
        )
        repository.upsertRun(
            run.copy(
                state = RuntimeRoomAgentGateway.RUN_COMPLETED,
                finishedAtMillis = clock(),
                inputTokens = imported.inputTokens,
                outputTokens = imported.outputTokens,
                reportedCost = imported.reportedCost,
            ),
        )
        repository.appendMessage(
            roomId = room.id,
            authorKind = RoomAuthorKind.SYSTEM.name,
            authorMemberId = null,
            text =
                context.getString(
                    R.string.sod_room_interrupted_imported,
                    member.mentionSlug,
                ),
        )
        audit(
            room.id,
            RoomAuditType.TURN_DELIVERED,
            "USER",
            memberId = member.id,
            memberSlug = member.mentionSlug,
            toolId = member.toolId,
            detail = "interrupted-import",
        )
    }

    /** Supersedes the interrupted run, then sends exactly one follow-up. */
    private suspend fun sendInterruptedFollowUp(
        run: RunEntity,
        room: RoomEntity,
        member: RoomMember,
        releaseSlot: () -> Unit,
    ): ResumeOutcome {
        // No completed reply to import. Supersede before sending (see
        // resumeInterrupted), then release the room slot so submit can
        // claim it under the submission guard with this run's dedup key.
        val superseded =
            repository.transitionRunState(
                run.id,
                RuntimeRoomAgentGateway.RUN_RESUME_CLAIMED,
                RuntimeRoomAgentGateway.RUN_SUPERSEDED,
            )
        val sent =
            if (superseded) {
                releaseSlot()
                submit(
                    roomId = room.id,
                    text =
                        context.getString(
                            R.string.sod_room_interrupted_follow_up,
                            member.mentionSlug,
                        ),
                    forceReadOnly = run.readOnly,
                    dedupKey = "resume:${run.id}",
                )
            } else {
                false
            }
        if (superseded && !sent) {
            // Room became busy or the guard refused: the card comes back
            // and the owner can decide again. Nothing was sent.
            repository.transitionRunState(
                run.id,
                RuntimeRoomAgentGateway.RUN_SUPERSEDED,
                RuntimeRoomAgentGateway.RUN_INTERRUPTED,
            )
        }
        return if (sent) ResumeOutcome.FOLLOW_UP_SENT else ResumeOutcome.BUSY
    }

    /** Returns a claimed resume to the interrupted card; no-op once superseded. */
    private suspend fun revertClaim(runId: String) {
        runCatching {
            repository.transitionRunState(
                runId,
                RuntimeRoomAgentGateway.RUN_RESUME_CLAIMED,
                RuntimeRoomAgentGateway.RUN_INTERRUPTED,
            )
        }
    }

    /**
     * Owner chose "dismiss" on an interrupted turn: claimed by compare-and-set
     * exactly like continue, and nothing is ever re-sent for it.
     */
    suspend fun dismissInterrupted(runId: String): ResumeOutcome {
        val run = repository.run(runId) ?: return ResumeOutcome.NOT_FOUND
        val dismissed =
            repository.transitionRunState(
                run.id,
                RuntimeRoomAgentGateway.RUN_INTERRUPTED,
                RuntimeRoomAgentGateway.RUN_DISMISSED,
            )
        if (!dismissed) return ResumeOutcome.BUSY
        audit(run.roomId, RoomAuditType.RUN_STOPPED, "USER", memberId = run.memberId, detail = "interrupted-dismissed")
        if (!isRunning(run.roomId)) {
            runCatching {
                repository.appendMessage(
                    roomId = run.roomId,
                    authorKind = RoomAuthorKind.SYSTEM.name,
                    authorMemberId = null,
                    text = context.getString(R.string.sod_room_interrupted_dismissed),
                )
            }
        }
        return ResumeOutcome.DISMISSED
    }

    companion object {
        const val TASK_RUNNING = "running"
    }

    /**
     * Startup reconciliation: a run left unfinished by a killed process is marked
     * interrupted, announced in its room, and notified with a deep link to that
     * room, where the continue/dismiss card waits (Phase 5d). It is never
     * re-sent automatically — the member may already have executed tools, and
     * only the owner decides what happens next. A run killed mid-resume-claim
     * returns to the card silently; it was already announced once.
     */
    suspend fun reconcileInterruptedRuns() {
        val unfinished = runCatching { repository.unfinishedRuns() }.getOrDefault(emptyList())
        if (unfinished.isEmpty()) return
        unfinished.groupBy { it.roomId }.forEach { (roomId, runs) ->
            // Hold the room slot while reconciling, exactly like a run or a
            // deletion: the owner deleting the room at startup is refused
            // until this finishes, and a room deleted before this claim is
            // skipped instead of having orphan rows written back into it.
            if (!claimRoomSlot(roomId)) return@forEach
            try {
                if (repository.room(roomId) == null) return@forEach
                runs.forEach { run ->
                    runCatching {
                        repository.upsertRun(
                            run.copy(
                                state = RuntimeRoomAgentGateway.RUN_INTERRUPTED,
                                finishedAtMillis = clock(),
                            ),
                        )
                    }
                }
                if (runs.any { it.state != RuntimeRoomAgentGateway.RUN_RESUME_CLAIMED }) {
                    runCatching {
                        repository.appendMessage(
                            roomId = roomId,
                            authorKind = RoomAuthorKind.SYSTEM.name,
                            authorMemberId = null,
                            text = context.getString(R.string.sod_room_interrupted_announce),
                        )
                    }
                    runCatching { notifications.notifyRoomInterrupted(roomId) }
                }
            } finally {
                releaseRoomSlot(roomId)
            }
        }
    }
}

private fun MemberEntity.toRoomMember(): RoomMember =
    RoomMember(
        id = id,
        displayName = displayName,
        mentionSlug = mentionSlug,
        role = role,
        accountProfileId = accountProfileId,
        toolId = toolId,
        providerId = providerId,
        modelId = modelId,
        permission =
            runCatching { MemberPermission.valueOf(permission) }
                .getOrDefault(MemberPermission.WRITE_WITH_APPROVAL),
        isLeader = isLeader,
        enabled = enabled,
    )

private fun RoomMessageEntity.toRoomMessage(): RoomMessage =
    RoomMessage(
        seq = seq,
        authorKind =
            runCatching { RoomAuthorKind.valueOf(authorKind) }
                .getOrDefault(RoomAuthorKind.SYSTEM),
        authorMemberId = authorMemberId,
        text = text,
        handoffDepth = handoffDepth,
        createdAtMillis = createdAtMillis,
    )

/**
 * Creates the host folder behind a room's guest [workspacePath] (`/workspace/...`).
 * Returns false for a path outside the workspace mount or when creation fails.
 */
internal fun ensureRoomWorkspaceDir(
    workspaceHostDir: File,
    workspacePath: String,
): Boolean {
    if (!workspacePath.startsWith("/workspace/")) return false
    val relative = workspacePath.removePrefix("/workspace/").trim('/')
    if (relative.isEmpty() || relative.split('/').any { it == ".." }) return false
    val dir = File(workspaceHostDir, relative)
    return dir.isDirectory || dir.mkdirs()
}

/**
 * One member's deletion with its cleanup, extracted so the exact sequence
 * is unit-testable without Android: vault secret, external cleanup
 * (guest homes, saved setup, token claims), and — when the profile is
 * not shared ([ExternalCleanupTarget.wipeProfileHomes]) — the profile's
 * legacy GLM key / WebView profile go first, and the member row is
 * deleted only when all completed. A shared profile's secrets are never
 * touched here: a sibling member still signs in with them. False means
 * the row stays, so the owner can retry — a failed wipe is never
 * reported as a deletion. The orphan prune after the row goes is the
 * backstop for a secret orphaned by an older deletion.
 */
internal suspend fun deleteMemberAndCleanup(
    vault: AccountVaultStore,
    target: ExternalCleanupTarget,
    wipeMemberHome: (ExternalCleanupTarget) -> Boolean,
    deleteMemberRow: suspend () -> Unit,
    remainingMemberIds: suspend () -> Set<String>,
    wipeProfileSecrets: suspend (ExternalCleanupTarget) -> Boolean = { true },
): Boolean {
    val vaultCleared = vault.remove(target.memberId)
    val homeWiped = runCatching { wipeMemberHome(target) }.getOrDefault(false)
    val profileSecretsWiped =
        if (target.wipeProfileHomes) {
            runCatching { wipeProfileSecrets(target) }.getOrDefault(false)
        } else {
            true
        }
    if (!vaultCleared || !homeWiped || !profileSecretsWiped) return false
    deleteMemberRow()
    // Checked, not swallowed: a failed prune persists the owner signal
    // (AccountVaultStore.pruneFailedPending) so the orphaned sign-in is
    // bannered instead of silently left behind. The member row is
    // already gone, so the deletion itself still reports honestly.
    vault.pruneOrphansChecked(remainingMemberIds())
    return true
}

/**
 * Whole-room deletion with its cleanup, extracted so the exact sequence
 * is unit-testable without Android: members are read before the rows go
 * (after deletion there is no way to know whose secrets and session homes
 * to remove, and they would outlive the room forever), every member's
 * vault entry and external cleanup must complete, and only then is the
 * room deleted and any secret orphaned by an older deletion pruned
 * against the members that remain. False leaves the room intact for a
 * retry; the caller answers FAILED, never a false SUCCESS.
 */
internal suspend fun deleteRoomAndVault(
    members: suspend () -> List<ExternalCleanupTarget>,
    deleteRoom: suspend () -> Unit,
    remainingMemberIds: suspend () -> Set<String>,
    vault: AccountVaultStore,
    wipeMemberHome: (ExternalCleanupTarget) -> Boolean = { true },
    wipeProfileSecrets: suspend (ExternalCleanupTarget) -> Boolean = { true },
): Boolean {
    val targets = members()
    val vaultCleared = vault.removeAll(targets.map { it.memberId })
    val homesWiped =
        targets.map { target -> runCatching { wipeMemberHome(target) }.getOrDefault(false) }
            .all { it }
    // Legacy GLM keys / WebView profiles of profiles no member outside
    // the room still uses; a shared profile keeps its secrets.
    val profileSecretsWiped =
        targets
            .filter { it.wipeProfileHomes }
            .map { target -> runCatching { wipeProfileSecrets(target) }.getOrDefault(false) }
            .all { it }
    if (!vaultCleared || !homesWiped || !profileSecretsWiped) return false
    deleteRoom()
    // Checked, not swallowed: see deleteMemberAndCleanup.
    vault.pruneOrphansChecked(remainingMemberIds())
    return true
}

/**
 * Credits a real reply from [member] as its round-trip verification,
 * extracted so the exact rule is unit-testable without Android. The
 * inbox item clears first: a crash between the two leaves an honest
 * "preparing", never a failure item beside a fresh verification. The
 * stamp itself is identity-bound: it lands only when the stored entry's
 * provider and kind match [vaultIdentityForMember] for this member's
 * tool/provider. No entry (pre-vault member) or no identity (manual
 * member) means no stamp — the cleared inbox is the whole effect, and
 * a stale entry pinned to another identity is never stamped by this
 * member's reply (false, so the caller never believes it verified).
 */
internal fun verifyMemberReply(
    vault: AccountVaultStore,
    member: RoomMember,
    nowMillis: Long,
): Boolean {
    val cleared = vault.clearNeedsYou(member.id)
    val identity = vaultIdentityForMember(member.toolId, member.providerId)
    val stamped =
        when (vault.entryState(member.id)) {
            is VaultEntryState.Absent -> true
            is VaultEntryState.Present ->
                identity?.let { vault.markVerified(member.id, nowMillis, it) } ?: false
            is VaultEntryState.Corrupt -> false
        }
    return cleared && stamped
}

/**
 * Enrolls a member with no vault entry yet under its own identity,
 * extracted for unit tests. Manual members (no identity) and GLM-API
 * members (whose entry is the captured key itself, via
 * [captureGlmApiKey] — a reference there would be handed back as the
 * key) enroll nothing here and answer true. Every other method stores
 * a profile reference as its vault secret: the session itself stays in
 * the WebView profile, guest home, or tool home, and the reference is
 * what lets the readiness gate require an enrolled entry before a
 * verified reply may stamp READY. An existing entry is never
 * overwritten: a matching identity answers true, a mismatched or
 * corrupt entry answers false (the account-change wipe must clear it
 * first), and a refused capture answers false.
 */
internal fun enrollMemberCredential(
    vault: AccountVaultStore,
    memberId: String,
    toolId: String,
    providerId: String?,
    profileId: String,
    nowMillis: Long,
): Boolean {
    val identity = vaultIdentityForMember(toolId, providerId) ?: return true
    if (RoomTools.isGlmApi(toolId)) return true
    return when (val entry = vault.entryState(memberId)) {
        is VaultEntryState.Absent ->
            vault.captureCredential(memberId, identity, "profile:$profileId", nowMillis)
        is VaultEntryState.Present ->
            entry.meta.providerId == identity.providerId && entry.meta.kind == identity.kind
        is VaultEntryState.Corrupt -> false
    }
}

/**
 * Captures a wizard-entered GLM key into [vault] under [memberId]'s own
 * identity (glm / API_KEY), extracted for unit tests. True when there
 * is nothing to capture (not a GLM member, or a blank field keeping the
 * saved vault/legacy key); false when the vault refused the capture —
 * degraded/corrupt vault, or an entry pinned to a different identity
 * that an account change has not wiped yet — so setup can refuse
 * instead of silently dropping the key. The fresh key starts
 * unverified: the member shows as getting ready until a real reply
 * stamps it, exactly like every other vault credential.
 */

internal fun captureGlmApiKey(
    vault: AccountVaultStore,
    memberId: String,
    toolId: String,
    rawKey: String,
    nowMillis: Long,
): Boolean {
    if (!RoomTools.isGlmApi(toolId) || rawKey.isBlank()) return true
    val identity = vaultIdentityForMember(toolId) ?: return false
    return vault.captureCredential(memberId, identity, rawKey.trim(), nowMillis)
}

/**
 * The GLM key a turn for [member] runs with, extracted for unit tests:
 * the member's own vault secret, bound to its glm/API_KEY identity,
 * first; the legacy profile-keyed key ([legacyKeyForProfile]) only as a
 * read-only fallback while the member has no vault entry at all — a
 * member enrolled before the vault keeps working without re-entering
 * its key, but once an entry exists the vault is the only source: an
 * entry pinned to another provider/kind, an enrollment still awaiting
 * capture, or a corrupt/degraded vault answers null (the turn fails
 * loudly, matching the member's health) instead of resurrecting the
 * old shared profile key. A non-GLM member never receives a key here.
 */
internal fun resolveGlmApiKey(
    vault: AccountVaultStore,
    member: RoomMember,
    legacyKeyForProfile: (profileId: String) -> String?,
): String? {
    if (!RoomTools.isGlmApi(member.toolId)) return null
    val identity = vaultIdentityForMember(member.toolId, member.providerId) ?: return null
    return when (vault.entryState(member.id)) {
        is VaultEntryState.Absent -> legacyKeyForProfile(member.accountProfileId)
        is VaultEntryState.Present -> vault.secretFor(member.id, identity)
        is VaultEntryState.Corrupt -> null
    }
}

/**
 * The encrypted file [GlmApiKeyStore] reads legacy keys from. Spelled
 * here because the store deliberately has no write/delete door; the
 * coordinator is the one place that must remove a legacy key (member
 * deletion / account change) so a future member reusing the profile
 * does not inherit it. Keep in sync with `GlmApiKeyStore`.
 */
private const val LEGACY_GLM_PREFERENCES_NAME = "sod_glm_api_keys"

/**
 * Removes [profileId]'s legacy GLM key from [preferences], committed
 * and verified gone before answering true. A [degraded] (in-memory
 * fallback) store answers false: the real encrypted file may still
 * hold the key, and "wiped" must not be faked from memory.
 */
internal fun wipeLegacyGlmKey(
    preferences: SharedPreferences,
    profileId: String,
    degraded: Boolean,
): Boolean {
    if (degraded) return false
    return runCatching {
        preferences.edit().remove(profileId).commit() && !preferences.contains(profileId)
    }.getOrDefault(false)
}

/**
 * The WebView profile name a web member's card signs in under, derived
 * from the account profile id. Must match the card's derivation
 * (`RoomWebCard`), or deletion would wipe a profile nobody used and
 * leave the real session for the next member on the profile.
 */
internal fun webViewProfileName(profileId: String): String = "sod-" + profileId.filter { it.isLetterOrDigit() || it == '-' }

/**
 * Wipes the profile-keyed secret store [toolId] could have created:
 * the legacy GLM key for a GLM-API member, the WebView profile for a
 * web member, nothing for any other tool (their sessions live in the
 * vault/guest homes, wiped elsewhere). Extracted for unit tests.
 */
internal suspend fun wipeProfileSecretsFor(
    toolId: String,
    profileId: String,
    wipeLegacyGlmKey: suspend (String) -> Boolean,
    wipeWebViewProfile: suspend (String) -> Boolean,
): Boolean =
    when {
        RoomTools.isGlmApi(toolId) -> wipeLegacyGlmKey(profileId)
        RoomTools.isWeb(toolId) -> wipeWebViewProfile(profileId)
        else -> true
    }

/**
 * True when the external setup an edit carries differs from the stored
 * [old] setup, so the session created against the old setup must be
 * wiped before the new one is saved. Blank fields keep the stored
 * value (the wizard's edit contract), values compare trimmed (the
 * store trims on save), and binding a first setup to a member whose
 * session may already exist counts as a change. No stored setup and
 * no new fields is not a change. Extracted for unit tests.
 */
internal fun externalSetupChanged(
    old: ExternalMemberConfig?,
    preset: ExternalPreset,
    endpoint: String,
    telegramApiId: String,
    telegramApiHash: String,
): Boolean {
    fun effective(
        entered: String,
        stored: String?,
    ): String = entered.ifBlank { stored.orEmpty() }.trim()
    if (old == null) {
        return endpoint.isNotBlank() || telegramApiId.isNotBlank() || telegramApiHash.isNotBlank()
    }
    return old.preset != preset ||
        effective(endpoint, old.endpoint) != old.endpoint.trim() ||
        effective(telegramApiId, old.telegramApiId) != old.telegramApiId.trim() ||
        effective(telegramApiHash, old.telegramApiHash) != old.telegramApiHash.trim()
}

/**
 * Deletes one guest [guestHome] under [rootfs] without ever following
 * a symlink. The home itself being a symlink — planted or swapped in
 * the shared rootfs, possibly pointing at a sibling member's live
 * session home — unlinks only the link; its target is untouched. A
 * symlinked intermediate component refuses outright (unlinking it
 * would break every sibling home under it, following it could delete
 * another account's session), and symlinks inside the home are deleted
 * as links. The path is never canonicalized: canonicalizing is what
 * turned "delete this home" into "delete wherever this home points".
 * True only when the home is gone afterwards (or never existed).
 */
@Suppress("ReturnCount") // Guard clauses: each symlink/absent case answers directly.
internal fun deleteGuestHomeWithoutFollowingSymlinks(
    rootfs: File,
    guestHome: String,
): Boolean {
    if (!MusedPaths.isMemberGuestHome(guestHome)) return false
    return runCatching {
        val components = guestHome.trim('/').split('/')
        var current = rootfs
        for (component in components.dropLast(1)) {
            current = File(current, component)
            if (Files.isSymbolicLink(current.toPath())) return false
            if (!Files.exists(current.toPath(), LinkOption.NOFOLLOW_LINKS)) return true
        }
        val home = File(current, components.last())
        if (!Files.exists(home.toPath(), LinkOption.NOFOLLOW_LINKS)) return true
        if (Files.isSymbolicLink(home.toPath())) {
            return Files.deleteIfExists(home.toPath()) &&
                !Files.exists(home.toPath(), LinkOption.NOFOLLOW_LINKS)
        }
        val paths = mutableListOf<java.nio.file.Path>()
        Files.walk(home.toPath()).use { stream -> stream.forEach { paths.add(it) } }
        var deletedAll = true
        for (path in paths.sortedByDescending { it.nameCount }) {
            if (!Files.deleteIfExists(path)) deletedAll = false
        }
        deletedAll && !Files.exists(home.toPath(), LinkOption.NOFOLLOW_LINKS)
    }.getOrDefault(false)
}

/** Guest homes one cleanup [target] must wipe, mirroring the external cleanup. */
private fun guestHomesFor(target: ExternalCleanupTarget): List<String> =
    buildList {
        if (target.wipeProfileHomes) {
            MusedPaths.guestHome(target.profileId)?.let(::add)
            InstinctTelethonScript.guestHome(target.profileId)?.let(::add)
        }
        // Legacy member-keyed homes older wiring created; both go.
        MusedPaths.guestHome(target.memberId)?.let(::add)
        InstinctTelethonScript.guestHome(target.memberId)?.let(::add)
    }.distinct()

/** True when [metadata] parses as a runtime metadata object. */
private fun runtimeMetadataReadable(metadata: File): Boolean =
    runCatching {
        if (!metadata.isFile || metadata.length() !in 1..MAX_RUNTIME_METADATA_BYTES) {
            false
        } else {
            val parsed = Json.parseToJsonElement(metadata.readText())
            parsed is JsonObject && "version" in parsed && "installedAt" in parsed
        }
    }.getOrDefault(false)

private const val MAX_RUNTIME_METADATA_BYTES = 1_000_000L

/**
 * The member-home wipe behind its two guards, extracted for unit tests.
 * The runtime layout is derived from [workspaceHostDir]
 * (`<runtime>/workspace`, beside `environment/rootfs` and
 * `metadata.json`); an unrecognized layout delegates to
 * [wipeMemberHome] unchanged, as the coordinator cannot verify it.
 *
 * - No runtime on disk: delegate (saved setup/claims still go; no
 *   guest home can exist).
 * - Corrupt runtime state (metadata xor rootfs, or unreadable
 *   metadata): false, explicitly, without delegating — the wiper's
 *   null-rootfs skip would otherwise report a deletion whose session
 *   home may still be live.
 * - Ready: the target homes are first deleted symlink-safely here
 *   ([deleteGuestHomeWithoutFollowingSymlinks]); only then does the
 *   wiper run for the saved setup/claims, finding the homes already
 *   gone, so its canonicalizing delete can never follow a home
 *   symlink into a sibling's session.
 */
internal fun wipeMemberHomeGuarded(
    workspaceHostDir: File,
    target: ExternalCleanupTarget,
    wipeMemberHome: (ExternalCleanupTarget) -> Boolean,
): Boolean {
    val runtimeDir =
        workspaceHostDir.parentFile?.takeIf { workspaceHostDir.name == "workspace" }
            ?: return runCatching { wipeMemberHome(target) }.getOrDefault(false)
    val rootfs = File(runtimeDir, "environment/rootfs")
    val metadata = File(runtimeDir, "metadata.json")
    val state =
        homeWipeRootfsState(
            metadataExists = Files.exists(metadata.toPath(), LinkOption.NOFOLLOW_LINKS),
            metadataReadable = runtimeMetadataReadable(metadata),
            rootfsExists = rootfs.isDirectory,
        )
    return when (state) {
        HomeWipeRootfsState.NO_RUNTIME ->
            runCatching { wipeMemberHome(target) }.getOrDefault(false)
        HomeWipeRootfsState.CORRUPT -> false
        HomeWipeRootfsState.READY -> {
            val homesWiped =
                guestHomesFor(target)
                    .map { deleteGuestHomeWithoutFollowingSymlinks(rootfs, it) }
                    .all { it }
            homesWiped && runCatching { wipeMemberHome(target) }.getOrDefault(false)
        }
    }
}
