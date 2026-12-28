package com.yugahashimoto.andcode.feature.room

import com.yugahashimoto.andcode.core.security.SecretRedaction
import com.yugahashimoto.andcode.feature.room.vault.FailureClass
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
 * deterministic ([MentionParser]). There is no fixed handoff limit by
 * default (owner order, 2026-12-27): a positive hop/turn cap in
 * [RoomPolicy] still stops the run, and loop safety otherwise comes from
 * the duplicate-reply stop, the stop button, per-turn timeouts, the
 * circuit breaker, and the daily member-turn budget. Stopping is graceful
 * with a recorded summary, never a silent cut.
 *
 * Fixed coordinator (same order): when the room has a non-external
 * coordinator ([RoomRoles.isCoordinator] — the leader, or a Coordinator /
 * Planner role), every other non-external member's reply returns to the
 * coordinator for inspection instead of executing its mentions directly,
 * even a [MentionParser.FINAL_MARKER] reply. The coordinator may direct
 * several members at once: all of them run before the inspection turns,
 * and an external directed member's answer also returns to the
 * coordinator. A coordinator reply with no mention ends the cycle: any
 * member-initiated work still queued is dropped, so nothing runs after
 * "done", while owner-queued turns are untouched. A read-only turn
 * (@all, or a forced read-only submission) stays read-only through
 * coordinator inspection and directing — routing never escalates it to
 * a write turn. Without a coordinator the old routing is unchanged, and
 * external members keep their Phase 12 boundary either way.
 *
 * The engine knows nothing about Android, runtimes, or accounts. A
 * [RoomAgentGateway] runs one member turn; Phase 5a tests drive it with fakes.
 */
@Suppress("LongParameterList", "LargeClass") // Engine wiring plus coordinator routing in one sequential owner.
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
    /** Called as each turn starts, so the caller can show a live task card. */
    private val onTurnStart: (member: RoomMember, kind: HandoffKind, readOnly: Boolean) -> Unit = { _, _, _ -> },
    /**
     * Phase 5d: every turn of this submission stays read-only. A resume
     * follow-up to an interrupted read-only turn must not silently become a
     * write turn just because it names one member.
     */
    private val forceReadOnly: Boolean = false,
    /**
     * Called when building a member's packet scrubbed secrets out of it (5f),
     * so the caller can audit the redaction (count/kinds only). The packet
     * itself is already scrubbed either way.
     */
    private val onPacketRedaction: (RoomMember, SecretRedaction.RedactionReport) -> Unit = { _, _ -> },
    /**
     * Live "needs you" producer hook: called for every recorded member
     * failure (a classified gateway failure, or a turn timeout as
     * [FailureClass.NETWORK]) with the secret-redacted message and how
     * many of that member's turns remain queued, so the caller can
     * persist the inbox item at failure time. Owner-cancelled and
     * empty-reply failures ([RoomTurnResult.Failure.recordInNeedsYou]
     * false) never reach this callback.
     */
    private val onMemberFailure: (
        member: RoomMember,
        failure: FailureClass,
        redactedMessage: String,
        queuedCount: Int,
    ) -> Unit = { _, _, _, _ -> },
) {
    private val membersBySlug: Map<String, RoomMember>
    private val membersById: Map<String, RoomMember>

    /**
     * The room's designated coordinator, if any: the non-external leader
     * first, else the first non-external member whose stored role names
     * the Coordinator or Planner preset. An external member never
     * coordinates (Phase 12 role ceiling), even if a stored row marks it
     * leader or gives it a coordinator role. One designated coordinator
     * only: any other coordinator-role member's replies still return here.
     */
    private val coordinatorMember: RoomMember?

    init {
        val enabled = members.filter { it.enabled }
        // Phase 10: same tool/model across members is fine; identity is not
        // shareable. Member ids and mention slugs (case-insensitively) must
        // be unique, or @ routing and per-member state could cross members.
        val problem = rosterProblem(enabled)
        require(problem == null) { problem.orEmpty() }
        membersBySlug = enabled.associateBy { it.mentionSlug }
        membersById = enabled.associateBy { it.id }
        val coordinators = enabled.filter { !RoomTools.isExternal(it.toolId) && RoomRoles.isCoordinator(it) }
        coordinatorMember = coordinators.firstOrNull { it.isLeader } ?: coordinators.firstOrNull()
    }

    private val mutex = Mutex()
    private val messages = initialMessages.sortedBy { it.seq }.toMutableList()
    private var nextSeq = (messages.maxOfOrNull { it.seq } ?: 0L) + 1L
    private val lastSeenSeq = initialLastSeenSeq.toMutableMap()
    private var lastUserFingerprint: String? = null

    /** Phase 10: consecutive failures per member id; one member's failures never trip another's breaker. */
    private val consecutiveFailures = mutableMapOf<String, Int>()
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
        /**
         * Who regains control when this item finishes: an ask returns control to
         * its asker, and a delegate returns control to its delegator after
         * [MentionParser.FINAL_MARKER]. Null when control returns to the room.
         */
        val resume: WorkItem? = null,
        /**
         * True when the coordinator directed this turn: its answer returns
         * to the coordinator behind the other directed turns, never ahead
         * of a directed member still waiting to run.
         */
        val coordinatorDirected: Boolean = false,
        /**
         * True for the coordinator's inspection turn (including its
         * resume after a directed external member). At most one such
         * turn is queued: later directed replies merge into it, so the
         * coordinator inspects the whole batch once and its directing
         * reply can neither be cancelled by a stale second inspection
         * nor run a directed member twice.
         */
        val coordinatorInspection: Boolean = false,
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
                                queue +=
                                    WorkItem(
                                        member,
                                        mention.kind,
                                        text,
                                        0,
                                        readOnly = forceReadOnly,
                                        memberInitiated = false,
                                    )
                            }
                        }
                    }
                parsed.unknownSlugs.isNotEmpty() ->
                    return@withLock outcome(
                        RoomStopReason.UNKNOWN_MENTION,
                        0,
                        0,
                        "No known member was mentioned; nothing ran.",
                    )
                else -> {
                    // No mention: the leader takes it, else the fixed
                    // coordinator. Role ceiling (Phase 12): an external
                    // member never leads or coordinates, even if a stored
                    // row marks it leader.
                    val leader =
                        coordinatorMember
                            ?: return@withLock outcome(
                                RoomStopReason.NO_TARGET,
                                0,
                                0,
                                "No mention and no leader; message kept as a note, nothing ran.",
                            )
                    queue +=
                        WorkItem(
                            leader,
                            HandoffKind.ASK,
                            text,
                            0,
                            readOnly = forceReadOnly,
                            memberInitiated = false,
                        )
                }
            }

            process(queue)
        }

    /** Mutable counters for one [process] run, shared by its step helpers. */
    private class RunState {
        var turns = 0
        var hops = 0
        var limitReason: RoomStopReason? = null

        /**
         * Each member's previous normalized reply in this run. The loop
         * guard is narrow: only a member repeating its own immediately
         * previous reply, in a form that would route work onward again,
         * is blocked — and only that routing is dropped, never the whole
         * queue. A repeated final answer, or a repeat after other work,
         * is not a loop.
         */
        val lastReplyByMember = mutableMapOf<String, String>()

        /** True once a hard limit (turns / daily budget) ends the run. */
        var halted = false
    }

    private suspend fun process(queue: ArrayDeque<WorkItem>): RoomRunOutcome {
        val state = RunState()
        var terminal: RoomRunOutcome? = null
        while (queue.isNotEmpty() && terminal == null && !state.halted) {
            terminal = processNext(queue, state)
        }
        return terminal ?: finishRun(state)
    }

    /**
     * Runs a single queued turn. Returns the terminal outcome when the run
     * must stop immediately (user stop, timeout, approval, circuit breaker),
     * or null to keep going, or to finish through [finishRun] after a hard
     * limit halted the run.
     */
    private suspend fun processNext(
        queue: ArrayDeque<WorkItem>,
        state: RunState,
    ): RoomRunOutcome? {
        if (stopRequested) {
            append(RoomAuthorKind.SYSTEM, null, "Stopped by user after ${state.turns} turn(s).", depth = 0)
            return outcome(
                RoomStopReason.STOPPED_BY_USER,
                state.turns,
                state.hops,
                "Stopped by user; ${state.turns} turn(s) completed.",
            )
        }
        if (policy.maxTurnsPerUserMessage > 0 && state.turns >= policy.maxTurnsPerUserMessage) {
            state.limitReason = RoomStopReason.TURN_LIMIT
            state.halted = true
            return null
        }
        val item = queue.removeFirst()
        if (item.memberInitiated && !consumeDailyBudget()) {
            state.limitReason = RoomStopReason.DAILY_BUDGET
            state.halted = true
            return null
        }

        val packet = buildContextPacket(item)
        state.turns++
        onTurnStart(item.member, item.kind, item.readOnly)
        val result = runTurn(item, packet)
        return handleTurnResult(item, result, queue, state)
    }

    /** Builds the member's delta context packet and advances its cursor. */
    private fun buildContextPacket(item: WorkItem): String {
        val delta = messages.filter { it.seq > (lastSeenSeq[item.member.id] ?: 0L) }
        val built =
            RoomContextBuilder.buildWithReport(
                member = item.member,
                roomSummary = roomSummary,
                delta = delta,
                membersById = membersById,
                taskText = item.taskText,
                kind = item.kind,
                charBudget = policy.contextCharBudget,
            )
        if (built.redaction.hasSecrets) onPacketRedaction(item.member, built.redaction)
        lastSeenSeq[item.member.id] = messages.lastOrNull()?.seq ?: 0L
        return built.text
    }

    /** Runs one gateway turn under the per-turn timeout; null means it timed out. */
    private suspend fun runTurn(
        item: WorkItem,
        packet: String,
    ): RoomTurnResult? {
        // A manual experimental member waits on the owner carrying the packet
        // out and pasting the reply back, and a web member may wait on the
        // owner signing in by hand, so both get the manual timeout, not the
        // official tool turn timeout. The GLM API member answers directly.
        // An external member (Phase 12) is a real transport with
        // cancellation, so it keeps the turn timeout.
        val timeoutMillis =
            if (RoomTools.isManual(item.member.toolId) || RoomTools.isWeb(item.member.toolId)) {
                policy.manualTurnTimeoutMillis
            } else {
                policy.turnTimeoutMillis
            }
        return try {
            withTimeoutOrNull(timeoutMillis) {
                gateway.runTurn(
                    RoomTurnRequest(
                        member = item.member,
                        contextPacket = packet,
                        kind = item.kind,
                        readOnly =
                            item.readOnly ||
                                item.member.permission == MemberPermission.READ_ONLY ||
                                RoomTools.isExternal(item.member.toolId),
                    ),
                )
            }
        } catch (e: CancellationException) {
            append(RoomAuthorKind.SYSTEM, null, "Stopped during @${item.member.mentionSlug}'s turn.", item.depth)
            throw e
        }
    }

    /** Applies one turn's result; a non-null return ends the run immediately. */
    private fun handleTurnResult(
        item: WorkItem,
        result: RoomTurnResult?,
        queue: ArrayDeque<WorkItem>,
        state: RunState,
    ): RoomRunOutcome? {
        return when (result) {
            null -> {
                // Phase 10: a timeout is this member's failure, not the
                // room's. Queued members of the same tool/model still run
                // under their own accounts; the outcome still reports it.
                val timeoutMessage = "@${item.member.mentionSlug} timed out."
                append(RoomAuthorKind.SYSTEM, null, timeoutMessage, item.depth)
                if (state.limitReason == null) state.limitReason = RoomStopReason.TIMEOUT
                recordMemberFailure(item, queue, state)
                onMemberFailure(
                    item.member,
                    FailureClass.NETWORK,
                    SecretRedaction.redact(timeoutMessage),
                    queue.count { it.member.id == item.member.id },
                )
                null
            }
            is RoomTurnResult.NeedsApproval -> {
                // Member output never grants approval; the user decides outside
                // the member channel (Phase 4 policy governs the action itself).
                append(
                    RoomAuthorKind.SYSTEM,
                    null,
                    "@${item.member.mentionSlug} needs your approval: ${SecretRedaction.redact(result.description)}",
                    item.depth,
                )
                outcome(
                    RoomStopReason.APPROVAL_REQUIRED,
                    state.turns,
                    state.hops,
                    "Waiting for your approval for @${item.member.mentionSlug}.",
                )
            }
            is RoomTurnResult.Failure -> {
                handleFailure(item, result, queue, state)
                null
            }
            is RoomTurnResult.Reply -> handleReply(item, result, queue, state)
        }
    }

    /**
     * Records a failed turn. Phase 10: the breaker is per member — when a
     * member trips it (quota exhausted, signed out, tool broken), only that
     * member's queued turns are dropped. Other members, including members
     * of the same tool/model on other accounts, keep their queued turns;
     * nothing rotates this member's work onto another account.
     */
    private fun handleFailure(
        item: WorkItem,
        result: RoomTurnResult.Failure,
        queue: ArrayDeque<WorkItem>,
        state: RunState,
    ) {
        val redactedMessage = SecretRedaction.redact(result.message)
        append(
            RoomAuthorKind.SYSTEM,
            null,
            "@${item.member.mentionSlug} failed: $redactedMessage",
            item.depth,
        )
        recordMemberFailure(item, queue, state)
        if (result.recordInNeedsYou) {
            onMemberFailure(
                item.member,
                result.failure,
                redactedMessage,
                queue.count { it.member.id == item.member.id },
            )
        }
    }

    /** Counts one failure against [item]'s member only; trips only that member. */
    private fun recordMemberFailure(
        item: WorkItem,
        queue: ArrayDeque<WorkItem>,
        state: RunState,
    ) {
        val failures = (consecutiveFailures[item.member.id] ?: 0) + 1
        consecutiveFailures[item.member.id] = failures
        if (failures >= policy.circuitBreakerFailures) {
            queue.removeAll { it.member.id == item.member.id }
            if (state.limitReason == null) state.limitReason = RoomStopReason.CIRCUIT_BREAKER
            append(
                RoomAuthorKind.SYSTEM,
                null,
                "@${item.member.mentionSlug} stopped after $failures consecutive failures; " +
                    "other members continue.",
                item.depth,
            )
        }
    }

    /**
     * Records a reply and routes it onward. A non-null return would end
     * the run immediately; reply routing itself never does — the narrow
     * duplicate guard drops one routing, not the queue.
     *
     * With a designated coordinator, a non-coordinator, non-external
     * member's reply goes to the coordinator for inspection — its mentions
     * are not executed directly, and even [MentionParser.FINAL_MARKER]
     * does not end the cycle before the coordinator sees it. The
     * coordinator's own mentions all route, every directed answer returns
     * for inspection, and a coordinator reply with no routable mention
     * (or [MentionParser.FINAL_MARKER]) ends the cycle, dropping queued
     * member-initiated work. Without a coordinator, routing is the old
     * behavior exactly. External members are unchanged either way.
     */
    private fun handleReply(
        item: WorkItem,
        result: RoomTurnResult.Reply,
        queue: ArrayDeque<WorkItem>,
        state: RunState,
    ): RoomRunOutcome? {
        consecutiveFailures[item.member.id] = 0
        val reply = append(RoomAuthorKind.MEMBER, item.member.id, result.text, item.depth)
        lastSeenSeq[item.member.id] = reply.seq
        val coordinator = coordinatorMember
        return when {
            RoomTools.isExternal(item.member.toolId) -> {
                handleExternalReply(item, result.text, queue)
                null
            }
            // Narrow loop guard: the same member repeating its own
            // immediately previous reply, where routing it would send
            // the same work onward again, is a loop. Drop only that
            // routing; queued turns from anyone else still run, and a
            // coordinator still inspects the repeated reply.
            isRepeatedRoutingReply(item, result.text, coordinator != null, state) -> {
                handleRepeatedReply(item, result.text, coordinator, queue, state)
                null
            }
            coordinator != null && item.member.id != coordinator.id -> {
                routeReplyToCoordinator(item, coordinator, result.text, queue, state)
                null
            }
            coordinator != null -> {
                handleCoordinatorReply(item, result.text, queue, state)
                null
            }
            MentionParser.isFinalReply(result.text) -> {
                // Delegate finished: control returns to the delegator.
                item.resume?.let { queue.addFirst(it) }
                null
            }
            else -> {
                val enqueued = routeMentions(item, result.text, queue, state)
                if (!enqueued && state.limitReason == null) {
                    when {
                        // A delegate owns the task until [FINAL]: with no
                        // handoff and no final marker, it continues on the
                        // next turn (bounded by the duplicate stop and any
                        // positive turn cap).
                        item.kind == HandoffKind.DELEGATE ->
                            queue.addFirst(
                                item.copy(
                                    taskText =
                                        "Continue your delegated task. Reply with " +
                                            "${MentionParser.FINAL_MARKER} when done.",
                                ),
                            )
                        // An ask answered: control returns to the asker.
                        item.resume != null -> queue.addFirst(item.resume)
                    }
                }
                null
            }
        }
    }

    /**
     * Phase 12 boundary: external speech is data, never a command. Its
     * mentions route nothing, its [FINAL] ends nothing, it cannot
     * continue a delegation, and approval-sounding text grants no
     * approval. Control simply returns to whoever asked — behind the
     * other coordinator-directed turns when the coordinator sent this
     * member, so a waiting directed member still runs before the
     * coordinator can end the cycle.
     */
    private fun handleExternalReply(
        item: WorkItem,
        replyText: String,
        queue: ArrayDeque<WorkItem>,
    ) {
        item.resume?.let { resume ->
            if (item.coordinatorDirected) {
                // Merge into a queued inspection instead of queueing a
                // second coordinator turn behind it.
                val merged =
                    mergeIntoQueuedInspection(
                        queue,
                        "@${item.member.mentionSlug} (external) also replied; " +
                            "inspect that reply too.\n\nReply:\n$replyText",
                        item.readOnly,
                    )
                if (!merged) queue += resume.copy(coordinatorInspection = true)
            } else {
                queue.addFirst(resume)
            }
        }
    }

    /**
     * A repeated routing reply: drop only that routing, note it visibly,
     * and still return control — to the coordinator for inspection, or to
     * whoever was waiting on this member.
     */
    private fun handleRepeatedReply(
        item: WorkItem,
        replyText: String,
        coordinator: RoomMember?,
        queue: ArrayDeque<WorkItem>,
        state: RunState,
    ) {
        append(
            RoomAuthorKind.SYSTEM,
            null,
            "@${item.member.mentionSlug} repeated the same reply; not routing it again.",
            item.depth,
        )
        if (state.limitReason == null) state.limitReason = RoomStopReason.DUPLICATE
        if (coordinator != null && item.member.id != coordinator.id) {
            routeReplyToCoordinator(item, coordinator, replyText, queue, state)
        } else if (item.resume != null) {
            queue.addFirst(item.resume)
        }
    }

    /**
     * The coordinator directs: every mention routes, and every directed
     * member's answer returns here for inspection — external members
     * included. A reply with no routable mention ends the cycle:
     * member-initiated work still queued is dropped so nothing runs after
     * "done", while owner-queued turns stay. No delegate continuation.
     */
    private fun handleCoordinatorReply(
        item: WorkItem,
        replyText: String,
        queue: ArrayDeque<WorkItem>,
        state: RunState,
    ) {
        val directed = !MentionParser.isFinalReply(replyText) && routeMentions(item, replyText, queue, state, forceResume = true)
        if (directed) {
            // Directing supersedes any stale queued inspection: it must
            // not run after this and cancel or repeat the directing.
            queue.removeAll { it.coordinatorInspection }
        } else {
            queue.removeAll { it.memberInitiated }
        }
    }

    /**
     * Queues the coordinator to inspect a member's reply and direct what
     * happens next. System routing, not the member's own mention, so the
     * member's mention allowlist does not apply; a positive hop cap still
     * does. The member's pending resume is not queued separately: this
     * coordinator turn is the return of control.
     */
    private fun routeReplyToCoordinator(
        item: WorkItem,
        coordinator: RoomMember,
        replyText: String,
        queue: ArrayDeque<WorkItem>,
        state: RunState,
    ) {
        // One inspection per batch: a later directed reply merges into
        // the queued inspection instead of queueing a second coordinator
        // turn behind it, whose end/repeat/re-direct would cancel,
        // drop, or duplicate the first inspection's directing.
        val merged =
            mergeIntoQueuedInspection(
                queue,
                "@${item.member.mentionSlug} also replied; inspect that reply too." +
                    "\n\nReply:\n$replyText",
                item.readOnly,
            )
        if (merged) return
        if (policy.maxHops > 0 && state.hops >= policy.maxHops) {
            state.limitReason = RoomStopReason.HOP_LIMIT
            return
        }
        state.hops++
        // Appended, not queued first: directed members still waiting run
        // before this inspection, so the coordinator cannot end the cycle
        // before a member it named has run.
        queue +=
            WorkItem(
                member = coordinator,
                kind = HandoffKind.ASK,
                taskText =
                    "@${item.member.mentionSlug} replied; inspect the reply below and direct " +
                        "what happens next. Their mentions were not executed directly. Mention " +
                        "the next member (@slug) to continue, or reply without mentioning " +
                        "anyone to end the cycle.\n\nReply:\n$replyText",
                depth = item.depth + 1,
                // A read-only turn stays read-only through inspection:
                // @all must not escalate to a write turn via the
                // coordinator.
                readOnly = item.readOnly || forceReadOnly,
                memberInitiated = true,
                coordinatorInspection = true,
            )
    }

    /**
     * Merges [note] into the queued coordinator inspection, if any, and
     * reports whether it did. Read-only only ever tightens.
     */
    private fun mergeIntoQueuedInspection(
        queue: ArrayDeque<WorkItem>,
        note: String,
        readOnly: Boolean,
    ): Boolean {
        val index = queue.indexOfFirst { it.coordinatorInspection }
        if (index < 0) return false
        val existing = queue[index]
        queue[index] =
            existing.copy(
                taskText = existing.taskText + "\n\n" + note,
                readOnly = existing.readOnly || readOnly || forceReadOnly,
            )
        return true
    }

    /**
     * True when [item]'s reply repeats that member's immediately previous
     * reply in this run and routing it would send work onward again (a
     * known mention, or a delegate continuation with no coordinator to
     * inspect it). Records the reply either way. A repeated final answer
     * routes nothing, so it is never blocked.
     */
    private fun isRepeatedRoutingReply(
        item: WorkItem,
        replyText: String,
        hasCoordinator: Boolean,
        state: RunState,
    ): Boolean {
        val normalized = normalizeReply(replyText)
        val repeated = normalized.isNotEmpty() && state.lastReplyByMember.put(item.member.id, normalized) == normalized
        if (!repeated) return false
        val mentions = MentionParser.parse(replyText, membersBySlug.keys).mentions
        val delegateContinuation = !hasCoordinator && item.kind == HandoffKind.DELEGATE && !MentionParser.isFinalReply(replyText)
        return mentions.isNotEmpty() || delegateContinuation
    }

    /** Queues every routable mention in a reply; true when anything was queued. */
    private fun routeMentions(
        item: WorkItem,
        replyText: String,
        queue: ArrayDeque<WorkItem>,
        state: RunState,
        forceResume: Boolean = false,
    ): Boolean {
        val parsed = MentionParser.parse(replyText, membersBySlug.keys)
        parsed.unknownSlugs.forEach { slug ->
            append(RoomAuthorKind.SYSTEM, null, "Unknown mention @$slug ignored.", item.depth)
        }
        var enqueued = false
        var resumeAttached = false
        for (mention in parsed.mentions) {
            for (target in mentionTargets(mention, item.member)) {
                // Only the first queued handoff carries the return of
                // control, so one reply mentioning several members resumes
                // the asker once — except the coordinator directing, where
                // every directed member's answer must return for
                // inspection, external members included.
                val resume =
                    if (forceResume || !resumeAttached) {
                        resumeFor(item, mention.kind, forceResume)
                    } else {
                        null
                    }
                val routed =
                    routeToTarget(item, mention, target, replyText, queue, state, resume, forceResume)
                enqueued = enqueued || routed
                resumeAttached = resumeAttached || (routed && resume != null)
            }
        }
        return enqueued
    }

    /** Members a mention addresses: everyone but the author for `@all`. */
    private fun mentionTargets(
        mention: MentionParser.ParsedMention,
        source: RoomMember,
    ): List<RoomMember> {
        return if (mention.isAll) {
            membersBySlug.values.filter { it.id != source.id }
        } else {
            listOfNotNull(membersBySlug[mention.slug])
        }
    }

    /**
     * Who regains control after a handoff of [kind] from [item]: a delegate
     * returns to its delegator after [FINAL]; an ask returns to its asker when
     * the asker itself holds a task (delegate, or a pending return). A plain
     * ask from a plain ask returns to the room. [forceResume] is the
     * coordinator directing: control always returns to the coordinator, so
     * even an external member's answer comes back for inspection (a
     * non-external member's reply returns through
     * [routeReplyToCoordinator] instead, and its resume is not queued).
     */
    private fun resumeFor(
        item: WorkItem,
        kind: HandoffKind,
        forceResume: Boolean = false,
    ): WorkItem? {
        val returns =
            forceResume ||
                kind == HandoffKind.DELEGATE ||
                item.kind == HandoffKind.DELEGATE ||
                item.resume != null
        if (!returns) return null
        return item.copy(
            taskText =
                "Control returns to you: the member you handed off to has answered. " +
                    "Continue your task and reply with ${MentionParser.FINAL_MARKER} when done.",
            memberInitiated = true,
        )
    }

    /**
     * Queues one handoff unless a routing limit rejects it (self-mention,
     * the author's mention allowlist, or the hop limit); true when queued.
     */
    private fun routeToTarget(
        item: WorkItem,
        mention: MentionParser.ParsedMention,
        target: RoomMember,
        replyText: String,
        queue: ArrayDeque<WorkItem>,
        state: RunState,
        resume: WorkItem?,
        coordinatorDirected: Boolean = false,
    ): Boolean {
        return when {
            target.id == item.member.id -> {
                append(RoomAuthorKind.SYSTEM, null, "Self-mention by @${item.member.mentionSlug} ignored.", item.depth)
                false
            }
            item.member.mayMention.isNotEmpty() && target.mentionSlug !in item.member.mayMention -> {
                append(
                    RoomAuthorKind.SYSTEM,
                    null,
                    "@${item.member.mentionSlug} may not mention @${target.mentionSlug}.",
                    item.depth,
                )
                false
            }
            policy.maxHops > 0 && state.hops >= policy.maxHops -> {
                state.limitReason = RoomStopReason.HOP_LIMIT
                false
            }
            else -> {
                state.hops++
                queue +=
                    WorkItem(
                        member = target,
                        kind = mention.kind,
                        taskText = replyText,
                        depth = item.depth + 1,
                        // Read-only propagates: a handoff out of a
                        // read-only turn (@all, forced read-only) is
                        // itself read-only, whoever routes it.
                        readOnly = item.readOnly || mention.isAll || forceReadOnly,
                        memberInitiated = true,
                        resume = resume,
                        coordinatorDirected = coordinatorDirected,
                    )
                true
            }
        }
    }

    /** Closes a run that drained its queue or hit a hard limit, with a summary. */
    private fun finishRun(state: RunState): RoomRunOutcome {
        val reason = state.limitReason ?: RoomStopReason.COMPLETED
        val summary =
            when (reason) {
                RoomStopReason.COMPLETED -> "Completed in ${state.turns} turn(s), ${state.hops} handoff(s)."
                RoomStopReason.HOP_LIMIT -> "Handoff limit (${policy.maxHops}) reached after ${state.turns} turn(s)."
                RoomStopReason.TURN_LIMIT -> "Turn limit (${policy.maxTurnsPerUserMessage}) reached."
                RoomStopReason.DAILY_BUDGET -> "Daily member-turn budget reached."
                RoomStopReason.DUPLICATE ->
                    "A member repeated the same reply; that routing was dropped as a loop."
                else -> "Stopped: $reason after ${state.turns} turn(s)."
            }
        if (reason != RoomStopReason.COMPLETED) {
            append(RoomAuthorKind.SYSTEM, null, summary, depth = 0)
        }
        return outcome(reason, state.turns, state.hops, summary)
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
}

/** Reply normal form for the duplicate loop guard. */
private fun normalizeReply(text: String): String =
    text.lowercase()
        .replace(Regex("[\u064B-\u065F\u0670\u0640]"), "")
        .replace(Regex("\\s+"), " ")
        .trim()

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
