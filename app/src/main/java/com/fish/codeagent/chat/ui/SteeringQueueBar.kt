package com.fish.codeagent.chat.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.fish.codeagent.agent.QueuedSteeringMessage

/** Compact bar rendered above [ComposerDock] displaying pending mid-run steering messages. */
@Composable
fun SteeringQueueBar(
    messages: List<QueuedSteeringMessage>,
    onRemove: (String) -> Unit,
    onClearAll: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (messages.isEmpty()) return
    val cs = MaterialTheme.colorScheme
    Surface(
        color = cs.primaryContainer.copy(alpha = 0.42f),
        border = BorderStroke(1.dp, cs.primary.copy(alpha = 0.28f)),
        shape = RoundedCornerShape(14.dp),
        modifier = modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 2.dp),
    ) {
        Column(modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    Icon(Icons.Default.Schedule, contentDescription = null, tint = cs.primary, modifier = Modifier.size(14.dp))
                    Text(
                        text = "待插队指令 (${messages.size}) · 下一步自动注入",
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = cs.onPrimaryContainer,
                    )
                }
                if (messages.size > 1) {
                    Text(
                        text = "清空",
                        style = MaterialTheme.typography.labelSmall,
                        color = cs.primary,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier.clickable(onClick = onClearAll).padding(horizontal = 4.dp, vertical = 1.dp),
                    )
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                messages.forEachIndexed { idx, item ->
                    Surface(color = cs.surface, border = BorderStroke(1.dp, cs.outlineVariant), shape = RoundedCornerShape(999.dp)) {
                        Row(
                            modifier = Modifier.widthIn(max = 220.dp).padding(start = 9.dp, end = 6.dp, top = 4.dp, bottom = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                        ) {
                            Text(
                                text = "${idx + 1}. ${item.text.replace('\n', ' ')}",
                                fontSize = 11.5.sp,
                                color = cs.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f, fill = false),
                            )
                            Icon(
                                imageVector = Icons.Default.Close,
                                contentDescription = "移除排队指令",
                                tint = cs.onSurfaceVariant,
                                modifier = Modifier.size(14.dp).clickable { onRemove(item.id) },
                            )
                        }
                    }
                }
            }
        }
    }
}
