package com.focuslock.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ComponentName
import android.provider.Settings
import android.content.Intent
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import java.util.Locale

class LockService : Service() {

    private val handler = Handler(Looper.getMainLooper())
    private val notifyId = 42
    private val channelId = "lock_channel"

    private val ticker = object : Runnable {
        override fun run() {
            if (!LockAccessibilityService.isLocked()) {
                onLockFinished()
                return
            }
            checkAccessibility()
            val left = LockAccessibilityService.lockEndTime - System.currentTimeMillis()
            handler.postDelayed(this, left.coerceIn(50L, 1000L))
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Load the saved lock first. Without this, a restarted service would think nothing is locked.
        LockAccessibilityService.init(this)
        createChannel()
        startForeground(notifyId, buildNotification())
        handler.removeCallbacks(ticker)
        handler.post(ticker)
        return START_STICKY
    }

    private var lastCheck = 0L
    private val warnId = 43

    /** If Android switched the accessibility service off during a lock, tell the person right away. */
    private fun checkAccessibility() {
        val now = System.currentTimeMillis()
        if (now - lastCheck < 4000L) return
        lastCheck = now
        try {
            val me = ComponentName(this, LockAccessibilityService::class.java)
            val enabled = Settings.Secure.getString(contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES).orEmpty()
            val on = enabled.split(":").any { ComponentName.unflattenFromString(it) == me }
            val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            if (on) {
                nm.cancel(warnId)
                return
            }
            // If WRITE_SECURE_SETTINGS was granted once through adb, switch it back on by ourselves.
            if (checkSelfPermission("android.permission.WRITE_SECURE_SETTINGS") == android.content.pm.PackageManager.PERMISSION_GRANTED) {
                val flat = me.flattenToString()
                val list = if (enabled.isBlank()) flat else "$enabled:$flat"
                Settings.Secure.putString(contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, list)
                Settings.Secure.putInt(contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, 1)
                return
            }
            nm.createNotificationChannel(
                NotificationChannel("warn_channel", "Lock warnings", NotificationManager.IMPORTANCE_HIGH)
            )
            val pi = PendingIntent.getActivity(
                this, 0,
                Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            nm.notify(
                warnId,
                Notification.Builder(this, "warn_channel")
                    .setContentTitle("FORTIS accessibility is OFF")
                    .setContentText("Tap to turn it back on. The lock is not protecting your phone.")
                    .setSmallIcon(android.R.drawable.ic_dialog_alert)
                    .setContentIntent(pi)
                    .setAutoCancel(true)
                    .build()
            )
        } catch (_: Throwable) {
        }
    }

    private fun onLockFinished() {
        handler.removeCallbacks(ticker)
        LockAccessibilityService.lockEndTime = 0L
        // Back-to-back routines: if another one is due right now, carry straight on.
        if (Routines.reconcile(this, kick = false)) {
            startForeground(notifyId, buildNotification())
            handler.removeCallbacks(ticker)
            handler.post(ticker)
            return
        }
        Routines.reschedule(this)
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        nm.cancel(notifyId)
        stopSelf()
    }

    private fun updateNotification() {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(notifyId, buildNotification())
    }

    private fun buildNotification(): Notification {
        val end = LockAccessibilityService.lockEndTime
        // The system draws the countdown itself, so the notification never needs to be re-posted.
        return Notification.Builder(this, channelId)
            .setContentTitle("FORTIS active")
            .setContentText(
                getSharedPreferences("focuslock_ui", MODE_PRIVATE).getString("lockLabel", "").orEmpty()
                    .let { if (it.isEmpty()) "Your phone is locked" else "Routine: $it" }
            )
            .setSmallIcon(android.R.drawable.ic_lock_lock)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(true)
            .setWhen(end)
            .setUsesChronometer(true)
            .setChronometerCountDown(true)
            .build()
    }

    private fun createChannel() {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel(channelId, "Focus lock", NotificationManager.IMPORTANCE_LOW)
        )
    }

    override fun onDestroy() {
        handler.removeCallbacks(ticker)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
