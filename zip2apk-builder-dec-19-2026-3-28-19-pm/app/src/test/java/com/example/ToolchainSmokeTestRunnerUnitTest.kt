package com.example

import com.example.engine.build.ToolchainSmokeTestRunner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class ToolchainSmokeTestRunnerUnitTest {

    @Test
    fun smokeTestRunsAllFourStepsAndWritesReport() {
        val tmpDir = Files.createTempDirectory("smoke_unit_").toFile()
        try {
            val androidJar = ArtSimClassLoader.defaultAndroidJar()
            val reportFile = File(tmpDir, "exports/smoke_report.txt")
            val deviceInfo = ToolchainSmokeTestRunner.SmokeDeviceInfo(
                androidApi = 36,
                androidRelease = "16",
                supportedAbis = listOf("arm64-v8a"),
                maxHeapMb = 512L,
                freeStorageMb = 4096L,
                largeHeapEnabled = true
            )
            val stdlibJar = System.getProperty("java.class.path").orEmpty()
                .split(File.pathSeparator)
                .map { File(it) }
                .firstOrNull { it.isFile && it.name.startsWith("kotlin-stdlib-") && it.name.endsWith(".jar") }
            val report = ToolchainSmokeTestRunner.run(
                workRoot = tmpDir,
                androidJar = androidJar,
                extraKotlinClasspath = listOfNotNull(stdlibJar),
                deviceInfo = deviceInfo,
                reportOutputFile = reportFile
            )
            assertEquals("Expected 4 smoke steps", 4, report.steps.size)
            assertTrue(
                "All smoke steps should pass, report:\n${report.formatTextReport()}",
                report.allPassed
            )
            assertTrue("Report file must be written", reportFile.isFile)
            val text = reportFile.readText()
            assertTrue(text.contains("Android API: 36"))
            assertTrue(text.contains("arm64-v8a"))
            assertTrue(text.contains("Runtime.maxMemory(): 512 MB"))
            assertTrue(text.contains("Manifest largeHeap=true: YES"))
            assertTrue(text.contains("Free Storage: 4096 MB"))
            assertTrue(text.contains("[PASS] ECJ (Java)"))
            assertTrue(text.contains("[PASS] K2JVMCompiler (Kotlin)"))
            assertTrue(text.contains("[PASS] D8 (DEX)"))
            assertTrue(text.contains("[PASS] apksig (Sign + Verify)"))
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun smokeTestHandlesMissingAndroidJarGracefully() {
        val tmpDir = Files.createTempDirectory("smoke_missing_").toFile()
        try {
            val deviceInfo = ToolchainSmokeTestRunner.SmokeDeviceInfo(
                androidApi = 26,
                androidRelease = "8.0",
                supportedAbis = listOf("arm64-v8a"),
                maxHeapMb = 256L,
                freeStorageMb = 512L,
                largeHeapEnabled = false
            )
            val report = ToolchainSmokeTestRunner.run(
                workRoot = tmpDir,
                androidJar = null,
                deviceInfo = deviceInfo,
                reportOutputFile = null
            )
            assertFalse("Report should fail when android.jar is missing", report.allPassed)
            assertEquals(1, report.steps.size)
            assertTrue(report.formatTextReport().contains("Manifest largeHeap=true: NO"))
        } finally {
            tmpDir.deleteRecursively()
        }
    }
}
