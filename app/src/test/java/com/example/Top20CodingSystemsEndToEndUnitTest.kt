package com.example

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.example.engine.build.LocalBuildEngine
import com.example.engine.gradle.ArtifactVerifier
import com.example.engine.signing.LocalApkSigner
import com.example.engine.universal.AutoFixAndFallbackEngine
import com.example.engine.universal.CLikeRuntimeSources
import com.example.engine.universal.PolyglotCoreSources
import com.example.engine.universal.ScriptingRuntimeSources
import com.example.engine.universal.UniversalInputDetector
import com.example.model.BuildOptions
import com.example.model.BuildStatusState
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
class Top20CodingSystemsEndToEndUnitTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val verifier = ArtifactVerifier()
    private val signer = LocalApkSigner()

    private fun createTempZip(name: String, vararg entries: Pair<String, ByteArray>): File {
        val out = File(context.cacheDir, "t20_${System.nanoTime()}_$name")
        ZipOutputStream(out.outputStream()).use { zos ->
            for ((path, bytes) in entries) {
                zos.putNextEntry(ZipEntry(path))
                zos.write(bytes)
                zos.closeEntry()
            }
        }
        return out
    }

    private fun runBuildRaw(
        displayName: String,
        inputFile: File,
        options: BuildOptions = BuildOptions(buildDebugApk = true, buildReleaseApk = false, buildReleaseAab = false)
    ): BuildStatusState {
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
    }

    private fun buildAndVerifyApk(displayName: String, inputFile: File): BuildStatusState.Succeeded {
        val state = runBuildRaw(displayName, inputFile)
        if (state !is BuildStatusState.Succeeded) {
            val detail = when (state) {
                is BuildStatusState.Failed -> "${state.stage}: ${state.headline} -> ${state.errorMessage}\n${state.fullLogText.takeLast(2000)}"
                is BuildStatusState.Blocked -> "BLOCKED ${state.stage}: ${state.headline} -> ${state.explanation}"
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

    private fun compilePolyglotEngines(): Pair<File, URLClassLoader> {
        val workDir = File(context.cacheDir, "t20_jvm_${System.nanoTime()}").apply { mkdirs() }
        val pkgDir = File(workDir, "com/test/poly").apply { mkdirs() }
        val rtFile = File(pkgDir, "PolyglotRuntime.java").apply {
            writeText(PolyglotCoreSources.polyglotRuntimeJava("com.test.poly"))
        }
        val cLikeFile = File(pkgDir, "CLikeEngine.java").apply {
            writeText(CLikeRuntimeSources.cLikeEngineJava("com.test.poly"))
        }
        val scriptFile = File(pkgDir, "ScriptingEngine.java").apply {
            writeText(ScriptingRuntimeSources.scriptingEngineJava("com.test.poly"))
        }
        val javac = ToolProvider.getSystemJavaCompiler()
        assertNotNull("System javac required for polyglot engine verification", javac)
        val errBuf = java.io.ByteArrayOutputStream()
        val rc = javac.run(
            null, null, errBuf,
            "-source", "8", "-target", "8",
            "-d", workDir.absolutePath,
            rtFile.absolutePath, cLikeFile.absolutePath, scriptFile.absolutePath
        )
        assertEquals("Polyglot Java engines failed to compile (-source 8):\n${errBuf.toString("UTF-8")}", 0, rc)
        return workDir to URLClassLoader(arrayOf(workDir.toURI().toURL()))
    }

    private fun execEngine(loader: URLClassLoader, engineSimpleName: String, lang: String, source: String): String {
        val engineCls = loader.loadClass("com.test.poly.$engineSimpleName")
        val ioCls = loader.loadClass("com.test.poly.PolyglotRuntime\$IO")
        val sb = StringBuilder()
        val ioProxy = java.lang.reflect.Proxy.newProxyInstance(
            loader,
            arrayOf(ioCls)
        ) { _, method, args ->
            when (method.name) {
                "print" -> {
                    sb.append(args?.getOrNull(0)?.toString() ?: "")
                    null
                }
                "input" -> "Tester"
                "loadFile" -> null
                else -> null
            }
        }
        val ctor = engineCls.getConstructor(String::class.java, ioCls)
        val engine = ctor.newInstance(lang, ioProxy)
        val execMethod = engineCls.getMethod("exec", String::class.java)
        try {
            execMethod.invoke(engine, source)
        } catch (ite: java.lang.reflect.InvocationTargetException) {
            throw ite.cause ?: ite
        }
        return sb.toString()
    }

    @Test
    fun `detector classifies all 13 new top-20 language and css formats`() {
        val cases = listOf(
            "main.c" to UniversalInputKind.C_CPP_APP,
            "main.cpp" to UniversalInputKind.C_CPP_APP,
            "Program.cs" to UniversalInputKind.CSHARP_APP,
            "main.go" to UniversalInputKind.GO_APP,
            "main.rs" to UniversalInputKind.RUST_APP,
            "index.php" to UniversalInputKind.PHP_APP,
            "main.rb" to UniversalInputKind.RUBY_APP,
            "main.dart" to UniversalInputKind.DART_APP,
            "main.swift" to UniversalInputKind.SWIFT_APP,
            "main.lua" to UniversalInputKind.LUA_APP,
            "run.sh" to UniversalInputKind.SHELL_APP,
            "analysis.R" to UniversalInputKind.R_APP,
            "main.pl" to UniversalInputKind.PERL_APP,
            "styles.css" to UniversalInputKind.CSS_PREVIEW_APP
        )
        for ((name, expected) in cases) {
            val f = File(context.cacheDir, "det_$name").apply { writeText("// sample") }
            val actual = UniversalInputDetector.detectFromFile(f, name).summary.kind
            assertEquals("Misclassified $name", expected, actual)
        }
    }

    @Test
    fun `all 13 polyglot engines compile under java 8 and execute real programs honestly`() {
        val (workDir, loader) = compilePolyglotEngines()
        try {
            // C
            val cOut = execEngine(
                loader, "CLikeEngine", "c",
                """
                #include <stdio.h>
                int fact(int n) {
                    if (n <= 1) return 1;
                    return n * fact(n - 1);
                }
                int main() {
                    printf("fact5=%d\n", fact(5));
                    for (int i = 1; i <= 3; i++) {
                        printf("i=%d\n", i);
                    }
                    return 0;
                }
                """.trimIndent()
            )
            assertTrue("C output mismatch: $cOut", cOut.contains("fact5=120") && cOut.contains("i=3"))

            // C++
            val cppOut = execEngine(
                loader, "CLikeEngine", "cpp",
                """
                #include <iostream>
                using namespace std;
                int square(int x) { return x * x; }
                int main() {
                    cout << "sq7=" << square(7) << endl;
                    return 0;
                }
                """.trimIndent()
            )
            assertTrue("C++ output mismatch: $cppOut", cppOut.contains("sq7=49"))

            // C#
            val csOut = execEngine(
                loader, "CLikeEngine", "csharp",
                """
                using System;
                class Program {
                    static int Add(int a, int b) { return a + b; }
                    static void Main() {
                        string who = "APK";
                        Console.WriteLine($"hi-{who}");
                        Console.WriteLine("sum=" + Add(12, 30));
                    }
                }
                """.trimIndent()
            )
            assertTrue("C# output mismatch: $csOut", csOut.contains("hi-APK") && csOut.contains("sum=42"))

            // Go
            val goOut = execEngine(
                loader, "CLikeEngine", "go",
                """
                package main
                import "fmt"
                func fib(n int) int {
                    if n <= 1 { return n }
                    return fib(n-1) + fib(n-2)
                }
                func main() {
                    x := fib(7)
                    fmt.Printf("fib7=%d\n", x)
                }
                """.trimIndent()
            )
            assertTrue("Go output mismatch: $goOut", goOut.contains("fib7=13"))

            // Rust
            val rsOut = execEngine(
                loader, "CLikeEngine", "rust",
                """
                fn fact(n: i32) -> i32 {
                    if n <= 1 { return 1; }
                    return n * fact(n - 1);
                }
                fn main() {
                    let s = "Rust";
                    println!("lang={} fact4={}", s, fact(4));
                }
                """.trimIndent()
            )
            assertTrue("Rust output mismatch: $rsOut", rsOut.contains("lang=Rust fact4=24"))

            // Dart
            val dartOut = execEngine(
                loader, "CLikeEngine", "dart",
                """
                int doubleIt(int x) { return x * 2; }
                void main() {
                    var n = 6;
                    print("d=${'$'}{doubleIt(n)}");
                }
                """.trimIndent()
            )
            assertTrue("Dart output mismatch: $dartOut", dartOut.contains("d=12"))

            // Swift
            val swiftOut = execEngine(
                loader, "CLikeEngine", "swift",
                """
                func greet(_ name: String) -> String {
                    return "Yo \(name)"
                }
                print(greet("Swift"))
                for i in 1...3 {
                    print("k=\(i)")
                }
                """.trimIndent()
            )
            assertTrue("Swift output mismatch: $swiftOut", swiftOut.contains("Yo Swift") && swiftOut.contains("k=3"))

            // PHP + HTML mixing
            val phpOut = execEngine(
                loader, "CLikeEngine", "php",
                """
                <h1><?php echo "PHP-OK"; ?></h1>
                <?php
                for (${'$'}i = 1; ${'$'}i <= 3; ${'$'}i++) {
                    echo "[" . (${'$'}i * ${'$'}i) . "]";
                }
                ?>
                """.trimIndent()
            )
            assertTrue("PHP output mismatch: $phpOut", phpOut.contains("<h1>PHP-OK</h1>") && phpOut.contains("[9]"))

            // Ruby
            val rbOut = execEngine(
                loader, "ScriptingEngine", "ruby",
                """
                def greet(name)
                  "Hi #{name}"
                end
                puts greet("Ruby")
                sum = 0
                4.times do |i|
                  sum = sum + (i + 1)
                end
                puts "sum=#{sum}"
                """.trimIndent()
            )
            assertTrue("Ruby output mismatch: $rbOut", rbOut.contains("Hi Ruby") && rbOut.contains("sum=10"))

            // Lua
            val luaOut = execEngine(
                loader, "ScriptingEngine", "lua",
                """
                function fact(n)
                    if n <= 1 then
                        return 1
                    end
                    return n * fact(n - 1)
                end
                print("lua5=" .. fact(5))
                """.trimIndent()
            )
            assertTrue("Lua output mismatch: $luaOut", luaOut.contains("lua5=120"))

            // Shell
            val shOut = execEngine(
                loader, "ScriptingEngine", "shell",
                """
                #!/bin/bash
                TOTAL=0
                for i in 1 2 3 4; do
                    TOTAL=${'$'}((TOTAL + i))
                done
                echo "sh_total=${'$'}TOTAL"
                """.trimIndent()
            )
            assertTrue("Shell output mismatch: $shOut", shOut.contains("sh_total=10"))

            // R
            val rOut = execEngine(
                loader, "ScriptingEngine", "r",
                """
                scores <- c(10, 20, 30)
                cat("sum=", sum(scores), " mean=", mean(scores), "\n")
                """.trimIndent()
            )
            assertTrue("R output mismatch: $rOut", rOut.contains("sum= 60") && rOut.contains("mean= 20"))

            // Perl
            val plOut = execEngine(
                loader, "ScriptingEngine", "perl",
                """
                my ${'$'}n = 7;
                my ${'$'}sq = ${'$'}n * ${'$'}n;
                print "pl_sq=${'$'}sq\n";
                """.trimIndent()
            )
            assertTrue("Perl output mismatch: $plOut", plOut.contains("pl_sq=49"))

            // Honest UnsupportedException checks
            val unsupportedChecks = listOf(
                Triple("CLikeEngine", "c", "#include <pthread.h>\nint main(){return 0;}"),
                Triple("CLikeEngine", "go", "package main\nimport \"net/http\"\nfunc main(){}"),
                Triple("CLikeEngine", "rust", "use tokio;\nfn main(){}"),
                Triple("CLikeEngine", "php", "<?php mysqli_connect('localhost','u','p'); ?>"),
                Triple("ScriptingEngine", "shell", "sudo apt install git")
            )
            for ((eng, lang, badSrc) in unsupportedChecks) {
                var threwUnsupported = false
                try {
                    execEngine(loader, eng, lang, badSrc)
                } catch (e: Throwable) {
                    if (e.javaClass.simpleName == "UnsupportedException") {
                        threwUnsupported = true
                    } else {
                        throw AssertionError("Expected UnsupportedException for $lang ($badSrc), got $e")
                    }
                }
                assertTrue("Expected honest UnsupportedException for $lang: $badSrc", threwUnsupported)
            }
        } finally {
            loader.close()
            workDir.deleteRecursively()
        }
    }

    @Test
    fun `auto fixer safely repairs common syntax issues across languages`() {
        val py = AutoFixAndFallbackEngine.autoFixText("app.py", "def f():\n\tprint 'hi'\n", "com.example.a")
        assertTrue("Python Py2 print should be fixed", py.fixedText.contains("print('hi')"))
        assertTrue("Python tab should convert to spaces", !py.fixedText.contains("\t"))
        assertTrue("Python fixes recorded", py.fixesApplied.isNotEmpty())

        val json = AutoFixAndFallbackEngine.autoFixText("data.json", "// comment\n{\"a\": 1, \"b\": 2,}", "com.example.a")
        assertFalse("JSON trailing comma removed", json.fixedText.contains(",}"))
        assertFalse("JSON comment removed", json.fixedText.contains("// comment"))

        val html = AutoFixAndFallbackEngine.autoFixText("index.html", "<div><h1>Hello", "com.example.a")
        assertTrue("HTML doctype added", html.fixedText.lowercase().contains("<!doctype html>"))
        assertTrue("HTML unclosed tag closed", html.fixedText.contains("</h1>") && html.fixedText.contains("</div>"))

        val kt = AutoFixAndFallbackEngine.autoFixText("Main.kt", "println(\"bare snippet\")", "com.example.kt")
        assertTrue("Kotlin bare snippet wrapped in main", kt.fixedText.contains("fun main()"))
        assertTrue("Kotlin package added", kt.fixedText.contains("package com.example.kt"))

        val css = AutoFixAndFallbackEngine.autoFixText("style.css", "body { color: white;", "com.example.css")
        assertTrue("CSS missing brace closed", css.fixedText.trim().endsWith("}"))
    }

    @Test
    fun `builds real signed apks for all 14 new top-20 language and css inputs`() {
        val samples = listOf(
            "hello.c" to "#include <stdio.h>\nint main(){ printf(\"C APK\\n\"); return 0; }",
            "hello.cpp" to "#include <iostream>\nusing namespace std;\nint main(){ cout << \"CPP APK\" << endl; return 0; }",
            "Program.cs" to "using System;\nclass Program { static void Main() { Console.WriteLine(\"CS APK\"); } }",
            "main.go" to "package main\nimport \"fmt\"\nfunc main() { fmt.Println(\"GO APK\") }",
            "main.rs" to "fn main() { println!(\"RUST APK\"); }",
            "index.php" to "<h2><?php echo \"PHP APK\"; ?></h2>",
            "main.rb" to "puts \"RUBY APK\"",
            "main.dart" to "void main() { print(\"DART APK\"); }",
            "main.swift" to "print(\"SWIFT APK\")",
            "main.lua" to "print(\"LUA APK\")",
            "run.sh" to "echo \"SHELL APK\"",
            "analysis.R" to "cat(\"R APK\\n\")",
            "main.pl" to "print \"PERL APK\\n\";",
            "style.css" to "body { color: #38bdf8; }\n.card { padding: 16px; }"
        )
        for ((name, content) in samples) {
            val f = File(context.cacheDir, "t20_apk_$name").apply { writeText(content) }
            val state = buildAndVerifyApk(name, f)
            assertFalse("Regular APK should NOT be recovery fallback for $name", state.result.isRecoveryFallbackApk)
        }
    }

    @Test
    fun `broken gradle project builds honest signed recovery apk when guarantee flag enabled and fails strictly when disabled`() {
        val brokenZip = createTempZip(
            "broken_java_app.zip",
            "settings.gradle.kts" to "rootProject.name = \"BrokenApp\"\ninclude(\":app\")\n".toByteArray(),
            "app/build.gradle.kts" to """
                plugins { id("com.android.application") }
                android {
                    namespace = "com.example.broken"
                    compileSdk = 36
                    defaultConfig { applicationId = "com.example.broken"; minSdk = 24; targetSdk = 36; versionCode = 1; versionName = "1.0" }
                }
            """.trimIndent().toByteArray(),
            "app/src/main/AndroidManifest.xml" to """
                <manifest xmlns:android="http://schemas.android.com/apk/res/android" package="com.example.broken">
                  <application android:label="BrokenApp">
                    <activity android:name=".MainActivity" android:exported="true">
                      <intent-filter>
                        <action android:name="android.intent.action.MAIN" />
                        <category android:name="android.intent.category.LAUNCHER" />
                      </intent-filter>
                    </activity>
                  </application>
                </manifest>
            """.trimIndent().toByteArray(),
            "app/src/main/java/com/example/broken/MainActivity.java" to """
                package com.example.broken;
                import android.app.Activity;
                public class MainActivity extends Activity {
                    THIS IS INTENTIONALLY BROKEN SYNTAX @@@ ???
                }
            """.trimIndent().toByteArray()
        )

        // Strict mode (default false) must still fail cleanly.
        val strictState = runBuildRaw(
            "broken_java_app.zip",
            brokenZip,
            BuildOptions(buildDebugApk = true, buildReleaseApk = false, buildReleaseAab = false, autoFallbackApkOnError = false)
        )
        assertTrue("Strict mode must fail on broken Java syntax, got $strictState", strictState is BuildStatusState.Failed)

        // Guarantee APK mode (true) must produce a valid signed Diagnostic & Source Recovery APK.
        val recoveryState = runBuildRaw(
            "broken_java_app.zip",
            brokenZip,
            BuildOptions(buildDebugApk = true, buildReleaseApk = false, buildReleaseAab = false, autoFallbackApkOnError = true)
        )
        assertTrue("Guarantee mode must succeed with Recovery APK, got $recoveryState", recoveryState is BuildStatusState.Succeeded)
        val result = (recoveryState as BuildStatusState.Succeeded).result
        assertTrue("Expected isRecoveryFallbackApk == true", result.isRecoveryFallbackApk)
        assertNotNull("Expected recoveryErrorSummary", result.recoveryErrorSummary)
        val apkFile = File(result.primaryApk!!.filePath)
        assertTrue("ArtifactVerifier failed on Recovery APK", verifier.verifyApk(apkFile).isValid)
        assertTrue("apksig failed on Recovery APK", signer.verifySignedApk(apkFile).verified)
        ZipFile(apkFile).use { zf ->
            val hasRecoverySource = zf.entries().asSequence().any { it.name.startsWith("assets/source_recovery/") }
            assertTrue("Recovery APK must contain embedded source_recovery assets", hasRecoverySource)
        }
    }
}
