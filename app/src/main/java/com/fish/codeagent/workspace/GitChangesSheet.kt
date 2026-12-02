package com.fish.codeagent.workspace

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.RateReview
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.fish.codeagent.common.SafeFileIo
import com.fish.codeagent.settings.SettingsStore
import com.fish.codeagent.ui.components.ConfirmDeleteDialog
import com.fish.codeagent.ui.components.ManagerEmptyState
import com.fish.codeagent.ui.components.ManagerSheetTopBar
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

internal enum class GitSheetTab(val label: String) {
    CHANGES("变更"), BRANCH_STASH("分支与暂存"), LOG("历史"),
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun GitChangesSheet(
    workspaceId: String,
    gitManager: GitWorkspaceManager,
    workspaceManager: WorkspaceManager,
    settingsStore: SettingsStore,
    onChanged: () -> Unit,
    onDismiss: () -> Unit,
    onReviewChanges: (() -> Unit)? = null,
    branchStashManager: GitBranchStashManager = gitManager.branchStashManager,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()

    var snapshot by remember(workspaceId) { mutableStateOf<GitStatusSnapshot?>(null) }
    var loading by remember(workspaceId) { mutableStateOf(true) }
    var busyAction by remember(workspaceId) { mutableStateOf(false) }
    var activeTab by remember(workspaceId) { mutableStateOf(GitSheetTab.CHANGES) }
    var refreshKey by remember(workspaceId) { mutableIntStateOf(0) }
    var reloadGeneration by remember(workspaceId) { mutableIntStateOf(0) }
    var reloadJob by remember(workspaceId) { mutableStateOf<Job?>(null) }
    var commitMessage by remember(workspaceId) { mutableStateOf("") }
    var feedback by remember(workspaceId) { mutableStateOf<String?>(null) }
    var isErrorFeedback by remember(workspaceId) { mutableStateOf(false) }
    var showPushDialog by remember(workspaceId) { mutableStateOf(false) }
    var pendingDiscard by remember(workspaceId) { mutableStateOf<GitFileChange?>(null) }
    val expandedPaths = remember(workspaceId) { mutableStateMapOf<String, Boolean>() }
    val diffCache = remember(workspaceId) { mutableStateMapOf<String, String>() }

    fun setStatus(msg: String?, isError: Boolean = false) {
        feedback = msg
        isErrorFeedback = isError
    }

    fun reload() {
        reloadJob?.cancel()
        val gen = ++reloadGeneration
        reloadJob = scope.launch {
            loading = true
            diffCache.clear()
            expandedPaths.clear()
            try {
                SafeFileIo.safeRunCatching { gitManager.inspectStatus(workspaceId) }.fold(
                    onSuccess = {
                        if (gen == reloadGeneration) {
                            snapshot = it
                            refreshKey++
                            onChanged()
                        }
                    },
                    onFailure = { if (gen == reloadGeneration) setStatus(it.message ?: "读取 Git 状态失败", true) },
                )
            } finally {
                if (gen == reloadGeneration) loading = false
            }
        }
    }

    fun <T> runBusy(
        pendingMsg: String? = null,
        fallbackError: String = "操作失败",
        onSuccess: (T) -> Unit,
        block: suspend () -> Result<T>,
    ) {
        scope.launch {
            busyAction = true
            if (pendingMsg != null) setStatus(pendingMsg, false)
            val res = try {
                SafeFileIo.safeRunCatching { block() }.fold({ it }, { Result.failure(it) })
            } finally {
                busyAction = false
            }
            res.fold(onSuccess = onSuccess, onFailure = { setStatus(it.message ?: fallbackError, true) })
        }
    }

    LaunchedEffect(workspaceId) { reload() }

    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            val branch = snapshot?.branch.orEmpty()
            ManagerSheetTopBar(
                title = "Git 变更 · $workspaceId",
                subtitle = if (branch.isNotBlank()) "分支：$branch · ${snapshot?.changes?.size ?: 0} 个文件有变更" else null,
            ) {
                IconButton(onClick = ::reload, enabled = !loading && !busyAction) { Icon(Icons.Default.Refresh, contentDescription = "刷新") }
            }

            feedback?.takeIf { it.isNotBlank() }?.let { msg ->
                Text(
                    text = msg,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (isErrorFeedback) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                )
            }

            val snap = snapshot
            when {
                loading || snap == null -> Row(
                    modifier = Modifier.padding(vertical = 24.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                    Text("正在读取 Git 状态...", style = MaterialTheme.typography.bodySmall)
                }
                !snap.linuxReady -> Text("请先在终端或设置页安装 Debian 环境后使用 Git 变更视图。", style = MaterialTheme.typography.bodySmall)
                !snap.gitInstalled -> {
                    Text("Debian 中尚未安装 git。", style = MaterialTheme.typography.bodySmall)
                    Button(
                        enabled = !busyAction,
                        onClick = {
                            runBusy(
                                pendingMsg = "正在安装 git...",
                                onSuccess = {
                                    setStatus("git 安装成功")
                                    reload()
                                },
                            ) { workspaceManager.installGit() }
                        },
                    ) { Text("一键安装 git") }
                }
                !snap.isGitRepo -> {
                    Text("当前工作区还不是 Git 仓库，初始化后即可追踪变更与提交。", style = MaterialTheme.typography.bodySmall)
                    Button(
                        enabled = !busyAction,
                        onClick = {
                            runBusy(
                                onSuccess = {
                                    setStatus("已初始化 Git 仓库")
                                    reload()
                                },
                            ) { gitManager.initRepo(workspaceId) }
                        },
                    ) { Text("初始化 Git 仓库 (git init)") }
                }
                else -> {
                    GitSheetTabStrip(activeTab, snap.changes.size) { activeTab = it }
                    HorizontalDivider()
                    when (activeTab) {
                        GitSheetTab.CHANGES -> {
                            if (snap.changes.isEmpty()) {
                                ManagerEmptyState("工作区干净，暂无未提交的变更。")
                            } else {
                                LazyColumn(modifier = Modifier.heightIn(max = 260.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    items(snap.changes, key = { "${it.statusCode}:${it.path}" }) { item ->
                                        val expanded = expandedPaths[item.path] == true
                                        GitChangeFileRow(
                                            change = item,
                                            expanded = expanded,
                                            diffText = diffCache[item.path],
                                            discardEnabled = !busyAction,
                                            onToggle = {
                                                val next = !expanded
                                                expandedPaths[item.path] = next
                                                if (next && !diffCache.containsKey(item.path)) {
                                                    val capturedGen = reloadGeneration
                                                    scope.launch {
                                                        val diff = SafeFileIo.safeRunCatching { gitManager.loadFileDiff(workspaceId, item) }
                                                            .getOrElse { "加载 Diff 失败：${it.message}" }
                                                        if (capturedGen == reloadGeneration) diffCache[item.path] = diff
                                                    }
                                                }
                                            },
                                            onRequestDiscard = { pendingDiscard = item },
                                        )
                                    }
                                }
                                HorizontalDivider()
                                OutlinedTextField(
                                    value = commitMessage,
                                    onValueChange = { commitMessage = it },
                                    label = { Text("Commit Message") },
                                    placeholder = { Text("feat: 描述本次改动...") },
                                    singleLine = true,
                                    enabled = !busyAction,
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }
                            FlowRow(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                if (snap.changes.isNotEmpty()) {
                                    onReviewChanges?.let {
                                        OutlinedButton(enabled = !busyAction, onClick = it) {
                                            Icon(Icons.Default.RateReview, contentDescription = null, modifier = Modifier.size(15.dp))
                                            Text("审查变更", modifier = Modifier.padding(start = 4.dp))
                                        }
                                    }
                                    OutlinedButton(
                                        enabled = !busyAction,
                                        onClick = {
                                            setStatus(null)
                                            runBusy(
                                                onSuccess = {
                                                    commitMessage = it
                                                    setStatus("已生成建议提交信息，可修改后提交")
                                                },
                                            ) {
                                                gitManager.generateCommitMessage(workspaceId, settingsStore.settings.first().toLlmConfig())
                                            }
                                        },
                                    ) {
                                        Icon(Icons.Default.AutoAwesome, contentDescription = null, modifier = Modifier.size(15.dp))
                                        Text("AI 生成", modifier = Modifier.padding(start = 4.dp))
                                    }
                                    Button(
                                        enabled = !busyAction && commitMessage.isNotBlank(),
                                        onClick = {
                                            val msgToCommit = commitMessage
                                            runBusy(
                                                onSuccess = {
                                                    commitMessage = ""
                                                    setStatus("提交成功")
                                                    reload()
                                                },
                                            ) {
                                                gitManager.commitAll(workspaceId, msgToCommit)
                                            }
                                        },
                                    ) { Text("提交") }
                                }
                                OutlinedButton(enabled = !busyAction, onClick = { showPushDialog = true }) {
                                    Icon(Icons.Default.CloudUpload, contentDescription = null, modifier = Modifier.size(15.dp))
                                    Text("推送", modifier = Modifier.padding(start = 4.dp))
                                }
                            }
                        }
                        GitSheetTab.BRANCH_STASH -> GitBranchStashPanel(
                            workspaceId = workspaceId,
                            manager = branchStashManager,
                            hasUncommittedChanges = snap.changes.isNotEmpty(),
                            busyAction = busyAction,
                            refreshKey = refreshKey,
                            onBusyChange = { busyAction = it },
                            onFeedback = { msg, err -> setStatus(msg, err) },
                            onRepoMutated = ::reload,
                        )
                        GitSheetTab.LOG -> GitCommitLogPanel(workspaceId, branchStashManager, refreshKey) { setStatus(it, true) }
                    }
                }
            }
        }
    }

    pendingDiscard?.let { target ->
        val warn = if (target.kind == GitChangeKind.UNTRACKED) "将永久删除未追踪文件 ${target.path}，操作不可撤销。"
        else "将丢弃对 ${target.path} 的未提交改动并恢复至 Git 基线版本，操作不可撤销。"
        ConfirmDeleteDialog(
            title = "确认还原文件？",
            message = warn,
            confirmLabel = "确认还原",
            busy = busyAction,
            onDismiss = { pendingDiscard = null },
            onConfirm = {
                pendingDiscard = null
                runBusy(
                    fallbackError = "还原失败",
                    onSuccess = {
                        setStatus(it)
                        reload()
                    },
                ) {
                    branchStashManager.discardFile(workspaceId, target)
                }
            },
        )
    }

    if (showPushDialog) {
        GitPushDialog(
            busyAction = busyAction,
            onDismiss = { showPushDialog = false },
            onConfirm = { token ->
                showPushDialog = false
                runBusy(onSuccess = { setStatus("推送成功：$it") }) { gitManager.push(workspaceId, token) }
            },
        )
    }
}
