package com.example.engine.gradle

import android.util.Xml
import com.example.model.DetectedProjectInfo
import org.xmlpull.v1.XmlPullParser
import java.io.File
import java.io.StringReader

class OfflineDependencyResolver {

    data class OfflineResolutionResult(
        val isResolved: Boolean,
        val resolvedDependencies: List<String>,
        val missingDependencies: List<String>,
        val unsupportedPlugins: List<String>,
        val summary: String,
        val versionSubstitutions: List<String> = emptyList(),
        val missingKnownUnbundled: List<String> = emptyList(),
        val ignoredDependencies: List<String> = emptyList(),
        val substitutionReasons: List<String> = emptyList()
    )

    companion object {
        private val UNSUPPORTED_OFFLINE_PLUGINS = setOf(
            "com.google.firebase.crashlytics",
            "com.google.firebase.firebase-perf",
            "com.google.android.libraries.mapsplatform.secrets-gradle-plugin"
        )

        private val UNBUNDLED_LIBRARY_FAMILIES = listOf(
            "com.google.android.material:" to "Material Components",
            "com.google.firebase:" to "Firebase",
            "com.google.android.gms:" to "Google Play Services",
            "com.google.ads:" to "Google Ads",
            "androidx.camera:" to "CameraX",
            "com.github.bumptech.glide:" to "Glide",
            "com.google.dagger:hilt-" to "Hilt"
        )

        private fun isRedundantMultidexOnNativeArt(coord: String, minSdk: Int): Boolean {
            if (minSdk < 21) return false
            val clean = coord.trim().removePrefix("platform(").trim('"', '\'', ')', ' ')
            return clean.startsWith("androidx.multidex:multidex:") ||
                clean == "androidx.multidex:multidex" ||
                clean.startsWith("androidx.multidex:multidex-instrumentation:") ||
                clean == "androidx.multidex:multidex-instrumentation" ||
                clean.startsWith("com.android.support:multidex:") ||
                clean == "com.android.support:multidex"
        }

        fun findUnbundledLibraryHints(coordinates: Collection<String>): List<String> {
            val hits = linkedSetOf<String>()
            coordinates.forEach { raw ->
                val clean = raw.trim().removePrefix("platform(").trim('"', '\'', ')', ' ')
                val matched = UNBUNDLED_LIBRARY_FAMILIES.firstOrNull { (prefix, _) ->
                    clean.startsWith(prefix)
                }
                if (matched != null) {
                    hits.add("${matched.second} ($clean)")
                }
            }
            return hits.toList()
        }

        private val STRICT_SINGLE_VERSION_REGEX = Regex("""^\[([^\[\],()\s]+)\]$""")

        internal data class ParsedVersionSpec(
            val raw: String,
            val version: String,
            val isStrict: Boolean
        )

        internal fun parseVersionSpec(rawVersion: String?): ParsedVersionSpec? {
            val trimmed = rawVersion?.trim().orEmpty()
            if (trimmed.isEmpty()) return null
            val strictMatch = STRICT_SINGLE_VERSION_REGEX.matchEntire(trimmed)
            return if (strictMatch != null) {
                ParsedVersionSpec(raw = trimmed, version = strictMatch.groupValues[1].trim(), isStrict = true)
            } else {
                ParsedVersionSpec(raw = trimmed, version = trimmed, isStrict = false)
            }
        }

        /**
         * Returns a shared family key for tightly-coupled library suites whose artifacts must stay
         * on one exact version (never mixed across versions inside the same build).
         */
        internal fun familyKeyOf(group: String, artifact: String): String? {
            return when {
                group == "com.google.android.gms" &&
                    (artifact == "play-services-ads" ||
                        artifact == "play-services-ads-lite" ||
                        artifact == "play-services-ads-base" ||
                        artifact == "play-services-ads-api") -> "gms-play-services-ads"
                group == "androidx.compose.runtime" ||
                    group == "androidx.compose.ui" ||
                    group == "androidx.compose.foundation" ||
                    group == "androidx.compose.animation" ||
                    group == "androidx.compose.material" -> "androidx-compose-core"
                else -> null
            }
        }

        private fun majorVersionOf(version: String): Int? =
            version.trim().substringBefore('-').substringBefore('+').substringBefore('.').toIntOrNull()

        /**
         * Only allows substituting a missing requested version with a bundled version for
         * non-strict AndroidX (matching major / BOM) or Kotlin stdlib artifacts.
         * Never substitutes strict `[x.y.z]` pins or Play Services / Firebase / third-party libs.
         */
        internal fun substitutionEligibility(
            group: String,
            artifact: String,
            requestedSpec: ParsedVersionSpec,
            bundledVersion: String
        ): Pair<Boolean, String> {
            if (requestedSpec.isStrict) {
                return false to "strict/pinned version ${requestedSpec.raw} must not be substituted"
            }
            if (requestedSpec.version == bundledVersion) {
                return true to "exact version match"
            }
            val isKotlinStdlib = group == "org.jetbrains.kotlin" && artifact.startsWith("kotlin-stdlib")
            val isKotlinCoroutines = group == "org.jetbrains.kotlinx" && artifact.startsWith("kotlinx-coroutines-")
            val isAndroidx = group.startsWith("androidx.")
            if (!isAndroidx && !isKotlinStdlib && !isKotlinCoroutines) {
                return false to "non-androidx dependency ($group:$artifact) must keep requested version ${requestedSpec.version}"
            }
            if (isKotlinStdlib) {
                val cmp = compareVersionsAsc(bundledVersion, requestedSpec.version)
                return if (cmp >= 0) {
                    true to "compatible kotlin-stdlib upgrade to bundled $bundledVersion"
                } else {
                    false to "refused kotlin-stdlib downgrade from ${requestedSpec.version} to bundled $bundledVersion"
                }
            }
            if (isKotlinCoroutines) {
                val reqMajor = majorVersionOf(requestedSpec.version)
                val bunMajor = majorVersionOf(bundledVersion)
                val cmp = compareVersionsAsc(bundledVersion, requestedSpec.version)
                return if (reqMajor != null && bunMajor != null && reqMajor == bunMajor && cmp >= 0) {
                    true to "compatible kotlinx-coroutines major $bunMajor upgrade to bundled $bundledVersion"
                } else {
                    false to "refused kotlinx-coroutines change from ${requestedSpec.version} to bundled $bundledVersion"
                }
            }
            val reqMajor = majorVersionOf(requestedSpec.version)
            val bunMajor = majorVersionOf(bundledVersion)
            val cmp = compareVersionsAsc(bundledVersion, requestedSpec.version)
            val isBom = artifact.endsWith("-bom") || (reqMajor != null && reqMajor >= 2000) || (bunMajor != null && bunMajor >= 2000)
            if (isBom) {
                return if (cmp >= 0) {
                    true to "bundled AndroidX BOM $bundledVersion replaces ${requestedSpec.version}"
                } else {
                    false to "refused BOM downgrade from ${requestedSpec.version} to bundled $bundledVersion"
                }
            }
            if (reqMajor == null || bunMajor == null || reqMajor != bunMajor) {
                return false to "incompatible major version (requested ${requestedSpec.version}, bundled $bundledVersion)"
            }
            return if (cmp >= 0) {
                true to "compatible bundled AndroidX major $bunMajor upgrade ($bundledVersion replaces ${requestedSpec.version})"
            } else {
                false to "refused downgrade from ${requestedSpec.version} to bundled $bundledVersion"
            }
        }

        internal fun compareVersionsAsc(v1: String, v2: String): Int {
            val p1 = v1.split('.', '-', '_')
            val p2 = v2.split('.', '-', '_')
            val max = maxOf(p1.size, p2.size)
            for (i in 0 until max) {
                val s1 = p1.getOrNull(i) ?: "0"
                val s2 = p2.getOrNull(i) ?: "0"
                val n1 = s1.toIntOrNull()
                val n2 = s2.toIntOrNull()
                val cmp = if (n1 != null && n2 != null) n1.compareTo(n2) else s1.compareTo(s2)
                if (cmp != 0) return cmp
            }
            return 0
        }

        internal fun isListenableFuture1Coord(group: String, artifact: String, version: String?): Boolean {
            if (group != "com.google.guava" || artifact != "listenablefuture") return false
            return version == null || version.startsWith("1.")
        }
    }

    fun verifyOfflineDependencies(
        projectInfo: DetectedProjectInfo,
        m2RepositoryDir: File?
    ): OfflineResolutionResult {
        val unsupported = projectInfo.appliedPlugins.filter { it in UNSUPPORTED_OFFLINE_PLUGINS }
        if (unsupported.isNotEmpty()) {
            return OfflineResolutionResult(
                isResolved = false,
                resolvedDependencies = emptyList(),
                missingDependencies = emptyList(),
                unsupportedPlugins = unsupported,
                summary = "Unsupported offline Gradle plugin(s): ${unsupported.joinToString(", ")}"
            )
        }

        if (m2RepositoryDir == null || !m2RepositoryDir.isDirectory) {
            return OfflineResolutionResult(
                isResolved = false,
                resolvedDependencies = emptyList(),
                missingDependencies = projectInfo.declaredDependencies.ifEmpty {
                    listOf("com.android.tools.build:gradle")
                },
                unsupportedPlugins = emptyList(),
                summary = "Offline Maven repository (m2repository) is not installed."
            )
        }

        val resolvedByGa = linkedMapOf<String, String>()
        val missing = linkedSetOf<String>()
        val missingByGa = linkedMapOf<String, String>()
        val substitutions = linkedSetOf<String>()
        val substitutionReasons = linkedSetOf<String>()
        val ignored = linkedSetOf<String>()
        val visited = mutableSetOf<String>()
        val highestRequestedByGa = mutableMapOf<String, ParsedVersionSpec>()
        val strictPinnedGa = mutableSetOf<String>()
        val queue = ArrayDeque<String>()
        val familyLockedVersions = mutableMapOf<String, String>()
        val effectiveMinSdk = projectInfo.minSdk ?: 24
        var hasGuava = false

        projectInfo.agpVersion?.let { agpVer ->
            queue.add("com.android.tools.build:gradle:$agpVer")
        }
        projectInfo.pluginVersions.forEach { (pluginId, version) ->
            queue.add("$pluginId:$pluginId.gradle.plugin:$version")
        }
        projectInfo.declaredDependencies.forEach { dep ->
            if (isRedundantMultidexOnNativeArt(dep, effectiveMinSdk)) {
                ignored.add("$dep (ignored: native multidex built into Android API 21+, minSdk=$effectiveMinSdk)")
            } else {
                queue.add(dep)
                val p = dep.split(":")
                if (p.size >= 2 && p[0] == "com.google.guava" && p[1] == "guava") {
                    hasGuava = true
                }
                if (p.size >= 3) {
                    val spec = parseVersionSpec(p[2])
                    val fk = familyKeyOf(p[0], p[1])
                    if (spec != null && fk != null && !p[0].startsWith("androidx.")) {
                        familyLockedVersions.putIfAbsent(fk, spec.version)
                    }
                    if (spec != null && spec.isStrict) {
                        strictPinnedGa.add("${p[0]}:${p[1]}")
                    }
                }
            }
        }

        while (queue.isNotEmpty() && visited.size < 1000) {
            val coord = queue.removeFirst()
            if (!visited.add(coord)) continue
            if (isRedundantMultidexOnNativeArt(coord, effectiveMinSdk)) {
                ignored.add("$coord (ignored: native multidex built into Android API 21+, minSdk=$effectiveMinSdk)")
                continue
            }

            val parts = coord.split(":")
            if (parts.size < 2) continue
            val group = parts[0]
            val artifact = parts[1]
            val ga = "$group:$artifact"
            val rawSpec = if (parts.size >= 3) parseVersionSpec(parts[2]) else null
            if (group == "com.google.guava" && artifact == "guava") {
                hasGuava = true
            }
            if (hasGuava && isListenableFuture1Coord(group, artifact, rawSpec?.version)) {
                ignored.add("$coord (excluded: com.google.guava:guava already provides ListenableFuture)")
                resolvedByGa.remove("com.google.guava:listenablefuture")
                missingByGa.remove("com.google.guava:listenablefuture")
                continue
            }
            val familyKey = familyKeyOf(group, artifact)
            val lockedFamilyVer = familyKey?.let { familyLockedVersions[it] }
            if (rawSpec != null && lockedFamilyVer == null) {
                val prev = highestRequestedByGa[ga]
                if (rawSpec.isStrict) {
                    strictPinnedGa.add(ga)
                    highestRequestedByGa[ga] = rawSpec
                } else if (ga !in strictPinnedGa && (prev == null || compareVersionsAsc(rawSpec.version, prev.version) > 0)) {
                    highestRequestedByGa[ga] = rawSpec
                }
            }
            val existingVer = resolvedByGa[ga]
            val effectiveSpec = when {
                lockedFamilyVer != null -> ParsedVersionSpec(
                    raw = rawSpec?.raw ?: lockedFamilyVer,
                    version = lockedFamilyVer,
                    isStrict = rawSpec?.isStrict == true || !group.startsWith("androidx.")
                )
                else -> highestRequestedByGa[ga] ?: rawSpec
            }
            if (existingVer != null) {
                val shouldUpgrade = effectiveSpec != null &&
                    lockedFamilyVer == null &&
                    compareVersionsAsc(effectiveSpec.version, existingVer) > 0
                if (!shouldUpgrade) continue
                ignored.add("$ga:$existingVer (replaced by higher version ${effectiveSpec.version} via Gradle conflict resolution)")
            }

            val exactDir = if (effectiveSpec != null) {
                File(m2RepositoryDir, "${group.replace('.', '/')}/$artifact/${effectiveSpec.version}").takeIf {
                    inspectArtifactDir(it).isComplete
                }
            } else null

            val candidateDir = exactDir ?: findAnyVersionDir(m2RepositoryDir, group, artifact)
            val versionDir = when {
                exactDir != null -> exactDir
                candidateDir != null && effectiveSpec == null -> candidateDir
                candidateDir != null && effectiveSpec != null -> {
                    val (allowed, reason) = substitutionEligibility(group, artifact, effectiveSpec, candidateDir.name)
                    if (allowed) {
                        substitutions.add("$group:$artifact: requested ${effectiveSpec.raw} -> using bundled ${candidateDir.name}")
                        substitutionReasons.add("$group:$artifact: ${effectiveSpec.raw} -> ${candidateDir.name} ($reason)")
                        candidateDir
                    } else {
                        substitutionReasons.add("$group:$artifact: refused substitution ${effectiveSpec.raw} -> ${candidateDir.name} ($reason)")
                        null
                    }
                }
                else -> null
            }

            if (versionDir != null) {
                val ver = versionDir.name
                if (familyKey != null) {
                    familyLockedVersions.putIfAbsent(familyKey, ver)
                }
                val status = inspectArtifactDir(versionDir)
                resolvedByGa[ga] = ver
                missingByGa.remove(ga)
                val transDeps = status.moduleFile?.let { parseModuleAndroidDependencies(it) }.orEmpty()
                    .ifEmpty { status.pomFile?.let { parsePomCompileRuntimeDeps(it, group, ver) }.orEmpty() }
                transDeps.forEach { trans ->
                    if (trans !in visited) queue.add(trans)
                }
            } else {
                val missingCoord = when {
                    effectiveSpec != null -> "$group:$artifact:${effectiveSpec.version}"
                    parts.size == 2 -> "$coord (version unspecified / not cached)"
                    else -> coord
                }
                if (existingVer != null) {
                    resolvedByGa.remove(ga)
                }
                missingByGa[ga] = missingCoord
            }
        }
        val resolved = resolvedByGa.entries.map { "${it.key}:${it.value}" }.toCollection(linkedSetOf())
        missing.addAll(missingByGa.values)

        val unbundledHints = findUnbundledLibraryHints(missing)
        val isResolved = missing.isEmpty()
        val subNote = if (substitutions.isNotEmpty()) {
            " (${substitutions.size} version substitution(s))"
        } else ""
        val unbundledNote = if (unbundledHints.isNotEmpty()) {
            " Unbundled: ${unbundledHints.take(5).joinToString(", ")}."
        } else ""
        val summary = if (isResolved) {
            "Verified ${resolved.size} offline Maven artifact(s) including transitive POM dependencies$subNote."
        } else {
            val preview = missing.take(10).joinToString(", ")
            val more = if (missing.size > 10) " (+${missing.size - 10} more)" else ""
            "Missing ${missing.size} artifact(s) not found in bundled offline m2repository: $preview$more$subNote.$unbundledNote"
        }

        return OfflineResolutionResult(
            isResolved = isResolved,
            resolvedDependencies = resolved.toList(),
            missingDependencies = missing.toList(),
            unsupportedPlugins = emptyList(),
            summary = summary,
            versionSubstitutions = substitutions.toList(),
            missingKnownUnbundled = unbundledHints,
            ignoredDependencies = ignored.toList(),
            substitutionReasons = substitutionReasons.toList()
        )
    }

    /**
     * Generates a strict offline init script that redirects pluginManagement,
     * dependencyResolutionManagement, buildscript, and project repositories to the
     * local m2repository without breaking plugin DSL resolution.
     */
    fun writeOfflineInitScript(
        initScriptFile: File,
        m2RepositoryDir: File,
        aapt2Executable: File?
    ): File {
        val repoUri = m2RepositoryDir.toURI().toString()
        val script = buildString {
            appendLine("gradle.settingsEvaluated { settings ->")
            appendLine("    settings.pluginManagement {")
            appendLine("        repositories {")
            appendLine("            clear()")
            appendLine("            maven { url = uri(\"$repoUri\") }")
            appendLine("        }")
            appendLine("    }")
            appendLine("    settings.dependencyResolutionManagement {")
            appendLine("        repositories {")
            appendLine("            clear()")
            appendLine("            maven { url = uri(\"$repoUri\") }")
            appendLine("        }")
            appendLine("    }")
            appendLine("}")
            appendLine("gradle.projectsLoaded {")
            appendLine("    rootProject.allprojects { proj ->")
            appendLine("        proj.buildscript.repositories {")
            appendLine("            clear()")
            appendLine("            maven { url = uri(\"$repoUri\") }")
            appendLine("        }")
            if (aapt2Executable != null) {
                appendLine("        proj.extensions.extraProperties.set(\"android.aapt2FromMavenOverride\", \"${aapt2Executable.absolutePath}\")")
            }
            appendLine("    }")
            appendLine("}")
        }
        initScriptFile.parentFile?.mkdirs()
        initScriptFile.writeText(script, Charsets.UTF_8)
        return initScriptFile
    }

    private data class ArtifactDirInspection(
        val isComplete: Boolean,
        val pomFile: File?,
        val moduleFile: File?
    )

    private fun inspectArtifactDir(dir: File): ArtifactDirInspection {
        if (!dir.isDirectory) return ArtifactDirInspection(false, null, null)
        val files = dir.listFiles().orEmpty()
        val pom = files.firstOrNull { it.extension == "pom" }
        val mod = files.firstOrNull { it.extension == "module" }
        val hasDescriptor = pom != null || mod != null
        val isPomPackaging = pom?.let { isPomOnlyPackaging(it) } == true
        val hasModuleRedirect = mod != null && hasModuleAvailableAtRedirect(mod)
        val hasBinary = isPomPackaging || hasModuleRedirect || files.any {
            (it.extension == "jar" || it.extension == "aar") &&
                !it.name.endsWith("-sources.jar") &&
                !it.name.endsWith("-javadoc.jar")
        }
        return ArtifactDirInspection(hasDescriptor && hasBinary, pom, mod)
    }

    private fun isPomOnlyPackaging(pomFile: File): Boolean {
        if (pomFile.name.contains(".gradle.plugin-")) return true
        return runCatching {
            pomFile.readText(Charsets.UTF_8).contains("<packaging>pom</packaging>")
        }.getOrDefault(false)
    }

    private fun findAnyVersionDir(m2Root: File, group: String, artifact: String): File? {
        val dir = File(m2Root, "${group.replace('.', '/')}/$artifact")
        if (!dir.isDirectory) return null
        return dir.listFiles()
            ?.sortedWith { a, b -> compareVersionsDesc(a.name, b.name) }
            ?.firstOrNull { verDir ->
                inspectArtifactDir(verDir).isComplete
            }
    }

    private fun compareVersionsDesc(v1: String, v2: String): Int {
        val p1 = v1.split('.', '-', '_')
        val p2 = v2.split('.', '-', '_')
        val max = maxOf(p1.size, p2.size)
        for (i in 0 until max) {
            val s1 = p1.getOrNull(i) ?: "0"
            val s2 = p2.getOrNull(i) ?: "0"
            val n1 = s1.toIntOrNull()
            val n2 = s2.toIntOrNull()
            val cmp = if (n1 != null && n2 != null) {
                n2.compareTo(n1)
            } else {
                s2.compareTo(s1)
            }
            if (cmp != 0) return cmp
        }
        return 0
    }

    private fun parsePomCompileRuntimeDeps(
        pomFile: File,
        projectGroup: String,
        projectVersion: String
    ): List<String> {
        return runCatching {
            val xml = pomFile.readText(Charsets.UTF_8)
            OnlineMavenFetcher.parsePomMetadata(xml, projectGroup, projectVersion).compileDeps
        }.getOrDefault(emptyList())
    }

    private fun resolveProps(raw: String?, props: Map<String, String>): String? {
        var value = raw ?: return null
        val pattern = Regex("""\$\{([^}]+)\}""")
        value = pattern.replace(value) { match ->
            props[match.groupValues[1]] ?: match.value
        }
        return value
    }

    data class AarPackageResource(
        val packageName: String?,
        val resDir: File,
        val manifestFile: File? = null
    )

    data class InProcessDependencyBundle(
        val isResolved: Boolean,
        val resolvedCoordinates: List<String>,
        val missingCoordinates: List<String>,
        val unsupportedPlugins: List<String>,
        val classpathJars: List<File>,
        val aarResources: List<AarPackageResource>,
        val aarAssetDirs: List<File>,
        val aarJniDirs: List<File>,
        val summary: String,
        val versionSubstitutions: List<String> = emptyList(),
        val missingKnownUnbundled: List<String> = emptyList(),
        /** AAR consumer rules (`proguard.txt`) from every extracted AAR; fed to R8. */
        val aarProguardFiles: List<File> = emptyList(),
        /** Extracted AAR AndroidManifest.xml files (including manifest-only AARs without res/) for merging. */
        val aarManifestFiles: List<File> = emptyList(),
        /** Dependencies intentionally skipped (e.g. androidx.multidex on minSdk >= 21). */
        val ignoredDependencies: List<String> = emptyList(),
        /** Human-readable reasons for every allowed or refused version substitution. */
        val substitutionReasons: List<String> = emptyList()
    )

    fun resolveForInProcessBuild(
        projectInfo: DetectedProjectInfo,
        m2RepositoryDir: File?,
        projectRootDir: File,
        aarExtractDir: File,
        extraM2Dirs: List<File> = emptyList()
    ): InProcessDependencyBundle {
        return try {
            resolveForInProcessBuildInternal(projectInfo, m2RepositoryDir, projectRootDir, aarExtractDir, extraM2Dirs)
        } catch (t: Throwable) {
            val msg = if (t is OutOfMemoryError) {
                val rt = Runtime.getRuntime()
                val usedMb = (rt.totalMemory() - rt.freeMemory()) / (1024L * 1024L)
                val maxMb = rt.maxMemory() / (1024L * 1024L)
                "Out of memory while resolving offline dependencies (heap ${usedMb} MB / ${maxMb} MB)."
            } else {
                "Dependency resolution error: ${t.message ?: t::class.java.simpleName}"
            }
            InProcessDependencyBundle(
                isResolved = false,
                resolvedCoordinates = emptyList(),
                missingCoordinates = emptyList(),
                unsupportedPlugins = emptyList(),
                classpathJars = emptyList(),
                aarResources = emptyList(),
                aarAssetDirs = emptyList(),
                aarJniDirs = emptyList(),
                summary = msg
            )
        }
    }

    private fun resolveForInProcessBuildInternal(
        projectInfo: DetectedProjectInfo,
        m2RepositoryDir: File?,
        projectRootDir: File,
        aarExtractDir: File,
        extraM2Dirs: List<File> = emptyList()
    ): InProcessDependencyBundle {
        val inProcessBlockingPlugins = setOf(
            "com.google.firebase.crashlytics",
            "com.google.firebase.firebase-perf"
        )
        val unsupported = projectInfo.appliedPlugins.filter { it in inProcessBlockingPlugins }
        if (unsupported.isNotEmpty()) {
            return InProcessDependencyBundle(
                isResolved = false,
                resolvedCoordinates = emptyList(),
                missingCoordinates = emptyList(),
                unsupportedPlugins = unsupported,
                classpathJars = emptyList(),
                aarResources = emptyList(),
                aarAssetDirs = emptyList(),
                aarJniDirs = emptyList(),
                summary = "Unsupported offline Gradle plugin(s): ${unsupported.joinToString(", ")}"
            )
        }

        val classpathJars = linkedSetOf<File>()
        val aarResources = mutableListOf<AarPackageResource>()
        val aarAssetDirs = mutableListOf<File>()
        val aarJniDirs = mutableListOf<File>()
        val aarProguardFiles = linkedSetOf<File>()
        val aarManifestFiles = linkedSetOf<File>()
        val ignoredDependencies = linkedSetOf<String>()
        val effectiveMinSdk = projectInfo.minSdk ?: 24

        val appModuleDir = projectInfo.appModuleName?.let { File(projectRootDir, it) } ?: File(projectRootDir, "app")
        val libsDirs = buildList {
            add(File(appModuleDir, "libs"))
            projectInfo.modules.forEach { mod ->
                val rel = mod.removePrefix(":").replace(':', File.separatorChar)
                if (rel.isNotBlank()) add(File(projectRootDir, "$rel/libs"))
            }
            add(File(projectRootDir, "libs"))
        }.filter { it.isDirectory }.distinctBy { it.canonicalPath }

        libsDirs.forEach { libsDir ->
            libsDir.listFiles().orEmpty().sortedBy { it.name }.forEach { lib ->
                when {
                    lib.isFile && lib.extension.equals("jar", ignoreCase = true) -> classpathJars.add(lib)
                    lib.isFile && lib.extension.equals("aar", ignoreCase = true) -> {
                        val safeName = "local_${libsDir.parentFile?.name ?: "mod"}_${lib.nameWithoutExtension}"
                            .replace(Regex("[^A-Za-z0-9._-]"), "_")
                        extractAarToDir(lib, File(aarExtractDir, safeName))?.let { info ->
                            classpathJars.addAll(info.jars)
                            info.resource?.let { aarResources.add(it) }
                            info.assetsDir?.let { aarAssetDirs.add(it) }
                            info.jniDir?.let { aarJniDirs.add(it) }
                            info.proguardFile?.let { aarProguardFiles.add(it) }
                            info.manifestFile?.let { aarManifestFiles.add(it) }
                        }
                    }
                }
            }
        }

        val repoDirs = (listOfNotNull(m2RepositoryDir) + extraM2Dirs)
            .filter { it.isDirectory }
            .distinctBy { it.canonicalPath }

        if (repoDirs.isEmpty()) {
            return InProcessDependencyBundle(
                isResolved = projectInfo.declaredDependencies.isEmpty() && projectInfo.kotlinFileCount == 0,
                resolvedCoordinates = emptyList(),
                missingCoordinates = projectInfo.declaredDependencies,
                unsupportedPlugins = emptyList(),
                classpathJars = classpathJars.toList(),
                aarResources = aarResources,
                aarAssetDirs = aarAssetDirs,
                aarJniDirs = aarJniDirs,
                summary = "Offline Maven repository (m2repository) is not installed.",
                aarProguardFiles = aarProguardFiles.toList(),
                aarManifestFiles = aarManifestFiles.toList(),
                ignoredDependencies = ignoredDependencies.toList(),
                missingKnownUnbundled = findUnbundledLibraryHints(projectInfo.declaredDependencies)
            )
        }

        val bomVersions = mutableMapOf<String, String>()
        val substitutions = linkedSetOf<String>()
        val substitutionReasons = linkedSetOf<String>()
        val familyLockedVersions = mutableMapOf<String, String>()
        val initialDeps = mutableListOf<String>()
        projectInfo.declaredDependencies
            .map { it.removePrefix("platform(").trim('"', '\'', ')', ' ') }
            .forEach { coord ->
                if (isRedundantMultidexOnNativeArt(coord, effectiveMinSdk)) {
                    ignoredDependencies.add("$coord (ignored: native multidex built into Android API 21+, minSdk=$effectiveMinSdk)")
                } else {
                    initialDeps.add(coord)
                    val p = coord.split(":")
                    if (p.size >= 3) {
                        val spec = parseVersionSpec(p[2])
                        val fk = familyKeyOf(p[0], p[1])
                        if (spec != null && fk != null && !p[0].startsWith("androidx.")) {
                            familyLockedVersions.putIfAbsent(fk, spec.version)
                        }
                    }
                }
            }
        if (projectInfo.kotlinFileCount > 0 && initialDeps.none {
                it == "org.jetbrains.kotlin:kotlin-stdlib" || it.startsWith("org.jetbrains.kotlin:kotlin-stdlib:")
            }) {
            initialDeps.add("org.jetbrains.kotlin:kotlin-stdlib")
        }
        initialDeps.forEach { coord ->
            val parts = coord.split(":")
            if (parts.size >= 2) {
                val rawSpec = if (parts.size >= 3) parseVersionSpec(parts[2]) else null
                val exactDir = if (rawSpec != null) {
                    repoDirs.firstNotNullOfOrNull { root ->
                        File(root, "${parts[0].replace('.', '/')}/${parts[1]}/${rawSpec.version}").takeIf { it.isDirectory }
                    }
                } else null
                val candidateDir = exactDir ?: repoDirs.firstNotNullOfOrNull { root ->
                    findAnyVersionDir(root, parts[0], parts[1])
                }
                val verDir = when {
                    exactDir != null -> exactDir
                    candidateDir != null && rawSpec == null -> candidateDir
                    candidateDir != null && rawSpec != null -> {
                        val (allowed, reason) = substitutionEligibility(parts[0], parts[1], rawSpec, candidateDir.name)
                        if (allowed) {
                            substitutions.add("${parts[0]}:${parts[1]}: requested ${rawSpec.raw} -> using bundled ${candidateDir.name}")
                            substitutionReasons.add("${parts[0]}:${parts[1]}: ${rawSpec.raw} -> ${candidateDir.name} ($reason)")
                            candidateDir
                        } else {
                            substitutionReasons.add("${parts[0]}:${parts[1]}: refused substitution ${rawSpec.raw} -> ${candidateDir.name} ($reason)")
                            null
                        }
                    }
                    else -> null
                }
                val pom = verDir?.listFiles()?.firstOrNull { it.extension == "pom" }
                val isBom = pom != null && runCatching {
                    pom.readText(Charsets.UTF_8).contains("<packaging>pom</packaging>")
                }.getOrDefault(false)
                if (pom != null && isBom) {
                    parseBomManagedVersions(pom).forEach { (ga, v) -> bomVersions.putIfAbsent(ga, v) }
                }
            }
        }

        data class ResolvedArtifactAssets(
            val version: String,
            val jars: List<File>,
            val aarResource: AarPackageResource?,
            val assetsDir: File?,
            val jniDir: File?,
            val proguardFile: File?,
            val manifestFile: File?
        )

        val resolvedAssetsByGa = linkedMapOf<String, ResolvedArtifactAssets>()
        val missingByGa = linkedMapOf<String, String>()
        val highestRequestedByGa = mutableMapOf<String, ParsedVersionSpec>()
        val strictPinnedGa = mutableSetOf<String>()
        val visited = mutableSetOf<String>()
        val queue = ArrayDeque<String>()
        var hasGuava = false
        initialDeps.forEach { coord ->
            val parts = coord.split(":")
            if (parts.size >= 2 && parts[0] == "com.google.guava" && parts[1] == "guava") {
                hasGuava = true
            }
            if (parts.size >= 3) {
                val spec = parseVersionSpec(parts[2])
                if (spec != null && spec.isStrict) {
                    strictPinnedGa.add("${parts[0]}:${parts[1]}")
                }
            }
            val normalized = if (parts.size == 2 && "${parts[0]}:${parts[1]}" in bomVersions) {
                "${parts[0]}:${parts[1]}:${bomVersions["${parts[0]}:${parts[1]}"]}"
            } else {
                coord
            }
            queue.add(normalized)
        }

        while (queue.isNotEmpty() && visited.size < 1000) {
            val coord = queue.removeFirst()
            if (!visited.add(coord)) continue
            if (isRedundantMultidexOnNativeArt(coord, effectiveMinSdk)) {
                ignoredDependencies.add("$coord (ignored: native multidex built into Android API 21+, minSdk=$effectiveMinSdk)")
                continue
            }
            val parts = coord.split(":")
            if (parts.size < 2) continue
            val group = parts[0]
            val artifact = parts[1]
            val ga = "$group:$artifact"
            val rawSpec = if (parts.size >= 3) parseVersionSpec(parts[2]) else null
            if (group == "com.google.guava" && artifact == "guava") {
                hasGuava = true
                resolvedAssetsByGa.remove("com.google.guava:listenablefuture")?.let { old ->
                    if (old.version.startsWith("1.")) {
                        ignoredDependencies.add("com.google.guava:listenablefuture:${old.version} (excluded: com.google.guava:guava already provides ListenableFuture)")
                    } else {
                        resolvedAssetsByGa["com.google.guava:listenablefuture"] = old
                    }
                }
            }
            if (hasGuava && isListenableFuture1Coord(group, artifact, rawSpec?.version)) {
                ignoredDependencies.add("$coord (excluded: com.google.guava:guava already provides ListenableFuture)")
                resolvedAssetsByGa.remove("com.google.guava:listenablefuture")
                missingByGa.remove("com.google.guava:listenablefuture")
                continue
            }

            val familyKey = familyKeyOf(group, artifact)
            val lockedFamilyVer = familyKey?.let { familyLockedVersions[it] }
            if (rawSpec != null && lockedFamilyVer == null) {
                val prev = highestRequestedByGa[ga]
                if (rawSpec.isStrict) {
                    strictPinnedGa.add(ga)
                    highestRequestedByGa[ga] = rawSpec
                } else if (ga !in strictPinnedGa && (prev == null || compareVersionsAsc(rawSpec.version, prev.version) > 0)) {
                    highestRequestedByGa[ga] = rawSpec
                }
            }
            val existing = resolvedAssetsByGa[ga]
            val effectiveSpec = when {
                lockedFamilyVer != null -> ParsedVersionSpec(
                    raw = rawSpec?.raw ?: lockedFamilyVer,
                    version = lockedFamilyVer,
                    isStrict = rawSpec?.isStrict == true || !group.startsWith("androidx.")
                )
                else -> highestRequestedByGa[ga] ?: rawSpec
            }
            if (existing != null) {
                val shouldUpgrade = effectiveSpec != null &&
                    lockedFamilyVer == null &&
                    compareVersionsAsc(effectiveSpec.version, existing.version) > 0
                if (!shouldUpgrade) continue
                ignoredDependencies.add("$ga:${existing.version} (replaced by higher version ${effectiveSpec.version} via Gradle conflict resolution)")
            }

            val exactDir = if (effectiveSpec != null) {
                repoDirs.firstNotNullOfOrNull { root ->
                    File(root, "${group.replace('.', '/')}/$artifact/${effectiveSpec.version}").takeIf {
                        inspectArtifactDir(it).isComplete
                    }
                }
            } else null
            val candidateDir = exactDir ?: repoDirs.firstNotNullOfOrNull { root ->
                findAnyVersionDir(root, group, artifact)
            }
            val versionDir = when {
                exactDir != null -> exactDir
                candidateDir != null && effectiveSpec == null -> candidateDir
                candidateDir != null && effectiveSpec != null -> {
                    val (allowed, reason) = substitutionEligibility(group, artifact, effectiveSpec, candidateDir.name)
                    if (allowed) {
                        substitutions.add("$group:$artifact: requested ${effectiveSpec.raw} -> using bundled ${candidateDir.name}")
                        substitutionReasons.add("$group:$artifact: ${effectiveSpec.raw} -> ${candidateDir.name} ($reason)")
                        candidateDir
                    } else {
                        substitutionReasons.add("$group:$artifact: refused substitution ${effectiveSpec.raw} -> ${candidateDir.name} ($reason)")
                        null
                    }
                }
                else -> null
            }

            if (versionDir == null) {
                if (existing != null) {
                    resolvedAssetsByGa.remove(ga)
                }
                missingByGa[ga] = if (effectiveSpec != null) "$group:$artifact:${effectiveSpec.version}" else coord
                continue
            }

            val ver = versionDir.name
            if (familyKey != null) {
                familyLockedVersions.putIfAbsent(familyKey, ver)
            }
            val files = versionDir.listFiles().orEmpty()
            val moduleFile = files.firstOrNull { it.extension == "module" }
            val pomFile = files.firstOrNull { it.extension == "pom" }
            val jarFile = files.firstOrNull { it.extension == "jar" && !it.name.endsWith("-sources.jar") && !it.name.endsWith("-javadoc.jar") }
            val aarFile = files.firstOrNull { it.extension == "aar" }

            val artifactJars = mutableListOf<File>()
            var artifactRes: AarPackageResource? = null
            var artifactAssets: File? = null
            var artifactJni: File? = null
            var artifactProguard: File? = null
            var artifactManifest: File? = null

            var handledBinary = false
            if (jarFile != null) {
                artifactJars.add(jarFile)
                handledBinary = true
            }
            if (aarFile != null) {
                val safeDirName = "${group}_${artifact}_$ver".replace(Regex("[^A-Za-z0-9._-]"), "_")
                val extracted = extractAarToDir(aarFile, File(aarExtractDir, safeDirName))
                if (extracted != null) {
                    artifactJars.addAll(extracted.jars)
                    artifactRes = extracted.resource
                    artifactAssets = extracted.assetsDir
                    artifactJni = extracted.jniDir
                    artifactProguard = extracted.proguardFile
                    artifactManifest = extracted.manifestFile
                    handledBinary = true
                }
            }

            val moduleDeps = moduleFile?.let { parseModuleAndroidDependencies(it) }.orEmpty()
            if (!handledBinary && moduleFile != null && hasModuleAvailableAtRedirect(moduleFile)) {
                handledBinary = true
            }
            if (!handledBinary && pomFile != null && isPomOnlyPackaging(pomFile)) {
                handledBinary = true
            }

            if (handledBinary) {
                resolvedAssetsByGa[ga] = ResolvedArtifactAssets(
                    version = ver,
                    jars = artifactJars,
                    aarResource = artifactRes,
                    assetsDir = artifactAssets,
                    jniDir = artifactJni,
                    proguardFile = artifactProguard,
                    manifestFile = artifactManifest
                )
                missingByGa.remove(ga)
                val transDeps = if (moduleDeps.isNotEmpty()) {
                    moduleDeps
                } else {
                    pomFile?.let { parsePomCompileRuntimeDeps(it, group, ver) }.orEmpty()
                }
                transDeps.forEach { trans ->
                    val tParts = trans.split(":")
                    val finalCoord = if (tParts.size == 2 && "${tParts[0]}:${tParts[1]}" in bomVersions) {
                        "${tParts[0]}:${tParts[1]}:${bomVersions["${tParts[0]}:${tParts[1]}"]}"
                    } else {
                        trans
                    }
                    if (finalCoord !in visited) queue.add(finalCoord)
                }
            } else {
                missingByGa[ga] = coord
            }
        }

        val resolved = linkedSetOf<String>()
        resolvedAssetsByGa.forEach { (ga, assets) ->
            resolved.add("$ga:${assets.version}")
            classpathJars.addAll(assets.jars)
            assets.aarResource?.let { aarResources.add(it) }
            assets.assetsDir?.let { aarAssetDirs.add(it) }
            assets.jniDir?.let { aarJniDirs.add(it) }
            assets.proguardFile?.let { aarProguardFiles.add(it) }
            assets.manifestFile?.let { aarManifestFiles.add(it) }
        }

        val dupScan = DuplicateClassScanner.scanAndFilter(classpathJars.toList())
        ignoredDependencies.addAll(dupScan.exclusionReasons)
        val filteredClasspath = dupScan.filteredJars

        val missing = missingByGa.values.toCollection(linkedSetOf())
        val unbundledHints = findUnbundledLibraryHints(missing)
        val ok = missing.isEmpty()
        val subNote = if (substitutions.isNotEmpty()) {
            " (${substitutions.size} version substitution(s))"
        } else ""
        val unbundledNote = if (unbundledHints.isNotEmpty()) {
            " Unbundled: ${unbundledHints.take(5).joinToString(", ")}."
        } else ""
        val summary = if (ok) {
            "Resolved ${resolved.size} offline artifact(s), ${filteredClasspath.size} JAR(s), ${aarResources.size} AAR resource package(s)$subNote."
        } else {
            val preview = missing.take(10).joinToString(", ")
            val more = if (missing.size > 10) " (+${missing.size - 10} more)" else ""
            "Missing ${missing.size} artifact(s) not found in bundled offline m2repository: $preview$more$subNote.$unbundledNote"
        }

        return InProcessDependencyBundle(
            isResolved = ok,
            resolvedCoordinates = resolved.toList(),
            missingCoordinates = missing.toList(),
            unsupportedPlugins = emptyList(),
            classpathJars = filteredClasspath,
            aarResources = aarResources,
            aarAssetDirs = aarAssetDirs,
            aarJniDirs = aarJniDirs,
            summary = summary,
            versionSubstitutions = substitutions.toList(),
            missingKnownUnbundled = unbundledHints,
            aarProguardFiles = aarProguardFiles.toList(),
            aarManifestFiles = aarManifestFiles.toList(),
            ignoredDependencies = ignoredDependencies.toList(),
            substitutionReasons = substitutionReasons.toList()
        )
    }

    private data class ExtractedAarContents(
        val jars: List<File>,
        val resource: AarPackageResource?,
        val assetsDir: File?,
        val jniDir: File?,
        val proguardFile: File? = null,
        val manifestFile: File? = null
    )

    private fun extractAarToDir(aarFile: File, destDir: File): ExtractedAarContents? {
        if (!aarFile.isFile) return null
        val doneMarker = File(destDir, ".extracted_ok")
        if (!doneMarker.isFile) {
            destDir.deleteRecursively()
            destDir.mkdirs()
            runCatching {
                java.util.zip.ZipFile(aarFile).use { zf ->
                    val destCanonical = destDir.canonicalPath + File.separator
                    val entries = zf.entries()
                    while (entries.hasMoreElements()) {
                        val entry = entries.nextElement()
                        if (entry.isDirectory) continue
                        val outFile = File(destDir, entry.name)
                        if (!outFile.canonicalPath.startsWith(destCanonical)) continue
                        outFile.parentFile?.mkdirs()
                        zf.getInputStream(entry).use { input ->
                            outFile.outputStream().use { output ->
                                input.copyTo(output, bufferSize = 16 * 1024)
                            }
                        }
                    }
                }
                doneMarker.writeText("ok")
            }.onFailure { err ->
                if (err is OutOfMemoryError) throw err
                destDir.deleteRecursively()
                return null
            }
        }

        val jars = buildList {
            File(destDir, "classes.jar").takeIf { it.isFile }?.let { add(it) }
            File(destDir, "libs").takeIf { it.isDirectory }?.listFiles()
                ?.filter { it.isFile && it.extension.equals("jar", ignoreCase = true) }
                ?.forEach { add(it) }
        }
        val manifestFile = File(destDir, "AndroidManifest.xml").takeIf { it.isFile }
        val pkgName = manifestFile?.let { extractPackageFromXml(it.readText(Charsets.UTF_8)) }
        val resDir = File(destDir, "res").takeIf { it.isDirectory && it.listFiles()?.isNotEmpty() == true }
        val assets = File(destDir, "assets").takeIf { it.isDirectory && it.listFiles()?.isNotEmpty() == true }
        val jni = File(destDir, "jni").takeIf { it.isDirectory && it.listFiles()?.isNotEmpty() == true }

        return ExtractedAarContents(
            jars = jars,
            resource = resDir?.let { AarPackageResource(packageName = pkgName, resDir = it, manifestFile = manifestFile) },
            assetsDir = assets,
            jniDir = jni,
            proguardFile = File(destDir, "proguard.txt").takeIf { it.isFile && it.length() > 0L },
            manifestFile = manifestFile
        )
    }

    private fun extractPackageFromXml(xmlText: String): String? {
        return Regex("""\bpackage\s*=\s*["']([^"']+)["']""")
            .find(xmlText)?.groupValues?.getOrNull(1)
    }

    private fun parseBomManagedVersions(pomFile: File): Map<String, String> {
        return runCatching {
            val xml = pomFile.readText(Charsets.UTF_8)
            OnlineMavenFetcher.parsePomMetadata(xml, "", "").managedVersions
        }.getOrDefault(emptyMap())
    }

    private fun selectAndroidModuleVariants(moduleFile: File): List<org.json.JSONObject> {
        return runCatching {
            val json = org.json.JSONObject(moduleFile.readText(Charsets.UTF_8))
            val variants = json.optJSONArray("variants") ?: return@runCatching emptyList()
            val allVariants = (0 until variants.length()).mapNotNull { variants.optJSONObject(it) }
            val androidJvmVariants = allVariants.filter { variant ->
                val attrs = variant.optJSONObject("attributes")
                val category = attrs?.optString("org.gradle.category").orEmpty()
                val usage = attrs?.optString("org.gradle.usage").orEmpty()
                val platform = attrs?.optString("org.jetbrains.kotlin.platform.type").orEmpty()
                category != "documentation" &&
                    platform == "androidJvm" &&
                    (usage == "java-runtime" || usage == "java-api")
            }
            androidJvmVariants.ifEmpty {
                allVariants.filter { variant ->
                    val attrs = variant.optJSONObject("attributes")
                    val category = attrs?.optString("org.gradle.category").orEmpty()
                    val usage = attrs?.optString("org.gradle.usage").orEmpty()
                    val platform = attrs?.optString("org.jetbrains.kotlin.platform.type").orEmpty()
                    category != "documentation" &&
                        category != "platform" &&
                        (platform.isBlank() || platform == "androidJvm" || platform == "jvm") &&
                        (usage == "java-runtime" || usage == "java-api")
                }
            }.ifEmpty {
                allVariants.filter { variant ->
                    val attrs = variant.optJSONObject("attributes")
                    val category = attrs?.optString("org.gradle.category").orEmpty()
                    category == "library"
                }
            }
        }.getOrDefault(emptyList())
    }

    private fun hasModuleAvailableAtRedirect(moduleFile: File): Boolean {
        return selectAndroidModuleVariants(moduleFile).any { variant ->
            val avail = variant.optJSONObject("available-at") ?: return@any false
            avail.optString("group").isNotBlank() &&
                avail.optString("module").isNotBlank() &&
                avail.optString("version").isNotBlank()
        }
    }

    private fun parseModuleAndroidDependencies(moduleFile: File): List<String> {
        val out = mutableListOf<String>()
        runCatching {
            val selectedVariants = selectAndroidModuleVariants(moduleFile)
            for (variant in selectedVariants) {
                variant.optJSONObject("available-at")?.let { avail ->
                    val g = avail.optString("group")
                    val m = avail.optString("module")
                    val v = avail.optString("version")
                    if (g.isNotBlank() && m.isNotBlank() && v.isNotBlank()) {
                        out.add("$g:$m:$v")
                    }
                }
                val deps = variant.optJSONArray("dependencies")
                if (deps != null) {
                    for (j in 0 until deps.length()) {
                        val dep = deps.optJSONObject(j) ?: continue
                        val g = dep.optString("group")
                        val m = dep.optString("module")
                        val verObj = dep.optJSONObject("version")
                        val v = verObj?.optString("requires").orEmpty()
                            .ifBlank { verObj?.optString("strictly").orEmpty() }
                            .ifBlank { verObj?.optString("prefers").orEmpty() }
                        if (g.isNotBlank() && m.isNotBlank()) {
                            out.add(if (v.isNotBlank()) "$g:$m:$v" else "$g:$m")
                        }
                    }
                }
            }
        }
        return out.distinct()
    }
}
