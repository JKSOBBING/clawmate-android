package com.clawmate.platform.memory

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock

/** Keeps only an already confirmed, in-process sync running while its Activity is hidden. */
class MemorySyncService : Service() {
    companion object {
        private const val CHANNEL = "clawmate_memory_sync"
        private const val NOTIFICATION_ID = 0x4d53
        private data class Request(val ticket: String, val owner: MemorySyncSession)
        private var current: Request? = null

        fun session(context: Context, changed: () -> Unit): MemorySyncSession {
            val app = context.applicationContext
            val intent = Intent(app, MemorySyncService::class.java)
            lateinit var owner: MemorySyncSession
            owner = MemorySyncSession(SystemClock::elapsedRealtime, { ticket ->
                check(current == null) { "已有后台整理在运行" }
                current = Request(ticket, owner)
                // Called in onPause while the Activity is still visible. Promotion happens in onStartCommand.
                checkNotNull(app.startService(Intent(intent).putExtra("ticket", ticket)))
            }, { ticket ->
                if (current?.ticket == ticket) {
                    current = null
                    app.stopService(intent)
                }
            }, changed)
            return owner
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private var active: Request? = null
    private var latestStart = 0
    private var wakeLock: PowerManager.WakeLock? = null
    private val timeout = Runnable { endWindow(latestStart) }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val next = current
        if (next == null || next.ticket != intent?.getStringExtra("ticket")) {
            stopSelfResult(startId)
            return START_NOT_STICKY
        }
        clearResources()
        latestStart = startId
        active = next
        try {
            val channel = NotificationChannel(CHANNEL, "记忆整理", NotificationManager.IMPORTANCE_LOW)
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
            val openApp = packageManager.getLaunchIntentForPackage(packageName)?.let {
                PendingIntent.getActivity(this, 0, it, PendingIntent.FLAG_IMMUTABLE)
            }
            val notification = Notification.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.stat_notify_sync)
                .setContentIntent(openApp)
                .setContentTitle("ClawMate 正在整理记忆")
                .setContentText("后台短时继续，返回应用可查看进度")
                .setVisibility(Notification.VISIBILITY_PRIVATE).setOngoing(true).build()
            startForeground(NOTIFICATION_ID, notification)
            val remaining = next.owner.grant(next.ticket)
            if (remaining > 0) {
                wakeLock = getSystemService(PowerManager::class.java)
                    .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ClawMate:MemorySync")
                    .apply { setReferenceCounted(false); acquire(remaining) }
                handler.postDelayed(timeout, remaining)
            } else endWindow(startId)
        } catch (e: IllegalStateException) { endWindow(startId) }
        catch (e: SecurityException) { endWindow(startId) }
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int) = endWindow(startId)
    override fun onBind(intent: Intent?): IBinder? = null

    private fun endWindow(startId: Int) {
        if (startId != latestStart) return
        active?.let { it.owner.interrupt(it.ticket) }
        clearResources()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelfResult(startId)
    }

    private fun clearResources() {
        handler.removeCallbacks(timeout)
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
    }

    override fun onDestroy() {
        active?.let { it.owner.interrupt(it.ticket) }
        active = null
        clearResources()
        super.onDestroy()
    }
}
