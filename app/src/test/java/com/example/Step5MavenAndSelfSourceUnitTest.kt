package com.example

import com.example.engine.analyzer.AndroidProjectAnalyzer
import com.example.engine.build.BuildPreflight
import com.example.engine.gradle.OnlineMavenFetcher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Step5MavenAndSelfSourceUnitTest {

    @Test
    fun `5a resolves version catalog and gradle properties expressions and skips unresolved`() {
        val tmpDir = Files.createTempDirectory("step5a_expr_").toFile()
        try {
            val toml = File(tmpDir, "libs.versions.toml").apply {
                writeText(
                    """
                    [versions]
                    kotlin = "2.4.21"
                    coroutines-core = "1.10.2"
                    [libraries]
                    dummy = "x:y:1"
                    """.trimIndent()
                )
            }
            val props = File(tmpDir, "gradle.properties").apply {
                writeText("myLibVer=3.1.4\n")
            }
            val catalog = OnlineMavenFetcher.parseVersionCatalogVersions(toml)
            val gradleProps = OnlineMavenFetcher.parseGradleProperties(props)

            assertEquals(
                "org.jetbrains.kotlin:kotlin-stdlib:2.4.21",
                OnlineMavenFetcher.resolveVersionExpressions(
                    "org.jetbrains.kotlin:kotlin-stdlib:\${libs.versions.kotlin.get()}",
                    catalog,
                    gradleProps
                )
            )
            assertEquals(
                "com.example:lib:3.1.4",
                OnlineMavenFetcher.resolveVersionExpressions(
                    "com.example:lib:\${myLibVer}",
                    catalog,
                    gradleProps
                )
            )
            assertNull(
                OnlineMavenFetcher.resolveVersionExpressions(
                    "org.example:missing:\${libs.versions.unknown.get()}",
                    catalog,
                    gradleProps
                )
            )

            // Verify fetchMissingArtifacts never contacts network for unresolved ${...} expressions.
            val logs = mutableListOf<String>()
            val fetcher = OnlineMavenFetcher(repositories = listOf("http://127.0.0.1:1/repo/"))
            val res = fetcher.fetchMissingArtifacts(
                missingCoordinates = listOf("org.jetbrains.kotlin:kotlin-stdlib:\${libs.versions.missing.get()}"),
                cacheDir = File(tmpDir, "cache"),
                versionCatalogVersions = catalog,
                gradleProperties = gradleProps,
                onLog = { logs.add(it) }
            )
            assertTrue(res.downloadedCoordinates.isEmpty())
            val expectedSkip = "unresolved version expression, skipped: org.jetbrains.kotlin:kotlin-stdlib:\${libs.versions.missing.get()}"
            assertTrue("Expected skip log, got: $logs", logs.any { it.contains(expectedSkip) })
            assertEquals(expectedSkip, res.failedCoordinates.values.single())
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun `5b detects builder own source for all three markers and preflight blocks cleanly`() {
        val markers = listOf("kotlinCompilerRaw", "PatchKotlinCompilerTask", "ArtPatchTask")
        for (marker in markers) {
            val tmpDir = Files.createTempDirectory("step5b_${marker}_").toFile()
            try {
                File(tmpDir, "settings.gradle.kts").writeText("rootProject.name = \"ZIP2APK\"")
                val appDir = File(tmpDir, "app").apply { mkdirs() }
                File(appDir, "build.gradle.kts").writeText("// marker: $marker\nandroid { namespace = \"com.example\" }\n")
                val info = AndroidProjectAnalyzer().analyze(tmpDir)
                assertTrue("Expected isBuilderOwnSource=true for marker $marker", info.isBuilderOwnSource)

                val issues = BuildPreflight.checkBuilderOwnSource(info)
                assertEquals(1, issues.size)
                assertEquals(BuildPreflight.Severity.WARN, issues.single().severity)
                assertEquals("SELF_SOURCE_CLOUD_REQUIRED", issues.single().code)
                assertTrue(
                    "Expected CLOUD GRADLE BUILD guidance, got: ${issues.single().message}",
                    issues.single().message.contains("CLOUD GRADLE BUILD", ignoreCase = true)
                )
                assertTrue(BuildPreflight.requiresCloudBuild(info))
            } finally {
                tmpDir.deleteRecursively()
            }
        }

        // Normal project must NOT trigger builder self-source detection.
        val normalDir = Files.createTempDirectory("step5b_normal_").toFile()
        try {
            File(normalDir, "settings.gradle.kts").writeText("rootProject.name = \"NormalApp\"")
            File(normalDir, "app/build.gradle.kts").apply {
                parentFile?.mkdirs()
                writeText("android { namespace = \"com.demo.normal\" }\n")
            }
            val normalInfo = AndroidProjectAnalyzer().analyze(normalDir)
            assertFalse("Normal app must not be flagged as builder own source", normalInfo.isBuilderOwnSource)
            assertTrue(BuildPreflight.checkBuilderOwnSource(normalInfo).isEmpty())
        } finally {
            normalDir.deleteRecursively()
        }
    }
}
