package com.example.engine.build

import com.example.model.DetectedProjectInfo

/**
 * Pre-compilation compatibility and safety checks run after dependency resolution and before
 * invoking the in-process native Android compiler. Distinguishes hard blockers ([Severity.BLOCK])
 * that would produce broken or missing bytecode from advisory notes ([Severity.WARN]).
 */
object BuildPreflight {

    enum class Severity {
        WARN,
        BLOCK
    }

    data class Issue(
        val severity: Severity,
        val code: String,
        val message: String
    )

    private val SUBSTITUTION_REGEX =
        Regex("""^(.+?):(.+?): requested (\S+) -> using bundled (\S+)$""")

    private val COMPOSE_RUNTIME_REGEX =
        Regex("""^androidx\.compose\.runtime:runtime(?:-android)?:(\S+)$""")

    fun majorOf(version: String?): Int? {
        if (version.isNullOrBlank()) return null
        val core = version.trim().substringBefore('-').substringBefore('+')
        return core.substringBefore('.').toIntOrNull()
    }

    fun compareVersions(a: String, b: String): Int {
        val (aCore, aSuffix) = splitVersion(a)
        val (bCore, bSuffix) = splitVersion(b)

        val aParts = aCore.split('.').map { it.takeWhile(Char::isDigit).toIntOrNull() ?: 0 }
        val bParts = bCore.split('.').map { it.takeWhile(Char::isDigit).toIntOrNull() ?: 0 }
        val maxLen = maxOf(aParts.size, bParts.size)
        for (i in 0 until maxLen) {
            val av = aParts.getOrElse(i) { 0 }
            val bv = bParts.getOrElse(i) { 0 }
            if (av != bv) return av.compareTo(bv)
        }

        if (aSuffix == bSuffix) return 0
        if (aSuffix.isEmpty()) return 1
        if (bSuffix.isEmpty()) return -1
        return aSuffix.compareTo(bSuffix, ignoreCase = true)
    }

    private fun splitVersion(raw: String): Pair<String, String> {
        val cleaned = raw.trim().substringBefore('+')
        val dashIndex = cleaned.indexOf('-')
        return if (dashIndex >= 0) {
            cleaned.substring(0, dashIndex) to cleaned.substring(dashIndex + 1)
        } else {
            cleaned to ""
        }
    }

    fun checkVersionSubstitutions(substitutions: List<String>): List<Issue> {
        if (substitutions.isEmpty()) return emptyList()
        val issues = mutableListOf<Issue>()
        for (line in substitutions) {
            val match = SUBSTITUTION_REGEX.matchEntire(line.trim()) ?: continue
            val group = match.groupValues[1].trim()
            val artifact = match.groupValues[2].trim()
            val requested = match.groupValues[3].trim()
            val bundled = match.groupValues[4].trim()
            val coord = "$group:$artifact"

            val reqMajor = majorOf(requested)
            val bunMajor = majorOf(bundled)
            val isDateStyleBom = artifact.endsWith("-bom") ||
                (reqMajor != null && reqMajor >= 2000) ||
                (bunMajor != null && bunMajor >= 2000)

            if (isDateStyleBom) {
                issues.add(
                    Issue(
                        severity = Severity.WARN,
                        code = "BOM_VERSION_SUBSTITUTED",
                        message = "$coord requested $requested; using bundled BOM $bundled."
                    )
                )
                continue
            }

            if (group == "org.jetbrains.kotlin" && artifact.startsWith("kotlin-stdlib")) {
                when {
                    compareVersions(bundled, requested) < 0 -> {
                        issues.add(
                            Issue(
                                severity = Severity.BLOCK,
                                code = "KOTLIN_STDLIB_DOWNGRADE",
                                message = "$coord requested $requested but bundled version $bundled is older; downgrade is unsafe."
                            )
                        )
                    }
                    compareVersions(requested, "1.8.0") < 0 -> {
                        issues.add(
                            Issue(
                                severity = Severity.BLOCK,
                                code = "KOTLIN_STDLIB_TOO_OLD",
                                message = "$coord requested $requested (< 1.8) which is incompatible with bundled Kotlin $bundled."
                            )
                        )
                    }
                    compareVersions(requested, bundled) != 0 -> {
                        issues.add(
                            Issue(
                                severity = Severity.WARN,
                                code = "KOTLIN_STDLIB_UPGRADED",
                                message = "$coord requested $requested; upgraded cleanly to bundled Kotlin $bundled."
                            )
                        )
                    }
                }
                continue
            }

            if (reqMajor != null && bunMajor != null && reqMajor != bunMajor) {
                issues.add(
                    Issue(
                        severity = Severity.BLOCK,
                        code = "VERSION_MAJOR_MISMATCH",
                        message = "$coord requested major version $requested but bundled version is $bundled (breaking API change risk)."
                    )
                )
            } else if (compareVersions(requested, bundled) != 0) {
                issues.add(
                    Issue(
                        severity = Severity.WARN,
                        code = "VERSION_MINOR_SUBSTITUTED",
                        message = "$coord requested $requested; using bundled $bundled."
                    )
                )
            }
        }
        return issues
    }

    fun checkUnbundledLibraries(missingKnownUnbundled: List<String>): List<Issue> {
        if (missingKnownUnbundled.isEmpty()) return emptyList()
        return listOf(
            Issue(
                severity = Severity.BLOCK,
                code = "UNBUNDLED_LIBRARY",
                message = "Project depends on libraries not bundled offline: ${missingKnownUnbundled.joinToString(", ")}. Enable internet download or remove them."
            )
        )
    }

    fun checkAnnotationProcessing(info: DetectedProjectInfo): List<Issue> {
        if (info.annotationProcessors.isEmpty()) return emptyList()
        val realProcessors = info.annotationProcessors.filterNot { it.startsWith("plugin:") }
        if (realProcessors.isEmpty()) {
            return listOf(
                Issue(
                    severity = Severity.WARN,
                    code = "ANNOTATION_PROCESSING_SKIPPED",
                    message = "Annotation-processor plugin declared without processor artifacts (${info.annotationProcessors.joinToString(", ")}); continuing without codegen."
                )
            )
        }
        val joined = realProcessors.joinToString(", ")
        return if (info.kotlinFileCount > 0) {
            listOf(
                Issue(
                    severity = Severity.BLOCK,
                    code = "ANNOTATION_PROCESSING_UNSUPPORTED",
                    message = "KSP/kapt annotation processors are not executed on-device: $joined. Generated sources would be missing at Kotlin compile time."
                )
            )
        } else {
            listOf(
                Issue(
                    severity = Severity.WARN,
                    code = "ANNOTATION_PROCESSING_SKIPPED",
                    message = "Java annotation processing skipped (-proc:none; no KSP/kapt): $joined."
                )
            )
        }
    }

    fun checkResolution(
        unsupportedPlugins: List<String>,
        resolverSummary: String
    ): List<Issue> {
        val issues = mutableListOf<Issue>()
        if (unsupportedPlugins.isNotEmpty()) {
            issues.add(
                Issue(
                    severity = Severity.BLOCK,
                    code = "UNSUPPORTED_PLUGIN",
                    message = "Unsupported Gradle plugin(s) for on-device build: ${unsupportedPlugins.joinToString(", ")}."
                )
            )
        }
        val lower = resolverSummary.lowercase()
        if (lower.contains("error") || lower.contains("out of memory")) {
            issues.add(
                Issue(
                    severity = Severity.BLOCK,
                    code = "DEPENDENCY_RESOLUTION_ERROR",
                    message = resolverSummary
                )
            )
        }
        return issues
    }

    fun checkFlavorsAndTasks(info: DetectedProjectInfo): List<Issue> {
        val issues = mutableListOf<Issue>()
        if (info.productFlavors.isNotEmpty()) {
            issues.add(
                Issue(
                    severity = Severity.WARN,
                    code = "PRODUCT_FLAVORS_DEFAULT_VARIANT",
                    message = "Product flavors detected (${info.productFlavors.joinToString(", ")}); compiling default/main sourceSet on-device."
                )
            )
        }
        if (info.customGradleTasks.isNotEmpty()) {
            issues.add(
                Issue(
                    severity = Severity.WARN,
                    code = "CUSTOM_GRADLE_TASKS_IGNORED",
                    message = "Custom Gradle tasks are skipped in the direct on-device compiler: ${info.customGradleTasks.joinToString(", ")}."
                )
            )
        }
        return issues
    }

    fun checkComposeCompatibility(
        usesCompose: Boolean,
        kotlinPluginVersion: String?,
        resolvedCoordinates: List<String>
    ): List<Issue> {
        if (!usesCompose) return emptyList()
        val issues = mutableListOf<Issue>()
        if (!kotlinPluginVersion.isNullOrBlank() && compareVersions(kotlinPluginVersion, "2.0.0") < 0) {
            issues.add(
                Issue(
                    severity = Severity.WARN,
                    code = "KOTLIN_VERSION_OVERRIDDEN",
                    message = "Compose project declares Kotlin $kotlinPluginVersion; compiling with bundled Kotlin K2 + Compose compiler plugin 2.4.21."
                )
            )
        }
        val runtimeVersion = resolvedCoordinates
            .firstNotNullOfOrNull { COMPOSE_RUNTIME_REGEX.matchEntire(it.trim())?.groupValues?.get(1) }
        if (runtimeVersion != null) {
            when {
                compareVersions(runtimeVersion, "1.4.0") < 0 -> {
                    issues.add(
                        Issue(
                            severity = Severity.BLOCK,
                            code = "COMPOSE_RUNTIME_TOO_OLD",
                            message = "Compose runtime $runtimeVersion is too old for the bundled Compose compiler plugin (requires 1.4.0+)."
                        )
                    )
                }
                compareVersions(runtimeVersion, "1.6.0") < 0 -> {
                    issues.add(
                        Issue(
                            severity = Severity.WARN,
                            code = "COMPOSE_RUNTIME_OLD",
                            message = "Compose runtime $runtimeVersion is older than 1.6.0; newer compiler plugin APIs may behave differently."
                        )
                    )
                }
            }
        }
        return issues
    }

    fun checkUnsupportedFeatures(info: DetectedProjectInfo): List<Issue> {
        val issues = mutableListOf<Issue>()
        if (info.usesViewBinding) {
            issues.add(
                Issue(
                    severity = Severity.WARN,
                    code = "VIEW_BINDING_ON_DEVICE",
                    message = "ViewBinding enabled (viewBinding = true): generating *Binding classes on-device."
                )
            )
        }
        if (info.usesDataBinding) {
            issues.add(
                Issue(
                    severity = Severity.BLOCK,
                    code = "DATA_BINDING_UNSUPPORTED",
                    message = "DataBinding is not supported on-device (requires kapt/javac annotation processing and layout expression codegen)."
                )
            )
        }
        if (info.usesParcelize) {
            issues.add(
                Issue(
                    severity = Severity.BLOCK,
                    code = "PARCELIZE_UNSUPPORTED",
                    message = "kotlin-parcelize compiler plugin is not bundled for on-device Kotlin compilation."
                )
            )
        }
        if (info.usesKotlinSerialization) {
            issues.add(
                Issue(
                    severity = Severity.BLOCK,
                    code = "KOTLIN_SERIALIZATION_UNSUPPORTED",
                    message = "kotlinx.serialization compiler plugin is not bundled for on-device Kotlin compilation."
                )
            )
        }
        if (info.usesSafeArgs) {
            issues.add(
                Issue(
                    severity = Severity.BLOCK,
                    code = "SAFE_ARGS_UNSUPPORTED",
                    message = "Navigation Safe Args code generation is not supported on-device."
                )
            )
        }
        if (info.usesCoreLibraryDesugaring) {
            issues.add(
                Issue(
                    severity = Severity.WARN,
                    code = "CORE_LIBRARY_DESUGARING_UNSUPPORTED",
                    message = "Core library desugaring (desugar_jdk_libs) is not applied on-device; newer Java APIs on older minSdk devices may fail at runtime."
                )
            )
        }
        if (info.usesMultidex && (info.minSdk ?: 24) >= 21) {
            issues.add(
                Issue(
                    severity = Severity.WARN,
                    code = "MULTIDEX_NOT_NEEDED_MIN_SDK_21",
                    message = "MultiDex dependency ignored because minSdk >= 21 has native multi-DEX support."
                )
            )
        }
        return issues
    }

    fun checkBuilderOwnSource(info: DetectedProjectInfo): List<Issue> {
        if (!info.isBuilderOwnSource) return emptyList()
        return listOf(
            Issue(
                severity = Severity.BLOCK,
                code = "BUILDER_SELF_SOURCE",
                message = "Ye ZIP2APK Builder ka apna source hai, isko phone par build nahi kiya ja sakta. GitHub Actions ya Android Studio use karo."
            )
        )
    }

    fun runAll(
        info: DetectedProjectInfo,
        versionSubstitutions: List<String>,
        missingKnownUnbundled: List<String>,
        resolvedCoordinates: List<String>,
        unsupportedPlugins: List<String>,
        resolverSummary: String
    ): List<Issue> = buildList {
        addAll(checkBuilderOwnSource(info))
        addAll(checkResolution(unsupportedPlugins, resolverSummary))
        addAll(checkUnbundledLibraries(missingKnownUnbundled))
        addAll(checkAnnotationProcessing(info))
        addAll(checkFlavorsAndTasks(info))
        addAll(checkUnsupportedFeatures(info))
        addAll(checkComposeCompatibility(info.usesCompose, info.kotlinPluginVersion, resolvedCoordinates))
        addAll(checkVersionSubstitutions(versionSubstitutions))
    }

    fun formatBlockMessage(issues: List<Issue>): String {
        val blockers = issues.filter { it.severity == Severity.BLOCK }
        if (blockers.isEmpty()) return ""
        return buildString {
            appendLine("Build blocked by preflight check(s):")
            blockers.forEachIndexed { idx, issue ->
                appendLine("${idx + 1}. [${issue.code}] ${issue.message}")
            }
        }.trim()
    }
}
