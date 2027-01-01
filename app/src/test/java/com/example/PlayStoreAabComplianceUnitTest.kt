package com.example

import com.example.engine.aab.AabSignatureVerifier
import com.example.engine.aab.ElfAlignmentChecker
import com.example.engine.aab.LocalAabBuilder
import com.example.engine.aab.ProtoManifestTool
import com.example.engine.gradle.ArtifactVerifier
import com.example.engine.signing.LocalSigningKeyManager
import com.example.engine.universal.PackageResigner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.util.Calendar
import java.util.GregorianCalendar
import java.util.TimeZone
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

class PlayStoreAabComplianceUnitTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun selfSignedCert_usesGeneralizedTimePast2049_andIsValidPastGooglePlay2033Cutoff() {
        val mgr = LocalSigningKeyManager()
        val ksFile = File(tempFolder.root, "upload_2026.jks")
        val id = mgr.ensureLocalUploadJks(ksFile)
        val cert = id.certificate

        assertTrue(
            "notAfter (${cert.notAfter}) must be after notBefore (${cert.notBefore})",
            cert.notAfter.after(cert.notBefore)
        )
        val playMinExpiry = GregorianCalendar(TimeZone.getTimeZone("UTC")).apply {
            set(2033, Calendar.OCTOBER, 22, 0, 0, 0)
        }.time
        assertTrue(
            "Certificate must remain valid past Google Play Oct 22, 2033 cutoff (actual: ${cert.notAfter})",
            cert.notAfter.after(playMinExpiry)
        )
        cert.checkValidity()

        val notAfterYear = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
            time = cert.notAfter
        }.get(Calendar.YEAR)
        assertTrue("Expected 25-year cert year >= 2050, got $notAfterYear", notAfterYear >= 2050)
        assertTrue("Serial number must be strictly positive per RFC 5280", cert.serialNumber.signum() > 0)
        assertNotNull(
            "X.509v3 SubjectKeyIdentifier (2.5.29.14) must be present",
            cert.getExtensionValue("2.5.29.14")
        )
    }

    @Test
    fun ensureLocalUploadJks_autoRegeneratesBroken1951Certificate() {
        val mgr = LocalSigningKeyManager()
        val ksFile = File(tempFolder.root, "legacy_broken.jks")
        val parent = ksFile.parentFile!!
        val cfg = File(parent, "legacy_broken_config.properties")
        val pw = "TestPassword1234567890"
        cfg.writeText("store_secret=$pw\n")

        // Craft an expired cert (simulating old UTCTime 2051->1951 wrapping)
        val kp = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val expiredCert = createLegacyExpiredCert(kp)
        assertTrue("Precondition: legacy cert must be expired", expiredCert.notAfter.before(expiredCert.notBefore))

        val ks = KeyStore.getInstance("PKCS12")
        ks.load(null, pw.toCharArray())
        ks.setKeyEntry(LocalSigningKeyManager.DEFAULT_ALIAS, kp.private, pw.toCharArray(), arrayOf(expiredCert))
        ksFile.outputStream().use { ks.store(it, pw.toCharArray()) }

        val refreshed = mgr.ensureLocalUploadJks(ksFile)
        assertFalse("Broken keystore must not be reused", refreshed.reusedExisting)
        assertTrue(
            "Regenerated cert must be valid (notAfter=${refreshed.certificate.notAfter})",
            refreshed.certificate.notAfter.after(refreshed.certificate.notBefore)
        )
        refreshed.certificate.checkValidity()
    }

    @Test
    fun bundleConfigPb_putsVersionInField2_notReservedField1() {
        val builder = LocalAabBuilder()
        val bcBytes = builder.buildBundleConfigPb()
        assertFalse("Must NOT write reserved field 1 in Bundletool", LocalAabBuilder.hasReservedBundletoolField1(bcBytes))
        assertEquals(
            LocalAabBuilder.DEFAULT_BUNDLETOOL_VERSION,
            LocalAabBuilder.parseBundleConfigVersion(bcBytes)
        )
    }

    @Test
    fun buildAndSignAab_generatesNativePb_assetsPb_sequentialDex_strictManifestWrapping_andJarsignerPasses() {
        val builder = LocalAabBuilder()
        val protoZip = File(tempFolder.root, "resources_proto.apk")
        ZipOutputStream(FileOutputStream(protoZip)).use { zos ->
            zos.putNextEntry(ZipEntry("AndroidManifest.xml"))
            zos.write(byteArrayOf(0x0A, 0x05, 0x1A, 0x03, 0x61, 0x62, 0x63))
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("resources.pb"))
            zos.write(byteArrayOf(0x0A, 0x02, 0x08, 0x01))
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("res/values/a_very_long_resource_filename_to_verify_strict_72_byte_jar_manifest_line_wrapping.xml"))
            zos.write(byteArrayOf(0x0A, 0x01, 0x00))
            zos.closeEntry()
        }

        // 10 dex files to verify numeric sort (classes.dex, classes2..classes10)
        val dexDir = tempFolder.newFolder("dex")
        val dexFiles = (1..10).map { i ->
            val name = if (i == 1) "classes.dex" else "classes$i.dex"
            File(dexDir, name).apply { writeBytes(byteArrayOf(0x64, 0x65, 0x78, 0x0A, i.toByte())) }
        }.shuffled()

        val assetsDir = tempFolder.newFolder("assets").apply {
            resolve("index.html").writeText("<html>hi</html>")
            resolve("data").apply { mkdirs() }.resolve("game.json").writeText("{}")
        }
        val jniDir = tempFolder.newFolder("jniLibs").apply {
            resolve("arm64-v8a").apply { mkdirs() }.resolve("libgame.so").writeBytes(ByteArray(32) { 0x7F })
            resolve("armeabi-v7a").apply { mkdirs() }.resolve("libgame.so").writeBytes(ByteArray(32) { 0x7F })
        }

        val identity = LocalSigningKeyManager().ensureLocalUploadJks(File(tempFolder.root, "upload.jks"))
        val signedAab = File(tempFolder.root, "bijnorbattleroyale-release-signed.aab")
        val res = builder.buildAndSignAab(
            protoResourcesZip = protoZip,
            dexFiles = dexFiles,
            assetsDirs = listOf(assetsDir),
            jniLibDirs = listOf(jniDir),
            outputSignedAab = signedAab,
            identity = identity,
            tempDir = tempFolder.newFolder("tmp")
        )
        assertTrue(res.signed)

        val verify = ArtifactVerifier().verifyAab(signedAab)
        assertTrue("Expected valid Play Store AAB, got: ${verify.reason}", verify.isValid)
        assertEquals(10, verify.dexCount)

        ZipFile(signedAab).use { zf ->
            assertNull("No directory entries allowed", zf.entries().toList().firstOrNull { it.isDirectory })
            assertNotNull("base/native.pb must exist", zf.getEntry("base/native.pb"))
            assertNotNull("base/assets.pb must exist", zf.getEntry("base/assets.pb"))
            assertNotNull(
                "BUNDLE-METADATA app-metadata.properties must exist",
                zf.getEntry("BUNDLE-METADATA/com.android.tools.build.gradle/app-metadata.properties")
            )

            val nativePaths = LocalAabBuilder.parseTargetedDirectoryPaths(
                zf.getInputStream(zf.getEntry("base/native.pb")).use { it.readBytes() }
            )
            assertEquals(setOf("lib/arm64-v8a", "lib/armeabi-v7a"), nativePaths)

            val assetPaths = LocalAabBuilder.parseTargetedDirectoryPaths(
                zf.getInputStream(zf.getEntry("base/assets.pb")).use { it.readBytes() }
            )
            assertEquals(setOf("assets", "assets/data"), assetPaths)

            // Verify every line in MANIFEST.MF and UPLOAD.SF is strictly <= 72 bytes including CRLF
            val mfText = zf.getInputStream(zf.getEntry("META-INF/MANIFEST.MF")).use { it.readBytes().toString(StandardCharsets.UTF_8) }
            mfText.split("\r\n").forEach { line ->
                assertTrue(
                    "MANIFEST.MF line exceeds 70 content bytes (${line.toByteArray(StandardCharsets.UTF_8).size}): '$line'",
                    line.toByteArray(StandardCharsets.UTF_8).size <= 70
                )
            }
            val sfText = zf.getInputStream(zf.getEntry("META-INF/UPLOAD.SF")).use { it.readBytes().toString(StandardCharsets.UTF_8) }
            assertTrue("SF must include SHA-256-Digest-Manifest-Main-Attributes", sfText.contains("SHA-256-Digest-Manifest-Main-Attributes:"))
        }

        // Verify with real openssl cms -verify if available
        verifyWithOpenSslIfPresent(signedAab)

        // Verify with real JDK jarsigner
        val jarsigner = File(System.getProperty("java.home"), "bin/jarsigner").takeIf { it.canExecute() }
            ?: File("/usr/bin/jarsigner").takeIf { it.canExecute() }
        if (jarsigner != null) {
            val proc = ProcessBuilder(jarsigner.absolutePath, "-verify", signedAab.absolutePath)
                .redirectErrorStream(true)
                .start()
            val out = proc.inputStream.bufferedReader().readText()
            val code = proc.waitFor()
            assertEquals("jarsigner -verify failed (code=$code): $out", 0, code)
            assertTrue("jarsigner must report jar verified: $out", out.contains("jar verified", ignoreCase = true))
        }

        // Validate BundleConfig.pb / native.pb / assets.pb against real Google bundletool-1.18.3.jar if present
        validateWithBundletoolIfPresent(signedAab)
    }

    @Test
    fun resignAab_repairsLegacyBrokenAabForPlayStore() {
        val legacyBrokenAab = File(tempFolder.root, "legacy_bijnor-release-signed.aab")
        // Build an AAB with ALL the old Play-Console-breaking bugs:
        // 1. BundleConfig.pb with version in reserved field 1
        // 2. Directory entry "base/"
        // 3. base/lib/arm64-v8a/libgame.so WITHOUT base/native.pb
        // 4. base/assets/config.json WITHOUT base/assets.pb
        // 5. base/root/META-INF/OLD.RSA (forbidden inside base/root/)
        // 6. Non-sequential base/dex/classes.dex + classes5.dex
        val brokenBundletool = fieldBytes(1, "1.17.1".toByteArray(StandardCharsets.UTF_8))
        val brokenBc = fieldBytes(1, brokenBundletool)
        ZipOutputStream(FileOutputStream(legacyBrokenAab)).use { zos ->
            zos.putNextEntry(ZipEntry("base/"))
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("BundleConfig.pb"))
            zos.write(brokenBc)
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("base/manifest/AndroidManifest.xml"))
            zos.write(byteArrayOf(0x0A, 0x05, 0x1A, 0x03, 0x61, 0x62, 0x63))
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("base/resources.pb"))
            zos.write(byteArrayOf(0x0A, 0x02, 0x08, 0x01))
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("base/dex/classes.dex"))
            zos.write(byteArrayOf(0x64, 0x65, 0x78, 0x0A, 1))
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("base/dex/classes5.dex"))
            zos.write(byteArrayOf(0x64, 0x65, 0x78, 0x0A, 5))
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("base/lib/arm64-v8a/libgame.so"))
            zos.write(ByteArray(32) { 0x7F })
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("base/assets/config.json"))
            zos.write("{}".toByteArray())
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("base/root/META-INF/OLD.RSA"))
            zos.write(ByteArray(16) { 0x01 })
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("META-INF/MANIFEST.MF"))
            zos.write("Manifest-Version: 1.0\r\n\r\n".toByteArray())
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("META-INF/UPLOAD.SF"))
            zos.write("Signature-Version: 1.0\r\n\r\n".toByteArray())
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("META-INF/UPLOAD.RSA"))
            zos.write(ByteArray(32) { 0x02 })
            zos.closeEntry()
        }

        // Confirm the new verifier catches the broken legacy AAB!
        val beforeCheck = ArtifactVerifier().verifyAab(legacyBrokenAab)
        assertFalse("Legacy broken AAB must fail new Play Store verifier", beforeCheck.isValid)

        val identity = LocalSigningKeyManager().ensureLocalUploadJks(File(tempFolder.root, "new_upload.jks"))
        val fixedAab = File(tempFolder.root, "bijnorbattleroyale-fixed-signed.aab")
        val logs = mutableListOf<String>()
        val outcome = PackageResigner().resignAab(
            inputAab = legacyBrokenAab,
            outputSignedAab = fixedAab,
            identity = identity,
            workDir = tempFolder.newFolder("resign_work"),
            onLog = { logs.add(it) }
        )

        assertTrue("Repair & re-sign must succeed: ${outcome.detailMessage}", outcome.success)
        assertTrue("Repaired AAB must pass Play Store verifier", ArtifactVerifier().verifyAab(fixedAab).isValid)
        assertTrue("Logs should report BundleConfig fix: $logs", logs.any { it.contains("BundleConfig.pb") })
        assertTrue("Logs should report native.pb fix: $logs", logs.any { it.contains("native.pb") })
        assertTrue("Logs should report assets.pb fix: $logs", logs.any { it.contains("assets.pb") })
        assertTrue("Logs should report DEX normalization: $logs", logs.any { it.contains("DEX") })

        ZipFile(fixedAab).use { zf ->
            assertNotNull(zf.getEntry("base/dex/classes.dex"))
            assertNotNull(zf.getEntry("base/dex/classes2.dex"))
            assertNull(zf.getEntry("base/dex/classes5.dex"))
            assertNotNull(zf.getEntry("base/native.pb"))
            assertNotNull(zf.getEntry("base/assets.pb"))
            assertNull(zf.getEntry("base/root/META-INF/OLD.RSA"))
            assertNull(zf.getEntry("base/"))
        }

        validateWithBundletoolIfPresent(fixedAab)
    }

    @Test
    fun signatureVerifier_rejectsTamperedEntryInSignedAab() {
        val builder = LocalAabBuilder()
        val protoZip = File(tempFolder.root, "tamper_proto.apk")
        ZipOutputStream(FileOutputStream(protoZip)).use { zos ->
            zos.putNextEntry(ZipEntry("AndroidManifest.xml"))
            zos.write(buildProtoManifest(pkg = "com.test.tamper", versionCode = 1, targetSdk = 36))
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("resources.pb"))
            zos.write(byteArrayOf(0x0A, 0x02, 0x08, 0x01))
            zos.closeEntry()
        }
        val assetsDir = tempFolder.newFolder("tamper_assets").apply {
            resolve("config.json").writeText("{\"ok\":true}")
        }
        val identity = LocalSigningKeyManager().ensureLocalUploadJks(File(tempFolder.root, "tamper.jks"))
        val signedAab = File(tempFolder.root, "tamper-signed.aab")
        builder.buildAndSignAab(
            protoResourcesZip = protoZip,
            dexFiles = listOf(File(tempFolder.root, "t_classes.dex").apply { writeBytes(byteArrayOf(0x64, 0x65, 0x78, 0x0A, 1)) }),
            assetsDirs = listOf(assetsDir),
            jniLibDirs = emptyList(),
            outputSignedAab = signedAab,
            identity = identity,
            tempDir = tempFolder.newFolder("tamper_tmp")
        )
        assertTrue(AabSignatureVerifier.verify(signedAab).valid)

        // Flip bytes in base/assets/config.json without re-signing
        val tamperedAab = File(tempFolder.root, "tamper-modified.aab")
        ZipFile(signedAab).use { zf ->
            ZipOutputStream(FileOutputStream(tamperedAab)).use { zos ->
                for (entry in zf.entries().toList()) {
                    zos.putNextEntry(ZipEntry(entry.name))
                    val data = zf.getInputStream(entry).use { it.readBytes() }
                    if (entry.name == "base/assets/config.json") {
                        zos.write("{\"ok\":false}".toByteArray(StandardCharsets.UTF_8))
                    } else {
                        zos.write(data)
                    }
                    zos.closeEntry()
                }
            }
        }
        val check = AabSignatureVerifier.verify(tamperedAab)
        assertFalse("Tampered AAB must fail cryptographic signature verification", check.valid)
        assertFalse("ArtifactVerifier must reject tampered AAB", ArtifactVerifier().verifyAab(tamperedAab).isValid)
    }

    @Test
    fun protoManifestTool_inspectsFields_andClearsDebuggableAndTestOnly() {
        val raw = buildProtoManifest(
            pkg = "com.bijnor.game",
            versionCode = 7,
            targetSdk = 35,
            debuggable = true,
            testOnly = true,
            missingExportedActivity = "com.bijnor.game.MainActivity"
        )
        val before = ProtoManifestTool.inspect(raw)
        assertTrue(before.isValidProtoXml)
        assertEquals("com.bijnor.game", before.packageName)
        assertEquals(7, before.versionCode)
        assertEquals(35, before.targetSdkVersion)
        assertTrue(before.debuggable)
        assertTrue(before.testOnly)
        assertTrue(before.componentsMissingExported.any { it.contains("MainActivity") })

        val sanitized = ProtoManifestTool.sanitizeForPlayStore(raw)
        assertTrue(sanitized.modified)
        assertTrue(sanitized.clearedDebuggable)
        assertTrue(sanitized.clearedTestOnly)

        val after = ProtoManifestTool.inspect(sanitized.bytes)
        assertTrue(after.isValidProtoXml)
        assertEquals("com.bijnor.game", after.packageName)
        assertEquals(7, after.versionCode)
        assertEquals(35, after.targetSdkVersion)
        assertFalse(after.debuggable)
        assertFalse(after.testOnly)
    }

    @Test
    fun resignAab_repairsMultiModuleBundle_clearsManifestFlags_andEmitsPlayConsoleWarnings() {
        val multiBrokenAab = File(tempFolder.root, "multimodule-broken.aab")
        val legacyGlobComp = fieldBytes(1, "**.arsc".toByteArray(StandardCharsets.UTF_8))
        val badBc = fieldBytes(1, fieldBytes(2, "1.17.1".toByteArray(StandardCharsets.UTF_8))) +
            fieldBytes(3, legacyGlobComp)
        val badManifest = buildProtoManifest(
            pkg = "com.bijnor.battleroyale",
            versionCode = 12,
            targetSdk = 34,
            debuggable = true,
            testOnly = true,
            missingExportedActivity = "com.bijnor.battleroyale.LaunchActivity",
            restrictedPermissions = listOf("android.permission.READ_EXTERNAL_STORAGE")
        )
        val badFeatureManifest = buildProtoManifest(
            pkg = "com.bijnor.battleroyale",
            versionCode = 12,
            targetSdk = 34,
            debuggable = true,
            testOnly = true
        )
        ZipOutputStream(FileOutputStream(multiBrokenAab)).use { zos ->
            zos.putNextEntry(ZipEntry("stray_root.txt")); zos.write("junk".toByteArray()); zos.closeEntry()
            zos.putNextEntry(ZipEntry("BundleConfig.pb")); zos.write(badBc); zos.closeEntry()
            zos.putNextEntry(ZipEntry("base/manifest/AndroidManifest.xml")); zos.write(badManifest); zos.closeEntry()
            zos.putNextEntry(ZipEntry("base/resources.pb")); zos.write(byteArrayOf(0x0A, 0x02, 0x08, 0x01)); zos.closeEntry()
            zos.putNextEntry(ZipEntry("base/dex/classes.dex")); zos.write(byteArrayOf(0x64, 0x65, 0x78, 0x0A, 1)); zos.closeEntry()
            zos.putNextEntry(ZipEntry("base/root/META-INF/OLD.RSA")); zos.write(ByteArray(12) { 0x03 }); zos.closeEntry()
            // Feature module with debuggable/testOnly manifest, non-sequential dex, 32-bit-only lib, missing native.pb / assets.pb
            zos.putNextEntry(ZipEntry("feature_pack/manifest/AndroidManifest.xml")); zos.write(badFeatureManifest); zos.closeEntry()
            zos.putNextEntry(ZipEntry("feature_pack/dex/classes.dex")); zos.write(byteArrayOf(0x64, 0x65, 0x78, 0x0A, 1)); zos.closeEntry()
            zos.putNextEntry(ZipEntry("feature_pack/dex/classes4.dex")); zos.write(byteArrayOf(0x64, 0x65, 0x78, 0x0A, 4)); zos.closeEntry()
            zos.putNextEntry(ZipEntry("feature_pack/lib/armeabi-v7a/libfeat.so")); zos.write(ByteArray(24) { 0x7F }); zos.closeEntry()
            zos.putNextEntry(ZipEntry("feature_pack/assets/level1.bin")); zos.write(byteArrayOf(1, 2, 3)); zos.closeEntry()
        }

        val before = ArtifactVerifier().verifyAab(multiBrokenAab)
        assertFalse("Broken multi-module AAB must be rejected", before.isValid)

        val identity = LocalSigningKeyManager().ensureLocalUploadJks(File(tempFolder.root, "multi_upload.jks"))
        val fixedAab = File(tempFolder.root, "multimodule-fixed-signed.aab")
        val logs = mutableListOf<String>()
        val outcome = PackageResigner().resignAab(
            inputAab = multiBrokenAab,
            outputSignedAab = fixedAab,
            identity = identity,
            workDir = tempFolder.newFolder("multi_work"),
            onLog = { logs.add(it) }
        )

        assertTrue("Multi-module repair must succeed: ${outcome.detailMessage}", outcome.success)
        val after = ArtifactVerifier().verifyAab(fixedAab)
        assertTrue("Repaired multi-module AAB must pass verifier: ${after.reason}", after.isValid)
        assertTrue("Expected warnings for targetSdk<35, 32-bit ABI, and restricted permission: ${after.warnings}",
            after.warnings.any { it.contains("targetSdk", ignoreCase = true) } &&
                after.warnings.any { it.contains("arm64-v8a", ignoreCase = true) } &&
                after.warnings.any { it.contains("READ_EXTERNAL_STORAGE", ignoreCase = true) }
        )

        ZipFile(fixedAab).use { zf ->
            assertNull("Stray root file must be removed", zf.getEntry("stray_root.txt"))
            assertNull("Forbidden base/root/META-INF/OLD.RSA must be removed", zf.getEntry("base/root/META-INF/OLD.RSA"))
            assertNotNull(zf.getEntry("feature_pack/dex/classes.dex"))
            assertNotNull(zf.getEntry("feature_pack/dex/classes2.dex"))
            assertNull(zf.getEntry("feature_pack/dex/classes4.dex"))
            assertNotNull(zf.getEntry("feature_pack/native.pb"))
            assertNotNull(zf.getEntry("feature_pack/assets.pb"))
            assertNotNull(zf.getEntry("BUNDLE-METADATA/com.android.tools.build.gradle/app-metadata.properties"))

            val repairedBase = ProtoManifestTool.inspect(
                zf.getInputStream(zf.getEntry("base/manifest/AndroidManifest.xml")).use { it.readBytes() }
            )
            assertFalse("base debuggable must be cleared", repairedBase.debuggable)
            assertFalse("base testOnly must be cleared", repairedBase.testOnly)
            assertTrue("missing android:exported must be auto-added", repairedBase.componentsMissingExported.isEmpty())

            val repairedFeat = ProtoManifestTool.inspect(
                zf.getInputStream(zf.getEntry("feature_pack/manifest/AndroidManifest.xml")).use { it.readBytes() }
            )
            assertFalse("feature debuggable must be cleared", repairedFeat.debuggable)
            assertFalse("feature testOnly must be cleared", repairedFeat.testOnly)
        }
        verifyWithOpenSslIfPresent(fixedAab)
        validateWithBundletoolIfPresent(fixedAab)
    }

    @Test
    fun elfAlignmentChecker_distinguishes4KbFrom16KbElf64() {
        val so4k = buildSyntheticElf64(loadAlign = 4096L)
        val so16k = buildSyntheticElf64(loadAlign = 16384L)
        assertEquals(4096L, ElfAlignmentChecker.inspectMinLoadAlignment(so4k))
        assertEquals(16384L, ElfAlignmentChecker.inspectMinLoadAlignment(so16k))

        val aab = File(tempFolder.root, "elf_check.aab")
        ZipOutputStream(FileOutputStream(aab)).use { zos ->
            zos.putNextEntry(ZipEntry("base/lib/arm64-v8a/lib4k.so")); zos.write(so4k); zos.closeEntry()
            zos.putNextEntry(ZipEntry("base/lib/arm64-v8a/lib16k.so")); zos.write(so16k); zos.closeEntry()
        }
        ZipFile(aab).use { zf ->
            val issues = ElfAlignmentChecker.scanAab(zf)
            assertEquals(1, issues.size)
            assertEquals("base/lib/arm64-v8a/lib4k.so", issues[0].entryPath)
            assertEquals(4096L, issues[0].minLoadAlignBytes)
        }
    }

    @Test
    fun protoManifestTool_upgradesTargetSdk_andDetectsRestrictedPermissions() {
        val raw = buildProtoManifest(
            pkg = "com.test.upgrade",
            versionCode = 1,
            targetSdk = 33,
            missingExportedActivity = "com.test.upgrade.MainActivity",
            restrictedPermissions = listOf("android.permission.MANAGE_EXTERNAL_STORAGE")
        )
        val before = ProtoManifestTool.inspect(raw)
        assertEquals(33, before.targetSdkVersion)
        assertEquals(listOf("android.permission.MANAGE_EXTERNAL_STORAGE"), before.restrictedPermissions)

        val fixed = ProtoManifestTool.sanitizeForPlayStore(raw, autoFixExported = true, upgradeTargetSdkTo = 36)
        assertTrue(fixed.modified)
        assertTrue(fixed.upgradedTargetSdk)
        assertEquals(1, fixed.addedExportedComponents.size)
        val after = ProtoManifestTool.inspect(fixed.bytes)
        assertEquals(36, after.targetSdkVersion)
        assertTrue(after.componentsMissingExported.isEmpty())
    }

    @Test
    fun uploadKeyBackup_readsInfoAndExportsMatchingKeystore() {
        val mgr = LocalSigningKeyManager()
        val ksFile = File(tempFolder.root, "backup_upload.jks")
        val id = mgr.ensureLocalUploadJks(ksFile)
        val info = mgr.getUploadKeyBackupInfo(ksFile)
        assertNotNull(info)
        assertEquals(id.sha256Fingerprint, info!!.sha256Fingerprint)
        assertEquals(id.alias, info.alias)
        assertTrue(info.password.isNotEmpty())
        assertTrue("Expiry year must be >= 2050 (actual: ${info.notAfterLabel})", info.notAfterLabel.substring(0, 4).toInt() >= 2050)

        val outBytes = ByteArrayOutputStream()
        assertTrue(mgr.exportUploadKeystore(ksFile, outBytes))
        assertEquals(ksFile.length().toInt(), outBytes.size())
    }

    private fun verifyWithOpenSslIfPresent(aabFile: File) {
        val openssl = File("/usr/bin/openssl").takeIf { it.canExecute() } ?: return
        val dir = tempFolder.newFolder("openssl_${System.nanoTime()}")
        val sfFile = File(dir, "UPLOAD.SF")
        val rsaFile = File(dir, "UPLOAD.RSA")
        ZipFile(aabFile).use { zf ->
            sfFile.writeBytes(zf.getInputStream(zf.getEntry("META-INF/UPLOAD.SF")).use { it.readBytes() })
            rsaFile.writeBytes(zf.getInputStream(zf.getEntry("META-INF/UPLOAD.RSA")).use { it.readBytes() })
        }
        val proc = ProcessBuilder(
            openssl.absolutePath, "cms", "-verify",
            "-inform", "DER",
            "-in", rsaFile.absolutePath,
            "-content", sfFile.absolutePath,
            "-noverify",
            "-out", "/dev/null"
        ).redirectErrorStream(true).start()
        val out = proc.inputStream.bufferedReader().readText()
        val code = proc.waitFor()
        assertEquals("openssl cms -verify failed (code=$code): $out", 0, code)
    }

    private fun validateWithBundletoolIfPresent(aabFile: File) {
        val btJar = File("/opt/gradle/.gradle/caches/modules-2/files-2.1/com.android.tools.build/bundletool/1.18.3/8d7bee8e57a4158a872ed99190a60a498c2adc8d/bundletool-1.18.3.jar")
        val pbJar = File("/opt/gradle/.gradle/caches/modules-2/files-2.1/com.google.protobuf/protobuf-java/3.25.5/5ae5c9ec39930ae9b5a61b32b93288818ec05ec1/protobuf-java-3.25.5.jar")
        val guavaJar = File("/opt/gradle/.gradle/caches/modules-2/files-2.1/com.google.guava/guava/33.3.1-jre/852f8b363da0111e819460021ca693cacca3e8db/guava-33.3.1-jre.jar")
        if (!btJar.isFile || !pbJar.isFile || !guavaJar.isFile) return

        // Use real Google bundletool protobuf parser + BundleConfigValidator
        val loader = java.net.URLClassLoader(
            arrayOf(btJar.toURI().toURL(), pbJar.toURI().toURL(), guavaJar.toURI().toURL()),
            javaClass.classLoader
        )
        ZipFile(aabFile).use { zf ->
            val bcBytes = zf.getInputStream(zf.getEntry("BundleConfig.pb")).use { it.readBytes() }
            val cfgCls = loader.loadClass("com.android.bundle.Config\$BundleConfig")
            val parsedCfg = cfgCls.getMethod("parseFrom", ByteArray::class.java).invoke(null, bcBytes)
            val btObj = cfgCls.getMethod("getBundletool").invoke(parsedCfg)
            val version = btObj.javaClass.getMethod("getVersion").invoke(btObj) as String
            assertEquals("bundletool must read Bundletool.version = 1.17.1", "1.17.1", version)

            val optObj = checkNotNull(cfgCls.getMethod("getOptimizations").invoke(parsedCfg))
            val uncompLibs = checkNotNull(optObj.javaClass.getMethod("getUncompressNativeLibraries").invoke(optObj))
            assertEquals(true, uncompLibs.javaClass.getMethod("getEnabled").invoke(uncompLibs))
            val alignment = uncompLibs.javaClass.getMethod("getAlignment").invoke(uncompLibs)?.toString()
            assertEquals("PAGE_ALIGNMENT_16K", alignment)

            val bcValidator = loader.loadClass("com.android.tools.build.bundletool.validation.BundleConfigValidator")
                .getDeclaredConstructor().newInstance()
            val compObj = cfgCls.getMethod("getCompression").invoke(parsedCfg)
            bcValidator.javaClass.getMethod("validateCompression", compObj.javaClass).invoke(bcValidator, compObj)

            // Parse base/native.pb with real bundletool Files$NativeLibraries
            zf.getEntry("base/native.pb")?.let { entry ->
                val nb = zf.getInputStream(entry).use { it.readBytes() }
                val natCls = loader.loadClass("com.android.bundle.Files\$NativeLibraries")
                val parsedNat = natCls.getMethod("parseFrom", ByteArray::class.java).invoke(null, nb)
                val dirs = natCls.getMethod("getDirectoryList").invoke(parsedNat) as List<*>
                assertTrue("native.pb must declare directories", dirs.isNotEmpty())
                dirs.forEach { d ->
                    val path = d!!.javaClass.getMethod("getPath").invoke(d) as String
                    val targ = d.javaClass.getMethod("getTargeting").invoke(d)
                    val hasAbi = targ.javaClass.getMethod("hasAbi").invoke(targ) as Boolean
                    assertTrue("Targeted native dir '$path' must have ABI set", hasAbi)
                }
            }

            // Parse base/assets.pb with real bundletool Files$Assets
            zf.getEntry("base/assets.pb")?.let { entry ->
                val ab = zf.getInputStream(entry).use { it.readBytes() }
                val astCls = loader.loadClass("com.android.bundle.Files\$Assets")
                val parsedAst = astCls.getMethod("parseFrom", ByteArray::class.java).invoke(null, ab)
                val dirs = astCls.getMethod("getDirectoryList").invoke(parsedAst) as List<*>
                assertTrue("assets.pb must declare directories", dirs.isNotEmpty())
            }
        }
    }

    private fun createLegacyExpiredCert(keyPair: java.security.KeyPair): java.security.cert.X509Certificate {
        fun derWrap(tag: Int, content: ByteArray): ByteArray {
            val out = ByteArrayOutputStream()
            out.write(tag)
            val len = content.size
            if (len < 128) out.write(len) else {
                val lb = mutableListOf<Byte>()
                var r = len
                while (r > 0) { lb.add((r and 0xFF).toByte()); r = r ushr 8 }
                out.write(0x80 or lb.size)
                for (i in lb.indices.reversed()) out.write(lb[i].toInt() and 0xFF)
            }
            out.write(content)
            return out.toByteArray()
        }
        val sigAlgId = derWrap(0x30, byteArrayOf(0x06, 0x09, 0x2A, 0x86.toByte(), 0x48, 0x86.toByte(), 0xF7.toByte(), 0x0D, 0x01, 0x01, 0x0B, 0x05, 0x00))
        val name = derWrap(0x30, derWrap(0x31, derWrap(0x30, byteArrayOf(0x06, 0x03, 0x55, 0x04, 0x03) + derWrap(0x0C, "Legacy".toByteArray()))))
        // UTCTime 2026-12-31 -> 2051-12-25 (decoded by X.509 as 1951-12-25!)
        val validity = derWrap(0x30, derWrap(0x17, "261231000000Z".toByteArray()) + derWrap(0x17, "511225000000Z".toByteArray()))
        val tbs = derWrap(0x30, derWrap(0xA0, derWrap(0x02, byteArrayOf(2))) + derWrap(0x02, byteArrayOf(1)) + sigAlgId + name + validity + name + keyPair.public.encoded)
        val sig = java.security.Signature.getInstance("SHA256withRSA").apply { initSign(keyPair.private); update(tbs) }.sign()
        val certDer = derWrap(0x30, tbs + sigAlgId + derWrap(0x03, byteArrayOf(0) + sig))
        return java.security.cert.CertificateFactory.getInstance("X.509").generateCertificate(certDer.inputStream()) as java.security.cert.X509Certificate
    }

    private fun fieldBytes(num: Int, data: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        var tag = (num shl 3) or 2
        while (true) {
            if ((tag and 0x7F.inv()) == 0) { out.write(tag); break }
            else { out.write((tag and 0x7F) or 0x80); tag = tag ushr 7 }
        }
        var len = data.size
        while (true) {
            if ((len and 0x7F.inv()) == 0) { out.write(len); break }
            else { out.write((len and 0x7F) or 0x80); len = len ushr 7 }
        }
        out.write(data)
        return out.toByteArray()
    }

    private fun fieldVarint(num: Int, value: Long): ByteArray {
        val out = ByteArrayOutputStream()
        var tag = (num shl 3)
        while (true) {
            if ((tag and 0x7F.inv()) == 0) { out.write(tag); break }
            else { out.write((tag and 0x7F) or 0x80); tag = tag ushr 7 }
        }
        var v = value
        while (true) {
            if ((v and 0x7FL.inv()) == 0L) { out.write(v.toInt()); break }
            else { out.write((v.toInt() and 0x7F) or 0x80); v = v ushr 7 }
        }
        return out.toByteArray()
    }

    private fun buildSyntheticElf64(loadAlign: Long): ByteArray {
        val buf = java.nio.ByteBuffer.allocate(64 + 56).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        buf.put(0x7F.toByte()); buf.put('E'.code.toByte()); buf.put('L'.code.toByte()); buf.put('F'.code.toByte())
        buf.put(2.toByte()) // ELFCLASS64
        buf.put(1.toByte()) // ELFDATA2LSB
        buf.putLong(32, 64L) // e_phoff
        buf.putShort(54, 56.toShort()) // e_phentsize
        buf.putShort(56, 1.toShort()) // e_phnum
        buf.putInt(64, 1) // PT_LOAD
        buf.putLong(64 + 48, loadAlign) // p_align
        return buf.array()
    }

    private fun buildProtoManifest(
        pkg: String,
        versionCode: Int,
        targetSdk: Int,
        debuggable: Boolean = false,
        testOnly: Boolean = false,
        missingExportedActivity: String? = null,
        restrictedPermissions: List<String> = emptyList()
    ): ByteArray {
        fun attr(ns: String, name: String, value: String, resId: Int = 0, primInt: Int? = null, primBool: Boolean? = null): ByteArray {
            val out = ByteArrayOutputStream()
            if (ns.isNotEmpty()) out.write(fieldBytes(1, ns.toByteArray(StandardCharsets.UTF_8)))
            out.write(fieldBytes(2, name.toByteArray(StandardCharsets.UTF_8)))
            out.write(fieldBytes(3, value.toByteArray(StandardCharsets.UTF_8)))
            if (resId != 0) out.write(fieldVarint(5, resId.toLong() and 0xFFFFFFFFL))
            if (primInt != null) {
                out.write(fieldBytes(6, fieldBytes(7, fieldVarint(6, primInt.toLong()))))
            } else if (primBool != null) {
                out.write(fieldBytes(6, fieldBytes(7, fieldVarint(8, if (primBool) 1L else 0L))))
            }
            return fieldBytes(4, out.toByteArray())
        }
        fun elem(name: String, attrs: List<ByteArray>, children: List<ByteArray> = emptyList()): ByteArray {
            val out = ByteArrayOutputStream()
            out.write(fieldBytes(3, name.toByteArray(StandardCharsets.UTF_8)))
            attrs.forEach { out.write(it) }
            children.forEach { out.write(fieldBytes(5, it)) }
            return fieldBytes(1, out.toByteArray())
        }
        val ns = ProtoManifestTool.ANDROID_NS
        val children = mutableListOf<ByteArray>()
        children.add(elem("uses-sdk", listOf(attr(ns, "targetSdkVersion", targetSdk.toString(), primInt = targetSdk))))
        restrictedPermissions.forEach { perm ->
            children.add(elem("uses-permission", listOf(attr(ns, "name", perm))))
        }
        val appAttrs = mutableListOf<ByteArray>()
        if (debuggable) appAttrs.add(attr(ns, "debuggable", "true", resId = 0x0101000F, primBool = true))
        if (testOnly) appAttrs.add(attr(ns, "testOnly", "true", resId = 0x01010272, primBool = true))
        val appChildren = mutableListOf<ByteArray>()
        if (missingExportedActivity != null) {
            val intentFilter = elem("intent-filter", emptyList())
            val activity = elem("activity", listOf(attr(ns, "name", missingExportedActivity)), listOf(intentFilter))
            appChildren.add(activity)
        }
        children.add(elem("application", appAttrs, appChildren))
        return elem(
            "manifest",
            listOf(
                attr("", "package", pkg),
                attr(ns, "versionCode", versionCode.toString(), primInt = versionCode)
            ),
            children
        )
    }
}
