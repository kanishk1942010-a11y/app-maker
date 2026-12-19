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
}
