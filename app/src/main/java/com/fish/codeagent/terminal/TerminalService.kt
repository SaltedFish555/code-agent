package com.fish.codeagent.terminal

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import com.fish.codeagent.MainActivity
import com.fish.codeagent.R
import com.fish.codeagent.runtime.ProotCommand
import com.fish.codeagent.runtime.RuntimePaths
import com.termux.terminal.TerminalSession
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class TerminalSessionState(
    val session: TerminalSession? = null,
    val isRunning: Boolean = false,
    val exitCode: Int? = null,
    val title: String = "Debian",
    val isStoppedByUser: Boolean = false,
)

class TerminalService : Service() {
    inner class LocalBinder : Binder() {
        val service: TerminalService get() = this@TerminalService
    }

    private val binder = LocalBinder()
    private val _sessionState = MutableStateFlow(TerminalSessionState())
    val sessionState: StateFlow<TerminalSessionState> = _sessionState.asStateFlow()

    private var wakeLock: PowerManager.WakeLock? = null
    private lateinit var sessionClient: TerminalSessionClientImpl

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        sessionClient = TerminalSessionClientImpl(
            context = applicationContext,
            onTitleChangedCallback = { session, title ->
                val current = _sessionState.value
                if (current.session === session) _sessionState.value = current.copy(title = title.ifBlank { "Debian" })
            },
            onSessionFinishedCallback = { session ->
                val current = _sessionState.value
                // Ignore stale finish callbacks from restarted or user-stopped sessions.
                if (current.session !== session) return@TerminalSessionClientImpl
                _sessionState.value = current.copy(isRunning = false, exitCode = session.exitStatus)
                stopForegroundAndRelease()
            },
        )
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSessionAndService()
            return START_NOT_STICKY
        }
        startAsForeground("终端会话运行中")
        if (shouldStopAfterStartCommand(_sessionState.value)) {
            stopForegroundAndRelease(startId)
        }
        return START_NOT_STICKY
    }

    fun attachViewCallbacks(onTextChanged: () -> Unit, onBell: () -> Unit = {}) {
        sessionClient.attachView(onTextChanged, onBell)
    }

    fun detachViewCallbacks() {
        sessionClient.detachView()
    }

    fun ensureSession(
        paths: RuntimePaths,
        initialCwd: String = "/root/workspace/default",
        disableSeccomp: Boolean = false,
    ): TerminalSession? {
        val existing = _sessionState.value.session
        if (existing != null && existing.isRunning) return existing
        return createNewSession(paths, initialCwd, disableSeccomp)
    }

    fun restartSession(
        paths: RuntimePaths,
        initialCwd: String = "/root/workspace/default",
        disableSeccomp: Boolean = false,
    ): TerminalSession? {
        val previous = _sessionState.value.session
        return createNewSession(paths, initialCwd, disableSeccomp).also { previous?.finishIfRunning() }
    }

    fun stopSessionAndService() {
        val previous = _sessionState.value.session
        _sessionState.value = TerminalSessionState(isStoppedByUser = true)
        previous?.finishIfRunning()
        stopForegroundAndRelease()
    }

    override fun onDestroy() {
        val previous = _sessionState.value.session
        _sessionState.value = TerminalSessionState()
        previous?.finishIfRunning()
        releaseWakeLock()
        super.onDestroy()
    }

    private fun createNewSession(paths: RuntimePaths, initialCwd: String, disableSeccomp: Boolean): TerminalSession? {
        if (!paths.prootExecutable.exists() || !paths.markerFile.exists()) {
            _sessionState.value = TerminalSessionState(exitCode = -1, title = "环境未就绪")
            stopForegroundAndRelease()
            return null
        }
        paths.ensureSupportDirs()
        val spec = ProotCommand.build(
            paths = paths,
            cmd = listOf("/bin/bash", "--login"),
            cwd = initialCwd,
            disableSeccomp = disableSeccomp,
        )
        val argv = (listOf(spec.executable) + spec.args).toTypedArray()
        val env = spec.env.entries.map { "${it.key}=${it.value}" }.toTypedArray()
        val session = TerminalSession(spec.executable, paths.filesDir.path, argv, env, TRANSCRIPT_ROWS, sessionClient)
        session.mSessionName = "Debian"

        startAsForeground("Debian 终端运行中")
        acquireWakeLock()
        _sessionState.value = TerminalSessionState(session = session, isRunning = true, title = "Debian")
        return session
    }

    private fun stopForegroundAndRelease(startId: Int? = null) {
        releaseWakeLock()
        stopForeground(STOP_FOREGROUND_REMOVE)
        if (startId != null) stopSelf(startId) else stopSelf()
    }

    private fun startAsForeground(statusText: String) {
        val notification = buildNotification(statusText)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun buildNotification(statusText: String): Notification {
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val openPending = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).apply {
                this.flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            flags,
        )
        val stopPending = PendingIntent.getService(
            this, 1,
            Intent(this, TerminalService::class.java).apply { action = ACTION_STOP },
            flags,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle("Code Agent 终端")
            .setContentText(statusText)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openPending)
            .addAction(0, "退出终端", stopPending)
            .build()
    }

    private fun createNotificationChannel() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(CHANNEL_ID, "Linux 终端保活", NotificationManager.IMPORTANCE_LOW).apply {
            description = "保持内置 Debian 终端会话在后台持续运行"
        }
        manager.createNotificationChannel(channel)
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "CodeAgent:TerminalSession").apply {
            setReferenceCounted(false)
            acquire(60 * 60 * 1000L) // 1h safety cap
        }
    }

    private fun releaseWakeLock() {
        runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
        wakeLock = null
    }

    companion object {
        private const val CHANNEL_ID = "terminal_session"
        private const val NOTIFICATION_ID = 1001
        private const val TRANSCRIPT_ROWS = 2000
        const val ACTION_STOP = "com.fish.codeagent.terminal.ACTION_STOP"

        internal fun shouldStopAfterStartCommand(state: TerminalSessionState): Boolean =
            state.isStoppedByUser || (!state.isRunning && state.exitCode != null)
    }
}
