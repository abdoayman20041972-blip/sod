package com.yugahashimoto.andcode.feature.room

/**
 * Deep links into a group room (Phase 5d): `sod://room/<roomId>`.
 *
 * Pure string handling (no Android Uri) so the exact acceptance rules are unit
 * tested. A deep link only navigates to the room screen; it never sends a
 * message, approves anything, or resumes a turn, so an external app handing
 * the user a link cannot make a member act. Room ids are UUIDs the app
 * generated; anything outside that shape is rejected rather than navigated to.
 */
object RoomDeepLink {
    const val SCHEME = "sod"
    const val HOST = "room"

    private val ROOM_ID_PATTERN = Regex("[A-Za-z0-9][A-Za-z0-9_-]{0,127}")

    /** The canonical link for [roomId], used by notifications. */
    fun uri(roomId: String): String = "$SCHEME://$HOST/$roomId"

    /** The room id named by [uri], or null when it is not a room deep link. */
    fun parse(uri: String?): String? {
        val value = uri?.trim().orEmpty()
        val prefix = "$SCHEME://$HOST/"
        if (!value.startsWith(prefix, ignoreCase = true)) return null
        // No query, fragment, or extra path segments: exactly one id segment.
        val roomId = value.substring(prefix.length)
        return roomId.takeIf { ROOM_ID_PATTERN.matches(it) }
    }
}
