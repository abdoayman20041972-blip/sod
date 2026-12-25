package com.yugahashimoto.andcode.feature.room

import com.yugahashimoto.andcode.data.room.AccountProfileEntity
import com.yugahashimoto.andcode.runtime.local.AgentPaths
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/*
 * Phase 10: many members of the same tool/model in one room.
 *
 * A tool is not a member and a model is not an account. The stable identity
 * of a turn, a session binding, a run, and a quota snapshot is the triple
 * (memberId, accountProfileId, toolId): five members may share one tool and
 * one model while each stays bound to its own account profile, its own
 * mention slug, its own session, and its own queue slot. Nothing here ever
 * rotates, substitutes, or falls back to another member's account when one
 * account is exhausted or fails — that member fails under its own name and
 * the others are untouched.
 */

/** Stable identity of one room member: who, on which account, through which tool. */
data class MemberIdentity(
    val memberId: String,
    val accountProfileId: String,
    val toolId: String,
) {
    init {
        require(memberId.isNotBlank()) { "memberId must not be blank" }
        require(accountProfileId.isNotBlank()) { "accountProfileId must not be blank" }
        require(toolId.isNotBlank()) { "toolId must not be blank" }
    }
}

/** This member's stable identity triple. */
val RoomMember.identity: MemberIdentity
    get() = MemberIdentity(memberId = id, accountProfileId = accountProfileId, toolId = toolId)

/**
 * Why a roster cannot run as-is, or null when it can. Same tool and same
 * model across members is explicitly fine (that is the point of Phase 10);
 * what must stay unique is each member's id and mention slug (case
 * insensitively, so `@Ali` and `@ali` cannot be two members). Two members
 * may share one account profile only when the owner chose that profile for
 * both — they then honestly share that account's quota, and each still has
 * its own session and queue slot.
 */
fun rosterProblem(members: List<RoomMember>): String? {
    val enabled = members.filter { it.enabled }
    val duplicateId =
        enabled.groupBy { it.id }.entries.firstOrNull { it.value.size > 1 }?.key
    if (duplicateId != null) return "duplicate member id '$duplicateId'"
    val duplicateSlug =
        enabled.groupBy { it.mentionSlug.lowercase() }.entries
            .firstOrNull { it.value.size > 1 }?.value?.first()?.mentionSlug
    if (duplicateSlug != null) return "duplicate mention slug '@$duplicateSlug'"
    val blankIdentity =
        enabled.firstOrNull {
            it.id.isBlank() || it.accountProfileId.isBlank() || it.toolId.isBlank()
        }
    if (blankIdentity != null) {
        return "member '@${blankIdentity.mentionSlug}' has no stable identity"
    }
    return null
}

/**
 * The account id [profile] actually names for a member of [toolId], or null
 * when the profile cannot be that member's account: deleted/mismatched
 * profile, a profile of another tool, or a config reference that names no
 * isolated home of its own (including a ref pointing at another profile's
 * home, and an id that only matches after sanitizing and could therefore
 * collide with another profile's home). The legacy `current` slot is the
 * migrated default account. Null always means "fail explicitly" — never
 * "use whichever account is active".
 */
fun resolvedAccountId(
    profile: AccountProfileEntity?,
    member: RoomMember,
): String? {
    if (profile == null) return null
    if (profile.id != member.accountProfileId || profile.toolId != member.toolId) return null
    val resolved = AgentPaths.accountIdOf(member.toolId, profile.configDirRef) ?: return null
    val expected =
        when {
            profile.configDirRef == CONFIG_DIR_CURRENT -> AgentPaths.DEFAULT_ACCOUNT
            profile.id == AgentPaths.sanitizeAccountId(profile.id) -> profile.id
            else -> null
        }
    return resolved.takeIf { it == expected }
}

/**
 * True only when a quota snapshot taken from [activeAccountId] (the account
 * the tool process is currently signed in as) may be shown as [member]'s
 * quota: the member's own profile must resolve to exactly that account.
 * A snapshot from another account of the same tool is never attributed to
 * this member, and an unresolvable profile gets no quota at all.
 */
fun quotaBelongsToMember(
    member: RoomMember,
    profile: AccountProfileEntity?,
    activeAccountId: String?,
): Boolean {
    if (activeAccountId == null) return false
    return resolvedAccountId(profile, member) == activeAccountId
}

/**
 * Per-member turn queue with a per-tool process lock (Phase 10).
 *
 * One official tool has one local process and one active account at a time,
 * and account switching restarts that process. Two members of the same tool
 * — in this room or in different rooms — must therefore never run turns at
 * the same time: the second would switch the account (and kill the process)
 * under the first. [withTurn] takes the member's own mutex first (a member
 * never overlaps itself, so its session is never entered twice at once),
 * then the tool mutex for official tools (manual members have no process,
 * so they only queue on themselves). Lock order is always member-then-tool,
 * so no deadlock cycle exists. Waiting is a fair FIFO queue per mutex:
 * a queued member keeps its own identity and account; it is never merged
 * into, or substituted by, the member ahead of it.
 */
class MemberTurnGate {
    private val guard = Any()
    private val memberMutexes = mutableMapOf<String, Mutex>()
    private val toolMutexes = mutableMapOf<String, Mutex>()

    private fun mutexFor(
        map: MutableMap<String, Mutex>,
        key: String,
    ): Mutex = synchronized(guard) { map.getOrPut(key) { Mutex() } }

    /** Runs [block] as [identity]'s turn, queued per member and per tool. */
    suspend fun <T> withTurn(
        identity: MemberIdentity,
        block: suspend () -> T,
    ): T {
        val memberMutex = mutexFor(memberMutexes, identity.memberId)
        return memberMutex.withLock {
            if (RoomTools.isManual(identity.toolId)) {
                block()
            } else {
                mutexFor(toolMutexes, identity.toolId).withLock { block() }
            }
        }
    }

    companion object {
        /**
         * Process-wide gate: gateway instances are per room run, but the
         * tool process and its active account are global, so the queue
         * must be global too or two rooms could switch one tool's account
         * under each other's turns.
         */
        val shared: MemberTurnGate = MemberTurnGate()
    }
}
