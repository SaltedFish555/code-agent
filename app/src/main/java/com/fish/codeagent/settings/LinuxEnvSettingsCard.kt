package com.fish.codeagent.settings

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.fish.codeagent.runtime.AptMirror
import com.fish.codeagent.runtime.InstallState
import com.fish.codeagent.runtime.RootfsSource
import com.fish.codeagent.ui.components.ConfirmDeleteDialog

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun LinuxEnvSettingsCard(
    uiState: SettingsUiState,
    onSaveRootfsUrl: (String) -> Unit,
    onSelectMirror: (AptMirror) -> Unit,
    onInstall: (String) -> Unit,
    onImportLocal: (Uri) -> Unit,
    onSelfCheck: () -> Unit,
    onReset: () -> Unit,
) {
    val context = LocalContext.current
    var rootfsUrl by remember { mutableStateOf(uiState.settings.rootfsUrl) }
    var showResetDialog by remember { mutableStateOf(false) }

    LaunchedEffect(uiState.settings.rootfsUrl) {
        if (rootfsUrl != uiState.settings.rootfsUrl) rootfsUrl = uiState.settings.rootfsUrl
    }

    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) onImportLocal(uri)
    }

    SettingsSectionCard(title = "Linux 环境（PRoot + Debian arm64）", spacing = 12.dp) {
        val statusText = when (val s = uiState.installState) {
            InstallState.NotInstalled -> "状态：未安装"
            is InstallState.Downloading -> "状态：下载中（${formatSize(s.bytesRead)} / ${formatSize(s.totalBytes)}）"
            InstallState.Verifying -> "状态：正在校验 SHA256..."
            is InstallState.Extracting -> "状态：解压中（已解压 ${s.entriesExtracted} 项）"
            InstallState.Configuring -> "状态：配置中..."
            is InstallState.Ready -> "状态：已就绪（${s.metadata.version} · 占用 ${formatSize(uiState.diskUsageBytes)}）"
            is InstallState.Failed -> "状态：安装失败（${s.message}）"
        }
        Text(
            text = statusText,
            style = MaterialTheme.typography.bodyMedium,
            color = if (uiState.installState is InstallState.Failed) {
                MaterialTheme.colorScheme.error
            } else {
                MaterialTheme.colorScheme.onSurface
            },
        )

        val progress: Float? = when (val s = uiState.installState) {
            is InstallState.Downloading -> s.progress
            is InstallState.Extracting -> s.progress
            else -> null
        }
        val isBusy = uiState.installState is InstallState.Downloading ||
            uiState.installState is InstallState.Verifying ||
            uiState.installState is InstallState.Extracting ||
            uiState.installState is InstallState.Configuring
        if (isBusy) {
            if (progress != null) LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
            else LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        }

        Text("apt 软件源", style = MaterialTheme.typography.labelLarge)
        ChipOptionRow(AptMirror.entries, uiState.settings.aptMirror, { it.displayName }, onSelectMirror)

        OutlinedTextField(
            value = rootfsUrl,
            onValueChange = { rootfsUrl = it },
            label = { Text("Rootfs 下载地址（留空恢复默认）") },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
        )

        fun resolveEffectiveUrl(): String = rootfsUrl.trim().ifEmpty { RootfsSource.DEFAULT_URL }.also { rootfsUrl = it }

        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { onSaveRootfsUrl(resolveEffectiveUrl()) }, enabled = !isBusy) { Text("保存地址") }
            Button(onClick = { onInstall(resolveEffectiveUrl()) }, enabled = !isBusy) {
                Text(if (uiState.installState is InstallState.Ready) "重新安装" else "在线安装")
            }
            OutlinedButton(
                onClick = {
                    try {
                        filePicker.launch(arrayOf("*/*"))
                    } catch (_: ActivityNotFoundException) {
                        Toast.makeText(context, "当前设备未安装系统文件选择器", Toast.LENGTH_SHORT).show()
                    }
                },
                enabled = !isBusy,
            ) { Text("导入本地包") }

            if (uiState.installState is InstallState.Ready) {
                OutlinedButton(onClick = onSelfCheck, enabled = !uiState.runningSelfCheck) {
                    if (uiState.runningSelfCheck) CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                    else Text("环境自检")
                }
                OutlinedButton(
                    onClick = { showResetDialog = true },
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
                ) { Text("重置环境") }
            }
        }

        uiState.selfCheckOutput?.takeIf { it.isNotBlank() }?.let { output ->
            Text(output, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
        }
    }

    SettingsSectionCard(title = "后台子进程限制说明（Android 12+）", spacing = 8.dp) {
        Text(
            text = "若运行 apt 或并发任务时被系统静默终止（Phantom Process Killer），可在系统「开发者选项 → 停用子进程限制」开启开关，或连接电脑执行下方 adb 命令：",
            style = MaterialTheme.typography.bodySmall,
        )
        val adbCmd = "adb shell device_config put activity_manager max_phantom_processes 2147483647"
        Text(adbCmd, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            TextButton(
                onClick = {
                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return@TextButton
                    cm.setPrimaryClip(ClipData.newPlainText("adb", adbCmd))
                    Toast.makeText(context, "adb 命令已复制", Toast.LENGTH_SHORT).show()
                },
            ) { Text("复制 adb 命令") }
        }
    }

    if (showResetDialog) {
        ConfirmDeleteDialog(
            title = "确认重置 Linux 环境？",
            message = "将安全删除 rootfs 目录及你在 Debian 中安装的软件与文件，且不可恢复。",
            confirmLabel = "确认重置",
            onConfirm = {
                showResetDialog = false
                onReset()
            },
            onDismiss = { showResetDialog = false },
        )
    }
}

private fun formatSize(bytes: Long): String {
    if (bytes <= 0L) return "0 MB"
    val mb = bytes / (1024.0 * 1024.0)
    return if (mb >= 1.0) "%.1f MB".format(mb) else "${bytes / 1024} KB"
}
