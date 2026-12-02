package com.fish.codeagent.chat.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.InsertDriveFile
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.Bookmark
import androidx.compose.material.icons.filled.Checklist
import androidx.compose.material.icons.filled.Code
import androidx.compose.material.icons.filled.Compress
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Difference
import androidx.compose.material.icons.filled.Flag
import androidx.compose.material.icons.filled.Groups
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.RateReview
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.fish.codeagent.commands.CommandMode
import com.fish.codeagent.commands.CommandModeBadge
import com.fish.codeagent.commands.CommandTypeBadge
import com.fish.codeagent.commands.CustomCommand
import com.fish.codeagent.skills.SkillDescriptor
import com.fish.codeagent.skills.SkillScopeBadge

enum class SlashCommand(
    val command: String,
    val description: String,
    val icon: ImageVector,
    val agentOnly: Boolean = false,
) {
    GOAL("/goal", "启动自主长任务验收循环（/goal 任务描述）", Icons.Default.Flag, agentOnly = true),
    PLAN("/plan", "切换 Plan 只读规划 / 执行模式", Icons.Default.Checklist, agentOnly = true),
    COMPACT("/compact", "总结并压缩早期上下文，释放窗口", Icons.Default.Compress),
    CHANGES("/changes", "查看工作区 Git 变更与一键提交", Icons.Default.Difference),
    CHECKPOINTS("/checkpoints", "查看多轮文件检查点时间线与精确回滚", Icons.Default.History, agentOnly = true),
    REVIEW("/review", "AI 审查当前工作区 Git 代码变更", Icons.Default.RateReview),
    RULES("/rules", "查看或编辑项目 AGENTS.md 规则", Icons.Default.Description),
    COMMANDS("/commands", "浏览、新建与管理自定义斜杠命令模板", Icons.Default.Code),
    SKILLS("/skills", "浏览、开关与编写 Agent 技能", Icons.Default.AutoAwesome),
    AGENTS("/agents", "浏览与自定义子代理角色", Icons.Default.Groups),
    MEMORY("/memory", "查看与管理跨会话持久化记忆", Icons.Default.Bookmark),
    HOOKS("/hooks", "管理生命周期 Hooks（拦截与自动检查）", Icons.Default.Shield),
    PERMISSIONS("/permissions", "管理细粒度权限规则（Allow / Ask / Deny）", Icons.Default.Security),
    TASKS("/tasks", "查看与管理后台持续运行任务及日志", Icons.Default.Bolt),
    NEW("/new", "选择模式并开启新会话", Icons.Default.Add);

    companion object {
        fun fromExactInput(input: String): SlashCommand? =
            entries.firstOrNull { it.command.equals(input.trim(), ignoreCase = true) }
    }
}

@Composable
internal fun SlashCommandPopup(
    matchingCommands: List<SlashCommand>,
    matchingCustomCommands: List<CustomCommand>,
    matchingSkills: List<SkillDescriptor>,
    onSelectBuiltin: (SlashCommand) -> Unit,
    onSelectCustomCommand: (CustomCommand) -> Unit,
    onSelectSkill: (SkillDescriptor) -> Unit,
) {
    ComposerPopupSurface(scrollable = true) {
        matchingCommands.forEach { cmd ->
            ComposerPopupRow(cmd.icon, MaterialTheme.colorScheme.primary, 16.dp, 10.dp, 9.dp, onClick = { onSelectBuiltin(cmd) }) {
                Text(
                    text = cmd.command,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.SemiBold,
                    style = MaterialTheme.typography.bodySmall,
                )
                Text(
                    text = cmd.description,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (matchingCommands.isNotEmpty() && matchingCustomCommands.isNotEmpty()) {
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant, modifier = Modifier.padding(vertical = 2.dp))
        }
        matchingCustomCommands.forEach { customCmd ->
            ComposerPopupRow(Icons.Default.Code, MaterialTheme.colorScheme.secondary, onClick = { onSelectCustomCommand(customCmd) }) {
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            text = "/${customCmd.name}",
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.SemiBold,
                            style = MaterialTheme.typography.bodySmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        CommandTypeBadge()
                        customCmd.mode?.takeIf { it != CommandMode.AGENT }?.let { CommandModeBadge(mode = it) }
                        if (customCmd.argumentHint.isNotBlank()) {
                            Text(
                                text = customCmd.argumentHint,
                                fontFamily = FontFamily.Monospace,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f, fill = false),
                            )
                        }
                    }
                    Text(
                        text = customCmd.description,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
        if ((matchingCommands.isNotEmpty() || matchingCustomCommands.isNotEmpty()) && matchingSkills.isNotEmpty()) {
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant, modifier = Modifier.padding(vertical = 2.dp))
        }
        matchingSkills.forEach { skill ->
            ComposerPopupRow(Icons.Default.AutoAwesome, MaterialTheme.colorScheme.tertiary, onClick = { onSelectSkill(skill) }) {
                Text(
                    text = "/${skill.name}",
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.SemiBold,
                    style = MaterialTheme.typography.bodySmall,
                )
                SkillScopeBadge(scope = skill.scope)
                Text(
                    text = skill.description,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

@Composable
internal fun FileMentionPopup(
    workspaceFilesEmpty: Boolean,
    activeQuery: String,
    matches: List<String>,
    onSelectPath: (String) -> Unit,
) {
    ComposerPopupSurface(scrollable = false) {
        if (matches.isEmpty()) {
            Text(
                text = if (workspaceFilesEmpty) "当前工作区暂无可引用文件" else "未找到匹配文件：@$activeQuery",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
            )
        } else {
            matches.forEach { path ->
                ComposerPopupRow(
                    icon = Icons.AutoMirrored.Filled.InsertDriveFile,
                    tint = MaterialTheme.colorScheme.primary,
                    onClick = { onSelectPath(path) },
                ) {
                    Text(
                        text = path,
                        fontFamily = FontFamily.Monospace,
                        style = MaterialTheme.typography.bodySmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Composable
private fun ComposerPopupSurface(scrollable: Boolean, content: @Composable ColumnScope.() -> Unit) {
    Surface(
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        shape = RoundedCornerShape(14.dp),
        shadowElevation = 2.dp,
        modifier = Modifier.fillMaxWidth(),
    ) {
        val mod = if (scrollable) Modifier.heightIn(max = 280.dp).verticalScroll(rememberScrollState()).padding(vertical = 4.dp)
        else Modifier.padding(vertical = 4.dp)
        Column(modifier = mod, content = content)
    }
}

@Composable
private fun ComposerPopupRow(
    icon: ImageVector,
    tint: Color,
    iconSize: Dp = 15.dp,
    spacing: Dp = 8.dp,
    verticalPadding: Dp = 8.dp,
    onClick: () -> Unit,
    content: @Composable RowScope.() -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 12.dp, vertical = verticalPadding),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(spacing),
    ) {
        Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(iconSize))
        content()
    }
}
