package com.example.engine.build

import com.example.model.DetectedProjectInfo

/**
 * Pure (no Android dependency) pre-build policy checks. Each check returns [Issue]s; any issue with
 * [Severity.BLOCK] stops the build with a clear message instead of failing later with a cryptic
 * compiler error. [Severity.WARN] issues are shown prominently but do not stop the build.
 *
 * Covers: #5 unbundled libraries, #6 annotation processing, #7 version substitution,
 * #8 product flavors / custom tasks, #9 Compose runtime vs compiler.
 */
object BuildPreflight {

    enum class Severity { WARN, BLOCK }

    data class Issue(val severity: Severity, val code: String, val message: String)

    /** The Kotlin / Compose compiler plugin version bundled inside the builder. */
    const val BUNDLED_KOTLIN_VERSION = "2.4.21"

    /** Oldest androidx.compose.runtime the Kotlin 2.x Compose compiler plugin is expected to work with. */
    const val MIN_COMPOSE_RUNTIME = "1.4.0"

    /** Below this, the runtime works in practice but is old enough to be worth a warning. */
    const val RECOMMENDED_COMPOSE_RUNTIME = "1.6.0"

    private val SUBSTITUTION_REGEX =
        Regex("""^(.+?):(.+?): requested (\S+) -> using bundled (\S+)$""")

    // ---- helpers -------------------------------------------------------------------------------

    /** Leading numeric components of a version string: "1.7.0-beta01" -> [1,7,0]. */
    fun parseVersion(raw: String): List<Int> =
        raw.trim().split('.', '-', '+')
            .takeWhile { part -> part.isNotEmpty() && part.all { it.isDigit() } }
            .map { it.toIntOrNull() ?: 0 }

    fun compareVersions(a: String, b: String): Int {
        val pa = parseVersion(a)
        val pb = parseVersion(b)
        val n = maxOf(pa.size, pb.size)
        for (i in 0 until n) {
            val x = pa.getOrElse(i) { 0 }
            val y = pb.getOrElse(i) { 0 }
            if (x != y) return x.compareTo(y)
        }
        return 0
    }

    fun majorOf(version: String): Int? = parseVersion(version).firstOrNull()

    // ---- #7 version substitution ---------------------------------------------------------------

    fun checkVersionSubstitutions(substitutions: List<String>): List<Issue> {
        val issues = mutableListOf<Issue>()
        for (sub in substitutions) {
            val m = SUBSTITUTION_REGEX.find(sub.trim())
            if (m == null) {
                issues += Issue(Severity.WARN, "VERSION_SUBSTITUTED", "Version substituted: $sub")
                continue
            }
            val (group, artifact, requested, bundled) = m.destructured
            val reqMajor = majorOf(requested)
            val bunMajor = majorOf(bundled)
            // BOMs use date-style versions (2024.09.00 -> 2025.01.00); a "major" change there is not an API break.
            val dateStyle = artifact.endsWith("bom") || (reqMajor ?: 0) >= 1000 || (bunMajor ?: 0) >= 1000
            // Kotlin 2.x stdlib (incl. legacy kotlin-stdlib-common/jdk7/jdk8) is backwards-compatible with 1.8+/1.9+.
            val reqMinor = parseVersion(requested).getOrElse(1) { 0 }
            val kotlinStdlibCompatUpgrade = group == "org.jetbrains.kotlin" &&
                (artifact == "kotlin-stdlib" || artifact.startsWith("kotlin-stdlib-")) &&
                reqMajor == 1 && reqMinor >= 8 && bunMajor == 2
            if (!dateStyle && !kotlinStdlibCompatUpgrade && reqMajor != null && bunMajor != null && reqMajor != bunMajor) {
                issues += Issue(
                    Severity.BLOCK,
                    "VERSION_MAJOR_MISMATCH",
                    "$group:$artifact needs $requested but the offline repo only has $bundled " +
                        "(different major version — APIs are not compatible). Build stopped."
                )
            } else {
                issues += Issue(
                    Severity.WARN,
                    "VERSION_SUBSTITUTED",
                    "$group:$artifact: requested $requested, using bundled $bundled instead."
                )
            }
        }
        return issues
    }

    // ---- #5 unbundled libraries ----------------------------------------------------------------

    fun checkUnbundledLibraries(missingKnownUnbundled: List<String>): List<Issue> =
        if (missingKnownUnbundled.isEmpty()) emptyList() else listOf(
            Issue(
                Severity.BLOCK,
                "UNSUPPORTED_LIBRARY",
                "Missing library (not yet cached offline): " +
                    missingKnownUnbundled.joinToString(", ") +
                    ". Turn on internet to download & cache it automatically, or remove it."
            )
        )

    // ---- #6 annotation processing --------------------------------------------------------------

    fun checkAnnotationProcessing(info: DetectedProjectInfo): List<Issue> {
        if (info.annotationProcessors.isEmpty()) return emptyList()
        // "plugin:..." entries only mean a codegen plugin is applied (AI Studio templates apply KSP
        // by default). Block only when processor DEPENDENCIES (ksp(...)/kapt(...)/annotationProcessor(...)) exist.
        val processorDeps = info.annotationProcessors.filterNot { it.startsWith("plugin:") }
        val list = info.annotationProcessors.take(6).joinToString(", ")
        if (processorDeps.isEmpty()) {
            return listOf(
                Issue(
                    Severity.WARN,
                    "CODEGEN_PLUGIN_APPLIED",
                    "Codegen plugin(s) applied but no processor dependency declared ($list); nothing will be generated."
                )
            )
        }
        return if (info.kotlinFileCount > 0) {
            listOf(
                Issue(
                    Severity.BLOCK,
                    "ANNOTATION_PROCESSING_UNSUPPORTED",
                    "This Kotlin project needs KSP/kapt/annotation processing (${processorDeps.take(6).joinToString(", ")}), " +
                        "which the on-device builder cannot run (Room, Hilt, Dagger and Moshi codegen would be missing at runtime). " +
                        "Remove those plugins/dependencies or build on a computer."
                )
            )
        } else {
            listOf(
                Issue(
                    Severity.WARN,
                    "ANNOTATION_PROCESSING_SKIPPED",
                    "Java annotation processors are skipped (-proc:none): ${processorDeps.take(6).joinToString(", ")}. Generated classes will be missing."
                )
            )
        }
    }

    // ---- #8 flavors / custom tasks -------------------------------------------------------------

    fun checkFlavorsAndTasks(info: DetectedProjectInfo): List<Issue> {
        val issues = mutableListOf<Issue>()
        if (info.productFlavors.isNotEmpty()) {
            issues += Issue(
                Severity.BLOCK,
                "PRODUCT_FLAVORS_UNSUPPORTED",
                "Product flavors (${info.productFlavors.joinToString()}) are not supported by the on-device builder; " +
                    "it would silently build only the main source set. Remove productFlavors or build on a computer."
            )
        }
        if (info.customGradleTasks.isNotEmpty()) {
            issues += Issue(
                Severity.WARN,
                "CUSTOM_GRADLE_TASKS_IGNORED",
                "Custom Gradle tasks are not executed offline: ${info.customGradleTasks.take(6).joinToString(", ")}."
            )
        }
        return issues
    }

    // ---- #9 Compose runtime vs compiler --------------------------------------------------------

    /** Finds the `androidx.compose.runtime:runtime` version among resolved "group:artifact:version" coordinates. */
    fun findComposeRuntimeVersion(resolvedCoordinates: List<String>): String? =
        resolvedCoordinates
            .map { it.split(":") }
            .firstOrNull { it.size >= 3 && it[0] == "androidx.compose.runtime" && (it[1] == "runtime" || it[1] == "runtime-android") }
            ?.get(2)

    fun checkComposeCompatibility(
        usesCompose: Boolean,
        projectKotlinVersion: String?,
        resolvedCoordinates: List<String>
    ): List<Issue> {
        if (!usesCompose) return emptyList()
        val issues = mutableListOf<Issue>()
        val runtime = findComposeRuntimeVersion(resolvedCoordinates)
        if (runtime != null) {
            if (compareVersions(runtime, MIN_COMPOSE_RUNTIME) < 0) {
                issues += Issue(
                    Severity.BLOCK,
                    "COMPOSE_RUNTIME_TOO_OLD",
                    "Compose runtime $runtime is too old for the bundled Kotlin $BUNDLED_KOTLIN_VERSION Compose compiler " +
                        "(needs >= $MIN_COMPOSE_RUNTIME). Update the Compose BOM / runtime in the project."
                )
            } else if (compareVersions(runtime, RECOMMENDED_COMPOSE_RUNTIME) < 0) {
                issues += Issue(
                    Severity.WARN,
                    "COMPOSE_RUNTIME_OLD",
                    "Compose runtime $runtime is older than $RECOMMENDED_COMPOSE_RUNTIME; the Kotlin $BUNDLED_KOTLIN_VERSION " +
                        "compiler plugin may produce code the runtime does not expect."
                )
            }
        }
        val kv = projectKotlinVersion
        if (kv != null && majorOf(kv) != null && compareVersions(kv, BUNDLED_KOTLIN_VERSION) != 0) {
            issues += Issue(
                Severity.WARN,
                "KOTLIN_VERSION_OVERRIDDEN",
                "Project asks for Kotlin $kv but the builder always compiles with Kotlin $BUNDLED_KOTLIN_VERSION."
            )
        }
        return issues
    }

    // ---- resolver failures that the engine used to ignore -------------------------------------

    fun checkResolution(unsupportedPlugins: List<String>, resolverSummary: String): List<Issue> {
        val issues = mutableListOf<Issue>()
        if (unsupportedPlugins.isNotEmpty()) {
            issues += Issue(
                Severity.BLOCK,
                "UNSUPPORTED_PLUGIN",
                "Unsupported Gradle plugin(s) for offline build: ${unsupportedPlugins.joinToString(", ")}. Remove them from the project."
            )
        }
        if (resolverSummary.startsWith("Dependency resolution error") ||
            resolverSummary.startsWith("Out of memory while resolving")
        ) {
            issues += Issue(Severity.BLOCK, "RESOLVER_FAILED", resolverSummary)
        }
        return issues
    }

    // ---- #7/#8 viewBinding, dataBinding, parcelize, serialization, safeArgs, desugaring, multidex

    fun checkUnsupportedFeatures(info: DetectedProjectInfo): List<Issue> {
        val issues = mutableListOf<Issue>()
        if (info.usesViewBinding) {
            issues += Issue(
                Severity.BLOCK,
                "VIEW_BINDING_UNSUPPORTED",
                "ViewBinding (viewBinding = true) is not supported by the offline builder because *Binding classes cannot be generated on-device. Use findViewById or Jetpack Compose."
            )
        }
        if (info.usesDataBinding) {
            issues += Issue(
                Severity.BLOCK,
                "DATA_BINDING_UNSUPPORTED",
                "DataBinding (dataBinding = true) is not supported by the offline builder because generated binding classes require kapt/AGP codegen."
            )
        }
        if (info.usesParcelize) {
            issues += Issue(
                Severity.BLOCK,
                "PARCELIZE_UNSUPPORTED",
                "kotlin-parcelize plugin is not bundled in the offline compiler. Implement Parcelable manually or build on a computer."
            )
        }
        if (info.usesKotlinSerialization) {
            issues += Issue(
                Severity.BLOCK,
                "KOTLIN_SERIALIZATION_UNSUPPORTED",
                "kotlinx.serialization compiler plugin is not bundled in the offline compiler; @Serializable codegen will not run."
            )
        }
        if (info.usesSafeArgs) {
            issues += Issue(
                Severity.BLOCK,
                "SAFE_ARGS_UNSUPPORTED",
                "Navigation Safe Args plugin is not supported offline because *Directions / *Args classes are not generated."
            )
        }
        if (info.usesCoreLibraryDesugaring) {
            issues += Issue(
                Severity.WARN,
                "CORE_LIBRARY_DESUGARING_UNSUPPORTED",
                "Core library desugaring is enabled, but the offline D8 compiler runs without desugar_jdk_libs. Java 9+ APIs (List.of, String.isBlank, etc.) may crash on older Android versions."
            )
        }
        if (info.usesMultidex) {
            val minSdk = info.minSdk ?: 24
            if (minSdk >= 21) {
                issues += Issue(
                    Severity.WARN,
                    "MULTIDEX_NOT_NEEDED_MIN_SDK_21",
                    "Multidex is enabled, but minSdk is $minSdk (Android 5.0+ has native multidex). androidx.multidex is automatically skipped."
                )
            } else {
                issues += Issue(
                    Severity.WARN,
                    "MULTIDEX_LEGACY_MIN_SDK",
                    "Multidex is enabled with minSdk $minSdk (< 21), which requires androidx.multidex support on pre-Lollipop devices."
                )
            }
        }
        return issues
    }

    // ---- everything ----------------------------------------------------------------------------

    fun runAll(
        info: DetectedProjectInfo,
        versionSubstitutions: List<String>,
        missingKnownUnbundled: List<String>,
        resolvedCoordinates: List<String>,
        unsupportedPlugins: List<String> = emptyList(),
        resolverSummary: String = ""
    ): List<Issue> =
        checkResolution(unsupportedPlugins, resolverSummary) +
            checkUnbundledLibraries(missingKnownUnbundled) +
            checkAnnotationProcessing(info) +
            checkUnsupportedFeatures(info) +
            checkVersionSubstitutions(versionSubstitutions) +
            checkFlavorsAndTasks(info) +
            checkComposeCompatibility(info.usesCompose, info.kotlinPluginVersion, resolvedCoordinates)

    fun formatBlockMessage(issues: List<Issue>): String =
        issues.filter { it.severity == Severity.BLOCK }.joinToString("\n") { "• ${it.message}" }
}
