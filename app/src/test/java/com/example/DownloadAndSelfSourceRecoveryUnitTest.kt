package com.example

import android.content.Context
import android.net.Uri
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.test.core.app.ApplicationProvider
import com.example.engine.build.LocalBuildEngine
import com.example.engine.gradle.ArtifactVerifier
import com.example.engine.signing.LocalApkSigner
import com.example.engine.signing.LocalSigningKeyManager
import com.example.engine.toolchain.LocalToolchainManager
import com.example.model.ArtifactVariant
import com.example.model.BuildArtifact
import com.example.model.BuildHistoryEntry
import com.example.model.BuildOptions
import com.example.model.BuildResult
import com.example.model.BuildStatusState
import com.example.model.DetectedProjectInfo
import com.example.model.ProjectType
import com.example.model.SelectedZipInfo
import com.example.ui.screens.HistoryScreen
import com.example.ui.screens.ResultScreen
import com.example.ui.theme.Zip2ApkTheme
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class DownloadAndSelfSourceRecoveryUnitTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val verifier = ArtifactVerifier()
    private val signer = LocalApkSigner()

    private fun createSelfSourceZip(): File {
        val out = File(context.cacheDir, "self_source_${System.nanoTime()}.zip")
        ZipOutputStream(out.outputStream()).use { zos ->
            zos.putNextEntry(ZipEntry("settings.gradle.kts"))
            zos.write("""rootProject.name = "ZIP2APK"""".toByteArray())
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("app/build.gradle.kts"))
            zos.write(
                """
                // marker: ArtPatchTask
                android { namespace = "com.example" }
                """.trimIndent().toByteArray()
            )
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("app/src/main/AndroidManifest.xml"))
            zos.write(
                """<manifest package="com.example"><application/></manifest>""".toByteArray()
            )
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("app/src/main/java/com/example/MainActivity.kt"))
            zos.write("package com.example\nclass MainActivity\n".toByteArray())
            zos.closeEntry()
        }
        return out
    }

    private fun runEngineBuild(
        displayName: String,
        inputFile: File,
        options: BuildOptions,
        forceRecoveryApk: Boolean = false
    ): BuildStatusState {
        val x86JniDir = listOf(
            File("src/main/jniLibs/x86_64"),
            File("app/src/main/jniLibs/x86_64")
        ).firstOrNull { File(it, "libaapt2.so").isFile }
            ?: error("Test precondition missing: x86_64/libaapt2.so not found")

        val signingMgr = LocalSigningKeyManager()
        val toolchainMgr = LocalToolchainManager(
            context = context,
            signingKeyManager = signingMgr,
            nativeLibDirOverride = x86JniDir
        )
        val previousAbis = android.os.Build.SUPPORTED_ABIS
        ReflectionHelpers.setStaticField(
            android.os.Build::class.java,
            "SUPPORTED_ABIS",
            arrayOf("x86_64", "arm64-v8a")
        )
        return try {
            val engine = LocalBuildEngine(
                context = context,
                signingKeyManager = signingMgr,
                toolchainManager = toolchainMgr
            )
            val selected = SelectedZipInfo(
                uriString = Uri.fromFile(inputFile).toString(),
                displayName = displayName,
                sizeBytes = inputFile.length()
            )
            runBlocking {
                engine.runBuild(
                    selectedZip = selected,
                    options = options,
                    allowOnlineDownload = false,
                    forceRecoveryApk = forceRecoveryApk
                )
            }
            engine.snapshot.value.statusState
        } finally {
            ReflectionHelpers.setStaticField(
                android.os.Build::class.java,
                "SUPPORTED_ABIS",
                previousAbis
            )
        }
    }

    @Test
    fun `builder own source routes to real cloud build preparation and never auto-generates recovery apk`() {
        val selfZip = createSelfSourceZip()
        try {
            val strictState = runEngineBuild(
                displayName = "ZIP2APK-Builder-fixed.zip",
                inputFile = selfZip,
                options = BuildOptions(
                    buildDebugApk = true,
                    buildReleaseApk = false,
                    buildReleaseAab = false,
                    autoFallbackApkOnError = false
                )
            )
            assertTrue("Expected CloudBuildPrepared (NOT Failed), got $strictState", strictState is BuildStatusState.CloudBuildPrepared)
            val preparedStrict = strictState as BuildStatusState.CloudBuildPrepared
            assertTrue(preparedStrict.detectedProject.isBuilderOwnSource)
            assertNotNull("Expected exported source ZIP path", preparedStrict.exportedSourceZipPath)
            assertTrue(File(preparedStrict.exportedSourceZipPath!!).isFile)
            assertTrue("Expected non-empty SHA-256", !preparedStrict.exportedSourceSha256.isNullOrBlank())

            val fallbackState = runEngineBuild(
                displayName = "ZIP2APK-Builder-fixed.zip",
                inputFile = selfZip,
                options = BuildOptions(
                    buildDebugApk = true,
                    buildReleaseApk = false,
                    buildReleaseAab = false,
                    autoFallbackApkOnError = true
                )
            )
            assertTrue(
                "Expected CloudBuildPrepared (never silent Recovery APK), got $fallbackState",
                fallbackState is BuildStatusState.CloudBuildPrepared
            )
            val preparedFallback = fallbackState as BuildStatusState.CloudBuildPrepared
            assertTrue(preparedFallback.requirements.isBuilderOwnSource)
            assertTrue(preparedFallback.exportedSourceZipSize > 0L)
            ZipFile(File(preparedFallback.exportedSourceZipPath!!)).use { zip ->
                val entries = zip.entries().asSequence().map { it.name }.toList()
                assertTrue("Expected preserved app/build.gradle.kts", "app/build.gradle.kts" in entries)
                assertTrue("Expected preserved settings.gradle.kts", "settings.gradle.kts" in entries)
                assertTrue("Expected workflow file", entries.any { it.startsWith(".github/workflows/") })
                assertTrue("Expected session metadata", entries.any { it == "zip2apk-build-session.json" })
            }
        } finally {
            selfZip.delete()
        }
    }

    @Test
    fun `force recovery apk builds valid signed apk offline on demand`() {
        val sampleFile = File(context.cacheDir, "offline_req_${System.nanoTime()}.zip").apply {
            ZipOutputStream(outputStream()).use { zos ->
                zos.putNextEntry(ZipEntry("notes.txt"))
                zos.write("hello offline recovery".toByteArray())
                zos.closeEntry()
            }
        }
        try {
            val state = runEngineBuild(
                displayName = "offline_project.zip",
                inputFile = sampleFile,
                options = BuildOptions(buildDebugApk = true, buildReleaseApk = false, buildReleaseAab = false),
                forceRecoveryApk = true
            )
            assertTrue("Expected Succeeded for forceRecoveryApk, got $state", state is BuildStatusState.Succeeded)
            val result = (state as BuildStatusState.Succeeded).result
            assertTrue(result.isRecoveryFallbackApk)
            assertTrue(result.buildMode == com.example.model.BuildMode.DIAGNOSTIC_RECOVERY_APK)
            val apkFile = File(result.primaryApk!!.filePath)
            assertTrue(verifier.verifyApk(apkFile).isValid)
            assertTrue(signer.verifySignedApk(apkFile).verified)
        } finally {
            sampleFile.delete()
        }
    }

    @Test
    fun `result screen pins save to downloads and install actions at top`() {
        val apk = BuildArtifact(
            fileName = "demo-debug.apk",
            filePath = "/tmp/demo-debug.apk",
            sizeBytes = 1_234_567L,
            sha256 = "0123456789abcdef",
            variant = ArtifactVariant.DEBUG_APK,
            isSigned = true,
            signatureVerified = true,
            signatureScheme = "Verified v1+v2+v3"
        )
        val result = BuildResult(
            jobId = "job1",
            sourceZipName = "demo.zip",
            projectInfo = DetectedProjectInfo(
                projectType = ProjectType.KOTLIN_ANDROID_GRADLE,
                projectRootPath = "/tmp/proj",
                appModuleName = "app",
                applicationId = "com.demo.app",
                namespace = "com.demo.app",
                minSdk = 24,
                targetSdk = 36,
                compileSdk = 36,
                versionName = "1.0",
                versionCode = 1,
                kotlinFileCount = 1,
                javaFileCount = 0,
                xmlResourceCount = 1,
                localLibCount = 0,
                gradleWrapperVersion = "8.7",
                agpVersion = "8.5.0",
                kotlinPluginVersion = "2.0.0",
                usesCompose = false,
                modules = listOf("app"),
                declaredDependencies = emptyList(),
                manifestPermissions = emptyList(),
                warnings = emptyList()
            ),
            debugApk = apk,
            releaseApk = null,
            buildDurationMs = 1500L,
            logLines = emptyList()
        )
        var saveClicked = false
        var saveAsClicked = false
        composeRule.setContent {
            Zip2ApkTheme {
                ResultScreen(
                    buildResult = result,
                    onBackClick = {},
                    onSaveToDownloads = { saveClicked = true },
                    onDownloadArtifact = { saveAsClicked = true },
                    onDownloadOutputsZip = {},
                    onShareArtifact = {},
                    onShareOutputsZip = {},
                    onBuildAgainClick = {}
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("result_quick_actions_card").assertIsDisplayed()
        composeRule.onNodeWithTag("install_apk_button").assertIsDisplayed()
        composeRule.onNodeWithTag("save_to_downloads_button").assertIsDisplayed()
        composeRule.onNodeWithTag("download_apk_button").assertIsDisplayed()
        composeRule.onNodeWithTag("share_apk_button").assertIsDisplayed()
        assertFalse(saveClicked)
        assertFalse(saveAsClicked)
    }

    @Test
    fun `history screen shows install download and share buttons`() {
        val tempApk = File(context.cacheDir, "hist_${System.nanoTime()}.apk").apply { writeText("apk") }
        try {
            val entry = BuildHistoryEntry(
                jobId = "h1",
                appName = "My App",
                packageId = "com.demo.app",
                inputKindLabel = "APK",
                sourceFileName = "my.zip",
                primaryArtifactPath = tempApk.absolutePath,
                primaryArtifactName = tempApk.name,
                variantLabel = "Debug APK",
                sizeBytes = tempApk.length(),
                sha256 = "abcdef1234567890",
                timestampMs = System.currentTimeMillis(),
                outputFolderPath = context.cacheDir.absolutePath
            )
            composeRule.setContent {
                Zip2ApkTheme {
                    HistoryScreen(
                        entries = listOf(entry),
                        onBackClick = {},
                        onInstallEntry = {},
                        onDownloadEntry = {},
                        onShareEntry = {},
                        onDeleteEntry = {},
                        onClearAll = {}
                    )
                }
            }
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("history_install_h1").assertIsDisplayed()
            composeRule.onNodeWithTag("history_download_h1").assertIsDisplayed()
            composeRule.onNodeWithTag("history_share_h1").assertIsDisplayed()
        } finally {
            tempApk.delete()
        }
    }
}
