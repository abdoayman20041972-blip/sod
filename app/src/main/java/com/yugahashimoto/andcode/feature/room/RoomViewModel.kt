package com.yugahashimoto.andcode.feature.room

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.yugahashimoto.andcode.core.api.ProviderCatalog
import com.yugahashimoto.andcode.core.security.SecretRedaction
import com.yugahashimoto.andcode.data.room.AccountProfileEntity
import com.yugahashimoto.andcode.data.room.ApprovalRecordEntity
import com.yugahashimoto.andcode.data.room.MemberEntity
import com.yugahashimoto.andcode.data.room.RoomAuditEventEntity
import com.yugahashimoto.andcode.data.room.RoomMessageEntity
import com.yugahashimoto.andcode.data.room.RoomRepository
import com.yugahashimoto.andcode.data.room.RunEntity
import com.yugahashimoto.andcode.data.room.TaskEntity
import com.yugahashimoto.andcode.feature.room.vault.MemberHealthSnapshot
import com.yugahashimoto.andcode.feature.room.vault.MemberHealthState
import com.yugahashimoto.andcode.feature.room.vault.NeedsYouItem
import com.yugahashimoto.andcode.feature.room.vault.VaultOwnerSignal
import com.yugahashimoto.andcode.feature.room.vault.deriveNeedsYouItems
import com.yugahashimoto.andcode.feature.room.vault.vaultOwnerSignalFor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Thin UI state over [RoomRepository] and [RoomCoordinator]; runs live in the coordinator. */
@Suppress("TooManyFunctions") // One thin UI delegate per room surface action.
class RoomViewModel(
    private val repository: RoomRepository,
    private val coordinator: RoomCoordinator,
) : ViewModel() {
    val rooms = repository.observeRooms()
    val runningRooms: StateFlow<Set<String>> = coordinator.runningRooms
    val pendingApprovals: StateFlow<List<PendingRoomApproval>> = coordinator.approvals.pending
    val pendingManualTasks: StateFlow<List<PendingManualTask>> = coordinator.manual.pending
    val pendingWebTasks: StateFlow<List<PendingWebTask>> = coordinator.web.pending
    val taskCards: StateFlow<Map<String, RoomTaskCard>> = coordinator.taskCards

    /** Saved account-profile descriptors, reusable across rooms (5e). */
    val accountProfiles: Flow<List<AccountProfileEntity>> = repository.observeAccountProfiles()

    /** Every member in every room, for shared-profile/conflict labels (5e). */
    val allMembers: Flow<List<MemberEntity>> = repository.observeAllMembers()

    private val mutableUsage = MutableStateFlow<Map<String, MemberUsage>>(emptyMap())
    val usage: StateFlow<Map<String, MemberUsage>> = mutableUsage.asStateFlow()

    private val mutableCatalog = MutableStateFlow<CatalogState>(CatalogState.Idle)
    val catalog: StateFlow<CatalogState> = mutableCatalog.asStateFlow()
    private var catalogJob: Job? = null

    /**
     * What the owner must be told about the vault itself — a quarantined
     * copy of the saved sign-ins, an unavailable vault, both, or
     * [VaultOwnerSignal.NONE]. Read from the opened vault; the facts are
     * fixed at open, so this is a plain read the screen banners, never a
     * silent log line.
     */
    private val mutableVaultOwnerSignal =
        MutableStateFlow(
            vaultOwnerSignalFor(
                quarantined = coordinator.vault.recoveredQuarantine,
                degraded = coordinator.vault.degraded,
                cleanupFailed = coordinator.vault.pruneFailedPending,
            ),
        )

    /**
     * Live owner signal: the startup prune finishes after the rooms
     * surface first opens, so a prune failure must reach the banner
     * when it lands, not only on the next process start.
     */
    val vaultOwnerSignalFlow: StateFlow<VaultOwnerSignal> = mutableVaultOwnerSignal.asStateFlow()

    val vaultOwnerSignal: VaultOwnerSignal
        get() = mutableVaultOwnerSignal.value

    /** Re-reads the vault facts behind [vaultOwnerSignalFlow]. */
    fun refreshVaultSignal() {
        mutableVaultOwnerSignal.value =
            vaultOwnerSignalFor(
                quarantined = coordinator.vault.recoveredQuarantine,
                degraded = coordinator.vault.degraded,
                cleanupFailed = coordinator.vault.pruneFailedPending,
            )
    }

    init {
        // Startup orphan prune: a secret whose member row is already
        // gone (deleted before vault cleanup existed, or a deletion
        // that crashed halfway) must not outlive the member forever.
        // Runs once when the rooms surface first opens, against every
        // member id in the database. A failed wipe is never reported
        // as cleaned: the orphans stay and the next startup retries.
        // The ideal home is coordinator/application startup; this is
        // the same prune, idempotent wherever it runs first.
        viewModelScope.launch {
            try {
                val knownMemberIds = repository.observeAllMembers().first().map { it.id }.toSet()
                val prune =
                    withContext(Dispatchers.IO) {
                        coordinator.vault.pruneOrphansChecked(knownMemberIds)
                    }
                if (prune.succeeded) {
                    refreshVaultSignal()
                } else {
                    // Surface it now, not only via the persisted flag:
                    // when the prune failed because commits themselves
                    // fail, the flag write fails too.
                    mutableVaultOwnerSignal.value =
                        vaultOwnerSignalFor(
                            quarantined = coordinator.vault.recoveredQuarantine,
                            degraded = coordinator.vault.degraded,
                            cleanupFailed = true,
                        )
                }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                // Startup cleanup must never crash the rooms surface;
                // the orphans remain for the next startup's prune. The
                // failure is not silent: refreshVaultSignal reads the
                // persisted prune-failure flag (and a prune that threw
                // before recording still leaves the orphans for the
                // next startup, whose checked prune records it).
                refreshVaultSignal()
            }
        }
    }

    /** The one owner-facing health state per member id, for the room's member chips. */
    fun memberHealthStates(
        roomId: String,
        members: List<MemberEntity>,
    ): Map<String, MemberHealthState> =
        members.associate { member ->
            member.id to coordinator.memberHealth(member.toRoomMemberForNeedsYou(), roomId)
        }

    /**
     * Live "needs you" items for [members] of one room, newest first —
     * the data behind the room screen's needs-you card. Stored items
     * plus the failure states derived from member health
     * ([deriveNeedsYouItems]), so an expired sign-in or a corrupt entry
     * fills the inbox even when no turn failure ever recorded an item.
     * Read from the vault on each call; the screen re-reads when
     * members, messages, or the running state change.
     */
    fun needsYouItems(
        roomId: String,
        members: List<MemberEntity>,
    ): List<NeedsYouItem> {
        val roomMembers = members.map { it.toRoomMemberForNeedsYou() }
        return deriveNeedsYouItems(
            members =
                members.map { member ->
                    MemberHealthSnapshot(
                        memberId = member.id,
                        memberName = member.displayName,
                        enabled = member.enabled,
                        health = coordinator.memberHealth(member.toRoomMemberForNeedsYou(), roomId),
                    )
                },
            storedItems = coordinator.needsYouItems(roomMembers),
            vaultSignal = vaultOwnerSignal,
            nowMillis = System.currentTimeMillis(),
            texts = coordinator.derivedNeedsYouTexts(),
        )
    }

    private fun MemberEntity.toRoomMemberForNeedsYou(): RoomMember =
        RoomMember(
            id = id,
            displayName = displayName,
            mentionSlug = mentionSlug,
            role = role,
            accountProfileId = accountProfileId,
            toolId = toolId,
            providerId = providerId,
            modelId = modelId,
            isLeader = isLeader,
            enabled = enabled,
        )

    /**
     * Catalog state is always tagged with the tool it belongs to (5e): a slow
     * OpenCode catalog must never render as Codex models after the owner
     * switches tool, and a failure keeps its real (secret-redacted) reason
     * for the wizard to show with a retry.
     */
    sealed interface CatalogState {
        data object Idle : CatalogState

        data class Loading(val toolId: String) : CatalogState

        data class Loaded(val toolId: String, val catalog: ProviderCatalog) : CatalogState

        data class Failed(val toolId: String, val message: String) : CatalogState
    }

    fun members(roomId: String): Flow<List<MemberEntity>> = repository.observeMembers(roomId)

    fun messages(roomId: String): Flow<List<RoomMessageEntity>> = repository.observeMessages(roomId)

    suspend fun accountProfile(profileId: String): AccountProfileEntity? = repository.accountProfile(profileId)

    fun loadCatalog(toolId: String) {
        catalogJob?.cancel()
        mutableCatalog.value = CatalogState.Loading(toolId)
        catalogJob =
            viewModelScope.launch {
                val result = coordinator.loadProviderCatalog(toolId)
                // A newer load for another tool owns the state now; drop this
                // stale answer instead of mislabelling its models.
                val current = mutableCatalog.value
                if (current is CatalogState.Loading && current.toolId != toolId) return@launch
                mutableCatalog.value =
                    result.fold(
                        onSuccess = { CatalogState.Loaded(toolId, it) },
                        onFailure = {
                            CatalogState.Failed(
                                toolId,
                                SecretRedaction.redact(it.message ?: it.javaClass.simpleName),
                            )
                        },
                    )
            }
    }

    fun createRoom(
        title: String,
        setup: MemberSetup,
        onCreated: (String) -> Unit,
        onError: (MemberSetupResult) -> Unit,
    ) {
        viewModelScope.launch {
            coordinator.createRoom(title, setup, onError)?.let(onCreated)
        }
    }

    fun addMember(
        roomId: String,
        setup: MemberSetup,
        onResult: (MemberSetupResult) -> Unit,
    ) {
        viewModelScope.launch { onResult(coordinator.addMember(roomId, setup)) }
    }

    fun updateMember(
        roomId: String,
        memberId: String,
        setup: MemberSetup,
        onResult: (MemberSetupResult) -> Unit,
    ) {
        viewModelScope.launch { onResult(coordinator.updateMember(roomId, memberId, setup)) }
    }

    fun deleteMember(
        roomId: String,
        memberId: String,
        onResult: (MemberSetupResult) -> Unit,
    ) {
        viewModelScope.launch {
            onResult(
                deleteThenRefreshVaultSignal(
                    delete = { coordinator.deleteMember(roomId, memberId) },
                    refreshVaultSignal = ::refreshVaultSignal,
                ),
            )
        }
    }

    fun deleteRoom(
        roomId: String,
        onResult: (RoomDeleteResult) -> Unit,
    ) {
        viewModelScope.launch {
            // The dialog only unlocks on an answer, so an answer always
            // comes: a failure is FAILED, never a crash or a stuck dialog.
            val result =
                deleteThenRefreshVaultSignal(
                    delete = {
                        runCatching { coordinator.deleteRoom(roomId) }
                            .getOrElse { error ->
                                if (error is CancellationException) throw error
                                RoomDeleteResult.FAILED
                            }
                    },
                    refreshVaultSignal = ::refreshVaultSignal,
                )
            onResult(result)
        }
    }

    /**
     * Saves the room's coordinator limits from its settings dialog:
     * [maxHops] handoffs and [maxTurns] member turns per owner message,
     * 0 = unlimited for either. Negative input is clamped to 0. A room
     * that no longer exists is left alone. The limits reach the engine
     * through the room row itself, which the coordinator already reads
     * per submission.
     */
    fun setRoomLimits(
        roomId: String,
        maxHops: Int,
        maxTurns: Int,
    ) {
        viewModelScope.launch {
            repository.updateRoomLimits(
                roomId,
                maxHops.coerceAtLeast(0),
                maxTurns.coerceAtLeast(0),
            )
        }
    }

    fun tasks(roomId: String): Flow<List<TaskEntity>> = repository.observeTasks(roomId)

    /** Interrupted turns awaiting the owner's continue/dismiss decision (5d). */
    fun interruptedRuns(roomId: String): Flow<List<RunEntity>> = repository.observeInterruptedRuns(roomId)

    fun resumeInterrupted(runId: String) {
        viewModelScope.launch { runCatching { coordinator.resumeInterrupted(runId) } }
    }

    fun dismissInterrupted(runId: String) {
        viewModelScope.launch { runCatching { coordinator.dismissInterrupted(runId) } }
    }

    fun refreshUsage(roomId: String) {
        viewModelScope.launch {
            // Keep the last known figures (with their own timestamps) when a
            // refresh fails, instead of blanking them into a false "nothing".
            runCatching { coordinator.usage(roomId) }
                .onSuccess { mutableUsage.value = it }
        }
    }

    /** Append-only audit trail for the room, newest first (5f). */
    fun auditEvents(roomId: String): Flow<List<RoomAuditEventEntity>> = repository.audit.observe(roomId)

    /** Approval records for the room, newest first; readable since 5f. */
    fun approvalRecords(roomId: String): Flow<List<ApprovalRecordEntity>> = repository.audit.observeApprovals(roomId)

    /**
     * Records that the owner copied a manual packet to carry it out by hand
     * (5f). The packet text is never recorded - only the copy, the member,
     * and how much had been scrubbed out of the packet.
     */
    fun recordManualCopied(task: PendingManualTask) {
        viewModelScope.launch {
            runCatching {
                repository.audit.append(
                    roomId = task.roomId,
                    type = RoomAuditType.MANUAL_COPIED.name,
                    actorKind = "USER",
                    memberId = task.memberId,
                    memberSlug = task.memberSlug,
                    toolId = RoomTools.MANUAL_PREFIX + task.preset,
                    detail = "packet copied",
                )
            }
        }
    }

    /**
     * Builds the secret-redacted audit export for [filter] and records the
     * export itself in the trail (5f). The returned text contains structured
     * event fields only - never packet or reply text.
     */
    fun exportAudit(
        roomId: String,
        roomTitle: String,
        format: RoomAuditExportFormat,
        filter: RoomAuditFilter,
        onExported: (String) -> Unit,
    ) {
        viewModelScope.launch {
            val events = filter.apply(repository.audit.list(roomId))
            val text =
                RoomAuditExport.export(
                    format = format,
                    roomTitle = roomTitle,
                    events = events,
                    exportedAtMillis = System.currentTimeMillis(),
                )
            runCatching {
                repository.audit.append(
                    roomId = roomId,
                    type = RoomAuditType.AUDIT_EXPORTED.name,
                    actorKind = "USER",
                    detail = "${format.name.lowercase()} ${events.size} event(s)",
                )
            }
            onExported(text)
        }
    }

    fun decideManual(
        taskId: String,
        decision: ManualTaskDecision,
    ) = coordinator.manual.decide(taskId, decision)

    fun decideWeb(
        taskId: String,
        decision: WebTaskDecision,
    ) = coordinator.web.decide(taskId, decision)

    fun submit(
        roomId: String,
        text: String,
    ): Boolean = coordinator.submit(roomId, text)

    fun stop(roomId: String) = coordinator.stop(roomId)

    fun decide(
        approvalId: String,
        decision: RoomApprovalDecision,
    ) = coordinator.approvals.decide(approvalId, decision)
}

/**
 * One deletion (member or room) with the owner-signal refresh the
 * deletion owes the banner, extracted so the exact sequence is
 * unit-testable without Android. Deleting prunes orphaned vault
 * entries as its backstop; a failed prune persists
 * [com.yugahashimoto.andcode.data.room.AccountVaultStore.pruneFailedPending],
 * but the banner reads [RoomViewModel.vaultOwnerSignalFlow], so
 * without a refresh after the deletion the failure would only
 * surface on the next process start. The refresh runs before the
 * result reaches the caller — and even when the deletion throws —
 * so the owner sees the cleanup failure in the same session.
 */
internal suspend fun <T> deleteThenRefreshVaultSignal(
    delete: suspend () -> T,
    refreshVaultSignal: () -> Unit,
): T =
    try {
        delete()
    } finally {
        refreshVaultSignal()
    }
