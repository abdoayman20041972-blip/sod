package com.yugahashimoto.andcode.core.notification

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.yugahashimoto.andcode.MainActivity
import com.yugahashimoto.andcode.R
import com.yugahashimoto.andcode.core.api.PermissionRequest
import com.yugahashimoto.andcode.core.api.QuestionRequest
import com.yugahashimoto.andcode.core.diagnostics.StallDiagnosis
import com.yugahashimoto.andcode.core.diagnostics.explain
import com.yugahashimoto.andcode.core.security.ApprovalPolicy
import com.yugahashimoto.andcode.core.security.SecretRedaction
import com.yugahashimoto.andcode.feature.room.RoomDeepLink
import com.yugahashimoto.andcode.runtime.PermissionResponse

class RuntimeNotificationHelper(private val context: Context) {
    private val manager = NotificationManagerCompat.from(context)

    init {
        ensureChannels()
    }

    fun notifyPermission(
        request: PermissionRequest,
        chatTitle: String?,
        runtimeId: String,
    ) {
        if (!canPostNotifications()) return
        val openIntent =
            pendingActivityIntent(
                requestCode = request.id.hashCode(),
                extras =
                    mapOf(
                        EXTRA_OPEN_ACTIVITY to true,
                        EXTRA_TARGET_SESSION_ID to request.sessionId,
                        EXTRA_RUNTIME_ID to runtimeId,
                    ),
            )
        val allowOnce = permissionActionIntent(request, runtimeId, PermissionResponse.ONCE, remember = false)
        val allowAlways = permissionActionIntent(request, runtimeId, PermissionResponse.ALWAYS, remember = true)
        val reject = permissionActionIntent(request, runtimeId, PermissionResponse.REJECT, remember = false)

        val builder =
            NotificationCompat.Builder(context, CHANNEL_APPROVALS)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(
                    context.getString(R.string.notification_approval_title) + " · " +
                        SecretRedaction.redact(
                            chatTitle?.takeIf(String::isNotBlank) ?: context.getString(R.string.new_chat),
                        ),
                )
                .setContentText(ApprovalPolicy.displayText(request.permission))
                .setStyle(
                    NotificationCompat.BigTextStyle().bigText(
                        buildString {
                            append(
                                SecretRedaction.redact(
                                    chatTitle?.takeIf(String::isNotBlank)
                                        ?: context.getString(R.string.new_chat),
                                ),
                            )
                            append('\n')
                            append(ApprovalPolicy.displayText(request.permission))
                            if (request.patterns.isNotEmpty()) {
                                append('\n')
                                append(request.patterns.joinToString("\n") { ApprovalPolicy.displayText(it) })
                            }
                        },
                    ),
                )
                .setContentIntent(openIntent)
                .setAutoCancel(true)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .addAction(0, context.getString(R.string.allow_once), allowOnce)
        // As on the approval card: offered only when the answer can keep something.
        if (ApprovalPolicy.mayAlwaysAllow(request)) {
            builder.addAction(0, context.getString(R.string.always_allow), allowAlways)
        }
        val notification = builder.addAction(0, context.getString(R.string.reject), reject).build()

        safeNotify(permissionNotificationId(request.id), notification)
    }

    fun notifyQuestion(
        request: QuestionRequest,
        chatTitle: String?,
        runtimeId: String,
    ) {
        if (!canPostNotifications()) return
        val openIntent =
            pendingActivityIntent(
                requestCode = ("question:" + request.id).hashCode(),
                extras =
                    mapOf(
                        EXTRA_OPEN_CHAT to true,
                        EXTRA_TARGET_SESSION_ID to request.sessionId,
                        EXTRA_RUNTIME_ID to runtimeId,
                    ),
            )
        val prompt =
            request.questions.firstOrNull()?.question?.takeIf(String::isNotBlank)
                ?.let(SecretRedaction::redact)
        val notification =
            NotificationCompat.Builder(context, CHANNEL_APPROVALS)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(
                    context.getString(R.string.notification_question_title) + " · " +
                        SecretRedaction.redact(
                            chatTitle?.takeIf(String::isNotBlank) ?: context.getString(R.string.new_chat),
                        ),
                )
                .setContentText(prompt ?: context.getString(R.string.notification_question_body))
                .setStyle(
                    NotificationCompat.BigTextStyle().bigText(
                        buildString {
                            append(
                                SecretRedaction.redact(
                                    chatTitle?.takeIf(String::isNotBlank)
                                        ?: context.getString(R.string.new_chat),
                                ),
                            )
                            if (prompt != null) {
                                append('\n')
                                append(prompt)
                            }
                        },
                    ),
                )
                .setContentIntent(openIntent)
                .setAutoCancel(true)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .build()

        safeNotify(questionNotificationId(request.id), notification)
    }

    fun notifySessionComplete(
        sessionId: String,
        chatTitle: String?,
        runtimeId: String,
    ) {
        cancelStalled(sessionId)
        if (!canPostNotifications()) return
        val intent =
            pendingActivityIntent(
                requestCode = ("complete:" + sessionId).hashCode(),
                extras =
                    mapOf(
                        EXTRA_OPEN_CHAT to true,
                        EXTRA_TARGET_SESSION_ID to sessionId,
                        EXTRA_RUNTIME_ID to runtimeId,
                    ),
            )
        val notification =
            NotificationCompat.Builder(context, CHANNEL_STATUS)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(context.getString(R.string.notification_complete_title))
                .setContentText(
                    context.getString(
                        R.string.notification_complete_body,
                        SecretRedaction.redact(
                            chatTitle?.takeIf(String::isNotBlank) ?: context.getString(R.string.new_chat),
                        ),
                    ),
                )
                .setContentIntent(intent)
                .setAutoCancel(true)
                .build()
        safeNotify(statusNotificationId(sessionId, "done"), notification)
    }

    fun notifySessionError(
        sessionId: String?,
        message: String?,
        runtimeId: String,
    ) {
        sessionId?.let(::cancelStalled)
        if (!canPostNotifications()) return
        val intent =
            pendingActivityIntent(
                requestCode = ("error:" + (sessionId ?: "error")).hashCode(),
                extras =
                    mapOf(
                        EXTRA_OPEN_ACTIVITY to true,
                        EXTRA_TARGET_SESSION_ID to (sessionId.orEmpty()),
                        EXTRA_RUNTIME_ID to runtimeId,
                    ),
            )
        val notification =
            NotificationCompat.Builder(context, CHANNEL_STATUS)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(context.getString(R.string.notification_error_title))
                .setContentText(message?.let(SecretRedaction::redact) ?: context.getString(R.string.notification_error_body))
                .setContentIntent(intent)
                .setAutoCancel(true)
                .build()
        safeNotify(statusNotificationId(sessionId ?: "error", "err"), notification)
    }

    /**
     * Tells the user a scheduled run never started, and why.
     *
     * A schedule the user is not watching is exactly the case where a failure has to come to them:
     * without this the only trace is a row in the run history nobody thinks to open, and the
     * schedule looks like it simply stopped working. Unlike the session notices this one is posted
     * whatever runtime is on screen, because there is no session to have been watching.
     */
    fun notifyScheduleNotStarted(
        scheduleId: String,
        scheduleName: String,
        reason: String,
    ) {
        if (!canPostNotifications()) return
        val intent =
            pendingActivityIntent(
                requestCode = ("schedule:$scheduleId").hashCode(),
                extras = mapOf(EXTRA_OPEN_ACTIVITY to true),
            )
        val notification =
            NotificationCompat.Builder(context, CHANNEL_STATUS)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(context.getString(R.string.notification_schedule_not_started_title))
                .setContentText(
                    context.getString(
                        R.string.notification_schedule_not_started_body,
                        SecretRedaction.redact(scheduleName),
                        SecretRedaction.redact(reason),
                    ),
                )
                // Every miss carries the same title, so the schedule has to be named in the
                // expanded text too or two of them are indistinguishable in the shade.
                .setStyle(
                    NotificationCompat.BigTextStyle().bigText(
                        "${SecretRedaction.redact(scheduleName)}\n${SecretRedaction.redact(reason)}",
                    ),
                )
                .setContentIntent(intent)
                .setAutoCancel(true)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .build()
        safeNotify(statusNotificationId(scheduleId, "schedule-miss"), notification)
    }

    /**
     * Tells the user that a run they left working has stopped producing anything, and what the app
     * managed to find out about why. Tapping it opens the chat so they can stop or resend.
     */
    fun notifySessionStalled(
        sessionId: String,
        chatTitle: String?,
        diagnosis: StallDiagnosis,
        runtimeId: String,
    ) {
        if (!canPostNotifications()) return
        val intent =
            pendingActivityIntent(
                requestCode = ("stalled:$sessionId").hashCode(),
                extras =
                    mapOf(
                        EXTRA_OPEN_CHAT to true,
                        EXTRA_TARGET_SESSION_ID to sessionId,
                        EXTRA_RUNTIME_ID to runtimeId,
                    ),
            )
        val reason = SecretRedaction.redact(diagnosis.explain(context))
        val title =
            SecretRedaction.redact(chatTitle?.takeIf(String::isNotBlank) ?: context.getString(R.string.new_chat))
        val notification =
            NotificationCompat.Builder(context, CHANNEL_STATUS)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(context.getString(R.string.notification_stalled_title))
                .setContentText(context.getString(R.string.notification_stalled_body, title, reason))
                // Every stall notice carries the same title, so the chat has to be named in the
                // expanded text too or two of them are indistinguishable once opened.
                .setStyle(NotificationCompat.BigTextStyle().bigText("$title\n$reason"))
                .setContentIntent(intent)
                .setAutoCancel(true)
                .build()
        safeNotify(statusNotificationId(sessionId, "stalled"), notification)
    }

    /**
     * Takes down a stall notice once the run it described has resolved. Without it, "this run has
     * gone quiet" would sit in the shade next to the completion notice for the same chat.
     */
    fun cancelStalled(sessionId: String) {
        manager.cancel(statusNotificationId(sessionId, "stalled"))
    }

    fun cancelPermission(permissionId: String) {
        manager.cancel(permissionNotificationId(permissionId))
    }

    fun cancelQuestion(questionId: String) {
        manager.cancel(questionNotificationId(questionId))
    }

    private fun canPostNotifications(): Boolean {
        if (Build.VERSION.SDK_INT < 33) return true
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.POST_NOTIFICATIONS,
        ) == PackageManager.PERMISSION_GRANTED
    }

    @SuppressLint("MissingPermission")
    private fun safeNotify(
        id: Int,
        notification: Notification,
    ) {
        if (!canPostNotifications()) return
        runCatching { manager.notify(id, notification) }
    }

    private fun permissionActionIntent(
        request: PermissionRequest,
        runtimeId: String,
        response: PermissionResponse,
        remember: Boolean,
    ): PendingIntent {
        val intent =
            Intent(context, PermissionActionReceiver::class.java).apply {
                action = ACTION_PERMISSION_RESPONSE
                putExtra(EXTRA_SESSION_ID, request.sessionId)
                putExtra(EXTRA_RUNTIME_ID, runtimeId)
                putExtra(EXTRA_PERMISSION_ID, request.id)
                putExtra(EXTRA_PERMISSION_RESPONSE, response.apiValue)
                putExtra(EXTRA_PERMISSION_REMEMBER, remember)
            }
        val requestCode = (request.id + response.apiValue).hashCode()
        return PendingIntent.getBroadcast(
            context,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun pendingActivityIntent(
        requestCode: Int,
        extras: Map<String, Any>,
    ): PendingIntent {
        val intent =
            Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                extras.forEach { (key, value) ->
                    when (value) {
                        is Boolean -> putExtra(key, value)
                        is String -> putExtra(key, value)
                        is Int -> putExtra(key, value)
                    }
                }
            }
        return PendingIntent.getActivity(
            context,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    /**
     * Sōd strict approvals: workspace startup commands need explicit approval of their exact
     * content before they ever run. The notification shows every command (secrets scrubbed);
     * approving trusts this file hash, and the commands run on the next runtime start.
     */
    fun notifyStartupCommandsApproval(
        commands: List<String>,
        hash: String,
    ) {
        if (!canPostNotifications()) return

        fun actionIntent(approve: Boolean): PendingIntent {
            val intent =
                Intent(context, PermissionActionReceiver::class.java).apply {
                    action = ACTION_STARTUP_COMMANDS_APPROVAL
                    putExtra(EXTRA_STARTUP_HASH, hash)
                    putExtra(EXTRA_STARTUP_APPROVE, approve)
                }
            return PendingIntent.getBroadcast(
                context,
                ("startup-$hash-$approve").hashCode(),
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }
        val body =
            commands.joinToString("\n") {
                ApprovalPolicy.displayText(it)
            }
        val notification =
            NotificationCompat.Builder(context, CHANNEL_APPROVALS)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(context.getString(R.string.sod_startup_approval_title))
                .setContentText(context.getString(R.string.sod_startup_approval_body))
                .setStyle(NotificationCompat.BigTextStyle().bigText(body))
                .setAutoCancel(true)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .addAction(0, context.getString(R.string.sod_startup_approve), actionIntent(true))
                .addAction(0, context.getString(R.string.reject), actionIntent(false))
                .build()
        safeNotify(NOTIFICATION_ID_STARTUP_COMMANDS, notification)
    }

    fun cancelStartupCommandsApproval() {
        runCatching { manager.cancel(NOTIFICATION_ID_STARTUP_COMMANDS) }
    }

    /**
     * Phase 5d: a room member is waiting on the owner's approval card. Tapping
     * opens that room (deep link), where the once-only card decides — the
     * notification itself carries no approve/reject action, so nothing is
     * decided from the shade. [description] is re-scrubbed here (phase 6) even
     * though the broker already redacted it.
     */
    fun notifyRoomApproval(
        approvalId: String,
        roomId: String,
        memberSlug: String,
        description: String,
    ) {
        if (!canPostNotifications()) return
        val notification =
            NotificationCompat.Builder(context, CHANNEL_APPROVALS)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(context.getString(R.string.sod_room_approval_title, SecretRedaction.redact(memberSlug)))
                .setContentText(SecretRedaction.redact(description))
                .setStyle(NotificationCompat.BigTextStyle().bigText(SecretRedaction.redact(description)))
                .setContentIntent(roomPendingIntent(roomId, "room-approval:$approvalId"))
                .setAutoCancel(true)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .build()
        safeNotify(roomNotificationId(approvalId, "approval"), notification)
    }

    fun cancelRoomApproval(approvalId: String) {
        runCatching { manager.cancel(roomNotificationId(approvalId, "approval")) }
    }

    /**
     * Phase 5d: a room turn was interrupted by a killed process and was not
     * re-sent. Tapping opens its room, where the continue/dismiss card waits.
     */
    fun notifyRoomInterrupted(roomId: String) {
        if (!canPostNotifications()) return
        val notification =
            NotificationCompat.Builder(context, CHANNEL_STATUS)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(context.getString(R.string.sod_room_interrupted_title))
                .setContentText(context.getString(R.string.sod_room_interrupted_notification))
                .setStyle(
                    NotificationCompat.BigTextStyle()
                        .bigText(context.getString(R.string.sod_room_interrupted_notification)),
                )
                .setContentIntent(roomPendingIntent(roomId, "room-interrupted:$roomId"))
                .setAutoCancel(true)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .build()
        safeNotify(roomNotificationId(roomId, "interrupted"), notification)
    }

    /** The room is gone (deleted by the owner); its deep link must not linger. */
    fun cancelRoomInterrupted(roomId: String) {
        runCatching { manager.cancel(roomNotificationId(roomId, "interrupted")) }
    }

    /**
     * Opens [roomId]'s room via its `sod://room/<id>` deep link. The data URI
     * is part of PendingIntent identity, so different rooms never share one
     * intent the way extras-only intents would.
     */
    private fun roomPendingIntent(
        roomId: String,
        requestKey: String,
    ): PendingIntent {
        val intent =
            Intent(context, MainActivity::class.java).apply {
                action = Intent.ACTION_VIEW
                data = Uri.parse(RoomDeepLink.uri(roomId))
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra(EXTRA_ROOM_ID, roomId)
            }
        return PendingIntent.getActivity(
            context,
            requestKey.hashCode(),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun roomNotificationId(
        key: String,
        kind: String,
    ): Int = NOTIFICATION_ID_BASE_ROOM + ((key + kind).hashCode() and NOTIFICATION_ID_MASK)

    private fun ensureChannels() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val notificationManager = context.getSystemService(NotificationManager::class.java) ?: return
        notificationManager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_APPROVALS,
                context.getString(R.string.notification_channel_approvals),
                NotificationManager.IMPORTANCE_HIGH,
            ),
        )
        notificationManager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_STATUS,
                context.getString(R.string.notification_channel_status),
                NotificationManager.IMPORTANCE_DEFAULT,
            ),
        )
    }

    // A narrow hash window made unrelated sessions collide onto one notification id, so one chat's
    // notice visibly replaced another's and tapping it carried the wrong content intent. The wider
    // mask makes that collision vanishingly unlikely.
    private fun permissionNotificationId(permissionId: String): Int =
        NOTIFICATION_ID_BASE_PERMISSION + (permissionId.hashCode() and NOTIFICATION_ID_MASK)

    private fun questionNotificationId(questionId: String): Int =
        NOTIFICATION_ID_BASE_QUESTION + (questionId.hashCode() and NOTIFICATION_ID_MASK)

    private fun statusNotificationId(
        sessionId: String,
        kind: String,
    ): Int = NOTIFICATION_ID_BASE_STATUS + ((sessionId + kind).hashCode() and NOTIFICATION_ID_MASK)

    companion object {
        const val CHANNEL_APPROVALS = "opencode_approvals"
        const val CHANNEL_STATUS = "opencode_status"
        const val ACTION_PERMISSION_RESPONSE = "com.yugahashimoto.andcode.PERMISSION_RESPONSE"
        const val ACTION_STARTUP_COMMANDS_APPROVAL = "com.yugahashimoto.andcode.STARTUP_COMMANDS_APPROVAL"
        const val EXTRA_STARTUP_HASH = "startup_hash"
        const val EXTRA_STARTUP_APPROVE = "startup_approve"
        private const val NOTIFICATION_ID_STARTUP_COMMANDS = 7_000_001

        private const val NOTIFICATION_ID_MASK = 0x000FFFFF
        private const val NOTIFICATION_ID_BASE_PERMISSION = 1_000_000
        private const val NOTIFICATION_ID_BASE_QUESTION = 3_000_000
        private const val NOTIFICATION_ID_BASE_STATUS = 5_000_000
        private const val NOTIFICATION_ID_BASE_ROOM = 7_100_000

        /** The room a notification tap opens (Phase 5d); mirrors the deep link. */
        const val EXTRA_ROOM_ID = "room_id"
        const val EXTRA_OPEN_ACTIVITY = "open_activity"
        const val EXTRA_OPEN_CHAT = "open_chat"
        const val EXTRA_SESSION_ID = "session_id"

        /** The key [com.yugahashimoto.andcode.MainActivity] reads to jump straight to a session. */
        const val EXTRA_TARGET_SESSION_ID = "target_session_id"
        const val EXTRA_RUNTIME_ID = "runtime_id"
        const val EXTRA_PERMISSION_ID = "permission_id"
        const val EXTRA_PERMISSION_RESPONSE = "permission_response"
        const val EXTRA_PERMISSION_REMEMBER = "permission_remember"
    }
}
