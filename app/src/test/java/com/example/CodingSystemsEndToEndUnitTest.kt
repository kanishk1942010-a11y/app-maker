package com.example

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.example.engine.build.BuildPreflight
import com.example.engine.build.LocalBuildEngine
import com.example.engine.gradle.ArtifactVerifier
import com.example.engine.signing.LocalApkSigner
import com.example.engine.universal.CodingRuntimeTemplates
import com.example.engine.universal.MiniPythonSources
import com.example.engine.universal.ProjectAutoMigrator
import com.example.engine.universal.UniversalInputDetector
import com.example.model.BuildOptions
import com.example.model.BuildStatusState
import com.example.model.DetectedProjectInfo
import com.example.model.ProjectType
import com.example.model.SelectedZipInfo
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
import java.io.File
import java.net.URLClassLoader
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import javax.tools.ToolProvider

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class CodingSystemsEndToEndUnitTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val verifier = ArtifactVerifier()
    private val signer = LocalApkSigner()

    private fun createTempZip(name: String, vararg entries: Pair<String, ByteArray>): File {
        val out = File(context.cacheDir, "cs_${System.nanoTime()}_$name")
        ZipOutputStream(out.outputStream()).use { zos ->
            for ((path, bytes) in entries) {
                zos.putNextEntry(ZipEntry(path))
                zos.write(bytes)
                zos.closeEntry()
            }
        }
        return out
    }

    private fun buildEndToEnd(displayName: String, inputFile: File): BuildStatusState.Succeeded {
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
                engine.runBuild(
                    selected,
                    BuildOptions(buildDebugApk = true, buildReleaseApk = false, buildReleaseAab = false),
                    allowOnlineDownload = false
                )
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
                is BuildStatusState.Failed -> "${state.stage}: ${state.headline} -> ${state.errorMessage}\n${state.fullLogText.takeLast(2500)}"
                is BuildStatusState.Blocked -> "BLOCKED ${state.stage}: ${state.headline} -> ${state.explanation}"
                is BuildStatusState.NeedsInternet -> "NEEDS_INTERNET: ${state.missingCoordinates}"
                else -> state.toString()
            }
            throw AssertionError("Build failed for '$displayName': $detail")
        }
        val apkArtifact = state.result.primaryApk
        assertNotNull("Expected a signed APK for $displayName", apkArtifact)
        val apkFile = File(apkArtifact!!.filePath)
        assertTrue("APK missing for $displayName", apkFile.isFile)
        val check = verifier.verifyApk(apkFile)
        assertTrue("ArtifactVerifier failed for $displayName: ${check.reason}", check.isValid)
        val sig = signer.verifySignedApk(apkFile)
        assertTrue("apksig failed for $displayName: ${sig.errors}", sig.verified)
        return state
    }

    @Test
    fun `detector classifies python js ts jsx sql md csv json and css-js zip`() {
        val py = File(context.cacheDir, "cs_app.py").apply { writeText("print('hi')") }
        assertEquals(UniversalInputKind.PYTHON_APP, UniversalInputDetector.detectFromFile(py, "app.py").summary.kind)

        val js = File(context.cacheDir, "cs_app.js").apply { writeText("console.log(1)") }
        assertEquals(UniversalInputKind.JS_TS_APP, UniversalInputDetector.detectFromFile(js, "app.js").summary.kind)

        val ts = File(context.cacheDir, "cs_app.ts").apply { writeText("const x: number = 1;") }
        assertEquals(UniversalInputKind.JS_TS_APP, UniversalInputDetector.detectFromFile(ts, "app.ts").summary.kind)

        val jsx = File(context.cacheDir, "cs_app.jsx").apply { writeText("const App = () => <div>Hi</div>;") }
        assertEquals(UniversalInputKind.JS_TS_APP, UniversalInputDetector.detectFromFile(jsx, "app.jsx").summary.kind)

        val sql = File(context.cacheDir, "cs_db.sql").apply { writeText("CREATE TABLE t(id INT);") }
        assertEquals(UniversalInputKind.SQL_DATABASE_APP, UniversalInputDetector.detectFromFile(sql, "db.sql").summary.kind)

        val md = File(context.cacheDir, "cs_doc.md").apply { writeText("# Heading") }
        assertEquals(UniversalInputKind.MARKDOWN_APP, UniversalInputDetector.detectFromFile(md, "doc.md").summary.kind)

        val csv = File(context.cacheDir, "cs_rows.csv").apply { writeText("a,b\n1,2") }
        assertEquals(UniversalInputKind.DATA_EXPLORER_APP, UniversalInputDetector.detectFromFile(csv, "rows.csv").summary.kind)

        val json = File(context.cacheDir, "cs_cfg.json").apply { writeText("""{"k":1}""") }
        assertEquals(UniversalInputKind.DATA_EXPLORER_APP, UniversalInputDetector.detectFromFile(json, "cfg.json").summary.kind)

        val webNoHtml = createTempZip(
            "no_html_web.zip",
            "style.css" to "body { color: red; }".toByteArray(),
            "app.js" to "console.log('auto linked');".toByteArray()
        )
        assertEquals(UniversalInputKind.WEB_ARCHIVE_ZIP, UniversalInputDetector.detectFromFile(webNoHtml, "no_html_web.zip").summary.kind)

        val pyZip = createTempZip(
            "py_proj.zip",
            "main.py" to "from helper import hi\nprint(hi())".toByteArray(),
            "helper.py" to "def hi():\n    return 'ok'".toByteArray()
        )
        assertEquals(UniversalInputKind.PYTHON_APP, UniversalInputDetector.detectFromFile(pyZip, "py_proj.zip").summary.kind)
    }

    @Test
    fun `mini python engine compiles cleanly and executes real python code and reports missing pypi modules honestly`() {
        val workDir = File(context.cacheDir, "cs_py_jvm_${System.nanoTime()}").apply { mkdirs() }
        val pkgDir = File(workDir, "com/test/py").apply { mkdirs() }
        val javaFile = File(pkgDir, "MiniPythonEngine.java")
        javaFile.writeText(MiniPythonSources.miniPythonEngineJava("com.test.py"))

        val javac = ToolProvider.getSystemJavaCompiler()
        assertNotNull("System javac required for direct MiniPythonEngine verification", javac)
        val rc = javac.run(null, null, null, "-d", workDir.absolutePath, javaFile.absolutePath)
        assertEquals("MiniPythonEngine.java failed to compile", 0, rc)

        URLClassLoader(arrayOf(workDir.toURI().toURL())).use { loader ->
            val engineCls = loader.loadClass("com.test.py.MiniPythonEngine")
            val ioCls = loader.loadClass("com.test.py.MiniPythonEngine\$IO")
            val outputs = mutableListOf<String>()
            val modules = mapOf("helper" to "def add_two(a, b):\n    return a + b\n")
            val ioProxy = java.lang.reflect.Proxy.newProxyInstance(
                loader,
                arrayOf(ioCls)
            ) { _, method, args ->
                when (method.name) {
                    "print" -> { outputs.add(args[0] as String); null }
                    "input" -> "Aarav"
                    "loadModule" -> modules[args[0] as String]
                    else -> null
                }
            }
            val instance = engineCls.getConstructor(ioCls).newInstance(ioProxy)
            val execMethod = engineCls.getMethod("exec", String::class.java)
            execMethod.invoke(
                instance,
                """
import math
from helper import add_two

def fact(n):
    if n <= 1:
        return 1
    return n * fact(n - 1)

print(f"fact5={fact(5)}")
print(f"sqrt16={int(math.sqrt(16))}")
print(f"sum={add_two(7, 8)}")
name = input("name?")
print(f"hi {name}")
                """.trimIndent()
            )
            val joined = outputs.joinToString("\n")
            assertTrue("Expected fact5=120 in:\n$joined", joined.contains("fact5=120"))
            assertTrue("Expected sqrt16=4 in:\n$joined", joined.contains("sqrt16=4"))
            assertTrue("Expected sum=15 in:\n$joined", joined.contains("sum=15"))
            assertTrue("Expected hi Aarav in:\n$joined", joined.contains("hi Aarav"))

            // Verify honest ModuleNotFoundError for unsupported C/PyPI package
            val errInstance = engineCls.getConstructor(ioCls).newInstance(ioProxy)
            val thrown = try {
                execMethod.invoke(errInstance, "import numpy")
                null
            } catch (e: java.lang.reflect.InvocationTargetException) {
                e.targetException
            }
            assertNotNull("Expected ModuleNotFoundError for numpy", thrown)
            assertTrue(
                "Expected honest error mentioning numpy, got: ${thrown?.message}",
                thrown?.message?.contains("numpy", ignoreCase = true) == true
            )
        }
        workDir.deleteRecursively()
    }

    @Test
    fun `all new coding runtimes build real signed apks end to end`() {
        // 1. Single Python script
        val py = File(context.cacheDir, "cs_calc.py").apply {
            writeText("print('fact(5)=', 120)\n")
        }
        val pyBuilt = buildEndToEnd("calc.py", py)
        ZipFile(File(pyBuilt.result.primaryApk!!.filePath)).use { zf ->
            assertNotNull(zf.getEntry("assets/py/calc.py"))
        }

        // 2. Multi-file Python ZIP
        val pyZip = createTempZip(
            "py_multi.zip",
            "main.py" to "from helper import msg\nprint(msg())".toByteArray(),
            "helper.py" to "def msg():\n    return 'multi-ok'".toByteArray()
        )
        val pyZipBuilt = buildEndToEnd("py_multi.zip", pyZip)
        ZipFile(File(pyZipBuilt.result.primaryApk!!.filePath)).use { zf ->
            assertNotNull(zf.getEntry("assets/py/main.py"))
            assertNotNull(zf.getEntry("assets/py/helper.py"))
        }

        // 3. JavaScript
        val js = File(context.cacheDir, "cs_script.js").apply {
            writeText("console.log('js ok', 2 + 3);")
        }
        buildEndToEnd("script.js", js)

        // 4. TypeScript
        val ts = File(context.cacheDir, "cs_script.ts").apply {
            writeText("const msg: string = 'ts ok'; console.log(msg);")
        }
        buildEndToEnd("script.ts", ts)

        // 5. React JSX
        val jsx = File(context.cacheDir, "cs_comp.jsx").apply {
            writeText("const name = 'JSX'; renderApp(<div>Hello {name}</div>);")
        }
        val jsxBuilt = buildEndToEnd("comp.jsx", jsx)
        ZipFile(File(jsxBuilt.result.primaryApk!!.filePath)).use { zf ->
            val html = zf.getInputStream(zf.getEntry("assets/www/index.html")).bufferedReader().readText()
            assertFalse("JSX template should not escape \${ in replacement", html.contains("\\\${'$'}{\$1}"))
        }

        // 6. CSS + JS ZIP with NO index.html (auto-linked)
        val webNoHtml = createTempZip(
            "css_js_only.zip",
            "style.css" to "body { background: #111; color: #fff; }".toByteArray(),
            "app.js" to "document.getElementById('app').textContent = 'Linked OK';".toByteArray()
        )
        val linkedBuilt = buildEndToEnd("css_js_only.zip", webNoHtml)
        ZipFile(File(linkedBuilt.result.primaryApk!!.filePath)).use { zf ->
            val htmlEntry = zf.getEntry("assets/www/index.html")
            assertNotNull("Expected auto-generated assets/www/index.html", htmlEntry)
            val html = zf.getInputStream(htmlEntry).bufferedReader().readText()
            assertTrue(html.contains("style.css"))
            assertTrue(html.contains("app.js"))
        }

        // 7. SQLite SQL
        val sql = File(context.cacheDir, "cs_items.sql").apply {
            writeText("CREATE TABLE items(id INT, name TEXT);\nINSERT INTO items VALUES(1, 'APK');\nSELECT * FROM items;")
        }
        val sqlBuilt = buildEndToEnd("items.sql", sql)
        ZipFile(File(sqlBuilt.result.primaryApk!!.filePath)).use { zf ->
            assertNotNull(zf.getEntry("assets/sql/items.sql"))
        }

        // 8. CSV Data Explorer
        val csv = File(context.cacheDir, "cs_people.csv").apply {
            writeText("Name,Score\nAarav,99\nPriya,98\n")
        }
        buildEndToEnd("people.csv", csv)

        // 9. JSON Data Explorer
        val json = File(context.cacheDir, "cs_config.json").apply {
            writeText("""{"app":"demo","ok":true}""")
        }
        buildEndToEnd("config.json", json)

        // 10. Rich Markdown WebView App
        val md = File(context.cacheDir, "cs_notes.md").apply {
            writeText("# Title\n\nHello **bold** and `code`.")
        }
        val mdBuilt = buildEndToEnd("notes.md", md)
        ZipFile(File(mdBuilt.result.primaryApk!!.filePath)).use { zf ->
            val html = zf.getInputStream(zf.getEntry("assets/www/index.html")).bufferedReader().readText()
            assertTrue(html.contains("<h1>Title</h1>"))
            assertTrue(html.contains("<strong>bold</strong>"))
        }
    }

    @Test
    fun `project auto migrator runs jetifier parcelize exported fixer and missing icon guard`() {
        val projDir = File(context.cacheDir, "cs_migrate_${System.nanoTime()}").apply { mkdirs() }
        val mainDir = File(projDir, "app/src/main").apply { mkdirs() }
        val ktFile = File(mainDir, "java/com/demo/User.kt").apply {
            parentFile?.mkdirs()
            writeText(
                """package com.demo

import android.support.v7.app.AppCompatActivity
import kotlinx.parcelize.Parcelize
import android.os.Parcelable

@Parcelize
data class User(
    val id: Int,
    val name: String,
    val active: Boolean,
    val tags: List<String>
) : Parcelable
""".trimIndent()
            )
        }
        val manifestFile = File(mainDir, "AndroidManifest.xml").apply {
            writeText(
                """<?xml version="1.0" encoding="utf-8"?>
<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="com.demo">
    <application android:icon="@mipmap/ic_launcher" android:label="@string/app_name">
        <activity android:name=".MainActivity">
            <intent-filter>
                <action android:name="android.intent.action.MAIN" />
                <category android:name="android.intent.category.LAUNCHER" />
            </intent-filter>
        </activity>
    </application>
</manifest>"""
            )
        }
        File(mainDir, "res/values").mkdirs()
        File(mainDir, "res/values/strings.xml").writeText("<resources><string name=\"app_name\">Demo</string></resources>")

        val report = ProjectAutoMigrator.migrateProject(projDir)
        assertEquals(1, report.jetifiedFiles)
        assertEquals(1, report.parcelizedClasses)
        assertTrue(report.allParcelizeResolved)
        assertEquals(1, report.exportedAttributesAdded)
        assertTrue(report.generatedMissingIcon)

        val migratedKt = ktFile.readText()
        assertTrue(migratedKt.contains("androidx.appcompat.app.AppCompatActivity"))
        assertFalse(migratedKt.contains("@Parcelize"))
        assertTrue(migratedKt.contains("override fun writeToParcel"))
        assertTrue(migratedKt.contains("companion object CREATOR"))

        val migratedManifest = manifestFile.readText()
        assertTrue(migratedManifest.contains("""android:exported="true""""))
        assertTrue(File(mainDir, "res/mipmap-xxxhdpi/ic_launcher.png").isFile)

        // BuildPreflight should now warn (not block) on productFlavors
        val info = DetectedProjectInfo(
            projectType = ProjectType.KOTLIN_ANDROID_GRADLE,
            projectRootPath = projDir.absolutePath,
            appModuleName = "app",
            applicationId = "com.demo",
            namespace = "com.demo",
            minSdk = 24,
            targetSdk = 35,
            compileSdk = 35,
            versionName = "1.0",
            versionCode = 1,
            kotlinFileCount = 1,
            javaFileCount = 0,
            xmlResourceCount = 2,
            localLibCount = 0,
            gradleWrapperVersion = null,
            agpVersion = null,
            kotlinPluginVersion = null,
            usesCompose = false,
            modules = listOf(":app"),
            declaredDependencies = emptyList(),
            manifestPermissions = emptyList(),
            warnings = emptyList(),
            productFlavors = listOf("free", "pro")
        )
        val issues = BuildPreflight.checkFlavorsAndTasks(info)
        assertEquals(1, issues.size)
        assertEquals(BuildPreflight.Severity.WARN, issues.first().severity)

        // Verify markdown HTML helper
        val html = CodingRuntimeTemplates.markdownToHtml("Docs", "# Hi\n- item", darkDefault = true)
        assertTrue(html.contains("<h1>Hi</h1>"))
        assertTrue(html.contains("<li>item</li>"))

        projDir.deleteRecursively()
    }
}
