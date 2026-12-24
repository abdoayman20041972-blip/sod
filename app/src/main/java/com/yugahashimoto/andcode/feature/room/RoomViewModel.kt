package com.yugahashimoto.andcode.feature.room

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.yugahashimoto.andcode.core.api.ProviderCatalog
import com.yugahashimoto.andcode.core.security.SecretRedaction
import com.yugahashimoto.andcode.data.room.AccountProfileEntity
import com.yugahashimoto.andcode.data.room.MemberEntity
import com.yugahashimoto.andcode.data.room.RoomMessageEntity
import com.yugahashimoto.andcode.data.room.RoomRepository
import com.yugahashimoto.andcode.data.room.RunEntity
import com.yugahashimoto.andcode.data.room.TaskEntity
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** Thin UI state over [RoomRepository] and [RoomCoordinator]; runs live in the coordinator. */
class RoomViewModel(
    private val repository: RoomRepository,
    private val coordinator: RoomCoordinator,
) : ViewModel() {
    val rooms = repository.observeRooms()
    val runningRooms: StateFlow<Set<String>> = coordinator.runningRooms
    val pendingApprovals: StateFlow<List<PendingRoomApproval>> = coordinator.approvals.pending
    val pendingManualTasks: StateFlow<List<PendingManualTask>> = coordinator.manual.pending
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
        viewModelScope.launch { onResult(coordinator.deleteMember(roomId, memberId)) }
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

    fun decideManual(
        taskId: String,
        decision: ManualTaskDecision,
    ) = coordinator.manual.decide(taskId, decision)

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
