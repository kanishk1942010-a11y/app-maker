package com.example.engine.build

import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Step 7 utilities for long-build UX:
 *  - Periodic heartbeat emission for long-running stages (D8/R8, etc.).
 *  - Elapsed timer formatting (`"Stage 7 chal raha hai: N sources, MM:SS"`).
 *  - Clear `OutOfMemoryError` formatting with `Runtime.maxMemory()` in MB.
 *  - Deduplicating repeated `VERSION_MINOR_SUBSTITUTED` / `[deps-WARN]` / `[preflight-WARN]`
 *    lines into a single collapsible summary line (`"27 versions substituted"`).
 */
object BuildLogDeduper {

    data class DedupedLogs(
        val mainLines: List<String>,
        val substitutedVersionDetails: List<String>,
        val repeatedWarningDetails: List<String>
    ) {
        val substitutedCount: Int get() = substitutedVersionDetails.size
        val summaryLine: String?
            get() = if (substitutedCount > 0) {
                "$substitutedCount version${if (substitutedCount == 1) "" else "s"} substituted"
            } else {
                null
            }
    }

    fun formatStageElapsedLabel(stageNumber: Int, sourceCount: Int, elapsedSeconds: Long): String {
        val safeSec = elapsedSeconds.coerceAtLeast(0L)
        val mm = safeSec / 60L
        val ss = safeSec % 60L
        val time = String.format(Locale.US, "%02d:%02d", mm, ss)
        return "Stage $stageNumber chal raha hai: $sourceCount sources, $time"
    }

    fun formatOomMessage(maxHeapBytes: Long = Runtime.getRuntime().maxMemory()): String {
        val maxHeapMb = (maxHeapBytes / (1024L * 1024L)).coerceAtLeast(1L)
        return "Out of memory during build (maxHeap $maxHeapMb MB). Close background apps, reduce project size, or enable R8 shrinking."
    }

    fun isOutOfMemory(t: Throwable): Boolean {
        var cur: Throwable? = t
        var depth = 0
        while (cur != null && depth < 8) {
            if (cur is OutOfMemoryError) return true
            cur = cur.cause
            depth++
        }
        return false
    }

    fun dedupeLogs(rawLines: List<String>): DedupedLogs {
        val main = mutableListOf<String>()
        val substituted = linkedSetOf<String>()
        val repeatedWarnings = linkedSetOf<String>()
        val seenNormalWarnings = HashSet<String>()

        for (line in rawLines) {
            val trimmed = line.trim()
            if (trimmed.isEmpty()) continue
            val isVersionSub = trimmed.contains("VERSION_MINOR_SUBSTITUTED") ||
                (trimmed.contains("-> using bundled ") &&
                    (trimmed.contains("[deps-WARN]") || trimmed.contains("[preflight-WARN]")))
            if (isVersionSub) {
                substituted.add(trimmed)
                continue
            }
            if (trimmed.startsWith("[deps-WARN]") || trimmed.startsWith("[preflight-WARN]")) {
                if (!seenNormalWarnings.add(trimmed)) {
                    repeatedWarnings.add(trimmed)
                    continue
                }
            }
            main.add(line)
        }

        if (substituted.isNotEmpty()) {
            main.add("${substituted.size} version${if (substituted.size == 1) "" else "s"} substituted (expand details below)")
        }
        if (repeatedWarnings.isNotEmpty()) {
            main.add("${repeatedWarnings.size} duplicate warning(s) suppressed")
        }

        return DedupedLogs(
            mainLines = main,
            substitutedVersionDetails = substituted.toList(),
            repeatedWarningDetails = repeatedWarnings.toList()
        )
    }

    fun <T> runWithHeartbeat(
        label: String,
        intervalMs: Long,
        onHeartbeat: (String) -> Unit,
        block: () -> T
    ): T {
        val safeInterval = intervalMs.coerceAtLeast(10L)
        val startedAt = System.currentTimeMillis()
        val scheduler = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "zip2apk-heartbeat").apply { isDaemon = true }
        }
        val future = scheduler.scheduleAtFixedRate(
            {
                val elapsedSec = ((System.currentTimeMillis() - startedAt) / 1000L).coerceAtLeast(0L)
                onHeartbeat("[heartbeat] $label still running… (${elapsedSec}s elapsed)")
            },
            safeInterval,
            safeInterval,
            TimeUnit.MILLISECONDS
        )
        return try {
            block()
        } finally {
            future.cancel(false)
            scheduler.shutdownNow()
        }
    }
}
