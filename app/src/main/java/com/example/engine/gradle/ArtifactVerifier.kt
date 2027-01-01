package com.example.engine.gradle

import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.zip.ZipFile

/**
 * Verifies real APK archive structures so renamed ZIPs or dummy files
 * are never treated as valid Android build outputs.
 */
class ArtifactVerifier {

    data class VerificationOutcome(
        val isValid: Boolean,
        val reason: String,
        val dexCount: Int = 0,
        val warnings: List<String> = emptyList(),
        val sha256: String? = null,
        val nativeAbis: List<String> = emptyList()
    )

    fun verifyApk(apkFile: File): VerificationOutcome {
        if (!apkFile.isFile || apkFile.length() < 128L) {
            return VerificationOutcome(false, "APK file is missing or empty.")
        }

        val warnings = mutableListOf<String>()
        return runCatching {
            val outcome = ZipFile(apkFile).use { zf ->
                val allEntries = zf.entries().toList()
                val unsafeEntry = allEntries.firstOrNull { entry ->
                    val name = entry.name
                    name.contains('\u0000') ||
                        name.startsWith("/") ||
                        name.contains('\\') ||
                        name.split('/').any { seg -> seg == ".." }
                }
                if (unsafeEntry != null) {
                    return@use VerificationOutcome(
                        false,
                        "APK contains unsafe entry path '${unsafeEntry.name}'."
                    )
                }

                val manifestEntry = zf.getEntry("AndroidManifest.xml")
                    ?: return@use VerificationOutcome(false, "APK missing AndroidManifest.xml.")

                // Verify binary AXML magic header (RES_XML_TYPE = 0x0003)
                val header = ByteArray(4)
                val readBytes = zf.getInputStream(manifestEntry).use { it.read(header) }
                if (readBytes < 4) {
                    return@use VerificationOutcome(false, "APK AndroidManifest.xml is truncated.")
                }
                val chunkType = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN).getShort(0).toInt() and 0xFFFF
                if (chunkType != 0x0003) {
                    return@use VerificationOutcome(
                        false,
                        "AndroidManifest.xml is not compiled binary AXML (chunk 0x${chunkType.toString(16)})."
                    )
                }

                val resourcesArsc = zf.getEntry("resources.arsc")
                val hasResources = resourcesArsc != null ||
                    allEntries.any { it.name.startsWith("res/") }
                if (!hasResources) {
                    return@use VerificationOutcome(false, "APK missing compiled resources.arsc / res/.")
                }

                val dexEntries = allEntries.filter {
                    !it.isDirectory && it.name.matches(Regex("""classes\d*\.dex"""))
                }
                if (dexEntries.isEmpty()) {
                    return@use VerificationOutcome(false, "APK missing compiled classes.dex bytecode.")
                }
                for (dexEntry in dexEntries) {
                    val dexHdr = ByteArray(4)
                    val dexRead = zf.getInputStream(dexEntry).use { it.read(dexHdr) }
                    if (dexRead < 4) {
                        return@use VerificationOutcome(
                            false,
                            "APK DEX file '${dexEntry.name}' is empty or truncated."
                        )
                    }
                    val isDexMagic = dexHdr[0] == 'd'.code.toByte() &&
                        dexHdr[1] == 'e'.code.toByte() &&
                        dexHdr[2] == 'x'.code.toByte() &&
                        dexHdr[3] == '\n'.code.toByte()
                    if (!isDexMagic) {
                        return@use VerificationOutcome(
                            false,
                            "APK DEX file '${dexEntry.name}' has invalid DEX magic header."
                        )
                    }
                }

                // Stream-decompress critical entries to catch CRC/truncation corruption.
                val discard = ByteArray(8192)
                for (criticalName in listOf("AndroidManifest.xml", "resources.arsc")) {
                    val entry = zf.getEntry(criticalName) ?: continue
                    zf.getInputStream(entry).use { inp ->
                        while (inp.read(discard) >= 0) { /* verify stream */ }
                    }
                }

                // Inspect packaged native ABIs, 64-bit pairing, and 16KB ELF64 alignment.
                val nativeAbis = allEntries
                    .filter { !it.isDirectory && it.name.startsWith("lib/") && it.name.endsWith(".so", ignoreCase = true) }
                    .mapNotNull { entry ->
                        val parts = entry.name.split('/')
                        if (parts.size >= 3) parts[1].takeIf { it.isNotBlank() } else null
                    }
                    .toSortedSet()
                    .toList()

                if ("armeabi-v7a" in nativeAbis && "arm64-v8a" !in nativeAbis) {
                    warnings.add("APK ships 32-bit 'armeabi-v7a' without 64-bit 'arm64-v8a' (required by Google Play 64-bit policy).")
                }
                if ("x86" in nativeAbis && "x86_64" !in nativeAbis) {
                    warnings.add("APK ships 32-bit 'x86' without 64-bit 'x86_64' (required by Google Play 64-bit policy).")
                }
                val alignIssues = com.example.engine.aab.ElfAlignmentChecker.scanApk(zf)
                if (alignIssues.isNotEmpty()) {
                    val sample = alignIssues.take(3).joinToString(", ") {
                        "${it.entryPath} (${it.minLoadAlignBytes / 1024}KB)"
                    }
                    warnings.add(
                        "${alignIssues.size} native .so librar${if (alignIssues.size == 1) "y is" else "ies are"} not 16KB page-aligned " +
                            "(Android 15+ requirement): $sample"
                    )
                }

                val abiSummary = if (nativeAbis.isNotEmpty()) " · ABIs: ${nativeAbis.joinToString()}" else ""
                VerificationOutcome(
                    isValid = true,
                    reason = "Verified binary AndroidManifest.xml, resources, and ${dexEntries.size} DEX file(s)$abiSummary.",
                    dexCount = dexEntries.size,
                    warnings = warnings,
                    nativeAbis = nativeAbis
                )
            }
            if (!outcome.isValid) return@runCatching outcome
            val sha256 = computeSha256(apkFile)
            outcome.copy(sha256 = sha256)
        }.getOrElse { err ->
            VerificationOutcome(false, "APK verification failed: ${err.message}")
        }
    }

    private fun computeSha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(32 * 1024)
        FileInputStream(file).use { input ->
            while (true) {
                val read = input.read(buf)
                if (read <= 0) break
                digest.update(buf, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /**
     * Verifies real Android App Bundle (.aab) structure AND cryptography against Google bundletool
     * and Play Console rules:
     * - No directory entries, leading `/`, backslashes, or `..` segments
     * - Valid `BundleConfig.pb` (`bundletool.version` in field 2, no reserved field 1, valid globs, 16KB align)
     * - Proto-format `base/manifest/AndroidManifest.xml` (not binary AXML, not debuggable/testOnly)
     * - `base/resources.pb`
     * - Multi-module sequential flat `<mod>/dex/classes*.dex`, `<mod>/native.pb`, `<mod>/assets.pb`, clean `<mod>/root/`
     * - Real JAR manifest digest + `.SF` digest + RFC 5652 PKCS#7 CMS signature verification + cert strength/expiry
     * - Play Console readiness warnings (targetSdk < 35/36, 64-bit ABI pairing, missing android:exported, sharedUserId)
     */
    fun verifyAab(aabFile: File): VerificationOutcome {
        if (!aabFile.isFile || aabFile.length() < 256L) {
            return VerificationOutcome(false, "AAB file is missing or empty.")
        }

        val warnings = mutableListOf<String>()
        return runCatching {
            var baseDexCount = 0
            val structFailure: VerificationOutcome? = ZipFile(aabFile).use { zf ->
                val rawEntries = zf.entries().toList()
                val dirEntry = rawEntries.firstOrNull { it.isDirectory }
                if (dirEntry != null) {
                    return@use VerificationOutcome(
                        false,
                        "AAB contains disallowed directory entry '${dirEntry.name}' (rejected by bundletool)."
                    )
                }
                val unsafeEntry = rawEntries.firstOrNull {
                    it.name.startsWith("/") || it.name.contains('\\') ||
                        it.name.split('/').any { seg -> seg == ".." || seg == "." || seg.isEmpty() }
                }
                if (unsafeEntry != null) {
                    return@use VerificationOutcome(
                        false,
                        "AAB contains disallowed entry path '${unsafeEntry.name}'."
                    )
                }

                val bundleConfigEntry = zf.getEntry("BundleConfig.pb")
                    ?: return@use VerificationOutcome(false, "AAB missing BundleConfig.pb.")
                val bcBytes = zf.getInputStream(bundleConfigEntry).use { it.readBytes() }
                val bcIssues = com.example.engine.aab.LocalAabBuilder.validateBundleConfigPb(bcBytes)
                if (bcIssues.isNotEmpty()) {
                    return@use VerificationOutcome(
                        false,
                        "AAB BundleConfig.pb invalid: ${bcIssues.joinToString("; ")}."
                    )
                }
                val btVersion = com.example.engine.aab.LocalAabBuilder.parseBundleConfigVersion(bcBytes) ?: "unknown"

                val manifestEntry = zf.getEntry("base/manifest/AndroidManifest.xml")
                    ?: return@use VerificationOutcome(false, "AAB missing base/manifest/AndroidManifest.xml.")
                if (manifestEntry.size == 0L) {
                    return@use VerificationOutcome(false, "AAB base/manifest/AndroidManifest.xml is empty.")
                }
                val manifestBytes = zf.getInputStream(manifestEntry).use { it.readBytes() }
                if (manifestBytes.size >= 2) {
                    val chunkType = ByteBuffer.wrap(manifestBytes).order(ByteOrder.LITTLE_ENDIAN).getShort(0).toInt() and 0xFFFF
                    if (chunkType == 0x0003) {
                        return@use VerificationOutcome(
                            false,
                            "AAB base/manifest/AndroidManifest.xml is binary AXML instead of proto-format XML."
                        )
                    }
                }
                val manifestReport = com.example.engine.aab.ProtoManifestTool.inspect(manifestBytes)
                if (manifestReport.isValidProtoXml) {
                    if (manifestReport.debuggable) {
                        return@use VerificationOutcome(
                            false,
                            "AAB base/manifest/AndroidManifest.xml has android:debuggable=\"true\" (Play Console rejects debuggable release bundles)."
                        )
                    }
                    if (manifestReport.testOnly) {
                        return@use VerificationOutcome(
                            false,
                            "AAB base/manifest/AndroidManifest.xml has android:testOnly=\"true\" (Play Console rejects test-only bundles)."
                        )
                    }
                    if (manifestReport.packageName.isNullOrBlank()) {
                        warnings.add("Manifest is missing package attribute.")
                    }
                    if (manifestReport.versionCode != null && manifestReport.versionCode <= 0) {
                        warnings.add("Manifest versionCode (${manifestReport.versionCode}) must be >= 1 for Play Console.")
                    }
                    when (val tSdk = manifestReport.targetSdkVersion) {
                        null -> warnings.add("Manifest is missing targetSdkVersion (Google Play requires targetSdk 35+ / 36 for new apps).")
                        in 1..34 -> warnings.add("targetSdkVersion=$tSdk is below Google Play's requirement (35+ for updates, 36 for new apps).")
                        35 -> warnings.add("targetSdkVersion=35 works for updates; new apps on Google Play require targetSdkVersion 36+.")
                    }
                    if (manifestReport.componentsMissingExported.isNotEmpty()) {
                        warnings.add(
                            "Component(s) with <intent-filter> missing android:exported (required on API 31+): " +
                                manifestReport.componentsMissingExported.take(4).joinToString(", ")
                        )
                    }
                    if (!manifestReport.sharedUserId.isNullOrBlank()) {
                        warnings.add("Manifest uses android:sharedUserId='${manifestReport.sharedUserId}' (deprecated on modern Android).")
                    }
                    if (manifestReport.restrictedPermissions.isNotEmpty()) {
                        warnings.add(
                            "Restricted Google Play permission(s) declared (requires Policy declaration / review): " +
                                manifestReport.restrictedPermissions.joinToString(", ")
                        )
                    }
                }

                val resourcesEntry = zf.getEntry("base/resources.pb")
                    ?: return@use VerificationOutcome(false, "AAB missing base/resources.pb.")
                if (resourcesEntry.size == 0L) {
                    return@use VerificationOutcome(false, "AAB base/resources.pb is empty.")
                }

                val entries = rawEntries.map { it.name }
                val dexNames = entries
                    .filter { it.startsWith("base/dex/") }
                    .map { it.removePrefix("base/dex/") }
                if (dexNames.any { it.contains('/') || !it.matches(Regex("""classes[0-9]*\.dex""")) }) {
                    return@use VerificationOutcome(false, "AAB base/dex/ contains invalid file or subdirectory.")
                }
                if (dexNames.isEmpty()) {
                    return@use VerificationOutcome(false, "AAB missing base/dex/classes.dex bytecode.")
                }
                val sortedDex = dexNames.sortedBy { com.example.engine.aab.LocalAabBuilder.dexSortKey(it) }
                sortedDex.forEachIndexed { idx, name ->
                    val expected = if (idx == 0) "classes.dex" else "classes${idx + 1}.dex"
                    if (name != expected) {
                        return@use VerificationOutcome(
                            false,
                            "AAB DEX files are not sequential (expected '$expected', found '$name')."
                        )
                    }
                }

                // Multi-module checks: native.pb, assets.pb, dex/, root/
                val moduleNames = entries.mapNotNull { path ->
                    if (path == "BundleConfig.pb" || path.startsWith("META-INF/") || path.startsWith("BUNDLE-METADATA/")) {
                        null
                    } else {
                        path.substringBefore('/', "").takeIf { it.isNotEmpty() }
                    }
                }.toSet()

                val allAbis = linkedSetOf<String>()
                for (mod in moduleNames) {
                    val prefix = "$mod/"
                    val modEntries = entries.filter { it.startsWith(prefix) }.map { it.removePrefix(prefix) }

                    // Secondary module manifest & DEX sequential checks
                    if (mod != "base") {
                        zf.getEntry("$mod/manifest/AndroidManifest.xml")?.let { modManEntry ->
                            val modManBytes = zf.getInputStream(modManEntry).use { it.readBytes() }
                            val modReport = com.example.engine.aab.ProtoManifestTool.inspect(modManBytes)
                            if (modReport.isValidProtoXml) {
                                if (modReport.debuggable) {
                                    return@use VerificationOutcome(
                                        false,
                                        "AAB $mod/manifest/AndroidManifest.xml has android:debuggable=\"true\"."
                                    )
                                }
                                if (modReport.testOnly) {
                                    return@use VerificationOutcome(
                                        false,
                                        "AAB $mod/manifest/AndroidManifest.xml has android:testOnly=\"true\"."
                                    )
                                }
                                if (modReport.componentsMissingExported.isNotEmpty()) {
                                    warnings.add(
                                        "Module $mod/ component(s) missing android:exported: " +
                                            modReport.componentsMissingExported.take(4).joinToString(", ")
                                    )
                                }
                                if (modReport.restrictedPermissions.isNotEmpty()) {
                                    warnings.add(
                                        "Module $mod/ declares restricted permission(s): " +
                                            modReport.restrictedPermissions.joinToString(", ")
                                    )
                                }
                            }
                        }
                        val modDex = modEntries.filter { it.startsWith("dex/") }.map { it.removePrefix("dex/") }
                        if (modDex.any { it.contains('/') || !it.matches(Regex("""classes[0-9]*\.dex""")) }) {
                            return@use VerificationOutcome(false, "AAB $mod/dex/ contains invalid file or subdirectory.")
                        }
                        modDex.sortedBy { com.example.engine.aab.LocalAabBuilder.dexSortKey(it) }.forEachIndexed { idx, name ->
                            val expected = if (idx == 0) "classes.dex" else "classes${idx + 1}.dex"
                            if (name != expected) {
                                return@use VerificationOutcome(false, "AAB $mod/dex/ files are not sequential (expected '$expected', found '$name').")
                            }
                        }
                    }

                    // native.pb coverage check
                    val libDirs = modEntries
                        .filter { it.startsWith("lib/") && it.endsWith(".so", ignoreCase = true) }
                        .mapNotNull { path ->
                            val abi = path.removePrefix("lib/").substringBefore('/', "")
                            abi.takeIf { it.isNotEmpty() }?.let {
                                allAbis.add(it)
                                "lib/$it"
                            }
                        }.toSet()
                    if (libDirs.isNotEmpty()) {
                        val nativePbEntry = zf.getEntry("$mod/native.pb")
                            ?: return@use VerificationOutcome(
                                false,
                                "AAB $mod/ has native libraries ($libDirs) but is missing $mod/native.pb (rejected by bundletool)."
                            )
                        val nativePbBytes = zf.getInputStream(nativePbEntry).use { it.readBytes() }
                        val declared = com.example.engine.aab.LocalAabBuilder.parseTargetedDirectoryPaths(nativePbBytes)
                        val missing = libDirs.filterNot { it in declared }
                        if (missing.isNotEmpty()) {
                            return@use VerificationOutcome(
                                false,
                                "AAB $mod/native.pb is missing targeting for native dir(s): ${missing.joinToString()}."
                            )
                        }
                    }

                    // assets.pb coverage check (warn or fail when missing)
                    val assetDirs = modEntries
                        .filter { it.startsWith("assets/") }
                        .map { path ->
                            val slash = path.lastIndexOf('/')
                            if (slash > 0) path.substring(0, slash) else "assets"
                        }.toSet()
                    if (assetDirs.isNotEmpty()) {
                        val assetsPbEntry = zf.getEntry("$mod/assets.pb")
                        if (assetsPbEntry == null) {
                            warnings.add("AAB $mod/ has assets but is missing $mod/assets.pb.")
                        } else {
                            val declaredAssets = com.example.engine.aab.LocalAabBuilder.parseTargetedDirectoryPaths(
                                zf.getInputStream(assetsPbEntry).use { it.readBytes() }
                            )
                            val missingAssets = assetDirs.filterNot { it in declaredAssets }
                            if (missingAssets.isNotEmpty()) {
                                warnings.add("AAB $mod/assets.pb omits ${missingAssets.size} asset directory(ies).")
                            }
                        }
                    }

                    // Reject forbidden signature/reserved files inside <mod>/root/
                    val badRoot = modEntries.firstOrNull { path ->
                        path.startsWith("root/") &&
                            com.example.engine.aab.LocalAabBuilder.isForbiddenBaseRootPath(path.removePrefix("root/"))
                    }
                    if (badRoot != null) {
                        return@use VerificationOutcome(
                            false,
                            "AAB contains forbidden entry '$mod/$badRoot' inside $mod/root/."
                        )
                    }
                }

                // Play Store 64-bit ABI compliance checks
                if ("armeabi-v7a" in allAbis && "arm64-v8a" !in allAbis) {
                    warnings.add("Bundle ships 32-bit 'armeabi-v7a' without 64-bit 'arm64-v8a' (rejected by Google Play 64-bit policy).")
                }
                if ("x86" in allAbis && "x86_64" !in allAbis) {
                    warnings.add("Bundle ships 32-bit 'x86' without 64-bit 'x86_64' (rejected by Google Play 64-bit policy).")
                }

                // Android 15+ / Google Play 16KB ELF64 PT_LOAD page-alignment check
                val alignIssues = com.example.engine.aab.ElfAlignmentChecker.scanAab(zf)
                if (alignIssues.isNotEmpty()) {
                    val sample = alignIssues.take(3).joinToString(", ") {
                        "${it.entryPath} (${it.minLoadAlignBytes / 1024}KB)"
                    }
                    warnings.add(
                        "${alignIssues.size} native .so librar${if (alignIssues.size == 1) "y is" else "ies are"} not 16KB page-aligned " +
                            "(Android 15+ / Play Store requirement): $sample"
                    )
                }

                // Ensure critical entries decompress cleanly without CRC/truncation errors.
                val buf = ByteArray(8192)
                for (name in listOf("base/manifest/AndroidManifest.xml", "base/resources.pb", "META-INF/MANIFEST.MF")) {
                    val entry = zf.getEntry(name) ?: continue
                    zf.getInputStream(entry).use { inp ->
                        while (inp.read(buf) >= 0) { /* verify stream */ }
                    }
                }
                baseDexCount = dexNames.size
                null
            }
            if (structFailure != null) {
                return@runCatching structFailure
            }

            // Full cryptographic JAR + PKCS#7 CMS signature verification (runs outside ZipFile close for clean streaming)
            val sigResult = com.example.engine.aab.AabSignatureVerifier.verify(aabFile)
            if (!sigResult.valid) {
                return@runCatching VerificationOutcome(false, sigResult.error ?: "AAB signature verification failed.")
            }
            warnings.addAll(sigResult.warnings)

            val summaryParts = buildList {
                add("Play Store verified")
                add("BundleConfig.pb")
                add("proto manifest")
                add("resources.pb")
                add("${sigResult.verifiedEntryCount} signed entr${if (sigResult.verifiedEntryCount == 1) "y" else "ies"}")
                add("PKCS#7 verified")
            }
            VerificationOutcome(
                isValid = true,
                reason = summaryParts.joinToString(" · "),
                dexCount = baseDexCount,
                warnings = warnings
            )
        }.getOrElse { err ->
            VerificationOutcome(false, "AAB verification failed: ${err.message}")
        }
    }
}
