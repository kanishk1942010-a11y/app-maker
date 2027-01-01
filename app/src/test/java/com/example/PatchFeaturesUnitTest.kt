package com.example

import com.example.engine.build.BuildPreflight
import com.example.engine.compiler.InProcessAndroidCompiler
import com.example.model.DetectedProjectInfo
import com.example.model.ProjectType
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

class PatchFeaturesUnitTest {

    private fun info(
        kotlinFiles: Int = 3,
        compose: Boolean = false,
        kotlinVersion: String? = "2.4.21",
        processors: List<String> = emptyList(),
        flavors: List<String> = emptyList(),
        tasks: List<String> = emptyList()
    ) = DetectedProjectInfo(
        projectType = ProjectType.KOTLIN_ANDROID_GRADLE,
        projectRootPath = "/tmp/p",
        appModuleName = "app",
        applicationId = "com.demo",
        namespace = "com.demo",
        minSdk = 26,
        targetSdk = 34,
        compileSdk = 34,
        versionName = "1.0",
        versionCode = 1,
        kotlinFileCount = kotlinFiles,
        javaFileCount = 0,
        xmlResourceCount = 1,
        localLibCount = 0,
        gradleWrapperVersion = null,
        agpVersion = null,
        kotlinPluginVersion = kotlinVersion,
        usesCompose = compose,
        modules = listOf("app"),
        declaredDependencies = emptyList(),
        manifestPermissions = emptyList(),
        warnings = emptyList(),
        productFlavors = flavors,
        annotationProcessors = processors,
        customGradleTasks = tasks
    )

    // ---- #1 Java 9+ syntax detector ----------------------------------------------------------

    private fun detect(code: String): List<InProcessAndroidCompiler.JavaSyntaxFinding> {
        val dir = Files.createTempDirectory("java9detect").toFile()
        try {
            val f = File(dir, "A.java").apply { writeText(code) }
            return InProcessAndroidCompiler().detectJava9PlusSyntax(listOf(f))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `java 8 code with lambdas and generics is not flagged`() {
        val code = """
            import java.util.*;
            public class A {
                interface Op { int run(int x); }
                int f(List<String> l) {
                    Op op = x -> x + 1;
                    String var2 = "var x = 1";   // var in string
                    // var y = 2; record R(int a) {}
                    int var = 3;
                    switch (var) { case 1: return 1; default: return 2; }
                }
            }
        """.trimIndent()
        assertTrue(detect(code).isEmpty())
    }

    @Test
    fun `var record sealed arrow-case and instanceof pattern are flagged with line numbers`() {
        val findings = detect(
            """
            public class A {
                void a() { var list = new java.util.ArrayList<String>(); }
                record P(int x, int y) {}
                sealed interface S permits T {}
                int b(Object o, int k) {
                    if (o instanceof String s) { return s.length(); }
                    return switch (k) { case 1 -> 10; default -> 0; };
                }
            }
            """.trimIndent()
        )
        val features = findings.map { it.feature }
        assertTrue(features.any { it.contains("var") })
        assertTrue(features.any { it.contains("record") })
        assertTrue(features.any { it.contains("sealed") })
        assertTrue(features.any { it.contains("instanceof") })
        assertTrue(features.any { it.contains("switch") })
        assertEquals(2, findings.first { it.feature.contains("var") }.line)
    }

    @Test
    fun `text block is flagged`() {
        val findings = detect("public class A { String s = \"\"\"\n  hi\n  \"\"\"; }")
        assertTrue(findings.any { it.feature.contains("text block") })
    }

    // ---- #5 #6 #7 #8 #9 preflight ------------------------------------------------------------

    @Test
    fun `major version substitution blocks while minor only warns`() {
        val issues = BuildPreflight.checkVersionSubstitutions(
            listOf(
                "com.squareup.okhttp3:okhttp: requested 5.0.0 -> using bundled 4.10.0",
                "androidx.core:core-ktx: requested 1.12.0 -> using bundled 1.18.0"
            )
        )
        assertEquals(1, issues.count { it.severity == BuildPreflight.Severity.BLOCK })
        assertEquals(1, issues.count { it.severity == BuildPreflight.Severity.WARN })
    }

    @Test
    fun `date style BOM substitution only warns`() {
        val issues = BuildPreflight.checkVersionSubstitutions(
            listOf("androidx.compose:compose-bom: requested 2025.01.00 -> using bundled 2024.09.00")
        )
        assertEquals(BuildPreflight.Severity.WARN, issues.single().severity)
    }

    @Test
    fun `unbundled libraries block`() {
        assertTrue(BuildPreflight.checkUnbundledLibraries(emptyList()).isEmpty())
        val issues = BuildPreflight.checkUnbundledLibraries(listOf("Firebase (com.google.firebase:firebase-auth:1.0)"))
        assertEquals(BuildPreflight.Severity.BLOCK, issues.single().severity)
    }

    @Test
    fun `annotation processing blocks kotlin projects and warns java only projects`() {
        val kt = BuildPreflight.checkAnnotationProcessing(info(kotlinFiles = 5, processors = listOf("ksp(room-compiler)")))
        assertEquals(BuildPreflight.Severity.BLOCK, kt.single().severity)
        val java = BuildPreflight.checkAnnotationProcessing(info(kotlinFiles = 0, processors = listOf("annotationProcessor(x)")))
        assertEquals(BuildPreflight.Severity.WARN, java.single().severity)
        assertTrue(BuildPreflight.checkAnnotationProcessing(info()).isEmpty())
        // Plugin-only (AI Studio template applies KSP by default) must NOT block.
        val pluginOnly = BuildPreflight.checkAnnotationProcessing(info(kotlinFiles = 5, processors = listOf("plugin:com.google.devtools.ksp")))
        assertEquals(BuildPreflight.Severity.WARN, pluginOnly.single().severity)
    }

    @Test
    fun `resolver failures and unsupported plugins block`() {
        assertTrue(BuildPreflight.checkResolution(emptyList(), "Resolved 10 offline artifact(s)").isEmpty())
        assertEquals(1, BuildPreflight.checkResolution(listOf("com.google.firebase.crashlytics"), "x").size)
        assertEquals(1, BuildPreflight.checkResolution(emptyList(), "Dependency resolution error: boom").size)
        assertEquals(1, BuildPreflight.checkResolution(emptyList(), "Out of memory while resolving offline dependencies").size)
    }

    @Test
    fun `flavors and custom tasks warn`() {
        val issues = BuildPreflight.checkFlavorsAndTasks(info(flavors = listOf("free", "paid"), tasks = listOf("myTask")))
        assertEquals(0, issues.count { it.severity == BuildPreflight.Severity.BLOCK })
        assertEquals(2, issues.count { it.severity == BuildPreflight.Severity.WARN })
        assertTrue(issues.any { it.code == "PRODUCT_FLAVORS_DEFAULT_VARIANT" })
        assertTrue(issues.any { it.code == "CUSTOM_GRADLE_TASKS_IGNORED" })
    }

    @Test
    fun `compose runtime version thresholds`() {
        fun runtime(v: String) = listOf("androidx.compose.runtime:runtime:$v")
        assertTrue(BuildPreflight.checkComposeCompatibility(false, null, runtime("1.0.0")).isEmpty())
        assertEquals(
            BuildPreflight.Severity.BLOCK,
            BuildPreflight.checkComposeCompatibility(true, "2.4.21", runtime("1.3.0")).single().severity
        )
        assertEquals(
            BuildPreflight.Severity.WARN,
            BuildPreflight.checkComposeCompatibility(true, "2.4.21", runtime("1.5.0")).single().severity
        )
        assertTrue(BuildPreflight.checkComposeCompatibility(true, "2.4.21", runtime("1.7.0")).isEmpty())
        assertEquals(
            "KOTLIN_VERSION_OVERRIDDEN",
            BuildPreflight.checkComposeCompatibility(true, "1.9.0", runtime("1.7.0")).single().code
        )
    }

    @Test
    fun `version compare handles different lengths and suffixes`() {
        assertTrue(BuildPreflight.compareVersions("1.10.0", "1.9.9") > 0)
        assertEquals(0, BuildPreflight.compareVersions("1.6", "1.6.0"))
        assertTrue(BuildPreflight.compareVersions("1.6.0-beta01", "1.5.9") > 0)
    }

    // ---- #12 StackOverflow retry -------------------------------------------------------------

    @Test
    fun `isStackOverflow finds nested cause`() {
        val compiler = InProcessAndroidCompiler()
        assertTrue(compiler.isStackOverflow(RuntimeException("x", IllegalStateException("y", StackOverflowError()))))
        assertFalse(compiler.isStackOverflow(RuntimeException("x")))
    }

    @Test
    fun `runOnLargeStackThread retries after StackOverflowError`() {
        val compiler = InProcessAndroidCompiler()
        var attempts = 0
        val result = compiler.runOnLargeStackThread("so-test") {
            attempts++
            if (attempts == 1) throw StackOverflowError("simulated")
            "ok"
        }
        assertEquals("ok", result)
        assertTrue(attempts >= 1)
    }

    // ---- #13 aligner (streaming, entries larger than the 64KB copy buffer) --------------------

    @Test
    fun `aligner streams large stored and deflated entries intact`() {
        val dir = Files.createTempDirectory("align_stream").toFile()
        try {
            val raw = File(dir, "raw.apk")
            val aligned = File(dir, "aligned.apk")
            val big = ByteArray(300_000) { (it % 251).toByte() }
            val so = ByteArray(200_001) { (it * 31).toByte() }
            ZipOutputStream(raw.outputStream()).use { zos ->
                zos.putNextEntry(ZipEntry("classes.dex")); zos.write(big); zos.closeEntry()
                val e = ZipEntry("lib/arm64-v8a/libbig.so").apply {
                    method = ZipEntry.STORED
                    size = so.size.toLong(); compressedSize = so.size.toLong()
                    crc = CRC32().apply { update(so) }.value
                }
                zos.putNextEntry(e); zos.write(so); zos.closeEntry()
            }
            val compiler = InProcessAndroidCompiler()
            compiler.alignApkPureJvm(raw, aligned)
            assertTrue(compiler.verifyApkPageAlignment(aligned))
            ZipFile(aligned).use { zf ->
                assertArrayEquals(big, zf.getInputStream(zf.getEntry("classes.dex")).readBytes())
                assertArrayEquals(so, zf.getInputStream(zf.getEntry("lib/arm64-v8a/libbig.so")).readBytes())
            }
            assertEquals(0, dir.listFiles()!!.count { it.name.startsWith("zip2apk-align-") })
        } finally {
            dir.deleteRecursively()
        }
    }

    // ---- #15 artcompat remap targets exist ---------------------------------------------------

    private fun findProjectFile(rel: String): File? {
        var d: File? = File("").absoluteFile
        while (d != null) {
            File(d, rel).takeIf { it.exists() }?.let { return it }
            d = d.parentFile
        }
        return null
    }

    @Test
    fun `every PatchKotlinCompilerTask remap target has a shim in artcompat`() {
        val gradle = findProjectFile("app/build.gradle.kts") ?: findProjectFile("build.gradle.kts")
        val srcRoot = findProjectFile("app/src/main/java") ?: findProjectFile("src/main/java")
        if (gradle == null || srcRoot == null) return // running outside the repo layout
        val text = gradle.readText()
        val prefixTargets = Regex("\"[a-z/]+/\"\\s+to\\s+\"(com/example/artcompat/[a-z/]+)\"")
            .findAll(text).map { it.groupValues[1] }.toList()
        val exactTargets = Regex("\"java/beans/Introspector\"\\s+to\\s+\"(com/example/artcompat/[A-Za-z/]+)\"")
            .findAll(text).map { it.groupValues[1] }.toList()
        assertTrue("remap prefixes not found in build.gradle.kts", prefixTargets.size >= 5)
        prefixTargets.forEach { t ->
            val dir = File(srcRoot, t.trimEnd('/'))
            assertTrue("artcompat shim dir missing for $t", dir.isDirectory && !dir.walkTopDown().none { it.extension == "kt" })
        }
        exactTargets.forEach { t ->
            assertTrue("artcompat shim missing for $t", File(srcRoot, "$t.kt").isFile)
        }
        assertNull(null) // keep import used on all layouts
    }

    // ---- Fix verification: PathUtil ART patch, custom configs, stdlib compat ------------------

    @Test
    fun `kotlin stdlib 1_8+ to 2_x upgrade warns instead of blocking while downgrade still blocks`() {
        val compat = BuildPreflight.checkVersionSubstitutions(
            listOf(
                "org.jetbrains.kotlin:kotlin-stdlib-common: requested 1.8.22 -> using bundled 2.4.21",
                "org.jetbrains.kotlin:kotlin-stdlib: requested 1.9.24 -> using bundled 2.4.21"
            )
        )
        assertTrue(compat.all { it.severity == BuildPreflight.Severity.WARN })

        val tooOld = BuildPreflight.checkVersionSubstitutions(
            listOf("org.jetbrains.kotlin:kotlin-stdlib: requested 1.5.31 -> using bundled 2.4.21")
        )
        assertEquals(BuildPreflight.Severity.BLOCK, tooOld.single().severity)

        val downgrade = BuildPreflight.checkVersionSubstitutions(
            listOf("org.jetbrains.kotlin:kotlin-stdlib: requested 2.4.21 -> using bundled 1.8.22")
        )
        assertEquals(BuildPreflight.Severity.BLOCK, downgrade.single().severity)
    }

    @Test
    fun `analyzer ignores custom configurations and buildscript dependencies`() {
        val analyzer = com.example.engine.analyzer.AndroidProjectAnalyzer()
        val toml = """
            [versions]
            kotlin = "2.4.21"
            coreKtx = "1.18.0"

            [libraries]
            androidx-core-ktx = { group = "androidx.core", name = "core-ktx", version.ref = "coreKtx" }
            kotlin-compiler-embeddable = { group = "org.jetbrains.kotlin", name = "kotlin-compiler-embeddable", version.ref = "kotlin" }
            junit = { group = "junit", name = "junit", version = "4.13.2" }

            [plugins]
            android-application = { id = "com.android.application", version = "9.1.1" }
        """.trimIndent()
        val build = """
            buildscript {
                dependencies {
                    classpath("com.android.tools.build:gradle:9.1.1")
                    implementation("com.fake:buildscript-only:1.0.0")
                }
            }
            tasks.register("fake") {
                doLast {
                    implementation("com.fake:inside-task:1.0.0")
                }
            }
            dependencies {
                implementation(libs.androidx.core.ktx)
                api("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")
                compileOnly("javax.annotation:javax.annotation-api:1.3.2")
                runtimeOnly("org.slf4j:slf4j-simple:2.0.0")
                kotlinCompilerRaw(libs.kotlin.compiler.embeddable)
                customToolchain("com.fake:custom:1.0.0")
                ksp("androidx.room:room-compiler:2.7.0")
                testImplementation(libs.junit)
                androidTestImplementation("androidx.test.ext:junit:1.3.0")
            }
        """.trimIndent()

        val deps = analyzer.extractDependencies(build, toml)
        assertTrue(deps.contains("androidx.core:core-ktx:1.18.0"))
        assertTrue(deps.contains("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2"))
        assertTrue(deps.contains("javax.annotation:javax.annotation-api:1.3.2"))
        assertTrue(deps.contains("org.slf4j:slf4j-simple:2.0.0"))
        assertFalse("kotlinCompilerRaw must be ignored", deps.any { it.contains("kotlin-compiler-embeddable") })
        assertFalse("customToolchain must be ignored", deps.any { it.contains("com.fake:custom") })
        assertFalse("buildscript deps must be ignored", deps.any { it.contains("buildscript-only") })
        assertFalse("task body must be ignored", deps.any { it.contains("inside-task") })
        assertFalse("ksp must not be in runtime deps", deps.any { it.contains("room-compiler") })
        assertFalse("testImplementation must be ignored", deps.any { it.contains("junit") })
    }

    @Test
    fun `analyzer does not report kotlin-compiler-embeddable from this builder project`() {
        val gradle = findProjectFile("app/build.gradle.kts") ?: return
        val toml = findProjectFile("gradle/libs.versions.toml") ?: return
        val deps = com.example.engine.analyzer.AndroidProjectAnalyzer()
            .extractDependencies(gradle.readText(), toml.readText())
        assertFalse(
            "kotlinCompilerRaw(libs.kotlin.compiler.embeddable) must never be parsed as an app dependency: $deps",
            deps.any { it.contains("kotlin-compiler-embeddable") }
        )
    }

    @Test
    fun `patched PathUtil returns NO_PATH instead of throwing when class resource is unavailable like ART`() {
        val patchedJar = findProjectFile("app/build/art_compat/kotlin-compiler-embeddable-art-2.4.21.jar")
            ?: findProjectFile("build/art_compat/kotlin-compiler-embeddable-art-2.4.21.jar")
            ?: return
        // Verify directly in the patched JAR bytes that PathUtil.class no longer throws "Resource not found:".
        ZipFile(patchedJar).use { zf ->
            val entry = zf.getEntry("org/jetbrains/kotlin/utils/PathUtil.class")
                ?: throw AssertionError("PathUtil.class missing from patched jar")
            val bytes = zf.getInputStream(entry).use { it.readBytes() }
            assertFalse(
                "Patched PathUtil.class must not contain 'Resource not found:'",
                bytes.toString(Charsets.ISO_8859_1).contains("Resource not found:")
            )
            assertTrue(
                "Patched PathUtil.class must reference NO_PATH fallback",
                bytes.toString(Charsets.ISO_8859_1).contains("NO_PATH")
            )
        }

        val tempHome = Files.createTempDirectory("kotlin_dist_art_test").toFile()
        val prevDist = System.getProperty("kotlin.dist.path")
        try {
            File(tempHome, "kotlinc/lib").mkdirs()
            System.setProperty("kotlin.dist.path", tempHome.absolutePath)

            // Build a tiny class in memory that does NOT exist on disk or on the system classloader,
            // guaranteeing BOTH aClass.getResource(...) AND ClassLoader.getSystemResource(...) return null.
            val fakeClassName = "com.example.art.NoResourceClass"
            val fakeClassBytes = run {
                val orig = javaClass.classLoader!!.getResourceAsStream("java/lang/Object.class")
                orig?.close()
                val internalName = fakeClassName.replace('.', '/')
                val out = java.io.ByteArrayOutputStream()
                val dos = java.io.DataOutputStream(out)
                dos.writeInt(0xCAFEBABE.toInt())
                dos.writeShort(0); dos.writeShort(52) // Java 8
                dos.writeShort(5) // cp count (1..4)
                dos.writeByte(1); dos.writeUTF(internalName) // #1
                dos.writeByte(7); dos.writeShort(1) // #2 class this
                dos.writeByte(1); dos.writeUTF("java/lang/Object") // #3
                dos.writeByte(7); dos.writeShort(3) // #4 class super
                dos.writeShort(0x0021) // public super
                dos.writeShort(2); dos.writeShort(4) // this, super
                dos.writeShort(0); dos.writeShort(0); dos.writeShort(0); dos.writeShort(0)
                dos.flush()
                out.toByteArray()
            }

            val artLoader = object : java.net.URLClassLoader(arrayOf(patchedJar.toURI().toURL()), this::class.java.classLoader) {
                fun defineFake(): Class<*> = defineClass(fakeClassName, fakeClassBytes, 0, fakeClassBytes.size)
                override fun loadClass(name: String, resolve: Boolean): Class<*> {
                    if (name == "org.jetbrains.kotlin.utils.PathUtil") {
                        findLoadedClass(name)?.let { return it }
                        return findClass(name).also { if (resolve) resolveClass(it) }
                    }
                    return super.loadClass(name, resolve)
                }
                override fun getResource(name: String?): java.net.URL? {
                    if (name != null && name.endsWith(".class")) return null
                    return super.getResource(name)
                }
            }

            artLoader.use { loader ->
                val fakeClass = loader.defineFake()
                val pathUtilClass = loader.loadClass("org.jetbrains.kotlin.utils.PathUtil")
                val getResourcePath = pathUtilClass.getMethod("getResourcePathForClass", Class::class.java)
                val result = getResourcePath.invoke(null, fakeClass) as File
                assertEquals("<no_path>", result.path)

                val getPaths = pathUtilClass.getMethod("getKotlinPathsForCompiler")
                val paths = getPaths.invoke(null)
                assertTrue("Expected KotlinPaths from getKotlinPathsForCompiler()", paths != null)
            }
        } finally {
            if (prevDist != null) System.setProperty("kotlin.dist.path", prevDist) else System.clearProperty("kotlin.dist.path")
            tempHome.deleteRecursively()
        }
    }
}
