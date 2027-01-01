package com.example

import com.example.engine.aab.ElfAlignmentChecker
import com.example.engine.gradle.ArtifactVerifier
import com.example.engine.gradle.OnlineMavenFetcher
import com.example.engine.inspect.BuildErrorClassifier
import com.example.engine.inspect.ErrorCategory
import com.example.engine.zip.SecureZipProcessor
import com.example.engine.zip.ZipSecurityException
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.FileOutputStream
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Phase22HardeningAndVerificationUnitTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `online maven fetcher resumes via HTTP Range 206 and verifies sha256`() {
        val fullPayload = "0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ".repeat(20)
            .toByteArray(Charsets.UTF_8)
        val expectedSha256 = sha256Hex(fullPayload)
        val seenRangeHeader = AtomicReference<String?>(null)

        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/repo/demo.jar") { exchange ->
            val range = exchange.requestHeaders.getFirst("Range")
            seenRangeHeader.set(range)
            if (range != null && range.startsWith("bytes=") && range.endsWith("-")) {
                val start = range.removePrefix("bytes=").removeSuffix("-").toInt()
                val slice = fullPayload.copyOfRange(start, fullPayload.size)
                exchange.responseHeaders.add("Content-Range", "bytes $start-${fullPayload.size - 1}/${fullPayload.size}")
                exchange.sendResponseHeaders(206, slice.size.toLong())
                exchange.responseBody.use { it.write(slice) }
            } else {
                exchange.sendResponseHeaders(200, fullPayload.size.toLong())
                exchange.responseBody.use { it.write(fullPayload) }
            }
        }
        server.createContext("/repo/demo.jar.sha256") { exchange ->
            val bytes = expectedSha256.toByteArray(Charsets.UTF_8)
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            val port = server.address.port
            val cacheDir = tempFolder.newFolder("m2_cache")
            val destFile = File(cacheDir, "demo.jar")
            val partFile = File(cacheDir, "demo.jar.part")
            val partialLen = 120
            partFile.writeBytes(fullPayload.copyOfRange(0, partialLen))

            val fetcher = OnlineMavenFetcher(
                repositories = listOf("http://127.0.0.1:$port/repo/"),
                maxRetries = 2,
                retryBackoffMs = 0L,
                verifyChecksums = true,
                minStorageMarginBytes = 0L
            )
            val written = fetcher.downloadToFile(
                urlString = "http://127.0.0.1:$port/repo/demo.jar",
                destFile = destFile,
                cacheCanonical = cacheDir.canonicalPath
            )

            assertEquals("bytes=$partialLen-", seenRangeHeader.get())
            assertEquals(fullPayload.size.toLong(), written)
            assertTrue(destFile.isFile)
            assertFalse(partFile.exists())
            assertEquals(expectedSha256, sha256Hex(destFile.readBytes()))
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `online maven fetcher rejects sha256 mismatch and leaves cache clean`() {
        val payload = "corrupted-artifact-bytes".toByteArray(Charsets.UTF_8)
        val wrongSha256 = "0".repeat(64)

        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/repo/bad.jar") { exchange ->
            exchange.sendResponseHeaders(200, payload.size.toLong())
            exchange.responseBody.use { it.write(payload) }
        }
        server.createContext("/repo/bad.jar.sha256") { exchange ->
            val bytes = wrongSha256.toByteArray(Charsets.UTF_8)
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            val port = server.address.port
            val cacheDir = tempFolder.newFolder("m2_bad")
            val destFile = File(cacheDir, "bad.jar")
            val fetcher = OnlineMavenFetcher(
                repositories = listOf("http://127.0.0.1:$port/repo/"),
                maxRetries = 1,
                retryBackoffMs = 0L,
                verifyChecksums = true,
                minStorageMarginBytes = 0L
            )
            val written = fetcher.downloadToFile(
                urlString = "http://127.0.0.1:$port/repo/bad.jar",
                destFile = destFile,
                cacheCanonical = cacheDir.canonicalPath
            )
            assertNull(written)
            assertFalse(destFile.exists())
            assertFalse(File(cacheDir, "bad.jar.part").exists())
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `online maven fetcher storage guard rejects excessive required bytes`() {
        val dir = tempFolder.newFolder("storage_check")
        val fetcher = OnlineMavenFetcher(minStorageMarginBytes = Long.MAX_VALUE / 4L)
        assertFalse(fetcher.hasEnoughStorage(dir, requiredBytes = Long.MAX_VALUE / 2L))
    }

    @Test
    fun `secure zip processor cleans stale workspaces and enforces storage and interruption`() {
        val jobsDir = tempFolder.newFolder("build_jobs")
        val staleDir = File(jobsDir, "stale_job").apply { mkdirs(); File(this, "a.txt").writeText("old") }
        val freshDir = File(jobsDir, "fresh_job").apply { mkdirs(); File(this, "b.txt").writeText("new") }
        val now = System.currentTimeMillis()
        staleDir.setLastModified(now - 48L * 60L * 60L * 1000L)
        freshDir.setLastModified(now - 60L * 1000L)

        val removed = SecureZipProcessor.cleanupStaleWorkspaces(jobsDir, nowMs = now)
        assertEquals(1, removed)
        assertFalse(staleDir.exists())
        assertTrue(freshDir.exists())

        val validZip = tempFolder.newFile("sample.zip")
        ZipOutputStream(FileOutputStream(validZip)).use { zos ->
            zos.putNextEntry(ZipEntry("hello.txt"))
            zos.write("hello".toByteArray(Charsets.UTF_8))
            zos.closeEntry()
        }

        // Low storage guard
        val lowStorageProcessor = SecureZipProcessor(minFreeStorageBytes = Long.MAX_VALUE / 2L)
        var storageError: String? = null
        try {
            lowStorageProcessor.extractSafely(validZip, File(jobsDir, "low_storage_out"))
        } catch (ex: ZipSecurityException.QuotaExceeded) {
            storageError = ex.message
        }
        assertNotNull(storageError)
        assertTrue(storageError!!.contains("Insufficient free storage"))

        // Zip Slip guard
        val slipZip = tempFolder.newFile("slip.zip")
        ZipOutputStream(FileOutputStream(slipZip)).use { zos ->
            zos.putNextEntry(ZipEntry("../../escape.txt"))
            zos.write("bad".toByteArray(Charsets.UTF_8))
            zos.closeEntry()
        }
        var slipCaught = false
        try {
            SecureZipProcessor(minFreeStorageBytes = 0L).extractSafely(slipZip, File(jobsDir, "slip_out"))
        } catch (_: ZipSecurityException.ZipSlipDetected) {
            slipCaught = true
        }
        assertTrue(slipCaught)

        // Thread interruption cancellation
        val cancelOut = File(jobsDir, "cancel_out")
        Thread.currentThread().interrupt()
        var cancelled = false
        try {
            SecureZipProcessor(minFreeStorageBytes = 0L).extractSafely(validZip, cancelOut)
        } catch (_: CancellationException) {
            cancelled = true
        } finally {
            Thread.interrupted() // clear interrupt flag
        }
        assertTrue(cancelled)
        assertFalse(cancelOut.exists())
    }

    @Test
    fun `artifact verifier validates apk sha256 dex magic abi pairing and 16kb elf alignment`() {
        val verifier = ArtifactVerifier()

        val validDex = "dex\n035\u0000".toByteArray(Charsets.US_ASCII) + ByteArray(64)

        // Valid APK with 16KB aligned arm64-v8a ELF64 library
        val goodApk = tempFolder.newFile("good.apk")
        writeSyntheticApk(
            file = goodApk,
            dexBytes = validDex,
            nativeLibs = mapOf("lib/arm64-v8a/libgood.so" to buildElf64WithLoadAlign(16384L))
        )
        val goodOutcome = verifier.verifyApk(goodApk)
        assertTrue(goodOutcome.isValid)
        assertEquals(1, goodOutcome.dexCount)
        assertEquals(sha256Hex(goodApk.readBytes()), goodOutcome.sha256)
        assertEquals(listOf("arm64-v8a"), goodOutcome.nativeAbis)
        assertTrue(goodOutcome.warnings.isEmpty())

        // Invalid DEX magic
        val badDexApk = tempFolder.newFile("bad_dex.apk")
        writeSyntheticApk(
            file = badDexApk,
            dexBytes = "not-a-dex-file".toByteArray(Charsets.UTF_8)
        )
        val badDexOutcome = verifier.verifyApk(badDexApk)
        assertFalse(badDexOutcome.isValid)
        assertTrue(badDexOutcome.reason.contains("DEX magic"))

        // Zip Slip entry in APK
        val slipApk = tempFolder.newFile("slip.apk")
        writeSyntheticApk(
            file = slipApk,
            dexBytes = validDex,
            extraEntries = mapOf("../evil.txt" to "oops".toByteArray(Charsets.UTF_8))
        )
        val slipOutcome = verifier.verifyApk(slipApk)
        assertFalse(slipOutcome.isValid)
        assertTrue(slipOutcome.reason.contains("unsafe entry"))

        // 32-bit armeabi-v7a without 64-bit arm64-v8a pairing warning
        val only32Apk = tempFolder.newFile("only32.apk")
        writeSyntheticApk(
            file = only32Apk,
            dexBytes = validDex,
            nativeLibs = mapOf("lib/armeabi-v7a/libold.so" to ByteArray(64))
        )
        val only32Outcome = verifier.verifyApk(only32Apk)
        assertTrue(only32Outcome.isValid)
        assertTrue(only32Outcome.warnings.any { it.contains("arm64-v8a") && it.contains("armeabi-v7a") })

        // x86 without x86_64 pairing + 4KB aligned arm64-v8a 16KB ELF64 warning
        val warnApk = tempFolder.newFile("warn.apk")
        writeSyntheticApk(
            file = warnApk,
            dexBytes = validDex,
            nativeLibs = mapOf(
                "lib/x86/liboldx86.so" to ByteArray(64),
                "lib/arm64-v8a/lib4k.so" to buildElf64WithLoadAlign(4096L)
            )
        )
        val warnOutcome = verifier.verifyApk(warnApk)
        assertTrue(warnOutcome.isValid)
        assertTrue(warnOutcome.warnings.any { it.contains("x86_64") && it.contains("x86") })
        assertTrue(warnOutcome.warnings.any { it.contains("16KB page-aligned") && it.contains("lib4k.so") })
        assertEquals(ElfAlignmentChecker.REQUIRED_PAGE_ALIGNMENT, 16384L)
    }

    @Test
    fun `build error classifier extracts task file line and reason for gradle kotlin java and aapt2`() {
        val ktLog = """
            > Task :app:compileDebugKotlin FAILED
            e: file:///src/main/java/com/example/MainActivity.kt:42:13 Unresolved reference: fooBar
        """.trimIndent()
        val ktErr = BuildErrorClassifier.classify(ktLog)
        assertEquals(ErrorCategory.KOTLIN_COMPILE, ktErr.category)
        assertEquals(":app:compileDebugKotlin", ktErr.failedTask)
        assertEquals("src/main/java/com/example/MainActivity.kt", ktErr.filePath)
        assertEquals(42, ktErr.lineNumber)
        assertTrue(ktErr.reason!!.contains("Unresolved reference: fooBar"))

        val javaLog = """
            > Task :app:compileDebugJavaWithJavac FAILED
            app/src/main/java/com/example/Helper.java:19: error: cannot find symbol
        """.trimIndent()
        val javaErr = BuildErrorClassifier.classify(javaLog)
        assertEquals(ErrorCategory.JAVA_COMPILE, javaErr.category)
        assertEquals(":app:compileDebugJavaWithJavac", javaErr.failedTask)
        assertEquals("app/src/main/java/com/example/Helper.java", javaErr.filePath)
        assertEquals(19, javaErr.lineNumber)
        assertTrue(javaErr.reason!!.contains("cannot find symbol"))

        val aaptLog = "app/src/main/res/layout/activity_main.xml:12: AAPT: error: resource string/missing not found."
        val aaptErr = BuildErrorClassifier.classify(aaptLog)
        assertEquals(ErrorCategory.RESOURCE_AAPT2, aaptErr.category)
        assertEquals("app/src/main/res/layout/activity_main.xml", aaptErr.filePath)
        assertEquals(12, aaptErr.lineNumber)
        assertTrue(aaptErr.reason!!.contains("resource string/missing not found"))
    }

    private fun writeSyntheticApk(
        file: File,
        dexBytes: ByteArray,
        nativeLibs: Map<String, ByteArray> = emptyMap(),
        extraEntries: Map<String, ByteArray> = emptyMap()
    ) {
        val axmlHeader = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN).apply {
            putShort(0x0003) // RES_XML_TYPE
            putShort(0x0008)
            putInt(16)
        }.array()
        ZipOutputStream(FileOutputStream(file)).use { zos ->
            zos.putNextEntry(ZipEntry("AndroidManifest.xml"))
            zos.write(axmlHeader)
            zos.closeEntry()

            zos.putNextEntry(ZipEntry("resources.arsc"))
            zos.write(ByteArray(128))
            zos.closeEntry()

            zos.putNextEntry(ZipEntry("classes.dex"))
            zos.write(dexBytes)
            zos.closeEntry()

            nativeLibs.forEach { (name, bytes) ->
                zos.putNextEntry(ZipEntry(name))
                zos.write(bytes)
                zos.closeEntry()
            }
            extraEntries.forEach { (name, bytes) ->
                zos.putNextEntry(ZipEntry(name))
                zos.write(bytes)
                zos.closeEntry()
            }
        }
    }

    private fun buildElf64WithLoadAlign(pAlign: Long): ByteArray {
        val bytes = ByteArray(128)
        bytes[0] = 0x7F
        bytes[1] = 'E'.code.toByte()
        bytes[2] = 'L'.code.toByte()
        bytes[3] = 'F'.code.toByte()
        bytes[4] = 2 // ELFCLASS64
        bytes[5] = 1 // ELFDATA2LSB
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        bb.putLong(32, 64L) // e_phoff
        bb.putShort(54, 56) // e_phentsize
        bb.putShort(56, 1)  // e_phnum
        bb.putInt(64, 1)    // p_type = PT_LOAD
        bb.putLong(64 + 48, pAlign)
        return bytes
    }

    private fun sha256Hex(data: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }
}
