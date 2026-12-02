package com.fish.codeagent.terminal

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.os.Build
import android.os.IBinder
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import com.fish.codeagent.common.SafeFileIo
import com.fish.codeagent.runtime.InstallState
import com.fish.codeagent.runtime.RootfsInstaller
import com.fish.codeagent.runtime.RuntimePaths
import com.fish.codeagent.workspace.WorkspaceManager
import com.termux.view.TerminalView
import java.util.Locale

@Composable
fun TerminalScreen(
    paths: RuntimePaths,
    installer: RootfsInstaller,
    workspaceManager: WorkspaceManager,
    onInstallClick: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    val installState by installer.state.collectAsState()
    val activeWorkspaceId by workspaceManager.activeWorkspaceId.collectAsState()
    val activeGuestPath = workspaceManager.guestPathFor(activeWorkspaceId)

    when (val s = installState) {
        is InstallState.Ready -> ReadyTerminalContent(paths, activeWorkspaceId, activeGuestPath)
        else -> InstallGuideContent(s, onInstallClick, onOpenSettings)
    }
}

private class TerminalViewHolder {
    var view: TerminalView? = null
}

@Composable
private fun ReadyTerminalContent(
    paths: RuntimePaths,
    workspaceId: String,
    workspaceGuestPath: String,
) {
    val context = LocalContext.current
    var boundService by remember { mutableStateOf<TerminalService?>(null) }
    val viewHolder = remember { TerminalViewHolder() }
    var ctrlArmed by remember { mutableStateOf(false) }
    var altArmed by remember { mutableStateOf(false) }
    var fontSizePx by remember { mutableIntStateOf(34) }

    val notifLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    LaunchedEffect(Unit) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    DisposableEffect(context) {
        val intent = Intent(context, TerminalService::class.java)
        ContextCompat.startForegroundService(context, intent)
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                val svc = (service as? TerminalService.LocalBinder)?.service ?: return
                boundService = svc
                svc.attachViewCallbacks(onTextChanged = { viewHolder.view?.onScreenUpdated() })
                svc.ensureSession(paths, initialCwd = workspaceGuestPath)
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                boundService = null
            }
        }
        context.bindService(intent, connection, Context.BIND_AUTO_CREATE)
        onDispose {
            boundService?.detachViewCallbacks()
            runCatching { context.unbindService(connection) }
            boundService = null
            viewHolder.view = null
        }
    }

    var sessionState by remember { mutableStateOf(TerminalSessionState()) }
    LaunchedEffect(boundService) {
        boundService?.sessionState?.collect { sessionState = it }
    }

    val restartTerminal: () -> Unit = {
        ContextCompat.startForegroundService(context, Intent(context, TerminalService::class.java))
        boundService?.restartSession(paths, initialCwd = workspaceGuestPath)
    }

    val viewClient = remember {
        TerminalViewClientImpl(
            getView = { viewHolder.view },
            consumeCtrl = { ctrlArmed.also { if (it) ctrlArmed = false } },
            consumeAlt = { altArmed.also { if (it) altArmed = false } },
            onFontSizeChanged = { newSize ->
                fontSizePx = newSize
                viewHolder.view?.setTextSize(newSize)
            },
            initialFontSizePx = fontSizePx,
        )
    }

    Column(
        modifier = Modifier.fillMaxSize().background(Color(0xFF0B1120)).imePadding(),
    ) {
        TerminalTopBar(
            title = "${sessionState.title} · $workspaceId",
            isRunning = sessionState.isRunning,
            onSyncWorkspace = { sessionState.session?.write("\u0015cd ${SafeFileIo.shellQuote(workspaceGuestPath)}\n") },
            onRestart = restartTerminal,
            onStop = { boundService?.stopSessionAndService() },
        )

        if (!sessionState.isRunning && (sessionState.exitCode != null || sessionState.isStoppedByUser)) {
            Row(
                modifier = Modifier.fillMaxWidth().background(Color(0xFF1E293B)).padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = if (sessionState.isStoppedByUser) "终端会话已停止" else "会话已结束（退出码 ${sessionState.exitCode}）",
                    color = Color(0xFFFBBF24),
                    fontSize = 13.sp,
                )
                OutlinedButton(onClick = restartTerminal) { Text("重新打开") }
            }
        }

        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { ctx ->
                    TerminalView(ctx, null).apply {
                        setBackgroundColor(0xFF0B1120.toInt())
                        setTextSize(fontSizePx)
                        setTypeface(Typeface.MONOSPACE)
                        keepScreenOn = true
                        isFocusable = true
                        isFocusableInTouchMode = true
                        setTerminalViewClient(viewClient)
                        viewHolder.view = this
                    }
                },
                update = { view ->
                    val current = sessionState.session
                    if (current != null && view.mTermSession !== current) {
                        view.attachSession(current)
                        view.onScreenUpdated()
                    }
                },
                onRelease = { if (viewHolder.view === it) viewHolder.view = null },
            )
        }

        ExtraKeysBar(
            ctrlArmed = ctrlArmed,
            altArmed = altArmed,
            onToggleCtrl = { ctrlArmed = !ctrlArmed },
            onToggleAlt = { altArmed = !altArmed },
            onSendSequence = { sessionState.session?.write(it) },
            onPaste = { readClipboardText(context)?.let { sessionState.session?.write(it) } },
        )
    }
}

@Composable
private fun TerminalTopBar(
    title: String,
    isRunning: Boolean,
    onSyncWorkspace: () -> Unit,
    onRestart: () -> Unit,
    onStop: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().background(Color(0xFF0F172A)).padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Box(
                modifier = Modifier.size(8.dp).clip(CircleShape)
                    .background(if (isRunning) Color(0xFF34D399) else Color(0xFF64748B)),
            )
            Text(title, color = Color(0xFFE2E8F0), fontSize = 14.sp, fontWeight = FontWeight.Medium)
        }
        Row {
            IconButton(onClick = onSyncWorkspace) {
                Icon(Icons.Default.FolderOpen, contentDescription = "切换到当前项目目录", tint = Color(0xFF94A3B8))
            }
            IconButton(onClick = onRestart) {
                Icon(Icons.Default.Refresh, contentDescription = "重启终端", tint = Color(0xFF94A3B8))
            }
            IconButton(onClick = onStop) {
                Icon(Icons.Default.Close, contentDescription = "退出终端", tint = Color(0xFF94A3B8))
            }
        }
    }
}

@Composable
private fun InstallGuideContent(
    state: InstallState,
    onInstallClick: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    Box(modifier = Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Icon(Icons.Default.Terminal, contentDescription = null)
                    Text("内置 Debian Linux 环境", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                }
                when (state) {
                    InstallState.NotInstalled -> {
                        Text(
                            "首次使用终端需要先下载并初始化 Debian 13 (arm64) 基础镜像（约 35MB），无需 Root。",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            Button(onClick = onInstallClick) { Text("一键安装环境") }
                            OutlinedButton(onClick = onOpenSettings) { Text("自定义源 / 本地导入") }
                        }
                    }
                    is InstallState.Downloading -> {
                        Text("正在下载镜像：${formatBytes(state.bytesRead)} / ${formatBytes(state.totalBytes)}")
                        InstallProgressIndicator(state.progress)
                    }
                    InstallState.Verifying -> {
                        Text("正在校验 SHA256...")
                        InstallProgressIndicator(null)
                    }
                    is InstallState.Extracting -> {
                        Text("正在解压文件（已解压 ${state.entriesExtracted} 项）...")
                        InstallProgressIndicator(state.progress)
                    }
                    InstallState.Configuring -> {
                        Text("正在写入 DNS 与 apt 软件源配置...")
                        InstallProgressIndicator(null)
                    }
                    is InstallState.Failed -> {
                        Text("安装失败：${state.message}", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
                        Spacer(modifier = Modifier.height(4.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            Button(onClick = onInstallClick) { Text("重试") }
                            OutlinedButton(onClick = onOpenSettings) { Text("去设置调整") }
                        }
                    }
                    is InstallState.Ready -> Unit
                }
            }
        }
    }
}

@Composable
private fun InstallProgressIndicator(progress: Float?) {
    if (progress != null) {
        LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
    } else {
        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
    }
}

private fun formatBytes(bytes: Long): String {
    if (bytes <= 0L) return "未知"
    val mb = bytes / (1024.0 * 1024.0)
    return if (mb >= 1.0) String.format(Locale.US, "%.1f MB", mb) else "${bytes / 1024} KB"
}
