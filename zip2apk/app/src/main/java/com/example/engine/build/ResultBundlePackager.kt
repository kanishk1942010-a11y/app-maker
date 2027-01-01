package com.example.engine.build

import com.example.model.BuildArtifact
import com.example.model.BuildResult
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Packages signed APK/AAB outputs and a detailed `BUILD_INFO.txt` summary into a clean,
 * shareable `<AppName>_APK_Outputs/` folder ZIP archive.
 */
class ResultBundlePackager {

    companion object {
        private val UNSAFE_NAME_CHARS = Regex("""[^A-Za-z0-9._-]""")

        fun buildOutputsFolderName(result: BuildResult): String {
            val idCandidate = result.projectInfo.applicationId?.takeIf { it.isNotBlank() }
                ?: result.projectInfo.namespace?.takeIf { it.isNotBlank() }
            val rawName = if (idCandidate != null) {
                idCandidate.substringAfterLast('.')
            } else {
                result.sourceZipName.removeSuffix(".zip").removeSuffix(".ZIP")
            }
            val clean = rawName
                .replace(UNSAFE_NAME_CHARS, "_")
                .trim('_')
                .ifBlank { "App" }
            return "${clean}_APK_Outputs"
        }

        fun buildBuildInfoText(result: BuildResult): String {
            val info = result.projectInfo
            val timestamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss z", Locale.US).format(Date())
            return buildString {
                appendLine("=== ZIP2APK Build Report ===")
                appendLine("Generated: $timestamp")
                appendLine("Build Mode: ${result.buildMode.label}")
                appendLine("Job ID: ${result.jobId}")
                if (!result.sessionId.isNullOrBlank()) {
                    appendLine("Session ID: ${result.sessionId}")
                }
                if (!result.parentSessionId.isNullOrBlank()) {
                    appendLine("Parent Session ID: ${result.parentSessionId}")
                }
                appendLine("Build Depth: ${result.buildDepth}")
                if (result.cloudRunId != null) {
                    appendLine("Cloud Workflow Run ID: ${result.cloudRunId}")
                }
                if (!result.cloudRunUrl.isNullOrBlank()) {
                    appendLine("Cloud Workflow URL: ${result.cloudRunUrl}")
                }
                if (!result.cloudArtifactName.isNullOrBlank()) {
                    appendLine("Cloud Artifact: ${result.cloudArtifactName}")
                }
                if (result.isRecoveryFallbackApk) {
                    appendLine("WARNING: Diagnostic & Source Recovery APK — NOT the actual application APK.")
                }
                appendLine("Source ZIP: ${result.sourceZipName}")
                appendLine("Build Duration: ${result.buildDurationMs} ms")
                appendLine()
                appendLine("--- Project Info ---")
                appendLine("Type: ${info.projectType.title}")
                appendLine("App Module: ${info.appModuleName ?: "unknown"}")
                appendLine("Application ID: ${info.applicationId ?: "unknown"}")
                appendLine("Namespace: ${info.namespace ?: "unknown"}")
                if (!result.verifiedPackageName.isNullOrBlank()) {
                    appendLine("Verified APK Package: ${result.verifiedPackageName}")
                    appendLine("Verified APK Version: ${result.verifiedVersionName ?: "-"} (${result.verifiedVersionCode ?: 0})")
                }
                appendLine("minSdk / targetSdk / compileSdk: ${info.minSdk ?: "-"} / ${info.targetSdk ?: "-"} / ${info.compileSdk ?: "-"}")
                appendLine("versionName / versionCode: ${info.versionName ?: "-"} / ${info.versionCode ?: "-"}")
                appendLine("Kotlin Plugin: ${info.kotlinPluginVersion ?: "none"} | Compose: ${info.usesCompose} | ViewBinding: ${info.usesViewBinding}")
                appendLine("Source files: ${info.kotlinFileCount} Kotlin, ${info.javaFileCount} Java, ${info.xmlResourceCount} XML, ${info.assetFileCount} assets")
                if (!info.debugApplicationIdSuffix.isNullOrBlank()) {
                    appendLine("debug applicationIdSuffix: ${info.debugApplicationIdSuffix}")
                }
                if (!info.releaseApplicationIdSuffix.isNullOrBlank()) {
                    appendLine("release applicationIdSuffix: ${info.releaseApplicationIdSuffix}")
                }
                if (!info.debugVersionNameSuffix.isNullOrBlank()) {
                    appendLine("debug versionNameSuffix: ${info.debugVersionNameSuffix}")
                }
                if (!info.releaseVersionNameSuffix.isNullOrBlank()) {
                    appendLine("release versionNameSuffix: ${info.releaseVersionNameSuffix}")
                }
                appendLine(
                    "BuildConfig fields: default=${info.buildConfigFields.size}, " +
                        "debug=${info.debugBuildConfigFields.size}, " +
                        "release=${info.releaseBuildConfigFields.size}"
                )
                appendLine()
                appendLine("--- Output Artifacts ---")
                appendArtifactSection("Debug APK", result.debugApk)
                appendArtifactSection("Release APK", result.releaseApk)
                appendArtifactSection("Release AAB", result.releaseAab)
                if (!result.releaseDexFallbackWarning.isNullOrBlank()) {
                    appendLine()
                    appendLine("Release DEX fallback warning: ${result.releaseDexFallbackWarning}")
                }
                if (!result.aabWarning.isNullOrBlank()) {
                    appendLine()
                    appendLine("AAB warning: ${result.aabWarning}")
                }
                if (result.playConsoleNotes.isNotEmpty()) {
                    appendLine()
                    appendLine("--- Play Console Readiness Notes ---")
                    result.playConsoleNotes.forEach { appendLine("- $it") }
                }
                if (result.versionSubstitutions.isNotEmpty()) {
                    appendLine()
                    appendLine("--- Version Substitutions ---")
                    result.versionSubstitutions.forEach { appendLine("- $it") }
                }
                if (result.dependencyWarnings.isNotEmpty()) {
                    appendLine()
                    appendLine("--- Compatibility Notes & Warnings ---")
                    result.dependencyWarnings.forEach { appendLine("- $it") }
                }
                if (info.warnings.isNotEmpty()) {
                    appendLine()
                    appendLine("--- Analyzer Warnings ---")
                    info.warnings.forEach { appendLine("- $it") }
                }
            }
        }

        private fun StringBuilder.appendArtifactSection(label: String, artifact: BuildArtifact?) {
            if (artifact == null) {
                appendLine("$label: (not built)")
                return
            }
            appendLine("$label: ${artifact.fileName} (${artifact.sizeBytes} bytes)")
            appendLine("  SHA-256: ${artifact.sha256}")
            appendLine("  Signed: ${artifact.isSigned} | Verified: ${artifact.signatureVerified} | Scheme: ${artifact.signatureScheme ?: "none"}")
            if (!artifact.signerSha256.isNullOrBlank()) {
                appendLine("  Signer SHA-256: ${artifact.signerSha256}")
            }
        }
    }

    fun createOutputsFolderZip(result: BuildResult, destZip: File): File {
        destZip.parentFile?.mkdirs()
        val folderName = buildOutputsFolderName(result)
        val buffer = ByteArray(16 * 1024)

        ZipOutputStream(BufferedOutputStream(FileOutputStream(destZip), 16 * 1024)).use { zos ->
            zos.putNextEntry(ZipEntry("$folderName/"))
            zos.closeEntry()

            val artifacts = listOfNotNull(
                result.debugApk,
                result.releaseApk,
                result.releaseAab
            )
            val seenNames = mutableSetOf<String>()
            for (artifact in artifacts) {
                val file = File(artifact.filePath)
                if (!file.isFile) continue
                if (!seenNames.add(artifact.fileName)) continue
                zos.putNextEntry(ZipEntry("$folderName/${artifact.fileName}"))
                FileInputStream(file).use { input ->
                    while (true) {
                        val read = input.read(buffer)
                        if (read <= 0) break
                        zos.write(buffer, 0, read)
                    }
                }
                zos.closeEntry()
            }

            val infoBytes = buildBuildInfoText(result).toByteArray(StandardCharsets.UTF_8)
            zos.putNextEntry(ZipEntry("$folderName/BUILD_INFO.txt"))
            zos.write(infoBytes)
            zos.closeEntry()
        }
        return destZip
    }
}
