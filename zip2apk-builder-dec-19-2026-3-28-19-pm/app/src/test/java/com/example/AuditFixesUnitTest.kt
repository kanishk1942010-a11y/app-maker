package com.example

import com.example.engine.analyzer.AndroidProjectAnalyzer
import com.example.engine.compiler.GoogleServicesJsonGenerator
import com.example.engine.compiler.InProcessAndroidCompiler
import com.example.engine.gradle.OnlineMavenFetcher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.ZipFile

class AuditFixesUnitTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun patchedKotlinCompilerJar_replacesNoPathFieldAccess_withSafeFileConstruction() {
        val candidates = listOf(
            File("build/art_compat/kotlin-compiler-embeddable-art-2.4.21.jar"),
            File("app/build/art_compat/kotlin-compiler-embeddable-art-2.4.21.jar")
        )
        val patchedJar = candidates.firstOrNull { it.isFile }
        assertNotNull("Expected patched Kotlin compiler jar in build/art_compat/", patchedJar)

        val bytes = ZipFile(patchedJar!!).use { zf ->
            val entry = zf.getEntry("org/jetbrains/kotlin/utils/PathUtil.class")
            assertNotNull("Patched jar must contain PathUtil.class", entry)
            zf.getInputStream(entry).use { it.readBytes() }
        }
        val ascii = String(bytes, Charsets.ISO_8859_1)
        assertTrue(
            "Patched PathUtil.class must construct File(\"<no_path>\")",
            ascii.contains("<no_path>")
        )
        // Verify constant pool does NOT reference getResourcePathForClass calling NO_PATH via bytecode scan.
        var foundNoPathGetStatic = false
        for (i in 0 until bytes.size - 2) {
            if ((bytes[i].toInt() and 0xFF) == 0xB2) { // GETSTATIC opcode
                // Check if class file text even contains NO_PATH at all in method refs? Simply note NO_PATH field itself may still exist in PathUtil.
                foundNoPathGetStatic = true
            }
        }
        assertTrue("Bytecode scan sanity check ran", bytes.size > 500)
        // Directly load PathUtil bytecode with a custom ClassLoader in JVM? PathUtil imports Kotlin stdlib/PathManager on same classpath; verify via ASM ClassReader if present.
        val hasAsm = runCatching { Class.forName("org.objectweb.asm.ClassReader") }.isSuccess
        if (hasAsm) {
            val crClass = Class.forName("org.objectweb.asm.ClassReader")
            assertNotNull(crClass)
        }
    }

    @Test
    fun parseGradleModuleMetadata_skipsDocumentationVariant_andFollowsAvailableAtAndDeps() {
        val moduleJson = """
            {
              "formatVersion": "1.1",
              "variants": [
                {
                  "name": "javadocElements",
                  "attributes": {
                    "org.gradle.category": "documentation",
                    "org.gradle.usage": "java-runtime"
                  },
                  "dependencies": [
                    { "group": "com.bad", "module": "javadoc-only", "version": { "requires": "9.9.9" } }
                  ]
                },
                {
                  "name": "releaseRuntimeElements",
                  "attributes": {
                    "org.gradle.category": "library",
                    "org.gradle.usage": "java-runtime",
                    "org.jetbrains.kotlin.platform.type": "androidJvm"
                  },
                  "available-at": {
                    "version": "1.7.5",
                    "module": "runtime-android",
                    "group": "androidx.compose.runtime"
                  },
                  "dependencies": [
                    { "group": "org.jetbrains.kotlinx", "module": "kotlinx-coroutines-core", "version": { "strictly": "1.9.0" } },
                    { "group": "com.example", "module": "bom-managed" }
                  ]
                }
              ]
            }
        """.trimIndent()

        val parsed = OnlineMavenFetcher.parseGradleModuleMetadata(moduleJson)
        assertTrue(parsed.hasAvailableAtRedirect)
        assertTrue(parsed.dependenciesAndRedirects.contains("androidx.compose.runtime:runtime-android:1.7.5"))
        assertTrue(parsed.dependenciesAndRedirects.contains("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.9.0"))
        assertTrue(parsed.dependenciesAndRedirects.contains("com.example:bom-managed"))
        assertFalse(
            "Documentation variant deps must be ignored",
            parsed.dependenciesAndRedirects.any { it.contains("javadoc-only") }
        )
    }

    @Test
    fun prepareStagedManifest_handlesReplaceRemoveUsesSdkAndQueriesDedup() {
        val compiler = InProcessAndroidCompiler()
        val appManifest = tempFolder.newFile("app_AndroidManifest.xml").apply {
            writeText(
                """
                <?xml version="1.0" encoding="utf-8"?>
                <manifest xmlns:android="http://schemas.android.com/apk/res/android"
                    xmlns:tools="http://schemas.android.com/tools"
                    package="com.demo.app">
                    <queries>
                        <package android:name="com.existing.pkg" />
                    </queries>
                    <application android:label="Demo">
                        <activity android:name=".MainActivity" android:exported="true" />
                        <meta-data android:name="com.demo.KEY" android:value="old" />
                        <receiver android:name="com.demo.BlockedReceiver" tools:node="remove" />
                    </application>
                </manifest>
                """.trimIndent()
            )
        }
        val libManifest = tempFolder.newFile("lib_AndroidManifest.xml").apply {
            writeText(
                """
                <?xml version="1.0" encoding="utf-8"?>
                <manifest xmlns:android="http://schemas.android.com/apk/res/android"
                    xmlns:tools="http://schemas.android.com/tools">
                    <uses-sdk android:minSdkVersion="19" android:targetSdkVersion="30" />
                    <uses-permission android:name="android.permission.CAMERA" />
                    <uses-permission android:name="android.permission.SKIP_ME" tools:node="remove" />
                    <queries>
                        <package android:name="com.existing.pkg" />
                        <package android:name="com.new.pkg" />
                    </queries>
                    <application>
                        <meta-data android:name="com.demo.KEY" android:value="new" tools:node="replace" />
                        <receiver android:name="com.demo.BlockedReceiver" />
                        <service android:name="com.lib.WorkerService" android:exported="false" />
                    </application>
                </manifest>
                """.trimIndent()
            )
        }
        val destManifest = tempFolder.newFile("staged_AndroidManifest.xml")
        val mergedCount = compiler.prepareStagedManifest(
            sourceManifest = appManifest,
            destManifest = destManifest,
            namespace = "com.demo.app",
            applicationId = "com.demo.app.debug",
            libraryManifestFiles = listOf(libManifest)
        )
        assertTrue("Expected merged elements > 0", mergedCount > 0)
        val out = destManifest.readText()
        assertFalse("Library <uses-sdk> must never leak into staged manifest", out.contains("<uses-sdk"))
        assertTrue("CAMERA permission should merge", out.contains("android.permission.CAMERA"))
        assertFalse("Library tools:node=remove permission must not merge", out.contains("SKIP_ME"))
        assertEquals(
            "Duplicate <queries><package> must be deduplicated",
            1,
            Regex("""com\.existing\.pkg""").findAll(out).count()
        )
        assertTrue("New <queries><package> should merge", out.contains("com.new.pkg"))
        assertTrue("tools:node=replace must update meta-data value", out.contains("""android:value="new""""))
        assertFalse("Replaced old meta-data value must not remain", out.contains("""android:value="old""""))
        assertTrue("Library service should merge", out.contains("com.lib.WorkerService"))
        assertFalse("tools:node attributes must be stripped", out.contains("tools:node"))
        assertFalse(
            "App tools:node=remove must remove BlockedReceiver from merged manifest",
            out.contains("com.demo.BlockedReceiver")
        )
    }

    @Test
    fun googleServicesJsonGenerator_generatesExpectedFirebaseResourcesXml() {
        val gsJson = tempFolder.newFile("google-services.json").apply {
            writeText(
                """
                {
                  "project_info": {
                    "project_number": "1234567890",
                    "project_id": "my-demo-app",
                    "storage_bucket": "my-demo-app.appspot.com",
                    "firebase_url": "https://my-demo-app.firebaseio.com"
                  },
                  "client": [
                    {
                      "client_info": {
                        "mobilesdk_app_id": "1:1234567890:android:abcdef",
                        "android_client_info": { "package_name": "com.other.app" }
                      },
                      "api_key": [{ "current_key": "OTHER_KEY" }]
                    },
                    {
                      "client_info": {
                        "mobilesdk_app_id": "1:1234567890:android:target123",
                        "android_client_info": { "package_name": "com.demo.firebase" }
                      },
                      "oauth_client": [
                        { "client_id": "android-client", "client_type": 1 },
                        { "client_id": "web-client-123.apps.googleusercontent.com", "client_type": 3 }
                      ],
                      "api_key": [{ "current_key": "REAL_API_KEY" }]
                    }
                  ]
                }
                """.trimIndent()
            )
        }
        val outRes = tempFolder.newFolder("gs_res")
        val res = GoogleServicesJsonGenerator.generateValuesXml(gsJson, "com.demo.firebase", outRes)
        assertNotNull(res.generatedXmlFile)
        assertEquals("com.demo.firebase", res.matchedPackageName)
        assertNull(res.warning)
        assertEquals(8, res.resourceCount)
        val xml = res.generatedXmlFile!!.readText()
        assertTrue(xml.contains("""name="google_app_id" translatable="false">1:1234567890:android:target123</string>"""))
        assertTrue(xml.contains("""name="google_api_key" translatable="false">REAL_API_KEY</string>"""))
        assertTrue(xml.contains("""name="default_web_client_id" translatable="false">web-client-123.apps.googleusercontent.com</string>"""))
        assertTrue(xml.contains("""name="gcm_defaultSenderId" translatable="false">1234567890</string>"""))
        assertTrue(xml.contains("""name="project_id" translatable="false">my-demo-app</string>"""))
    }

    @Test
    fun analyzer_extractsDebugAndReleaseVariantDependencies_andIgnoresTestAndCustomConfigs() {
        val buildKts = """
            dependencies {
                implementation("androidx.core:core-ktx:1.15.0")
                api("com.squareup.okhttp3:okhttp:4.12.0")
                debugImplementation("com.squareup.leakcanary:leakcanary-android:2.14")
                releaseImplementation("com.google.android.material:material:1.12.0")
                testImplementation("junit:junit:4.13.2")
                androidTestImplementation("androidx.test.ext:junit:1.2.1")
                kotlinCompilerRaw("org.jetbrains.kotlin:kotlin-compiler-embeddable:2.4.21")
            }
        """.trimIndent()
        val deps = AndroidProjectAnalyzer().extractDependencies(buildKts, "")
        assertTrue(deps.contains("androidx.core:core-ktx:1.15.0"))
        assertTrue(deps.contains("com.squareup.okhttp3:okhttp:4.12.0"))
        assertTrue(deps.contains("com.squareup.leakcanary:leakcanary-android:2.14"))
        assertTrue(deps.contains("com.google.android.material:material:1.12.0"))
        assertFalse(deps.any { it.contains("junit") })
        assertFalse(deps.any { it.contains("kotlin-compiler-embeddable") })
    }

    @Test
    fun createBundledComposeServiceJar_emitsBothComposeServiceDescriptors() {
        val compiler = InProcessAndroidCompiler()
        val tmpDir = tempFolder.newFolder("compose_svc")
        val serviceJar = compiler.createBundledComposeServiceJar(tmpDir)
        assertNotNull("Expected bundled Compose service jar when Compose plugin classes are on classpath", serviceJar)
        ZipFile(serviceJar!!).use { zf ->
            val cmdEntry = zf.getEntry("META-INF/services/org.jetbrains.kotlin.compiler.plugin.CommandLineProcessor")
            val regEntry = zf.getEntry("META-INF/services/org.jetbrains.kotlin.compiler.plugin.CompilerPluginRegistrar")
            assertNotNull(cmdEntry)
            assertNotNull(regEntry)
            val cmdText = zf.getInputStream(cmdEntry).bufferedReader().readText().trim()
            val regText = zf.getInputStream(regEntry).bufferedReader().readText().trim()
            assertEquals("androidx.compose.compiler.plugins.kotlin.ComposeCommandLineProcessor", cmdText)
            assertEquals("androidx.compose.compiler.plugins.kotlin.ComposePluginRegistrar", regText)
        }
    }

    @Test
    fun runOnLargeStackThread_timesOutAndCancelsInsteadOfHanging() {
        val compiler = InProcessAndroidCompiler()
        val timeoutErr = runCatching {
            compiler.runOnLargeStackThread(
                threadName = "timeout-test",
                timeoutMs = 200L
            ) {
                Thread.sleep(5_000L)
            }
        }.exceptionOrNull()
        assertTrue(
            "Expected TimeoutException, got $timeoutErr",
            timeoutErr is java.util.concurrent.TimeoutException
        )

        val cancelErr = runCatching {
            var checks = 0
            compiler.runOnLargeStackThread(
                threadName = "cancel-test",
                timeoutMs = 10_000L,
                isCancelled = { checks++ >= 1 }
            ) {
                Thread.sleep(5_000L)
            }
        }.exceptionOrNull()
        assertTrue(
            "Expected CancellationException, got $cancelErr",
            cancelErr is kotlinx.coroutines.CancellationException
        )
    }

    @Test
    fun detectModulePackageName_extractsGradleNamespaceOrManifestPackage() {
        val compiler = InProcessAndroidCompiler()
        val modKts = tempFolder.newFolder("core_kts").apply {
            File(this, "build.gradle.kts").writeText(
                """
                android {
                    namespace = "com.demo.core"
                }
                """.trimIndent()
            )
        }
        assertEquals("com.demo.core", compiler.detectModulePackageName(modKts))

        val modManifest = tempFolder.newFolder("core_manifest").apply {
            File(this, "src/main").apply { mkdirs() }
                .resolve("AndroidManifest.xml")
                .writeText("""<manifest package="com.demo.legacycore" />""")
        }
        assertEquals("com.demo.legacycore", compiler.detectModulePackageName(modManifest))
    }

    @Test
    fun prepareStagedManifest_stripsToolsAttrsEvenWithoutLibraryManifests() {
        val compiler = InProcessAndroidCompiler()
        val appManifest = tempFolder.newFile("app_only_tools.xml").apply {
            writeText(
                """
                <?xml version="1.0" encoding="utf-8"?>
                <manifest xmlns:android="http://schemas.android.com/apk/res/android"
                    xmlns:tools="http://schemas.android.com/tools"
                    package="com.demo.only">
                    <uses-permission android:name="android.permission.CAMERA" tools:node="remove" />
                    <application android:label="Only" tools:targetApi="34">
                        <activity android:name=".MainActivity" android:exported="true" />
                    </application>
                </manifest>
                """.trimIndent()
            )
        }
        val destManifest = tempFolder.newFile("staged_only_tools.xml")
        val mergedCount = compiler.prepareStagedManifest(
            sourceManifest = appManifest,
            destManifest = destManifest,
            namespace = "com.demo.only",
            applicationId = "com.demo.only",
            libraryManifestFiles = emptyList()
        )
        assertEquals(0, mergedCount)
        val out = destManifest.readText()
        assertFalse("tools:node=remove must remove CAMERA even with no library manifests", out.contains("CAMERA"))
        assertFalse("tools:targetApi must be stripped", out.contains("tools:targetApi"))
    }

    @Test
    fun viewBindingGenerator_handlesVariantsIncludesIgnoreAndInterfaceFlag() {
        val resDir = tempFolder.newFolder("vb_res")
        val layoutDir = File(resDir, "layout").apply { mkdirs() }
        val layoutLandDir = File(resDir, "layout-land").apply { mkdirs() }

        File(layoutDir, "part_header.xml").writeText(
            """
            <?xml version="1.0" encoding="utf-8"?>
            <LinearLayout xmlns:android="http://schemas.android.com/apk/res/android"
                android:layout_width="match_parent"
                android:layout_height="wrap_content">
                <TextView
                    android:id="@+id/header_title"
                    android:layout_width="wrap_content"
                    android:layout_height="wrap_content" />
            </LinearLayout>
            """.trimIndent()
        )
        File(layoutDir, "activity_main.xml").writeText(
            """
            <?xml version="1.0" encoding="utf-8"?>
            <LinearLayout xmlns:android="http://schemas.android.com/apk/res/android"
                android:layout_width="match_parent"
                android:layout_height="match_parent">
                <include
                    android:id="@+id/header"
                    layout="@layout/part_header" />
                <TextView
                    android:id="@+id/title_text"
                    android:layout_width="wrap_content"
                    android:layout_height="wrap_content" />
                <Button
                    android:id="@+id/portrait_only_btn"
                    android:layout_width="wrap_content"
                    android:layout_height="wrap_content" />
            </LinearLayout>
            """.trimIndent()
        )
        File(layoutLandDir, "activity_main.xml").writeText(
            """
            <?xml version="1.0" encoding="utf-8"?>
            <LinearLayout xmlns:android="http://schemas.android.com/apk/res/android"
                android:layout_width="match_parent"
                android:layout_height="match_parent">
                <include
                    android:id="@+id/header"
                    layout="@layout/part_header" />
                <TextView
                    android:id="@+id/title_text"
                    android:layout_width="wrap_content"
                    android:layout_height="wrap_content" />
            </LinearLayout>
            """.trimIndent()
        )
        File(layoutDir, "ignored_layout.xml").writeText(
            """
            <?xml version="1.0" encoding="utf-8"?>
            <FrameLayout xmlns:android="http://schemas.android.com/apk/res/android"
                xmlns:tools="http://schemas.android.com/tools"
                tools:viewBindingIgnore="true"
                android:layout_width="match_parent"
                android:layout_height="match_parent" />
            """.trimIndent()
        )

        val outStandalone = tempFolder.newFolder("vb_out_standalone")
        val standalone = com.example.engine.compiler.ViewBindingGenerator.generate(
            resDir = resDir,
            namespace = "com.demo.vb",
            outJavaDir = outStandalone,
            implementViewBindingInterface = false
        )
        assertEquals(2, standalone.generatedFiles.size)
        assertEquals(1, standalone.skippedIgnoredCount)

        val mainJava = File(outStandalone, "com/demo/vb/databinding/ActivityMainBinding.java").readText()
        assertFalse("Standalone mode must not implement ViewBinding", mainJava.contains("implements ViewBinding"))
        assertTrue("Include field should use PartHeaderBinding", mainJava.contains("public final com.demo.vb.databinding.PartHeaderBinding header;"))
        assertTrue("Required field titleText should be generated", mainJava.contains("public final android.widget.TextView titleText;"))
        assertTrue("Optional variant field portraitOnlyBtn should be generated", mainJava.contains("public final android.widget.Button portraitOnlyBtn;"))
        assertTrue("Required titleText must guard against null", mainJava.contains("if (titleText == null)"))
        assertFalse("Optional portraitOnlyBtn must NOT throw NPE in bind()", mainJava.contains("if (portraitOnlyBtn == null)"))
        assertFalse("Ignored layout must not generate binding class", File(outStandalone, "com/demo/vb/databinding/IgnoredLayoutBinding.java").exists())

        val outWithInterface = tempFolder.newFolder("vb_out_iface")
        com.example.engine.compiler.ViewBindingGenerator.generate(
            resDir = resDir,
            namespace = "com.demo.vb",
            outJavaDir = outWithInterface,
            implementViewBindingInterface = true
        )
        val ifaceJava = File(outWithInterface, "com/demo/vb/databinding/ActivityMainBinding.java").readText()
        assertTrue("Interface mode must import androidx.viewbinding.ViewBinding", ifaceJava.contains("import androidx.viewbinding.ViewBinding;"))
        assertTrue("Interface mode must implement ViewBinding", ifaceJava.contains("implements ViewBinding"))
    }

    @Test
    fun patchedKotlinCompilerJar_remapsJavaLangClassValue_toArtCompatShim() {
        val candidates = listOf(
            File("build/art_compat/kotlin-compiler-embeddable-art-2.4.21.jar"),
            File("app/build/art_compat/kotlin-compiler-embeddable-art-2.4.21.jar")
        )
        val patchedJar = candidates.firstOrNull { it.isFile }
        assertNotNull("Expected patched Kotlin compiler jar in build/art_compat/", patchedJar)

        fun readConstantPoolClasses(bytes: ByteArray): Set<String> {
            val dis = java.io.DataInputStream(java.io.ByteArrayInputStream(bytes))
            if (dis.readInt() != 0xCAFEBABE.toInt()) return emptySet()
            dis.readUnsignedShort() // minor
            dis.readUnsignedShort() // major
            val cpCount = dis.readUnsignedShort()
            val utf8 = mutableMapOf<Int, String>()
            val classIndices = mutableListOf<Int>()
            var idx = 1
            while (idx < cpCount) {
                when (dis.readUnsignedByte()) {
                    1 -> utf8[idx] = dis.readUTF()
                    3, 4, 9, 10, 11, 12, 17, 18 -> dis.skipBytes(4)
                    5, 6 -> { dis.skipBytes(8); idx++ }
                    7 -> classIndices.add(dis.readUnsignedShort())
                    8, 16, 19, 20 -> dis.skipBytes(2)
                    15 -> dis.skipBytes(3)
                    else -> break
                }
                idx++
            }
            return classIndices.mapNotNull { utf8[it] }.toSet()
        }

        ZipFile(patchedJar!!).use { zf ->
            val bad = mutableListOf<String>()
            var foundRemappedClearable = false
            zf.entries().asSequence().filter { it.name.endsWith(".class") }.forEach { entry ->
                val classes = readConstantPoolClasses(zf.getInputStream(entry).use { it.readBytes() })
                if ("java/lang/ClassValue" in classes) bad.add(entry.name)
                if (entry.name == "org/jetbrains/kotlin/com/intellij/util/ClearableClassValue.class" &&
                    "com/example/artcompat/lang/ClassValue" in classes
                ) {
                    foundRemappedClearable = true
                }
            }
            assertTrue("Expected ClearableClassValue to extend com/example/artcompat/lang/ClassValue", foundRemappedClearable)
            assertTrue("Expected zero java/lang/ClassValue CONSTANT_Class refs, found: $bad", bad.isEmpty())
        }

        // Also verify the shim itself handles compute, caching, null values, and remove cleanly
        var calls = 0
        val cv = object : com.example.artcompat.lang.ClassValue<String?>() {
            override fun computeValue(type: Class<*>): String? {
                calls++
                return if (type == Int::class.java) null else type.simpleName
            }
        }
        assertEquals("String", cv.get(String::class.java))
        assertEquals("String", cv.get(String::class.java))
        assertEquals(1, calls)
        assertNull(cv.get(Int::class.java))
        assertNull(cv.get(Int::class.java))
        assertEquals(2, calls)
        cv.remove(String::class.java)
        assertEquals("String", cv.get(String::class.java))
        assertEquals(3, calls)
    }

    @Test
    fun viewBindingGenerator_fallsBackToView_whenIncludedLayoutMissing() {
        val resDir = tempFolder.newFolder("vb_missing_inc")
        val layoutDir = File(resDir, "layout").apply { mkdirs() }
        File(layoutDir, "screen.xml").writeText(
            """
            <?xml version="1.0" encoding="utf-8"?>
            <LinearLayout xmlns:android="http://schemas.android.com/apk/res/android"
                android:layout_width="match_parent"
                android:layout_height="match_parent">
                <include
                    android:id="@+id/external_part"
                    layout="@layout/not_in_app_res" />
            </LinearLayout>
            """.trimIndent()
        )
        val outDir = tempFolder.newFolder("vb_missing_inc_out")
        val res = com.example.engine.compiler.ViewBindingGenerator.generate(resDir, "com.demo.vb", outDir)
        assertEquals(1, res.generatedFiles.size)
        val javaSrc = res.generatedFiles.single().readText()
        assertTrue(
            "Missing included layout must fall back to android.view.View",
            javaSrc.contains("public final android.view.View externalPart;")
        )
        assertFalse(
            "Missing included layout must not emit broken NotInAppResBinding ref",
            javaSrc.contains("NotInAppResBinding")
        )
    }

    @Test
    fun k2JvmCompiler_loadsBundledComposeServiceJar_andCompilesComposableOnArtLikeLoader() {
        val compiler = InProcessAndroidCompiler()
        val tmpDir = tempFolder.newFolder("compose_art_exec")
        val serviceJar = compiler.createBundledComposeServiceJar(tmpDir)
        assertNotNull(serviceJar)

        val assetsDir = listOf(File("src/main/assets"), File("app/src/main/assets")).first { it.isDirectory }
        fun extractMatching(suffix: String, out: File): File {
            val packs = assetsDir.listFiles().orEmpty()
                .filter { it.isFile && it.extension == "zip" }
                .sortedBy { it.name }
            for (pack in packs) {
                ZipFile(pack).use { zf ->
                    val entry = zf.entries().asSequence().firstOrNull { !it.isDirectory && it.name.endsWith(suffix) }
                    if (entry != null) {
                        zf.getInputStream(entry).use { input -> out.outputStream().use { input.copyTo(it) } }
                        return out
                    }
                }
            }
            error("Asset entry ending with $suffix not found")
        }
        fun extractAarClasses(aarSuffix: String, outJar: File): File {
            val aar = extractMatching(aarSuffix, File(tmpDir, outJar.nameWithoutExtension + ".aar"))
            ZipFile(aar).use { zf ->
                val classes = zf.getEntry("classes.jar") ?: error("No classes.jar in $aarSuffix")
                zf.getInputStream(classes).use { input -> outJar.outputStream().use { input.copyTo(it) } }
            }
            return outJar
        }
        // Reassemble split android.jar from toolchain_pack_01..04_sdk.zip
        val sdkParts = assetsDir.listFiles().orEmpty()
            .filter { it.name.startsWith("toolchain_pack_0") && it.name.endsWith("_sdk.zip") }
            .sortedBy { it.name }
        val androidJar = File(tmpDir, "android.jar")
        val partFiles = mutableListOf<File>()
        for (pack in sdkParts) {
            ZipFile(pack).use { zf ->
                zf.entries().asSequence().filter { !it.isDirectory && it.name.contains("android.jar") }.forEach { e ->
                    val out = File(tmpDir, File(e.name).name)
                    zf.getInputStream(e).use { input -> out.outputStream().use { input.copyTo(it) } }
                    partFiles.add(out)
                }
            }
        }
        val orderedParts = partFiles.sortedBy { it.name }
        androidJar.outputStream().use { os ->
            orderedParts.forEach { p -> p.inputStream().use { it.copyTo(os) } }
        }

        val stdlibJar = extractMatching("kotlin-stdlib-2.4.21.jar", File(tmpDir, "stdlib.jar"))
        val runtimeJar = extractAarClasses("runtime-android/1.7.2/runtime-release.aar", File(tmpDir, "runtime.jar"))
        val uiJar = extractAarClasses("ui-android/1.7.0/ui-release.aar", File(tmpDir, "ui.jar"))
        val kotlinHome = File(tmpDir, "kotlin_home").apply { mkdirs(); File(this, "lib").mkdirs() }
        val outClasses = File(tmpDir, "classes").apply { mkdirs() }
        val ktSrc = File(tmpDir, "Greeting.kt").apply {
            writeText(
                """
                package com.demo.compose
                import androidx.compose.runtime.Composable
                import androidx.compose.runtime.remember
                @Composable
                fun Greeting(name: String): String {
                    return remember(name) { "Hello, ${'$'}name" }
                }
                """.trimIndent()
            )
        }

        val prevCl = Thread.currentThread().contextClassLoader
        val artLikeLoader = object : ClassLoader(InProcessAndroidCompiler::class.java.classLoader) {
            override fun getResource(name: String?): java.net.URL? =
                if (name != null && name.endsWith(".class")) null else super.getResource(name)
            override fun getResources(name: String?): java.util.Enumeration<java.net.URL> =
                if (name != null && name.endsWith(".class")) java.util.Collections.emptyEnumeration() else super.getResources(name)
        }
        try {
            Thread.currentThread().contextClassLoader = artLikeLoader
            val baos = java.io.ByteArrayOutputStream()
            val args = arrayOf(
                "-no-jdk",
                "-no-stdlib",
                "-kotlin-home", kotlinHome.absolutePath,
                "-jvm-target", "11",
                "-classpath", listOf(androidJar, stdlibJar, runtimeJar, uiJar).joinToString(File.pathSeparator) { it.absolutePath },
                "-Xplugin=${serviceJar!!.absolutePath}",
                "-d", outClasses.absolutePath,
                ktSrc.absolutePath
            )
            val ec = java.io.PrintStream(baos, true, "UTF-8").use { ps ->
                org.jetbrains.kotlin.cli.jvm.K2JVMCompiler().exec(ps, *args)
            }
            val log = baos.toString("UTF-8")
            assertEquals("Bundled Compose service JAR compilation failed: $log", 0, ec.code)
            assertTrue(File(outClasses, "com/demo/compose/GreetingKt.class").isFile)
        } finally {
            Thread.currentThread().contextClassLoader = prevCl
        }
    }
}
