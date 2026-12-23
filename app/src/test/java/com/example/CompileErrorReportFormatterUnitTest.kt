package com.example

import com.example.engine.compiler.CompileErrorReportFormatter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

class CompileErrorReportFormatterUnitTest {

    @Test
    fun `parses fake kotlinc output shows first 5 errors total count and unresolved reference hints`() {
        val fakeKotlinc = buildString {
            appendLine("WelcomeView.kt:109:27: error: unresolved reference 'getType'.")
            for (i in 2..7) {
                appendLine("Screen$i.kt:$i:10: error: type mismatch: inferred type is Int but String was expected.")
            }
        }
        val report = CompileErrorReportFormatter.formatSourceErrors(
            toolName = "K2JVMCompiler",
            rawLog = fakeKotlinc,
            isKotlin = true,
            versionSubstitutions = listOf("androidx.core:core-ktx: requested 1.13.1 -> using bundled 1.16.0"),
            missingUnbundledLibraries = listOf("com.squareup.okhttp3:okhttp")
        )
        assertFalse(report.isToolchainCrash)
        assertEquals("ERRORS IN YOUR PROJECT'S SOURCE (7 errors)", report.header)
        assertEquals(7, report.totalErrors)
        assertEquals(5, report.previewErrors.size)
        assertTrue(report.summaryText.contains("... and 2 more error(s). Full list saved to logs/compile_errors.txt"))
        assertTrue(report.summaryText.contains("getType"))
        assertTrue(report.summaryText.contains("Library com.squareup.okhttp3:okhttp classpath me nahi hai. 'Download & Continue' dabao."))
        assertTrue(report.summaryText.contains("Active version substitutions (1)"))

        val logsDir = Files.createTempDirectory("err_report_").toFile()
        try {
            val saved = CompileErrorReportFormatter.saveCompileErrorsFile(logsDir, report)
            assertTrue(saved.isFile)
            assertEquals("compile_errors.txt", saved.name)
            assertTrue(saved.readText().contains("7. Screen7.kt:7:10:"))
        } finally {
            logsDir.deleteRecursively()
        }
    }

    @Test
    fun `parses fake ECJ error output with line and column`() {
        val fakeEcj = """
            ----------
            1. ERROR in /src/MainActivity.java (at line 14)
            	foo.bar();
            	    ^^^
            The method bar() is undefined for the type Foo
            ----------
            2. ERROR in /src/Helper.java (at line 3)
            	int x = "oops";
            	        ^^^^^^
            Type mismatch: cannot convert from String to int
            ----------
            2 problems (2 errors)
        """.trimIndent()
        val report = CompileErrorReportFormatter.formatSourceErrors(
            toolName = "Java ECJ",
            rawLog = fakeEcj,
            isKotlin = false
        )
        assertEquals("ERRORS IN YOUR PROJECT'S SOURCE (2 errors)", report.header)
        assertEquals(2, report.totalErrors)
        assertTrue(report.previewErrors[0].location.startsWith("/src/MainActivity.java:14"))
        assertTrue(report.previewErrors[0].message.contains("method bar() is undefined"))
        assertTrue(report.previewErrors[1].location.startsWith("/src/Helper.java:3"))
    }

    @Test
    fun `formats toolchain crash with distinct crash header`() {
        val report = CompileErrorReportFormatter.formatToolchainCrash(
            toolName = "Java ECJ",
            rootSummary = "ClassNotFoundException: javax.lang.model.SourceVersion",
            rawDetail = "stack trace here"
        )
        assertTrue(report.isToolchainCrash)
        assertEquals("BUILDER/TOOLCHAIN CRASH (exception)", report.header)
        assertTrue(report.summaryText.startsWith("BUILDER/TOOLCHAIN CRASH (exception)"))
        assertTrue(report.summaryText.contains("javax.lang.model.SourceVersion"))
    }
}
