package com.fish.codeagent.chat.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.platform.LocalContext
import com.fish.codeagent.chat.ChatUiState
import com.fish.codeagent.chat.ChatViewModel
import com.fish.codeagent.chat.CodeReviewUiState
import com.fish.codeagent.chat.SessionTransferHelper
import com.fish.codeagent.chat.data.MessageEntity
import com.fish.codeagent.commands.CommandsManagerSheet
import com.fish.codeagent.commands.CustomCommandStore
import com.fish.codeagent.common.SafeFileIo
import com.fish.codeagent.goal.GoalLaunchDialog
import com.fish.codeagent.hooks.HookStore
import com.fish.codeagent.hooks.HooksManagerSheet
import com.fish.codeagent.memory.MemoryManagerSheet
import com.fish.codeagent.memory.MemoryStore
import com.fish.codeagent.permissions.PermissionStore
import com.fish.codeagent.permissions.PermissionsManagerSheet
import com.fish.codeagent.review.ReviewReportDialog
import com.fish.codeagent.settings.SettingsStore
import com.fish.codeagent.skills.SkillDescriptor
import com.fish.codeagent.skills.SkillManager
import com.fish.codeagent.skills.SkillsManagerSheet
import com.fish.codeagent.subagent.AgentsManagerSheet
import com.fish.codeagent.subagent.SubagentStore
import com.fish.codeagent.tasks.BackgroundTaskManager
import com.fish.codeagent.tasks.BackgroundTasksSheet
import com.fish.codeagent.ui.components.ConfirmDeleteDialog
import com.fish.codeagent.workspace.GitChangesSheet
import com.fish.codeagent.workspace.GitWorkspaceManager
import com.fish.codeagent.workspace.RulesEditorDialog
import com.fish.codeagent.workspace.WorkspaceManager
import com.fish.codeagent.workspace.WorkspaceSheet
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal sealed interface ChatOverlay {
    data object NewConversation : ChatOverlay
    data object UpgradeToAgent : ChatOverlay
    data object Workspace : ChatOverlay
    data object GitChanges : ChatOverlay
    data object CodeReview : ChatOverlay
    data object Rules : ChatOverlay
    data object Commands : ChatOverlay
    data object Skills : ChatOverlay
    data object Agents : ChatOverlay
    data object Memory : ChatOverlay
    data object Hooks : ChatOverlay
    data object Permissions : ChatOverlay
    data object ContextInspector : ChatOverlay
    data object Checkpoints : ChatOverlay
    data class JsonExport(val payload: SessionJsonExportPayload) : ChatOverlay
    data object JsonImport : ChatOverlay
    data object Sandbox : ChatOverlay
    data object GoalLaunch : ChatOverlay
    data object BackgroundTasks : ChatOverlay
    data class EditMessage(val message: MessageEntity) : ChatOverlay
}

internal data class ChatOverlayDeps(
    val workspaceManager: WorkspaceManager,
    val gitWorkspaceManager: GitWorkspaceManager,
    val settingsStore: SettingsStore,
    val skillManager: SkillManager? = null,
    val memoryStore: MemoryStore? = null,
    val hookStore: HookStore? = null,
    val permissionStore: PermissionStore? = null,
    val backgroundTaskManager: BackgroundTaskManager? = null,
    val subagentStore: SubagentStore? = null,
    val customCommandStore: CustomCommandStore? = null,
)

@Composable
internal fun ChatScreenOverlays(
    activeOverlay: ChatOverlay?,
    state: ChatUiState,
    reviewState: CodeReviewUiState,
    viewModel: ChatViewModel,
    deps: ChatOverlayDeps,
    onOpenSettings: () -> Unit,
    onStartReview: () -> Unit,
    onInvokeSkill: (SkillDescriptor) -> Unit,
    onInsertCommand: (String) -> Unit,
    onSaveJsonToFile: (title: String, jsonText: String) -> Unit,
    onPickJsonFile: () -> Unit,
    onDismiss: () -> Unit,
) {
    if (activeOverlay == null) return
    val context = LocalContext.current
    val cachedHostDir = state.workspaces.firstOrNull { it.id == state.activeWorkspaceId }?.hostDir
    val resolvedHostDir by produceState(initialValue = cachedHostDir, state.activeWorkspaceId, cachedHostDir) {
        value = cachedHostDir ?: withContext(Dispatchers.IO) { deps.workspaceManager.hostDirFor(state.activeWorkspaceId) }
    }
    val wsId = state.activeWorkspaceId
    val isBusy = state.isStreaming || state.isCompacting

    when (activeOverlay) {
        ChatOverlay.NewConversation -> NewConversationModeDialog(
            onCreate = { asAgent ->
                onDismiss()
                viewModel.newConversation(agentMode = asAgent)
            },
            onDismiss = onDismiss,
        )
        ChatOverlay.UpgradeToAgent -> ConfirmDeleteDialog(
            title = "升级为 Agent 模式？",
            message = "升级后当前会话将启用文件读写、搜索、联网和终端命令工具。为保证工具调用上下文完整，升级后不可切回纯对话模式。",
            confirmLabel = "确认升级",
            destructive = false,
            onConfirm = {
                onDismiss()
                viewModel.upgradeToAgentMode()
            },
            onDismiss = onDismiss,
        )
        ChatOverlay.Workspace -> WorkspaceSheet(
            workspaceManager = deps.workspaceManager,
            activeWorkspaceId = wsId,
            onSelectWorkspace = viewModel::selectWorkspace,
            onDismiss = {
                onDismiss()
                viewModel.refreshWorkspaceSignals()
            },
        )
        ChatOverlay.GitChanges -> GitChangesSheet(
            workspaceId = wsId,
            gitManager = deps.gitWorkspaceManager,
            workspaceManager = deps.workspaceManager,
            settingsStore = deps.settingsStore,
            onChanged = { viewModel.refreshWorkspaceSignals() },
            onDismiss = onDismiss,
            onReviewChanges = {
                onDismiss()
                onStartReview()
            },
        )
        ChatOverlay.CodeReview -> ReviewReportDialog(
            workspaceId = wsId,
            isLoading = reviewState.isLoading,
            report = reviewState.report,
            errorMessage = reviewState.error,
            isAgentBusy = isBusy,
            onRefresh = onStartReview,
            onRequestFix = { fixPrompt ->
                onDismiss()
                viewModel.sendMessage(fixPrompt)
            },
            onDismiss = onDismiss,
        )
        ChatOverlay.Rules -> resolvedHostDir?.let {
            RulesEditorDialog(wsId, it, onSaved = { viewModel.refreshWorkspaceSignals() }, onDismiss = onDismiss)
        }
        ChatOverlay.Skills -> deps.skillManager?.let { mgr ->
            resolvedHostDir?.let { hostDir ->
                SkillsManagerSheet(
                    skillManager = mgr,
                    workspaceId = wsId,
                    workspaceHostDir = hostDir,
                    onInvokeSkill = onInvokeSkill,
                    onChanged = { viewModel.refreshWorkspaceSignals() },
                    onDismiss = onDismiss,
                )
            }
        }
        ChatOverlay.Memory -> deps.memoryStore?.let { store ->
            resolvedHostDir?.let { MemoryManagerSheet(store, wsId, it, onDismiss = onDismiss) }
        }
        ChatOverlay.Hooks -> deps.hookStore?.let { store ->
            resolvedHostDir?.let { HooksManagerSheet(store, wsId, it, onDismiss = onDismiss) }
        }
        ChatOverlay.Permissions -> deps.permissionStore?.let { store ->
            resolvedHostDir?.let { PermissionsManagerSheet(store, wsId, it, onDismiss = onDismiss) }
        }
        ChatOverlay.ContextInspector -> ContextInspectorDialog(
            lastPromptTokens = state.lastPromptTokens,
            contextWindowTokens = state.contextWindowTokens,
            totalPromptTokens = state.totalPromptTokens,
            totalCompletionTokens = state.totalCompletionTokens,
            autoCompactEnabled = state.autoCompactEnabled,
            compactedSummary = state.compactedSummary,
            canCompact = state.messages.size >= 2,
            isBusy = isBusy,
            onCompactNow = viewModel::compactNow,
            onOpenSettings = onOpenSettings,
            onDismiss = onDismiss,
            sessionUsage = state.sessionUsage,
        )
        ChatOverlay.Checkpoints -> CheckpointTimelineSheet(
            checkpoints = state.checkpoints,
            isBusy = isBusy,
            onRollbackToTurn = viewModel::rollbackToTurn,
            onRollbackSingleFile = viewModel::rollbackSingleFile,
            onDismiss = onDismiss,
        )
        is ChatOverlay.JsonExport -> {
            val payload = activeOverlay.payload
            val fileName = SessionTransferHelper.sanitizeFileName(payload.title)
            SessionJsonExportDialog(
                payload = payload,
                onSaveToFile = { onSaveJsonToFile(payload.title, payload.jsonText) },
                onCopy = {
                    val ok = copyTextBounded(context, fileName, payload.jsonText)
                    viewModel.showToast(if (ok) "已复制会话 JSON 到剪贴板" else "会话体积过大，请使用「保存为 .json 文件」")
                },
                onShare = {
                    if (!shareTextBounded(context, "application/json", fileName, payload.jsonText, "分享会话 JSON")) {
                        viewModel.showToast("会话体积过大或无法分享，请使用「保存为 .json 文件」")
                    }
                },
                onDismiss = onDismiss,
            )
        }
        ChatOverlay.JsonImport -> SessionJsonImportDialog(
            onPickFile = onPickJsonFile,
            onImportJson = { viewModel.importConversationJson(it) },
            onToast = viewModel::showToast,
            onDismiss = onDismiss,
        )
        is ChatOverlay.EditMessage -> EditMessageDialog(
            initialText = activeOverlay.message.content,
            hasAttachments = activeOverlay.message.attachmentsJson.isNotBlank(),
            onConfirm = { newText ->
                onDismiss()
                viewModel.editAndResendMessage(activeOverlay.message.id, newText)
            },
            onDismiss = onDismiss,
        )
        ChatOverlay.Sandbox -> SandboxQuickSwitchDialog(
            currentMode = state.sandboxMode,
            planModeLocked = state.planMode,
            networkMode = state.sandboxNetworkMode,
            onSelectMode = { mode ->
                onDismiss()
                viewModel.selectSandboxMode(mode)
            },
            onOpenSettings = onOpenSettings,
            onDismiss = onDismiss,
        )
        ChatOverlay.GoalLaunch -> GoalLaunchDialog(
            onStartGoal = { objective, maxRounds ->
                onDismiss()
                viewModel.startGoal(objective, maxRounds)
            },
            onDismiss = onDismiss,
        )
        ChatOverlay.BackgroundTasks -> deps.backgroundTaskManager?.let {
            BackgroundTasksSheet(it, state.activeConversationId, onDismiss = onDismiss)
        }
        ChatOverlay.Agents -> deps.subagentStore?.let { store ->
            resolvedHostDir?.let { AgentsManagerSheet(store, wsId, it, onDismiss = onDismiss) }
        }
        ChatOverlay.Commands -> deps.customCommandStore?.let { store ->
            resolvedHostDir?.let { hostDir ->
                CommandsManagerSheet(
                    commandStore = store,
                    workspaceId = wsId,
                    workspaceHostDir = hostDir,
                    onInsertCommand = onInsertCommand,
                    onChanged = { viewModel.refreshWorkspaceSignals() },
                    onDismiss = onDismiss,
                )
            }
        }
    }
}

internal const val MAX_BINDER_TEXT_CHARS = 450_000

internal fun copyTextBounded(context: Context, label: String, text: String): Boolean {
    if (text.length > MAX_BINDER_TEXT_CHARS) return false
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return false
    return SafeFileIo.safeRunCatching {
        cm.setPrimaryClip(ClipData.newPlainText(label, text))
        true
    }.getOrDefault(false)
}

internal fun shareTextBounded(
    context: Context,
    mimeType: String,
    subject: String,
    text: String,
    chooserTitle: String,
): Boolean {
    if (text.length > MAX_BINDER_TEXT_CHARS) return false
    val intent = Intent(Intent.ACTION_SEND).apply {
        type = mimeType
        putExtra(Intent.EXTRA_SUBJECT, subject)
        putExtra(Intent.EXTRA_TEXT, text)
    }
    return SafeFileIo.safeRunCatching {
        context.startActivity(Intent.createChooser(intent, chooserTitle))
        true
    }.getOrDefault(false)
}
