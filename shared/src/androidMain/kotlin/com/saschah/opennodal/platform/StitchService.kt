package com.saschah.opennodal.platform

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat

/**
 * Keeps the process in the foreground while a stitch runs. The work itself is
 * in StitchJobs, in this process; the service only holds the notification, so
 * Android does not reclaim a process that is busy for a minute after the user
 * has switched away.
 */
class StitchService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val title = intent?.getStringExtra(EXTRA_TITLE) ?: "Stitching"
        // Play's "local processing": its media processing type is for converting video and audio.
        val type = if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0
        try {
            val n = notification(this, title, "", 0.0)
            if (Build.VERSION.SDK_INT >= 29) startForeground(NOTIFICATION_ID, n, type) else startForeground(NOTIFICATION_ID, n)
        } catch (e: Exception) {
            Platform.log("StitchService", "startForeground failed: $e")
            stopSelf()
        }
        return START_NOT_STICKY
    }

    /** Android 15+ allows six hours a day in the background, and stops an app that goes on. */
    override fun onTimeout(startId: Int, fgsType: Int) = stopSelf()

    companion object {
        private const val CHANNEL = "stitch"
        private const val NOTIFICATION_ID = 1
        private const val EXTRA_TITLE = "title"

        private fun channel(context: Context) {
            if (Build.VERSION.SDK_INT >= 26) {
                val nm = context.getSystemService(NotificationManager::class.java)
                nm.createNotificationChannel(NotificationChannel(CHANNEL, "Stitching", NotificationManager.IMPORTANCE_LOW))
            }
        }

        private fun notification(context: Context, title: String, text: String, fraction: Double): Notification {
            channel(context)
            return NotificationCompat.Builder(context, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_menu_gallery)
                .setContentTitle(title)
                .setContentText(text)
                .setOnlyAlertOnce(true)
                .setOngoing(true)
                .setProgress(1000, (fraction * 1000).toInt(), false)
                .build()
        }

        fun begin(context: Context, title: String): BackgroundWork {
            val started = try {
                val i = Intent(context, StitchService::class.java).putExtra(EXTRA_TITLE, title)
                if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(i) else context.startService(i)
                true
            } catch (e: Exception) {
                // Not allowed from the background (Android 12+): the stitch still runs, unprotected.
                Platform.log("StitchService", "could not start: $e")
                false
            }
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            var last = -1
            return object : BackgroundWork {
                override fun update(text: String, fraction: Double) {
                    if (!started) return
                    val pct = (fraction * 100).toInt()
                    if (pct == last) return
                    last = pct
                    try {
                        nm.notify(NOTIFICATION_ID, notification(context, title, text, fraction))
                    } catch (e: SecurityException) {
                        // No notification permission; the service still keeps the process alive.
                    }
                }

                override fun end() {
                    if (started) context.stopService(Intent(context, StitchService::class.java))
                }
            }
        }
    }
}
