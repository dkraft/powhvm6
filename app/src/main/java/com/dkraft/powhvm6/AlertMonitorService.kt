package com.dkraft.powhvm6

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
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * Foreground service: polls GET /api/v1/alerts?limit=20 every 30 s on the configured Pi
 * (primary, then the ZeroTier fallback) and posts a high-importance notification for every
 * new unacknowledged alert, and again when the Pi bumps last_notified_at (repeat).
 * Read-only apart from the Acknowledge action (POST /api/v1/alerts/<id>/ack).
 */
class AlertMonitorService : Service() {
    @Volatile private var running = false
    private var worker: Thread? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        createChannels(this)
        startAsForeground("Monitoring powhvm6 alerts")
        if (intent?.action == ACTION_ACK) {
            val id = intent.getLongExtra(EXTRA_ALERT_ID, -1L)
            if (id >= 0) Thread { ack(id) }.start()
        }
        if (!running) {
            running = true
            worker = Thread { loop() }.also { it.start() }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        running = false
        worker?.interrupt()
        super.onDestroy()
    }

    private fun startAsForeground(text: String) {
        val n = statusNotification(text)
        if (Build.VERSION.SDK_INT >= 34) {
            ServiceCompat.startForeground(this, STATUS_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(STATUS_ID, n)
        }
    }

    private fun loop() {
        while (running) {
            try {
                pollOnce()
            } catch (e: Exception) {
                // Never let the monitor die on a bad reply.
            }
            try {
                Thread.sleep(POLL_MS)
            } catch (e: InterruptedException) {
                break
            }
        }
    }

    private fun hosts(): List<String> {
        val s = Settings(this)
        return listOf(s.host, s.fallbackAddr).filter { it.isNotEmpty() }.distinct()
    }

    private fun request(host: String, method: String, path: String): JSONObject {
        val conn = URL("http://$host$path").openConnection() as HttpURLConnection
        conn.connectTimeout = 5000
        conn.readTimeout = 8000
        conn.requestMethod = method
        if (method == "POST") {
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json")
            conn.outputStream.use { it.write("{}".toByteArray()) }
        }
        try {
            val code = conn.responseCode
            val text = (if (code in 200..299) conn.inputStream else conn.errorStream ?: conn.inputStream)
                .bufferedReader().use { it.readText() }
            if (code == 404) throw UnsupportedOperationException("Pi has no alerts API")
            if (code !in 200..299) throw java.io.IOException("HTTP $code")
            return JSONObject(text)
        } finally {
            conn.disconnect()
        }
    }

    private fun pollOnce() {
        val hs = hosts()
        if (hs.isEmpty()) {
            updateStatus("Monitoring powhvm6 alerts · no Pi address set")
            return
        }
        var reply: JSONObject? = null
        var unsupported = false
        for (h in hs) {
            try {
                reply = request(h, "GET", "/api/v1/alerts?limit=20")
                break
            } catch (e: UnsupportedOperationException) {
                unsupported = true
            } catch (e: Exception) {
            }
        }
        if (reply == null) {
            updateStatus(if (unsupported) "Monitoring powhvm6 alerts · Pi script has no alerts yet"
                         else "Monitoring powhvm6 alerts · Pi unreachable")
            return
        }
        val arr = reply.optJSONArray("alerts")
        val prefs = getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val inList = mutableSetOf<Long>()
        val ackedIds = mutableSetOf<Long>()
        var unacked = 0
        val nowS = System.currentTimeMillis() / 1000.0
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val a = arr.getJSONObject(i)
                val id = a.optLong("id")
                inList += id
                val key = "seen_$id"
                if (a.optBoolean("acked", false)) {
                    ackedIds += id
                    nm().cancel(alertNotifId(id))
                    continue
                }
                unacked++
                // Unacknowledged alerts stay in the shade even after the run ends on the Pi.
                val active = a.optBoolean("active", a.isNull("cleared_at"))
                val raised = a.optDouble("raised_at_epoch", 0.0)
                val recent = raised > 0 && nowS - raised <= 24 * 3600
                val notified = a.optDouble("last_notified_at_epoch", 0.0)
                val seen = prefs.getString(key, null)?.toDoubleOrNull()
                if (seen == null) {
                    if (active || recent) {
                        postAlert(id, a.optString("tracker_name", "Tracker"), a.optString("message", "Running too long"), active)
                        prefs.edit().putString(key, notified.toString()).apply()
                    }
                } else if (notified > seen + 0.5) {
                    postAlert(id, a.optString("tracker_name", "Tracker"), a.optString("message", "Running too long"), active)
                    prefs.edit().putString(key, notified.toString()).apply()
                }
            }
        }
        // Forget bookkeeping only for acked alerts or ids that dropped out of the latest 20.
        val edit = prefs.edit()
        for (k in prefs.all.keys) {
            if (k.startsWith("seen_")) {
                val id = k.removePrefix("seen_").toLongOrNull() ?: continue
                if (id in ackedIds || id !in inList) edit.remove(k)
            }
        }
        edit.apply()
        val t = java.text.SimpleDateFormat("h:mm a", java.util.Locale.US).format(java.util.Date())
        updateStatus("Monitoring powhvm6 alerts · checked $t" + if (unacked > 0) " · $unacked unacked" else "")
    }

    private fun ack(id: Long) {
        for (h in hosts()) {
            try {
                request(h, "POST", "/api/v1/alerts/$id/ack")
                nm().cancel(alertNotifId(id))
                return
            } catch (e: Exception) {
            }
        }
    }

    private fun nm() = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    private fun openApp(): PendingIntent = PendingIntent.getActivity(
        this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )

    private fun statusNotification(text: String): Notification =
        NotificationCompat.Builder(this, CH_STATUS)
            .setSmallIcon(android.R.drawable.ic_popup_sync)
            .setContentTitle("powhvm6 alert monitor")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(openApp())
            .build()

    private fun updateStatus(text: String) {
        try {
            nm().notify(STATUS_ID, statusNotification(text))
        } catch (e: Exception) {
        }
    }

    private fun postAlert(id: Long, title: String, message: String, active: Boolean = true) {
        val ackIntent = Intent(this, AlertMonitorService::class.java)
            .setAction(ACTION_ACK).putExtra(EXTRA_ALERT_ID, id)
        val ack = if (Build.VERSION.SDK_INT >= 26) {
            PendingIntent.getForegroundService(this, (100000 + id).toInt(), ackIntent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        } else {
            PendingIntent.getService(this, (100000 + id).toInt(), ackIntent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        }
        val n = NotificationCompat.Builder(this, CH_ALERT)
            .setSmallIcon(android.R.drawable.stat_sys_warning)
            .setContentTitle(if (active) "$title: running too long" else "$title: ran too long (ended)")
            .setContentText(message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setDefaults(NotificationCompat.DEFAULT_ALL)
            .setAutoCancel(true)
            .setContentIntent(openApp())
            .addAction(0, "Acknowledge", ack)
            .build()
        try {
            nm().notify(alertNotifId(id), n)
        } catch (e: SecurityException) {
            // Notifications not permitted.
        }
    }

    companion object {
        const val CH_STATUS = "powhvm6_monitor"
        const val CH_ALERT = "powhvm6_alerts"
        const val ACTION_ACK = "com.dkraft.powhvm6.ACK_ALERT"
        const val EXTRA_ALERT_ID = "alert_id"
        private const val PREFS = "powhvm6_alert_monitor"
        private const val STATUS_ID = 4100
        private const val POLL_MS = 30_000L
        private fun alertNotifId(id: Long) = (5000 + (id % 100000)).toInt()

        fun createChannels(ctx: Context) {
            if (Build.VERSION.SDK_INT < 26) return
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(NotificationChannel(CH_STATUS, "Alert monitor status",
                NotificationManager.IMPORTANCE_LOW))
            val alert = NotificationChannel(CH_ALERT, "Tracker overrun alerts",
                NotificationManager.IMPORTANCE_HIGH)
            alert.enableVibration(true)
            alert.description = "A tracked load (for example the well pump) has run longer than its alert time."
            nm.createNotificationChannel(alert)
        }

        /** Start if the setting is on and a Pi is configured; stop otherwise. Safe to call often. */
        /** Sample high-importance alert so the user can check sound / heads-up delivery. */
        fun postTestNotification(ctx: Context) {
            createChannels(ctx)
            val open = PendingIntent.getActivity(
                ctx, 1, Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            val n = NotificationCompat.Builder(ctx, CH_ALERT)
                .setSmallIcon(android.R.drawable.stat_sys_warning)
                .setContentTitle("Test alert from powhvm6")
                .setContentText("If you hear or see this, overrun alerts can reach you.")
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_ALARM)
                .setDefaults(NotificationCompat.DEFAULT_ALL)
                .setAutoCancel(true)
                .setContentIntent(open)
                .build()
            try {
                (ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).notify(4999, n)
            } catch (e: SecurityException) {
            }
        }

        fun sync(ctx: Context) {
            val s = Settings(ctx)
            if (s.alertMonitor && s.host.isNotEmpty()) {
                try {
                    ContextCompat.startForegroundService(ctx, Intent(ctx, AlertMonitorService::class.java))
                } catch (e: Exception) {
                }
            } else {
                ctx.stopService(Intent(ctx, AlertMonitorService::class.java))
            }
        }
    }
}
