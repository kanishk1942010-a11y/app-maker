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
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/**
 * Step 5 end-to-end verification for Stages 8-11 (DEX, APK/AAB packaging, signing, verification)
 * covering both a zero-dependency Java-only project (JavaTestApp) and sample-kotlin-app.zip.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Stage8To11EndToEndRobolectricTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test
    fun `java test app with zero dependencies builds debug apk release apk and release aab`() = runBlocking {
        val projectZipBytes = createZipBytes(
            "settings.gradle" to """
                rootProject.name = "JavaTestApp"
                include ':app'
            """.trimIndent().toByteArray(),
            "build.gradle" to """
                buildscript {
                    repositories { google(); mavenCentral() }
                }
            """.trimIndent().toByteArray(),
            "app/build.gradle" to """
                apply plugin: 'com.android.application'
                android {
                    namespace "com.demo.javatestapp"
                    compileSdk 35
                    defaultConfig {
                        applicationId "com.demo.javatestapp"
                        minSdk 26
                        targetSdk 35
                        versionCode 1
                        versionName "1.0"
                    }
                }
                dependencies {
                }
            """.trimIndent().toByteArray(),
            "app/src/main/AndroidManifest.xml" to """
                <?xml version="1.0" encoding="utf-8"?>
                <manifest xmlns:android="http://schemas.android.com/apk/res/android">
                    <application android:label="@string/app_name">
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
                    <string name="app_name">JavaTestApp</string>
                    <string name="hello_msg">Hello from JavaTestApp</string>
                </resources>
            """.trimIndent().toByteArray(),
            "app/src/main/res/layout/activity_main.xml" to """
                <?xml version="1.0" encoding="utf-8"?>
                <LinearLayout xmlns:android="http://schemas.android.com/apk/res/android"
                    android:layout_width="match_parent"
                    android:layout_height="match_parent"
                    android:orientation="vertical">
                    <TextView
                        android:id="@+id/statusText"
                        android:layout_width="wrap_content"
                        android:layout_height="wrap_content"
                        android:text="@string/hello_msg" />
                </LinearLayout>
            """.trimIndent().toByteArray(),
            "app/src/main/java/com/demo/javatestapp/MainActivity.java" to """
                package com.demo.javatestapp;

                import android.app.Activity;
                import android.os.Bundle;
                import android.widget.TextView;

                public class MainActivity extends Activity {
                    @Override
                    protected void onCreate(Bundle savedInstanceState) {
                        super.onCreate(savedInstanceState);
                        setContentView(R.layout.activity_main);
                        TextView tv = findViewById(R.id.statusText);
                        tv.setText(getString(R.string.hello_msg) + " v" + BuildConfig.VERSION_NAME);
                    }
                }
            """.trimIndent().toByteArray()
        )

        val inputZip = File(context.cacheDir, "JavaTestApp.zip").apply { writeBytes(projectZipBytes) }
        try {
            runFullBuildAndVerify("JavaTestApp", inputZip)
        } finally {
            inputZip.delete()
        }
    }

    @Test
    fun `sample kotlin app zip builds debug apk release apk and release aab with verified signatures`() = runBlocking {
        val sampleZipFile = listOf(
            File("../sample-kotlin-app.zip"),
            File("sample-kotlin-app.zip")
        ).firstOrNull { it.isFile } ?: error("sample-kotlin-app.zip not found")

        runFullBuildAndVerify("sample-kotlin-app.zip", sampleZipFile)
    }

    private suspend fun runFullBuildAndVerify(label: String, inputZip: File) {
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

        val entries = ZipFile(apkFile).use { zf ->
            zf.entries().asSequence().map { it.name }.toSet()
        }
        assertTrue("[$label] missing classes.dex (entries=${entries.take(15)})", entries.contains("classes.dex"))
        assertTrue("[$label] missing resources.arsc (entries=${entries.take(15)})", entries.contains("resources.arsc"))
        assertTrue("[$label] missing AndroidManifest.xml (entries=${entries.take(15)})", entries.contains("AndroidManifest.xml"))

        val sigCheck = signer.verifySignedApk(apkFile)
        assertTrue("[$label] signature verify failed: ${sigCheck.errors}", sigCheck.verified)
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

        val entries = ZipFile(aabFile).use { zf ->
            zf.entries().asSequence().map { it.name }.toSet()
        }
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
