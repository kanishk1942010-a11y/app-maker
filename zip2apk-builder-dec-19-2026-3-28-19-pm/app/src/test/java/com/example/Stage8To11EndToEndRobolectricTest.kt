package com.example

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.example.engine.build.LocalBuildEngine
import com.example.engine.gradle.ArtifactVerifier
import com.example.engine.signing.LocalApkSigner
import com.example.engine.signing.LocalSigningKeyManager
import com.example.engine.toolchain.LocalToolchainManager
import com.example.model.BuildStatusState
import com.example.model.SelectedZipInfo
import com.example.model.StageStatus
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/**
 * Step 8 end-to-end verification for Stages 1-11 (analysis, AAPT2, Kotlin/ECJ, D8/R8,
 * APK/AAB packaging, apksig v2+v3 & jarsigner verification) across:
 * 1. JavaTestApp.zip (Java-only, layout + assets + res/raw + 2 activities)
 * 2. QuickCalcBasic.zip (plain Kotlin + XML layout)
 * 3. TaskFlowCompose.zip (Jetpack Compose + Material3 @Composable)
 * 4. sample-kotlin-app.zip (existing regression sample)
 * 5. Best-effort AppCompat + XML + viewBinding = true sample
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Stage8To11EndToEndRobolectricTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test
    fun `java test app zip builds debug apk release apk and release aab with assets and raw`() = runBlocking {
        val zipFile = locateTestResourceZip("JavaTestApp.zip")
        val artifacts = runFullBuildAndVerify("JavaTestApp.zip", zipFile)

        val debugEntries = readZipEntries(artifacts.debugApk)
        val releaseEntries = readZipEntries(artifacts.releaseApk)

        assertTrue("JavaTestApp Debug APK missing assets/hello.txt", debugEntries.contains("assets/hello.txt"))
        assertTrue("JavaTestApp Debug APK missing res/raw/tips.txt", debugEntries.contains("res/raw/tips.txt"))
        assertTrue("JavaTestApp Release APK missing assets/hello.txt", releaseEntries.contains("assets/hello.txt"))
        assertTrue("JavaTestApp Release APK missing res/raw/tips.txt", releaseEntries.contains("res/raw/tips.txt"))

        val debugAssetText = readZipEntryText(artifacts.debugApk, "assets/hello.txt")
        val debugRawText = readZipEntryText(artifacts.debugApk, "res/raw/tips.txt")
        assertTrue("Unexpected asset content: $debugAssetText", debugAssetText.contains("Hello asset from JavaTestApp!"))
        assertTrue("Unexpected raw content: $debugRawText", debugRawText.contains("Tip: Keep activities lightweight."))
    }

    @Test
    fun `quick calc basic kotlin zip builds debug apk release apk and release aab`() = runBlocking<Unit> {
        val zipFile = locateTestResourceZip("QuickCalcBasic.zip")
        runFullBuildAndVerify("QuickCalcBasic.zip", zipFile)
    }

    @Test
    fun `task flow compose material3 zip builds debug apk release apk and release aab with material3 dex`() = runBlocking {
        val zipFile = locateTestResourceZip("TaskFlowCompose.zip")
        val artifacts = runFullBuildAndVerify("TaskFlowCompose.zip", zipFile)

        assertTrue(
            "TaskFlowCompose Debug APK classes*.dex missing androidx/compose/material3",
            dexContainsToken(artifacts.debugApk, "androidx/compose/material3")
        )
        assertTrue(
            "TaskFlowCompose Release APK classes*.dex missing androidx/compose/material3",
            dexContainsToken(artifacts.releaseApk, "androidx/compose/material3")
        )
    }

    @Test
    fun `sample kotlin app zip builds debug apk release apk and release aab with verified signatures`() = runBlocking<Unit> {
        val sampleZipFile = listOf(
            File("../sample-kotlin-app.zip"),
            File("sample-kotlin-app.zip")
        ).firstOrNull { it.isFile } ?: error("sample-kotlin-app.zip not found")

        runFullBuildAndVerify("sample-kotlin-app.zip", sampleZipFile)
    }

    @Test
    fun `appcompat xml with viewbinding builds debug apk release apk and release aab`() = runBlocking {
        val projectZipBytes = createZipBytes(
            "settings.gradle.kts" to """
                rootProject.name = "AppCompatVbDemo"
                include(":app")
            """.trimIndent().toByteArray(),
            "build.gradle.kts" to """
                plugins {
                    id("com.android.application") version "8.9.1" apply false
                }
            """.trimIndent().toByteArray(),
            "gradle.properties" to """
                android.useAndroidX=true
            """.trimIndent().toByteArray(),
            "app/build.gradle.kts" to """
                plugins {
                    id("com.android.application")
                }
                android {
                    namespace = "com.demo.appcompatvb"
                    compileSdk = 36
                    defaultConfig {
                        applicationId = "com.demo.appcompatvb"
                        minSdk = 26
                        targetSdk = 36
                        versionCode = 1
                        versionName = "1.0"
                    }
                    buildFeatures {
                        viewBinding = true
                    }
                }
                dependencies {
                    implementation("androidx.appcompat:appcompat:1.6.1")
                }
            """.trimIndent().toByteArray(),
            "app/src/main/AndroidManifest.xml" to """
                <?xml version="1.0" encoding="utf-8"?>
                <manifest xmlns:android="http://schemas.android.com/apk/res/android">
                    <application
                        android:label="@string/app_name"
                        android:theme="@style/Theme.AppCompat.Light.NoActionBar">
                        <activity android:name=".MainActivity" android:exported="true">
                            <intent-filter>
                                <action android:name="android.intent.action.MAIN" />
                                <category android:name="android.intent.category.LAUNCHER" />
                            </intent-filter>
                        </activity>
                    </application>
                </manifest>
            """.trimIndent().toByteArray(),
            "app/src/main/res/values/strings.xml" to """
                <resources>
                    <string name="app_name">AppCompatVbDemo</string>
                    <string name="greeting">Hello ViewBinding + AppCompat</string>
                </resources>
            """.trimIndent().toByteArray(),
            "app/src/main/res/layout/activity_main.xml" to """
                <?xml version="1.0" encoding="utf-8"?>
                <LinearLayout xmlns:android="http://schemas.android.com/apk/res/android"
                    android:layout_width="match_parent"
                    android:layout_height="match_parent"
                    android:orientation="vertical"
                    android:padding="16dp">
                    <TextView
                        android:id="@+id/titleView"
                        android:layout_width="wrap_content"
                        android:layout_height="wrap_content"
                        android:text="@string/greeting" />
                </LinearLayout>
            """.trimIndent().toByteArray(),
            "app/src/main/java/com/demo/appcompatvb/MainActivity.kt" to """
                package com.demo.appcompatvb

                import android.os.Bundle
                import androidx.appcompat.app.AppCompatActivity
                import com.demo.appcompatvb.databinding.ActivityMainBinding

                class MainActivity : AppCompatActivity() {
                    override fun onCreate(savedInstanceState: Bundle?) {
                        super.onCreate(savedInstanceState)
                        val binding = ActivityMainBinding.inflate(layoutInflater)
                        setContentView(binding.root)
                        binding.titleView.text = getString(R.string.greeting)
                    }
                }
            """.trimIndent().toByteArray()
        )

        val inputZip = File(context.cacheDir, "AppCompatVbDemo.zip").apply { writeBytes(projectZipBytes) }
        try {
            val artifacts = runFullBuildAndVerify("AppCompatVbDemo.zip", inputZip)
            assertTrue(
                "AppCompatVbDemo Debug APK classes*.dex missing ActivityMainBinding",
                dexContainsToken(artifacts.debugApk, "ActivityMainBinding")
            )
        } finally {
            inputZip.delete()
        }
    }

    private data class VerifiedArtifacts(
        val debugApk: File,
        val releaseApk: File,
        val releaseAab: File
    )

    private fun locateTestResourceZip(name: String): File {
        val candidates = listOf(
            File("src/test/resources/$name"),
            File("app/src/test/resources/$name")
        )
        candidates.firstOrNull { it.isFile }?.let { return it }
        val url = javaClass.classLoader?.getResource(name)
            ?: error("Test resource zip not found: $name")
        return File(url.toURI())
    }

    private suspend fun runFullBuildAndVerify(label: String, inputZip: File): VerifiedArtifacts {
        val jniCandidates = listOf(
            File("src/main/jniLibs/x86_64"),
            File("app/src/main/jniLibs/x86_64")
        )
        val x86JniDir = jniCandidates.firstOrNull { File(it, "libaapt2.so").isFile }
            ?: error("Test precondition missing: x86_64/libaapt2.so not found")

        val signingMgr = LocalSigningKeyManager()
        val toolchainMgr = LocalToolchainManager(
            context = context,
            signingKeyManager = signingMgr,
            nativeLibDirOverride = x86JniDir
        )
        toolchainMgr.toolchainRootDir.deleteRecursively()

        val previousAbis = android.os.Build.SUPPORTED_ABIS
        org.robolectric.util.ReflectionHelpers.setStaticField(
            android.os.Build::class.java,
            "SUPPORTED_ABIS",
            arrayOf("x86_64", "arm64-v8a")
        )
        try {
            val engine = LocalBuildEngine(
                context = context,
                signingKeyManager = signingMgr,
                toolchainManager = toolchainMgr
            )
            engine.runBuild(
                SelectedZipInfo(
                    uriString = Uri.fromFile(inputZip).toString(),
                    displayName = inputZip.name,
                    sizeBytes = inputZip.length()
                )
            )
            val snap = engine.snapshot.value
            val logs = snap.logs.joinToString("\n")
            assertTrue(
                "[$label] Expected Succeeded but got ${snap.statusState}\nLogs:\n$logs",
                snap.statusState is BuildStatusState.Succeeded
            )

            assertEquals("[$label] Expected 11 stages", 11, snap.stages.size)
            snap.stages.forEach { st ->
                assertEquals("[$label] Stage ${st.stage} must be DONE", StageStatus.DONE, st.status)
            }

            val result = (snap.statusState as BuildStatusState.Succeeded).result
            val verifier = ArtifactVerifier()
            val signer = LocalApkSigner()

            val debugFile = File(requireNotNull(result.debugApk) { "[$label] debugApk missing" }.filePath)
            val releaseFile = File(requireNotNull(result.releaseApk) { "[$label] releaseApk missing" }.filePath)
            val aabFile = File(requireNotNull(result.releaseAab) { "[$label] releaseAab missing" }.filePath)

            verifyApkArtifact("$label Debug APK", debugFile, verifier, signer)
            verifyApkArtifact("$label Release APK", releaseFile, verifier, signer)
            verifyAabArtifact("$label Release AAB", aabFile, verifier)

            return VerifiedArtifacts(
                debugApk = debugFile,
                releaseApk = releaseFile,
                releaseAab = aabFile
            )
        } finally {
            org.robolectric.util.ReflectionHelpers.setStaticField(
                android.os.Build::class.java,
                "SUPPORTED_ABIS",
                previousAbis
            )
            toolchainMgr.toolchainRootDir.deleteRecursively()
        }
    }

    private fun verifyApkArtifact(
        label: String,
        apkFile: File,
        verifier: ArtifactVerifier,
        signer: LocalApkSigner
    ) {
        assertTrue("[$label] file missing: ${apkFile.absolutePath}", apkFile.isFile && apkFile.length() > 1024L)
        val structCheck = verifier.verifyApk(apkFile)
        assertTrue("[$label] structural verify failed: ${structCheck.reason}", structCheck.isValid)

        val entries = readZipEntries(apkFile)
        assertTrue("[$label] missing classes.dex (entries=${entries.take(15)})", entries.contains("classes.dex"))
        assertTrue("[$label] missing resources.arsc (entries=${entries.take(15)})", entries.contains("resources.arsc"))
        assertTrue("[$label] missing AndroidManifest.xml (entries=${entries.take(15)})", entries.contains("AndroidManifest.xml"))

        val sigCheck = signer.verifySignedApk(apkFile)
        assertTrue("[$label] signature verify failed: ${sigCheck.errors}", sigCheck.verified)
        assertTrue(
            "[$label] expected v2 and v3 signatures, got: ${sigCheck.schemeSummary}",
            sigCheck.schemeSummary.contains("v2") && sigCheck.schemeSummary.contains("v3")
        )
        assertNotNull("[$label] signerSha256 missing", sigCheck.signerSha256)

        println(
            "VERIFIED [$label]: file=${apkFile.name}, bytes=${apkFile.length()}, " +
                "dexCount=${structCheck.dexCount}, has=[classes.dex, resources.arsc, AndroidManifest.xml], " +
                "sig=${sigCheck.schemeSummary}, sha256=${sigCheck.signerSha256}"
        )
    }

    private fun verifyAabArtifact(
        label: String,
        aabFile: File,
        verifier: ArtifactVerifier
    ) {
        assertTrue("[$label] file missing: ${aabFile.absolutePath}", aabFile.isFile && aabFile.length() > 1024L)
        val structCheck = verifier.verifyAab(aabFile)
        assertTrue("[$label] AAB structural verify failed: ${structCheck.reason}", structCheck.isValid)

        val entries = readZipEntries(aabFile)
        assertTrue("[$label] missing BundleConfig.pb", entries.contains("BundleConfig.pb"))
        assertTrue("[$label] missing base/manifest/AndroidManifest.xml", entries.contains("base/manifest/AndroidManifest.xml"))
        assertTrue("[$label] missing base/resources.pb", entries.contains("base/resources.pb"))
        assertTrue("[$label] missing base/dex/classes.dex", entries.contains("base/dex/classes.dex"))
        assertTrue("[$label] missing META-INF/MANIFEST.MF", entries.any { it.equals("META-INF/MANIFEST.MF", ignoreCase = true) })
        assertTrue("[$label] missing .SF", entries.any { it.uppercase().startsWith("META-INF/") && it.uppercase().endsWith(".SF") })
        assertTrue("[$label] missing .RSA/.EC/.DSA", entries.any {
            val u = it.uppercase()
            u.startsWith("META-INF/") && (u.endsWith(".RSA") || u.endsWith(".EC") || u.endsWith(".DSA"))
        })

        // Verify PKCS#7 signature cryptographically with host JDK jarsigner if available.
        val jarsignerBin = File(System.getProperty("java.home"), "bin/jarsigner").takeIf { it.isFile && it.canExecute() }
        val jarsignerStatus = if (jarsignerBin != null) {
            val proc = ProcessBuilder(jarsignerBin.absolutePath, "-verify", aabFile.absolutePath)
                .redirectErrorStream(true)
                .start()
            val out = proc.inputStream.bufferedReader().readText().trim()
            val exit = proc.waitFor()
            assertEquals("[$label] jarsigner -verify failed (exit=$exit): $out", 0, exit)
            assertTrue("[$label] jarsigner output did not report verified: $out", out.contains("jar verified", ignoreCase = true))
            "jarsigner_exit=$exit (${out.lineSequence().firstOrNull().orEmpty()})"
        } else {
            "jarsigner_unavailable"
        }

        println(
            "VERIFIED [$label]: file=${aabFile.name}, bytes=${aabFile.length()}, " +
                "dexCount=${structCheck.dexCount}, $jarsignerStatus"
        )
    }

    private fun readZipEntries(file: File): Set<String> = ZipFile(file).use { zf ->
        zf.entries().asSequence().map { it.name }.toSet()
    }

    private fun readZipEntryText(file: File, entryName: String): String = ZipFile(file).use { zf ->
        val entry = zf.getEntry(entryName) ?: error("Entry $entryName missing from ${file.name}")
        zf.getInputStream(entry).bufferedReader(StandardCharsets.UTF_8).readText()
    }

    private fun dexContainsToken(apkFile: File, token: String): Boolean {
        return ZipFile(apkFile).use { zf ->
            zf.entries().asSequence()
                .filter { it.name.matches(Regex("classes\\d*\\.dex")) }
                .any { entry ->
                    val bytes = zf.getInputStream(entry).readBytes()
                    String(bytes, StandardCharsets.ISO_8859_1).contains(token)
                }
        }
    }

    private fun createZipBytes(vararg entries: Pair<String, ByteArray>): ByteArray {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            for ((name, content) in entries) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(content)
                zos.closeEntry()
            }
        }
        return baos.toByteArray()
    }
}
