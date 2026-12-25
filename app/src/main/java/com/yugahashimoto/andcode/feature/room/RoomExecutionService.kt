package com.yugahashimoto.andcode.feature.room

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.yugahashimoto.andcode.MainActivity
import com.yugahashimoto.andcode.R
import com.yugahashimoto.andcode.core.security.SecretRedaction

/**
 * Foreground presence while a room member is working (Phase 5b), on the schedule
 * service's pattern. The run itself lives in [RoomCoordinator] under a wake-lock lease;
 * this service keeps the process foreground-visible so Android does not kill the member
 * mid-turn when the user leaves the app, and tells the user a member is working.
 */
class RoomExecutionService : Service() {
    /** Room whose turn is running; its notification opens that room (5d). */
    private var currentRoomId: String? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
        enterForeground()
    }

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int,
    ): Int {
        intent?.getStringExtra(EXTRA_ROOM_ID)?.let { currentRoomId = it }
        if (intent?.action == ACTION_STOP) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        // Every startForegroundService() must be answered, including a start that
        // arrives on an already-running instance.
        if (!enterForeground()) {
            Log.w(TAG, "Could not enter the foreground for the room run")
            stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun enterForeground(): Boolean =
        runCatching { startForeground(NOTIFICATION_ID, notification()) }
            .onFailure { error -> Log.w(TAG, SecretRedaction.logMessage("Could not enter the foreground", error)) }
            .isSuccess

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(NotificationManager::class.java) ?: return
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                getString(R.string.sod_room_notification_channel),
                NotificationManager.IMPORTANCE_LOW,
            ),
        )
    }

    private fun notification(): Notification {
        val roomId = currentRoomId
        val openIntent =
            PendingIntent.getActivity(
                this,
                (roomId ?: "room").hashCode(),
                Intent(this, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                    if (roomId != null) {
                        action = Intent.ACTION_VIEW
                        data = Uri.parse(RoomDeepLink.uri(roomId))
                        putExtra(EXTRA_ROOM_ID, roomId)
                    }
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(R.string.sod_room_title))
            .setContentText(getString(R.string.sod_room_notification_running))
            .setContentIntent(openIntent)
            .setOngoing(true)
            .build()
    }

    companion object {
        private const val TAG = "RoomExecution"
        private const val CHANNEL_ID = "sod_room_runs"
        private const val NOTIFICATION_ID = 4202
        private const val ACTION_STOP = "com.yugahashimoto.andcode.room.STOP"
        const val EXTRA_ROOM_ID = "room_id"

        /**
         * Starts the foreground presence. The room run is user-started from the room
         * screen, so a refusal here is logged and the run continues under its lease;
         * it never crashes the app.
         */
        fun start(
            context: Context,
            roomId: String,
        ): Boolean {
            val intent =
                Intent(context, RoomExecutionService::class.java).apply {
                    putExtra(EXTRA_ROOM_ID, roomId)
                }
            return try {
                ContextCompat.startForegroundService(context, intent)
                true
            } catch (error: Exception) {
                Log.w(TAG, SecretRedaction.logMessage("Foreground start refused for room $roomId", error))
                false
            }
        }

        fun stop(context: Context) {
            runCatching {
                context.startService(
                    Intent(context, RoomExecutionService::class.java).apply {
                        action = ACTION_STOP
                    },
                )
            }
        }
    }
}
