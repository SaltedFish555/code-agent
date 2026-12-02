package com.fish.codeagent.chat.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.fish.codeagent.commands.CustomCommand
import com.fish.codeagent.skills.SkillDescriptor

@Composable
fun ComposerDock(
    inputText: String,
    onInputChange: (String) -> Unit,
    agentMode: Boolean,
    planMode: Boolean,
    isStreaming: Boolean,
    isCompacting: Boolean,
    workspaceFiles: List<String>,
    pendingAttachments: List<String>,
    onPickImages: () -> Unit,
    onRemoveAttachment: (String) -> Unit,
    onVoiceInput: () -> Unit,
    onSend: () -> Unit,
    onStop: () -> Unit,
    onSlashCommand: (SlashCommand) -> Unit,
    customCommands: List<CustomCommand> = emptyList(),
    onSelectCustomCommand: (CustomCommand) -> Unit = {},
    invocableSkills: List<SkillDescriptor> = emptyList(),
    onSelectSkillSlash: (SkillDescriptor) -> Unit = {},
    onQueueSteering: (() -> Unit)? = null,
) {
    // Preserve trailing spaces so typing "/goal " or picking a command immediately dismisses the slash popup.
    val leadingTrimmed = inputText.trimStart()
    val isSlashInput = leadingTrimmed.startsWith("/") && !leadingTrimmed.contains('\n') && !leadingTrimmed.any { it.isWhitespace() }
    val slashQuery = if (isSlashInput) leadingTrimmed.removePrefix("/") else ""

    val matchingCommands = remember(agentMode, slashQuery, isSlashInput) {
        if (!isSlashInput) emptyList()
        else SlashCommand.entries
            .filter { cmd ->
                (!cmd.agentOnly || agentMode) && (slashQuery.isEmpty() ||
                    cmd.command.removePrefix("/").contains(slashQuery, ignoreCase = true) ||
                    cmd.description.contains(slashQuery, ignoreCase = true))
            }
            .sortedByDescending { slashQuery.isNotEmpty() && it.command.removePrefix("/").startsWith(slashQuery, ignoreCase = true) }
    }
    val matchingCustomCommands = remember(customCommands, agentMode, slashQuery, isSlashInput) {
        if (!isSlashInput) emptyList()
        else customCommands
            .filter { cmd ->
                cmd.enabled && (agentMode || cmd.mode == null) && (slashQuery.isEmpty() ||
                    cmd.name.contains(slashQuery, ignoreCase = true) ||
                    cmd.description.contains(slashQuery, ignoreCase = true) ||
                    cmd.argumentHint.contains(slashQuery, ignoreCase = true))
            }
            .sortedWith(
                compareByDescending<CustomCommand> { slashQuery.isNotEmpty() && it.name.startsWith(slashQuery, ignoreCase = true) }
                    .thenByDescending { it.scope.priority }
                    .thenBy { it.name.lowercase() },
            )
            .take(10)
    }
    val matchingSkills = remember(invocableSkills, agentMode, slashQuery, isSlashInput) {
        if (!isSlashInput || !agentMode) emptyList()
        else invocableSkills
            .filter { skill ->
                slashQuery.isEmpty() ||
                    skill.name.contains(slashQuery, ignoreCase = true) ||
                    skill.description.contains(slashQuery, ignoreCase = true)
            }
            .sortedWith(
                compareByDescending<SkillDescriptor> { slashQuery.isNotEmpty() && it.name.startsWith(slashQuery, ignoreCase = true) }
                    .thenByDescending { it.scope.priority }
                    .thenBy { it.name.lowercase() },
            )
            .take(8)
    }
    val hasSlashMatches = matchingCommands.isNotEmpty() || matchingCustomCommands.isNotEmpty() || matchingSkills.isNotEmpty()
    val activeMentionQuery = if (!hasSlashMatches && agentMode && !isStreaming) MentionHelper.extractActiveQuery(inputText) else null
    val mentionMatches = remember(workspaceFiles, activeMentionQuery) {
        if (activeMentionQuery == null) emptyList() else MentionHelper.filterFiles(workspaceFiles, activeMentionQuery, limit = 6)
    }
    val cs = MaterialTheme.colorScheme

    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (hasSlashMatches && !isStreaming) {
            SlashCommandPopup(
                matchingCommands = matchingCommands,
                matchingCustomCommands = matchingCustomCommands,
                matchingSkills = matchingSkills,
                onSelectBuiltin = { cmd ->
                    onInputChange("")
                    onSlashCommand(cmd)
                },
                onSelectCustomCommand = onSelectCustomCommand,
                onSelectSkill = onSelectSkillSlash,
            )
        } else if (activeMentionQuery != null) {
            FileMentionPopup(
                workspaceFilesEmpty = workspaceFiles.isEmpty(),
                activeQuery = activeMentionQuery,
                matches = mentionMatches,
                onSelectPath = { path -> onInputChange(MentionHelper.applySelection(inputText, path)) },
            )
        }

        Surface(
            color = cs.surface,
            border = BorderStroke(
                width = 1.dp,
                color = when {
                    agentMode && planMode -> cs.tertiary.copy(alpha = 0.65f)
                    inputText.isNotEmpty() || pendingAttachments.isNotEmpty() -> cs.primary.copy(alpha = 0.45f)
                    else -> cs.outline
                },
            ),
            shape = RoundedCornerShape(20.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier.padding(start = 14.dp, end = 10.dp, top = 11.dp, bottom = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (pendingAttachments.isNotEmpty()) PendingAttachmentStrip(paths = pendingAttachments, onRemove = onRemoveAttachment)

                Box(modifier = Modifier.fillMaxWidth().heightIn(min = 26.dp, max = 120.dp)) {
                    if (inputText.isEmpty()) {
                        Text(
                            text = when {
                                isStreaming && agentMode && onQueueSteering != null -> "运行中可输入补充指令，点击「排队」插入下一步..."
                                agentMode && planMode -> "Plan 只读模式：描述需求，Agent 将先调研并输出方案..."
                                agentMode -> "给 Agent 派发任务，输入 @ 引用文件，/ 查看指令..."
                                else -> "输入问题，支持语音与图片，/ 查看指令..."
                            },
                            style = MaterialTheme.typography.bodyMedium,
                            color = cs.onSurfaceVariant,
                        )
                    }
                    BasicTextField(
                        value = inputText,
                        onValueChange = onInputChange,
                        textStyle = MaterialTheme.typography.bodyMedium.copy(color = cs.onSurface),
                        cursorBrush = SolidColor(cs.primary),
                        maxLines = 5,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        val toolsEnabled = !isStreaming && !isCompacting
                        ComposerCircleButton(
                            icon = Icons.Default.Image,
                            description = "添加图片",
                            bgColor = if (pendingAttachments.isNotEmpty()) cs.primaryContainer else cs.surfaceVariant,
                            tint = if (pendingAttachments.isNotEmpty()) cs.primary else cs.onSurfaceVariant,
                            enabled = toolsEnabled,
                            onClick = onPickImages,
                        )
                        ComposerCircleButton(
                            icon = Icons.Default.Mic,
                            description = "语音输入",
                            bgColor = cs.surfaceVariant,
                            tint = cs.onSurfaceVariant,
                            enabled = toolsEnabled,
                            onClick = onVoiceInput,
                        )
                    }

                    if (isStreaming) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (agentMode && onQueueSteering != null) {
                                val canQueue = inputText.isNotBlank() && !isCompacting
                                val queueFg = if (canQueue) cs.onPrimary else cs.onSurfaceVariant
                                Surface(
                                    color = if (canQueue) cs.primary else cs.surfaceVariant,
                                    shape = RoundedCornerShape(999.dp),
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(999.dp))
                                        .clickable(enabled = canQueue, onClick = onQueueSteering),
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                                    ) {
                                        Icon(
                                            imageVector = Icons.Default.Schedule,
                                            contentDescription = "排队插队指令",
                                            tint = queueFg,
                                            modifier = Modifier.size(14.dp),
                                        )
                                        Text(
                                            text = "排队",
                                            style = MaterialTheme.typography.labelMedium,
                                            fontWeight = FontWeight.SemiBold,
                                            color = queueFg,
                                        )
                                    }
                                }
                            }
                            ComposerCircleButton(
                                icon = Icons.Default.Stop,
                                description = "停止生成",
                                bgColor = cs.error,
                                tint = cs.onError,
                                buttonSize = 34.dp,
                                iconSize = 18.dp,
                                onClick = onStop,
                            )
                        }
                    } else {
                        val enabled = (inputText.isNotBlank() || pendingAttachments.isNotEmpty()) && !isCompacting
                        ComposerCircleButton(
                            icon = Icons.AutoMirrored.Filled.Send,
                            description = "发送",
                            bgColor = if (enabled) cs.primary else cs.surfaceVariant,
                            tint = if (enabled) cs.onPrimary else cs.onSurfaceVariant,
                            buttonSize = 34.dp,
                            iconSize = 17.dp,
                            enabled = enabled,
                            onClick = onSend,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ComposerCircleButton(
    icon: ImageVector,
    description: String,
    bgColor: Color,
    tint: Color,
    buttonSize: Dp = 30.dp,
    iconSize: Dp = 16.dp,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier.size(buttonSize).clip(CircleShape).background(bgColor).clickable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, contentDescription = description, tint = tint, modifier = Modifier.size(iconSize))
    }
}
