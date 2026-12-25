package com.stremio.mobile.server

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.stremio.mobile.MainActivity
import com.stremio.mobile.R

/**
 * Foreground service (type mediaPlayback) that hosts the embedded stream-server on
 * 127.0.0.1:11470 for the lifetime of the app's playback session.
 *
 * Contract:
 *  - ACTION_START: start (or ensure) the server and enter the foreground.
 *  - ACTION_STOP:  gracefully stop the server and leave the foreground; the service stops itself.
 *  - ACTION_RESTART: stop then start again (e.g. after a server URL/settings change).
 *  - Returns START_NOT_STICKY: if the OS kills the process, the UI restarts the service when
 *    needed; a silent zombie restart without a UI would just burn battery.
 *
 * Readiness: the service exposes [state] and [logs] as process-wide observable state
 * (see [StreamingServerRuntime]). The UI must observe [StreamingServerRuntime.state] rather
 * than binding, so that background/foreground transitions never race with a bind.
 */
class StreamingServerService : Service() {

    private lateinit var supervisor: ServerSupervisor

    override fun onCreate() {
        super.onCreate()
        supervisor = StreamingServerRuntime.attach(applicationContext)
        ensureNotificationChannel()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                supervisor.stop()
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_RESTART -> {
                goForeground(getString(R.string.server_notification_starting))
                supervisor.stop()
                // stop() is async on the supervisor scope; start() is serialized behind it.
                supervisor.start()
            }
            ACTION_START, null -> {
                goForeground(getString(R.string.server_notification_starting))
                supervisor.start()
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        supervisor.stop()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        StreamingServerRuntime.detach()
        super.onDestroy()
    }

    private fun goForeground(text: String) {
        val notification = buildNotification(text)
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
        } else {
            0
        }
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, type)
    }

    internal fun updateNotification(text: String) {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        nm.notify(NOTIFICATION_ID, buildNotification(text))
    }

    private fun buildNotification(text: String): Notification {
        val open = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stop = PendingIntent.getService(
            this,
            1,
            Intent(this, StreamingServerService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_server)
            .setContentTitle(getString(R.string.server_notification_title))
            .setContentText(text)
            .setContentIntent(open)
            .addAction(0, getString(R.string.server_notification_stop), stop)
            .setOngoing(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.server_notification_channel),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = getString(R.string.server_notification_channel_desc)
            setShowBadge(false)
        }
        nm.createNotificationChannel(channel)
    }

    companion object {
        const val ACTION_START = "com.stremio.mobile.action.START_STREAM_SERVER"
        const val ACTION_STOP = "com.stremio.mobile.action.STOP_STREAM_SERVER"
        const val ACTION_RESTART = "com.stremio.mobile.action.RESTART_STREAM_SERVER"
        const val CHANNEL_ID = "tuli_stream_server"
        const val NOTIFICATION_ID = 11470

        fun start(context: Context) {
            val intent = Intent(context, StreamingServerService::class.java).setAction(ACTION_START)
            try {
                ContextCompat.startForegroundService(context, intent)
            } catch (t: Throwable) {
                // Android 12+ throws ForegroundServiceStartNotAllowedException when the app is
                // in the background without an exemption. Surface it through the runtime state
                // instead of crashing the process.
                StreamingServerRuntime.reportStartFailure(t)
            }
        }

        fun stop(context: Context) {
            context.startService(Intent(context, StreamingServerService::class.java).setAction(ACTION_STOP))
        }

        fun restart(context: Context) {
            try {
                ContextCompat.startForegroundService(
                    context,
                    Intent(context, StreamingServerService::class.java).setAction(ACTION_RESTART),
                )
            } catch (t: Throwable) {
                StreamingServerRuntime.reportStartFailure(t)
            }
        }
    }
}
