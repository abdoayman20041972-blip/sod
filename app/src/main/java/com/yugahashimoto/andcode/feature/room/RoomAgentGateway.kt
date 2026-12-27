package com.yugahashimoto.andcode.feature.room

import com.yugahashimoto.andcode.feature.room.vault.FailureClass

/**
 * Narrow gateway between the pure room engine and one member's official tool.
 *
 * Phase 5a ships only this interface plus fake gateways in tests. Phase 5b
 * implements it over the app's manual runtime registry, running each member's
 * official, unmodified CLI signed in with the owner's ordinary account. The
 * gateway never receives or holds an account token.
 */
interface RoomAgentGateway {
    suspend fun runTurn(request: RoomTurnRequest): RoomTurnResult
}

data class RoomTurnRequest(
    val member: RoomMember,
    /** Bounded, secret-redacted context packet from [RoomContextBuilder]. */
    val contextPacket: String,
    val kind: HandoffKind,
    /** Read-only turns (@الكل) must not write, even if the member may write. */
    val readOnly: Boolean,
)

sealed interface RoomTurnResult {
    /**
     * A member reply plus the usage the tool itself reported; nulls mean
     * "not reported" and are shown honestly as such, never invented.
     */
    data class Reply(
        val text: String,
        val inputTokens: Long? = null,
        val outputTokens: Long? = null,
        val reportedCost: Double? = null,
    ) : RoomTurnResult

    /**
     * A failed turn. [failure] is the classified reason for the unified
     * member state / "needs you" inbox; [FailureClass.UNKNOWN] when the
     * gateway could not classify it honestly. [recordInNeedsYou] is
     * false only for owner-cancelled and empty-reply outcomes: those are
     * not member failures the owner must act on, so the engine must not
     * record an inbox item for them.
     */
    data class Failure(
        val message: String,
        val failure: FailureClass = FailureClass.UNKNOWN,
        val recordInNeedsYou: Boolean = true,
    ) : RoomTurnResult

    /**
     * The member's tool needs the user's explicit approval for an action. The
     * engine records this and stops; a member message can never grant it.
     */
    data class NeedsApproval(val description: String) : RoomTurnResult
}
