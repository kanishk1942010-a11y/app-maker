package com.example

import com.example.crash.CrashFormatter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CrashFormatterUnitTest {

    @Test
    fun reportContainsThreadRootCauseAndFullStack() {
        val root = ClassNotFoundException("javax.lang.model.SourceVersion")
        val top = NoClassDefFoundError("Failed resolution of: Lfoo/Bar;")
        top.initCause(root)

        val report = CrashFormatter.format("Package: x", "main", top)

        assertTrue(report.startsWith("=== ZIP2APK CRASH REPORT ==="))
        assertTrue(report.contains("Thread: main"))
        assertTrue(report.contains("Root cause: java.lang.ClassNotFoundException: javax.lang.model.SourceVersion"))
        assertTrue(report.contains("Caused by: java.lang.ClassNotFoundException"))
    }

    @Test
    fun truncateCutsOnlyBigText() {
        val big = "x".repeat(200_000)
        val cut = CrashFormatter.truncate(big, 90_000)
        assertTrue(cut.length < 90_200)
        assertTrue(cut.contains("truncated 110000 chars"))
        assertEquals("small", CrashFormatter.truncate("small", 90_000))
        assertEquals("", CrashFormatter.truncate(null, 10))
    }

    @Test
    fun nullThrowableIsSafe() {
        assertEquals("(unknown)", CrashFormatter.rootCauseSummary(null))
        assertTrue(CrashFormatter.stackTrace(null).contains("no throwable"))
    }
}
