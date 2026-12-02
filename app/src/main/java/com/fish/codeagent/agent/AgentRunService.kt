package com.fish.codeagent.agent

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
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.fish.codeagent.MainActivity
import com.fish.codeagent.R
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Lightweight foreground keep-alive service active only while a multi-step Agent loop is running.
 * Always satisfies the Android 8+/12+ `startForeground()` contract on entry to [onStartCommand]
 * before honouring a pending stop so rapid start/stop races never throw
 * `ForegroundServiceDidNotStartInTimeException`.
 */
class AgentRunService : Service() {
    private val wakeLockLock = Any()
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onCreate() {
        super.onCreate()
        createChannel(this)
        activeInstance = this
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val status = intent?.getStringExtra(EXTRA_STATUS)?.takeIf { it.isNotBlank() } ?: latestStatus
        val convId = intent?.getLongExtra(EXTRA_CONVERSATION_ID, latestConversationId) ?: latestConversationId
        val notification = buildNotification(this, status, convId)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }

        // Dekker sequential-consistency barriers across `isForegroundActive` and `shouldBeRunning`:
        // 1. Set `isForegroundActive = true` BEFORE reading `shouldBeRunning` so a concurrent
        //    `updateStatus(null)` (`shouldBeRunning = false` -> read `isForegroundActive`) cannot be missed.
        // 2. Clear `isForegroundActive = false` BEFORE re-reading `shouldBeRunning` so a rapid restart
        //    (`shouldBeRunning = true` -> read `isForegroundActive`) cannot be silently killed.
        var stayedAliveAfterCancel = false
        while (true) {
            isForegroundActive.set(true)
            startDispatched.set(false)
            if (shouldBeRunning.get()) {
                if (stayedAliveAfterCancel) {
                    val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                    nm.notify(NOTIFICATION_ID, buildNotification(this, latestStatus, latestConversationId))
                }
                acquireOrRenewWakeLock(force = true)
                return START_NOT_STICKY
            }
            isForegroundActive.set(false)
            if (!shouldBeRunning.get()) {
                releaseWakeLock()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf(startId)
                return START_NOT_STICKY
            }
            stayedAliveAfterCancel = true
        }
    }

    override fun onDestroy() {
        if (activeInstance === this) {
            activeInstance = null
        }
        isForegroundActive.set(false)
        startDispatched.set(false)
        releaseWakeLock()
        super.onDestroy()
    }

    internal fun acquireOrRenewWakeLock(force: Boolean) {
        synchronized(wakeLockLock) {
            val now = System.currentTimeMillis()
            val elapsed = now - lastWakeLockAcquireMs.get()
            val current = wakeLock
            if (!force && current?.isHeld == true && elapsed < WAKE_LOCK_RENEW_INTERVAL_MS) return
            runCatching {
                val lock = current ?: run {
                    val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                    pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "CodeAgent:AgentLoop").apply {
                        setReferenceCounted(false)
                    }.also { wakeLock = it }
                }
                lock.acquire(WAKE_LOCK_TIMEOUT_MS)
                lastWakeLockAcquireMs.set(now)
            }
        }
    }

    private fun releaseWakeLock() {
        synchronized(wakeLockLock) {
            runCatching {
                if (wakeLock?.isHeld == true) wakeLock?.release()
            }
            wakeLock = null
            lastWakeLockAcquireMs.set(0L)
        }
    }

    companion object {
        private const val CHANNEL_ID = "agent_run"
        private const val NOTIFICATION_ID = 1002
        private const val EXTRA_STATUS = "status"
        private const val EXTRA_CONVERSATION_ID = "conversation_id"
        private const val ACTION_STOP = "com.fish.codeagent.agent.ACTION_STOP"
        private const val WAKE_LOCK_TIMEOUT_MS = 30L * 60L * 1000L
        private const val WAKE_LOCK_RENEW_INTERVAL_MS = 20L * 60L * 1000L

        private val shouldBeRunning = AtomicBoolean(false)
        private val startDispatched = AtomicBoolean(false)
        private val isForegroundActive = AtomicBoolean(false)
        private val lastWakeLockAcquireMs = AtomicLong(0L)
        @Volatile private var activeInstance: AgentRunService? = null
        @Volatile private var latestStatus: String = "Agent 正在执行任务..."
        @Volatile private var latestConversationId: Long = -1L

        fun updateStatus(context: Context, status: String?, conversationId: Long? = null) {
            runCatching {
                val intent = Intent(context, AgentRunService::class.java)
                if (status == null) {
                    shouldBeRunning.set(false)
                    if (isForegroundActive.get()) {
                        intent.action = ACTION_STOP
                        val sent = runCatching { context.startService(intent) }.isSuccess
                        if (!sent) {
                            isForegroundActive.set(false)
                            startDispatched.set(false)
                            context.stopService(Intent(context, AgentRunService::class.java))
                        }
                    }
                    // If startDispatched is true while !isForegroundActive, do NOT call stopService:
                    // the queued startForegroundService intent will run startForeground() first and then
                    // immediately see shouldBeRunning == false and stop cleanly without crashing.
                } else {
                    latestStatus = status
                    latestConversationId = conversationId ?: -1L
                    shouldBeRunning.set(true)
                    if (isForegroundActive.get()) {
                        createChannel(context)
                        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                        nm.notify(NOTIFICATION_ID, buildNotification(context, status, conversationId ?: -1L))
                        activeInstance?.acquireOrRenewWakeLock(force = false)
                    } else if (startDispatched.compareAndSet(false, true)) {
                        intent.putExtra(EXTRA_STATUS, status)
                        if (conversationId != null && conversationId > 0L) {
                            intent.putExtra(EXTRA_CONVERSATION_ID, conversationId)
                        }
                        try {
                            ContextCompat.startForegroundService(context, intent)
                        } catch (t: Throwable) {
                            startDispatched.set(false)
                            throw t
                        }
                    }
                }
            }
        }

        private fun buildNotification(context: Context, statusText: String, conversationId: Long): Notification {
            val openIntent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                if (conversationId > 0L) {
                    putExtra(AgentNotificationManager.EXTRA_CONVERSATION_ID, conversationId)
                }
            }
            val openPending = PendingIntent.getActivity(
                context,
                0,
                openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            return NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_launcher_foreground)
                .setContentTitle("Code Agent 运行中")
                .setContentText(statusText)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setContentIntent(openPending)
                .build()
        }

        private fun createChannel(context: Context) {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Agent 任务保活",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "在多轮代码编辑和命令执行期间保持任务不被系统后台终止"
            }
            nm.createNotificationChannel(channel)
        }
    }
}
