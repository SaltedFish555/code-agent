package com.fish.codeagent.agent

import android.Manifest
import android.app.Activity
import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.fish.codeagent.MainActivity
import com.fish.codeagent.R
import com.fish.codeagent.common.SafeFileIo
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

sealed interface AgentNotificationEvent {
    data class ApprovalRequired(val conversationId: Long, val conversationTitle: String, val actionTitle: String) : AgentNotificationEvent
    data class ClearApproval(val conversationId: Long) : AgentNotificationEvent
    data class QuestionRequired(val conversationId: Long, val conversationTitle: String, val question: String) : AgentNotificationEvent
    data class ClearQuestion(val conversationId: Long) : AgentNotificationEvent
    data class Completed(
        val conversationId: Long,
        val conversationTitle: String,
        val preview: String,
        val isPlanReady: Boolean = false,
        val isGoalCompleted: Boolean = false,
    ) : AgentNotificationEvent
    data class Failed(val conversationId: Long, val conversationTitle: String, val errorMessage: String) : AgentNotificationEvent
}

/**
 * Posts high-priority alerts (approval needed, completion, failure) when the app is in background,
 * with tap-to-open deep linking straight to the target conversation.
 */
class AgentNotificationManager(
    private val context: Context,
) : Application.ActivityLifecycleCallbacks {
    private val startedActivities = AtomicInteger(0)
    private val activeApprovalConvId = AtomicLong(-1L)
    private val activeQuestionConvId = AtomicLong(-1L)

    val isAppInForeground: Boolean get() = startedActivities.get() > 0

    fun register(application: Application) {
        application.registerActivityLifecycleCallbacks(this)
        ensureChannel()
    }

    fun onEvent(event: AgentNotificationEvent) {
        when (event) {
            is AgentNotificationEvent.ClearApproval -> clearSlot(activeApprovalConvId, APPROVAL_NOTIFICATION_ID, event.conversationId)
            is AgentNotificationEvent.ClearQuestion -> clearSlot(activeQuestionConvId, QUESTION_NOTIFICATION_ID, event.conversationId)
            is AgentNotificationEvent.ApprovalRequired -> if (!isAppInForeground) {
                activeApprovalConvId.set(event.conversationId)
                postAlert(APPROVAL_NOTIFICATION_ID, event.conversationId, "Agent 等待你审批", "「${event.conversationTitle}」请求执行：${event.actionTitle}")
            }
            is AgentNotificationEvent.QuestionRequired -> if (!isAppInForeground) {
                activeQuestionConvId.set(event.conversationId)
                val snippet = event.question.replace('\n', ' ').trim().take(90)
                postAlert(QUESTION_NOTIFICATION_ID, event.conversationId, "Agent 需要你确认选择", "「${event.conversationTitle}」$snippet")
            }
            is AgentNotificationEvent.Completed -> {
                clearPendingPrompts()
                if (isAppInForeground) return
                val headline = when {
                    event.isGoalCompleted -> "Goal 自主任务已完成"
                    event.isPlanReady -> "Plan 实施方案已就绪"
                    else -> "Agent 已完成任务"
                }
                val snippet = event.preview.replace('\n', ' ').trim().take(80)
                val body = if (snippet.isNotBlank()) "「${event.conversationTitle}」$snippet" else "「${event.conversationTitle}」已处理完毕，点击查看结果"
                postAlert(RESULT_NOTIFICATION_ID, event.conversationId, headline, body)
            }
            is AgentNotificationEvent.Failed -> {
                clearPendingPrompts()
                if (!isAppInForeground) {
                    postAlert(
                        notificationId = RESULT_NOTIFICATION_ID,
                        conversationId = event.conversationId,
                        title = "Agent 任务执行失败",
                        body = "「${event.conversationTitle}」${event.errorMessage.take(80)}",
                    )
                }
            }
        }
    }

    fun clearAllAlerts() {
        clearPendingPrompts()
        notificationManager().cancel(RESULT_NOTIFICATION_ID)
    }

    private fun clearSlot(slot: AtomicLong, notifId: Int, convId: Long) {
        val active = slot.get()
        if (active == -1L || active == convId) {
            slot.set(-1L)
            notificationManager().cancel(notifId)
        }
    }

    private fun clearPendingPrompts() {
        activeApprovalConvId.set(-1L)
        activeQuestionConvId.set(-1L)
        val nm = notificationManager()
        nm.cancel(APPROVAL_NOTIFICATION_ID)
        nm.cancel(QUESTION_NOTIFICATION_ID)
    }

    private fun postAlert(notificationId: Int, conversationId: Long, title: String, body: String) {
        if (!hasNotificationPermission()) return
        ensureChannel()
        val openIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(EXTRA_CONVERSATION_ID, conversationId)
        }
        val requestCode = notificationId * 31 + (conversationId xor (conversationId ushr 32)).toInt()
        val pending = PendingIntent.getActivity(
            context,
            requestCode,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = NotificationCompat.Builder(context, ALERT_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(pending)
            .build()
        SafeFileIo.safeRunCatching { notificationManager().notify(notificationId, notification) }
    }

    private fun hasNotificationPermission(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    private fun ensureChannel() {
        val channel = NotificationChannel(ALERT_CHANNEL_ID, "Agent 任务与审批提醒", NotificationManager.IMPORTANCE_HIGH).apply {
            description = "后台执行任务时，推送待审批、任务完成与异常提醒"
        }
        notificationManager().createNotificationChannel(channel)
    }

    private fun notificationManager(): NotificationManager =
        context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    override fun onActivityStarted(activity: Activity) {
        if (startedActivities.incrementAndGet() == 1) clearAllAlerts()
    }

    override fun onActivityStopped(activity: Activity) {
        startedActivities.updateAndGet { (it - 1).coerceAtLeast(0) }
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
    override fun onActivityResumed(activity: Activity) = Unit
    override fun onActivityPaused(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
    override fun onActivityDestroyed(activity: Activity) = Unit

    companion object {
        const val EXTRA_CONVERSATION_ID = "extra_open_conversation_id"
        private const val ALERT_CHANNEL_ID = "agent_alerts"
        private const val APPROVAL_NOTIFICATION_ID = 2001
        private const val RESULT_NOTIFICATION_ID = 2002
        private const val QUESTION_NOTIFICATION_ID = 2003
    }
}
