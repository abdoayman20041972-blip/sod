package com.yugahashimoto.andcode.feature.room

import com.yugahashimoto.andcode.core.security.ApprovalPolicy
import com.yugahashimoto.andcode.core.security.SecretRedaction
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * One approval or question a room member's tool is waiting on, shown as a card inside the
 * room. Only the user can decide it: a member message never grants approval, and there is
 * no "always allow" in a room — every decision is once, for this action only (Phase 4
 * policy classifies the risk; dangerous actions are labelled and never auto-approved).
 */
data class PendingRoomApproval(
    val id: String,
    val roomId: String,
    val memberId: String,
    val memberSlug: String,
    val memberName: String,
    val kind: Kind,
    /** Secret-redacted description of the requested action, or the question text. */
    val description: String,
    val riskClass: ApprovalPolicy.RiskClass? = null,
    /** Answer options for a question, empty for a permission request. */
    val options: List<String> = emptyList(),
    /** When the card appeared; the UI counts down from here (5f). */
    val createdAtMillis: Long = System.currentTimeMillis(),
    /** How long the owner has before silence rejects; shown as a countdown (5f). */
    val timeoutMillis: Long = RoomPolicy().approvalTimeoutMillis,
) {
    enum class Kind { PERMISSION, QUESTION }
}

sealed interface RoomApprovalDecision {
    data object ApproveOnce : RoomApprovalDecision

    data object Reject : RoomApprovalDecision

    /** The user picked one of the question's options. */
    data class Answer(val option: String) : RoomApprovalDecision

    /** Answered outside the room (e.g. the global permission notification); do nothing. */
    data object AnsweredElsewhere : RoomApprovalDecision
}

/**
 * Holds the room's pending approval cards and suspends the member's turn until the user
 * decides. The gateway applies the approval timeout: on expiry the card is removed and
 * the action is rejected, never approved by silence.
 */
class RoomApprovalBroker {
    private val mutablePending = MutableStateFlow<List<PendingRoomApproval>>(emptyList())
    val pending: StateFlow<List<PendingRoomApproval>> = mutablePending.asStateFlow()

    private val waiters = mutableMapOf<String, CompletableDeferred<RoomApprovalDecision>>()

    suspend fun awaitDecision(rawItem: PendingRoomApproval): RoomApprovalDecision {
        // Enforced here (5f), not left to callers: the description, every
        // question option, and the member name are secret-redacted before the
        // card can render or a notification can quote them.
        val item =
            rawItem.copy(
                memberName = SecretRedaction.redact(rawItem.memberName),
                description = SecretRedaction.redact(rawItem.description),
                options = rawItem.options.map(SecretRedaction::redact),
            )
        val deferred = CompletableDeferred<RoomApprovalDecision>()
        synchronized(waiters) { waiters[item.id] = deferred }
        mutablePending.update { it + item }
        try {
            return deferred.await()
        } finally {
            synchronized(waiters) { waiters.remove(item.id) }
            mutablePending.update { list -> list.filterNot { it.id == item.id } }
        }
    }

    /** Records the user's decision; unknown or already-decided ids are ignored. */
    fun decide(
        id: String,
        decision: RoomApprovalDecision,
    ) {
        val deferred = synchronized(waiters) { waiters[id] } ?: return
        deferred.complete(decision)
    }
}
