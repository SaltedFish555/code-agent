package com.fish.codeagent.agent.tools

data class DiffOutput(
    val unifiedDiff: String,
    val addedLines: Int,
    val removedLines: Int,
) {
    val statsLabel: String get() = "+$addedLines -$removedLines"
}

/**
 * Pure Kotlin Unified Diff generator using LCS with bounded memory fallback for very large files.
 */
object DiffGenerator {
    private const val CONTEXT_LINES = 3
    private const val MAX_LCS_CELLS = 2_000_000

    private enum class OpType { EQUAL, DELETE, INSERT }
    private data class EditOp(val type: OpType, val line: String)

    fun unifiedDiff(
        path: String,
        oldText: String?,
        newText: String,
    ): DiffOutput {
        val oldLines = if (oldText.isNullOrEmpty()) emptyList() else splitLines(oldText)
        val newLines = if (newText.isEmpty()) emptyList() else splitLines(newText)
        val ops = computeEditOps(oldLines, newLines)

        val added = ops.count { it.type == OpType.INSERT }
        val removed = ops.count { it.type == OpType.DELETE }
        if (added == 0 && removed == 0) {
            return DiffOutput("", 0, 0)
        }

        val sb = StringBuilder()
        sb.append("--- ").append(if (oldText == null) "/dev/null" else "a/$path").append('\n')
        sb.append("+++ b/").append(path).append('\n')

        val changeIndices = ops.indices.filter { ops[it].type != OpType.EQUAL }
        if (changeIndices.isEmpty()) return DiffOutput("", 0, 0)

        // Group nearby changes into hunks with CONTEXT_LINES padding.
        val ranges = mutableListOf<IntRange>()
        var curStart = (changeIndices.first() - CONTEXT_LINES).coerceAtLeast(0)
        var curEnd = (changeIndices.first() + CONTEXT_LINES).coerceAtMost(ops.lastIndex)
        for (idx in changeIndices.drop(1)) {
            val nextStart = (idx - CONTEXT_LINES).coerceAtLeast(0)
            val nextEnd = (idx + CONTEXT_LINES).coerceAtMost(ops.lastIndex)
            if (nextStart <= curEnd + 1) {
                curEnd = maxOf(curEnd, nextEnd)
            } else {
                ranges += curStart..curEnd
                curStart = nextStart
                curEnd = nextEnd
            }
        }
        ranges += curStart..curEnd

        for (range in ranges) {
            var oldStart = 1
            var newStart = 1
            for (i in 0 until range.first) {
                when (ops[i].type) {
                    OpType.EQUAL -> {
                        oldStart++
                        newStart++
                    }
                    OpType.DELETE -> oldStart++
                    OpType.INSERT -> newStart++
                }
            }
            val oldCount = range.count { ops[it].type != OpType.INSERT }
            val newCount = range.count { ops[it].type != OpType.DELETE }
            val headerOldStart = if (oldCount == 0) (oldStart - 1).coerceAtLeast(0) else oldStart
            val headerNewStart = if (newCount == 0) (newStart - 1).coerceAtLeast(0) else newStart
            sb.append("@@ -").append(headerOldStart).append(',').append(oldCount)
                .append(" +").append(headerNewStart).append(',').append(newCount).append(" @@\n")
            for (i in range) {
                val op = ops[i]
                val prefix = when (op.type) {
                    OpType.EQUAL -> ' '
                    OpType.DELETE -> '-'
                    OpType.INSERT -> '+'
                }
                sb.append(prefix).append(op.line).append('\n')
            }
        }

        return DiffOutput(sb.toString().trimEnd('\n'), added, removed)
    }

    private fun computeEditOps(oldLines: List<String>, newLines: List<String>): List<EditOp> {
        var prefix = 0
        val minLen = minOf(oldLines.size, newLines.size)
        while (prefix < minLen && oldLines[prefix] == newLines[prefix]) prefix++

        var suffix = 0
        while (suffix < minLen - prefix &&
            oldLines[oldLines.size - 1 - suffix] == newLines[newLines.size - 1 - suffix]
        ) {
            suffix++
        }

        val midOld = oldLines.subList(prefix, oldLines.size - suffix)
        val midNew = newLines.subList(prefix, newLines.size - suffix)

        val result = ArrayList<EditOp>(oldLines.size + newLines.size)
        for (i in 0 until prefix) result += EditOp(OpType.EQUAL, oldLines[i])

        if (midOld.isEmpty()) {
            midNew.forEach { result += EditOp(OpType.INSERT, it) }
        } else if (midNew.isEmpty()) {
            midOld.forEach { result += EditOp(OpType.DELETE, it) }
        } else if (midOld.size.toLong() * midNew.size.toLong() <= MAX_LCS_CELLS) {
            result += lcsDiff(midOld, midNew)
        } else {
            midOld.forEach { result += EditOp(OpType.DELETE, it) }
            midNew.forEach { result += EditOp(OpType.INSERT, it) }
        }

        for (i in (oldLines.size - suffix) until oldLines.size) {
            result += EditOp(OpType.EQUAL, oldLines[i])
        }
        return result
    }

    private fun lcsDiff(a: List<String>, b: List<String>): List<EditOp> {
        val m = a.size
        val n = b.size
        val dp = Array(m + 1) { IntArray(n + 1) }
        for (i in m - 1 downTo 0) {
            for (j in n - 1 downTo 0) {
                dp[i][j] = if (a[i] == b[j]) {
                    dp[i + 1][j + 1] + 1
                } else {
                    maxOf(dp[i + 1][j], dp[i][j + 1])
                }
            }
        }
        val out = ArrayList<EditOp>(m + n)
        var i = 0
        var j = 0
        while (i < m && j < n) {
            when {
                a[i] == b[j] -> {
                    out += EditOp(OpType.EQUAL, a[i])
                    i++
                    j++
                }
                dp[i + 1][j] >= dp[i][j + 1] -> {
                    out += EditOp(OpType.DELETE, a[i])
                    i++
                }
                else -> {
                    out += EditOp(OpType.INSERT, b[j])
                    j++
                }
            }
        }
        while (i < m) { out += EditOp(OpType.DELETE, a[i++]) }
        while (j < n) { out += EditOp(OpType.INSERT, b[j++]) }
        return out
    }

    private fun splitLines(text: String): List<String> =
        text.replace("\r\n", "\n").replace("\r", "\n").removeSuffix("\n").split('\n')
}
