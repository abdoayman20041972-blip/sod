package com.yugahashimoto.andcode.feature.room

import com.yugahashimoto.andcode.data.room.RunEntity
import com.yugahashimoto.andcode.runtime.SubscriptionRateLimit

/**
 * Honest per-member usage for the room counter (Phase 5c).
 *
 * Turns and tokens/cost come only from what the member's tool itself reported
 * on finished runs; a tool that reported nothing shows nulls, which the UI
 * renders as "not reported by the tool" — never an invented zero or quota.
 * [quotaUsedPercent] is the tool's own subscription rate-limit snapshot
 * (Codex/Antigravity/Claude Code report one; OpenCode and manual members do
 * not), and [quotaResetsAtEpochSeconds] its reported reset, when it gives one.
 */
data class MemberUsage(
    val memberId: String,
    val turns: Int,
    val inputTokens: Long?,
    val outputTokens: Long?,
    val reportedCost: Double?,
    val quotaUsedPercent: Float?,
    val quotaResetsAtEpochSeconds: Long?,
)

object RoomUsage {
    /**
     * Summarizes [runs] for one member plus the tool's live [rateLimits]
     * snapshot (null when the tool does not report quota). Token/cost totals
     * stay null until at least one run actually reported them.
     */
    fun summarize(
        memberId: String,
        modelId: String?,
        runs: List<RunEntity>,
        rateLimits: SubscriptionRateLimit?,
    ): MemberUsage {
        val mine = runs.filter { it.memberId == memberId }
        val group = rateLimits?.primaryGroup(modelId)
        val peakWindow =
            listOfNotNull(group?.fiveHour, group?.weekly)
                .maxByOrNull { it.usedPercent }
        return MemberUsage(
            memberId = memberId,
            turns = mine.count { it.state == RuntimeRoomAgentGateway.RUN_COMPLETED || it.state == RuntimeRoomAgentGateway.RUN_FAILED },
            inputTokens = mine.mapNotNull { it.inputTokens }.takeIf { it.isNotEmpty() }?.sum(),
            outputTokens = mine.mapNotNull { it.outputTokens }.takeIf { it.isNotEmpty() }?.sum(),
            reportedCost = mine.mapNotNull { it.reportedCost }.takeIf { it.isNotEmpty() }?.sum(),
            quotaUsedPercent = peakWindow?.usedPercent,
            quotaResetsAtEpochSeconds = peakWindow?.resetsAtEpochSeconds,
        )
    }
}
