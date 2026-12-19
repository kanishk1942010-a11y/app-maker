package com.example.engine.build

import com.example.model.BuildResult
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Packages signed build outputs (Debug APK, Release APK, Release AAB), build metadata,
 * and full compiler logs into a structured export ZIP folder.
 */
class ResultBundlePackager {

    fun createOutputsFolderZip(
        buildResult: BuildResult,
        destinationZip: File
    ): File {
        destinationZip.parentFile?.mkdirs()
        val folderName = buildOutputsFolderName(buildResult)
        val written = HashSet<String>()

        ZipOutputStream(FileOutputStream(destinationZip)).use { zos ->
            fun addDirEntry(path: String) {
                val normalized = if (path.endsWith("/")) path else "$path/"
                if (written.add(normalized)) {
                    zos.putNextEntry(ZipEntry(normalized))
                    zos.closeEntry()
                }
            }

            fun addFileEntry(entryPath: String, file: File) {
                if (!file.isFile || !written.add(entryPath)) return
                zos.putNextEntry(ZipEntry(entryPath))
                FileInputStream(file).use { input ->
                    input.copyTo(zos, bufferSize = 16 * 1024)
                }
                zos.closeEntry()
            }

            fun addTextEntry(entryPath: String, content: String) {
                if (!written.add(entryPath)) return
                zos.putNextEntry(ZipEntry(entryPath))
                zos.write(content.toByteArray(StandardCharsets.UTF_8))
                zos.closeEntry()
            }

            addDirEntry("$folderName/")

            buildResult.releaseApk?.let { artifact ->
                addFileEntry("$folderName/${artifact.fileName}", File(artifact.filePath))
            }
            buildResult.debugApk?.let { artifact ->
                addFileEntry("$folderName/${artifact.fileName}", File(artifact.filePath))
            }
            buildResult.releaseAab?.let { artifact ->
                addFileEntry("$folderName/${artifact.fileName}", File(artifact.filePath))
            }

            addTextEntry("$folderName/BUILD_INFO.txt", buildBuildInfoText(buildResult))

            val persistedLog = buildResult.logFilePath?.let { File(it) }?.takeIf { it.isFile }
            if (persistedLog != null) {
                addFileEntry("$folderName/BUILD_LOG.txt", persistedLog)
            } else if (buildResult.logLines.isNotEmpty()) {
                addTextEntry("$folderName/BUILD_LOG.txt", buildResult.logLines.joinToString("\n"))
            }

            val outLogsDir = buildResult.outputFolderPath
                ?.let { File(it, "logs") }
                ?.takeIf { it.isDirectory }
            if (outLogsDir != null) {
                val logFiles = outLogsDir.listFiles()?.filter { it.isFile }.orEmpty().sortedBy { it.name }
                if (logFiles.isNotEmpty()) {
                    addDirEntry("$folderName/logs/")
                    logFiles.forEach { lf ->
                        addFileEntry("$folderName/logs/${lf.name}", lf)
                    }
                }
            }
        }
        return destinationZip
    }

    companion object {
        fun buildOutputsFolderName(buildResult: BuildResult): String {
            val fromAppId = buildResult.projectInfo.applicationId
                ?.substringAfterLast('.')
                ?.lowercase()
                ?.replace(Regex("[^a-z0-9._-]"), "_")
                ?.trim('_')
                ?.takeIf { it.isNotBlank() }
            if (fromAppId != null) return "${fromAppId}_APK_Outputs"
            val fromNamespace = buildResult.projectInfo.namespace
                ?.substringAfterLast('.')
                ?.lowercase()
                ?.replace(Regex("[^a-z0-9._-]"), "_")
                ?.trim('_')
                ?.takeIf { it.isNotBlank() }
            if (fromNamespace != null) return "${fromNamespace}_APK_Outputs"
            return buildOutputsFolderName(buildResult.sourceZipName)
        }

        fun buildOutputsFolderName(sourceZipName: String): String {
            val base = sourceZipName
                .substringAfterLast('/')
                .substringAfterLast('\\')
                .removeSuffix(".zip")
                .removeSuffix(".ZIP")
                .replace(Regex("[^A-Za-z0-9._-]"), "_")
                .trim('_')
                .ifBlank { "project" }
            return "${base}_APK_Outputs"
        }

        fun buildBuildInfoText(result: BuildResult): String = buildString {
            appendLine("ZIP2APK Builder — Offline Build Summary")
            appendLine("=======================================")
            appendLine("Job ID: ${result.jobId}")
            appendLine("Source ZIP: ${result.sourceZipName}")
            appendLine("Application ID: ${result.projectInfo.applicationId ?: "unknown"}")
            appendLine("Namespace: ${result.projectInfo.namespace ?: "unknown"}")
            appendLine("Build Duration: ${result.buildDurationMs} ms")
            appendLine("JVM Target: ${result.projectInfo.jvmTarget ?: "11 (default)"}")
            appendLine("Kotlin Version: ${result.projectInfo.kotlinPluginVersion ?: "unspecified"}")
            appendLine()
            result.debugApk?.let {
                appendLine("[Debug APK]")
                appendLine("  File: ${it.fileName}")
                appendLine("  Size: ${formatBytes(it.sizeBytes)} (${it.sizeBytes} bytes)")
                appendLine("  SHA-256: ${it.sha256}")
                appendLine("  Signed: ${it.isSigned} (verified=${it.signatureVerified})")
                appendLine("  Scheme: ${it.signatureScheme ?: "unknown"}")
                it.signerSha256?.let { cert -> appendLine("  Signer SHA-256: $cert") }
                appendLine()
            }
            result.releaseApk?.let {
                appendLine("[Release APK]")
                appendLine("  File: ${it.fileName}")
                appendLine("  Size: ${formatBytes(it.sizeBytes)} (${it.sizeBytes} bytes)")
                appendLine("  SHA-256: ${it.sha256}")
                appendLine("  Signed: ${it.isSigned} (verified=${it.signatureVerified})")
                appendLine("  Scheme: ${it.signatureScheme ?: "unknown"}")
                it.signerSha256?.let { cert -> appendLine("  Signer SHA-256: $cert") }
                appendLine()
            }
            result.releaseAab?.let {
                appendLine("[Release AAB]")
                appendLine("  File: ${it.fileName}")
                appendLine("  Size: ${formatBytes(it.sizeBytes)} (${it.sizeBytes} bytes)")
                appendLine("  SHA-256: ${it.sha256}")
                appendLine("  Signed: ${it.isSigned} (verified=${it.signatureVerified})")
                appendLine("  Scheme: ${it.signatureScheme ?: "unknown"}")
                it.signerSha256?.let { cert -> appendLine("  Signer SHA-256: $cert") }
                appendLine()
            }
            result.outputFolderPath?.let { appendLine("Output Folder: $it") }
            result.logFilePath?.let { appendLine("Build Log File: $it") }
            val info = result.projectInfo
            val allCustomFields = info.buildConfigFields.size + info.debugBuildConfigFields.size + info.releaseBuildConfigFields.size
            if (allCustomFields > 0 || info.debugApplicationIdSuffix != null || info.releaseApplicationIdSuffix != null ||
                info.debugVersionNameSuffix != null || info.releaseVersionNameSuffix != null
            ) {
                appendLine()
                appendLine("[Gradle Variant & BuildConfig]")
                appendLine("  Custom BuildConfig fields: default=${info.buildConfigFields.size}, debug=${info.debugBuildConfigFields.size}, release=${info.releaseBuildConfigFields.size}")
                info.debugApplicationIdSuffix?.let { appendLine("  debug applicationIdSuffix: $it") }
                info.releaseApplicationIdSuffix?.let { appendLine("  release applicationIdSuffix: $it") }
                info.debugVersionNameSuffix?.let { appendLine("  debug versionNameSuffix: $it") }
                info.releaseVersionNameSuffix?.let { appendLine("  release versionNameSuffix: $it") }
            }
            if (result.versionSubstitutions.isNotEmpty()) {
                appendLine()
                appendLine("WARNING (Offline Version Substitutions):")
                result.versionSubstitutions.forEach { appendLine("  - $it") }
            }
            if (result.dependencyWarnings.isNotEmpty()) {
                appendLine()
                appendLine("WARNING (Offline Compatibility Notes):")
                result.dependencyWarnings.forEach { appendLine("  - $it") }
            }
            result.releaseDexFallbackWarning?.let {
                appendLine()
                appendLine("WARNING (Release DEX Fallback): $it")
            }
            result.aabWarning?.let {
                appendLine()
                appendLine("WARNING (Release AAB): $it")
            }
        }
    }
}
