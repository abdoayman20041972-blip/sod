package com.yugahashimoto.andcode.feature.room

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
    data class Reply(val text: String) : RoomTurnResult

    data class Failure(val message: String) : RoomTurnResult

    /**
     * The member's tool needs the user's explicit approval for an action. The
     * engine records this and stops; a member message can never grant it.
     */
    data class NeedsApproval(val description: String) : RoomTurnResult
}
