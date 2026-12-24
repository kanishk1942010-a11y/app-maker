package com.example

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.example.engine.build.BuildHistoryStore
import com.example.engine.build.LocalBuildEngine
import com.example.engine.gradle.ArtifactVerifier
import com.example.engine.signing.LocalApkSigner
import com.example.engine.universal.AndroidIconGenerator
import com.example.engine.universal.UniversalInputDetector
import com.example.model.BuildHistoryEntry
import com.example.model.BuildOptions
import com.example.model.BuildStatusState
import com.example.model.SelectedZipInfo
import com.example.model.UniversalAppConfig
import com.example.model.UniversalInputKind
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class UniversalInputAndTemplatesUnitTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val verifier = ArtifactVerifier()
    private val signer = LocalApkSigner()

    private fun createTempZip(name: String, vararg entries: Pair<String, ByteArray>): File {
        val out = File(context.cacheDir, "ut_${System.nanoTime()}_$name")
        ZipOutputStream(out.outputStream()).use { zos ->
            for ((path, bytes) in entries) {
                zos.putNextEntry(ZipEntry(path))
                zos.write(bytes)
                zos.closeEntry()
            }
        }
        return out
    }

    private fun buildEndToEnd(displayName: String, inputFile: File, options: BuildOptions = BuildOptions()): BuildStatusState.Succeeded {
        val x86JniDir = listOf(
            File("src/main/jniLibs/x86_64"),
            File("app/src/main/jniLibs/x86_64")
        ).firstOrNull { File(it, "libaapt2.so").isFile }
            ?: error("Test precondition missing: x86_64/libaapt2.so not found")

        val signingMgr = com.example.engine.signing.LocalSigningKeyManager()
        val toolchainMgr = com.example.engine.toolchain.LocalToolchainManager(
            context = context,
            signingKeyManager = signingMgr,
            nativeLibDirOverride = x86JniDir
        )
        val previousAbis = android.os.Build.SUPPORTED_ABIS
        org.robolectric.util.ReflectionHelpers.setStaticField(
            android.os.Build::class.java,
            "SUPPORTED_ABIS",
            arrayOf("x86_64", "arm64-v8a")
        )
        val state = try {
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
                engine.runBuild(selected, options, allowOnlineDownload = false)
            }
            engine.snapshot.value.statusState
        } finally {
            org.robolectric.util.ReflectionHelpers.setStaticField(
                android.os.Build::class.java,
                "SUPPORTED_ABIS",
                previousAbis
            )
        }
        if (state !is BuildStatusState.Succeeded) {
            val detail = when (state) {
                is BuildStatusState.Failed -> "${state.stage}: ${state.headline} -> ${state.errorMessage}\n${state.fullLogText.takeLast(2000)}"
                is BuildStatusState.Blocked -> "BLOCKED ${state.stage}: ${state.headline} -> ${state.explanation}"
                is BuildStatusState.NeedsInternet -> "NEEDS_INTERNET: ${state.missingCoordinates}"
                else -> state.toString()
            }
            throw AssertionError("Build failed for '$displayName': $detail")
        }
        val apkArtifact = state.result.primaryApk
        assertNotNull("Expected a signed APK for $displayName", apkArtifact)
        val apkFile = File(apkArtifact!!.filePath)
        assertTrue("APK file missing for $displayName: $apkFile", apkFile.isFile)
        val check = verifier.verifyApk(apkFile)
        assertTrue("ArtifactVerifier failed for $displayName: ${check.reason}", check.isValid)
        val sig = signer.verifySignedApk(apkFile)
        assertTrue("apksig verify failed for $displayName: ${sig.errors}", sig.verified)
        return state
    }

    @Test
    fun `universal detector classifies every input file type accurately`() {
        val webZip = createTempZip(
            "react_dist.zip",
            "dist/index.html" to "<html><head><title>Demo PWA</title></head><body>Hi</body></html>".toByteArray(),
            "dist/manifest.json" to """{"name":"My PWA App","short_name":"PWA"}""".toByteArray()
        )
        val webRes = UniversalInputDetector.detectFromFile(webZip, "react_dist.zip")
        assertEquals(UniversalInputKind.WEB_ARCHIVE_ZIP, webRes.summary.kind)
        assertEquals("My PWA App", webRes.summary.suggestedAppName)

        val htmlFile = File(context.cacheDir, "ut_game.html").apply {
            writeText("<!doctype html><html><head><title>Star Game</title></head><body>Play</body></html>")
        }
        assertEquals(UniversalInputKind.SINGLE_HTML, UniversalInputDetector.detectFromFile(htmlFile, "game.html").summary.kind)

        val ktMain = File(context.cacheDir, "ut_Hello.kt").apply {
            writeText("fun main() { println(\"Hello\") }")
        }
        val ktRes = UniversalInputDetector.detectFromFile(ktMain, "Hello.kt")
        assertEquals(UniversalInputKind.SINGLE_KOTLIN_OR_JAVA, ktRes.summary.kind)
        assertTrue(ktRes.codeInfo?.hasMainFunction == true)

        val pdfFile = File(context.cacheDir, "ut_doc.pdf").apply {
            writeBytes("%PDF-1.4\n1 0 obj\n<<>>\nendobj\n".toByteArray())
        }
        assertEquals(UniversalInputKind.PDF_DOCUMENT, UniversalInputDetector.detectFromFile(pdfFile, "doc.pdf").summary.kind)

        val txtFile = File(context.cacheDir, "ut_notes.md").apply {
            writeText("# Hello Notes\nContent line.")
        }
        assertEquals(UniversalInputKind.MARKDOWN_APP, UniversalInputDetector.detectFromFile(txtFile, "notes.md").summary.kind)

        val pngBytes = AndroidIconGenerator.createSolidPngFallback(32, 0x10, 0x80, 0xFF)
        val pngFile = File(context.cacheDir, "ut_pic.png").apply { writeBytes(pngBytes) }
        assertEquals(UniversalInputKind.IMAGE_MEDIA, UniversalInputDetector.detectFromFile(pngFile, "pic.png").summary.kind)

        val genericBin = File(context.cacheDir, "ut_payload.bin").apply { writeBytes(byteArrayOf(0x00, 0x01, 0x02, 0x7F)) }
        assertEquals(UniversalInputKind.GENERIC_ANY_FILE, UniversalInputDetector.detectFromFile(genericBin, "payload.bin").summary.kind)
    }

    @Test
    fun `icon generator creates valid multi-density launcher pngs and adaptive xml`() {
        val resDir = File(context.cacheDir, "ut_icons_${System.nanoTime()}").apply { mkdirs() }
        AndroidIconGenerator.generateLauncherIcons(resDir, "Cool App", sourceImageBytes = null)
        for (folder in listOf("mipmap-mdpi", "mipmap-hdpi", "mipmap-xhdpi", "mipmap-xxhdpi", "mipmap-xxxhdpi")) {
            val f = File(resDir, "$folder/ic_launcher.png")
            assertTrue("Missing $folder/ic_launcher.png", f.isFile && f.length() > 100L)
            val bytes = f.readBytes()
            assertEquals(0x89.toByte(), bytes[0])
            assertEquals(0x50.toByte(), bytes[1])
            assertEquals(0x4E.toByte(), bytes[2])
            assertEquals(0x47.toByte(), bytes[3])
        }
        assertTrue(File(resDir, "mipmap-anydpi-v26/ic_launcher.xml").isFile)
        resDir.deleteRecursively()
    }

    @Test
    fun `build history store persists records and deletes cleanly`() {
        val file = File(context.cacheDir, "ut_history_${System.nanoTime()}.json")
        val store = BuildHistoryStore(file, maxEntries = 3)
        store.record(BuildHistoryEntry("j1", "App One", "com.a.one", "WEB APP", "one.zip", "/p/1.apk", "1.apk", "Release APK", 100L, "abc", 10L, "/out/1"))
        store.record(BuildHistoryEntry("j2", "App Two", "com.a.two", "PDF APP", "two.pdf", "/p/2.apk", "2.apk", "Debug APK", 200L, "def", 20L, "/out/2"))
        assertEquals(2, store.loadAll().size)
        assertEquals("j2", store.loadAll().first().jobId)
        store.remove("j2", deleteOutputFolder = false)
        assertEquals(1, store.loadAll().size)
        store.clearAll()
        assertFalse(file.exists())
    }

    @Test
    fun `web html5 archive builds real signed native webview apk and can be re-signed`() {
        val webZip = createTempZip(
            "demo_webapp.zip",
            "index.html" to "<!doctype html><html><head><title>My Web App</title></head><body><h1>Hello Native WebView</h1></body></html>".toByteArray(),
            "app.js" to "console.log('ready');".toByteArray()
        )
        val built = buildEndToEnd(
            "demo_webapp.zip",
            webZip,
            BuildOptions(
                buildDebugApk = true,
                buildReleaseApk = true,
                buildReleaseAab = false,
                universalAppConfig = UniversalAppConfig(appName = "My Web App", packageName = "com.zip2apk.test.webapp")
            )
        )
        val debugApk = File(built.result.debugApk!!.filePath)
        val entries = ZipFile(debugApk).use { zf -> zf.entries().asSequence().map { it.name }.toSet() }
        assertTrue("Missing assets/www/index.html", "assets/www/index.html" in entries)
        assertTrue("Missing assets/www/app.js", "assets/www/app.js" in entries)

        // Now feed that REAL signed APK back into the APK Re-Signer pipeline!
        val resigned = buildEndToEnd(
            "rebrand_app.apk",
            debugApk,
            BuildOptions(buildDebugApk = false, buildReleaseApk = true, buildReleaseAab = false, reuseSavedSigningKey = false)
        )
        assertTrue(resigned.result.releaseApk!!.signatureVerified)
    }

    @Test
    fun `single html kotlin main java activity pdf text image and generic bin all build real signed apks`() {
        val opts = BuildOptions(buildDebugApk = true, buildReleaseApk = false, buildReleaseAab = false)

        // 1. Standalone HTML
        val html = File(context.cacheDir, "ut_landing.html").apply {
            writeText("<!doctype html><html><head><title>Quick Page</title></head><body>OK</body></html>")
        }
        buildEndToEnd("landing.html", html, opts)

        // 2. Single Java Activity
        val javaAct = File(context.cacheDir, "ut_MainActivity.java").apply {
            writeText(
                """package com.demo.singlejava;
import android.app.Activity;
import android.os.Bundle;
import android.widget.TextView;
public class MainActivity extends Activity {
    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        TextView tv = new TextView(this);
        tv.setText("Single Java Activity OK");
        setContentView(tv);
    }
}"""
            )
        }
        buildEndToEnd("MainActivity.java", javaAct, opts)

        // 3. Single Kotlin main() wrapped in native Console UI
        val ktMain = File(context.cacheDir, "ut_CalcMain.kt").apply {
            writeText("fun main() { println(2 + 2) }")
        }
        buildEndToEnd("CalcMain.kt", ktMain, opts)

        // 4. Text / Markdown reader
        val md = File(context.cacheDir, "ut_guide.md").apply {
            writeText("# Guide\nThis is readable inside a real native APK.")
        }
        buildEndToEnd("guide.md", md, opts)

        // 5. PDF document (native PdfRenderer)
        val pdf = File(context.cacheDir, "ut_sample.pdf").apply {
            writeBytes("%PDF-1.4\n1 0 obj << /Type /Catalog >> endobj\n%%EOF\n".toByteArray())
        }
        buildEndToEnd("sample.pdf", pdf, opts)

        // 6. Image file (native zoomable viewer)
        val img = File(context.cacheDir, "ut_banner.png").apply {
            writeBytes(AndroidIconGenerator.createSolidPngFallback(64, 0x22, 0xC5, 0x5E))
        }
        buildEndToEnd("banner.png", img, opts)

        // 7. Generic binary file (native File Vault)
        val bin = File(context.cacheDir, "ut_data.bin").apply {
            writeBytes(byteArrayOf(0x00, 0x42, 0x13, 0x37, 0x7F.toByte(), 0x01))
        }
        val vault = buildEndToEnd("data.bin", bin, opts)
        val vaultEntries = ZipFile(File(vault.result.debugApk!!.filePath)).use { zf ->
            zf.entries().asSequence().map { it.name }.toSet()
        }
        assertTrue("Missing assets/embedded/data.bin", "assets/embedded/data.bin" in vaultEntries)

        // 8. SVG graphic viewer
        val svg = File(context.cacheDir, "ut_icon.svg").apply {
            writeText("""<svg xmlns="http://www.w3.org/2000/svg" width="100" height="100"><circle cx="50" cy="50" r="40" fill="blue"/></svg>""")
        }
        buildEndToEnd("icon.svg", svg, opts)

        // 9. Audio media player
        val mp3 = File(context.cacheDir, "ut_track.mp3").apply {
            writeBytes("ID3".toByteArray() + ByteArray(64) { 0 })
        }
        buildEndToEnd("track.mp3", mp3, opts)

        // 10. Video media player
        val mp4 = File(context.cacheDir, "ut_clip.mp4").apply {
            writeBytes(byteArrayOf(0, 0, 0, 0x18) + "ftypmp42".toByteArray() + ByteArray(32) { 0 })
        }
        buildEndToEnd("clip.mp4", mp4, opts)

        // 11. Generic ZIP archive browser
        val miscZip = createTempZip("ut_files.zip", "notes/hello.txt" to "hello".toByteArray(), "docs/readme.md" to "# Hi".toByteArray())
        buildEndToEnd("files.zip", miscZip, opts)

        // 12. Source-only ZIP (no Gradle, no AndroidManifest.xml)
        val srcZip = createTempZip(
            "ut_src_only.zip",
            "MainActivity.java" to """package com.demo.srconly;
import android.app.Activity;
import android.os.Bundle;
public class MainActivity extends Activity {
    @Override protected void onCreate(Bundle b) { super.onCreate(b); }
}""".toByteArray()
        )
        buildEndToEnd("src_only.zip", srcZip, opts)
    }

    @Test
    fun `split apk bundle resigns all splits with matching certificate`() {
        val webZip = createTempZip(
            "split_seed.zip",
            "index.html" to "<html><body>Split Base</body></html>".toByteArray()
        )
        val seedBuild = buildEndToEnd(
            "split_seed.zip",
            webZip,
            BuildOptions(buildDebugApk = true, buildReleaseApk = false, buildReleaseAab = false)
        )
        val baseApkBytes = File(seedBuild.result.debugApk!!.filePath).readBytes()
        val bundleFile = createTempZip(
            "sample_bundle.apks",
            "base.apk" to baseApkBytes,
            "split_config.en.apk" to baseApkBytes
        )
        val resigned = buildEndToEnd(
            "sample_bundle.apks",
            bundleFile,
            BuildOptions(buildDebugApk = false, buildReleaseApk = true, buildReleaseAab = false, reuseSavedSigningKey = false)
        )
        assertTrue(resigned.result.releaseApk!!.signatureVerified)
    }
}
