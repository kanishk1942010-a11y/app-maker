package com.example.engine.aab

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipFile

/**
 * Pure-Kotlin ELF64 `PT_LOAD` page-alignment checker for Android 15+ / Google Play 16KB page size
 * compliance (`arm64-v8a` and `x86_64` `.so` binaries must have `p_align >= 16384`).
 */
object ElfAlignmentChecker {

    const val REQUIRED_PAGE_ALIGNMENT = 16384L // 16 KB (0x4000)
    private const val EI_CLASS_64 = 2
    private const val EI_DATA_LSB = 1
    private const val EI_DATA_MSB = 2
    private const val PT_LOAD = 1
    private val ALIGNMENT_REQUIRED_ABIS = setOf("arm64-v8a", "x86_64")

    data class SoAlignmentIssue(
        val entryPath: String,
        val abi: String,
        val minLoadAlignBytes: Long
    )

    /**
     * Checks a single `.so` byte array. Returns the minimum `PT_LOAD` `p_align` value if the file
     * is a valid 64-bit ELF with at least one `PT_LOAD` segment, or `null` if not ELF64.
     */
    fun inspectMinLoadAlignment(soBytes: ByteArray): Long? {
        if (soBytes.size < 64) return null
        // ELF magic: 0x7F 'E' 'L' 'F'
        if (soBytes[0] != 0x7F.toByte() ||
            soBytes[1] != 'E'.code.toByte() ||
            soBytes[2] != 'L'.code.toByte() ||
            soBytes[3] != 'F'.code.toByte()
        ) {
            return null
        }
        val eiClass = soBytes[4].toInt() and 0xFF
        if (eiClass != EI_CLASS_64) return null
        val order = when (soBytes[5].toInt() and 0xFF) {
            EI_DATA_LSB -> ByteOrder.LITTLE_ENDIAN
            EI_DATA_MSB -> ByteOrder.BIG_ENDIAN
            else -> return null
        }
        val bb = ByteBuffer.wrap(soBytes).order(order)
        val ePhOff = bb.getLong(32)
        val ePhEntSize = bb.getShort(54).toInt() and 0xFFFF
        val ePhNum = bb.getShort(56).toInt() and 0xFFFF
        if (ePhOff < 0L || ePhEntSize < 56 || ePhNum <= 0) return null

        var minAlign: Long? = null
        for (i in 0 until ePhNum) {
            val phPosLong = ePhOff + i.toLong() * ePhEntSize.toLong()
            if (phPosLong < 0L || phPosLong + 56L > soBytes.size.toLong()) break
            val phPos = phPosLong.toInt()
            val pType = bb.getInt(phPos)
            if (pType == PT_LOAD) {
                val pAlign = bb.getLong(phPos + 48)
                if (minAlign == null || pAlign < minAlign) {
                    minAlign = pAlign
                }
            }
        }
        return minAlign
    }

    /**
     * Scans all `arm64-v8a` and `x86_64` `.so` entries inside an `.aab` ZIP and reports any
     * library whose `PT_LOAD` segment alignment is below 16KB (`16384` bytes).
     */
    fun scanAab(zf: ZipFile): List<SoAlignmentIssue> {
        val issues = mutableListOf<SoAlignmentIssue>()
        val entries = zf.entries()
        while (entries.hasMoreElements()) {
            val entry = entries.nextElement()
            if (entry.isDirectory || !entry.name.endsWith(".so")) continue
            val parts = entry.name.split('/')
            // Expected layout: <module>/lib/<abi>/libfoo.so
            if (parts.size < 4 || parts[1] != "lib") continue
            val abi = parts[2]
            if (abi !in ALIGNMENT_REQUIRED_ABIS) continue
            // Skip huge binaries (> 128 MB) to stay OOM-safe on low-RAM devices.
            if (entry.size > 128L * 1024L * 1024L) continue
            val minAlign = runCatching {
                zf.getInputStream(entry).use { ins ->
                    inspectMinLoadAlignment(ins.readBytes())
                }
            }.getOrNull() ?: continue
            if (minAlign in 0L until REQUIRED_PAGE_ALIGNMENT) {
                issues.add(SoAlignmentIssue(entry.name, abi, minAlign))
            }
        }
        return issues
    }

    /**
     * Scans all `arm64-v8a` and `x86_64` `.so` entries inside an `.apk` ZIP (`lib/<abi>/libfoo.so`)
     * and reports any library whose `PT_LOAD` segment alignment is below 16KB (`16384` bytes).
     */
    fun scanApk(zf: ZipFile): List<SoAlignmentIssue> {
        val issues = mutableListOf<SoAlignmentIssue>()
        val entries = zf.entries()
        while (entries.hasMoreElements()) {
            val entry = entries.nextElement()
            if (entry.isDirectory || !entry.name.endsWith(".so")) continue
            val parts = entry.name.split('/')
            // Expected layout: lib/<abi>/libfoo.so
            if (parts.size < 3 || parts[0] != "lib") continue
            val abi = parts[1]
            if (abi !in ALIGNMENT_REQUIRED_ABIS) continue
            if (entry.size > 128L * 1024L * 1024L) continue
            val minAlign = runCatching {
                zf.getInputStream(entry).use { ins ->
                    inspectMinLoadAlignment(ins.readBytes())
                }
            }.getOrNull() ?: continue
            if (minAlign in 0L until REQUIRED_PAGE_ALIGNMENT) {
                issues.add(SoAlignmentIssue(entry.name, abi, minAlign))
            }
        }
        return issues
    }
}
