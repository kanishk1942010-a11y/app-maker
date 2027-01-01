package com.example

import com.example.engine.aab.LocalAabBuilder
import com.example.engine.analyzer.AndroidProjectAnalyzer
import com.example.engine.build.BuildPreflight
import com.example.engine.compiler.InProcessAndroidCompiler
import com.example.engine.gradle.ArtifactVerifier
import com.example.engine.gradle.OfflineDependencyResolver
import com.example.engine.signing.LocalSigningKeyManager
import com.example.model.DetectedProjectInfo
import com.example.model.ProjectType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.FileOutputStream
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

class BuilderCompletenessUnitTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun baseProjectInfo(
        minSdk: Int = 24,
        deps: List<String> = emptyList(),
        plugins: List<String> = emptyList()
    ) = DetectedProjectInfo(
        projectType = ProjectType.KOTLIN_ANDROID_GRADLE,
        projectRootPath = tempFolder.root.absolutePath,
        appModuleName = "app",
        applicationId = "com.test.sample",
        namespace = "com.test.sample",
        minSdk = minSdk,
        targetSdk = 36,
        compileSdk = 36,
        versionName = "1.0",
        versionCode = 1,
        kotlinFileCount = 1,
        javaFileCount = 0,
        xmlResourceCount = 1,
        localLibCount = 0,
        gradleWrapperVersion = "9.0",
        agpVersion = null,
        kotlinPluginVersion = "2.4.21",
        usesCompose = false,
        modules = listOf(":app"),
        declaredDependencies = deps,
        appliedPlugins = plugins,
        manifestPermissions = emptyList(),
        warnings = emptyList()
    )

    @Test
    fun multidex_isIgnoredOnMinSdk21Plus_andFlaggedOnLegacyMinSdk() {
        val m2 = tempFolder.newFolder("m2_multidex")
        val resolver = OfflineDependencyResolver()

        val modern = resolver.verifyOfflineDependencies(
            baseProjectInfo(
                minSdk = 24,
                deps = listOf("androidx.multidex:multidex:2.0.1")
            ),
            m2RepositoryDir = m2
        )
        assertTrue("androidx.multidex should be skipped cleanly on minSdk 24", modern.isResolved)
        assertTrue(modern.missingDependencies.isEmpty())
        assertTrue(modern.ignoredDependencies.any { it.contains("androidx.multidex:multidex:2.0.1") })

        val legacy = resolver.verifyOfflineDependencies(
            baseProjectInfo(
                minSdk = 19,
                deps = listOf("androidx.multidex:multidex:2.0.1")
            ),
            m2RepositoryDir = m2
        )
        assertFalse("androidx.multidex must remain required on minSdk 19", legacy.isResolved)
        assertTrue(legacy.missingDependencies.contains("androidx.multidex:multidex:2.0.1"))
    }

    @Test
    fun unbundledLibraries_reportAdsAndFirebaseCorrectly() {
        val hints = OfflineDependencyResolver.findUnbundledLibraryHints(
            listOf(
                "com.google.android.gms:play-services-ads:23.6.0",
                "com.google.firebase:firebase-bom:33.7.0",
                "com.google.firebase:firebase-ai:16.0.0",
                "com.google.firebase:firebase-appcheck:18.0.0",
                "com.google.android.material:material:1.12.0",
                "androidx.camera:camera-core:1.4.0",
                "com.github.bumptech.glide:glide:4.16.0",
                "com.google.dagger:hilt-android:2.52"
            )
        )
        assertEquals(8, hints.size)
        assertTrue(hints.any { it.contains("play-services-ads") })
        assertTrue(hints.any { it.contains("firebase-ai") })
        assertTrue(hints.any { it.contains("Material Components") })
    }

    @Test
    fun manifestMerge_mergesPermissionsQueriesComponents_dedupes_andHonorsRemoveAndAppPriority() {
        val compiler = InProcessAndroidCompiler()
        val appManifest = tempFolder.newFile("app_manifest.xml").apply {
            writeText(
                """
                <?xml version="1.0" encoding="utf-8"?>
                <manifest xmlns:android="http://schemas.android.com/apk/res/android"
                    xmlns:tools="http://schemas.android.com/tools"
                    package="com.example.host">
                    <uses-permission android:name="android.permission.INTERNET" />
                    <uses-permission android:name="android.permission.ACCESS_NETWORK_STATE" tools:node="remove" />
                    <application android:label="HostApp">
                        <activity android:name=".MainActivity" android:exported="true" />
                        <meta-data android:name="com.lib.key" android:value="app-wins" />
                    </application>
                </manifest>
                """.trimIndent()
            )
        }
        val libManifest = tempFolder.newFile("lib_manifest.xml").apply {
            writeText(
                """
                <?xml version="1.0" encoding="utf-8"?>
                <manifest xmlns:android="http://schemas.android.com/apk/res/android"
                    package="com.example.lib">
                    <uses-permission android:name="android.permission.INTERNET" />
                    <uses-permission android:name="android.permission.ACCESS_NETWORK_STATE" />
                    <uses-permission android:name="android.permission.WAKE_LOCK" />
                    <queries>
                        <intent>
                            <action android:name="android.intent.action.VIEW" />
                        </intent>
                    </queries>
                    <application>
                        <service android:name="com.example.lib.SyncService" android:exported="false" />
                        <provider
                            android:name="com.example.lib.InitProvider"
                            android:authorities="${'$'}{applicationId}.libinit"
                            android:exported="false" />
                        <meta-data android:name="com.lib.key" android:value="lib-loses" />
                    </application>
                </manifest>
                """.trimIndent()
            )
        }
        val staged = File(tempFolder.root, "staged_manifest.xml")
        val mergedCount = compiler.prepareStagedManifest(
            sourceManifest = appManifest,
            destManifest = staged,
            namespace = "com.example.host",
            applicationId = "com.example.host.debug",
            libraryManifestFiles = listOf(libManifest)
        )
        assertTrue("Expected merged elements, got $mergedCount", mergedCount >= 4)
        val out = staged.readText()
        assertTrue("WAKE_LOCK permission must be merged", out.contains("android.permission.WAKE_LOCK"))
        assertEquals(
            "INTERNET permission must not be duplicated",
            1,
            Regex("""android\.permission\.INTERNET""").findAll(out).count()
        )
        assertEquals(
            "tools:node='remove' must remove ACCESS_NETWORK_STATE from the final merged manifest",
            0,
            Regex("""android\.permission\.ACCESS_NETWORK_STATE""").findAll(out).count()
        )
        assertTrue("queries block must be merged", out.contains("<queries>"))
        assertTrue("service must be merged", out.contains("com.example.lib.SyncService"))
        assertTrue(
            "provider placeholder must resolve to applicationId",
            out.contains("com.example.host.debug.libinit")
        )
        assertTrue("app meta-data must win over library meta-data", out.contains("app-wins"))
        assertFalse("library meta-data value must not override app", out.contains("lib-loses"))
    }

    @Test
    fun manifestMerger_mergesPermissionsAndInitializationProviderMetadata() {
        val compiler = InProcessAndroidCompiler()
        val appManifest = tempFolder.newFile("app_startup.xml").apply {
            writeText(
                """
                <?xml version="1.0" encoding="utf-8"?>
                <manifest xmlns:android="http://schemas.android.com/apk/res/android"
                    package="com.example.compose">
                    <application android:label="ComposeApp">
                        <activity android:name=".MainActivity" android:exported="true" />
                    </application>
                </manifest>
                """.trimIndent()
            )
        }
        val coreManifest = tempFolder.newFile("core_manifest.xml").apply {
            writeText(
                """
                <?xml version="1.0" encoding="utf-8"?>
                <manifest xmlns:android="http://schemas.android.com/apk/res/android"
                    package="androidx.core">
                    <permission
                        android:name="${'$'}{applicationId}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION"
                        android:protectionLevel="signature" />
                    <uses-permission android:name="${'$'}{applicationId}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION" />
                </manifest>
                """.trimIndent()
            )
        }
        val startupManifest = tempFolder.newFile("startup_manifest.xml").apply {
            writeText(
                """
                <?xml version="1.0" encoding="utf-8"?>
                <manifest xmlns:android="http://schemas.android.com/apk/res/android"
                    xmlns:tools="http://schemas.android.com/tools"
                    package="androidx.startup">
                    <application>
                        <provider
                            android:name="androidx.startup.InitializationProvider"
                            android:authorities="${'$'}{applicationId}.androidx-startup"
                            android:exported="false"
                            tools:node="merge" />
                    </application>
                </manifest>
                """.trimIndent()
            )
        }
        val emojiManifest = tempFolder.newFile("emoji_manifest.xml").apply {
            writeText(
                """
                <?xml version="1.0" encoding="utf-8"?>
                <manifest xmlns:android="http://schemas.android.com/apk/res/android"
                    xmlns:tools="http://schemas.android.com/tools"
                    package="androidx.emoji2">
                    <application>
                        <provider
                            android:name="androidx.startup.InitializationProvider"
                            android:authorities="${'$'}{applicationId}.androidx-startup"
                            android:exported="false"
                            tools:node="merge">
                            <meta-data
                                android:name="androidx.emoji2.text.EmojiCompatInitializer"
                                android:value="androidx.startup" />
                        </provider>
                    </application>
                </manifest>
                """.trimIndent()
            )
        }
        val lifecycleManifest = tempFolder.newFile("lifecycle_manifest.xml").apply {
            writeText(
                """
                <?xml version="1.0" encoding="utf-8"?>
                <manifest xmlns:android="http://schemas.android.com/apk/res/android"
                    xmlns:tools="http://schemas.android.com/tools"
                    package="androidx.lifecycle.process">
                    <application>
                        <provider
                            android:name="androidx.startup.InitializationProvider"
                            android:authorities="${'$'}{applicationId}.androidx-startup"
                            android:exported="false"
                            tools:node="merge">
                            <meta-data
                                android:name="androidx.lifecycle.ProcessLifecycleInitializer"
                                android:value="androidx.startup" />
                        </provider>
                    </application>
                </manifest>
                """.trimIndent()
            )
        }
        val staged = File(tempFolder.root, "staged_startup.xml")
        compiler.prepareStagedManifest(
            sourceManifest = appManifest,
            destManifest = staged,
            namespace = "com.example.compose",
            applicationId = "com.example.compose.app",
            libraryManifestFiles = listOf(coreManifest, startupManifest, emojiManifest, lifecycleManifest)
        )
        val out = staged.readText()
        assertTrue(
            "core <permission> must be merged with substituted applicationId",
            out.contains("<permission") && out.contains("com.example.compose.app.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
        )
        assertTrue(
            "core <uses-permission> must be merged",
            out.contains("<uses-permission")
        )
        assertEquals(
            "InitializationProvider must appear exactly once",
            1,
            Regex("""androidx\.startup\.InitializationProvider""").findAll(out).count()
        )
        assertTrue(
            "EmojiCompatInitializer meta-data must be merged into existing provider",
            out.contains("androidx.emoji2.text.EmojiCompatInitializer")
        )
        assertTrue(
            "ProcessLifecycleInitializer meta-data must be merged into existing provider",
            out.contains("androidx.lifecycle.ProcessLifecycleInitializer")
        )
        assertFalse(
            "tools:node must be stripped from merged nodes",
            out.contains("tools:node=")
        )
    }

    @Test
    fun analyzer_collectsMultiModuleDependencies_andDoesNotTruncateAt80() {
        val root = tempFolder.newFolder("multimod")
        File(root, "settings.gradle.kts").writeText("""include(":app", ":core")""")
        val appDir = File(root, "app").apply { mkdirs() }
        val coreDir = File(root, "core").apply { mkdirs() }
        File(appDir, "src/main").apply { mkdirs() }
        File(appDir, "src/main/AndroidManifest.xml").writeText(
            """<manifest package="com.multi.app"><application /></manifest>"""
        )

        val manyDeps = (1..95).joinToString("\n") { i ->
            """    implementation("com.example.lib:artifact-$i:1.0.0")"""
        }
        File(appDir, "build.gradle.kts").writeText(
            """
            plugins {
                id("com.android.application")
                id("org.jetbrains.kotlin.plugin.serialization")
                id("kotlin-parcelize")
                id("androidx.navigation.safeargs.kotlin")
            }
            android {
                namespace = "com.multi.app"
                compileSdk = 36
                defaultConfig {
                    applicationId = "com.multi.app"
                    minSdk = 24
                    multiDexEnabled = true
                }
                buildFeatures {
                    viewBinding = true
                    dataBinding = true
                }
                compileOptions {
                    isCoreLibraryDesugaringEnabled = true
                }
            }
            dependencies {
                implementation(project(":core"))
            $manyDeps
            }
            """.trimIndent()
        )
        File(coreDir, "build.gradle.kts").writeText(
            """
            plugins { id("com.android.library") }
            dependencies {
                api("org.example:from-core:2.1.0")
                coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.1.4")
            }
            """.trimIndent()
        )

        val info = AndroidProjectAnalyzer().analyze(root)
        assertTrue("Expected > 80 deps without truncation, got ${info.declaredDependencies.size}", info.declaredDependencies.size >= 96)
        assertTrue(info.declaredDependencies.contains("org.example:from-core:2.1.0"))
        assertTrue(info.usesViewBinding)
        assertTrue(info.usesDataBinding)
        assertTrue(info.usesParcelize)
        assertTrue(info.usesKotlinSerialization)
        assertTrue(info.usesSafeArgs)
        assertTrue(info.usesCoreLibraryDesugaring)
        assertTrue(info.usesMultidex)

        val preflight = BuildPreflight.checkUnsupportedFeatures(info)
        val codes = preflight.map { it.code }.toSet()
        assertTrue("VIEW_BINDING_ON_DEVICE" in codes)
        assertFalse("VIEW_BINDING_UNSUPPORTED" in codes)
        val vbIssue = preflight.first { it.code == "VIEW_BINDING_ON_DEVICE" }
        assertEquals(BuildPreflight.Severity.WARN, vbIssue.severity)
        assertTrue("DATA_BINDING_ON_DEVICE" in codes)
        assertFalse("DATA_BINDING_UNSUPPORTED" in codes)
        assertEquals(BuildPreflight.Severity.WARN, preflight.first { it.code == "DATA_BINDING_ON_DEVICE" }.severity)
        assertTrue("PARCELIZE_UNSUPPORTED" in codes)
        assertTrue("KOTLIN_SERIALIZATION_UNSUPPORTED" in codes)
        assertTrue("SAFE_ARGS_ON_DEVICE" in codes)
        assertFalse("SAFE_ARGS_UNSUPPORTED" in codes)
        assertEquals(BuildPreflight.Severity.WARN, preflight.first { it.code == "SAFE_ARGS_ON_DEVICE" }.severity)
        assertTrue("CORE_LIBRARY_DESUGARING_UNSUPPORTED" in codes)
        assertTrue("MULTIDEX_NOT_NEEDED_MIN_SDK_21" in codes)
    }

    @Test
    fun abiFilters_keepOnlySelectedAbisInApkAndAab_andEmptyMeansUniversal() {
        val resZip = tempFolder.newFile("res.zip")
        ZipOutputStream(FileOutputStream(resZip)).use { zos ->
            zos.putNextEntry(ZipEntry("AndroidManifest.xml"))
            zos.write("manifest".toByteArray())
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("resources.pb"))
            zos.write("proto".toByteArray())
            zos.closeEntry()
        }
        val dex = tempFolder.newFile("classes.dex").apply { writeBytes(ByteArray(32) { 1 }) }
        val jniDir = tempFolder.newFolder("jni")
        for (abi in listOf("arm64-v8a", "armeabi-v7a", "x86_64")) {
            val d = File(jniDir, abi).apply { mkdirs() }
            File(d, "libnative.so").writeBytes(ByteArray(16) { 2 })
        }

        val compiler = InProcessAndroidCompiler()
        val filteredApk = File(tempFolder.root, "filtered.apk")
        compiler.assembleApkArchive(resZip, listOf(dex), emptyList(), listOf(jniDir), filteredApk, setOf("arm64-v8a"))
        ZipFile(filteredApk).use { zf ->
            val libs = zf.entries().toList().map { it.name }.filter { it.startsWith("lib/") }
            assertEquals(listOf("lib/arm64-v8a/libnative.so"), libs)
        }

        val universalApk = File(tempFolder.root, "universal.apk")
        compiler.assembleApkArchive(resZip, listOf(dex), emptyList(), listOf(jniDir), universalApk, emptySet())
        ZipFile(universalApk).use { zf ->
            val libs = zf.entries().toList().map { it.name }.filter { it.startsWith("lib/") }.sorted()
            assertEquals(
                listOf("lib/arm64-v8a/libnative.so", "lib/armeabi-v7a/libnative.so", "lib/x86_64/libnative.so"),
                libs
            )
        }

        val filteredAab = File(tempFolder.root, "filtered.aab")
        LocalAabBuilder().buildUnsignedAab(resZip, listOf(dex), emptyList(), listOf(jniDir), filteredAab, setOf("x86_64"))
        ZipFile(filteredAab).use { zf ->
            val libs = zf.entries().toList().map { it.name }.filter { it.startsWith("base/lib/") }
            assertEquals(listOf("base/lib/x86_64/libnative.so"), libs)
        }
    }

    @Test
    fun aabVerifier_validatesGeneratedAab_andRejectsCorruptBundleConfig() {
        val mgr = LocalSigningKeyManager()
        val identity = mgr.ensureLocalUploadJks(File(tempFolder.root, "upload.jks"))
        val protoZip = tempFolder.newFile("proto.zip")
        ZipOutputStream(FileOutputStream(protoZip)).use { zos ->
            zos.putNextEntry(ZipEntry("AndroidManifest.xml"))
            zos.write(ByteArray(32) { 0x0A })
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("resources.pb"))
            zos.write(ByteArray(32) { 0x12 })
            zos.closeEntry()
        }
        val dex = File(tempFolder.newFolder("aab_dex"), "classes.dex").apply { writeBytes(ByteArray(64) { 0x22 }) }
        val signedAab = File(tempFolder.root, "signed.aab")
        val tmpDir = tempFolder.newFolder("aab_tmp")

        LocalAabBuilder().buildAndSignAab(protoZip, listOf(dex), emptyList(), emptyList(), signedAab, identity, tmpDir)
        val okOutcome = ArtifactVerifier().verifyAab(signedAab)
        assertTrue("Expected valid AAB, got: ${okOutcome.reason}", okOutcome.isValid)

        val badAab = File(tempFolder.root, "bad_bc.aab")
        ZipOutputStream(FileOutputStream(badAab)).use { zos ->
            zos.putNextEntry(ZipEntry("BundleConfig.pb"))
            zos.write("NOT_PROTO".toByteArray())
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("base/manifest/AndroidManifest.xml"))
            zos.write(ByteArray(16) { 1 })
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("base/resources.pb"))
            zos.write(ByteArray(16) { 1 })
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("base/dex/classes.dex"))
            zos.write(ByteArray(64) { 1 })
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("META-INF/MANIFEST.MF"))
            zos.write("Manifest-Version: 1.0\r\n".toByteArray())
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("META-INF/UPLOAD.SF"))
            zos.write("Signature-Version: 1.0\r\n".toByteArray())
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("META-INF/UPLOAD.RSA"))
            zos.write(ByteArray(128) { 9 })
            zos.closeEntry()
        }
        val badOutcome = ArtifactVerifier().verifyAab(badAab)
        assertFalse("Corrupt BundleConfig.pb must fail verification", badOutcome.isValid)
    }

    @Test
    fun customKeystoreImport_importsValidPkcs12_andPreservesExistingOnFailure() {
        val mgr = LocalSigningKeyManager()
        val kpGen = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }
        val kp = kpGen.generateKeyPair()
        val cert = mgr.createSelfSignedCertificate(kp, "CN=Release Test")

        val sourceKs = File(tempFolder.root, "my_release.p12")
        val ks = KeyStore.getInstance("PKCS12")
        ks.load(null, "storeSecret1".toCharArray())
        ks.setKeyEntry("myalias", kp.private, "storeSecret1".toCharArray(), arrayOf(cert))
        sourceKs.outputStream().use { ks.store(it, "storeSecret1".toCharArray()) }

        val destKs = File(tempFolder.root, "imported/custom_upload.keystore")
        val firstImport = mgr.importCustomKeystore(
            sourceFile = sourceKs,
            destFile = destKs,
            storePassword = "storeSecret1",
            alias = "myalias",
            keyPassword = null,
            displayName = "my_release.p12"
        )
        assertTrue("Valid keystore import failed: ${firstImport.exceptionOrNull()}", firstImport.isSuccess)
        val importedId = firstImport.getOrThrow()
        assertEquals("myalias", importedId.alias)
        assertTrue(importedId.isCustomKeystore)

        val reloaded = mgr.loadCustomKeystore(destKs)
        assertNotNull(reloaded)
        assertEquals(importedId.sha256Fingerprint, reloaded?.sha256Fingerprint)

        // Wrong password must fail without erasing existing imported keystore
        val wrongPw = mgr.importCustomKeystore(sourceKs, destKs, "WRONG_PW", "myalias", null)
        assertTrue(wrongPw.isFailure)
        assertEquals(importedId.sha256Fingerprint, mgr.loadCustomKeystore(destKs)?.sha256Fingerprint)

        // Wrong alias must fail without erasing existing imported keystore
        val wrongAlias = mgr.importCustomKeystore(sourceKs, destKs, "storeSecret1", "no_such_alias", null)
        assertTrue(wrongAlias.isFailure)
        assertNotNull(mgr.getCustomKeystoreSummary(destKs))

        mgr.clearCustomKeystore(destKs)
        assertNull(mgr.loadCustomKeystore(destKs))
        assertNull(mgr.getCustomKeystoreSummary(destKs))
    }

    @Test
    fun java9PlusApiDetector_matchesAndroid36SurfaceAndIgnoresCommentsStrings() {
        val compiler = InProcessAndroidCompiler()
        val sample = tempFolder.newFile("ApiSample.java").apply {
            writeText(
                """
                package com.test;
                import java.util.*;
                import java.nio.file.*;
                class ApiSample {
                    // List.of("comment") should be ignored
                    String s = "Map.of(1, 2) Path.of(\"x\") Files.readString(p)";
                    void test(Optional<String> optionalValue, List<String> items) {
                        if (items.isEmpty()) return;
                        List<String> a = List.of("x");
                        boolean b = s.isBlank();
                        Path p = Path.of("foo");
                        String content = Files.readString(p);
                        if (optionalValue.isEmpty()) return;
                    }
                }
                """.trimIndent()
            )
        }

        val findingsMin24 = compiler.detectJava9PlusApis(listOf(sample), minSdk = 24)
        val labels24 = findingsMin24.map { it.feature }
        assertTrue(labels24.any { it.contains("Files.readString") })
        assertTrue(labels24.any { it.contains("List.of") })
        assertTrue(labels24.any { it.contains("String Java 11+") })
        assertTrue(labels24.any { it.contains("Path.of") })
        assertTrue(labels24.any { it.contains("Optional.isEmpty") })
        // Comments & strings must not trigger Map.of
        assertFalse(labels24.any { it.contains("Map.of") })

        val findingsMin34 = compiler.detectJava9PlusApis(listOf(sample), minSdk = 34)
        val labels34 = findingsMin34.map { it.feature }
        assertTrue("Files.readString missing even on API 36", labels34.any { it.contains("Files.readString") })
        assertFalse("List.of supported on minSdk 34", labels34.any { it.contains("List.of") })
        assertFalse("Path.of supported on minSdk 34", labels34.any { it.contains("Path.of") })
    }

    @Test
    fun collectMergedServiceProviders_andAssembleApkArchive_includesResourcesAndServices() {
        val compiler = InProcessAndroidCompiler()
        val jar1 = tempFolder.newFile("dep1.jar")
        java.util.zip.ZipOutputStream(jar1.outputStream()).use { zos ->
            zos.putNextEntry(java.util.zip.ZipEntry("META-INF/services/kotlinx.coroutines.internal.MainDispatcherFactory"))
            zos.write("# comment\ncom.a.Factory1\n".toByteArray(Charsets.UTF_8))
            zos.closeEntry()
        }
        val jar2 = tempFolder.newFile("dep2.jar")
        java.util.zip.ZipOutputStream(jar2.outputStream()).use { zos ->
            zos.putNextEntry(java.util.zip.ZipEntry("META-INF/services/kotlinx.coroutines.internal.MainDispatcherFactory"))
            zos.write("com.a.Factory1\ncom.b.Factory2\n".toByteArray(Charsets.UTF_8))
            zos.closeEntry()
        }
        val resDir = tempFolder.newFolder("java_res")
        File(resDir, "META-INF/services").apply { mkdirs() }
            .resolve("kotlinx.coroutines.internal.MainDispatcherFactory")
            .writeText("com.c.AppFactory\n")
        File(resDir, "META-INF").mkdirs()
        File(resDir, "META-INF/MANIFEST.MF").writeText("Manifest-Version: 1.0\n")
        File(resDir, "config/defaults.json").apply { parentFile?.mkdirs() }.writeText("""{"ok":true}""")

        val merged = compiler.collectMergedServiceProviders(listOf(jar1, jar2), listOf(resDir))
        val svcPath = "META-INF/services/kotlinx.coroutines.internal.MainDispatcherFactory"
        assertTrue(svcPath in merged)
        val lines = String(merged.getValue(svcPath), Charsets.UTF_8).lines().filter { it.isNotBlank() }
        assertEquals(listOf("com.a.Factory1", "com.b.Factory2", "com.c.AppFactory"), lines)

        val resApk = tempFolder.newFile("res.apk")
        java.util.zip.ZipOutputStream(resApk.outputStream()).use { zos ->
            zos.putNextEntry(java.util.zip.ZipEntry("AndroidManifest.xml"))
            zos.write(byteArrayOf(0x03, 0x00, 0x08, 0x00))
            zos.closeEntry()
            val arsc = byteArrayOf(1, 2, 3, 4)
            zos.putNextEntry(java.util.zip.ZipEntry("resources.arsc").apply {
                method = java.util.zip.ZipEntry.STORED
                size = arsc.size.toLong()
                compressedSize = arsc.size.toLong()
                crc = java.util.zip.CRC32().apply { update(arsc) }.value
            })
            zos.write(arsc)
            zos.closeEntry()
        }
        val dex = tempFolder.newFile("classes.dex").apply { writeBytes(byteArrayOf(0x64, 0x65, 0x78, 0x0A)) }
        val jniDir = tempFolder.newFolder("jniLibs").apply {
            File(this, "arm64-v8a").apply { mkdirs() }.resolve("libnative.so").writeBytes(ByteArray(32) { it.toByte() })
            File(this, "x86_64").apply { mkdirs() }.resolve("libnative.so").writeBytes(ByteArray(32) { it.toByte() })
        }
        val destApk = File(tempFolder.root, "out.apk")
        compiler.assembleApkArchive(
            resourcesApk = resApk,
            dexFiles = listOf(dex),
            assetsDirs = emptyList(),
            jniLibDirs = listOf(jniDir),
            destApk = destApk,
            abiFilters = setOf("arm64-v8a"),
            javaResourceDirs = listOf(resDir),
            mergedServices = merged
        )

        java.util.zip.ZipFile(destApk).use { zf ->
            assertNotNull(zf.getEntry("classes.dex"))
            assertNotNull(zf.getEntry("lib/arm64-v8a/libnative.so"))
            assertNull(zf.getEntry("lib/x86_64/libnative.so"))
            assertEquals(java.util.zip.ZipEntry.STORED, zf.getEntry("lib/arm64-v8a/libnative.so").method)
            assertEquals(java.util.zip.ZipEntry.STORED, zf.getEntry("resources.arsc").method)
            assertNotNull(zf.getEntry("config/defaults.json"))
            assertNull(zf.getEntry("META-INF/MANIFEST.MF"))
            val svcText = zf.getInputStream(zf.getEntry(svcPath)).bufferedReader().readText()
            assertTrue(svcText.contains("com.c.AppFactory"))
        }
    }

    @Test
    fun aabBuilder_streamsServicesAndResources_andSignsValidly() {
        val aabBuilder = com.example.engine.aab.LocalAabBuilder()
        val protoZip = tempFolder.newFile("proto_res.apk")
        java.util.zip.ZipOutputStream(protoZip.outputStream()).use { zos ->
            zos.putNextEntry(java.util.zip.ZipEntry("AndroidManifest.xml"))
            zos.write("<manifest/>".toByteArray())
            zos.closeEntry()
            zos.putNextEntry(java.util.zip.ZipEntry("resources.pb"))
            zos.write(byteArrayOf(0x0A, 0x01, 0x00))
            zos.closeEntry()
        }
        val dex = tempFolder.newFile("classes.dex").apply { writeBytes(byteArrayOf(0x64, 0x65, 0x78, 0x0A)) }
        val resDir = tempFolder.newFolder("aab_java_res").apply {
            resolve("hello.properties").writeText("k=v")
        }
        val services = mapOf("META-INF/services/com.example.Svc" to "com.example.Impl\n".toByteArray())
        val signedAab = File(tempFolder.root, "streamed.aab")
        val ksFile = File(tempFolder.root, "upload.jks")
        val id = com.example.engine.signing.LocalSigningKeyManager().ensureLocalUploadJks(ksFile)

        val sig = aabBuilder.buildAndSignAab(
            protoResourcesZip = protoZip,
            dexFiles = listOf(dex),
            assetsDirs = emptyList(),
            jniLibDirs = emptyList(),
            outputSignedAab = signedAab,
            identity = id,
            tempDir = tempFolder.newFolder("aab_tmp"),
            javaResourceDirs = listOf(resDir),
            mergedServices = services
        )
        assertTrue(sig.signed)
        assertTrue(com.example.engine.gradle.ArtifactVerifier().verifyAab(signedAab).isValid)
        java.util.zip.ZipFile(signedAab).use { zf ->
            assertNotNull(zf.getEntry("base/root/META-INF/services/com.example.Svc"))
            assertNotNull(zf.getEntry("base/root/hello.properties"))
        }
    }

    @Test
    fun offlineResolver_includesSubmoduleLibsJarsAndAars() {
        val root = tempFolder.newFolder("submod_libs")
        File(root, "app").mkdirs()
        val subLibs = File(root, "core/libs").apply { mkdirs() }
        val localJar = File(subLibs, "helper.jar")
        java.util.zip.ZipOutputStream(localJar.outputStream()).use { zos ->
            zos.putNextEntry(java.util.zip.ZipEntry("com/helper/A.class"))
            zos.write(byteArrayOf(1, 2, 3, 4))
            zos.closeEntry()
        }
        val localAar = File(subLibs, "nativepack.aar")
        java.util.zip.ZipOutputStream(localAar.outputStream()).use { zos ->
            zos.putNextEntry(java.util.zip.ZipEntry("AndroidManifest.xml"))
            zos.write("""<manifest package="com.nativepack"><uses-permission android:name="android.permission.VIBRATE"/></manifest>""".toByteArray())
            zos.closeEntry()
            zos.putNextEntry(java.util.zip.ZipEntry("jni/arm64-v8a/libcore.so"))
            zos.write(byteArrayOf(0x7F, 0x45, 0x4C, 0x46))
            zos.closeEntry()
        }
        val info = DetectedProjectInfo(
            projectType = ProjectType.ANDROID_STUDIO_MULTI_MODULE,
            projectRootPath = root.absolutePath,
            appModuleName = "app",
            applicationId = "com.example.app",
            namespace = "com.example.app",
            minSdk = 24,
            targetSdk = 35,
            compileSdk = 35,
            versionName = "1.0",
            versionCode = 1,
            kotlinFileCount = 0,
            javaFileCount = 1,
            xmlResourceCount = 0,
            assetFileCount = 0,
            localLibCount = 2,
            gradleWrapperVersion = "8.7",
            agpVersion = "8.7.0",
            kotlinPluginVersion = null,
            usesCompose = false,
            modules = listOf(":app", ":core"),
            declaredDependencies = emptyList(),
            manifestPermissions = emptyList(),
            warnings = emptyList()
        )
        val bundle = OfflineDependencyResolver().resolveForInProcessBuild(
            projectInfo = info,
            m2RepositoryDir = null,
            projectRootDir = root,
            aarExtractDir = tempFolder.newFolder("aar_out")
        )
        assertTrue(bundle.classpathJars.any { it.name == "helper.jar" })
        assertTrue("Sub-module AAR manifest must be returned even without m2repo", bundle.aarManifestFiles.isNotEmpty())
        assertTrue("Sub-module AAR jni dir must be returned", bundle.aarJniDirs.isNotEmpty())
    }
}
