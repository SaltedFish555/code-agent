package com.fish.codeagent.chat.ui

import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.fish.codeagent.agent.AgentRuntimeState
import com.fish.codeagent.agent.ApprovalDecision
import com.fish.codeagent.agent.PendingApproval
import com.fish.codeagent.agent.PendingUserQuestion
import com.fish.codeagent.agent.TokenEstimator
import com.fish.codeagent.chat.ChatUiState
import com.fish.codeagent.chat.data.MessageEntity
import com.fish.codeagent.ui.components.ManagerEmptyState

@Composable
internal fun ChatMessageListPane(
    state: ChatUiState,
    runningToolForThisConv: AgentRuntimeState?,
    pendingForThisConv: PendingApproval?,
    pendingQuestionForThisConv: PendingUserQuestion?,
    onEditUserMessage: (MessageEntity) -> Unit,
    onRegenerateAssistant: (MessageEntity) -> Unit,
    onForkFromMessage: (MessageEntity) -> Unit,
    onApprovalDecision: (ApprovalDecision) -> Unit,
    onAnswerQuestion: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val listState = rememberLazyListState()
    val totalListItems = state.messages.size +
        (if (runningToolForThisConv != null) 1 else 0) +
        (if (pendingForThisConv != null) 1 else 0) +
        (if (pendingQuestionForThisConv != null) 1 else 0)

    val isNearBottom by remember {
        derivedStateOf {
            val info = listState.layoutInfo
            val lastVisible = info.visibleItemsInfo.lastOrNull()
            lastVisible == null || lastVisible.index >= info.totalItemsCount - 2
        }
    }
    var initialScrolledConvId by remember { mutableStateOf<Long?>(null) }

    LaunchedEffect(state.activeConversationId, state.messagesLoadedForId, totalListItems) {
        val activeId = state.activeConversationId
        if (activeId != null && state.messagesLoadedForId == activeId && initialScrolledConvId != activeId) {
            initialScrolledConvId = activeId
            if (totalListItems > 0) listState.scrollToItem(totalListItems - 1)
        }
    }
    LaunchedEffect(
        totalListItems,
        pendingForThisConv?.toolCallId,
        pendingQuestionForThisConv?.toolCallId,
        runningToolForThisConv?.activeToolName,
    ) {
        if (totalListItems > 0 && initialScrolledConvId == state.activeConversationId && isNearBottom) {
            listState.animateScrollToItem(totalListItems - 1)
        }
    }
    LaunchedEffect(state.messages.lastOrNull()?.content?.length, state.messages.lastOrNull()?.reasoning?.length) {
        if (totalListItems > 0 && isNearBottom) listState.scrollBy(100_000f)
    }

    Box(modifier = modifier) {
        if (state.messages.isEmpty()) {
            Box(modifier = Modifier.fillMaxSize().padding(28.dp), contentAlignment = Alignment.Center) {
                ManagerEmptyState(
                    title = when {
                        state.agentMode && state.planMode -> "Plan 规划模式（只读）"
                        state.agentMode -> "Code Agent 已就绪"
                        else -> "纯对话模式"
                    },
                    message = when {
                        state.agentMode && state.planMode ->
                            "工作区 ${state.activeWorkspaceId} · 仅启用只读调研工具\n先分析代码并输出实施方案，批准后再一键开始修改"
                        state.agentMode ->
                            "工作区 ${state.activeWorkspaceId} · 上下文窗口 ${TokenEstimator.formatCompact(state.contextWindowTokens)}\n支持文件读写、联网搜索、运行命令与一键回滚"
                        else -> "不携带工具定义，轻量快速对话（可随时从顶栏升级为 Agent 模式）"
                    },
                )
            }
        } else {
            LazyColumn(state = listState, modifier = Modifier.fillMaxSize(), contentPadding = PaddingValues(vertical = 8.dp)) {
                items(state.messages, key = { it.id }) { msg ->
                    MessageItem(
                        message = msg,
                        isBusy = state.isStreaming || state.isCompacting,
                        onEditUserMessage = onEditUserMessage,
                        onRegenerateAssistant = onRegenerateAssistant,
                        onForkFromMessage = onForkFromMessage,
                    )
                }
                runningToolForThisConv?.let { rt ->
                    item(key = "running_tool") {
                        RunningToolCard(
                            step = rt.currentStep,
                            maxSteps = rt.maxSteps,
                            toolName = rt.activeToolName.orEmpty(),
                            toolTitle = rt.activeToolTitle.orEmpty(),
                            streamingOutput = rt.streamingToolOutput,
                        )
                    }
                }
                pendingForThisConv?.let { p ->
                    item(key = "approval_${p.toolCallId}") { ApprovalCard(pending = p, onDecision = onApprovalDecision) }
                }
                pendingQuestionForThisConv?.let { q ->
                    item(key = "question_${q.toolCallId}") { AskUserCard(pending = q, onAnswer = onAnswerQuestion) }
                }
            }
        }
    }
}
