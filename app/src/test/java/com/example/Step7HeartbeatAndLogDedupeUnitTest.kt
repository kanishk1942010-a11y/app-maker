package com.example

import com.example.engine.build.BuildLogDeduper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections

class Step7HeartbeatAndLogDedupeUnitTest {

    @Test
    fun `heartbeat emits periodically during long operation and stops after completion`() {
        val beats = Collections.synchronizedList(mutableListOf<String>())
        val result = BuildLogDeduper.runWithHeartbeat(
            label = "R8 Release",
            intervalMs = 40L,
            onHeartbeat = { beats.add(it) }
        ) {
            Thread.sleep(170L)
            "done"
        }
        assertEquals("done", result)
        assertTrue("Expected at least 2 heartbeats, got ${beats.size}: $beats", beats.size >= 2)
        assertTrue(beats.first().contains("[heartbeat] R8 Release still running"))
        val countAfterReturn = beats.size
        Thread.sleep(100L)
        assertEquals("Heartbeat must stop after block returns", countAfterReturn, beats.size)
    }

    @Test
    fun `elapsed timer and OOM message formatting match expected UX format`() {
        assertEquals(
            "Stage 7 chal raha hai: 93 sources, 01:05",
            BuildLogDeduper.formatStageElapsedLabel(stageNumber = 7, sourceCount = 93, elapsedSeconds = 65L)
        )
        assertEquals(
            "Stage 7 chal raha hai: 12 sources, 00:09",
            BuildLogDeduper.formatStageElapsedLabel(stageNumber = 7, sourceCount = 12, elapsedSeconds = 9L)
        )
        val oomMsg = BuildLogDeduper.formatOomMessage(512L * 1024L * 1024L)
        assertTrue("OOM message must include maxHeap X MB: $oomMsg", oomMsg.contains("maxHeap 512 MB"))
        assertTrue(BuildLogDeduper.isOutOfMemory(RuntimeException(OutOfMemoryError("heap"))))
        assertFalse(BuildLogDeduper.isOutOfMemory(IllegalStateException("other")))
    }

    @Test
    fun `deduplicates 27 VERSION_MINOR_SUBSTITUTED warnings into summary plus collapsible details`() {
        val raw = mutableListOf("Starting build...")
        for (i in 1..27) {
            raw.add("[preflight-WARN] [VERSION_MINOR_SUBSTITUTED] androidx.lib:m$i: requested 1.1.0 -> using bundled 1.2.0")
        }
        raw.add("[deps-WARN] Some duplicate warning")
        raw.add("[deps-WARN] Some duplicate warning")
        raw.add("Build succeeded.")

        val deduped = BuildLogDeduper.dedupeLogs(raw)
        assertEquals(27, deduped.substitutedCount)
        assertEquals("27 versions substituted", deduped.summaryLine)
        assertEquals(27, deduped.substitutedVersionDetails.size)
        assertEquals(1, deduped.repeatedWarningDetails.size)
        assertTrue(deduped.mainLines.any { it.contains("27 versions substituted") })
        assertTrue(deduped.mainLines.any { it.contains("1 duplicate warning(s) suppressed") })
        assertFalse(
            "Raw VERSION_MINOR_SUBSTITUTED spam must be collapsed out of mainLines",
            deduped.mainLines.any { it.contains("VERSION_MINOR_SUBSTITUTED") }
        )
        assertTrue(deduped.mainLines.contains("Starting build..."))
        assertTrue(deduped.mainLines.contains("Build succeeded."))
    }
}
