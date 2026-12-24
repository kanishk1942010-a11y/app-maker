package com.example.engine.repair

/**
 * Pure-Kotlin unified diff generator for displaying exact changes made by the auto-repair loop.
 */
object UnifiedDiffBuilder {

    fun buildUnifiedDiff(
        relativePath: String,
        originalContent: String,
        updatedContent: String,
        contextLines: Int = 3
    ): String {
        if (originalContent == updatedContent) return ""
        val oldLines = originalContent.split('\n')
        val newLines = updatedContent.split('\n')

        val ops = computeEditOps(oldLines, newLines)
        if (ops.none { it.kind != OpKind.EQUAL }) return ""

        val sb = StringBuilder()
        sb.appendLine("--- a/$relativePath")
        sb.appendLine("+++ b/$relativePath")

        var i = 0
        while (i < ops.size) {
            if (ops[i].kind == OpKind.EQUAL) {
                i++
                continue
            }
            val start = (i - contextLines).coerceAtLeast(0)
            var end = i
            while (end < ops.size) {
                if (ops[end].kind != OpKind.EQUAL) {
                    end++
                    continue
                }
                var lookahead = end
                while (lookahead < ops.size && lookahead - end <= contextLines * 2 && ops[lookahead].kind == OpKind.EQUAL) {
                    lookahead++
                }
                if (lookahead < ops.size && ops[lookahead].kind != OpKind.EQUAL) {
                    end = lookahead
                } else {
                    break
                }
            }
            val hunkEnd = (end + contextLines).coerceAtMost(ops.size)

            val oldStart = ops.getOrNull(start)?.oldLine?.plus(1) ?: 1
            val newStart = ops.getOrNull(start)?.newLine?.plus(1) ?: 1
            var oldCount = 0
            var newCount = 0
            for (k in start until hunkEnd) {
                when (ops[k].kind) {
                    OpKind.EQUAL -> { oldCount++; newCount++ }
                    OpKind.DELETE -> oldCount++
                    OpKind.INSERT -> newCount++
                }
            }
            sb.appendLine("@@ -$oldStart,$oldCount +$newStart,$newCount @@")
            for (k in start until hunkEnd) {
                val op = ops[k]
                when (op.kind) {
                    OpKind.EQUAL -> sb.appendLine(" ${op.text}")
                    OpKind.DELETE -> sb.appendLine("-${op.text}")
                    OpKind.INSERT -> sb.appendLine("+${op.text}")
                }
            }
            i = hunkEnd
        }
        return sb.toString().trimEnd()
    }

    private enum class OpKind { EQUAL, DELETE, INSERT }

    private data class EditOp(
        val kind: OpKind,
        val text: String,
        val oldLine: Int,
        val newLine: Int
    )

    private fun computeEditOps(oldLines: List<String>, newLines: List<String>): List<EditOp> {
        val m = oldLines.size
        val n = newLines.size
        // Guard against huge files by falling back to prefix/suffix diffing.
        if (m * n > 250_000) {
            return prefixSuffixDiff(oldLines, newLines)
        }
        val dp = Array(m + 1) { IntArray(n + 1) }
        for (i in m - 1 downTo 0) {
            for (j in n - 1 downTo 0) {
                dp[i][j] = if (oldLines[i] == newLines[j]) {
                    dp[i + 1][j + 1] + 1
                } else {
                    maxOf(dp[i + 1][j], dp[i][j + 1])
                }
            }
        }
        val result = mutableListOf<EditOp>()
        var i = 0
        var j = 0
        while (i < m && j < n) {
            if (oldLines[i] == newLines[j]) {
                result.add(EditOp(OpKind.EQUAL, oldLines[i], i, j))
                i++
                j++
            } else if (dp[i + 1][j] >= dp[i][j + 1]) {
                result.add(EditOp(OpKind.DELETE, oldLines[i], i, j))
                i++
            } else {
                result.add(EditOp(OpKind.INSERT, newLines[j], i, j))
                j++
            }
        }
        while (i < m) {
            result.add(EditOp(OpKind.DELETE, oldLines[i], i, j))
            i++
        }
        while (j < n) {
            result.add(EditOp(OpKind.INSERT, newLines[j], i, j))
            j++
        }
        return result
    }

    private fun prefixSuffixDiff(oldLines: List<String>, newLines: List<String>): List<EditOp> {
        var prefix = 0
        while (prefix < oldLines.size && prefix < newLines.size && oldLines[prefix] == newLines[prefix]) {
            prefix++
        }
        var oldEnd = oldLines.size - 1
        var newEnd = newLines.size - 1
        while (oldEnd >= prefix && newEnd >= prefix && oldLines[oldEnd] == newLines[newEnd]) {
            oldEnd--
            newEnd--
        }
        val out = mutableListOf<EditOp>()
        for (i in 0 until prefix) {
            out.add(EditOp(OpKind.EQUAL, oldLines[i], i, i))
        }
        for (i in prefix..oldEnd) {
            out.add(EditOp(OpKind.DELETE, oldLines[i], i, prefix))
        }
        for (j in prefix..newEnd) {
            out.add(EditOp(OpKind.INSERT, newLines[j], (oldEnd + 1), j))
        }
        val tailCount = oldLines.size - 1 - oldEnd
        for (t in 0 until tailCount) {
            out.add(EditOp(OpKind.EQUAL, oldLines[oldEnd + 1 + t], oldEnd + 1 + t, newEnd + 1 + t))
        }
        return out
    }
}
