package com.fish.codeagent.agent

import com.fish.codeagent.chat.data.ChatDao
import com.fish.codeagent.chat.data.MessageEntity
import com.fish.codeagent.chat.data.MessageRole
import com.fish.codeagent.chat.data.MessageStatus
import com.fish.codeagent.goal.GoalPromptPolicy
import com.fish.codeagent.goal.TodoItem
import com.fish.codeagent.goal.TodoStore
import com.fish.codeagent.goal.incompleteItems
import com.fish.codeagent.hooks.HookEngine
import com.fish.codeagent.hooks.HookEvent
import com.fish.codeagent.hooks.HookEventInput
import com.fish.codeagent.hooks.HookRunResult
import com.fish.codeagent.sandbox.SandboxConfig
import com.fish.codeagent.sandbox.SandboxMode
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import java.io.File

internal sealed interface TurnExitDecision {
    data class ContinueStep(val effectiveMaxSteps: Int, val stopHookRetries: Int) : TurnExitDecision
    data class ContinueNextAuditRound(val nextAuditRound: Int) : TurnExitDecision
    data object Finish : TurnExitDecision
}

/**
 * Evaluates turn completion gates for [AgentLoop] when the LLM produces a final response with
 * no tool calls: late steering messages, `STOP` lifecycle hooks, and autonomous `/goal` self-audit loops.
 */
internal class AgentTurnExitCoordinator(
    private val dao: ChatDao,
    private val steeringQueue: SteeringQueue,
    private val hookEngine: HookEngine?,
    private val state: MutableStateFlow<AgentRuntimeState>,
    private val onForegroundStatus: (conversationId: Long?, status: String?) -> Unit,
    private val onAgentEvent: (AgentNotificationEvent) -> Unit,
) {
    suspend fun drainSteeringMessages(conversationId: Long): Int {
        val pending = steeringQueue.drain(conversationId)
        if (pending.isEmpty()) return 0
        val baseTime = System.currentTimeMillis()
        pending.forEachIndexed { idx, item ->
            dao.insertMessage(
                MessageEntity(
                    conversationId = conversationId,
                    role = MessageRole.USER,
                    content = item.text,
                    status = MessageStatus.DONE,
                    createdAt = baseTime + idx,
                ),
            )
        }
        dao.touchConversation(conversationId, baseTime + pending.size)
        return pending.size
    }

    suspend fun handleNoToolCallsExit(
        conversationId: Long,
        convTitle: String,
        workspaceId: String,
        hostDir: File,
        guestPath: String,
        effectiveSandboxMode: SandboxMode,
        sandboxConfig: SandboxConfig,
        planMode: Boolean,
        effectiveGoalMode: Boolean,
        goalObjective: String,
        auditRound: Int,
        boundedMaxAuditRounds: Int,
        activeTodoStore: TodoStore?,
        step: Int,
        effectiveMaxSteps: Int,
        maxAllowedSteps: Int,
        stopHookRetries: Int,
        contentBuf: StringBuilder,
        persistAssistant: suspend (status: String) -> Unit,
    ): TurnExitDecision {
        var nextMaxSteps = effectiveMaxSteps
        var nextStopRetries = stopHookRetries

        val steeredAtExit = drainSteeringMessages(conversationId)
        if (steeredAtExit > 0) {
            if (step >= nextMaxSteps && nextMaxSteps < maxAllowedSteps) nextMaxSteps++
            if (step < nextMaxSteps) {
                state.update { it.copy(maxSteps = nextMaxSteps, statusBanner = "已插入 $steeredAtExit 条排队指令，继续执行下一步...") }
                onForegroundStatus(conversationId, "已插入排队指令，继续执行下一步...")
                return TurnExitDecision.ContinueStep(nextMaxSteps, nextStopRetries)
            }
        }

        val stopHookResult = hookEngine?.evaluate(
            HookEventInput(
                event = HookEvent.STOP,
                conversationId = conversationId,
                workspaceId = workspaceId,
                workspaceHostDir = hostDir,
                workspaceGuestPath = guestPath,
                assistantText = contentBuf.toString(),
                sandboxMode = effectiveSandboxMode,
                sandboxConfig = sandboxConfig,
                planMode = planMode,
            ),
        )
        if (stopHookResult != null && stopHookResult.isBlocked &&
            nextStopRetries < HookEngine.MAX_STOP_HOOK_RETRIES &&
            (step < nextMaxSteps || nextMaxSteps < maxAllowedSteps)
        ) {
            nextStopRetries++
            if (step >= nextMaxSteps && nextMaxSteps < maxAllowedSteps) nextMaxSteps++
            val hookName = stopHookResult.blockedByHookName ?: "Stop Hook"
            val reason = stopHookResult.reason?.trim().orEmpty().ifEmpty { "未通过结束前检查" }
            insertAndTouch(
                conversationId, MessageRole.USER,
                "${HookEngine.STOP_HOOK_AUDIT_PREFIX} ($hookName) · 第 $nextStopRetries/${HookEngine.MAX_STOP_HOOK_RETRIES} 次]\n$reason\n\n请根据上述 Hook 反馈修复问题后再给出最终回复。",
            )
            state.update {
                it.copy(
                    maxSteps = nextMaxSteps,
                    statusBanner = "Stop Hook 拦截（$hookName），正在自动修复（$nextStopRetries/${HookEngine.MAX_STOP_HOOK_RETRIES}）...",
                )
            }
            onForegroundStatus(
                conversationId,
                "Stop Hook 拦截（$hookName），第 $nextStopRetries/${HookEngine.MAX_STOP_HOOK_RETRIES} 次重试...",
            )
            return TurnExitDecision.ContinueStep(nextMaxSteps, nextStopRetries)
        }

        val stopNotes = buildStopHookNotes(stopHookResult)
        if (stopNotes.isNotEmpty()) {
            if (contentBuf.isNotEmpty()) contentBuf.append("\n\n")
            contentBuf.append(stopNotes)
            persistAssistant(MessageStatus.DONE)
        }
        if (!effectiveGoalMode) {
            onAgentEvent(AgentNotificationEvent.Completed(conversationId, convTitle, contentBuf.toString().trim(), isPlanReady = planMode))
            return TurnExitDecision.Finish
        }

        val assistantText = contentBuf.toString()
        val currentTodos = activeTodoStore?.getTodos(conversationId).orEmpty()
        if (activeTodoStore?.getGoalState(conversationId)?.let { !it.active && !it.completed } == true) {
            return TurnExitDecision.Finish
        }

        if (GoalPromptPolicy.isGoalSatisfied(assistantText, currentTodos)) {
            activeTodoStore?.finishGoal(conversationId, completed = true)
            onAgentEvent(
                AgentNotificationEvent.Completed(
                    conversationId = conversationId,
                    conversationTitle = convTitle,
                    preview = GoalPromptPolicy.stripCompletionMarker(assistantText),
                    isGoalCompleted = true,
                ),
            )
            return TurnExitDecision.Finish
        }

        if (auditRound < boundedMaxAuditRounds) {
            val nextRound = auditRound + 1
            activeTodoStore?.advanceGoalRound(conversationId)
            val auditPrompt = GoalPromptPolicy.buildSelfAuditPrompt(
                nextAuditRound = nextRound,
                maxAuditRounds = boundedMaxAuditRounds,
                objective = goalObjective,
                todos = currentTodos,
                missingMarker = !GoalPromptPolicy.containsCompletionMarker(assistantText),
            )
            insertAndTouch(conversationId, MessageRole.USER, auditPrompt)
            state.update {
                it.copy(
                    goalAuditRound = nextRound,
                    statusBanner = "Goal 自动验收：进入第 $nextRound/$boundedMaxAuditRounds 轮自检...",
                )
            }
            onForegroundStatus(conversationId, "Goal 第 $nextRound/$boundedMaxAuditRounds 轮：自动验收中...")
            return TurnExitDecision.ContinueNextAuditRound(nextRound)
        }

        activeTodoStore?.finishGoal(conversationId, completed = false)
        val limitMsg = buildGoalRoundLimitNotice(boundedMaxAuditRounds, currentTodos)
        insertAndTouch(conversationId, MessageRole.ASSISTANT, limitMsg)
        onAgentEvent(AgentNotificationEvent.Completed(conversationId, convTitle, limitMsg))
        return TurnExitDecision.Finish
    }

    fun buildSessionHooksContext(result: HookRunResult?): String {
        if (result == null) return ""
        val ctx = result.formattedAdditionalContext()
        val warns = result.formattedWarnings()
        return buildString {
            if (ctx.isNotEmpty()) appendLine(ctx)
            if (warns.isNotEmpty()) appendLine("[Hook Warnings]\n$warns")
        }.trim()
    }

    private suspend fun insertAndTouch(conversationId: Long, role: String, content: String) {
        val now = System.currentTimeMillis()
        dao.insertMessage(
            MessageEntity(
                conversationId = conversationId,
                role = role,
                content = content,
                status = MessageStatus.DONE,
                createdAt = now,
            ),
        )
        dao.touchConversation(conversationId, now)
    }

    private fun buildStopHookNotes(result: HookRunResult?): String = if (result == null) "" else buildList {
        if (result.isBlocked) {
            val name = result.blockedByHookName ?: "Stop Hook"
            val reason = result.reason?.trim().orEmpty().ifEmpty { "未通过检查" }
            add("> [Hook 提示] Stop Hook「$name」在达到最大重试次数（${HookEngine.MAX_STOP_HOOK_RETRIES} 次）后仍未通过：$reason")
        }
        result.formattedAdditionalContext().takeIf { it.isNotEmpty() }?.let { add("---\n**[Hook 提示]**\n$it") }
        result.formattedWarnings().takeIf { it.isNotEmpty() }?.let { add("> [Hook 警告] $it") }
    }.joinToString("\n\n")

    private fun buildGoalRoundLimitNotice(maxAuditRounds: Int, todos: List<TodoItem>): String {
        val open = todos.incompleteItems()
        return buildString {
            append("Goal 自动验收已达到最大轮数上限（$maxAuditRounds 轮），已暂停执行。")
            if (open.isNotEmpty()) {
                append("尚有 ${open.size} 项未完成任务：")
                append(open.take(3).joinToString("；") { it.content })
                if (open.size > 3) append(" 等。")
            }
            append("你可以检查进度后回复「继续」或重新发起 /goal。")
        }
    }
}
