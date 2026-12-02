package com.fish.codeagent.chat.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mikepenz.markdown.m3.Markdown

internal sealed interface ContentSegment {
    data class Prose(val text: String) : ContentSegment
    data class CodeBlock(val language: String, val code: String) : ContentSegment
}

@Composable
internal fun RichMarkdownContent(
    markdown: String,
    onCopyCode: (String) -> Unit,
) {
    val segments = remember(markdown) { splitMarkdownSegments(markdown) }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        segments.forEach { segment ->
            when (segment) {
                is ContentSegment.Prose -> {
                    if (segment.text.isNotBlank()) {
                        Markdown(
                            content = segment.text,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
                is ContentSegment.CodeBlock -> {
                    CodeBlockCard(
                        language = segment.language,
                        code = segment.code,
                        onCopy = { onCopyCode(segment.code) },
                    )
                }
            }
        }
    }
}

@Composable
private fun CodeBlockCard(
    language: String,
    code: String,
    onCopy: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(Color(0xFF0F172A)),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(Color(0xFF1E293B))
                .padding(horizontal = 10.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = language.ifBlank { "code" },
                color = Color(0xFF94A3B8),
                fontSize = 11.sp,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Medium,
            )
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(4.dp))
                    .clickable(onClick = onCopy)
                    .padding(horizontal = 6.dp, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Icon(
                    imageVector = Icons.Default.ContentCopy,
                    contentDescription = "复制代码",
                    tint = Color(0xFFCBD5E1),
                    modifier = Modifier.size(12.dp),
                )
                Text(text = "复制", color = Color(0xFFCBD5E1), fontSize = 11.sp)
            }
        }
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(10.dp),
        ) {
            Text(
                text = code,
                color = Color(0xFFE2E8F0),
                fontSize = 12.5.sp,
                lineHeight = 18.sp,
                fontFamily = FontFamily.Monospace,
            )
        }
    }
}

/**
 * Splits Markdown into prose and fenced code blocks following CommonMark fence rules:
 * - Supports variable-length backtick (3+) and tilde (3+) fences so 4-backtick outer blocks
 *   safely contain inner triple-backtick markdown blocks.
 * - Rejects inline backtick spans (backtick info strings containing `` ` ``) as opening fences.
 * - Closes a fence only on >= opening fence length of the same fence char with optional whitespace.
 */
internal fun splitMarkdownSegments(input: String): List<ContentSegment> {
    val lines = input.lines()
    val result = mutableListOf<ContentSegment>()
    val prose = StringBuilder()
    val code = StringBuilder()
    var fenceChar: Char? = null
    var fenceLen = 0
    var codeLang = ""

    for (line in lines) {
        val leadingSpaces = line.takeWhile { it == ' ' }.length
        val trimmed = if (leadingSpaces <= 3) line.substring(leadingSpaces) else null

        if (fenceChar == null) {
            val opening = trimmed?.let(::parseOpeningFence)
            if (opening != null) {
                if (prose.isNotEmpty()) {
                    result += ContentSegment.Prose(prose.toString().trimEnd())
                    prose.clear()
                }
                fenceChar = opening.char
                fenceLen = opening.length
                codeLang = opening.info
            } else {
                prose.append(line).append('\n')
            }
        } else {
            val isClosing = trimmed != null && isClosingFence(trimmed, fenceChar, fenceLen)
            if (isClosing) {
                result += ContentSegment.CodeBlock(codeLang, code.toString().trimEnd('\n'))
                code.clear()
                fenceChar = null
                fenceLen = 0
                codeLang = ""
            } else {
                code.append(line).append('\n')
            }
        }
    }

    if (fenceChar != null && code.isNotEmpty()) {
        result += ContentSegment.CodeBlock(codeLang, code.toString().trimEnd('\n'))
    } else if (prose.isNotEmpty()) {
        result += ContentSegment.Prose(prose.toString().trimEnd())
    }
    return result
}

private data class OpeningFence(
    val char: Char,
    val length: Int,
    val info: String,
)

private fun parseOpeningFence(trimmed: String): OpeningFence? {
    if (trimmed.length < 3) return null
    val ch = trimmed[0]
    if (ch != '`' && ch != '~') return null
    var count = 0
    while (count < trimmed.length && trimmed[count] == ch) count++
    if (count < 3) return null
    val rest = trimmed.substring(count).trim()
    // Per CommonMark, backtick fence info strings cannot contain backticks (prevents ```inline``` opening a block).
    if (ch == '`' && rest.contains('`')) return null
    val lang = rest.substringBefore(' ').trim()
    return OpeningFence(char = ch, length = count, info = lang)
}

private fun isClosingFence(trimmed: String, expectedChar: Char, minLen: Int): Boolean {
    if (trimmed.length < minLen || trimmed[0] != expectedChar) return false
    var count = 0
    while (count < trimmed.length && trimmed[count] == expectedChar) count++
    if (count < minLen) return false
    return trimmed.substring(count).isBlank()
}
