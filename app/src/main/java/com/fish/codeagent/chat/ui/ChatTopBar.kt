package com.fish.codeagent.chat.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Difference
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.fish.codeagent.agent.TokenEstimator
import com.fish.codeagent.chat.ChatUiState

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ChatTopBar(
    state: ChatUiState,
    onOpenDrawer: () -> Unit,
    onSelectModelProfile: (String) -> Unit,
    onOpenSettings: () -> Unit,
    onOpenGitChanges: () -> Unit,
    onOpenCheckpoints: () -> Unit,
    onNewConversation: () -> Unit,
) {
    var showModelMenu by remember { mutableStateOf(false) }
    val cs = MaterialTheme.colorScheme

    TopAppBar(
        windowInsets = WindowInsets(0),
        title = {
            Column {
                Text(
                    text = state.activeTitle,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                if (state.activeProfileLabel.isNotBlank()) {
                    Box {
                        Row(
                            modifier = Modifier
                                .clip(RoundedCornerShape(6.dp))
                                .clickable(enabled = !state.isStreaming) { showModelMenu = true }
                                .padding(vertical = 1.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = state.activeProfileLabel,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                style = MaterialTheme.typography.labelSmall,
                                color = cs.primary,
                                modifier = Modifier.weight(1f, fill = false),
                            )
                            Icon(
                                imageVector = Icons.Default.ArrowDropDown,
                                contentDescription = "切换模型",
                                tint = cs.primary,
                                modifier = Modifier.size(16.dp),
                            )
                        }
                        DropdownMenu(expanded = showModelMenu, onDismissRequest = { showModelMenu = false }) {
                            state.profiles.forEach { profile ->
                                val isCurrent = profile.id == state.activeProfileId
                                DropdownMenuItem(
                                    text = {
                                        Column {
                                            Text(
                                                text = profile.name.ifBlank { profile.model },
                                                fontWeight = if (isCurrent) FontWeight.SemiBold else FontWeight.Normal,
                                                style = MaterialTheme.typography.bodyMedium,
                                            )
                                            val suffix = profile.reasoningEffort
                                                .takeIf { it.isNotBlank() }
                                                ?.let { " · 推理:${it.uppercase()}" }
                                                .orEmpty()
                                            Text(
                                                text = "${profile.model} · ${TokenEstimator.formatCompact(profile.contextWindowTokens)}$suffix",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = cs.onSurfaceVariant,
                                                fontFamily = FontFamily.Monospace,
                                            )
                                        }
                                    },
                                    leadingIcon = if (isCurrent) {
                                        {
                                            Icon(
                                                imageVector = Icons.Default.Check,
                                                contentDescription = null,
                                                tint = cs.primary,
                                                modifier = Modifier.size(16.dp),
                                            )
                                        }
                                    } else null,
                                    onClick = {
                                        showModelMenu = false
                                        onSelectModelProfile(profile.id)
                                    },
                                )
                            }
                            HorizontalDivider()
                            DropdownMenuItem(
                                text = { Text("管理模型配置...") },
                                leadingIcon = { Icon(Icons.Default.Tune, contentDescription = null, modifier = Modifier.size(16.dp)) },
                                onClick = {
                                    showModelMenu = false
                                    onOpenSettings()
                                },
                            )
                        }
                    }
                }
            }
        },
        navigationIcon = { IconButton(onClick = onOpenDrawer) { Icon(Icons.Default.Menu, contentDescription = "会话列表") } },
        actions = {
            if (state.agentMode) {
                val hasChanges = state.gitChangeCount > 0
                TopBarActionPill(
                    icon = Icons.Default.Difference,
                    iconDescription = "Git 变更",
                    label = if (hasChanges) "±${state.gitChangeCount}" else "Git",
                    containerColor = if (hasChanges) cs.primaryContainer else cs.surfaceVariant,
                    contentColor = if (hasChanges) cs.primary else cs.onSurfaceVariant,
                    onClick = onOpenGitChanges,
                    modifier = Modifier.padding(end = 4.dp),
                )
            }
            if (state.checkpoints.isNotEmpty() && !state.isStreaming) {
                TopBarActionPill(
                    icon = Icons.AutoMirrored.Filled.Undo,
                    iconDescription = "打开检查点时间线",
                    label = state.checkpoints.size.takeIf { it > 1 }?.toString(),
                    containerColor = cs.secondaryContainer,
                    contentColor = cs.onSecondaryContainer,
                    onClick = onOpenCheckpoints,
                    modifier = Modifier.padding(end = 2.dp),
                )
            }
            IconButton(onClick = onNewConversation) { Icon(Icons.Default.Add, contentDescription = "新对话") }
        },
    )
}

@Composable
private fun TopBarActionPill(
    icon: ImageVector,
    iconDescription: String,
    label: String?,
    containerColor: Color,
    contentColor: Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(color = containerColor, shape = RoundedCornerShape(999.dp), modifier = modifier.clickable(onClick = onClick)) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Icon(icon, contentDescription = iconDescription, tint = contentColor, modifier = Modifier.size(14.dp))
            if (!label.isNullOrBlank()) {
                Text(label, fontSize = 11.sp, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.SemiBold, color = contentColor)
            }
        }
    }
}
