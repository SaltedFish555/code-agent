package com.fish.codeagent.chat.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.QuestionAnswer
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.fish.codeagent.agent.PendingUserQuestion

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun AskUserCard(
    pending: PendingUserQuestion,
    onAnswer: (String) -> Unit,
) {
    val accent = MaterialTheme.colorScheme.primary
    var customInput by remember(pending.toolCallId) { mutableStateOf("") }
    var submitted by remember(pending.toolCallId) { mutableStateOf(false) }

    fun submitAnswer(value: String) {
        val trimmed = value.trim()
        if (trimmed.isEmpty() || submitted) return
        submitted = true
        onAnswer(trimmed)
    }

    AccentStripCard(accent = accent, borderColor = accent.copy(alpha = 0.45f)) {
        Surface(color = MaterialTheme.colorScheme.primaryContainer, shape = RoundedCornerShape(6.dp)) {
            Row(
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Icon(Icons.Default.QuestionAnswer, contentDescription = null, tint = accent, modifier = Modifier.size(13.dp))
                Text("Agent 等待你选择", color = accent, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
            }
        }

        Text(
            text = pending.question,
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurface,
        )

        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            pending.options.forEachIndexed { index, option ->
                Surface(
                    color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.5f),
                    border = BorderStroke(1.dp, accent.copy(alpha = 0.35f)),
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.clip(RoundedCornerShape(10.dp)).clickable(enabled = !submitted) { submitAnswer(option) },
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 11.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Box(
                            modifier = Modifier.size(18.dp).clip(CircleShape).background(accent.copy(alpha = 0.16f)),
                            contentAlignment = Alignment.Center,
                        ) { Text("${index + 1}", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = accent) }
                        Text(
                            text = option,
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.Medium,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                }
            }
        }

        if (pending.allowCustom) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(
                    value = customInput,
                    onValueChange = { customInput = it },
                    enabled = !submitted,
                    placeholder = { Text("或输入自定义回复...", style = MaterialTheme.typography.bodySmall) },
                    textStyle = MaterialTheme.typography.bodySmall,
                    maxLines = 3,
                    shape = RoundedCornerShape(10.dp),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                    keyboardActions = KeyboardActions(onSend = { submitAnswer(customInput) }),
                    modifier = Modifier.weight(1f),
                )
                Button(
                    onClick = { submitAnswer(customInput) },
                    enabled = !submitted && customInput.isNotBlank(),
                    shape = RoundedCornerShape(10.dp),
                ) {
                    Icon(Icons.AutoMirrored.Filled.Send, contentDescription = "提交回复", modifier = Modifier.size(15.dp))
                    Text("提交", fontSize = 13.sp, modifier = Modifier.padding(start = 4.dp))
                }
            }
        }
    }
}
