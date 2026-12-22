package com.yugahashimoto.andcode.feature.room

import com.yugahashimoto.andcode.core.security.SecretRedaction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.security.MessageDigest

/**
 * Pure, sequential room orchestration engine (Phase 5a).
 *
 * One writer at a time: turns run strictly one after another from a FIFO queue,
 * so two members never write to the same workspace concurrently. Routing is
 * deterministic ([MentionParser]); limits are hard (hops, turns, per-turn
 * timeout, circuit breaker, daily member-turn budget); stopping is graceful
 * with a recorded summary, never a silent cut.
 *
 * The engine knows nothing about Android, runtimes, or accounts. A
 * [RoomAgentGateway] runs one member turn; Phase 5a tests drive it with fakes.
 */
class RoomEngine(
    members: List<RoomMember>,
    private val policy: RoomPolicy = RoomPolicy(),
    private val gateway: RoomAgentGateway,
    private val clock: () -> Long = System::currentTimeMillis,
    private val roomSummary: String = "",
    /** Persisted transcript to continue from (Phase 5b); seq numbering carries on after it. */
    initialMessages: List<RoomMessage> = emptyList(),
    /** Per-member delta cursors restored from persistence, keyed by member id. */
    initialLastSeenSeq: Map<String, Long> = emptyMap(),
    /** Called synchronously for every newly appended message, so the caller can persist it. */
    private val onMessage: (RoomMessage) -> Unit = {},
) {
    private val membersBySlug: Map<String, RoomMember>
    private val membersById: Map<String, RoomMember>

    init {
        val enabled = members.filter { it.enabled }
        require(enabled.map { it.mentionSlug }.distinct().size == enabled.size) {
            "mention slugs must be unique among enabled members"
        }
        membersBySlug = enabled.associateBy { it.mentionSlug }
        membersById = enabled.associateBy { it.id }
    }

    private val mutex = Mutex()
    private val messages = initialMessages.sortedBy { it.seq }.toMutableList()
    private var nextSeq = (messages.maxOfOrNull { it.seq } ?: 0L) + 1L
    private val lastSeenSeq = initialLastSeenSeq.toMutableMap()
    private var lastUserFingerprint: String? = null
    private var consecutiveFailures = 0
    private var dailyDay = -1L
    private var dailyMemberTurns = 0

    @Volatile
    private var stopRequested = false

    /** Snapshot of the room transcript in seq order (already secret-redacted). */
    fun transcript(): List<RoomMessage> = messages.toList()

    /** Per-member delta cursors, for the caller to persist after a run. */
    fun lastSeenSeqSnapshot(): Map<String, Long> = lastSeenSeq.toMap()

    /** Requests a graceful stop after the current turn, with a recorded summary. */
    fun stop() {
        stopRequested = true
    }

    private data class WorkItem(
        val member: RoomMember,
        val kind: HandoffKind,
        val taskText: String,
        val depth: Int,
        val readOnly: Boolean,
        val memberInitiated: Boolean,
    )

    suspend fun submitUserMessage(text: String): RoomRunOutcome =
        mutex.withLock {
            stopRequested = false
            val fingerprint = fingerprint(text)
            if (fingerprint == lastUserFingerprint) {
                return@withLock outcome(RoomStopReason.DUPLICATE, 0, 0, "Duplicate message ignored.")
            }
            lastUserFingerprint = fingerprint
            append(RoomAuthorKind.USER, null, text, depth = 0)

            val parsed = MentionParser.parse(text, membersBySlug.keys)
            parsed.unknownSlugs.forEach { slug ->
                append(RoomAuthorKind.SYSTEM, null, "Unknown mention @$slug ignored.", depth = 0)
            }

            val queue = ArrayDeque<WorkItem>()
            when {
                parsed.mentions.isNotEmpty() ->
                    parsed.mentions.forEach { mention ->
                        if (mention.isAll) {
                            membersBySlug.values.forEach { member ->
                                queue += WorkItem(member, HandoffKind.ASK, text, 0, readOnly = true, memberInitiated = false)
                            }
                        } else {
                            membersBySlug[mention.slug]?.let { member ->
                                queue += WorkItem(member, mention.kind, text, 0, readOnly = false, memberInitiated = false)
                            }
                        }
                    }
                parsed.unknownSlugs.isNotEmpty() ->
                    return@withLock outcome(
                        RoomStopReason.UNKNOWN_MENTION, 0, 0,
                        "No known member was mentioned; nothing ran.",
                    )
                else -> {
                    val leader = membersBySlug.values.firstOrNull { it.isLeader }
                        ?: return@withLock outcome(
                            RoomStopReason.NO_TARGET, 0, 0,
                            "No mention and no leader; message kept as a note, nothing ran.",
                        )
                    queue += WorkItem(leader, HandoffKind.ASK, text, 0, readOnly = false, memberInitiated = false)
                }
            }

            process(queue)
        }

    private suspend fun process(queue: ArrayDeque<WorkItem>): RoomRunOutcome {
        var turns = 0
        var hops = 0
        var limitReason: RoomStopReason? = null

        while (queue.isNotEmpty()) {
            if (stopRequested) {
                append(RoomAuthorKind.SYSTEM, null, "Stopped by user after $turns turn(s).", depth = 0)
                return outcome(RoomStopReason.STOPPED_BY_USER, turns, hops, "Stopped by user; $turns turn(s) completed.")
            }
            if (turns >= policy.maxTurnsPerUserMessage) {
                limitReason = RoomStopReason.TURN_LIMIT
                break
            }
            val item = queue.removeFirst()
            if (item.memberInitiated && !consumeDailyBudget()) {
                limitReason = RoomStopReason.DAILY_BUDGET
                break
            }

            val delta = messages.filter { it.seq > (lastSeenSeq[item.member.id] ?: 0L) }
            val packet =
                RoomContextBuilder.build(
                    member = item.member,
                    roomSummary = roomSummary,
                    delta = delta,
                    membersById = membersById,
                    taskText = item.taskText,
                    kind = item.kind,
                    charBudget = policy.contextCharBudget,
                )
            lastSeenSeq[item.member.id] = messages.lastOrNull()?.seq ?: 0L
            turns++

            val result =
                try {
                    withTimeoutOrNull(policy.turnTimeoutMillis) {
                        gateway.runTurn(
                            RoomTurnRequest(
                                member = item.member,
                                contextPacket = packet,
                                kind = item.kind,
                                readOnly = item.readOnly || item.member.permission == MemberPermission.READ_ONLY,
                            ),
                        )
                    }
                } catch (e: CancellationException) {
                    append(RoomAuthorKind.SYSTEM, null, "Stopped during @${item.member.mentionSlug}'s turn.", item.depth)
                    throw e
                }

            when (result) {
                null -> {
                    append(RoomAuthorKind.SYSTEM, null, "@${item.member.mentionSlug} timed out.", item.depth)
                    return outcome(RoomStopReason.TIMEOUT, turns, hops, "@${item.member.mentionSlug} timed out.")
                }
                is RoomTurnResult.NeedsApproval -> {
                    // Member output never grants approval; the user decides outside
                    // the member channel (Phase 4 policy governs the action itself).
                    append(
                        RoomAuthorKind.SYSTEM, null,
                        "@${item.member.mentionSlug} needs your approval: ${SecretRedaction.redact(result.description)}",
                        item.depth,
                    )
                    return outcome(
                        RoomStopReason.APPROVAL_REQUIRED, turns, hops,
                        "Waiting for your approval for @${item.member.mentionSlug}.",
                    )
                }
                is RoomTurnResult.Failure -> {
                    consecutiveFailures++
                    append(
                        RoomAuthorKind.SYSTEM, null,
                        "@${item.member.mentionSlug} failed: ${SecretRedaction.redact(result.message)}",
                        item.depth,
                    )
                    if (consecutiveFailures >= policy.circuitBreakerFailures) {
                        return outcome(
                            RoomStopReason.CIRCUIT_BREAKER, turns, hops,
                            "Stopped after $consecutiveFailures consecutive failures.",
                        )
                    }
                }
                is RoomTurnResult.Reply -> {
                    consecutiveFailures = 0
                    val reply = append(RoomAuthorKind.MEMBER, item.member.id, result.text, item.depth)
                    lastSeenSeq[item.member.id] = reply.seq

                    if (MentionParser.isFinalReply(result.text)) continue

                    val parsed = MentionParser.parse(result.text, membersBySlug.keys)
                    parsed.unknownSlugs.forEach { slug ->
                        append(RoomAuthorKind.SYSTEM, null, "Unknown mention @$slug ignored.", item.depth)
                    }
                    var enqueued = false
                    for (mention in parsed.mentions) {
                        val targets =
                            if (mention.isAll) {
                                membersBySlug.values.filter { it.id != item.member.id }
                            } else {
                                listOfNotNull(membersBySlug[mention.slug])
                            }
                        for (target in targets) {
                            if (target.id == item.member.id) {
                                append(RoomAuthorKind.SYSTEM, null, "Self-mention by @${item.member.mentionSlug} ignored.", item.depth)
                                continue
                            }
                            if (item.member.mayMention.isNotEmpty() &&
                                target.mentionSlug !in item.member.mayMention
                            ) {
                                append(
                                    RoomAuthorKind.SYSTEM, null,
                                    "@${item.member.mentionSlug} may not mention @${target.mentionSlug}.",
                                    item.depth,
                                )
                                continue
                            }
                            if (hops >= policy.maxHops) {
                                limitReason = RoomStopReason.HOP_LIMIT
                                continue
                            }
                            hops++
                            enqueued = true
                            queue +=
                                WorkItem(
                                    member = target,
                                    kind = mention.kind,
                                    taskText = result.text,
                                    depth = item.depth + 1,
                                    readOnly = mention.isAll,
                                    memberInitiated = true,
                                )
                        }
                    }
                    // A delegate owns the task until [FINAL]: with no handoff and
                    // no final marker, it continues on the next turn (bounded by
                    // the turn limit above).
                    if (!enqueued && item.kind == HandoffKind.DELEGATE && limitReason == null) {
                        queue.addFirst(item.copy(taskText = "Continue your delegated task. Reply with ${MentionParser.FINAL_MARKER} when done."))
                    }
                }
            }
        }

        val reason = limitReason ?: RoomStopReason.COMPLETED
        val summary =
            when (reason) {
                RoomStopReason.COMPLETED -> "Completed in $turns turn(s), $hops handoff(s)."
                RoomStopReason.HOP_LIMIT -> "Handoff limit (${policy.maxHops}) reached after $turns turn(s)."
                RoomStopReason.TURN_LIMIT -> "Turn limit (${policy.maxTurnsPerUserMessage}) reached."
                RoomStopReason.DAILY_BUDGET -> "Daily member-turn budget reached."
                else -> "Stopped: $reason after $turns turn(s)."
            }
        if (reason != RoomStopReason.COMPLETED) {
            append(RoomAuthorKind.SYSTEM, null, summary, depth = 0)
        }
        return outcome(reason, turns, hops, summary)
    }

    private fun consumeDailyBudget(): Boolean {
        if (policy.dailyMemberTurnBudget == 0) return true
        val day = clock() / 86_400_000L
        if (day != dailyDay) {
            dailyDay = day
            dailyMemberTurns = 0
        }
        if (dailyMemberTurns >= policy.dailyMemberTurnBudget) return false
        dailyMemberTurns++
        return true
    }

    private fun append(
        kind: RoomAuthorKind,
        memberId: String?,
        text: String,
        depth: Int,
    ): RoomMessage {
        val message =
            RoomMessage(
                seq = nextSeq++,
                authorKind = kind,
                authorMemberId = memberId,
                // Redact at rest: a secret a member printed never crosses to
                // another member or persists in the room transcript.
                text = SecretRedaction.redact(text),
                handoffDepth = depth,
                createdAtMillis = clock(),
            )
        messages += message
        onMessage(message)
        return message
    }

    private fun outcome(
        reason: RoomStopReason,
        turns: Int,
        hops: Int,
        summary: String,
    ) = RoomRunOutcome(reason, turns, hops, SecretRedaction.redact(summary))

    private fun fingerprint(text: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(text.trim().toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
}
