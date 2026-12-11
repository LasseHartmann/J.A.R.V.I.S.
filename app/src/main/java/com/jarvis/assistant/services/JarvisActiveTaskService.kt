package com.jarvis.assistant.services

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.jarvis.assistant.R

/**
 * Lightweight short-lived Foreground Service (`foregroundServiceType="shortService"`) that runs
 * strictly while a multi-step J.A.R.V.I.S. directive is executing (typically 2–20 seconds) and
 * immediately stops once the task finishes.
 *
 * Elevating the process from `BFGS` (state 5) to `FGS` (state 4) prevents OEM network shapers
 * (such as Xiaomi HyperOS `MiuiNetworkPolicy` `mPriorityMode=2`) from throttling or dropping
 * packets the moment `JarvisAssistActivity` dismisses to pilot an underlying app.
 */
class JarvisActiveTaskService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopForegroundCompat()
            stopSelf()
            return START_NOT_STICKY
        }

        val notif = buildNotification()
        val promoted = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(
                    NOTIFICATION_ID,
                    notif,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SHORT_SERVICE
                )
            } else {
                startForeground(NOTIFICATION_ID, notif)
            }
            true
        }.onFailure { err ->
            Log.w(TAG, "Unable to promote active task FGS: ${err.message}")
            stopSelf()
        }.getOrDefault(false)

        if (promoted) {
            if (!startRequested) {
                stopForegroundCompat()
                stopSelf()
                return START_NOT_STICKY
            }
            isRunning = true
        }
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        Log.w(TAG, "Short-service timeout reached; stopping cleanly")
        stopForegroundCompat()
        stopSelf(startId)
    }

    override fun onDestroy() {
        isRunning = false
        stopForegroundCompat()
        super.onDestroy()
    }

    private fun stopForegroundCompat() {
        runCatching {
            stopForeground(STOP_FOREGROUND_REMOVE)
        }
        isRunning = false
    }

    private fun ensureChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                "J.A.R.V.I.S. Active Task",
                NotificationManager.IMPORTANCE_MIN
            ).apply {
                description = "Keeps network and screen piloting responsive while J.A.R.V.I.S. executes a command"
                setShowBadge(false)
                setSound(null, null)
                enableVibration(false)
                enableLights(false)
            }
            nm.createNotificationChannel(ch)
        }
    }

    private fun buildNotification(): Notification =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_jarvis_tile)
            .setContentTitle("J.A.R.V.I.S. active")
            .setContentText("Executing directive…")
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .build()

    companion object {
        private const val TAG = "JarvisActiveTaskFgs"
        const val CHANNEL_ID = "jarvis_active_task_fgs"
        const val NOTIFICATION_ID = 4299
        private const val ACTION_START = "com.jarvis.assistant.action.ACTIVE_TASK_START"
        private const val ACTION_STOP = "com.jarvis.assistant.action.ACTIVE_TASK_STOP"

        @Volatile
        var isRunning: Boolean = false
            private set

        @Volatile
        private var startRequested: Boolean = false

        fun start(context: Context) {
            startRequested = true
            val appCtx = context.applicationContext
            val intent = Intent(appCtx, JarvisActiveTaskService::class.java).apply {
                action = ACTION_START
            }
            runCatching {
                ContextCompat.startForegroundService(appCtx, intent)
            }.onFailure { err ->
                startRequested = false
                Log.w(TAG, "startForegroundService skipped: ${err.message}")
            }
        }

        fun stop(context: Context) {
            if (!isRunning && !startRequested) return
            startRequested = false
            val appCtx = context.applicationContext
            val intent = Intent(appCtx, JarvisActiveTaskService::class.java).apply {
                action = ACTION_STOP
            }
            runCatching {
                appCtx.stopService(intent)
            }
        }
    }
}
