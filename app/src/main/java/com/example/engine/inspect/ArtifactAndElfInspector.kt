package com.example.engine.inspect

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream

enum class ArtifactKind { APK, AAB, UNKNOWN }

data class NativeLibAlignment(
    val path: String,
    val abi: String,
    val elfClass: String,
    val minPtLoadAlign: Long,
    val is16KbAligned: Boolean,
    val note: String
)

data class ArtifactInspectionReport(
    val fileName: String,
    val kind: ArtifactKind,
    val sizeBytes: Long,
    val entryCount: Int,
    val hasManifest: Boolean,
    val dexCount: Int,
    val hasResources: Boolean,
    val hasBundleConfig: Boolean,
    val hasV1Signature: Boolean,
    val featureModules: List<String>,
    val abis: List<String>,
    val nativeLibs: List<NativeLibAlignment>,
    val is16KbCompatible: Boolean?, // null = no native libs / not applicable
    val skippedSuspiciousEntries: Int,
    val summaryNote: String
)

/**
 * Inspects real binary APK and AAB archives using ZIP parsing and real ELF32/ELF64
 * PT_LOAD program-header alignment inspection for Android 16 KB page-size compatibility.
 * Does NOT fabricate APK Signature Scheme V2/V3/V4 cryptographic verification — marks
 * those explicitly as requiring apksigner / bundletool in CI or Android Studio.
 */
object ArtifactAndElfInspector {

    private const val PAGE_16KB = 16384L // 0x4000
    private const val MAX_ENTRIES = 5000
    private const val MAX_SO_BYTES = 24 * 1024 * 1024
    private const val MAX_TOTAL_BYTES = 128L * 1024L * 1024L

    fun inspectStream(fileName: String, input: InputStream, sizeBytes: Long = 0L): ArtifactInspectionReport {
        val lowerName = fileName.lowercase()
        var entryCount = 0
        var hasManifest = false
        var dexCount = 0
        var hasResources = false
        var hasBundleConfig = false
        var hasV1Signature = false
        var skipped = 0
        var totalRead = 0L
        val abis = mutableSetOf<String>()
        val featureModules = mutableSetOf<String>()
        val nativeLibs = mutableListOf<NativeLibAlignment>()

        ZipInputStream(input).use { zip ->
            var entry: ZipEntry? = zip.nextEntry
            while (entry != null && entryCount < MAX_ENTRIES && totalRead < MAX_TOTAL_BYTES) {
                if (!entry.isDirectory) {
                    val safe = sanitizeArchivePath(entry.name)
                    if (safe == null) {
                        skipped++
                    } else {
                        entryCount++
                        val lp = safe.lowercase()
                        when {
                            lp == "androidmanifest.xml" || lp == "base/manifest/androidmanifest.xml" -> hasManifest = true
                            lp == "bundleconfig.pb" -> hasBundleConfig = true
                            lp == "resources.arsc" || lp == "base/resources.pb" -> hasResources = true
                            lp.endsWith(".dex") -> dexCount++
                            lp.startsWith("meta-inf/") && (lp.endsWith(".rsa") || lp.endsWith(".dsa") || lp.endsWith(".ec")) -> hasV1Signature = true
                        }
                        if (lp.endsWith("/manifest/androidmanifest.xml") && !lp.startsWith("base/")) {
                            featureModules.add(safe.substringBefore('/'))
                        }
                        val abiMatch = Regex("""(?:^|/)lib/([^/]+)/[^/]+\.so$""", RegexOption.IGNORE_CASE).find(safe)
                        if (abiMatch != null) {
                            val abi = abiMatch.groupValues[1]
                            abis.add(abi)
                            val remaining = (MAX_TOTAL_BYTES - totalRead).coerceAtMost(MAX_SO_BYTES.toLong()).toInt()
                            val soBytes = readBytesLimited(zip, remaining)
                            totalRead += soBytes.size
                            nativeLibs.add(inspectElfAlignment(safe, abi, soBytes))
                        }
                    }
                }
                zip.closeEntry()
                entry = zip.nextEntry
            }
        }

        val kind = when {
            lowerName.endsWith(".aab") || hasBundleConfig -> ArtifactKind.AAB
            lowerName.endsWith(".apk") || (hasManifest && dexCount > 0) -> ArtifactKind.APK
            else -> ArtifactKind.UNKNOWN
        }

        val is16Kb = when {
            nativeLibs.isEmpty() -> null
            else -> nativeLibs.all { it.is16KbAligned }
        }

        val note = when (kind) {
            ArtifactKind.APK -> "Parsed $entryCount entries, $dexCount DEX file(s). V1 meta-inf sig=${if (hasV1Signature) "present" else "absent"}. V2/V3/V4 cryptographic verification requires apksigner."
            ArtifactKind.AAB -> "Parsed AAB ($entryCount entries, BundleConfig.pb=${if (hasBundleConfig) "present" else "missing"}, $dexCount DEX). Full validation requires official bundletool."
            ArtifactKind.UNKNOWN -> "Archive did not match a standard APK or AAB structure."
        }

        return ArtifactInspectionReport(
            fileName = fileName,
            kind = kind,
            sizeBytes = sizeBytes,
            entryCount = entryCount,
            hasManifest = hasManifest,
            dexCount = dexCount,
            hasResources = hasResources,
            hasBundleConfig = hasBundleConfig,
            hasV1Signature = hasV1Signature,
            featureModules = featureModules.sorted(),
            abis = abis.sorted(),
            nativeLibs = nativeLibs,
            is16KbCompatible = is16Kb,
            skippedSuspiciousEntries = skipped,
            summaryNote = note
        )
    }

    /**
     * Parses real ELF32/ELF64 headers and verifies every PT_LOAD segment p_align >= 16384 bytes.
     */
    fun inspectElfAlignment(path: String, abi: String, bytes: ByteArray): NativeLibAlignment {
        if (bytes.size < 52 ||
            bytes[0] != 0x7F.toByte() ||
            bytes[1] != 'E'.code.toByte() ||
            bytes[2] != 'L'.code.toByte() ||
            bytes[3] != 'F'.code.toByte()
        ) {
            return NativeLibAlignment(path, abi, "INVALID", 0L, false, "Not a valid ELF binary header.")
        }

        val eiClass = bytes[4].toInt() and 0xFF // 1 = ELF32, 2 = ELF64
        val eiData = bytes[5].toInt() and 0xFF  // 1 = LE, 2 = BE
        val order = if (eiData == 2) ByteOrder.BIG_ENDIAN else ByteOrder.LITTLE_ENDIAN
        val buf = ByteBuffer.wrap(bytes).order(order)

        return runCatching {
            val ptLoadAligns = mutableListOf<Long>()
            when (eiClass) {
                2 -> { // ELF64
                    if (bytes.size < 64) error("Truncated ELF64 header")
                    val phOff = buf.getLong(32)
                    val phEntSize = buf.getShort(54).toInt() and 0xFFFF
                    val phNum = buf.getShort(56).toInt() and 0xFFFF
                    for (i in 0 until phNum) {
                        val off = (phOff + i.toLong() * phEntSize).toInt()
                        if (off < 0 || off + 56 > bytes.size) break
                        val pType = buf.getInt(off)
                        if (pType == 1) { // PT_LOAD
                            ptLoadAligns.add(buf.getLong(off + 48))
                        }
                    }
                    val minAlign = ptLoadAligns.minOrNull() ?: 0L
                    val ok = ptLoadAligns.isNotEmpty() && minAlign >= PAGE_16KB
                    NativeLibAlignment(
                        path = path,
                        abi = abi,
                        elfClass = "ELF64",
                        minPtLoadAlign = minAlign,
                        is16KbAligned = ok,
                        note = if (ok) "All ${ptLoadAligns.size} PT_LOAD segment(s) aligned >= 16 KB ($minAlign B)."
                        else "PT_LOAD alignment $minAlign B < 16384 B (rebuild with NDK r28+ or -Wl,-z,max-page-size=16384)."
                    )
                }
                1 -> { // ELF32
                    val phOff = buf.getInt(28).toLong() and 0xFFFFFFFFL
                    val phEntSize = buf.getShort(42).toInt() and 0xFFFF
                    val phNum = buf.getShort(44).toInt() and 0xFFFF
                    for (i in 0 until phNum) {
                        val off = (phOff + i.toLong() * phEntSize).toInt()
                        if (off < 0 || off + 32 > bytes.size) break
                        val pType = buf.getInt(off)
                        if (pType == 1) { // PT_LOAD
                            ptLoadAligns.add(buf.getInt(off + 28).toLong() and 0xFFFFFFFFL)
                        }
                    }
                    val minAlign = ptLoadAligns.minOrNull() ?: 0L
                    val ok = ptLoadAligns.isNotEmpty() && minAlign >= PAGE_16KB
                    NativeLibAlignment(
                        path = path,
                        abi = abi,
                        elfClass = "ELF32",
                        minPtLoadAlign = minAlign,
                        is16KbAligned = ok,
                        note = if (ok) "All ${ptLoadAligns.size} PT_LOAD segment(s) aligned >= 16 KB."
                        else "32-bit ELF PT_LOAD alignment $minAlign B < 16384 B."
                    )
                }
                else -> NativeLibAlignment(path, abi, "UNKNOWN", 0L, false, "Unsupported ELF class byte: $eiClass")
            }
        }.getOrElse { ex ->
            NativeLibAlignment(path, abi, "ERROR", 0L, false, "ELF parse error: ${ex.message}")
        }
    }

    private fun readBytesLimited(input: InputStream, maxBytes: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val chunk = ByteArray(8192)
        var total = 0
        while (total < maxBytes) {
            val n = input.read(chunk, 0, minOf(chunk.size, maxBytes - total))
            if (n <= 0) break
            out.write(chunk, 0, n)
            total += n
        }
        return out.toByteArray()
    }

    private fun sanitizeArchivePath(raw: String): String? {
        if (raw.isBlank() || raw.contains('\u0000')) return null
        val normalized = raw.replace('\\', '/').trim()
        if (normalized.startsWith("/") || normalized.matches(Regex("""^[A-Za-z]:.*"""))) return null
        val parts = normalized.split('/').filter { it.isNotEmpty() && it != "." }
        if (parts.isEmpty() || parts.any { it == ".." }) return null
        return parts.joinToString("/")
    }
}
