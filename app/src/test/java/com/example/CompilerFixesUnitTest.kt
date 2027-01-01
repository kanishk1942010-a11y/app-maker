package com.example

import com.example.engine.compiler.InProcessAndroidCompiler
import com.example.engine.signing.LocalSigningKeyManager
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.nio.file.Files

class CompilerFixesUnitTest {

    @Test
    fun `extractPrimaryError returns exception header and deepest cause instead of stack trace tail`() {
        val compiler = InProcessAndroidCompiler()
        val fakeStackTrace = """
            java.lang.IllegalStateException: Compiler frontend crashed
                at org.jetbrains.kotlin.cli.jvm.K2JVMCompiler.doExecute(K2JVMCompiler.kt:120)
                at java.base/java.lang.Thread.run(Thread.java:833)
            Caused by: java.lang.StackOverflowError: AST recursion depth exceeded
                at org.jetbrains.kotlin.resolve.Calls.resolve(Calls.kt:44)
                ... 12 more
        """.trimIndent()

        val result = compiler.extractPrimaryError(fakeStackTrace, "fallback")
        assertTrue("Expected outer exception in '$result'", result.contains("IllegalStateException"))
        assertTrue("Expected deepest root cause in '$result'", result.contains("StackOverflowError"))
        assertFalse("Must not return trailing '... 12 more' line", result.trim() == "... 12 more")
        assertFalse("Must not return trailing Thread.run line", result.contains("Thread.run"))
    }

    @Test
    fun `extractPrimaryError prefers kotlin and ecj error lines over stack frames`() {
        val compiler = InProcessAndroidCompiler()
        val kotlinDiag = """
            info: starting compilation
            src/Main.kt:12:5: error: unresolved reference: fooBar
            at java.base/java.lang.Thread.run(Thread.java:833)
        """.trimIndent()

        val result = compiler.extractPrimaryError(kotlinDiag, "fallback")
        assertEquals("src/Main.kt:12:5: error: unresolved reference: fooBar", result)
    }

    @Test
    fun `runOnLargeStackThread runs on dedicated compiler thread and propagates errors`() {
        val compiler = InProcessAndroidCompiler()
        val logs = mutableListOf<String>()
        val callerThread = Thread.currentThread()

        val workerThread = compiler.runOnLargeStackThread(
            threadName = "test-kotlinc-256m",
            onLogLine = { logs.add(it) }
        ) {
            Thread.currentThread()
        }

        assertTrue("Must run on a separate thread", workerThread !== callerThread)
        assertEquals("test-kotlinc-256m", workerThread.name)
        assertTrue(
            "Expected stack size log mentioning MB stack, got: $logs",
            logs.any { it.contains("MB stack") }
        )

        val root = IllegalArgumentException("real underlying failure")
        val wrapped = RuntimeException("wrapper failure", root)
        try {
            compiler.runOnLargeStackThread<Unit>("test-throw", onLogLine = {}) {
                throw wrapped
            }
            fail("Expected wrapped RuntimeException to be propagated")
        } catch (ex: RuntimeException) {
            val summary = compiler.extractRootCauseSummary(ex)
            assertTrue(summary.contains("wrapper failure"))
            assertTrue(summary.contains("real underlying failure"))
        }
    }

    @Test
    fun `compiler log preview limit is 120 lines`() {
        assertEquals(120, InProcessAndroidCompiler.COMPILER_LOG_PREVIEW_LINES)
    }

    @Test
    fun `signing key manager caches and reuses exact same upload keystore`() {
        val tempDir = Files.createTempDirectory("zip2apk_ks_test").toFile()
        try {
            val manager = LocalSigningKeyManager()
            val jksFile = File(tempDir, "zip2apk_upload.jks")

            val first = manager.ensureLocalUploadJks(jksFile)
            assertFalse("First call must generate a new keystore", first.reusedExisting)
            assertTrue(jksFile.isFile && jksFile.length() > 0L)

            val second = manager.ensureLocalUploadJks(jksFile)
            assertTrue("Second call must reuse cached keystore", second.reusedExisting)
            assertEquals(
                "Cached keystore SHA-256 fingerprint must stay identical for updates",
                first.sha256Fingerprint,
                second.sha256Fingerprint
            )
            assertEquals(first.alias, second.alias)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `github workflow omits setup-android, builds AAB, and caches upload keystore`() {
        val candidates = listOf(
            File("../.github/workflows/android-build.yml"),
            File(".github/workflows/android-build.yml")
        )
        val workflow = candidates.firstOrNull { it.isFile }
            ?: error("Missing .github/workflows/android-build.yml")
        val text = workflow.readText(Charsets.UTF_8)

        assertFalse(
            "Workflow must not use crashing android-actions/setup-android step",
            text.lines().any { !it.trimStart().startsWith("#") && it.contains("setup-android") }
        )
        assertTrue("Workflow must build Release AAB", text.contains(":app:bundleRelease"))
        assertTrue("Workflow must build Release APK", text.contains(":app:assembleRelease"))
        assertTrue("Workflow must cache upload keystore", text.contains("actions/cache/restore@v4") && text.contains("actions/cache/save@v4"))
        assertTrue("Workflow must persist my-upload-key.jks", text.contains("my-upload-key.jks"))
        assertFalse("Workflow must not contain hardcoded default password zip2apk-ci-pass", text.contains("zip2apk-ci-pass"))
        assertTrue("Workflow must check AAB 200 MB base module limit", text.contains("200") && text.contains("AAB_MB"))
    }

    @Test
    fun `analyzer detects jvmTarget from kotlinOptions, JvmTarget enum, and compileOptions`() {
        val analyzer = com.example.engine.analyzer.AndroidProjectAnalyzer()
        assertEquals(
            "17",
            analyzer.extractJvmTarget("""kotlinOptions { jvmTarget = "17" }""")
        )
        assertEquals(
            "21",
            analyzer.extractJvmTarget("""kotlin { compilerOptions { jvmTarget.set(JvmTarget.JVM_21) } }""")
        )
        assertEquals(
            "1.8",
            analyzer.extractJvmTarget("""compileOptions { sourceCompatibility = JavaVersion.VERSION_1_8 }""")
        )
        assertEquals(
            "11",
            analyzer.extractJvmTarget("""compileOptions { targetCompatibility = JavaVersion.VERSION_11 }""")
        )
    }

    @Test
    fun `compiler normalizes jvmTarget and builds matching ECJ level flag`() {
        val compiler = InProcessAndroidCompiler()
        assertEquals("1.8", compiler.normalizeJvmTarget("8"))
        assertEquals("1.8", compiler.normalizeJvmTarget("JVM_1_8"))
        assertEquals("17", compiler.normalizeJvmTarget("17"))
        assertEquals("21", compiler.normalizeJvmTarget("JVM_21"))
        assertEquals("11", compiler.normalizeJvmTarget(null))
        assertEquals("-17", compiler.toEcjLevelFlag("17"))
        assertEquals("-1.8", compiler.toEcjLevelFlag("1.8"))
    }

    @Test
    fun `BuildConfig source disables constant inlining for distinct debug and release APKs`() {
        val compiler = InProcessAndroidCompiler()
        val debugSrc = compiler.buildBuildConfigSource("com.demo", "com.demo", isDebug = true, 1, "1.0")
        val releaseSrc = compiler.buildBuildConfigSource("com.demo", "com.demo", isDebug = false, 1, "1.0")

        assertTrue(debugSrc.contains("""Boolean.parseBoolean("true")"""))
        assertTrue(debugSrc.contains("""new String("debug")"""))
        assertTrue(releaseSrc.contains("""Boolean.parseBoolean("false")"""))
        assertTrue(releaseSrc.contains("""new String("release")"""))
    }

    @Test
    fun `compose compiler plugin prefers exact project kotlin version and flags fallback mismatch`() {
        val tempDir = Files.createTempDirectory("zip2apk_compose_test").toFile()
        try {
            val base = File(tempDir, "org/jetbrains/kotlin/kotlin-compose-compiler-plugin-embeddable")
            File(base, "2.4.21").apply { mkdirs(); File(this, "plugin-2.4.21.jar").writeText("jar") }
            File(base, "2.0.21").apply { mkdirs(); File(this, "plugin-2.0.21.jar").writeText("jar") }

            val compiler = InProcessAndroidCompiler()
            val exact = compiler.findComposeCompilerPlugin(tempDir, "2.0.21")!!
            assertEquals("2.0.21", exact.version)
            assertFalse(exact.isFallbackMismatch)

            val fallback = compiler.findComposeCompilerPlugin(tempDir, "1.9.24")!!
            assertEquals("2.4.21", fallback.version)
            assertTrue(fallback.isFallbackMismatch)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `extractRootCauseSummary includes heap usage details for OutOfMemoryError`() {
        val compiler = InProcessAndroidCompiler()
        val wrapped = RuntimeException("DEX step aborted", OutOfMemoryError("Java heap space"))
        val summary = compiler.extractRootCauseSummary(wrapped)
        assertTrue("Expected OutOfMemoryError in '$summary'", summary.contains("OutOfMemoryError"))
        assertTrue("Expected heap MB hint in '$summary'", summary.contains("heap ") && summary.contains("MB"))
    }

    @Test
    fun `repo removes legacy output folders while preserving sample-kotlin-app zip`() {
        val rootDir = File("..").takeIf { File(it, "settings.gradle.kts").isFile } ?: File(".")
        assertFalse("APK_Outputs should be removed", File(rootDir, "APK_Outputs").exists())
        assertFalse("ZIP2APK_Builder_Final_Outputs should be removed", File(rootDir, "ZIP2APK_Builder_Final_Outputs").exists())
        assertFalse("sample_build_verification should be removed", File(rootDir, "sample_build_verification").exists())
        assertTrue("sample-kotlin-app.zip must be preserved", File(rootDir, "sample-kotlin-app.zip").isFile)
    }

    @Test
    fun `local AAB builder generates valid structure and PKCS7 signature verified by jarsigner`() {
        val tempDir = Files.createTempDirectory("zip2apk_aab_test").toFile()
        try {
            val protoZip = File(tempDir, "resources_proto.apk")
            java.util.zip.ZipOutputStream(protoZip.outputStream()).use { zos ->
                mapOf(
                    "AndroidManifest.xml" to "proto-manifest-bytes".toByteArray(),
                    "resources.pb" to "proto-resources-bytes".toByteArray(),
                    "res/values/strings_very_long_entry_name_to_verify_rfc_72_byte_line_wrapping_in_manifest.xml" to "xml".toByteArray()
                ).forEach { (name, bytes) ->
                    zos.putNextEntry(java.util.zip.ZipEntry(name))
                    zos.write(bytes)
                    zos.closeEntry()
                }
            }
            val fakeDex = File(tempDir, "classes.dex").apply { writeBytes(ByteArray(512) { 0x64 }) }
            val signingMgr = LocalSigningKeyManager()
            val identity = signingMgr.ensureLocalUploadJks(File(tempDir, "upload.jks"))
            val signedAab = File(tempDir, "app-release-signed.aab")

            val builder = com.example.engine.aab.LocalAabBuilder()
            val sigResult = builder.buildAndSignAab(
                protoResourcesZip = protoZip,
                dexFiles = listOf(fakeDex),
                assetsDirs = emptyList(),
                jniLibDirs = emptyList(),
                outputSignedAab = signedAab,
                identity = identity,
                tempDir = File(tempDir, "tmp")
            )
            assertTrue(sigResult.signed)

            val verify = com.example.engine.gradle.ArtifactVerifier().verifyAab(signedAab)
            assertTrue("Expected valid AAB: ${verify.reason}", verify.isValid)

            // Verify with real OpenJDK jarsigner when available in the build environment
            val jarsignerBin = listOf(
                File(System.getProperty("java.home") ?: "", "bin/jarsigner"),
                File("/usr/bin/jarsigner")
            ).firstOrNull { it.canExecute() }
            if (jarsignerBin != null) {
                val proc = ProcessBuilder(jarsignerBin.absolutePath, "-verify", "-strict", signedAab.absolutePath)
                    .redirectErrorStream(true)
                    .start()
                val out = proc.inputStream.bufferedReader().readText()
                val code = proc.waitFor()
                assertTrue("jarsigner -verify failed (code=$code): $out", out.contains("jar verified", ignoreCase = true))
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `buildOutputsFolderName uses applicationId last segment and falls back to source zip name`() {
        val baseInfo = com.example.model.DetectedProjectInfo(
            projectType = com.example.model.ProjectType.KOTLIN_ANDROID_GRADLE,
            projectRootPath = "/tmp/app",
            appModuleName = "app",
            applicationId = "com.demo.myapp",
            namespace = "com.demo.ns",
            minSdk = 24,
            targetSdk = 34,
            compileSdk = 34,
            versionName = "1.0",
            versionCode = 1,
            kotlinFileCount = 1,
            javaFileCount = 0,
            xmlResourceCount = 1,
            localLibCount = 0,
            gradleWrapperVersion = "8.9",
            agpVersion = "8.6.0",
            kotlinPluginVersion = "2.0.21",
            usesCompose = false,
            modules = listOf("app"),
            declaredDependencies = emptyList(),
            manifestPermissions = emptyList(),
            warnings = emptyList()
        )
        val aabOnly = com.example.model.BuildArtifact(
            fileName = "app-release-signed.aab",
            filePath = "/tmp/app-release-signed.aab",
            sizeBytes = 1024L,
            sha256 = "abc",
            variant = com.example.model.ArtifactVariant.RELEASE_AAB,
            isSigned = true,
            signatureVerified = true,
            signatureScheme = "JAR PKCS#7 (SHA256withRSA)"
        )
        val withAppId = com.example.model.BuildResult(
            jobId = "j1",
            sourceZipName = "MyKotlinApp.zip",
            projectInfo = baseInfo,
            debugApk = null,
            releaseApk = null,
            releaseAab = aabOnly,
            buildDurationMs = 100L,
            logLines = emptyList()
        )
        assertEquals(
            "myapp_APK_Outputs",
            com.example.engine.build.ResultBundlePackager.buildOutputsFolderName(withAppId)
        )
        assertTrue(withAppId.hasAnyOutput)
        assertEquals(null, withAppId.primaryApk)
        assertEquals(aabOnly, withAppId.primaryArtifact)

        val fallback = withAppId.copy(projectInfo = baseInfo.copy(applicationId = null, namespace = null))
        assertEquals(
            "MyKotlinApp_APK_Outputs",
            com.example.engine.build.ResultBundlePackager.buildOutputsFolderName(fallback)
        )
    }

    @Test
    fun `resolveKotlinLanguageCompat clamps 1_9 projects to K2 minimum supported 2_0 with warning`() {
        val compiler = InProcessAndroidCompiler()
        val legacy = compiler.resolveKotlinLanguageCompat("1.9.24")
        assertEquals("2.0", legacy.languageVersionFlag)
        assertEquals("2.0", legacy.apiVersionFlag)
        assertTrue("Expected warning for Kotlin 1.9.24", legacy.warning?.contains("1.9.24") == true)

        val exact = compiler.resolveKotlinLanguageCompat("2.0.21")
        assertEquals("2.0", exact.languageVersionFlag)
        assertEquals("2.0", exact.apiVersionFlag)
        assertEquals(null, exact.warning)

        val newer = compiler.resolveKotlinLanguageCompat("2.9.0")
        assertEquals("2.4", newer.languageVersionFlag)
        assertTrue("Expected warning for Kotlin 2.9.0", newer.warning?.contains("2.9.0") == true)

        // ECJ 3.33.0 rejects -21; must cap at -17
        assertEquals("-17", compiler.toEcjLevelFlag("21"))
    }

    @Test
    fun `K2JVMCompiler compiles Kotlin cleanly with -kotlin-home when getResource returns null like ART`() {
        val tempDir = Files.createTempDirectory("zip2apk_art_kotlinc").toFile()
        try {
            val stdlibJar = extractAssetEntryMatching("kotlin-stdlib-2.4.21.jar", File(tempDir, "kotlin-stdlib-2.4.21.jar"))
            val androidJar = extractBundledAndroidJar(File(tempDir, "android.jar"))
            val kotlinHome = File(tempDir, "kotlin_home").apply { mkdirs(); File(this, "lib").mkdirs() }
            val outClasses = File(tempDir, "classes").apply { mkdirs() }
            val ktSrc = File(tempDir, "Calc.kt").apply {
                writeText(
                    """
                    package com.calc
                    class Calc {
                        fun add(a: Int, b: Int): Int = a + b
                    }
                    """.trimIndent()
                )
            }

            val previousDist = System.getProperty("kotlin.dist.path")
            val previousCl = Thread.currentThread().contextClassLoader
            val artLikeLoader = object : ClassLoader(InProcessAndroidCompiler::class.java.classLoader) {
                override fun getResource(name: String?): java.net.URL? {
                    if (name != null && name.endsWith(".class")) return null
                    return super.getResource(name)
                }

                override fun getResources(name: String?): java.util.Enumeration<java.net.URL> {
                    if (name != null && name.endsWith(".class")) return java.util.Collections.emptyEnumeration()
                    return super.getResources(name)
                }
            }
            try {
                System.setProperty("kotlin.dist.path", kotlinHome.absolutePath)
                Thread.currentThread().contextClassLoader = artLikeLoader

                val out = java.io.ByteArrayOutputStream()
                val args = arrayOf(
                    "-no-jdk",
                    "-no-stdlib",
                    "-kotlin-home", kotlinHome.absolutePath,
                    "-jvm-target", "11",
                    "-language-version", "2.0",
                    "-api-version", "2.0",
                    "-classpath", "${androidJar.absolutePath}${File.pathSeparator}${stdlibJar.absolutePath}",
                    "-d", outClasses.absolutePath,
                    ktSrc.absolutePath
                )
                val code = java.io.PrintStream(out, true, "UTF-8").use { ps ->
                    org.jetbrains.kotlin.cli.jvm.K2JVMCompiler().exec(ps, *args)
                }
                val log = out.toString("UTF-8")
                assertEquals("Expected K2JVMCompiler exit 0 with -kotlin-home on ART-like loader; log=$log", 0, code.code)
                assertTrue(File(outClasses, "com/calc/Calc.class").isFile)
            } finally {
                Thread.currentThread().contextClassLoader = previousCl
                if (previousDist != null) System.setProperty("kotlin.dist.path", previousDist)
                else System.clearProperty("kotlin.dist.path")
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `ECJ compiles R_java BuildConfig_java and Java 8 lambdas with -bootclasspath android_jar`() {
        val tempDir = Files.createTempDirectory("zip2apk_ecj_bcp").toFile()
        try {
            val androidJar = extractBundledAndroidJar(File(tempDir, "android.jar"))
            val outClasses = File(tempDir, "classes").apply { mkdirs() }
            val compiler = InProcessAndroidCompiler()
            val logs = mutableListOf<String>()
            val lambdaStubs = compiler.ensureLambdaStubsDir(tempDir, androidJar) { logs.add(it) }
            assertTrue("Expected LambdaMetafactory stub dir; logs=$logs", lambdaStubs != null && lambdaStubs.isDirectory)

            val rSrc = File(tempDir, "R.java").apply {
                writeText("package com.demo; public final class R { public static final class string { public static final int app_name = 0x7f010000; } }")
            }
            val bcSrc = File(tempDir, "BuildConfig.java").apply {
                writeText(compiler.buildBuildConfigSource("com.demo", "com.demo", isDebug = false, 1, "1.0"))
            }
            val helperSrc = File(tempDir, "Helper.java").apply {
                writeText(
                    """
                    package com.demo;
                    import android.content.Context;
                    import java.util.Arrays;
                    import java.util.List;
                    public class Helper {
                        public static String format(Context ctx) {
                            List<String> parts = Arrays.asList("a", "b");
                            return parts.stream().reduce("", (x, y) -> x + y) + ctx.getString(R.string.app_name) + BuildConfig.BUILD_TYPE;
                        }
                    }
                    """.trimIndent()
                )
            }

            val ecjArgs = compiler.buildEcjArgs(
                bootclasspathEntries = listOfNotNull(androidJar, lambdaStubs),
                classpathEntries = listOf(outClasses),
                outputDir = outClasses,
                sourceFiles = listOf(rSrc, bcSrc, helperSrc),
                requestedJvmTarget = "17",
                forceAndroidBootclasspath = true
            )
            assertTrue("Must use -bootclasspath", ecjArgs.contains("-bootclasspath"))
            assertTrue("Must use -1.8 when -bootclasspath is active for ECJ 3.33.0", ecjArgs.contains("-1.8"))

            val ow = java.io.StringWriter()
            val ew = java.io.StringWriter()
            val ok = org.eclipse.jdt.internal.compiler.batch.Main.compile(
                ecjArgs.toTypedArray(),
                java.io.PrintWriter(ow),
                java.io.PrintWriter(ew),
                null
            )
            assertTrue("ECJ failed with -bootclasspath: err=$ew out=$ow", ok)
            assertTrue(File(outClasses, "com/demo/R\$string.class").isFile)
            assertTrue(File(outClasses, "com/demo/BuildConfig.class").isFile)
            assertTrue(File(outClasses, "com/demo/Helper.class").isFile)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `Compose compiler 2_4_21 bytecode matches bundled Compose runtime 1_7_2 APIs`() {
        val tempDir = Files.createTempDirectory("zip2apk_compose_abi").toFile()
        try {
            val stdlibJar = extractAssetEntryMatching("kotlin-stdlib-2.4.21.jar", File(tempDir, "kotlin-stdlib-2.4.21.jar"))
            val composePluginJar = extractAssetEntryMatching("kotlin-compose-compiler-plugin-embeddable-2.4.21.jar", File(tempDir, "compose-plugin.jar"))
            val androidJar = extractBundledAndroidJar(File(tempDir, "android.jar"))
            val runtimeClassesJar = extractAarClassesJar("runtime-android/1.7.2/runtime-release.aar", File(tempDir, "runtime-1.7.2.jar"))
            val uiClassesJar = extractAarClassesJar("ui-android/1.7.0/ui-release.aar", File(tempDir, "ui-1.7.0.jar"))
            val material3ClassesJar = extractAarClassesJar("material3-android/1.3.0/material3-release.aar", File(tempDir, "material3-1.3.0.jar"))
            val textClassesJar = extractAarClassesJar("ui-text-android/1.7.0/ui-text-release.aar", File(tempDir, "ui-text-1.7.0.jar"))
            val unitClassesJar = extractAarClassesJar("ui-unit-android/1.7.0/ui-unit-release.aar", File(tempDir, "ui-unit-1.7.0.jar"))
            val graphicsClassesJar = extractAarClassesJar("ui-graphics-android/1.7.0/ui-graphics-release.aar", File(tempDir, "ui-graphics-1.7.0.jar"))
            val kotlinHome = File(tempDir, "kotlin_home").apply { mkdirs(); File(this, "lib").mkdirs() }
            val outClasses = File(tempDir, "classes").apply { mkdirs() }
            val ktSrc = File(tempDir, "HelloScreen.kt").apply {
                writeText(
                    """
                    package com.demo.ui
                    import androidx.compose.runtime.Composable
                    import androidx.compose.runtime.getValue
                    import androidx.compose.runtime.mutableStateOf
                    import androidx.compose.runtime.remember
                    import androidx.compose.runtime.setValue
                    import androidx.compose.material3.Text

                    @Composable
                    fun HelloScreen(label: String = "World") {
                        var count by remember { mutableStateOf(0) }
                        Text(text = "${'$'}label: ${'$'}count")
                    }
                    """.trimIndent()
                )
            }

            val cp = listOf(
                androidJar, stdlibJar, runtimeClassesJar, uiClassesJar,
                material3ClassesJar, textClassesJar, unitClassesJar, graphicsClassesJar
            ).joinToString(File.pathSeparator) { it.absolutePath }

            val out = java.io.ByteArrayOutputStream()
            val args = arrayOf(
                "-no-jdk",
                "-no-stdlib",
                "-kotlin-home", kotlinHome.absolutePath,
                "-jvm-target", "11",
                "-language-version", "2.0",
                "-api-version", "2.0",
                "-classpath", cp,
                "-Xplugin=${composePluginJar.absolutePath}",
                "-d", outClasses.absolutePath,
                ktSrc.absolutePath
            )
            val code = java.io.PrintStream(out, true, "UTF-8").use { ps ->
                org.jetbrains.kotlin.cli.jvm.K2JVMCompiler().exec(ps, *args)
            }
            val log = out.toString("UTF-8")
            assertEquals("Compose 2.4.21 compilation against runtime 1.7.2 failed: $log", 0, code.code)

            val generatedClass = File(outClasses, "com/demo/ui/HelloScreenKt.class")
            assertTrue("Expected compiled HelloScreenKt.class", generatedClass.isFile)

            // Verify every androidx/compose/runtime/* class referenced by the emitted bytecode exists in runtime-1.7.2!
            val runtimeEntries = java.util.zip.ZipFile(runtimeClassesJar).use { zf ->
                zf.entries().asSequence().map { it.name }.toSet()
            }
            val javapBin = listOf(
                File(System.getProperty("java.home") ?: "", "bin/javap"),
                File("/usr/bin/javap")
            ).firstOrNull { it.canExecute() }
            if (javapBin != null) {
                val proc = ProcessBuilder(javapBin.absolutePath, "-v", generatedClass.absolutePath)
                    .redirectErrorStream(true)
                    .start()
                val javapOut = proc.inputStream.bufferedReader().readText()
                proc.waitFor()
                val methodRefRegex = Regex("""androidx/compose/runtime/([A-Za-z0-9_$/]+)\.([A-Za-z0-9_<>$]+):(\([^)]*\)\S+)""")
                val refs = methodRefRegex.findAll(javapOut).map {
                    Triple(it.groupValues[1], it.groupValues[2], it.groupValues[3])
                }.distinct().toList()
                assertTrue("Expected Compose compiler to emit androidx.compose.runtime calls", refs.isNotEmpty())

                val missingClasses = refs.map { it.first }.distinct()
                    .filter { !runtimeEntries.contains("androidx/compose/runtime/$it.class") }
                assertTrue(
                    "Compose 2.4.21 emitted references to runtime classes missing in runtime 1.7.2: $missingClasses",
                    missingClasses.isEmpty()
                )

                // Verify every referenced method name + JVM descriptor actually exists in runtime-1.7.2
                val missingMethods = mutableListOf<String>()
                refs.groupBy { it.first }.forEach { (simpleClass, classRefs) ->
                    val fqClass = "androidx.compose.runtime.${simpleClass.replace('/', '.')}"
                    val clsProc = ProcessBuilder(javapBin.absolutePath, "-cp", runtimeClassesJar.absolutePath, "-s", "-p", fqClass)
                        .redirectErrorStream(true)
                        .start()
                    val clsDump = clsProc.inputStream.bufferedReader().readText()
                    clsProc.waitFor()
                    for ((_, methodName, descriptor) in classRefs) {
                        val methodFound = clsDump.contains("descriptor: $descriptor") &&
                            (methodName == "<init>" || methodName == "<clinit>" || clsDump.contains(" $methodName("))
                        if (!methodFound) {
                            missingMethods.add("$fqClass.$methodName$descriptor")
                        }
                    }
                }
                assertTrue(
                    "Compose 2.4.21 emitted calls missing in runtime 1.7.2: $missingMethods",
                    missingMethods.isEmpty()
                )
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `stripComments preserves URLs inside quoted strings while removing comments`() {
        val analyzer = com.example.engine.analyzer.AndroidProjectAnalyzer()
        val script = """
            // header comment
            buildConfigField("String", "API_URL", "\"https://api.example.com/v1\"") // trailing comment
            /* block
               comment */
            buildConfigField 'String', 'ALT_URL', '"https://alt.example.com"'
        """.trimIndent()

        val stripped = analyzer.stripComments(script)
        assertTrue(stripped.contains("https://api.example.com/v1"))
        assertTrue(stripped.contains("https://alt.example.com"))
        assertFalse(stripped.contains("header comment"))
        assertFalse(stripped.contains("trailing comment"))
        assertFalse(stripped.contains("block"))
    }

    @Test
    fun `analyzer parses defaultConfig, buildTypes suffixes, custom BuildConfig fields, processors, tasks, and unbundled libs`() {
        val tempDir = Files.createTempDirectory("zip2apk_analyzer_full").toFile()
        try {
            val appDir = File(tempDir, "app").apply { mkdirs() }
            File(tempDir, "settings.gradle.kts").writeText("""include(":app")""")
            File(appDir, "build.gradle.kts").writeText(
                """
                plugins {
                    id("com.android.application")
                    id("org.jetbrains.kotlin.android")
                    id("com.google.devtools.ksp")
                    id("com.google.dagger.hilt.android")
                }

                android {
                    namespace = "com.demo.complex"
                    compileSdk = 35
                    defaultConfig {
                        applicationId = "com.demo.complex"
                        minSdk = 24
                        targetSdk = 35
                        versionCode = 7
                        versionName = "2.1"
                        buildConfigField("String", "API_URL", "\"https://api.example.com\"")
                        buildConfigField("int", "MAX_RETRY", "3")
                        buildConfigField("boolean", "FEATURE_X", "false")
                    }
                    buildTypes {
                        getByName("debug") {
                            applicationIdSuffix = ".debug"
                            versionNameSuffix = "-dev"
                            buildConfigField("boolean", "FEATURE_X", "true")
                            buildConfigField("String", "LOG_TAG", "\"DEMO_DBG\"")
                        }
                        release {
                            applicationIdSuffix = ".prod"
                            versionNameSuffix = "-rc1"
                            buildConfigField("long", "TIMEOUT_MS", "5000L")
                        }
                    }
                    productFlavors {
                        create("free") {}
                        create("pro") {}
                    }
                }

                tasks.register("generateDocs") {
                    doLast { println("hi") }
                }
                task verifyCustom {
                    doLast { println("ok") }
                }

                dependencies {
                    implementation("com.google.android.material:material:1.12.0")
                    implementation("com.google.firebase:firebase-auth:23.0.0")
                    implementation("com.google.android.gms:play-services-location:21.3.0")
                    implementation("androidx.camera:camera-core:1.4.0")
                    implementation("com.github.bumptech.glide:glide:4.16.0")
                    implementation("com.google.dagger:hilt-android:2.52")
                    ksp("androidx.room:room-compiler:2.6.1")
                    kapt("com.squareup.moshi:moshi-kotlin-codegen:1.15.2")
                    annotationProcessor("com.google.dagger:dagger-compiler:2.52")
                }
                """.trimIndent()
            )

            val info = com.example.engine.analyzer.AndroidProjectAnalyzer().analyze(tempDir)
            assertEquals("com.demo.complex", info.applicationId)
            assertEquals(24, info.minSdk)
            assertEquals(35, info.targetSdk)
            assertEquals(7, info.versionCode)
            assertEquals("2.1", info.versionName)
            assertEquals(".debug", info.debugApplicationIdSuffix)
            assertEquals(".prod", info.releaseApplicationIdSuffix)
            assertEquals("-dev", info.debugVersionNameSuffix)
            assertEquals("-rc1", info.releaseVersionNameSuffix)
            assertEquals(listOf("free", "pro"), info.productFlavors)

            assertEquals(3, info.buildConfigFields.size)
            assertEquals("\"https://api.example.com\"", info.buildConfigFields.first { it.name == "API_URL" }.value)
            assertEquals(2, info.debugBuildConfigFields.size)
            assertEquals("true", info.debugBuildConfigFields.first { it.name == "FEATURE_X" }.value)
            assertEquals(1, info.releaseBuildConfigFields.size)
            assertEquals("5000L", info.releaseBuildConfigFields.first { it.name == "TIMEOUT_MS" }.value)

            assertTrue(info.annotationProcessors.any { it.contains("plugin:com.google.devtools.ksp") })
            assertTrue(info.annotationProcessors.any { it.contains("plugin:com.google.dagger.hilt.android") })
            assertTrue(info.annotationProcessors.any { it.contains("room-compiler") })
            assertTrue(info.annotationProcessors.any { it.contains("moshi-kotlin-codegen") })
            assertTrue(info.annotationProcessors.any { it.contains("dagger-compiler") })

            assertTrue(info.customGradleTasks.contains("generateDocs"))
            assertTrue(info.customGradleTasks.contains("verifyCustom"))

            assertTrue(info.unsupportedLibraries.any { it.startsWith("Material Components") })
            assertTrue(info.unsupportedLibraries.any { it.startsWith("Firebase") })
            assertTrue(info.unsupportedLibraries.any { it.startsWith("Google Play Services") })
            assertTrue(info.unsupportedLibraries.any { it.startsWith("CameraX") })
            assertTrue(info.unsupportedLibraries.any { it.startsWith("Glide") })
            assertTrue(info.unsupportedLibraries.any { it.startsWith("Hilt") })

            assertTrue(info.warnings.any { it.contains("-proc:none") })
            assertTrue(info.warnings.any { it.contains("Unbundled library") })
            assertTrue(info.warnings.any { it.contains("Custom Gradle task") })
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `OfflineDependencyResolver reports version substitutions and unbundled families instead of silent fallback`() {
        val tempDir = Files.createTempDirectory("zip2apk_resolver_sub").toFile()
        try {
            val bundledDir = File(tempDir, "androidx/compose/runtime/runtime/1.7.2").apply { mkdirs() }
            File(bundledDir, "runtime-1.7.2.pom").writeText("<project><packaging>jar</packaging></project>")
            File(bundledDir, "runtime-1.7.2.jar").writeText("fake-jar")

            val info = com.example.model.DetectedProjectInfo(
                projectType = com.example.model.ProjectType.KOTLIN_ANDROID_GRADLE,
                projectRootPath = tempDir.absolutePath,
                appModuleName = "app",
                applicationId = "com.demo.sub",
                namespace = "com.demo.sub",
                minSdk = 24,
                targetSdk = 35,
                compileSdk = 35,
                versionName = "1.0",
                versionCode = 1,
                kotlinFileCount = 0,
                javaFileCount = 1,
                xmlResourceCount = 0,
                localLibCount = 0,
                gradleWrapperVersion = "8.9",
                agpVersion = null,
                kotlinPluginVersion = null,
                usesCompose = true,
                modules = listOf(":app"),
                declaredDependencies = listOf(
                    "androidx.compose.runtime:runtime:1.9.0",
                    "androidx.compose.runtime:runtime:1.6.0",
                    "com.google.firebase:firebase-analytics:22.0.0",
                    "com.google.android.material:material:1.12.0"
                ),
                manifestPermissions = emptyList(),
                warnings = emptyList()
            )

            val res = com.example.engine.gradle.OfflineDependencyResolver().verifyOfflineDependencies(info, tempDir)
            assertFalse("Unbundled deps must fail resolution", res.isResolved)
            assertFalse(
                "Must NOT silently downgrade runtime:1.9.0 to bundled 1.7.2",
                res.versionSubstitutions.any { it.contains("requested 1.9.0") }
            )
            assertTrue(
                "Should report missing runtime:1.9.0 instead of downgrading: ${res.missingDependencies}",
                res.missingDependencies.any { it.contains("androidx.compose.runtime:runtime:1.9.0") }
            )
            assertTrue(res.missingKnownUnbundled.any { it.startsWith("Firebase") })
            assertTrue(res.missingKnownUnbundled.any { it.startsWith("Material Components") })

            // Verify same-major upgrade (1.6.0 -> bundled 1.7.2) DOES report substitution
            val upgradeInfo = info.copy(declaredDependencies = listOf("androidx.compose.runtime:runtime:1.6.0"))
            val upgradeRes = com.example.engine.gradle.OfflineDependencyResolver().verifyOfflineDependencies(upgradeInfo, tempDir)
            assertEquals(
                listOf("androidx.compose.runtime:runtime: requested 1.6.0 -> using bundled 1.7.2"),
                upgradeRes.versionSubstitutions
            )
            assertTrue(upgradeRes.summary.contains("version substitution"))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `custom BuildConfig fields merge per variant, preserve non-inlined DEBUG, and compile with ECJ`() {
        val tempDir = Files.createTempDirectory("zip2apk_custom_bc").toFile()
        try {
            val androidJar = extractBundledAndroidJar(File(tempDir, "android.jar"))
            val compiler = InProcessAndroidCompiler()
            val defaults = listOf(
                com.example.model.BuildConfigFieldSpec("String", "API_URL", "\"https://api.example.com\""),
                com.example.model.BuildConfigFieldSpec("boolean", "FEATURE_X", "false"),
                com.example.model.BuildConfigFieldSpec("int", "MAX_RETRY", "3"),
                com.example.model.BuildConfigFieldSpec("String", "DEBUG", "\"ignored-duplicate\"")
            )
            val debugOverrides = listOf(
                com.example.model.BuildConfigFieldSpec("boolean", "FEATURE_X", "true"),
                com.example.model.BuildConfigFieldSpec("String", "LOG_TAG", "DBG_TAG")
            )
            val merged = compiler.mergeBuildConfigFields(defaults, debugOverrides)
            val src = compiler.buildBuildConfigSource(
                namespace = "com.demo",
                applicationId = "com.demo.debug",
                isDebug = true,
                versionCode = 7,
                versionName = "2.1-dev",
                customFields = merged
            )
            assertTrue(src.contains("""Boolean.parseBoolean("true")"""))
            assertTrue(src.contains("""new String("debug")"""))
            assertTrue(src.contains("""public static final String API_URL = "https://api.example.com";"""))
            assertTrue(src.contains("""public static final boolean FEATURE_X = true;"""))
            assertTrue(src.contains("""public static final int MAX_RETRY = 3;"""))
            assertTrue(src.contains("""public static final String LOG_TAG = "DBG_TAG";"""))
            assertFalse("Must not override built-in DEBUG", src.contains("ignored-duplicate"))

            val bcFile = File(tempDir, "BuildConfig.java").apply { writeText(src) }
            val outDir = File(tempDir, "classes").apply { mkdirs() }
            val args = compiler.buildEcjArgs(
                bootclasspathEntries = listOf(androidJar),
                classpathEntries = emptyList(),
                outputDir = outDir,
                sourceFiles = listOf(bcFile),
                requestedJvmTarget = "1.8",
                forceAndroidBootclasspath = true
            )
            val ow = java.io.StringWriter()
            val ew = java.io.StringWriter()
            val ok = org.eclipse.jdt.internal.compiler.batch.Main.compile(
                args.toTypedArray(),
                java.io.PrintWriter(ow),
                java.io.PrintWriter(ew),
                null
            )
            assertTrue("Custom BuildConfig.java failed ECJ compile: err=$ew out=$ow", ok)
            assertTrue(File(outDir, "com/demo/BuildConfig.class").isFile)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `BUILD_INFO text includes version substitutions, variant suffixes, and compatibility notes`() {
        val info = com.example.model.DetectedProjectInfo(
            projectType = com.example.model.ProjectType.KOTLIN_ANDROID_GRADLE,
            projectRootPath = "/tmp/app",
            appModuleName = "app",
            applicationId = "com.demo.notes",
            namespace = "com.demo.notes",
            minSdk = 24,
            targetSdk = 35,
            compileSdk = 35,
            versionName = "1.0",
            versionCode = 1,
            kotlinFileCount = 1,
            javaFileCount = 0,
            xmlResourceCount = 0,
            localLibCount = 0,
            gradleWrapperVersion = "8.9",
            agpVersion = "8.6.0",
            kotlinPluginVersion = "2.0.21",
            usesCompose = false,
            modules = listOf(":app"),
            declaredDependencies = emptyList(),
            manifestPermissions = emptyList(),
            warnings = emptyList(),
            buildConfigFields = listOf(com.example.model.BuildConfigFieldSpec("String", "API_URL", "\"https://a.test\"")),
            debugApplicationIdSuffix = ".debug"
        )
        val result = com.example.model.BuildResult(
            jobId = "j2",
            sourceZipName = "notes.zip",
            projectInfo = info,
            debugApk = null,
            releaseApk = null,
            buildDurationMs = 50L,
            logLines = emptyList(),
            versionSubstitutions = listOf("androidx.core:core: requested 1.15.0 -> using bundled 1.13.1"),
            dependencyWarnings = listOf("Annotation processing skipped (-proc:none; no KSP/kapt): ksp(androidx.room:room-compiler:2.6.1)")
        )
        val text = com.example.engine.build.ResultBundlePackager.buildBuildInfoText(result)
        assertTrue(text.contains("debug applicationIdSuffix: .debug"))
        assertTrue(text.contains("default=1"))
        assertTrue(text.contains("requested 1.15.0 -> using bundled 1.13.1"))
        assertTrue(text.contains("Annotation processing skipped"))
    }

    @Test
    fun `BuildOptions defaults enable real R8 shrink and disable silent Debug DEX fallback`() {
        val defaults = com.example.model.BuildOptions()
        assertTrue("Expected R8 shrinking enabled by default", defaults.enableR8Shrink)
        assertFalse(
            "Silent Debug DEX fallback for Release must be disabled by default",
            defaults.allowDebugDexFallbackForRelease
        )
    }

    @Test
    fun `withTemporarySystemProperties restores previous values and clears new keys even on exception`() {
        val compiler = InProcessAndroidCompiler()
        val existingKey = "zip2apk.test.existing.prop"
        val newKey = "zip2apk.test.new.prop"
        System.setProperty(existingKey, "original-value")
        System.clearProperty(newKey)
        try {
            var caught = false
            try {
                compiler.withTemporarySystemProperties(
                    mapOf(
                        existingKey to "override-value",
                        newKey to "temp-value"
                    )
                ) {
                    assertEquals("override-value", System.getProperty(existingKey))
                    assertEquals("temp-value", System.getProperty(newKey))
                    throw IllegalStateException("boom")
                }
            } catch (_: IllegalStateException) {
                caught = true
            }
            assertTrue("Expected exception to propagate", caught)
            assertEquals("original-value", System.getProperty(existingKey))
            assertNull("Newly added property must be cleared after block exits", System.getProperty(newKey))
        } finally {
            System.clearProperty(existingKey)
            System.clearProperty(newKey)
        }
    }

    @Test
    fun `resolveAdaptiveStackSizes returns bounded safe stack sizes without 256MB spike`() {
        val sizes = InProcessAndroidCompiler().resolveAdaptiveStackSizes()
        assertTrue("Expected at least 2 fallback stack sizes", sizes.size >= 2)
        assertTrue("Top stack size should stay <= 64 MB", sizes.first() <= 64L * 1024L * 1024L)
        assertTrue("Smallest fallback should be >= 8 MB", sizes.last() >= 8L * 1024L * 1024L)
        for (i in 0 until sizes.lastIndex) {
            assertTrue("Stack sizes must be strictly descending", sizes[i] > sizes[i + 1])
        }
    }

    @Test
    fun `alignApkPureJvm aligns resources_arsc to 4B and native so libs to 16KB and passes verifier`() {
        val tempDir = Files.createTempDirectory("zip2apk_align16k").toFile()
        try {
            val rawApk = File(tempDir, "raw.apk")
            val alignedApk = File(tempDir, "aligned.apk")
            val manifestBytes = byteArrayOf(1, 2, 3, 4, 5, 6, 7)
            val arscBytes = ByteArray(113) { (it * 3).toByte() }
            val dexBytes = ByteArray(517) { (it xor 0x5A).toByte() }
            val soBytes = ByteArray(4099) { (it * 7).toByte() }
            val so2Bytes = ByteArray(1234) { (it * 13).toByte() }

            // Intentionally write STORED entries at unaligned offsets in rawApk
            java.util.zip.ZipOutputStream(rawApk.outputStream()).use { zos ->
                fun putStored(name: String, data: ByteArray) {
                    val entry = java.util.zip.ZipEntry(name).apply {
                        method = java.util.zip.ZipEntry.STORED
                        size = data.size.toLong()
                        compressedSize = data.size.toLong()
                        crc = java.util.zip.CRC32().apply { update(data) }.value
                    }
                    zos.putNextEntry(entry)
                    zos.write(data)
                    zos.closeEntry()
                }
                zos.putNextEntry(java.util.zip.ZipEntry("AndroidManifest.xml"))
                zos.write(manifestBytes)
                zos.closeEntry()
                putStored("resources.arsc", arscBytes)
                zos.putNextEntry(java.util.zip.ZipEntry("classes.dex"))
                zos.write(dexBytes)
                zos.closeEntry()
                putStored("lib/arm64-v8a/libfoo.so", soBytes)
                putStored("lib/x86_64/libbar.so", so2Bytes)
            }

            val compiler = InProcessAndroidCompiler()
            assertFalse(
                "Unaligned raw APK should fail 16KB page alignment verifier",
                compiler.verifyApkPageAlignment(rawApk)
            )

            compiler.alignApkPureJvm(rawApk, alignedApk)
            assertTrue("Aligned APK should exist", alignedApk.isFile && alignedApk.length() > rawApk.length())
            assertTrue(
                "Pure-JVM aligned APK must pass 4B + 16KB page alignment verification",
                compiler.verifyApkPageAlignment(alignedApk)
            )

            // Verify every single entry survives intact in standard ZipFile
            java.util.zip.ZipFile(alignedApk).use { zf ->
                assertArrayEquals(manifestBytes, zf.getInputStream(zf.getEntry("AndroidManifest.xml")).readBytes())
                assertArrayEquals(arscBytes, zf.getInputStream(zf.getEntry("resources.arsc")).readBytes())
                assertArrayEquals(dexBytes, zf.getInputStream(zf.getEntry("classes.dex")).readBytes())
                assertArrayEquals(soBytes, zf.getInputStream(zf.getEntry("lib/arm64-v8a/libfoo.so")).readBytes())
                assertArrayEquals(so2Bytes, zf.getInputStream(zf.getEntry("lib/x86_64/libbar.so")).readBytes())
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    private fun assetsDir(): File {
        return listOf(
            File("src/main/assets"),
            File("app/src/main/assets")
        ).firstOrNull { it.isDirectory } ?: error("Could not locate app/src/main/assets")
    }

    private fun extractAssetEntryMatching(suffix: String, dest: File): File {
        val packs = assetsDir().listFiles()?.filter { it.name.startsWith("toolchain_pack_") && it.name.endsWith(".zip") }.orEmpty().sortedBy { it.name }
        for (pack in packs) {
            java.util.zip.ZipFile(pack).use { zf ->
                val entry = zf.entries().asSequence().firstOrNull { it.name.endsWith(suffix) }
                if (entry != null) {
                    zf.getInputStream(entry).use { input -> dest.outputStream().use { input.copyTo(it) } }
                    return dest
                }
            }
        }
        error("Asset entry matching '$suffix' not found in toolchain packs")
    }

    private fun extractAarClassesJar(aarSuffix: String, destJar: File): File {
        val tmpAar = File(destJar.parentFile, destJar.nameWithoutExtension + ".aar")
        extractAssetEntryMatching(aarSuffix, tmpAar)
        java.util.zip.ZipFile(tmpAar).use { zf ->
            val clsEntry = zf.getEntry("classes.jar") ?: error("classes.jar missing in $aarSuffix")
            zf.getInputStream(clsEntry).use { input -> destJar.outputStream().use { input.copyTo(it) } }
        }
        tmpAar.delete()
        return destJar
    }

    private fun extractBundledAndroidJar(destJar: File): File {
        val packs = assetsDir().listFiles()?.filter { it.name.startsWith("toolchain_pack_") && it.name.endsWith(".zip") }.orEmpty().sortedBy { it.name }
        val parts = mutableListOf<Pair<String, ByteArray>>()
        for (pack in packs) {
            java.util.zip.ZipFile(pack).use { zf ->
                zf.entries().asSequence()
                    .filter { it.name.contains("android.jar.part") }
                    .forEach { e -> parts.add(e.name to zf.getInputStream(e).use { it.readBytes() }) }
            }
        }
        require(parts.isNotEmpty()) { "android.jar parts not found in toolchain packs" }
        parts.sortBy { it.first }
        destJar.outputStream().use { out ->
            parts.forEach { (_, bytes) -> out.write(bytes) }
        }
        return destJar
    }
}
