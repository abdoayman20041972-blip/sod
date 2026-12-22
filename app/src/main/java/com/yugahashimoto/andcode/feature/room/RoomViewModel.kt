package com.yugahashimoto.andcode.feature.room

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.yugahashimoto.andcode.core.api.ProviderCatalog
import com.yugahashimoto.andcode.data.room.AccountProfileEntity
import com.yugahashimoto.andcode.data.room.MemberEntity
import com.yugahashimoto.andcode.data.room.RoomMessageEntity
import com.yugahashimoto.andcode.data.room.RoomRepository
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

    suspend fun accountProfile(profileId: String): AccountProfileEntity? =
        repository.accountProfile(profileId)

    fun loadCatalog() {
        if (mutableCatalog.value is CatalogState.Loading) return
        mutableCatalog.value = CatalogState.Loading
        viewModelScope.launch {
            mutableCatalog.value =
                coordinator.loadProviderCatalog().fold(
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
                )
            onCreated(roomId)
        }
    }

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
