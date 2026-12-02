package com.fish.codeagent.terminal

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

private val TRAILING_KEYS = listOf(
    "↑" to "\u001b[A", "↓" to "\u001b[B", "←" to "\u001b[D", "→" to "\u001b[C",
    "/" to "/", "-" to "-", "|" to "|", "~" to "~",
)

@Composable
fun ExtraKeysBar(
    ctrlArmed: Boolean,
    altArmed: Boolean,
    onToggleCtrl: () -> Unit,
    onToggleAlt: () -> Unit,
    onSendSequence: (String) -> Unit,
    onPaste: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .background(Color(0xFF0F172A))
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = 6.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        KeyChip("ESC") { onSendSequence("\u001b") }
        KeyChip("TAB") { onSendSequence("\t") }
        KeyChip("CTRL", active = ctrlArmed, onClick = onToggleCtrl)
        KeyChip("ALT", active = altArmed, onClick = onToggleAlt)
        KeyChip("^C", accent = true) { onSendSequence("\u0003") }
        TRAILING_KEYS.forEach { (label, seq) -> KeyChip(label) { onSendSequence(seq) } }
        KeyChip("粘贴", onClick = onPaste)
    }
}

@Composable
private fun KeyChip(
    label: String,
    active: Boolean = false,
    accent: Boolean = false,
    onClick: () -> Unit,
) {
    val bg = when {
        active -> Color(0xFF0284C7)
        accent -> Color(0xFF7F1D1D)
        else -> Color(0xFF1E293B)
    }
    val fg = when {
        active -> Color.White
        accent -> Color(0xFFFCA5A5)
        else -> Color(0xFFE2E8F0)
    }
    Box(
        modifier = Modifier
            .height(34.dp)
            .widthIn(min = 40.dp)
            .clip(RoundedCornerShape(6.dp))
            .background(bg)
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(label, color = fg, fontSize = 12.sp, fontWeight = FontWeight.Medium, fontFamily = FontFamily.Monospace)
    }
}
