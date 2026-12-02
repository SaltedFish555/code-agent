package com.fish.codeagent.chat.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AccountTree
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.BugReport
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Groups
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.QuestionAnswer
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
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
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.fish.codeagent.chat.data.MessageEntity
import com.fish.codeagent.chat.data.MessageStatus

@Composable
fun ToolCallCard(message: MessageEntity) {
    val hasDiff = message.toolDiff.isNotBlank()
    var expanded by remember(message.id) { mutableStateOf(false) }
    val dotColor = when {
        message.status == MessageStatus.REJECTED -> Color(0xFFD97706)
        message.toolSuccess -> Color(0xFF059669)
        else -> MaterialTheme.colorScheme.error
    }
    val diffStats = remember(message.toolDiff) { countDiffStats(message.toolDiff) }
    val summary = remember(message.id, message.content) {
        message.content.lineSequence().firstOrNull { it.isNotBlank() }?.take(64).orEmpty()
    }

    TimelineRailRow(
        verticalPadding = 1.dp,
        railColor = MaterialTheme.colorScheme.outlineVariant,
        node = { Box(modifier = Modifier.padding(top = 11.dp).size(8.dp).clip(CircleShape).background(dotColor)) },
    ) {
        Surface(
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            shape = RoundedCornerShape(10.dp),
            modifier = Modifier.weight(1f).padding(vertical = 3.dp),
        ) {
            Column(modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth().clickable { expanded = !expanded },
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Icon(
                        imageVector = toolIconFor(message.toolName),
                        contentDescription = null,
                        modifier = Modifier.size(14.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = message.toolName.ifBlank { "tool" },
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = summary,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    diffStats?.let { (add, del) -> DiffStatsPill(add, del) }
                    Icon(
                        imageVector = if (message.toolSuccess) Icons.Default.Check else Icons.Default.Close,
                        contentDescription = null,
                        tint = dotColor,
                        modifier = Modifier.size(14.dp),
                    )
                    Icon(
                        imageVector = if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                if (expanded) {
                    Column(modifier = Modifier.padding(top = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (hasDiff) DiffViewer(unifiedDiff = message.toolDiff)
                        if (message.content.isNotBlank() && (!hasDiff || !message.toolSuccess)) {
                            TerminalOutputBox(text = message.content.take(4000), selectable = true)
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun RunningToolCard(step: Int, maxSteps: Int, toolName: String, toolTitle: String, streamingOutput: String) {
    TimelineRailRow(
        verticalPadding = 3.dp,
        railColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.45f),
        node = { CircularProgressIndicator(modifier = Modifier.padding(top = 9.dp).size(12.dp), strokeWidth = 1.8.dp) },
    ) {
        Surface(
            color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.25f)),
            shape = RoundedCornerShape(10.dp),
            modifier = Modifier.weight(1f),
        ) {
            Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = "第 $step/$maxSteps 步 · $toolName · $toolTitle",
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.Medium,
                    fontFamily = FontFamily.Monospace,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (streamingOutput.isNotBlank()) {
                    TerminalOutputBox(text = streamingOutput.takeLast(1200), lineHeight = 15.sp, textColor = Color(0xFFCBD5E1))
                }
            }
        }
    }
}

@Composable
private fun TimelineRailRow(
    verticalPadding: Dp,
    railColor: Color,
    node: @Composable () -> Unit,
    content: @Composable RowScope.() -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().height(IntrinsicSize.Min).padding(horizontal = 14.dp, vertical = verticalPadding),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(modifier = Modifier.width(16.dp).fillMaxHeight(), contentAlignment = Alignment.TopCenter) {
            Box(modifier = Modifier.width(1.5.dp).fillMaxHeight().background(railColor))
            node()
        }
        content()
    }
}

@Composable
private fun DiffStatsPill(added: Int, removed: Int) {
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(6.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .padding(horizontal = 5.dp, vertical = 1.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        if (added > 0) {
            Text(
                text = "+$added",
                color = Color(0xFF059669),
                fontSize = 10.sp,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.SemiBold,
            )
        }
        if (removed > 0) {
            Text(
                text = "-$removed",
                color = Color(0xFFDC2626),
                fontSize = 10.sp,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.SemiBold,
            )
        }
    }
}

private fun countDiffStats(diff: String): Pair<Int, Int>? {
    if (diff.isBlank()) return null
    var add = 0
    var del = 0
    for (line in diff.lines()) {
        if (line.startsWith("+") && !line.startsWith("+++")) add++
        else if (line.startsWith("-") && !line.startsWith("---")) del++
    }
    return if (add == 0 && del == 0) null else add to del
}

private fun toolIconFor(name: String): ImageVector = when (name) {
    "read_file" -> Icons.Default.Description
    "edit_file", "write_file", "apply_patch" -> Icons.Default.Edit
    "list_dir" -> Icons.Default.FolderOpen
    "repo_map" -> Icons.Default.AccountTree
    "diagnostics" -> Icons.Default.BugReport
    "glob", "grep", "web_search" -> Icons.Default.Search
    "web_fetch" -> Icons.Default.Language
    "ask_user" -> Icons.Default.QuestionAnswer
    "run_command", "task_manage" -> Icons.Default.Terminal
    "load_skill" -> Icons.Default.AutoAwesome
    "spawn_subagent" -> Icons.Default.Groups
    else -> Icons.Default.Build
}
