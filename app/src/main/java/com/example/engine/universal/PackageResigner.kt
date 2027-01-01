package com.example.engine.universal

import com.example.engine.aab.LocalAabBuilder
import com.example.engine.compiler.InProcessAndroidCompiler
import com.example.engine.gradle.ArtifactVerifier
import com.example.engine.signing.LocalApkSigner
import com.example.engine.signing.LocalSigningKeyManager
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/**
 * Real on-device re-signing, 4B/16KB alignment, and verification engine for existing
 * `.apk`, `.aab`, and split APK bundles (`.apks` / `.xapk` / `.apkm`).
 */
class PackageResigner(
    private val apkSigner: LocalApkSigner = LocalApkSigner(),
    private val aabBuilder: LocalAabBuilder = LocalAabBuilder(),
    private val artifactVerifier: ArtifactVerifier = ArtifactVerifier(),
    private val compiler: InProcessAndroidCompiler = InProcessAndroidCompiler()
) {

    data class ResignOutcome(
        val success: Boolean,
        val primaryOutput: File? = null,
        val extraBundleZip: File? = null,
        val schemeSummary: String = "",
        val signerSha256: String? = null,
        val detailMessage: String = "",
        val splitCount: Int = 0,
        val playConsoleWarnings: List<String> = emptyList()
    )

    fun resignApk(
        inputApk: File,
        outputSignedApk: File,
        identity: LocalSigningKeyManager.LocalSigningIdentity,
        workDir: File,
        minSdkVersion: Int = 24,
        onLog: (String) -> Unit = {}
    ): ResignOutcome {
        val checkIn = artifactVerifier.verifyApk(inputApk)
        if (!checkIn.isValid) {
            return ResignOutcome(false, detailMessage = "Invalid input APK: ${checkIn.reason}")
        }
        workDir.mkdirs()
        val strippedApk = File(workDir, "stripped_${System.nanoTime()}.apk")
        val alignedApk = File(workDir, "aligned_${System.nanoTime()}.apk")
        return try {
            val strippedCount = stripOldSignatures(inputApk, strippedApk)
            onLog("Stripped $strippedCount old signature entry(ies) from APK.")
            compiler.alignApkPureJvm(strippedApk, alignedApk)
            onLog("Aligned APK entries (4B data / 16KB .so page alignment).")
            val signResult = apkSigner.signAndVerifyApk(
                inputApk = alignedApk,
                outputSignedApk = outputSignedApk,
                identity = identity,
                minSdkVersion = minSdkVersion.coerceAtLeast(21)
            )
            if (!signResult.verified) {
                return ResignOutcome(
                    false,
                    detailMessage = signResult.errors.joinToString("; ").ifBlank { "APK signature verification failed." }
                )
            }
            val checkOut = artifactVerifier.verifyApk(outputSignedApk)
            if (!checkOut.isValid) {
                return ResignOutcome(false, detailMessage = "Re-signed APK failed verification: ${checkOut.reason}")
            }
            ResignOutcome(
                success = true,
                primaryOutput = outputSignedApk,
                schemeSummary = signResult.schemeSummary,
                signerSha256 = signResult.signerSha256,
                detailMessage = "Re-signed & verified (${checkOut.dexCount} DEX file(s))"
            )
        } finally {
            strippedApk.delete()
            alignedApk.delete()
        }
    }

    fun resignAab(
        inputAab: File,
        outputSignedAab: File,
        identity: LocalSigningKeyManager.LocalSigningIdentity,
        workDir: File,
        onLog: (String) -> Unit = {}
    ): ResignOutcome {
        workDir.mkdirs()
        val repairedAab = File(workDir, "repaired_${System.nanoTime()}.aab")
        return try {
            val repair = aabBuilder.repairAabForPlayStore(inputAab, repairedAab)
            onLog("Stripped ${repair.strippedSignatureCount} old signature entry(ies) from AAB.")
            repair.fixesApplied.forEach { fix ->
                onLog("[aab-repair] $fix")
            }
            val signResult = aabBuilder.signAab(
                unsignedAab = repairedAab,
                outputSignedAab = outputSignedAab,
                identity = identity
            )
            val checkOut = artifactVerifier.verifyAab(outputSignedAab)
            if (!checkOut.isValid) {
                outputSignedAab.delete()
                return ResignOutcome(false, detailMessage = "Re-signed AAB failed verification: ${checkOut.reason}")
            }
            checkOut.warnings.forEach { warn ->
                onLog("[play-console-WARN] $warn")
            }
            val summaryNote = if (repair.fixesApplied.isNotEmpty()) {
                "${checkOut.reason} (${repair.fixesApplied.size} Play Store fix(es) applied)"
            } else {
                checkOut.reason
            }
            ResignOutcome(
                success = true,
                primaryOutput = outputSignedAab,
                schemeSummary = signResult.signatureScheme,
                signerSha256 = signResult.signerSha256,
                detailMessage = summaryNote,
                playConsoleWarnings = checkOut.warnings
            )
        } finally {
            repairedAab.delete()
        }
    }

    fun resignSplitBundle(
        inputBundle: File,
        outputBaseApkDir: File,
        outputBundleZip: File,
        identity: LocalSigningKeyManager.LocalSigningIdentity,
        workDir: File,
        minSdkVersion: Int = 24,
        onLog: (String) -> Unit = {}
    ): ResignOutcome {
        val stageDir = File(workDir, "split_stage_${System.nanoTime()}").apply { mkdirs() }
        val signedDir = File(workDir, "split_signed_${System.nanoTime()}").apply { mkdirs() }
        outputBaseApkDir.mkdirs()
        return try {
            var baseSignedApk: File? = null
            var signedCount = 0
            val extraFiles = mutableListOf<Pair<String, File>>()
            var lastScheme = ""
            var lastSha: String? = null

            ZipFile(inputBundle).use { zf ->
                val entries = zf.entries().asSequence().filterNot { it.isDirectory }.toList()
                for (entry in entries) {
                    val safeRel = entry.name.replace('\\', '/')
                    if (safeRel.startsWith("/") || safeRel.contains("..")) continue
                    val outRaw = File(stageDir, safeRel)
                    outRaw.parentFile?.mkdirs()
                    zf.getInputStream(entry).use { inp ->
                        outRaw.outputStream().use { out -> inp.copyTo(out) }
                    }
                    if (safeRel.endsWith(".apk", ignoreCase = true)) {
                        val signedOut = File(signedDir, safeRel)
                        signedOut.parentFile?.mkdirs()
                        val res = resignApk(
                            inputApk = outRaw,
                            outputSignedApk = signedOut,
                            identity = identity,
                            workDir = File(workDir, "sub_${signedCount}"),
                            minSdkVersion = minSdkVersion,
                            onLog = {}
                        )
                        if (!res.success) {
                            return ResignOutcome(
                                false,
                                detailMessage = "Failed re-signing split '$safeRel': ${res.detailMessage}"
                            )
                        }
                        signedCount++
                        lastScheme = res.schemeSummary
                        lastSha = res.signerSha256
                        extraFiles.add(safeRel to signedOut)
                        val lowerName = signedOut.name.lowercase(Locale.US)
                        if (baseSignedApk == null && (lowerName == "base.apk" || lowerName == "base-master.apk")) {
                            baseSignedApk = signedOut
                        }
                        onLog("Re-signed split APK: $safeRel")
                    } else {
                        extraFiles.add(safeRel to outRaw)
                    }
                }
            }

            if (signedCount == 0) {
                return ResignOutcome(false, detailMessage = "Split bundle contains no .apk entries.")
            }

            outputBundleZip.parentFile?.mkdirs()
            ZipOutputStream(BufferedOutputStream(FileOutputStream(outputBundleZip))).use { zos ->
                for ((rel, file) in extraFiles) {
                    val entry = ZipEntry(rel).apply { time = 0L }
                    zos.putNextEntry(entry)
                    file.inputStream().use { it.copyTo(zos) }
                    zos.closeEntry()
                }
            }

            val exportedBase = (baseSignedApk ?: extraFiles.first { it.first.endsWith(".apk", true) }.second)
                .let { src ->
                    val dst = File(outputBaseApkDir, src.name)
                    src.copyTo(dst, overwrite = true)
                    dst
                }

            ResignOutcome(
                success = true,
                primaryOutput = exportedBase,
                extraBundleZip = outputBundleZip,
                schemeSummary = lastScheme,
                signerSha256 = lastSha,
                detailMessage = "Re-signed $signedCount split APK(s) with one matching key.",
                splitCount = signedCount
            )
        } finally {
            stageDir.deleteRecursively()
            signedDir.deleteRecursively()
        }
    }

    internal fun stripOldSignatures(sourceZip: File, destZip: File): Int {
        var stripped = 0
        destZip.parentFile?.mkdirs()
        ZipFile(sourceZip).use { zf ->
            ZipOutputStream(BufferedOutputStream(FileOutputStream(destZip))).use { zos ->
                val seen = HashSet<String>()
                val entries = zf.entries()
                while (entries.hasMoreElements()) {
                    val entry = entries.nextElement()
                    val name = entry.name
                    if (isSignatureEntry(name)) {
                        stripped++
                        continue
                    }
                    if (!seen.add(name)) continue
                    val outEntry = ZipEntry(name).apply {
                        time = 0L
                        if (entry.method == ZipEntry.STORED && !entry.isDirectory) {
                            val bytes = zf.getInputStream(entry).use { it.readBytes() }
                            method = ZipEntry.STORED
                            size = bytes.size.toLong()
                            compressedSize = bytes.size.toLong()
                            crc = CRC32().apply { update(bytes) }.value
                            zos.putNextEntry(this)
                            zos.write(bytes)
                            zos.closeEntry()
                            continue
                        }
                    }
                    zos.putNextEntry(outEntry)
                    if (!entry.isDirectory) {
                        zf.getInputStream(entry).use { it.copyTo(zos) }
                    }
                    zos.closeEntry()
                }
            }
        }
        return stripped
    }

    internal fun isSignatureEntry(entryName: String): Boolean {
        val upper = entryName.replace('\\', '/').uppercase(Locale.US)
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
}
