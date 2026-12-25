package com.yugahashimoto.andcode.feature.room

import com.yugahashimoto.andcode.data.room.RunEntity
import com.yugahashimoto.andcode.runtime.SubscriptionRateLimit

/**
 * Honest per-member usage for the room counter (Phase 5c, quota freshness 5d).
 *
 * Turns and tokens/cost come only from what the member's tool itself reported
 * on finished runs; a tool that reported nothing shows nulls, which the UI
 * renders as "not reported by the tool" — never an invented zero or quota.
 * [quotaUsedPercent] is the tool's own subscription rate-limit snapshot
 * (Codex/Antigravity/Claude Code report one; OpenCode and manual members do
 * not), and [quotaResetsAtEpochSeconds] its reported reset, when it gives one.
 * [quotaUpdatedAtMillis] is when that snapshot was taken (the snapshot's own
 * timestamp), or when a refresh on room open checked and still found no
 * reported quota; null means no check time is known and the UI says so
 * instead of implying the number is fresh.
 */
data class MemberUsage(
    val memberId: String,
    /** Phase 10: the account/tool this usage belongs to; quota is only ever this account's. */
    val accountProfileId: String? = null,
    val toolId: String? = null,
    val turns: Int,
    val inputTokens: Long?,
    val outputTokens: Long?,
    val reportedCost: Double?,
    val quotaUsedPercent: Float?,
    val quotaResetsAtEpochSeconds: Long?,
    val quotaUpdatedAtMillis: Long? = null,
)

object RoomUsage {
    /**
     * Summarizes [runs] for one member plus the tool's live [rateLimits]
     * snapshot (null when the tool does not report quota). Token/cost totals
     * stay null until at least one run actually reported them.
     * [quotaCheckedAtMillis] is when a refresh last succeeded; it only labels
     * freshness when the snapshot itself carries no timestamp.
     */
    fun summarize(
        memberId: String,
        modelId: String?,
        runs: List<RunEntity>,
        rateLimits: SubscriptionRateLimit?,
        quotaCheckedAtMillis: Long? = null,
        accountProfileId: String? = null,
        toolId: String? = null,
        /**
         * Phase 10: the account profile [rateLimits] was actually read from.
         * The snapshot is shown only when it is this member's own profile;
         * a snapshot from the tool's currently active account is never
         * attributed to a member bound to a different account. Null (the
         * source account is unknown or another member's) shows no quota.
         */
        quotaAccountProfileId: String? = null,
    ): MemberUsage {
        // Runs recorded with an identity (Phase 10) count only for that
        // identity; legacy runs without one count by member id as before.
        val mine =
            runs.filter { run ->
                val accountMatches =
                    run.accountProfileId == null || run.accountProfileId == accountProfileId
                val toolMatches = run.toolId == null || run.toolId == toolId
                run.memberId == memberId && accountMatches && toolMatches
            }
        val ownRateLimits =
            rateLimits?.takeIf {
                accountProfileId != null && quotaAccountProfileId == accountProfileId
            }
        val group = ownRateLimits?.primaryGroup(modelId)
        val peakWindow =
            listOfNotNull(group?.fiveHour, group?.weekly)
                .maxByOrNull { it.usedPercent }
        return MemberUsage(
            memberId = memberId,
            accountProfileId = accountProfileId,
            toolId = toolId,
            turns = mine.count { it.state == RuntimeRoomAgentGateway.RUN_COMPLETED || it.state == RuntimeRoomAgentGateway.RUN_FAILED },
            inputTokens = mine.mapNotNull { it.inputTokens }.takeIf { it.isNotEmpty() }?.sum(),
            outputTokens = mine.mapNotNull { it.outputTokens }.takeIf { it.isNotEmpty() }?.sum(),
            reportedCost = mine.mapNotNull { it.reportedCost }.takeIf { it.isNotEmpty() }?.sum(),
            quotaUsedPercent = peakWindow?.usedPercent,
            quotaResetsAtEpochSeconds = peakWindow?.resetsAtEpochSeconds,
            // Freshness is claimed only for this member's own snapshot or a
            // check that actually read this member's account.
            quotaUpdatedAtMillis =
                ownRateLimits?.updatedAtMs
                    ?: quotaCheckedAtMillis?.takeIf {
                        accountProfileId != null && quotaAccountProfileId == accountProfileId
                    },
        )
    }
}
