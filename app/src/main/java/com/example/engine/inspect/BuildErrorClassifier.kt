package com.example.engine.inspect

/**
 * Classifies real Gradle, Kotlin, Java, AAPT2, Manifest, R8, Signing, NDK, OOM,
 * and GitHub Actions CI error outputs into structured diagnostic categories.
 */
enum class ErrorCategory(val label: String) {
    DEPENDENCY_RESOLUTION("Dependency Resolution"),
    KOTLIN_COMPILE("Kotlin Compilation"),
    JAVA_COMPILE("Java Compilation"),
    MANIFEST_MERGER("Manifest Merger"),
    RESOURCE_AAPT2("Resource / AAPT2"),
    SDK_TOOLCHAIN("SDK / Toolchain Mismatch"),
    SIGNING_KEYSTORE("Signing / Keystore"),
    GRADLE_WRAPPER("Gradle Wrapper / AGP"),
    PROGUARD_R8("ProGuard / R8"),
    NATIVE_NDK("Native / CMake / NDK"),
    OUT_OF_MEMORY("Out Of Memory"),
    AUTH_GITHUB_CI("CI Auth / Network"),
    SELF_COLLISION("Self-Source Collision"),
    UNKNOWN("Unclassified Error")
}

data class ClassifiedError(
    val category: ErrorCategory,
    val summary: String,
    val remediation: String,
    val failedTask: String? = null,
    val filePath: String? = null,
    val lineNumber: Int? = null,
    val reason: String? = null
)

object BuildErrorClassifier {

    private val GRADLE_FAILED_TASK_REGEX by lazy { Regex(""">\s*Task\s+(:[^\s]+)\s+FAILED""") }
    private val KOTLIN_ERROR_REGEX by lazy { Regex("""e:\s*file:///([^\r\n:]+):(\d+)(?::\d+)?\s*(.+)""") }
    private val JAVA_ERROR_REGEX by lazy { Regex("""([^\s:]+\.java):(\d+):\s*error:\s*(.+)""") }
    private val AAPT_ERROR_REGEX by lazy { Regex("""([^\s:]+\.xml):(\d+):\s*(?:AAPT:\s*)?error:\s*(.+)""") }

    private data class StructuredDetail(
        val failedTask: String?,
        val filePath: String?,
        val lineNumber: Int?,
        val reason: String?
    )

    private fun extractStructuredDetails(rawError: String): StructuredDetail {
        val failedTask = GRADLE_FAILED_TASK_REGEX.find(rawError)?.groupValues?.getOrNull(1)
        val ktMatch = KOTLIN_ERROR_REGEX.find(rawError)
        val javaMatch = if (ktMatch == null) JAVA_ERROR_REGEX.find(rawError) else null
        val aaptMatch = if (ktMatch == null && javaMatch == null) AAPT_ERROR_REGEX.find(rawError) else null
        val locMatch = ktMatch ?: javaMatch ?: aaptMatch
        val filePath = locMatch?.groupValues?.getOrNull(1)?.trim()
        val lineNumber = locMatch?.groupValues?.getOrNull(2)?.toIntOrNull()
        val extractedReason = locMatch?.groupValues?.getOrNull(3)?.trim()?.take(220)
            ?: rawError.lineSequence()
                .map { it.trim() }
                .firstOrNull { line ->
                    line.isNotEmpty() && (
                        line.contains("error:", ignoreCase = true) ||
                            line.contains("FAILED", ignoreCase = false) ||
                            line.contains("Exception:", ignoreCase = true)
                        )
                }?.take(220)
            ?: rawError.trim().take(220).ifEmpty { null }
        return StructuredDetail(
            failedTask = failedTask,
            filePath = filePath,
            lineNumber = lineNumber,
            reason = extractedReason
        )
    }

    fun classify(rawError: String): ClassifiedError {
        val text = rawError.lowercase()
        val details = extractStructuredDetails(rawError)
        val base = when {
            "applicationid collision" in text || ".rebuild" in text ->
                ClassifiedError(
                    ErrorCategory.SELF_COLLISION,
                    "Loaded project shares the installed app's applicationId.",
                    "Enable safe .rebuild variant suffix in Inspector before exporting or building."
                )
            "401" in text || "403" in text || "bad credentials" in text || "resource not accessible" in text ->
                ClassifiedError(
                    ErrorCategory.AUTH_GITHUB_CI,
                    "GitHub Actions rejected the request credentials or token scope.",
                    "Create a fine-grained PAT with Actions (read/write) and Contents (read) permissions for the target repository."
                )
            "404" in text && ("workflow" in text || "github" in text) ->
                ClassifiedError(
                    ErrorCategory.AUTH_GITHUB_CI,
                    "Repository, branch, or workflow file was not found on GitHub.",
                    "Verify owner/repo spelling, push .github/workflows/build-apk.yml to the target branch, and try again."
                )
            "network error" in text || "unable to resolve host" in text || "timeout" in text ->
                ClassifiedError(
                    ErrorCategory.AUTH_GITHUB_CI,
                    "Network connection failed while reaching GitHub API.",
                    "Check internet connectivity and retry refreshing workflow status."
                )
            "outofmemoryerror" in text || "java heap space" in text || "gc overhead" in text ->
                ClassifiedError(
                    ErrorCategory.OUT_OF_MEMORY,
                    "Gradle daemon ran out of heap memory.",
                    "Increase org.gradle.jvmargs=-Xmx4g in gradle.properties and disable unnecessary parallel workers."
                )
            "could not resolve" in text || "could not find" in text || "jcenter" in text ->
                ClassifiedError(
                    ErrorCategory.DEPENDENCY_RESOLUTION,
                    "A Maven dependency or repository could not be resolved.",
                    "Ensure google() and mavenCentral() are declared in settings.gradle.kts and replace deprecated jcenter()."
                )
            "keystore" in text || "apksigner" in text || "signingconfig" in text || "storepassword" in text ->
                ClassifiedError(
                    ErrorCategory.SIGNING_KEYSTORE,
                    "APK/AAB signing credentials or keystore configuration failed.",
                    "Configure KEYSTORE_PATH, STORE_PASSWORD, and KEY_PASSWORD securely via CI secrets rather than hardcoding them."
                )
            "cmake" in text || "ndk" in text || "externalnativebuild" in text || "ninja:" in text ->
                ClassifiedError(
                    ErrorCategory.NATIVE_NDK,
                    "Native C/C++ build failed due to missing NDK or CMake error.",
                    "Install the matching NDK and CMake versions in the CI runner or Android SDK Manager."
                )
            "manifest merger failed" in text || "android:exported" in text ->
                ClassifiedError(
                    ErrorCategory.MANIFEST_MERGER,
                    "AndroidManifest.xml failed merger or API 31+ exported validation.",
                    "Add android:exported=\"true\" on launcher Activities and resolve conflicting library attributes with tools:replace."
                )
            "aapt" in text || "resource" in text && ("not found" in text || "duplicate" in text) ->
                ClassifiedError(
                    ErrorCategory.RESOURCE_AAPT2,
                    "Android resource compilation (AAPT2) failed.",
                    "Fix duplicate resource IDs, invalid XML tags, or missing @string/@drawable references."
                )
            "r8" in text || "proguard" in text || "missing classes detected" in text ->
                ClassifiedError(
                    ErrorCategory.PROGUARD_R8,
                    "R8/ProGuard shrinking failed on missing or obfuscated classes.",
                    "Add targeted -keep or -dontwarn rules to app/proguard-rules.pro."
                )
            "incompatible" in text && ("gradle" in text || "agp" in text || "java" in text || "jvm" in text) ->
                ClassifiedError(
                    ErrorCategory.GRADLE_WRAPPER,
                    "Incompatible Gradle, AGP, Kotlin, or JDK version combination.",
                    "Align Gradle wrapper, Android Gradle Plugin, and JDK version using the Compatibility Report."
                )
            "sdk location not found" in text || "failed to find build tools" in text || "compilesdk" in text ->
                ClassifiedError(
                    ErrorCategory.SDK_TOOLCHAIN,
                    "Android SDK platform or build-tools are missing or misaligned.",
                    "Ensure compileSdk/targetSdk match an installed SDK version on your CI runner or Android Studio."
                )
            "compiledebugkotlin" in text || "unresolved reference" in text || "e: file://" in text ->
                ClassifiedError(
                    ErrorCategory.KOTLIN_COMPILE,
                    "Kotlin compiler reported source or type errors.",
                    "Inspect the failing .kt file/line, verify missing imports, and match Kotlin plugin version."
                )
            "compiledebugjava" in text || "cannot find symbol" in text ->
                ClassifiedError(
                    ErrorCategory.JAVA_COMPILE,
                    "Java compiler reported syntax or missing symbol errors.",
                    "Check imports, Java sourceCompatibility/targetCompatibility, and dependency declarations."
                )
            else ->
                ClassifiedError(
                    ErrorCategory.UNKNOWN,
                    rawError.take(140).ifBlank { "Build error occurred." },
                    "Inspect the full Gradle --stacktrace output in the Build Console or GitHub Actions job log."
                )
        }
        return base.copy(
            failedTask = details.failedTask,
            filePath = details.filePath,
            lineNumber = details.lineNumber,
            reason = details.reason
        )
    }
}
