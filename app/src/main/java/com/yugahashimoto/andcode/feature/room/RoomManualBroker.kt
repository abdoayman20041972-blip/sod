package com.yugahashimoto.andcode.feature.room

import com.yugahashimoto.andcode.core.security.SecretRedaction
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * One task waiting on the owner for a manual experimental member (Phase 5c):
 * Muse on the backup account, Instinct over Telegram, ordinary Claude, or a
 * Chinese model (GLM/Qwen/DeepSeek/Kimi/MiniMax) that is not connected inside
 * OpenCode. These have no official door in the app, so the room never automates
 * their session: no cookies, OTPs, tokens, MTProto, or JS injection. The room
 * prepares a secret-redacted [packet]; the owner explicitly copies/sends it and
 * pastes the reply back, and that reply enters the room as an untrusted member
 * message — it can never grant approval.
 */
data class PendingManualTask(
    val id: String,
    val roomId: String,
    val memberId: String,
    val memberSlug: String,
    val memberName: String,
    /** Manual preset id, e.g. "muse", "instinct", "glm" (see [RoomTools.MANUAL_PRESETS]). */
    val preset: String,
    val kind: HandoffKind,
    /** Secret-redacted task packet for the owner to copy/send by hand. */
    val packet: String,
    /** Secrets scrubbed out of the packet before it was shown (5f); count/kinds for the card. */
    val redactionCount: Int = 0,
    val redactionKinds: String = "",
)

sealed interface ManualTaskDecision {
    /** The owner pasted the member's reply back into the room. */
    data class Imported(val reply: String) : ManualTaskDecision

    /** The owner cancelled this manual task; the turn fails honestly. */
    data object Cancelled : ManualTaskDecision
}

/**
 * Holds pending manual task cards and suspends the member's turn until the owner
 * imports a reply or cancels. The engine's manual timeout and the room stop
 * button both end the wait; a timeout is a failure, never an invented reply.
 */
class RoomManualBroker {
    private val mutablePending = MutableStateFlow<List<PendingManualTask>>(emptyList())
    val pending: StateFlow<List<PendingManualTask>> = mutablePending.asStateFlow()

    private val waiters = mutableMapOf<String, CompletableDeferred<ManualTaskDecision>>()

    suspend fun awaitDecision(rawTask: PendingManualTask): ManualTaskDecision {
        // Enforced here (5f): the packet the owner copies is secret-redacted
        // even if a caller handed over raw context, and the card can say how
        // much was scrubbed. The original count is kept when the caller
        // already scrubbed (a second pass would report zero).
        val report = SecretRedaction.redactWithReport(rawTask.packet)
        val task =
            rawTask.copy(
                memberName = SecretRedaction.redact(rawTask.memberName),
                packet = report.text,
                redactionCount = maxOf(rawTask.redactionCount, report.totalCount),
                redactionKinds = rawTask.redactionKinds.ifBlank { report.kindsSummary() },
            )
        val deferred = CompletableDeferred<ManualTaskDecision>()
        synchronized(waiters) { waiters[task.id] = deferred }
        mutablePending.update { it + task }
        try {
            return deferred.await()
        } finally {
            synchronized(waiters) { waiters.remove(task.id) }
            mutablePending.update { list -> list.filterNot { it.id == task.id } }
        }
    }

    /** Records the owner's decision; unknown or already-decided ids are ignored. */
    fun decide(
        id: String,
        decision: ManualTaskDecision,
    ) {
        val deferred = synchronized(waiters) { waiters[id] } ?: return
        deferred.complete(decision)
    }
}
