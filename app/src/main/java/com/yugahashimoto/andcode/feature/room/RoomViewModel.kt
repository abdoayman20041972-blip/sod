package com.yugahashimoto.andcode.feature.room

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.yugahashimoto.andcode.core.api.ProviderCatalog
import com.yugahashimoto.andcode.data.room.AccountProfileEntity
import com.yugahashimoto.andcode.data.room.MemberEntity
import com.yugahashimoto.andcode.data.room.RoomMessageEntity
import com.yugahashimoto.andcode.data.room.RoomRepository
import com.yugahashimoto.andcode.data.room.RunEntity
import com.yugahashimoto.andcode.data.room.TaskEntity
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

    private val mutableUsage = MutableStateFlow<Map<String, MemberUsage>>(emptyMap())
    val usage: StateFlow<Map<String, MemberUsage>> = mutableUsage.asStateFlow()

    private val mutableCatalog = MutableStateFlow<CatalogState>(CatalogState.Idle)
    val catalog: StateFlow<CatalogState> = mutableCatalog.asStateFlow()

    sealed interface CatalogState {
        data object Idle : CatalogState

        data object Loading : CatalogState

        data class Loaded(val catalog: ProviderCatalog) : CatalogState

        data class Failed(val message: String) : CatalogState
    }

    fun members(roomId: String): Flow<List<MemberEntity>> = repository.observeMembers(roomId)

    fun messages(roomId: String): Flow<List<RoomMessageEntity>> = repository.observeMessages(roomId)

    suspend fun accountProfile(profileId: String): AccountProfileEntity? = repository.accountProfile(profileId)

    fun loadCatalog(toolId: String) {
        mutableCatalog.value = CatalogState.Loading
        viewModelScope.launch {
            mutableCatalog.value =
                coordinator.loadProviderCatalog(toolId).fold(
                    onSuccess = { CatalogState.Loaded(it) },
                    onFailure = { CatalogState.Failed(it.message ?: it.javaClass.simpleName) },
                )
        }
    }

    fun createRoom(
        title: String,
        memberName: String,
        mentionSlug: String,
        role: String,
        providerId: String?,
        modelId: String?,
        sourceLabel: String,
        toolId: String,
        onCreated: (String) -> Unit,
    ) {
        viewModelScope.launch {
            val roomId =
                coordinator.createRoom(
                    title = title,
                    memberName = memberName,
                    mentionSlug = mentionSlug,
                    role = role,
                    providerId = providerId,
                    modelId = modelId,
                    sourceLabel = sourceLabel,
                    toolId = toolId,
                )
            onCreated(roomId)
        }
    }

    fun addMember(
        roomId: String,
        memberName: String,
        mentionSlug: String,
        role: String,
        toolId: String,
        providerId: String?,
        modelId: String?,
        sourceLabel: String,
        onResult: (Boolean) -> Unit,
    ) {
        viewModelScope.launch {
            onResult(
                coordinator.addMember(
                    roomId = roomId,
                    memberName = memberName,
                    mentionSlug = mentionSlug,
                    role = role,
                    toolId = toolId,
                    providerId = providerId,
                    modelId = modelId,
                    sourceLabel = sourceLabel,
                ),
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
