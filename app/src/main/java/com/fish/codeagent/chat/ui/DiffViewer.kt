package com.fish.codeagent.chat.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
fun DiffViewer(
    unifiedDiff: String,
    modifier: Modifier = Modifier,
    maxLines: Int = 120,
) {
    if (unifiedDiff.isBlank()) return
    val dark = isSystemInDarkTheme()
    val allLines = remember(unifiedDiff) { unifiedDiff.lines() }
    val shown = remember(allLines, maxLines) {
        if (allLines.size > maxLines) allLines.take(maxLines) else allLines
    }

    val cardBg = if (dark) Color(0xFF0D1117) else Color(0xFFFFFFFF)
    val headerFg = if (dark) Color(0xFF8B949E) else Color(0xFF64748B)
    val hunkBg = if (dark) Color(0xFF161B22) else Color(0xFFF1F5F9)
    val hunkFg = if (dark) Color(0xFF38BDF8) else Color(0xFF0369A1)
    val addBg = if (dark) Color(0x2E2EA043) else Color(0xFFECFDF5)
    val addFg = if (dark) Color(0xFF7EE787) else Color(0xFF047857)
    val delBg = if (dark) Color(0x2EF85149) else Color(0xFFFEF2F2)
    val delFg = if (dark) Color(0xFFFFA198) else Color(0xFFB91C1C)
    val ctxFg = if (dark) Color(0xFFC9D1D9) else Color(0xFF334155)

    Surface(
        color = cardBg,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        shape = RoundedCornerShape(8.dp),
        modifier = modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(vertical = 6.dp),
        ) {
            shown.forEach { line ->
                val (bg, fg) = when {
                    line.startsWith("+++") || line.startsWith("---") -> Color.Transparent to headerFg
                    line.startsWith("@@") -> hunkBg to hunkFg
                    line.startsWith("+") -> addBg to addFg
                    line.startsWith("-") -> delBg to delFg
                    else -> Color.Transparent to ctxFg
                }
                Text(
                    text = line.ifEmpty { " " },
                    color = fg,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.5.sp,
                    lineHeight = 16.5.sp,
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(bg)
                        .padding(horizontal = 10.dp, vertical = 1.dp),
                )
            }
            if (allLines.size > maxLines) {
                Text(
                    text = "... 共 ${allLines.size} 行，仅展示前 $maxLines 行",
                    color = headerFg,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                )
            }
        }
    }
}
