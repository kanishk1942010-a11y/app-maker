package com.example.engine.aab

import com.example.engine.signing.LocalSigningKeyManager
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.math.BigInteger
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.Signature
import java.util.Base64
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/**
 * Pure on-device offline Android App Bundle (.aab) packager, Play Store repair engine,
 * and RFC 5652 / PKCS#7 JAR signer.
 *
 * Uses proto-format resources produced by `aapt2 link --proto-format`, Release DEX bytecode from
 * D8, app assets and native libraries, valid binary protobufs (`BundleConfig.pb`, `base/native.pb`,
 * `base/assets.pb`), and standard JAR signing (`META-INF/MANIFEST.MF`, `META-INF/<ALIAS>.SF`,
 * `META-INF/<ALIAS>.RSA`) compatible with JDK `jarsigner -verify`, Google `bundletool`, and
 * Google Play Console.
 */
class LocalAabBuilder {

    data class AabSignResult(
        val signed: Boolean,
        val signatureScheme: String,
        val signerSha256: String?
    )

    data class AabRepairReport(
        val fixesApplied: List<String>,
        val strippedSignatureCount: Int,
        val removedDirectoryEntries: Int,
        val nativeAbisFound: List<String>,
        val assetDirCount: Int
    )

    /**
     * Packages a complete unsigned `.aab` from proto-format AAPT2 output + DEX + assets + jniLibs.
     */
    fun buildUnsignedAab(
        protoResourcesZip: File,
        dexFiles: List<File>,
        assetsDirs: List<File>,
        jniLibDirs: List<File>,
        outputUnsignedAab: File,
        abiFilters: Set<String> = emptySet(),
        javaResourceDirs: List<File> = emptyList(),
        mergedServices: Map<String, ByteArray> = emptyMap()
    ) {
        require(protoResourcesZip.isFile) {
            "Proto-format resources archive not found: ${protoResourcesZip.absolutePath}"
        }
        val validDexFiles = dexFiles
            .filter { it.isFile && it.extension.equals("dex", ignoreCase = true) }
            .sortedBy { dexSortKey(it.name) }
        require(validDexFiles.isNotEmpty()) {
            "At least one compiled DEX file is required to build an AAB."
        }
        outputUnsignedAab.parentFile?.mkdirs()

        val written = HashSet<String>()
        val writtenNativeDirs = linkedSetOf<String>()
        val writtenAssetDirs = linkedSetOf<String>()
        val ioBuf = ByteArray(64 * 1024)

        ZipOutputStream(BufferedOutputStream(FileOutputStream(outputUnsignedAab), 64 * 1024)).use { zos ->
            // 1. Root BundleConfig.pb (valid proto3 binary matching google/bundletool config.proto)
            writeEntry(zos, "BundleConfig.pb", buildBundleConfigPb(), written)

            // 1b. Standard AGP metadata entry accepted by bundletool and Play Console.
            writeEntry(
                zos,
                APP_METADATA_PATH,
                APP_METADATA_CONTENT.toByteArray(StandardCharsets.UTF_8),
                written
            )

            // 2. Proto-format base module manifest, resources.pb, and res/**
            ZipFile(protoResourcesZip).use { resZip ->
                val entries = resZip.entries()
                while (entries.hasMoreElements()) {
                    val entry = entries.nextElement()
                    if (entry.isDirectory) continue
                    val norm = normalizeSafePath(entry.name) ?: continue
                    val targetPath = when {
                        norm == "AndroidManifest.xml" -> "base/manifest/AndroidManifest.xml"
                        norm == "resources.pb" -> "base/resources.pb"
                        norm.startsWith("res/") -> "base/$norm"
                        norm.startsWith("assets/") -> {
                            recordAssetDir("base/$norm", writtenAssetDirs)
                            "base/$norm"
                        }
                        norm.startsWith("lib/") -> {
                            val sub = norm.removePrefix("lib/")
                            val abi = sub.substringBefore('/', "")
                            if (abi.isEmpty() || !norm.endsWith(".so", ignoreCase = true)) continue
                            if (abiFilters.isNotEmpty() && abi !in abiFilters) continue
                            if (abiToEnumValue(abi) != null) writtenNativeDirs.add("lib/$abi")
                            "base/$norm"
                        }
                        else -> {
                            if (isForbiddenBaseRootPath(norm)) continue
                            "base/root/$norm"
                        }
                    }
                    resZip.getInputStream(entry).use { ins ->
                        writeStreamEntry(zos, targetPath, ins, written, ioBuf)
                    }
                }
            }

            // 3. Base DEX files sorted numerically and named sequentially (classes.dex, classes2.dex, ...)
            validDexFiles.forEachIndexed { idx, dex ->
                val targetName = if (idx == 0) "classes.dex" else "classes${idx + 1}.dex"
                dex.inputStream().use { ins ->
                    writeStreamEntry(zos, "base/dex/$targetName", ins, written, ioBuf)
                }
            }

            // 4. App + sub-module + AAR assets (base/assets/**)
            for (assetsDir in assetsDirs) {
                if (!assetsDir.isDirectory) continue
                assetsDir.walkTopDown().filter { it.isFile }.forEach { f ->
                    val sub = normalizeSafePath(f.relativeTo(assetsDir).invariantSeparatorsPath) ?: return@forEach
                    val rel = "base/assets/$sub"
                    if (written.contains(rel)) return@forEach
                    recordAssetDir(rel, writtenAssetDirs)
                    f.inputStream().use { ins ->
                        writeStreamEntry(zos, rel, ins, written, ioBuf)
                    }
                }
            }

            // 5. Native libraries (base/lib/<abi>/*.so)
            for (jniDir in jniLibDirs) {
                if (!jniDir.isDirectory) continue
                jniDir.walkTopDown()
                    .filter { it.isFile && it.extension.equals("so", ignoreCase = true) }
                    .forEach { f ->
                        val subPath = normalizeSafePath(f.relativeTo(jniDir).invariantSeparatorsPath) ?: return@forEach
                        val slashIdx = subPath.indexOf('/')
                        if (slashIdx <= 0) return@forEach
                        val abi = subPath.substring(0, slashIdx)
                        if (abiFilters.isNotEmpty() && abi !in abiFilters) return@forEach
                        if (abiToEnumValue(abi) == null) return@forEach
                        val rel = "base/lib/$subPath"
                        if (written.contains(rel)) return@forEach
                        writtenNativeDirs.add("lib/$abi")
                        f.inputStream().use { ins ->
                            writeStreamEntry(zos, rel, ins, written, ioBuf)
                        }
                    }
            }

            // 6. Module protobuf metadata: base/native.pb & base/assets.pb
            if (writtenNativeDirs.isNotEmpty()) {
                writeEntry(zos, "base/native.pb", buildNativeLibrariesPb(writtenNativeDirs), written)
            }
            if (writtenAssetDirs.isNotEmpty()) {
                writeEntry(zos, "base/assets.pb", buildAssetsPb(writtenAssetDirs), written)
            }

            // 7. Merged META-INF/services/** and app/sub-module Java resources (base/root/**)
            for ((servicePath, bytes) in mergedServices) {
                val safeService = normalizeSafePath(servicePath) ?: continue
                if (isForbiddenBaseRootPath(safeService)) continue
                writeEntry(zos, "base/root/$safeService", bytes, written)
            }
            for (resDir in javaResourceDirs) {
                if (!resDir.isDirectory) continue
                resDir.walkTopDown().filter { it.isFile }.forEach { f ->
                    val rel = normalizeSafePath(f.relativeTo(resDir).invariantSeparatorsPath) ?: return@forEach
                    if (rel.startsWith("META-INF/services/")) return@forEach
                    if (isForbiddenBaseRootPath(rel)) return@forEach
                    f.inputStream().use { ins ->
                        writeStreamEntry(zos, "base/root/$rel", ins, written, ioBuf)
                    }
                }
            }
        }
    }

    /**
     * Repairs an existing `.aab` (signed or unsigned, including bundles produced by older versions
     * of ZIP2APK Builder) so it complies with Google `bundletool` and Play Console validation rules:
     * - Strips old JAR signature entries (`META-INF/`), directory entries, and invalid paths
     * - Fixes `BundleConfig.pb` if `bundletool.version` was missing or stored in reserved field 1
     * - Cleans forbidden/signature entries from `base/root/`
     * - Re-sorts and re-indexes `base/dex/classes*.dex` sequentially if non-sequential
     * - Generates `base/native.pb` for native `.so` libs under `base/lib/<abi>/` and `base/assets.pb` for `base/assets/`
     */
    fun repairAabForPlayStore(
        inputAab: File,
        outputUnsignedAab: File
    ): AabRepairReport {
        require(inputAab.isFile) { "Input AAB not found: ${inputAab.absolutePath}" }
        outputUnsignedAab.parentFile?.mkdirs()

        val fixes = mutableListOf<String>()
        var strippedSigCount = 0
        var removedDirCount = 0
        var removedBadRootCount = 0
        val nativeDirsByModule = linkedMapOf<String, LinkedHashSet<String>>()
        val assetDirsByModule = linkedMapOf<String, LinkedHashSet<String>>()
        val dexEntriesByModule = linkedMapOf<String, MutableList<Pair<String, ZipEntry>>>()
        val existingNativePbByModule = linkedMapOf<String, ByteArray>()
        val existingAssetsPbByModule = linkedMapOf<String, ByteArray>()
        val ioBuf = ByteArray(64 * 1024)
        val written = HashSet<String>()

        ZipFile(inputAab).use { zf ->
            val allEntries = zf.entries().toList()
            val validFiles = mutableListOf<Pair<String, ZipEntry>>()
            var existingBundleConfig: ByteArray? = null
            var hasAppMetadata = false
            val sanitizedManifests = linkedMapOf<String, ByteArray>()

            for (entry in allEntries) {
                if (entry.isDirectory) {
                    removedDirCount++
                    continue
                }
                val norm = normalizeSafePath(entry.name)
                if (norm == null) {
                    removedDirCount++
                    continue
                }
                if (isExistingSignatureEntry(norm)) {
                    strippedSigCount++
                    continue
                }
                if (norm == "BundleConfig.pb") {
                    existingBundleConfig = zf.getInputStream(entry).use { it.readBytes() }
                    continue
                }
                if (norm == APP_METADATA_PATH) {
                    hasAppMetadata = true
                    validFiles.add(norm to entry)
                    continue
                }
                if (norm.startsWith("BUNDLE-METADATA/") || norm.startsWith("META-INF/")) {
                    validFiles.add(norm to entry)
                    continue
                }

                val slash = norm.indexOf('/')
                if (slash <= 0) {
                    // Stray non-config file at archive root is rejected by bundletool.
                    removedBadRootCount++
                    continue
                }
                val moduleName = norm.substring(0, slash)
                val moduleRel = norm.substring(slash + 1)

                when {
                    moduleRel == "native.pb" -> {
                        existingNativePbByModule[moduleName] = zf.getInputStream(entry).use { it.readBytes() }
                    }
                    moduleRel == "assets.pb" -> {
                        existingAssetsPbByModule[moduleName] = zf.getInputStream(entry).use { it.readBytes() }
                    }
                    moduleRel == "manifest/AndroidManifest.xml" -> {
                        val rawManifest = zf.getInputStream(entry).use { it.readBytes() }
                        val sanitized = ProtoManifestTool.sanitizeForPlayStore(rawManifest, autoFixExported = true)
                        if (sanitized.modified) {
                            sanitizedManifests[norm] = sanitized.bytes
                            if (sanitized.clearedDebuggable) {
                                fixes.add("Cleared android:debuggable=true from $norm")
                            }
                            if (sanitized.clearedTestOnly) {
                                fixes.add("Cleared android:testOnly=true from $norm")
                            }
                            if (sanitized.addedExportedComponents.isNotEmpty()) {
                                fixes.add(
                                    "Added android:exported to ${sanitized.addedExportedComponents.size} component(s) in $norm: " +
                                        sanitized.addedExportedComponents.take(4).joinToString(", ")
                                )
                            }
                        } else {
                            validFiles.add(norm to entry)
                        }
                    }
                    moduleRel.startsWith("dex/") -> {
                        val fileName = moduleRel.removePrefix("dex/")
                        if (!fileName.contains('/') && fileName.matches(DEX_FILE_REGEX)) {
                            dexEntriesByModule.getOrPut(moduleName) { mutableListOf() }.add(fileName to entry)
                        } else {
                            removedBadRootCount++
                        }
                    }
                    moduleRel.startsWith("root/") -> {
                        val sub = moduleRel.removePrefix("root/")
                        if (isForbiddenBaseRootPath(sub)) {
                            removedBadRootCount++
                        } else {
                            validFiles.add(norm to entry)
                        }
                    }
                    moduleRel.startsWith("lib/") -> {
                        val sub = moduleRel.removePrefix("lib/")
                        val abi = sub.substringBefore('/', "")
                        val rest = sub.substringAfter('/', "")
                        // bundletool requires flat lib/<abi>/<file>.so with known ABI name.
                        if (abi.isNotEmpty() && rest.isNotEmpty() && !rest.contains('/') &&
                            rest.endsWith(".so", ignoreCase = true) && abiToEnumValue(abi) != null
                        ) {
                            nativeDirsByModule.getOrPut(moduleName) { linkedSetOf() }.add("lib/$abi")
                            validFiles.add(norm to entry)
                        } else {
                            removedBadRootCount++
                        }
                    }
                    moduleRel.startsWith("assets/") -> {
                        val set = assetDirsByModule.getOrPut(moduleName) { linkedSetOf() }
                        recordAssetDir("base/$moduleRel", set)
                        validFiles.add(norm to entry)
                    }
                    else -> validFiles.add(norm to entry)
                }
            }

            if (removedDirCount > 0) {
                fixes.add("Removed $removedDirCount illegal directory/unsafe ZIP entry(ies)")
            }
            if (removedBadRootCount > 0) {
                fixes.add("Removed $removedBadRootCount reserved/invalid entry(ies)")
            }

            // Validate and repair BundleConfig.pb thoroughly
            val configIssues = existingBundleConfig?.let { validateBundleConfigPb(it) }
                ?: listOf("missing BundleConfig.pb")
            val finalBundleConfig = if (existingBundleConfig == null || configIssues.isNotEmpty()) {
                fixes.add("Rebuilt BundleConfig.pb (${configIssues.joinToString("; ")})")
                buildBundleConfigPb()
            } else {
                existingBundleConfig
            }

            ZipOutputStream(BufferedOutputStream(FileOutputStream(outputUnsignedAab), 64 * 1024)).use { zos ->
                writeEntry(zos, "BundleConfig.pb", finalBundleConfig, written)
                if (!hasAppMetadata) {
                    writeEntry(zos, APP_METADATA_PATH, APP_METADATA_CONTENT.toByteArray(StandardCharsets.UTF_8), written)
                    fixes.add("Added standard BUNDLE-METADATA app-metadata.properties")
                }
                for ((manifestPath, manifestBytes) in sanitizedManifests) {
                    writeEntry(zos, manifestPath, manifestBytes, written)
                }

                for ((norm, entry) in validFiles) {
                    zf.getInputStream(entry).use { ins ->
                        writeStreamEntry(zos, norm, ins, written, ioBuf)
                    }
                }

                // Write sequential classes*.dex for every module
                for ((moduleName, dexEntries) in dexEntriesByModule) {
                    val sortedDex = dexEntries.sortedBy { dexSortKey(it.first) }
                    var dexRenamed = false
                    sortedDex.forEachIndexed { idx, (name, _) ->
                        val expected = if (idx == 0) "classes.dex" else "classes${idx + 1}.dex"
                        if (name != expected) dexRenamed = true
                    }
                    if (dexRenamed) {
                        fixes.add("Normalized ${sortedDex.size} DEX file(s) in $moduleName/dex/ to sequential classes*.dex")
                    }
                    sortedDex.forEachIndexed { idx, (_, entry) ->
                        val targetName = if (idx == 0) "classes.dex" else "classes${idx + 1}.dex"
                        zf.getInputStream(entry).use { ins ->
                            writeStreamEntry(zos, "$moduleName/dex/$targetName", ins, written, ioBuf)
                        }
                    }
                }

                // Rebuild or preserve native.pb for every module
                val allNativeModules = (nativeDirsByModule.keys + existingNativePbByModule.keys).distinct()
                for (moduleName in allNativeModules) {
                    val foundDirs = nativeDirsByModule[moduleName].orEmpty()
                    val existingBytes = existingNativePbByModule[moduleName]
                    if (foundDirs.isNotEmpty()) {
                        val existingPaths = existingBytes?.let { parseTargetedDirectoryPaths(it) }.orEmpty()
                        val needsRebuild = existingBytes == null ||
                            !foundDirs.all { it in existingPaths } ||
                            existingPaths.any { it !in foundDirs }
                        if (needsRebuild) {
                            writeEntry(zos, "$moduleName/native.pb", buildNativeLibrariesPb(foundDirs), written)
                            fixes.add("Generated $moduleName/native.pb for ABI(s): ${foundDirs.joinToString { it.removePrefix("lib/") }}")
                        } else {
                            writeEntry(zos, "$moduleName/native.pb", existingBytes, written)
                        }
                    } else if (existingBytes != null) {
                        fixes.add("Removed stale $moduleName/native.pb (no native .so libraries present)")
                    }
                }

                // Rebuild or preserve assets.pb for every module
                val allAssetModules = (assetDirsByModule.keys + existingAssetsPbByModule.keys).distinct()
                for (moduleName in allAssetModules) {
                    val foundDirs = assetDirsByModule[moduleName].orEmpty()
                    val existingBytes = existingAssetsPbByModule[moduleName]
                    if (foundDirs.isNotEmpty()) {
                        val existingPaths = existingBytes?.let { parseTargetedDirectoryPaths(it) }.orEmpty()
                        val needsRebuild = existingBytes == null ||
                            !foundDirs.all { it in existingPaths } ||
                            existingPaths.any { it !in foundDirs }
                        if (needsRebuild) {
                            writeEntry(zos, "$moduleName/assets.pb", buildAssetsPb(foundDirs), written)
                            fixes.add("Generated $moduleName/assets.pb for ${foundDirs.size} asset directory(ies)")
                        } else {
                            writeEntry(zos, "$moduleName/assets.pb", existingBytes, written)
                        }
                    } else if (existingBytes != null) {
                        fixes.add("Removed stale $moduleName/assets.pb (no assets present)")
                    }
                }
            }
        }

        val allNativeAbis = nativeDirsByModule.values.flatten().map { it.removePrefix("lib/") }.distinct().sorted()
        val totalAssetDirs = assetDirsByModule.values.sumOf { it.size }
        return AabRepairReport(
            fixesApplied = fixes,
            strippedSignatureCount = strippedSigCount,
            removedDirectoryEntries = removedDirCount,
            nativeAbisFound = allNativeAbis,
            assetDirCount = totalAssetDirs
        )
    }

    /**
     * Signs an `.aab` using JAR signature scheme v1 with SHA-256 digests and a detached RFC 5652 /
     * PKCS#7 `SignedData` block (`META-INF/<ALIAS>.RSA`), directly verifiable by `jarsigner -verify`.
     */
    fun signAab(
        unsignedAab: File,
        outputSignedAab: File,
        identity: LocalSigningKeyManager.LocalSigningIdentity
    ): AabSignResult {
        require(unsignedAab.isFile) { "Unsigned AAB not found: ${unsignedAab.absolutePath}" }
        val cert = identity.certificate
        val certIssues = LocalSigningKeyManager.validateCertificateForPlayStore(cert)
        require(certIssues.isEmpty()) {
            certIssues.joinToString(" ") + " Regenerate or import a valid Play Store upload keystore."
        }
        outputSignedAab.parentFile?.mkdirs()

        val sigBaseName = sanitizeSigFileName(identity.alias)
        val manifestSections = linkedMapOf<String, ByteArray>()
        val ioBuf = ByteArray(64 * 1024)

        // Pass 1: stream SHA-256 digests without holding archive payloads in memory.
        ZipFile(unsignedAab).use { zf ->
            val entries = zf.entries().toList()
                .filter { !it.isDirectory }
                .filterNot { isExistingSignatureEntry(it.name) }
                .sortedBy { it.name }

            for (entry in entries) {
                val norm = normalizeSafePath(entry.name) ?: continue
                val b64Sha = zf.getInputStream(entry).use { base64Sha256Stream(it, ioBuf) }
                val section = buildString {
                    append(wrapManifestLine("Name: $norm"))
                    append("\r\n")
                    append(wrapManifestLine("SHA-256-Digest: $b64Sha"))
                    append("\r\n\r\n")
                }.toByteArray(StandardCharsets.UTF_8)
                manifestSections[entry.name] = section
            }
        }

        // Build META-INF/MANIFEST.MF
        val mainAttrsBytes = "Manifest-Version: 1.0\r\nCreated-By: ZIP2APK Builder\r\n\r\n"
            .toByteArray(StandardCharsets.UTF_8)
        val manifestOut = ByteArrayOutputStream()
        manifestOut.write(mainAttrsBytes)
        manifestSections.values.forEach { manifestOut.write(it) }
        val manifestBytes = manifestOut.toByteArray()

        // Build META-INF/<ALIAS>.SF (matching JDK jarsigner headers)
        val sfOut = ByteArrayOutputStream()
        val manifestDigestB64 = base64Sha256(manifestBytes)
        val mainAttrsDigestB64 = base64Sha256(mainAttrsBytes)
        sfOut.write(
            buildString {
                append(wrapManifestLine("Signature-Version: 1.0"))
                append("\r\n")
                append(wrapManifestLine("Created-By: ZIP2APK Builder"))
                append("\r\n")
                append(wrapManifestLine("SHA-256-Digest-Manifest: $manifestDigestB64"))
                append("\r\n")
                append(wrapManifestLine("SHA-256-Digest-Manifest-Main-Attributes: $mainAttrsDigestB64"))
                append("\r\n\r\n")
            }.toByteArray(StandardCharsets.UTF_8)
        )
        for ((name, sectionBytes) in manifestSections) {
            val norm = normalizeSafePath(name) ?: continue
            val sectionDigestB64 = base64Sha256(sectionBytes)
            val sfSection = buildString {
                append(wrapManifestLine("Name: $norm"))
                append("\r\n")
                append(wrapManifestLine("SHA-256-Digest: $sectionDigestB64"))
                append("\r\n\r\n")
            }.toByteArray(StandardCharsets.UTF_8)
            sfOut.write(sfSection)
        }
        val sfBytes = sfOut.toByteArray()

        // Build META-INF/<ALIAS>.RSA / .EC / .DSA (detached PKCS#7 / CMS SignedData over sfBytes)
        val (sigExt, sigAlgLabel, rsaBytes) = buildPkcs7SignatureBlock(sfBytes, identity)

        val written = HashSet<String>()
        // Pass 2: stream payloads directly from unsignedAab into outputSignedAab.
        ZipOutputStream(BufferedOutputStream(FileOutputStream(outputSignedAab), 64 * 1024)).use { zos ->
            writeEntry(zos, "META-INF/MANIFEST.MF", manifestBytes, written)
            writeEntry(zos, "META-INF/$sigBaseName.SF", sfBytes, written)
            writeEntry(zos, "META-INF/$sigBaseName.$sigExt", rsaBytes, written)
            ZipFile(unsignedAab).use { zf ->
                for (entryName in manifestSections.keys) {
                    val entry = zf.getEntry(entryName) ?: continue
                    val norm = normalizeSafePath(entryName) ?: continue
                    zf.getInputStream(entry).use { ins ->
                        writeStreamEntry(zos, norm, ins, written, ioBuf)
                    }
                }
            }
        }

        val certSha = MessageDigest.getInstance("SHA-256")
            .digest(cert.encoded)
            .joinToString(":") { "%02X".format(it) }

        return AabSignResult(
            signed = true,
            signatureScheme = "JAR Signed AAB ($sigAlgLabel / PKCS#7)",
            signerSha256 = certSha
        )
    }

    /**
     * Convenience method to build and sign a Release `.aab` in one call.
     */
    fun buildAndSignAab(
        protoResourcesZip: File,
        dexFiles: List<File>,
        assetsDirs: List<File>,
        jniLibDirs: List<File>,
        outputSignedAab: File,
        identity: LocalSigningKeyManager.LocalSigningIdentity,
        tempDir: File,
        abiFilters: Set<String> = emptySet(),
        javaResourceDirs: List<File> = emptyList(),
        mergedServices: Map<String, ByteArray> = emptyMap()
    ): AabSignResult {
        tempDir.mkdirs()
        val unsignedAab = File(tempDir, "${outputSignedAab.nameWithoutExtension}-unsigned.aab")
        return try {
            buildUnsignedAab(
                protoResourcesZip = protoResourcesZip,
                dexFiles = dexFiles,
                assetsDirs = assetsDirs,
                jniLibDirs = jniLibDirs,
                outputUnsignedAab = unsignedAab,
                abiFilters = abiFilters,
                javaResourceDirs = javaResourceDirs,
                mergedServices = mergedServices
            )
            signAab(unsignedAab, outputSignedAab, identity)
        } finally {
            unsignedAab.delete()
        }
    }

    /**
     * Encodes a valid binary protobuf `android.bundle.BundleConfig` matching google/bundletool `config.proto`:
     *   bundletool { version = "1.17.1" }         // field 2 (field 1 is reserved!)
     *   optimizations {
     *     splits_config { split_dimension: ABI, SCREEN_DENSITY, LANGUAGE }
     *     uncompress_native_libraries { enabled = true, alignment = PAGE_ALIGNMENT_16K }
     *   }
     *   compression { uncompressed_glob: [standard AGP/bundletool media globs] }
     */
    internal fun buildBundleConfigPb(): ByteArray {
        // CRITICAL: In google/bundletool config.proto, `message Bundletool { reserved 1; string version = 2; }`
        val bundletoolMsg = protoBytesField(2, DEFAULT_BUNDLETOOL_VERSION.toByteArray(StandardCharsets.UTF_8))

        val splitsConfig = ByteArrayOutputStream().apply {
            // SplitDimension.Value: ABI=1, SCREEN_DENSITY=2, LANGUAGE=3
            listOf(1, 2, 3).forEach { dim ->
                val splitDimMsg = protoVarintField(1, dim.toLong())
                write(protoBytesField(1, splitDimMsg))
            }
        }.toByteArray()

        // UncompressNativeLibraries: bool enabled = 1; PageAlignment alignment = 2 (PAGE_ALIGNMENT_16K = 2)
        val uncompressNativeLibsMsg = ByteArrayOutputStream().apply {
            write(protoVarintField(1, 1L))
            write(protoVarintField(2, 2L))
        }.toByteArray()

        val optimizationsMsg = ByteArrayOutputStream().apply {
            write(protoBytesField(1, splitsConfig))
            write(protoBytesField(2, uncompressNativeLibsMsg))
        }.toByteArray()

        val compressionMsg = ByteArrayOutputStream().apply {
            DEFAULT_UNCOMPRESSED_GLOBS.forEach { glob ->
                write(protoBytesField(1, glob.toByteArray(StandardCharsets.UTF_8)))
            }
        }.toByteArray()

        return ByteArrayOutputStream().apply {
            write(protoBytesField(1, bundletoolMsg))
            write(protoBytesField(2, optimizationsMsg))
            write(protoBytesField(3, compressionMsg))
        }.toByteArray()
    }

    /**
     * Encodes `android.bundle.NativeLibraries` (`base/native.pb`) from module-relative dirs like `lib/arm64-v8a`.
     */
    internal fun buildNativeLibrariesPb(nativeDirs: Collection<String>): ByteArray {
        val out = ByteArrayOutputStream()
        for (dirPath in nativeDirs.distinct().sorted()) {
            val abiName = dirPath.removePrefix("lib/")
            val alias = abiToEnumValue(abiName) ?: continue
            // Abi { AbiAlias alias = 1; }
            val abiMsg = protoVarintField(1, alias.toLong())
            // NativeDirectoryTargeting { Abi abi = 1; }
            val targetingMsg = protoBytesField(1, abiMsg)
            // TargetedNativeDirectory { string path = 1; NativeDirectoryTargeting targeting = 2; }
            val entryMsg = ByteArrayOutputStream().apply {
                write(protoBytesField(1, dirPath.toByteArray(StandardCharsets.UTF_8)))
                write(protoBytesField(2, targetingMsg))
            }.toByteArray()
            // NativeLibraries { repeated TargetedNativeDirectory directory = 1; }
            out.write(protoBytesField(1, entryMsg))
        }
        return out.toByteArray()
    }

    /**
     * Encodes `android.bundle.Assets` (`base/assets.pb`) from module-relative dirs like `assets` or `assets/data`.
     */
    internal fun buildAssetsPb(assetDirs: Collection<String>): ByteArray {
        val out = ByteArrayOutputStream()
        for (dirPath in assetDirs.distinct().sorted()) {
            // TargetedAssetsDirectory { string path = 1; AssetsDirectoryTargeting targeting = 2; }
            val entryMsg = ByteArrayOutputStream().apply {
                write(protoBytesField(1, dirPath.toByteArray(StandardCharsets.UTF_8)))
                write(protoBytesField(2, ByteArray(0)))
            }.toByteArray()
            // Assets { repeated TargetedAssetsDirectory directory = 1; }
            out.write(protoBytesField(1, entryMsg))
        }
        return out.toByteArray()
    }

    private fun recordAssetDir(bundleEntryPath: String, targetSet: MutableSet<String>) {
        if (!bundleEntryPath.startsWith("base/assets/")) return
        val rel = bundleEntryPath.removePrefix("base/") // e.g. "assets/foo.txt" or "assets/sub/bar.bin"
        val slash = rel.lastIndexOf('/')
        val dir = if (slash > 0) rel.substring(0, slash) else "assets"
        targetSet.add(dir)
    }

    private fun buildPkcs7SignatureBlock(
        sfBytes: ByteArray,
        identity: LocalSigningKeyManager.LocalSigningIdentity
    ): Triple<String, String, ByteArray> {
        val keyAlg = identity.privateKey.algorithm.uppercase(Locale.US)
        val (sigExt, jcaAlg, sigOidNodes, includeNullParam) = when (keyAlg) {
            "EC", "ECDSA" -> Quad("EC", "SHA256withECDSA", intArrayOf(1, 2, 840, 10045, 4, 3, 2), false)
            "DSA" -> Quad("DSA", "SHA256withDSA", intArrayOf(2, 16, 840, 1, 101, 3, 4, 3, 2), false)
            // Use sha256WithRSAEncryption (1.2.840.113549.1.1.11) matching JDK jarsigner & RFC 5652.
            else -> Quad("RSA", "SHA256withRSA", intArrayOf(1, 2, 840, 113549, 1, 1, 11), true)
        }

        val oidSignedData = derOid(intArrayOf(1, 2, 840, 113549, 1, 7, 2))
        val oidData = derOid(intArrayOf(1, 2, 840, 113549, 1, 7, 1))
        val oidSha256 = derOid(intArrayOf(2, 16, 840, 1, 101, 3, 4, 2, 1))
        val oidSigAlg = derOid(sigOidNodes)
        val oidContentType = derOid(intArrayOf(1, 2, 840, 113549, 1, 9, 3))
        val oidMessageDigest = derOid(intArrayOf(1, 2, 840, 113549, 1, 9, 4))
        val oidSigningTime = derOid(intArrayOf(1, 2, 840, 113549, 1, 9, 5))

        // Build RFC 5652 signedAttrs (contentType, signingTime, messageDigest) matching JDK jarsigner.
        val sfSha256 = MessageDigest.getInstance("SHA-256").digest(sfBytes)
        val attrContentType = derSequence(oidContentType + derSet(oidData))
        val attrSigningTime = derSequence(oidSigningTime + derSet(derSigningTime(Date())))
        val attrMessageDigest = derSequence(oidMessageDigest + derSet(derOctetString(sfSha256)))
        // DER SET OF requires attributes sorted lexicographically by encoded bytes.
        val sortedAttrs = listOf(attrContentType, attrSigningTime, attrMessageDigest)
            .sortedWith { a, b -> compareUnsignedBytes(a, b) }
        val attrsContent = ByteArrayOutputStream().apply {
            sortedAttrs.forEach { write(it) }
        }.toByteArray()

        // Sign over SET OF (0x31) encoding of signedAttrs per RFC 5652 §5.4.
        val signedAttrsForSigning = derSet(attrsContent)
        val sig = Signature.getInstance(jcaAlg)
        sig.initSign(identity.privateKey)
        sig.update(signedAttrsForSigning)
        val rawSignature = sig.sign()

        val sha256AlgId = derSequence(oidSha256 + derNull())
        val sigAlgId = if (includeNullParam) derSequence(oidSigAlg + derNull()) else derSequence(oidSigAlg)

        val issuerDer = identity.certificate.issuerX500Principal.encoded
        val serialDer = derInteger(identity.certificate.serialNumber)
        val issuerAndSerial = derSequence(issuerDer + serialDer)

        val signerInfo = derSequence(
            derInteger(BigInteger.ONE) + // version 1
                issuerAndSerial +
                sha256AlgId +
                derWrap(0xA0, attrsContent) + // [0] IMPLICIT signedAttrs
                sigAlgId +
                derOctetString(rawSignature)
        )

        // Embed full certificate chain when available (supports CA-issued upload keystores).
        val certsBytes = ByteArrayOutputStream().apply {
            val chain = identity.certificateChain.ifEmpty { listOf(identity.certificate) }
            chain.forEach { write(it.encoded) }
        }.toByteArray()

        val signedData = derSequence(
            derInteger(BigInteger.ONE) + // version 1
                derSet(sha256AlgId) + // digestAlgorithms
                derSequence(oidData) + // encapContentInfo (detached)
                derWrap(0xA0, certsBytes) + // [0] IMPLICIT certificates
                derSet(signerInfo) // signerInfos
        )

        val cmsBytes = derSequence(
            oidSignedData +
                derWrap(0xA0, signedData) // [0] EXPLICIT SignedData
        )
        return Triple(sigExt, jcaAlg, cmsBytes)
    }

    private data class Quad<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)

    private fun derSigningTime(date: Date): ByteArray {
        val cal = java.util.Calendar.getInstance(java.util.TimeZone.getTimeZone("UTC")).apply {
            time = date
        }
        val year = cal.get(java.util.Calendar.YEAR)
        return if (year in 1950..2049) {
            val fmt = java.text.SimpleDateFormat("yyMMddHHmmss'Z'", Locale.US).apply {
                timeZone = java.util.TimeZone.getTimeZone("UTC")
            }
            derWrap(0x17, fmt.format(date).toByteArray(StandardCharsets.US_ASCII))
        } else {
            val fmt = java.text.SimpleDateFormat("yyyyMMddHHmmss'Z'", Locale.US).apply {
                timeZone = java.util.TimeZone.getTimeZone("UTC")
            }
            derWrap(0x18, fmt.format(date).toByteArray(StandardCharsets.US_ASCII))
        }
    }

    private fun compareUnsignedBytes(a: ByteArray, b: ByteArray): Int {
        val min = minOf(a.size, b.size)
        for (i in 0 until min) {
            val cmp = (a[i].toInt() and 0xFF) - (b[i].toInt() and 0xFF)
            if (cmp != 0) return cmp
        }
        return a.size - b.size
    }

    private fun sanitizeSigFileName(alias: String): String {
        val cleaned = alias.uppercase(Locale.US).replace(Regex("[^A-Z0-9_-]"), "").take(8)
        return cleaned.ifBlank { "UPLOAD" }
    }

    private fun base64Sha256(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return Base64.getEncoder().encodeToString(digest)
    }

    private fun base64Sha256Stream(ins: java.io.InputStream, buf: ByteArray): String {
        val md = MessageDigest.getInstance("SHA-256")
        while (true) {
            val n = ins.read(buf)
            if (n < 0) break
            md.update(buf, 0, n)
        }
        return Base64.getEncoder().encodeToString(md.digest())
    }

    /**
     * Wraps a JAR manifest/SF header line so every physical line including CRLF is strictly <= 72 UTF-8 bytes
     * (70 content bytes on the first line; leading space + 69 content bytes on continuation lines).
     */
    internal fun wrapManifestLine(line: String): String {
        val utf8 = line.toByteArray(StandardCharsets.UTF_8)
        if (utf8.size <= 70) return line
        val sb = StringBuilder()
        var lineBytes = 0
        var first = true
        for (ch in line) {
            val chBytes = ch.toString().toByteArray(StandardCharsets.UTF_8).size
            val limit = if (first) 70 else 69
            if (lineBytes + chBytes > limit) {
                sb.append("\r\n ")
                lineBytes = 0
                first = false
            }
            sb.append(ch)
            lineBytes += chBytes
        }
        return sb.toString()
    }

    private fun writeEntry(
        zos: ZipOutputStream,
        path: String,
        bytes: ByteArray,
        written: MutableSet<String>
    ) {
        if (!written.add(path)) return
        val entry = ZipEntry(path).apply {
            method = ZipEntry.DEFLATED
            time = 0L
        }
        zos.putNextEntry(entry)
        zos.write(bytes)
        zos.closeEntry()
    }

    private fun writeStreamEntry(
        zos: ZipOutputStream,
        path: String,
        ins: java.io.InputStream,
        written: MutableSet<String>,
        buf: ByteArray
    ) {
        if (!written.add(path)) return
        val entry = ZipEntry(path).apply {
            method = ZipEntry.DEFLATED
            time = 0L
        }
        zos.putNextEntry(entry)
        while (true) {
            val n = ins.read(buf)
            if (n < 0) break
            zos.write(buf, 0, n)
        }
        zos.closeEntry()
    }

    // --- Minimal proto3 wire helpers ---
    private fun protoVarint(value: Long): ByteArray {
        val out = ByteArrayOutputStream()
        var v = value
        while (true) {
            if ((v and 0x7FL.inv()) == 0L) {
                out.write(v.toInt())
                break
            } else {
                out.write(((v.toInt() and 0x7F) or 0x80))
                v = v ushr 7
            }
        }
        return out.toByteArray()
    }

    private fun protoVarintField(fieldNumber: Int, value: Long): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(protoVarint(((fieldNumber shl 3) or 0).toLong()))
        out.write(protoVarint(value))
        return out.toByteArray()
    }

    private fun protoBytesField(fieldNumber: Int, data: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(protoVarint(((fieldNumber shl 3) or 2).toLong()))
        out.write(protoVarint(data.size.toLong()))
        out.write(data)
        return out.toByteArray()
    }

    // --- Minimal ASN.1 DER helpers ---
    private fun derSequence(content: ByteArray): ByteArray = derWrap(0x30, content)
    private fun derSet(content: ByteArray): ByteArray = derWrap(0x31, content)
    private fun derOctetString(content: ByteArray): ByteArray = derWrap(0x04, content)
    private fun derInteger(value: BigInteger): ByteArray = derWrap(0x02, value.toByteArray())
    private fun derNull(): ByteArray = byteArrayOf(0x05, 0x00)

    private fun derOid(nodes: IntArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(nodes[0] * 40 + nodes[1])
        for (i in 2 until nodes.size) {
            var value = nodes[i]
            if (value == 0) {
                out.write(0)
            } else {
                val stack = mutableListOf<Int>()
                while (value > 0) {
                    stack.add(value and 0x7F)
                    value = value ushr 7
                }
                for (j in stack.indices.reversed()) {
                    out.write(stack[j] or if (j > 0) 0x80 else 0)
                }
            }
        }
        return derWrap(0x06, out.toByteArray())
    }

    private fun derWrap(tag: Int, content: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(tag)
        val len = content.size
        if (len < 128) {
            out.write(len)
        } else {
            val lenBytes = mutableListOf<Byte>()
            var rem = len
            while (rem > 0) {
                lenBytes.add((rem and 0xFF).toByte())
                rem = rem ushr 8
            }
            out.write(0x80 or lenBytes.size)
            for (i in lenBytes.indices.reversed()) {
                out.write(lenBytes[i].toInt() and 0xFF)
            }
        }
        out.write(content)
        return out.toByteArray()
    }

    companion object {
        const val DEFAULT_BUNDLETOOL_VERSION = "1.17.1"
        const val APP_METADATA_PATH = "BUNDLE-METADATA/com.android.tools.build.gradle/app-metadata.properties"
        private const val APP_METADATA_CONTENT =
            "appMetadataVersion=1.1\nandroidGradlePluginVersion=8.7.3\n"
        private val DEX_FILE_REGEX = Regex("""classes[0-9]*\.dex""")

        private val DEFAULT_UNCOMPRESSED_GLOBS = listOf(
            "**.3[gG]2", "**.3[gG][pP]", "**.3[gG][pP][pP]", "**.3[gG][pP][pP]2",
            "**.[aA][aA][cC]", "**.[aA][mM][rR]", "**.[aA][wW][bB]", "**.[gG][iI][fF]",
            "**.[iI][mM][yY]", "**.[jJ][eE][tT]", "**.[jJ][pP][eE][gG]", "**.[jJ][pP][gG]",
            "**.[mM]4[aA]", "**.[mM]4[vV]", "**.[mM][iI][dD]", "**.[mM][iI][dD][iI]",
            "**.[mM][kK][vV]", "**.[mM][pP]2", "**.[mM][pP]3", "**.[mM][pP]4",
            "**.[mM][pP][eE][gG]", "**.[mM][pP][gG]", "**.[oO][gG][gG]", "**.[oO][pP][uU][sS]",
            "**.[pP][nN][gG]", "**.[rR][tT][tT][tT][lL]", "**.[sS][mM][fF]",
            "**.[tT][fF][lL][iI][tT][eE]", "**.[wW][aA][vV]", "**.[wW][eE][bB][mM]",
            "**.[wW][eE][bB][pP]", "**.[wW][mM][aA]", "**.[wW][mM][vV]", "**.[xX][mM][fF]"
        )

        internal fun abiToEnumValue(abi: String): Int? = when (abi.lowercase(Locale.US)) {
            "armeabi" -> 1
            "armeabi-v7a" -> 2
            "arm64-v8a" -> 3
            "x86" -> 4
            "x86_64" -> 5
            "mips" -> 6
            "mips64" -> 7
            "riscv64" -> 8
            else -> null
        }

        internal fun dexSortKey(fileName: String): Int {
            if (fileName == "classes.dex") return 1
            val numStr = fileName.removePrefix("classes").removeSuffix(".dex")
            return numStr.toIntOrNull()?.takeIf { it >= 2 } ?: Int.MAX_VALUE
        }

        internal fun normalizeSafePath(raw: String): String? {
            val norm = raw.replace('\\', '/').trimStart('/')
            if (norm.isEmpty() || norm.endsWith("/")) return null
            val parts = norm.split('/')
            if (parts.any { it.isEmpty() || it == "." || it == ".." }) return null
            return norm
        }

        internal fun isExistingSignatureEntry(name: String): Boolean {
            val upper = name.replace('\\', '/').uppercase(Locale.US)
            if (!upper.startsWith("META-INF/")) return false
            if (upper == "META-INF/MANIFEST.MF") return true
            val fileName = upper.substringAfter("META-INF/")
            if (fileName.contains('/')) return false
            return fileName.endsWith(".SF") ||
                fileName.endsWith(".RSA") ||
                fileName.endsWith(".DSA") ||
                fileName.endsWith(".EC") ||
                fileName.startsWith("SIG-")
        }

        internal fun isForbiddenBaseRootPath(relPath: String): Boolean {
            val clean = relPath.replace('\\', '/').trimStart('/')
            if (isExistingSignatureEntry(clean)) return true
            val first = clean.substringBefore('/')
            return clean == "AndroidManifest.xml" ||
                clean == "resources.arsc" ||
                clean == "resources.pb" ||
                first == "lib" ||
                first == "res" ||
                first == "assets" ||
                first == "dex" ||
                first == "manifest"
        }

        /**
         * Reads `BundleConfig.bundletool.version` (field 2 of Bundletool, field 1 of BundleConfig).
         * Returns `null` if missing or malformed.
         */
        internal fun parseBundleConfigVersion(bytes: ByteArray): String? {
            val bundletoolMsg = readProtoBytesField(bytes, targetField = 1) ?: return null
            val versionBytes = readProtoBytesField(bundletoolMsg, targetField = 2) ?: return null
            return String(versionBytes, StandardCharsets.UTF_8).takeIf { it.isNotBlank() }
        }

        /**
         * Detects the old broken `Bundletool { reserved 1; }` bug where version was written to field 1.
         */
        internal fun hasReservedBundletoolField1(bytes: ByteArray): Boolean {
            val bundletoolMsg = readProtoBytesField(bytes, targetField = 1) ?: return false
            return readProtoBytesField(bundletoolMsg, targetField = 1) != null
        }

        /**
         * Validates `BundleConfig.pb` against Google bundletool / Play Console rules:
         * - valid protobuf message with `bundletool.version` in field 2
         * - no reserved field 1 inside `bundletool`
         * - no invalid uncompressed globs (newline, backslash, `**.arsc`)
         * - `optimizations.uncompress_native_libraries` enabled for modern 16KB page alignment
         */
        internal fun validateBundleConfigPb(bytes: ByteArray): List<String> {
            val issues = mutableListOf<String>()
            if (bytes.isEmpty() || (bytes[0].toInt() and 0xFF) != 0x0A) {
                issues.add("empty or invalid protobuf header")
                return issues
            }
            if (hasReservedBundletoolField1(bytes)) {
                issues.add("bundletool.version stored in reserved field 1 instead of field 2")
            }
            val version = parseBundleConfigVersion(bytes)
            if (version.isNullOrBlank()) {
                issues.add("missing bundletool.version (field 2)")
            }
            // Validate compression.uncompressed_glob (field 3 -> repeated field 1)
            val compressionMsg = readProtoBytesField(bytes, targetField = 3)
            if (compressionMsg != null) {
                val globs = readRepeatedProtoStringField(compressionMsg, targetField = 1)
                for (glob in globs) {
                    if (glob.contains('\n') || glob.contains('\\')) {
                        issues.add("invalid uncompressed glob '$glob'")
                    } else if (glob.equals("**.arsc", ignoreCase = true)) {
                        issues.add("legacy glob '**.arsc' in compression config")
                    }
                }
            }
            // Verify uncompress_native_libraries (field 2 -> field 2: enabled=1, alignment=2)
            val optMsg = readProtoBytesField(bytes, targetField = 2)
            val uncompNative = optMsg?.let { readProtoBytesField(it, targetField = 2) }
            if (uncompNative != null) {
                val enabled = readProtoVarintField(uncompNative, targetField = 1)
                val align = readProtoVarintField(uncompNative, targetField = 2)
                if (enabled == 1L && align != null && align != 2L && align != 0L) {
                    issues.add("native library alignment is not PAGE_ALIGNMENT_16K")
                }
            }
            return issues
        }

        private fun readRepeatedProtoStringField(bytes: ByteArray, targetField: Int): List<String> {
            val out = mutableListOf<String>()
            var pos = 0
            while (pos < bytes.size) {
                val (tag, nextPos) = readVarint(bytes, pos) ?: return out
                pos = nextPos
                val fieldNum = (tag ushr 3).toInt()
                val wireType = (tag and 0x7L).toInt()
                when (wireType) {
                    0 -> {
                        val (_, p) = readVarint(bytes, pos) ?: return out
                        pos = p
                    }
                    1 -> pos += 8
                    2 -> {
                        val (len, p) = readVarint(bytes, pos) ?: return out
                        val end = p + len.toInt()
                        if (end > bytes.size || len < 0) return out
                        if (fieldNum == targetField) {
                            out.add(String(bytes.copyOfRange(p, end), StandardCharsets.UTF_8))
                        }
                        pos = end
                    }
                    5 -> pos += 4
                    else -> return out
                }
            }
            return out
        }

        private fun readProtoVarintField(bytes: ByteArray, targetField: Int): Long? {
            var pos = 0
            while (pos < bytes.size) {
                val (tag, nextPos) = readVarint(bytes, pos) ?: return null
                pos = nextPos
                val fieldNum = (tag ushr 3).toInt()
                val wireType = (tag and 0x7L).toInt()
                when (wireType) {
                    0 -> {
                        val (v, p) = readVarint(bytes, pos) ?: return null
                        if (fieldNum == targetField) return v
                        pos = p
                    }
                    1 -> pos += 8
                    2 -> {
                        val (len, p) = readVarint(bytes, pos) ?: return null
                        val end = p + len.toInt()
                        if (end > bytes.size || len < 0) return null
                        pos = end
                    }
                    5 -> pos += 4
                    else -> return null
                }
            }
            return null
        }

        /**
         * Reads repeated `Targeted*Directory.path` (field 1 of field 1) from `native.pb` or `assets.pb`.
         */
        internal fun parseTargetedDirectoryPaths(bytes: ByteArray): Set<String> {
            val out = linkedSetOf<String>()
            var pos = 0
            while (pos < bytes.size) {
                val (tag, nextPos) = readVarint(bytes, pos) ?: return out
                pos = nextPos
                val fieldNum = (tag ushr 3).toInt()
                val wireType = (tag and 0x7L).toInt()
                when (wireType) {
                    0 -> {
                        val (_, p) = readVarint(bytes, pos) ?: return out
                        pos = p
                    }
                    1 -> pos += 8
                    2 -> {
                        val (len, p) = readVarint(bytes, pos) ?: return out
                        val end = p + len.toInt()
                        if (end > bytes.size || len < 0) return out
                        if (fieldNum == 1) {
                            val sub = bytes.copyOfRange(p, end)
                            val pathBytes = readProtoBytesField(sub, targetField = 1)
                            if (pathBytes != null) {
                                out.add(String(pathBytes, StandardCharsets.UTF_8))
                            }
                        }
                        pos = end
                    }
                    5 -> pos += 4
                    else -> return out
                }
            }
            return out
        }

        private fun readProtoBytesField(bytes: ByteArray, targetField: Int): ByteArray? {
            var pos = 0
            while (pos < bytes.size) {
                val (tag, nextPos) = readVarint(bytes, pos) ?: return null
                pos = nextPos
                val fieldNum = (tag ushr 3).toInt()
                val wireType = (tag and 0x7L).toInt()
                when (wireType) {
                    0 -> {
                        val (_, p) = readVarint(bytes, pos) ?: return null
                        pos = p
                    }
                    1 -> pos += 8
                    2 -> {
                        val (len, p) = readVarint(bytes, pos) ?: return null
                        val end = p + len.toInt()
                        if (end > bytes.size || len < 0) return null
                        if (fieldNum == targetField) {
                            return bytes.copyOfRange(p, end)
                        }
                        pos = end
                    }
                    5 -> pos += 4
                    else -> return null
                }
            }
            return null
        }

        private fun readVarint(bytes: ByteArray, start: Int): Pair<Long, Int>? {
            var result = 0L
            var shift = 0
            var pos = start
            while (pos < bytes.size && shift < 64) {
                val b = bytes[pos++].toInt() and 0xFF
                result = result or ((b and 0x7F).toLong() shl shift)
                if ((b and 0x80) == 0) return result to pos
                shift += 7
            }
            return null
        }
    }
}
