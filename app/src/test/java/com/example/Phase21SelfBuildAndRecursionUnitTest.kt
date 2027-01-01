package com.example

import com.example.engine.analyzer.AndroidProjectAnalyzer
import com.example.engine.build.BuildPreflight
import com.example.engine.build.BuildRecursionGuard
import com.example.engine.cloud.CloudProjectExporter
import com.example.engine.cloud.GitHubActionsCloudBuilder
import com.example.engine.gradle.GradleBuildRunner
import com.example.model.BuildCapabilityTier
import com.example.model.BuildMode
import com.example.model.CloudBuildConfig
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipFile

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Phase21SelfBuildAndRecursionUnitTest {

    private val analyzer = AndroidProjectAnalyzer()

    @After
    fun tearDown() {
        BuildRecursionGuard.resetForTesting()
    }

    @Test
    fun `analyzes normal Java Kotlin Compose and multi-module projects as local compatible`() {
        // 1. Normal Java Android project
        val javaDir = Files.createTempDirectory("p21_java_").toFile()
        // 2. Normal Kotlin Android project
        val ktDir = Files.createTempDirectory("p21_kt_").toFile()
        // 3. Compose project
        val composeDir = Files.createTempDirectory("p21_compose_").toFile()
        // 4. Multi-module project
        val multiDir = Files.createTempDirectory("p21_multi_").toFile()
        try {
            createMinimalProject(javaDir, "JavaApp", "com.demo.java", isKotlin = false, isCompose = false)
            val javaInfo = analyzer.analyze(javaDir)
            assertFalse(javaInfo.isBuilderOwnSource)
            assertEquals(BuildCapabilityTier.LOCAL_COMPATIBLE, javaInfo.buildRequirements?.capabilityTier)
            assertEquals(BuildMode.LOCAL_NATIVE_BUILD, javaInfo.buildRequirements?.recommendedMode)
            assertEquals(1, javaInfo.javaFileCount)

            createMinimalProject(ktDir, "KotlinApp", "com.demo.kotlin", isKotlin = true, isCompose = false)
            val ktInfo = analyzer.analyze(ktDir)
            assertFalse(ktInfo.isBuilderOwnSource)
            assertEquals(BuildCapabilityTier.LOCAL_COMPATIBLE, ktInfo.buildRequirements?.capabilityTier)
            assertEquals(1, ktInfo.kotlinFileCount)

            createMinimalProject(composeDir, "ComposeApp", "com.demo.compose", isKotlin = true, isCompose = true)
            val composeInfo = analyzer.analyze(composeDir)
            assertTrue(composeInfo.usesCompose)
            assertEquals(BuildCapabilityTier.LOCAL_COMPATIBLE, composeInfo.buildRequirements?.capabilityTier)

            createMinimalProject(multiDir, "MultiApp", "com.demo.multi", isKotlin = true, isCompose = false)
            File(multiDir, "settings.gradle.kts").writeText(
                """
                rootProject.name = "MultiApp"
                include(":app", ":core")
                """.trimIndent()
            )
            File(multiDir, "core").mkdirs()
            File(multiDir, "core/build.gradle.kts").writeText("plugins { id(\"java-library\") }\n")
            val multiInfo = analyzer.analyze(multiDir)
            assertTrue("Expected multi-module detection, got ${multiInfo.modules}", multiInfo.modules.contains(":core"))
            assertEquals(BuildCapabilityTier.LOCAL_COMPATIBLE, multiInfo.buildRequirements?.capabilityTier)
            assertTrue(multiInfo.hasRootGradleConfig)
        } finally {
            listOf(javaDir, ktDir, composeDir, multiDir).forEach { it.deleteRecursively() }
        }
    }

    @Test
    fun `analyzes real ZIP2APK Builder own source without blocking and routes to cloud gradle build`() {
        val projectRoot = listOf(File(".."), File(".")).firstOrNull {
            File(it, "settings.gradle.kts").isFile && File(it, "app/build.gradle.kts").isFile
        } ?: error("Could not locate zip2apk root directory")

        val info = analyzer.analyze(projectRoot)
        assertTrue("Real project should be detected as own source", info.isBuilderOwnSource)
        assertTrue("Real project should detect root Gradle config", info.hasRootGradleConfig)
        assertTrue("Real project should detect Gradle wrapper", info.hasGradleWrapper)
        assertNotNull("Real project should have BuildRequirementsAssessment", info.buildRequirements)
        assertEquals(BuildCapabilityTier.CLOUD_REQUIRED, info.buildRequirements?.capabilityTier)
        assertEquals(BuildMode.CLOUD_GRADLE_BUILD, info.buildRequirements?.recommendedMode)
        assertTrue("Should detect desktop-only reasons", info.buildRequirements!!.desktopOnlyReasons.isNotEmpty())
        assertTrue("Preflight must require cloud build", BuildPreflight.requiresCloudBuild(info))

        val preflightIssues = BuildPreflight.checkBuilderOwnSource(info)
        assertTrue(
            "Own source must NOT be Severity.BLOCK",
            preflightIssues.none { it.severity == BuildPreflight.Severity.BLOCK }
        )

        val localCap = GradleBuildRunner().assessOnDeviceCapability(info)
        assertFalse("On-device Gradle runner must honestly report desktop-only limitation", localCap.canRunOnDevice)
    }

    @Test
    fun `cloud project exporter preserves source gradle config custom tasks workflow and session metadata`() {
        val srcDir = Files.createTempDirectory("p21_export_src_").toFile()
        val outZip = File(Files.createTempDirectory("p21_export_out_").toFile(), "exported.zip")
        try {
            createMinimalProject(srcDir, "SelfApp", "com.aistudio.zip2apk.kvnqrx", isKotlin = true, isCompose = true)
            File(srcDir, "app/build.gradle.kts").appendText("\nabstract class ArtPatchTask : DefaultTask()\n")
            File(srcDir, ".github/workflows").mkdirs()
            File(srcDir, ".github/workflows/android-build.yml").writeText("name: Build\non:\n  workflow_dispatch:\n")
            File(srcDir, "build/ignored.txt").apply {
                parentFile?.mkdirs()
                writeText("should be excluded")
            }

            val info = analyzer.analyze(srcDir)
            val req = info.buildRequirements!!
            val baseDir = Files.createTempDirectory("p21_builds_").toFile()
            val decision = BuildRecursionGuard.acquire(
                projectFingerprint = "fp_export",
                mode = BuildMode.CLOUD_GRADLE_BUILD,
                baseBuildsDir = baseDir,
                isSelfSourceBuild = true
            )
            assertTrue(decision is BuildRecursionGuard.GuardDecision.Allowed)
            val session = (decision as BuildRecursionGuard.GuardDecision.Allowed).session

            val result = CloudProjectExporter.exportCompleteProject(srcDir, outZip, session, req)
            assertTrue(result.zipFile.isFile)
            assertTrue(result.preservedExistingWorkflow)
            assertFalse(result.generatedFallbackWorkflow)
            assertEquals(".github/workflows/android-build.yml", result.workflowFilePath)
            assertEquals(64, result.sha256.length)
            assertTrue(result.sizeBytes > 0L)

            ZipFile(outZip).use { zf ->
                val names = zf.entries().asSequence().map { it.name }.toSet()
                assertTrue("app/build.gradle.kts" in names)
                assertTrue("settings.gradle.kts" in names)
                assertTrue(".github/workflows/android-build.yml" in names)
                assertTrue("zip2apk-build-session.json" in names)
                assertFalse("build/ignored.txt" in names)
                val gradleContent = zf.getInputStream(zf.getEntry("app/build.gradle.kts")!!).bufferedReader().readText()
                assertTrue("Must preserve applicationId", gradleContent.contains("com.aistudio.zip2apk.kvnqrx"))
                assertTrue("Must preserve ArtPatchTask", gradleContent.contains("ArtPatchTask"))
            }
            baseDir.deleteRecursively()
        } finally {
            srcDir.deleteRecursively()
            outZip.parentFile?.deleteRecursively()
        }
    }

    @Test
    fun `recursion guard allows depth 0 self-source blocks loops depth limit duplicates and isolates output dirs`() {
        val baseDir = Files.createTempDirectory("p21_guard_").toFile()
        try {
            // Legitimate depth-0 self-source build is ALLOWED.
            val d0 = BuildRecursionGuard.acquire(
                requestedSessionId = "s_root",
                incomingDepth = 0,
                projectFingerprint = "fp_self",
                mode = BuildMode.CLOUD_GRADLE_BUILD,
                baseBuildsDir = baseDir,
                isSelfSourceBuild = true
            )
            assertTrue(d0 is BuildRecursionGuard.GuardDecision.Allowed)
            val sRoot = (d0 as BuildRecursionGuard.GuardDecision.Allowed).session

            // Active session loop is BLOCKED.
            val loop = BuildRecursionGuard.acquire(
                requestedSessionId = "s_root",
                incomingDepth = 1,
                projectFingerprint = "fp_other",
                mode = BuildMode.CLOUD_GRADLE_BUILD,
                baseBuildsDir = baseDir,
                isSelfSourceBuild = true
            )
            assertTrue(loop is BuildRecursionGuard.GuardDecision.Rejected)
            assertEquals("RECURSIVE_SESSION_LOOP", (loop as BuildRecursionGuard.GuardDecision.Rejected).code)

            // Duplicate active (mode, fingerprint) is BLOCKED.
            val dup = BuildRecursionGuard.acquire(
                requestedSessionId = "s_dup",
                incomingDepth = 0,
                projectFingerprint = "fp_self",
                mode = BuildMode.CLOUD_GRADLE_BUILD,
                baseBuildsDir = baseDir,
                isSelfSourceBuild = true
            )
            assertTrue(dup is BuildRecursionGuard.GuardDecision.Rejected)
            assertEquals("DUPLICATE_ACTIVE_BUILD", (dup as BuildRecursionGuard.GuardDecision.Rejected).code)

            // Max build depth exceeded is BLOCKED.
            val tooDeep = BuildRecursionGuard.acquire(
                requestedSessionId = "s_deep",
                parentSessionId = "s_root",
                incomingDepth = BuildRecursionGuard.DEFAULT_MAX_BUILD_DEPTH,
                projectFingerprint = "fp_deep",
                mode = BuildMode.CLOUD_GRADLE_BUILD,
                baseBuildsDir = baseDir,
                isSelfSourceBuild = true
            )
            assertTrue(tooDeep is BuildRecursionGuard.GuardDecision.Rejected)
            assertEquals("MAX_BUILD_DEPTH_EXCEEDED", (tooDeep as BuildRecursionGuard.GuardDecision.Rejected).code)

            // Different mode gets an isolated output directory.
            val localDir = BuildRecursionGuard.resolveIsolatedOutputDir(baseDir, "s_root", BuildMode.LOCAL_NATIVE_BUILD)
            val cloudDir = BuildRecursionGuard.resolveIsolatedOutputDir(baseDir, "s_root", BuildMode.CLOUD_GRADLE_BUILD)
            assertNotEquals(localDir.absolutePath, cloudDir.absolutePath)

            // Release frees the slot cleanly.
            BuildRecursionGuard.release(sRoot, BuildMode.CLOUD_GRADLE_BUILD)
            assertEquals(0, BuildRecursionGuard.activeCount())
            val retry = BuildRecursionGuard.acquire(
                requestedSessionId = "s_retry",
                incomingDepth = 0,
                projectFingerprint = "fp_self",
                mode = BuildMode.CLOUD_GRADLE_BUILD,
                baseBuildsDir = baseDir,
                isSelfSourceBuild = true
            )
            assertTrue(retry is BuildRecursionGuard.GuardDecision.Allowed)
        } finally {
            baseDir.deleteRecursively()
        }
    }

    @Test
    fun `github actions cloud builder validates config and fails honestly without token`() = runBlocking {
        val builder = GitHubActionsCloudBuilder()
        assertNotNull(builder.validateConfig(CloudBuildConfig(owner = "../bad", repo = "r")))
        assertNotNull(builder.validateConfig(CloudBuildConfig(owner = "o", repo = "r", branch = "a..b")))
        assertNotNull(builder.validateConfig(CloudBuildConfig(owner = "o", repo = "r", workflowFile = "evil.sh")))
        assertNull(builder.validateConfig(CloudBuildConfig(owner = "octocat", repo = "zip2apk", branch = "main", workflowFile = "android-build.yml")))

        val outDir = Files.createTempDirectory("p21_cloud_").toFile()
        try {
            val session = (
                BuildRecursionGuard.acquire(
                    projectFingerprint = "fp_cloud_notoken",
                    mode = BuildMode.CLOUD_GRADLE_BUILD,
                    baseBuildsDir = outDir,
                    isSelfSourceBuild = true
                ) as BuildRecursionGuard.GuardDecision.Allowed
                ).session
            val outcome = builder.runRealCloudBuild(
                context = null,
                token = "",
                config = CloudBuildConfig(owner = "octocat", repo = "zip2apk"),
                session = session,
                outputDir = outDir,
                onStatus = { _, _ -> },
                onLog = {}
            )
            assertTrue("Missing token must return honest Failure", outcome is GitHubActionsCloudBuilder.CloudBuildOutcome.Failure)
            assertTrue((outcome as GitHubActionsCloudBuilder.CloudBuildOutcome.Failure).errorMessage.contains("token", ignoreCase = true))
        } finally {
            outDir.deleteRecursively()
        }
    }

    private fun createMinimalProject(
        root: File,
        appName: String,
        pkg: String,
        isKotlin: Boolean,
        isCompose: Boolean
    ) {
        File(root, "settings.gradle.kts").writeText("rootProject.name = \"$appName\"\ninclude(\":app\")\n")
        File(root, "build.gradle.kts").writeText("plugins {}\n")
        val appDir = File(root, "app").apply { mkdirs() }
        File(appDir, "build.gradle.kts").writeText(
            """
            android {
                namespace = "$pkg"
                compileSdk = 36
                defaultConfig {
                    applicationId = "$pkg"
                    minSdk = 24
                    targetSdk = 36
                }
                ${if (isCompose) "buildFeatures { compose = true }" else ""}
            }
            """.trimIndent()
        )
        val manifest = File(appDir, "src/main/AndroidManifest.xml").apply { parentFile?.mkdirs() }
        manifest.writeText("<manifest package=\"$pkg\"><application android:label=\"$appName\"/></manifest>")
        val pkgDir = File(appDir, "src/main/java/${pkg.replace('.', '/')}").apply { mkdirs() }
        if (isKotlin) {
            File(pkgDir, "MainActivity.kt").writeText("package $pkg\nclass MainActivity\n")
        } else {
            File(pkgDir, "MainActivity.java").writeText("package $pkg;\npublic class MainActivity {}\n")
        }
    }
}
