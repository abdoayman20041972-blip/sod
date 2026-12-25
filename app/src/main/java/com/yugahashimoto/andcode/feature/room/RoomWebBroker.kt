package com.yugahashimoto.andcode.feature.room

import com.yugahashimoto.andcode.core.security.SecretRedaction
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * One turn waiting on a phase 11 web member's page. Like a manual task, the
 * card rides in the room timeline — but instead of copy/paste, the card
 * hosts the member's own WebView: the owner signs in by hand once (captcha
 * included) in that same window, then the bridge types the secret-redacted
 * [packet] and reads the reply back automatically. The reply returns
 * through this broker exactly like a manual import, as untrusted member
 * text that can never grant approval.
 */
data class PendingWebTask(
    val id: String,
    val roomId: String,
    val memberId: String,
    val memberSlug: String,
    val memberName: String,
    /** Account profile id; names the WebView profile where supported. */
    val accountProfileId: String,
    /** Web preset id, e.g. "glm", "claude" (see [WebPresets]). */
    val preset: String,
    val kind: HandoffKind,
    /** Secret-redacted task packet the bridge types into the page. */
    val packet: String,
    /** Secrets scrubbed out of the packet before it was typed; count/kinds for the card. */
    val redactionCount: Int = 0,
    val redactionKinds: String = "",
)

sealed interface WebTaskDecision {
    /** The bridge read the service's reply back from the page. */
    data class Completed(val reply: String) : WebTaskDecision

    /** The page/bridge failed; the turn fails loudly with this reason. */
    data class Failed(val reason: String) : WebTaskDecision

    /** The owner cancelled this web task; the turn fails honestly. */
    data object Cancelled : WebTaskDecision
}

/**
 * Holds pending web task cards and suspends the member's turn until the
 * card's WebView bridge completes, fails, or the owner cancels. The
 * engine's manual-length timeout and the room stop button both end the
 * wait; a timeout is a failure, never an invented reply and never a silent
 * fallback to a manual member.
 */
class RoomWebBroker {
    private val mutablePending = MutableStateFlow<List<PendingWebTask>>(emptyList())
    val pending: StateFlow<List<PendingWebTask>> = mutablePending.asStateFlow()

    private val waiters = mutableMapOf<String, CompletableDeferred<WebTaskDecision>>()

    suspend fun awaitDecision(rawTask: PendingWebTask): WebTaskDecision {
        // Enforced here, like the manual broker: the packet typed into a
        // consumer web page is secret-redacted even if a caller handed over
        // raw context, and the card can say how much was scrubbed.
        val report = SecretRedaction.redactWithReport(rawTask.packet)
        val task =
            rawTask.copy(
                memberName = SecretRedaction.redact(rawTask.memberName),
                packet = report.text,
                redactionCount = maxOf(rawTask.redactionCount, report.totalCount),
                redactionKinds = rawTask.redactionKinds.ifBlank { report.kindsSummary() },
            )
        val deferred = CompletableDeferred<WebTaskDecision>()
        synchronized(waiters) { waiters[task.id] = deferred }
        mutablePending.update { it + task }
        try {
            return deferred.await()
        } finally {
            synchronized(waiters) { waiters.remove(task.id) }
            mutablePending.update { list -> list.filterNot { it.id == task.id } }
        }
    }

    /** Records the card's outcome; unknown or already-decided ids are ignored. */
    fun decide(
        id: String,
        decision: WebTaskDecision,
    ) {
        val deferred = synchronized(waiters) { waiters[id] } ?: return
        deferred.complete(decision)
    }
}
