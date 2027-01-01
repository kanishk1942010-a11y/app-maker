package com.example.engine.build

import android.content.Context
import android.content.pm.ApplicationInfo
import android.os.Build
import android.os.StatFs
import com.android.tools.r8.D8
import com.android.tools.r8.D8Command
import com.android.tools.r8.OutputMode
import com.example.engine.compiler.InProcessAndroidCompiler
import com.example.engine.signing.LocalApkSigner
import com.example.engine.signing.LocalSigningKeyManager
import org.eclipse.jdt.internal.compiler.batch.Main as EcjMain
import org.jetbrains.kotlin.cli.jvm.K2JVMCompiler
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.PrintStream
import java.io.PrintWriter
import java.io.StringWriter
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * On-device toolchain smoke test runner. Creates tiny temporary Java & Kotlin sources and runs:
 *  1) Eclipse ECJ (with -proc:none and LambdaMetafactory stub)
 *  2) Kotlin K2JVMCompiler
 *  3) D8 dexing (minSdk 26)
 *  4) Dummy APK signing & verification via LocalApkSigner (apksig v1/v2/v3)
 *
 * Saves a shareable plain-text diagnostic report including device API, ABI, maxMemory,
 * largeHeap flag verification, and free storage.
 */
object ToolchainSmokeTestRunner {

    data class SmokeDeviceInfo(
        val androidApi: Int,
        val androidRelease: String,
        val supportedAbis: List<String>,
        val maxHeapMb: Long,
        val freeStorageMb: Long,
        val largeHeapEnabled: Boolean
    )

    data class SmokeStepResult(
        val name: String,
        val passed: Boolean,
        val elapsedMs: Long,
        val detail: String,
        val firstError: String? = null
    )

    data class SmokeTestReport(
        val timestampIso: String,
        val deviceInfo: SmokeDeviceInfo,
        val steps: List<SmokeStepResult>,
        val reportFile: File? = null
    ) {
        val allPassed: Boolean get() = steps.isNotEmpty() && steps.all { it.passed }
        val totalElapsedMs: Long get() = steps.sumOf { it.elapsedMs }

        fun formatTextReport(): String = buildString {
            appendLine("ZIP2APK Builder — Toolchain Smoke Test Report")
            appendLine("Timestamp: $timestampIso")
            appendLine("Overall: ${if (allPassed) "PASS" else "FAIL"} (${totalElapsedMs} ms)")
            appendLine()
            appendLine("Device Info:")
            appendLine("  Android API: ${deviceInfo.androidApi} (Release ${deviceInfo.androidRelease})")
            appendLine("  ABIs: ${deviceInfo.supportedAbis.joinToString(", ").ifEmpty { "unknown" }}")
            appendLine("  Runtime.maxMemory(): ${deviceInfo.maxHeapMb} MB")
            appendLine("  Manifest largeHeap=true: ${if (deviceInfo.largeHeapEnabled) "YES" else "NO"}")
            appendLine("  Free Storage: ${deviceInfo.freeStorageMb} MB")
            appendLine()
            appendLine("Steps:")
            for (step in steps) {
                val badge = if (step.passed) "PASS" else "FAIL"
                appendLine("  [$badge] ${step.name} (${step.elapsedMs} ms) — ${step.detail}")
                if (!step.firstError.isNullOrBlank()) {
                    appendLine("         First error: ${step.firstError.lineSequence().firstOrNull()?.take(300)}")
                }
            }
        }
    }

    fun collectDeviceInfo(context: Context): SmokeDeviceInfo {
        val maxHeapMb = Runtime.getRuntime().maxMemory() / (1024L * 1024L)
        val freeStorageMb = runCatching {
            val stat = StatFs(context.filesDir.absolutePath)
            (stat.availableBlocksLong * stat.blockSizeLong) / (1024L * 1024L)
        }.getOrElse {
            context.filesDir.usableSpace / (1024L * 1024L)
        }
        val largeHeap = (context.applicationInfo.flags and ApplicationInfo.FLAG_LARGE_HEAP) != 0
        return SmokeDeviceInfo(
            androidApi = Build.VERSION.SDK_INT,
            androidRelease = Build.VERSION.RELEASE ?: "unknown",
            supportedAbis = Build.SUPPORTED_ABIS?.toList().orEmpty(),
            maxHeapMb = maxHeapMb,
            freeStorageMb = freeStorageMb,
            largeHeapEnabled = largeHeap
        )
    }

    fun run(
        workRoot: File,
        androidJar: File?,
        extraKotlinClasspath: List<File> = emptyList(),
        deviceInfo: SmokeDeviceInfo,
        reportOutputFile: File? = null
    ): SmokeTestReport {
        val tempDir = File(workRoot, "smoke_test_${System.currentTimeMillis()}").apply { mkdirs() }
        val steps = mutableListOf<SmokeStepResult>()
        val ts = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }.format(Date())

        try {
            if (androidJar == null || !androidJar.isFile) {
                steps.add(
                    SmokeStepResult(
                        name = "Toolchain Prep",
                        passed = false,
                        elapsedMs = 0L,
                        detail = "android.jar missing",
                        firstError = "android.jar not found at ${androidJar?.absolutePath ?: "null"}"
                    )
                )
                return finalizeReport(ts, deviceInfo, steps, reportOutputFile)
            }

            val compiler = InProcessAndroidCompiler()
            val javaSrcDir = File(tempDir, "java_src").apply { mkdirs() }
            val ktSrcDir = File(tempDir, "kt_src").apply { mkdirs() }
            val classesDir = File(tempDir, "classes").apply { mkdirs() }
            val dexDir = File(tempDir, "dex").apply { mkdirs() }

            val rJava = File(javaSrcDir, "R.java").apply {
                writeText("public final class R { public static final class id { public static final int ok = 0x7f010001; } }\n")
            }
            val smokeJava = File(javaSrcDir, "SmokeJava.java").apply {
                writeText(
                    """
                    public class SmokeJava {
                        public int id() { return R.id.ok; }
                        public Runnable ping() { return () -> {}; }
                    }
                    """.trimIndent() + "\n"
                )
            }
            val smokeKt = File(ktSrcDir, "SmokeKotlin.kt").apply {
                writeText(
                    """
                    package smoke
                    fun greet(who: String): String = "ok-" + who
                    """.trimIndent() + "\n"
                )
            }

            // 1. ECJ
            val ecjStart = System.currentTimeMillis()
            val ecjStep = runCatching {
                val lambdaStubs = compiler.ensureLambdaStubsDir(tempDir, androidJar) {}
                val ecjArgs = compiler.buildEcjArgs(
                    bootclasspathEntries = listOfNotNull(androidJar, lambdaStubs),
                    classpathEntries = emptyList(),
                    outputDir = classesDir,
                    sourceFiles = listOf(rJava, smokeJava),
                    requestedJvmTarget = "1.8",
                    forceAndroidBootclasspath = true
                )
                val outW = StringWriter()
                val errW = StringWriter()
                val ok = EcjMain.compile(ecjArgs.toTypedArray(), PrintWriter(outW), PrintWriter(errW), null)
                val elapsed = System.currentTimeMillis() - ecjStart
                if (ok && File(classesDir, "SmokeJava.class").isFile) {
                    SmokeStepResult("ECJ (Java)", true, elapsed, "Compiled R.java + SmokeJava.java (with lambda)")
                } else {
                    val err = (errW.toString().ifBlank { outW.toString() }).trim().ifBlank { "ECJ returned false" }
                    SmokeStepResult("ECJ (Java)", false, elapsed, "Compilation failed", firstError = err)
                }
            }.getOrElse { t ->
                SmokeStepResult(
                    name = "ECJ (Java)",
                    passed = false,
                    elapsedMs = System.currentTimeMillis() - ecjStart,
                    detail = "Crashed: ${t.javaClass.simpleName}",
                    firstError = rootErrorSummary(t)
                )
            }
            steps.add(ecjStep)

            // 2. K2JVMCompiler
            val ktStart = System.currentTimeMillis()
            val ktStep = runCatching {
                val baos = ByteArrayOutputStream()
                val cpEntries = (listOf(androidJar) + extraKotlinClasspath.filter { it.exists() })
                val ktArgs = mutableListOf(
                    "-no-stdlib",
                    "-no-reflect",
                    "-jvm-target", "1.8",
                    "-cp", cpEntries.joinToString(File.pathSeparator) { it.absolutePath },
                    "-d", classesDir.absolutePath,
                    smokeKt.absolutePath
                )
                val exit = PrintStream(baos, true, StandardCharsets.UTF_8.name()).use { ps ->
                    K2JVMCompiler().exec(ps, *ktArgs.toTypedArray())
                }
                val log = baos.toString(StandardCharsets.UTF_8.name()).trim()
                val elapsed = System.currentTimeMillis() - ktStart
                if (exit.code == 0 && File(classesDir, "smoke/SmokeKotlinKt.class").isFile) {
                    SmokeStepResult("K2JVMCompiler (Kotlin)", true, elapsed, "Compiled SmokeKotlin.kt")
                } else {
                    SmokeStepResult(
                        "K2JVMCompiler (Kotlin)",
                        false,
                        elapsed,
                        "Exit code ${exit.name}",
                        firstError = log.ifBlank { "Exit code ${exit.name}" }
                    )
                }
            }.getOrElse { t ->
                SmokeStepResult(
                    name = "K2JVMCompiler (Kotlin)",
                    passed = false,
                    elapsedMs = System.currentTimeMillis() - ktStart,
                    detail = "Crashed: ${t.javaClass.simpleName}",
                    firstError = rootErrorSummary(t)
                )
            }
            steps.add(ktStep)

            // 3. D8
            val d8Start = System.currentTimeMillis()
            val dexFile = File(dexDir, "classes.dex")
            val d8Step = runCatching {
                val classFiles = classesDir.walkTopDown().filter { it.isFile && it.extension == "class" }.toList()
                if (classFiles.isEmpty()) {
                    SmokeStepResult(
                        "D8 (DEX)",
                        false,
                        System.currentTimeMillis() - d8Start,
                        "No .class inputs produced",
                        firstError = "Previous compiler steps produced 0 .class files"
                    )
                } else {
                    val cmd = D8Command.builder()
                        .setMinApiLevel(26)
                        .addLibraryFiles(androidJar.toPath())
                        .addProgramFiles(classFiles.map { it.toPath() })
                        .setOutput(dexDir.toPath(), OutputMode.DexIndexed)
                        .build()
                    D8.run(cmd)
                    val elapsed = System.currentTimeMillis() - d8Start
                    if (dexFile.isFile && dexFile.length() > 0L) {
                        SmokeStepResult("D8 (DEX)", true, elapsed, "Generated classes.dex (${dexFile.length()} bytes)")
                    } else {
                        SmokeStepResult("D8 (DEX)", false, elapsed, "classes.dex missing", firstError = "D8 produced no classes.dex")
                    }
                }
            }.getOrElse { t ->
                SmokeStepResult(
                    name = "D8 (DEX)",
                    passed = false,
                    elapsedMs = System.currentTimeMillis() - d8Start,
                    detail = "Crashed: ${t.javaClass.simpleName}",
                    firstError = rootErrorSummary(t)
                )
            }
            steps.add(d8Step)

            // 4. Dummy APK Sign + Verify (apksig)
            val signStart = System.currentTimeMillis()
            val signStep = runCatching {
                val unsignedApk = File(tempDir, "smoke_unsigned.apk")
                val signedApk = File(tempDir, "smoke_signed.apk")
                ZipOutputStream(FileOutputStream(unsignedApk)).use { zos ->
                    zos.putNextEntry(ZipEntry("AndroidManifest.xml"))
                    zos.write(byteArrayOf(3, 0, 8, 0, 8, 0, 0, 0))
                    zos.closeEntry()
                    zos.putNextEntry(ZipEntry("classes.dex"))
                    if (dexFile.isFile && dexFile.length() > 0L) {
                        dexFile.inputStream().use { it.copyTo(zos) }
                    } else {
                        zos.write("dex\n035\u0000".toByteArray(Charsets.ISO_8859_1))
                    }
                    zos.closeEntry()
                }
                val identity = LocalSigningKeyManager().ensureLocalUploadJks(
                    keystoreFile = File(tempDir, "smoke_test.jks"),
                    alias = "smoke"
                )
                val signRes = LocalApkSigner().signAndVerifyApk(
                    inputApk = unsignedApk,
                    outputSignedApk = signedApk,
                    identity = identity,
                    minSdkVersion = 26
                )
                val vResult = com.android.apksig.ApkVerifier.Builder(signedApk)
                    .setMinCheckedPlatformVersion(26)
                    .build()
                    .verify()
                val elapsed = System.currentTimeMillis() - signStart
                if (signRes.verified || (vResult.isVerified && vResult.errors.isEmpty() && vResult.isVerifiedUsingV2Scheme && vResult.isVerifiedUsingV3Scheme)) {
                    val schemes = buildList {
                        if (vResult.isVerifiedUsingV1Scheme) add("v1")
                        if (vResult.isVerifiedUsingV2Scheme) add("v2")
                        if (vResult.isVerifiedUsingV3Scheme) add("v3")
                    }.joinToString("+")
                    SmokeStepResult("apksig (Sign + Verify)", true, elapsed, "Verified APK Signature Scheme ($schemes)")
                } else {
                    SmokeStepResult(
                        "apksig (Sign + Verify)",
                        false,
                        elapsed,
                        "Verification failed",
                        firstError = vResult.errors.firstOrNull()?.toString() ?: signRes.errors.firstOrNull() ?: signRes.schemeSummary
                    )
                }
            }.getOrElse { t ->
                SmokeStepResult(
                    name = "apksig (Sign + Verify)",
                    passed = false,
                    elapsedMs = System.currentTimeMillis() - signStart,
                    detail = "Crashed: ${t.javaClass.simpleName}",
                    firstError = rootErrorSummary(t)
                )
            }
            steps.add(signStep)

            return finalizeReport(ts, deviceInfo, steps, reportOutputFile)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    private fun finalizeReport(
        timestampIso: String,
        deviceInfo: SmokeDeviceInfo,
        steps: List<SmokeStepResult>,
        reportOutputFile: File?
    ): SmokeTestReport {
        val report = SmokeTestReport(
            timestampIso = timestampIso,
            deviceInfo = deviceInfo,
            steps = steps,
            reportFile = reportOutputFile
        )
        if (reportOutputFile != null) {
            runCatching {
                reportOutputFile.parentFile?.mkdirs()
                reportOutputFile.writeText(report.formatTextReport(), StandardCharsets.UTF_8)
            }
        }
        return report
    }

    private fun rootErrorSummary(t: Throwable): String {
        var root: Throwable = t
        var depth = 0
        while (root.cause != null && root.cause !== root && depth < 6) {
            root = root.cause!!
            depth++
        }
        return if (root === t) {
            "${t.javaClass.name}: ${t.message ?: ""}".trim()
        } else {
            "${t.javaClass.simpleName}: ${t.message ?: ""} | Root: ${root.javaClass.name}: ${root.message ?: ""}".trim()
        }
    }
}
