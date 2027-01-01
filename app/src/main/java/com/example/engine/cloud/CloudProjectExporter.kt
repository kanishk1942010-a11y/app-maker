package com.example.engine.cloud

import com.example.engine.build.BuildRecursionGuard
import com.example.model.BuildRequirementsAssessment
import com.example.model.BuildSessionContext
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Exports the complete original Android source project for genuine cloud Gradle compilation
 * (GitHub Actions or desktop Android Studio).
 *
 * Preserves ALL source files, Gradle configurations, wrapper files, custom Gradle tasks
 * (including ART patch tasks), and existing CI workflows. Never mutates applicationId.
 */
object CloudProjectExporter {

    private val EXCLUDED_DIR_NAMES = setOf(
        ".gradle",
        "build",
        ".git",
        ".idea",
        "__MACOSX",
        ".kotlin",
        ".build-outputs"
    )

    private val EXCLUDED_FILE_NAMES = setOf(
        "local.properties",
        ".DS_Store"
    )

    data class ExportResult(
        val zipFile: File,
        val fileCount: Int,
        val sizeBytes: Long,
        val sha256: String,
        val workflowFilePath: String,
        val preservedExistingWorkflow: Boolean,
        val generatedFallbackWorkflow: Boolean
    )

    fun exportCompleteProject(
        projectRoot: File,
        destZip: File,
        session: BuildSessionContext,
        requirements: BuildRequirementsAssessment
    ): ExportResult {
        require(projectRoot.isDirectory) {
            "Project root directory does not exist: ${projectRoot.absolutePath}"
        }
        destZip.parentFile?.mkdirs()

        val rootCanonical = projectRoot.canonicalFile
        val rootPrefix = rootCanonical.path + File.separator

        val existingAndroidBuildYml = File(projectRoot, ".github/workflows/android-build.yml")
        val existingAnyWorkflow = File(projectRoot, ".github/workflows")
            .takeIf { it.isDirectory }
            ?.listFiles()
            ?.firstOrNull { it.isFile && (it.extension == "yml" || it.extension == "yaml") }

        val preservedWorkflow = existingAnyWorkflow != null
        val workflowPath = when {
            existingAndroidBuildYml.isFile -> ".github/workflows/android-build.yml"
            existingAnyWorkflow != null -> ".github/workflows/${existingAnyWorkflow.name}"
            else -> ".github/workflows/zip2apk-cloud-build.yml"
        }

        val buffer = ByteArray(16 * 1024)
        var fileCount = 0
        var generatedWorkflow = false
        val seenEntries = HashSet<String>()

        ZipOutputStream(BufferedOutputStream(FileOutputStream(destZip), 16 * 1024)).use { zos ->
            projectRoot.walkTopDown()
                .onEnter { dir ->
                    dir == projectRoot || dir.name !in EXCLUDED_DIR_NAMES
                }
                .filter { it.isFile && it.name !in EXCLUDED_FILE_NAMES }
                .sortedBy { it.path }
                .forEach { file ->
                    val canon = file.canonicalFile
                    if (!canon.path.startsWith(rootPrefix)) return@forEach
                    val relPath = canon.relativeTo(rootCanonical).invariantSeparatorsPath
                    if (relPath.isBlank() || relPath.startsWith("..") || relPath.startsWith("/")) {
                        return@forEach
                    }
                    if (!seenEntries.add(relPath)) return@forEach

                    val entry = ZipEntry(relPath)
                    zos.putNextEntry(entry)
                    FileInputStream(canon).use { input ->
                        while (true) {
                            val read = input.read(buffer)
                            if (read <= 0) break
                            zos.write(buffer, 0, read)
                        }
                    }
                    zos.closeEntry()
                    fileCount++
                }

            // Add a dispatchable GitHub Actions workflow ONLY if the project does not already ship one.
            if (!preservedWorkflow && seenEntries.add(workflowPath)) {
                val workflowBytes = buildDefaultWorkflowYaml(requirements).toByteArray(Charsets.UTF_8)
                zos.putNextEntry(ZipEntry(workflowPath))
                zos.write(workflowBytes)
                zos.closeEntry()
                fileCount++
                generatedWorkflow = true
            }

            // Record non-intrusive session lineage metadata for recursion protection without touching app source or applicationId.
            val metaName = BuildRecursionGuard.SESSION_METADATA_FILE
            if (seenEntries.add(metaName)) {
                val metaBytes = BuildRecursionGuard.writeSessionMetadataJson(session).toByteArray(Charsets.UTF_8)
                zos.putNextEntry(ZipEntry(metaName))
                zos.write(metaBytes)
                zos.closeEntry()
                fileCount++
            }
        }

        // Compute real size and SHA-256 after closing ZipOutputStream.
        val size = destZip.length()
        val sha = sha256Of(destZip)
        return ExportResult(
            zipFile = destZip,
            fileCount = fileCount,
            sizeBytes = size,
            sha256 = sha,
            workflowFilePath = workflowPath,
            preservedExistingWorkflow = preservedWorkflow,
            generatedFallbackWorkflow = generatedWorkflow
        )
    }

    fun buildDefaultWorkflowYaml(requirements: BuildRequirementsAssessment): String {
        val jdkVersion = when (requirements.requiredJdkVersion) {
            "21" -> "21"
            else -> "17"
        }
        return """
            name: ZIP2APK Cloud Gradle Build

            on:
              push:
                branches: [ main, master ]
              workflow_dispatch:
                inputs:
                  build_variant:
                    description: 'Build variant (debug, release, or all)'
                    required: false
                    default: 'debug'
                    type: string
                  session_id:
                    description: 'ZIP2APK build session ID'
                    required: false
                    default: ''
                    type: string
                  parent_session_id:
                    description: 'Parent session ID for recursion tracking'
                    required: false
                    default: ''
                    type: string
                  build_depth:
                    description: 'Recursion depth counter'
                    required: false
                    default: '0'
                    type: string

            permissions:
              contents: read

            jobs:
              build:
                name: Build Real Android APK
                runs-on: ubuntu-latest
                timeout-minutes: 45

                steps:
                  - name: Checkout repository
                    uses: actions/checkout@v4

                  - name: Set up JDK $jdkVersion
                    uses: actions/setup-java@v4
                    with:
                      distribution: temurin
                      java-version: '$jdkVersion'
                      cache: gradle

                  - name: Verify pre-installed Android SDK
                    shell: bash
                    run: |
                      SDK_DIR="${'$'}{ANDROID_HOME:-${'$'}{ANDROID_SDK_ROOT:-/usr/local/lib/android/sdk}}"
                      echo "ANDROID_HOME=${'$'}SDK_DIR" >> "${'$'}GITHUB_ENV"
                      echo "ANDROID_SDK_ROOT=${'$'}SDK_DIR" >> "${'$'}GITHUB_ENV"
                      test -d "${'$'}SDK_DIR" || { echo "Android SDK not found"; exit 1; }

                  - name: Ensure debug keystore
                    shell: bash
                    run: |
                      if [ ! -f debug.keystore ]; then
                        if [ -f debug.keystore.base64 ]; then
                          base64 -d debug.keystore.base64 > debug.keystore
                        else
                          keytool -genkeypair -v \
                            -keystore debug.keystore \
                            -storepass android \
                            -alias androiddebugkey \
                            -keypass android \
                            -keyalg RSA -keysize 2048 -validity 10000 \
                            -dname "CN=Android Debug,O=Android,C=US"
                        fi
                      fi

                  - name: Build Android APK
                    shell: bash
                    env:
                      BUILD_VARIANT: ${'$'}{{ inputs.build_variant || 'debug' }}
                    run: |
                      chmod +x gradlew
                      if [ "${'$'}BUILD_VARIANT" = "release" ]; then
                        ./gradlew --no-daemon --stacktrace :app:assembleRelease
                      elif [ "${'$'}BUILD_VARIANT" = "all" ]; then
                        ./gradlew --no-daemon --stacktrace :app:assembleDebug :app:assembleRelease
                      else
                        ./gradlew --no-daemon --stacktrace :app:assembleDebug
                      fi

                  - name: Verify APK signature & compute SHA-256
                    shell: bash
                    run: |
                      mkdir -p ci_outputs
                      find app/build/outputs/apk -name "*.apk" -exec cp {} ci_outputs/ \;
                      APKSIGNER="${'$'}(find "${'$'}ANDROID_HOME/build-tools" -name apksigner | sort -V | tail -n 1 || true)"
                      if [ -n "${'$'}APKSIGNER" ]; then
                        for apk in ci_outputs/*.apk; do
                          "${'$'}APKSIGNER" verify --verbose --print-certs "${'$'}apk" | tee -a ci_outputs/apksigner_verify.txt
                        done
                      fi
                      (cd ci_outputs && sha256sum *.apk > SHA256SUMS.txt)
                      cat ci_outputs/SHA256SUMS.txt

                  - name: Upload APK artifact
                    uses: actions/upload-artifact@v4
                    with:
                      name: zip2apk-builder-apk
                      path: ci_outputs/
                      if-no-files-found: error
                      retention-days: 30
        """.trimIndent() + "\n"
    }

    internal fun sha256Of(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(16 * 1024)
        FileInputStream(file).use { input ->
            while (true) {
                val read = input.read(buf)
                if (read <= 0) break
                digest.update(buf, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
