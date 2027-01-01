package com.example.engine.gradle

import org.w3c.dom.Document
import org.w3c.dom.Element
import org.w3c.dom.Node
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.security.MessageDigest
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Pure-JVM on-demand Maven fetcher used ONLY when a project requires dependencies missing from
 * the bundled offline `m2repository`. Downloaded artifacts are persisted into a separate local
 * cache directory (`filesDir/online_m2_cache`) so subsequent builds run offline.
 */
class OnlineMavenFetcher(
    private val repositories: List<String> = DEFAULT_REPOSITORIES,
    private val connectTimeoutMs: Int = 10_000,
    private val readTimeoutMs: Int = 30_000,
    private val maxArtifactBytes: Long = 60L * 1024L * 1024L,
    private val maxArtifactsPerBuild: Int = 1000,
    private val maxRetries: Int = 3,
    private val retryBackoffMs: Long = 250L,
    private val verifyChecksums: Boolean = true,
    private val minStorageMarginBytes: Long = 32L * 1024L * 1024L
) {

    data class FetchResult(
        val downloadedCoordinates: List<String>,
        val skippedAlreadyLocal: Int,
        val failedCoordinates: Map<String, String>,
        val totalBytesDownloaded: Long,
        val elapsedMs: Long
    ) {
        val hasFailures: Boolean get() = failedCoordinates.isNotEmpty()
    }

    data class CacheStats(
        val artifactCount: Int,
        val totalBytes: Long
    )

    companion object {
        val DEFAULT_REPOSITORIES = listOf(
            "https://dl.google.com/dl/android/maven2/",
            "https://repo1.maven.org/maven2/",
            "https://jitpack.io/"
        )

        private val SAFE_SEGMENT_REGEX by lazy { Regex("""^[A-Za-z0-9._-]+$""") }
        private val PRE_RELEASE_REGEX by lazy { Regex("""(?i)(alpha|beta|rc|m\d+|snapshot|preview|dev|eap)""") }
        private val VERSION_EXPR_REGEX by lazy { Regex("""\$\{([^}]+)\}""") }

        fun parseVersionCatalogVersions(tomlFile: File?): Map<String, String> {
            if (tomlFile == null || !tomlFile.isFile) return emptyMap()
            val out = linkedMapOf<String, String>()
            var inVersions = false
            tomlFile.readLines().forEach { rawLine ->
                val line = rawLine.substringBefore('#').trim()
                if (line.isEmpty()) return@forEach
                if (line.startsWith("[") && line.endsWith("]")) {
                    inVersions = line.equals("[versions]", ignoreCase = true)
                    return@forEach
                }
                if (!inVersions) return@forEach
                val eq = line.indexOf('=')
                if (eq <= 0) return@forEach
                val key = line.substring(0, eq).trim()
                val value = line.substring(eq + 1).trim().trim('"', '\'')
                if (key.isNotEmpty() && value.isNotEmpty() && !value.startsWith("{")) {
                    out[key] = value
                    out[key.replace('-', '.')] = value
                    out[key.replace('_', '.')] = value
                }
            }
            return out
        }

        fun parseGradleProperties(propsFile: File?): Map<String, String> {
            if (propsFile == null || !propsFile.isFile) return emptyMap()
            val out = linkedMapOf<String, String>()
            propsFile.readLines().forEach { rawLine ->
                val line = rawLine.trim()
                if (line.isEmpty() || line.startsWith("#") || line.startsWith("!")) return@forEach
                val eq = line.indexOf('=')
                if (eq <= 0) return@forEach
                val key = line.substring(0, eq).trim()
                val value = line.substring(eq + 1).trim()
                if (key.isNotEmpty()) out[key] = value
            }
            return out
        }

        fun resolveVersionExpressions(
            rawCoord: String,
            versionCatalogVersions: Map<String, String>,
            gradleProperties: Map<String, String>
        ): String? {
            if (!rawCoord.contains("\${")) {
                return if (rawCoord.contains("}")) null else rawCoord
            }
            var unresolved = false
            val replaced = VERSION_EXPR_REGEX.replace(rawCoord) { match ->
                val expr = match.groupValues[1].trim()
                val resolved = when {
                    expr.startsWith("libs.versions.") -> {
                        val key = expr.removePrefix("libs.versions.")
                            .removeSuffix(".get()")
                            .trim()
                        versionCatalogVersions[key]
                            ?: versionCatalogVersions[key.replace('.', '-')]
                            ?: versionCatalogVersions[key.replace('.', '_')]
                    }
                    else -> gradleProperties[expr] ?: versionCatalogVersions[expr]
                }
                if (resolved.isNullOrBlank()) {
                    unresolved = true
                    match.value
                } else {
                    resolved
                }
            }
            return if (unresolved || replaced.contains("\${") || replaced.contains("}")) null else replaced
        }

        fun computeCacheStats(cacheDir: File): CacheStats {
            if (!cacheDir.isDirectory) return CacheStats(0, 0L)
            var count = 0
            var bytes = 0L
            cacheDir.walkTopDown().forEach { file ->
                if (file.isFile) {
                    bytes += file.length()
                    if (file.extension == "pom") count++
                }
            }
            return CacheStats(count, bytes)
        }

        fun clearCache(cacheDir: File): Boolean {
            return if (!cacheDir.exists()) true else cacheDir.deleteRecursively()
        }

        internal fun isSafeCoordinateSegment(value: String): Boolean {
            return value.isNotBlank() &&
                !value.contains("..") &&
                SAFE_SEGMENT_REGEX.matches(value)
        }

        internal fun pickBestVersionFromMetadataXml(xmlText: String): String? {
            val doc = parseXmlSafely(xmlText) ?: return null
            val versioning = doc.getElementsByTagName("versioning").item(0) as? Element ?: return null
            val release = childText(versioning, "release")?.takeIf { isSafeCoordinateSegment(it) }
            val latest = childText(versioning, "latest")?.takeIf { isSafeCoordinateSegment(it) }

            val versions = mutableListOf<String>()
            val versionsParent = versioning.getElementsByTagName("versions").item(0) as? Element
            if (versionsParent != null) {
                val nodes = versionsParent.getElementsByTagName("version")
                for (i in 0 until nodes.length) {
                    val v = nodes.item(i)?.textContent?.trim().orEmpty()
                    if (isSafeCoordinateSegment(v)) versions.add(v)
                }
            }

            if (release != null && !PRE_RELEASE_REGEX.containsMatchIn(release)) {
                return release
            }
            val latestStable = versions.lastOrNull { !PRE_RELEASE_REGEX.containsMatchIn(it) }
            return latestStable ?: release ?: latest ?: versions.lastOrNull()
        }

        internal fun parsePomMetadata(
            pomXml: String,
            fallbackGroup: String,
            fallbackVersion: String
        ): PomMetadata {
            val doc = parseXmlSafely(pomXml) ?: return PomMetadata(
                packaging = null,
                compileDeps = emptyList(),
                managedVersions = emptyMap(),
                parentCoord = null
            )
            val root = doc.documentElement ?: return PomMetadata(null, emptyList(), emptyMap(), null)

            val props = mutableMapOf(
                "project.groupId" to (childText(root, "groupId") ?: fallbackGroup),
                "project.version" to (childText(root, "version") ?: fallbackVersion)
            )
            val parentElem = directChildElement(root, "parent")
            val parentCoord = if (parentElem != null) {
                val pg = childText(parentElem, "groupId")
                val pa = childText(parentElem, "artifactId")
                val pv = childText(parentElem, "version")
                if (!pg.isNullOrBlank() && !pa.isNullOrBlank() && !pv.isNullOrBlank()) {
                    props.putIfAbsent("project.parent.version", pv)
                    if (childText(root, "groupId").isNullOrBlank()) props["project.groupId"] = pg
                    if (childText(root, "version").isNullOrBlank()) props["project.version"] = pv
                    "$pg:$pa:$pv"
                } else null
            } else null

            val propsElem = directChildElement(root, "properties")
            if (propsElem != null) {
                val children = propsElem.childNodes
                for (i in 0 until children.length) {
                    val n = children.item(i)
                    if (n.nodeType == Node.ELEMENT_NODE) {
                        val v = n.textContent?.trim().orEmpty()
                        if (v.isNotBlank()) props[n.nodeName] = v
                    }
                }
            }

            val packaging = childText(root, "packaging")?.lowercase()
            val managedVersions = mutableMapOf<String, String>()
            val depMgmtElem = directChildElement(root, "dependencyManagement")
            val mgmtDepsElem = depMgmtElem?.let { directChildElement(it, "dependencies") }
            if (mgmtDepsElem != null) {
                directChildElements(mgmtDepsElem, "dependency").forEach { dep ->
                    val g = resolveProps(childText(dep, "groupId"), props)
                    val a = resolveProps(childText(dep, "artifactId"), props)
                    val v = resolveProps(childText(dep, "version"), props)
                    if (!g.isNullOrBlank() && !a.isNullOrBlank() && !v.isNullOrBlank() && !v.contains("$")) {
                        managedVersions["$g:$a"] = v
                    }
                }
            }

            val compileDeps = mutableListOf<String>()
            val depsElem = directChildElement(root, "dependencies")
            if (depsElem != null) {
                directChildElements(depsElem, "dependency").forEach { dep ->
                    val scope = childText(dep, "scope")?.lowercase() ?: "compile"
                    val optional = childText(dep, "optional").equals("true", ignoreCase = true)
                    if ((scope == "compile" || scope == "runtime") && !optional) {
                        val g = resolveProps(childText(dep, "groupId"), props)
                        val a = resolveProps(childText(dep, "artifactId"), props)
                        val v = resolveProps(childText(dep, "version"), props)
                        if (!g.isNullOrBlank() && !a.isNullOrBlank()) {
                            val coord = if (!v.isNullOrBlank() && !v.contains("$")) {
                                "$g:$a:$v"
                            } else {
                                "$g:$a"
                            }
                            compileDeps.add(coord)
                        }
                    }
                }
            }

            return PomMetadata(
                packaging = packaging,
                compileDeps = compileDeps,
                managedVersions = managedVersions,
                parentCoord = parentCoord
            )
        }

        private fun parseXmlSafely(xmlText: String): Document? {
            return runCatching {
                val factory = DocumentBuilderFactory.newInstance().apply {
                    isNamespaceAware = false
                    isExpandEntityReferences = false
                    runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
                    runCatching { setFeature("http://xml.org/sax/features/external-general-entities", false) }
                    runCatching { setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
                    runCatching { setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true) }
                }
                factory.newDocumentBuilder().parse(ByteArrayInputStream(xmlText.toByteArray(Charsets.UTF_8)))
            }.getOrNull()
        }

        private fun directChildElement(parent: Element, tagName: String): Element? {
            val nodes = parent.childNodes
            for (i in 0 until nodes.length) {
                val n = nodes.item(i)
                if (n.nodeType == Node.ELEMENT_NODE && n.nodeName == tagName) {
                    return n as Element
                }
            }
            return null
        }

        private fun directChildElements(parent: Element, tagName: String): List<Element> {
            val out = mutableListOf<Element>()
            val nodes = parent.childNodes
            for (i in 0 until nodes.length) {
                val n = nodes.item(i)
                if (n.nodeType == Node.ELEMENT_NODE && n.nodeName == tagName) {
                    out.add(n as Element)
                }
            }
            return out
        }

        private fun childText(parent: Element, tagName: String): String? =
            directChildElement(parent, tagName)?.textContent?.trim()?.takeIf { it.isNotEmpty() }

        private fun resolveProps(raw: String?, props: Map<String, String>): String? {
            val start = raw ?: return null
            val pattern = Regex("""\$\{([^}]+)\}""")
            return pattern.replace(start) { m -> props[m.groupValues[1]] ?: m.value }
        }

        internal data class ParsedModuleMetadata(
            val hasAvailableAtRedirect: Boolean,
            val dependenciesAndRedirects: List<String>
        )

        @Suppress("UNCHECKED_CAST")
        internal fun parseJsonObject(jsonText: String): Map<String, Any?>? =
            runCatching { MiniJsonParser(jsonText).parse() as? Map<String, Any?> }.getOrNull()

        /**
         * Parses Gradle Module Metadata (`.module`) with a strict pure-Kotlin JSON parser so
         * complex dependency trees never fail on regex ordering, and documentation/sources/javadoc
         * variants are ignored.
         */
        @Suppress("UNCHECKED_CAST")
        internal fun parseGradleModuleMetadata(moduleJson: String): ParsedModuleMetadata {
            val root = parseJsonObject(moduleJson)
                ?: return ParsedModuleMetadata(false, emptyList())
            val allVariants = (root["variants"] as? List<*>)
                ?.mapNotNull { it as? Map<String, Any?> }
                ?: return ParsedModuleMetadata(false, emptyList())

            fun attr(v: Map<String, Any?>, key: String): String =
                ((v["attributes"] as? Map<*, *>)?.get(key) as? String).orEmpty()

            val selected = allVariants.filter { v ->
                val cat = attr(v, "org.gradle.category")
                val usage = attr(v, "org.gradle.usage")
                val plat = attr(v, "org.jetbrains.kotlin.platform.type")
                cat != "documentation" &&
                    plat == "androidJvm" &&
                    (usage == "java-runtime" || usage == "java-api")
            }.ifEmpty {
                allVariants.filter { v ->
                    val cat = attr(v, "org.gradle.category")
                    val usage = attr(v, "org.gradle.usage")
                    val plat = attr(v, "org.jetbrains.kotlin.platform.type")
                    cat != "documentation" &&
                        cat != "platform" &&
                        (plat.isBlank() || plat == "androidJvm" || plat == "jvm") &&
                        (usage == "java-runtime" || usage == "java-api")
                }
            }.ifEmpty {
                allVariants.filter { v -> attr(v, "org.gradle.category") == "library" }
            }

            var hasRedirect = false
            val deps = linkedSetOf<String>()
            for (variant in selected) {
                val avail = variant["available-at"] as? Map<*, *>
                if (avail != null) {
                    val rg = avail["group"] as? String
                    val rm = avail["module"] as? String
                    val rv = avail["version"] as? String
                    if (!rg.isNullOrBlank() && !rm.isNullOrBlank() && !rv.isNullOrBlank() &&
                        isSafeCoordinateSegment(rg) && isSafeCoordinateSegment(rm) && isSafeCoordinateSegment(rv)
                    ) {
                        deps.add("$rg:$rm:$rv")
                        hasRedirect = true
                    }
                }
                val rawDeps = variant["dependencies"] as? List<*> ?: continue
                for (item in rawDeps) {
                    val d = item as? Map<*, *> ?: continue
                    val g = d["group"] as? String ?: continue
                    val m = d["module"] as? String ?: continue
                    if (!isSafeCoordinateSegment(g) || !isSafeCoordinateSegment(m)) continue
                    val verObj = d["version"] as? Map<*, *>
                    val ver = listOf("requires", "strictly", "prefers")
                        .firstNotNullOfOrNull { k -> (verObj?.get(k) as? String)?.takeIf { it.isNotBlank() } }
                    deps.add(if (!ver.isNullOrBlank() && isSafeCoordinateSegment(ver)) "$g:$m:$ver" else "$g:$m")
                }
            }
            return ParsedModuleMetadata(hasAvailableAtRedirect = hasRedirect, dependenciesAndRedirects = deps.toList())
        }

    /** Minimal pure-Kotlin RFC 8259 JSON parser (avoids android.jar org.json stubs in JVM tests). */
    private class MiniJsonParser(private val src: String) {
        private var pos = 0

        fun parse(): Any? {
            skipWs()
            val value = parseValue()
            skipWs()
            return value
        }

        private fun skipWs() {
            while (pos < src.length && src[pos].isWhitespace()) pos++
        }

        private fun parseValue(): Any? {
            skipWs()
            if (pos >= src.length) error("Unexpected EOF")
            return when (src[pos]) {
                '{' -> parseObject()
                '[' -> parseArray()
                '"' -> parseString()
                't' -> expectLiteral("true", true)
                'f' -> expectLiteral("false", false)
                'n' -> expectLiteral("null", null)
                '-', in '0'..'9' -> parseNumber()
                else -> error("Unexpected char '${src[pos]}' at $pos")
            }
        }

        private fun parseObject(): Map<String, Any?> {
            pos++ // '{'
            val map = linkedMapOf<String, Any?>()
            skipWs()
            if (pos < src.length && src[pos] == '}') {
                pos++
                return map
            }
            while (pos < src.length) {
                skipWs()
                val key = parseString()
                skipWs()
                require(pos < src.length && src[pos] == ':') { "Expected ':' at $pos" }
                pos++
                map[key] = parseValue()
                skipWs()
                if (pos < src.length && src[pos] == ',') {
                    pos++
                    continue
                }
                require(pos < src.length && src[pos] == '}') { "Expected '}' at $pos" }
                pos++
                return map
            }
            error("Unterminated object")
        }

        private fun parseArray(): List<Any?> {
            pos++ // '['
            val list = mutableListOf<Any?>()
            skipWs()
            if (pos < src.length && src[pos] == ']') {
                pos++
                return list
            }
            while (pos < src.length) {
                list.add(parseValue())
                skipWs()
                if (pos < src.length && src[pos] == ',') {
                    pos++
                    continue
                }
                require(pos < src.length && src[pos] == ']') { "Expected ']' at $pos" }
                pos++
                return list
            }
            error("Unterminated array")
        }

        private fun parseString(): String {
            require(pos < src.length && src[pos] == '"') { "Expected '\"' at $pos" }
            pos++
            val sb = StringBuilder()
            while (pos < src.length) {
                val c = src[pos++]
                if (c == '"') return sb.toString()
                if (c == '\\' && pos < src.length) {
                    when (val esc = src[pos++]) {
                        '"', '\\', '/' -> sb.append(esc)
                        'b' -> sb.append('\b')
                        'f' -> sb.append('\u000C')
                        'n' -> sb.append('\n')
                        'r' -> sb.append('\r')
                        't' -> sb.append('\t')
                        'u' -> {
                            require(pos + 4 <= src.length) { "Invalid unicode escape" }
                            sb.append(src.substring(pos, pos + 4).toInt(16).toChar())
                            pos += 4
                        }
                        else -> sb.append(esc)
                    }
                } else {
                    sb.append(c)
                }
            }
            error("Unterminated string")
        }

        private fun parseNumber(): Number {
            val start = pos
            if (src[pos] == '-') pos++
            while (pos < src.length && (src[pos].isDigit() || src[pos] == '.' || src[pos] == 'e' || src[pos] == 'E' || src[pos] == '+' || src[pos] == '-')) {
                if ((src[pos] == '+' || src[pos] == '-') && src[pos - 1] != 'e' && src[pos - 1] != 'E') break
                pos++
            }
            val raw = src.substring(start, pos)
            return raw.toLongOrNull() ?: raw.toDouble()
        }

        private fun expectLiteral(word: String, value: Any?): Any? {
            require(src.startsWith(word, pos)) { "Expected $word at $pos" }
            pos += word.length
            return value
        }
    }
    }

    internal data class PomMetadata(
        val packaging: String?,
        val compileDeps: List<String>,
        val managedVersions: Map<String, String>,
        val parentCoord: String?
    )

    fun fetchMissingArtifacts(
        missingCoordinates: List<String>,
        cacheDir: File,
        existingLocalM2Dirs: List<File> = emptyList(),
        minSdk: Int = 24,
        versionCatalogVersions: Map<String, String> = emptyMap(),
        gradleProperties: Map<String, String> = emptyMap(),
        isCancelled: () -> Boolean = { false },
        onProgress: (downloaded: Int, pending: Int, currentCoord: String) -> Unit = { _, _, _ -> },
        onLog: (String) -> Unit = {}
    ): FetchResult {
        val startedAt = System.currentTimeMillis()
        cacheDir.mkdirs()
        val cacheCanonical = cacheDir.canonicalPath + File.separator
        val localRepos = existingLocalM2Dirs.filter { it.isDirectory }
        val normalizedRepos = repositories.map { if (it.endsWith("/")) it else "$it/" }

        val downloaded = linkedSetOf<String>()
        val failed = linkedMapOf<String, String>()
        val visitedGa = mutableSetOf<String>()
        val downloadedVersionByGa = mutableMapOf<String, String>()
        val bomManaged = mutableMapOf<String, String>()
        var skippedLocal = 0
        var totalBytes = 0L
        var hasGuava = false

        val familyLocked = mutableMapOf<String, String>()
        val queue = ArrayDeque<String>()
        missingCoordinates.forEach { raw ->
            val resolvedRaw = if (raw.contains("\${") || raw.contains("}")) {
                val attempt = resolveVersionExpressions(raw, versionCatalogVersions, gradleProperties)
                if (attempt == null || attempt.contains("\${") || attempt.contains("}")) {
                    val msg = "unresolved version expression, skipped: $raw"
                    onLog("[online-WARN] $msg")
                    failed[raw] = msg
                    return@forEach
                }
                onLog("[online-INFO] Resolved version expression: $raw -> $attempt")
                attempt
            } else {
                raw
            }
            val cleaned = cleanCoordinate(resolvedRaw)
            if (cleaned.isNotBlank()) {
                queue.add(cleaned)
                val p = cleaned.split(":")
                if (p.size >= 2 && p[0] == "com.google.guava" && p[1] == "guava") {
                    hasGuava = true
                }
                val spec = OfflineDependencyResolver.parseVersionSpec(p.getOrNull(2))
                val fk = if (p.size >= 2) OfflineDependencyResolver.familyKeyOf(p[0], p[1]) else null
                if (spec != null && fk != null && isSafeCoordinateSegment(spec.version)) {
                    familyLocked.putIfAbsent(fk, spec.version)
                }
            }
        }

        while (queue.isNotEmpty() && downloaded.size < maxArtifactsPerBuild) {
            if (isCancelled()) break
            val rawCoord = queue.removeFirst()
            val cleaned = cleanCoordinate(rawCoord)
            val parts = cleaned.split(":")
            if (parts.size < 2) continue
            val group = parts[0]
            val artifact = parts[1]
            if (cleaned.contains("\${") || cleaned.contains("}")) {
                val msg = "unresolved version expression, skipped: $cleaned"
                onLog("[online-WARN] $msg")
                failed[cleaned] = msg
                continue
            }
            val rawSpec = OfflineDependencyResolver.parseVersionSpec(parts.getOrNull(2))
            val familyKey = OfflineDependencyResolver.familyKeyOf(group, artifact)
            val lockedVersion = familyKey?.let { familyLocked[it] }
            val isStrictPin = rawSpec?.isStrict == true || lockedVersion != null
            val requestedVersion = when {
                lockedVersion != null -> lockedVersion
                rawSpec != null && rawSpec.version != "+" && !rawSpec.version.startsWith("[") && !rawSpec.version.startsWith("(") -> rawSpec.version
                else -> bomManaged["$group:$artifact"]
            }

            if (!isSafeCoordinateSegment(group) || !isSafeCoordinateSegment(artifact)) {
                failed[cleaned] = "Invalid Maven coordinate characters."
                continue
            }
            if (requestedVersion != null && !isSafeCoordinateSegment(requestedVersion)) {
                failed[cleaned] = "Invalid or dynamic Maven version '$requestedVersion'."
                continue
            }

            if (isRedundantMultidex(group, artifact, minSdk)) {
                continue
            }
            if (group == "com.google.guava" && artifact == "guava") {
                hasGuava = true
            }
            if (hasGuava && OfflineDependencyResolver.isListenableFuture1Coord(group, artifact, requestedVersion)) {
                onLog("[online] Skipped $group:$artifact:${requestedVersion ?: "1.0"} (Guava already provides ListenableFuture).")
                continue
            }

            val ga = "$group:$artifact"
            val prevVer = downloadedVersionByGa[ga]
            if (prevVer != null) {
                val isUpgrade = lockedVersion == null &&
                    requestedVersion != null &&
                    OfflineDependencyResolver.compareVersionsAsc(requestedVersion, prevVer) > 0
                if (!isUpgrade) continue
            } else if (ga in visitedGa && requestedVersion == null) {
                continue
            }
            visitedGa.add(ga)

            // Skip downloading artifacts that are already complete locally (bundled repo or cache).
            if (isSatisfiedLocally(localRepos, cacheDir, group, artifact, requestedVersion, isStrict = isStrictPin)) {
                skippedLocal++
                if (requestedVersion != null) downloadedVersionByGa[ga] = requestedVersion
                continue
            }

            onProgress(downloaded.size, downloaded.size + queue.size + 1, requestedVersion?.let { "$ga:$it" } ?: ga)

            val resolvedVersion = requestedVersion ?: resolveLatestVersion(normalizedRepos, group, artifact, isCancelled)
            if (resolvedVersion == null || !isSafeCoordinateSegment(resolvedVersion)) {
                failed[cleaned] = "Artifact not found in Google Maven, Maven Central, or JitPack."
                onLog("[online-WARN] Could not resolve version for $ga")
                continue
            }

            if (familyKey != null) {
                familyLocked.putIfAbsent(familyKey, resolvedVersion)
            }

            val fullCoord = "$ga:$resolvedVersion"
            if (isSatisfiedLocally(localRepos, cacheDir, group, artifact, resolvedVersion, isStrict = isStrictPin)) {
                skippedLocal++
                downloadedVersionByGa[ga] = resolvedVersion
                continue
            }

            val targetDir = File(cacheDir, "${group.replace('.', '/')}/$artifact/$resolvedVersion")
            if (!targetDir.canonicalPath.startsWith(cacheCanonical)) {
                failed[fullCoord] = "Blocked unsafe cache path."
                continue
            }

            val fetchOutcome = downloadArtifactFiles(
                repos = normalizedRepos,
                group = group,
                artifact = artifact,
                version = resolvedVersion,
                targetDir = targetDir,
                cacheDir = cacheDir,
                cacheCanonical = cacheCanonical,
                isCancelled = isCancelled
            )

            if (fetchOutcome == null) {
                failed[fullCoord] = "Not found or download failed from configured Maven repositories (after retries)."
                onLog("[online-WARN] Failed to download $fullCoord")
                continue
            }

            totalBytes += fetchOutcome.bytesDownloaded
            downloaded.add(fullCoord)
            downloadedVersionByGa[ga] = resolvedVersion
            onLog("[online] Cached $fullCoord (${formatCompactBytes(fetchOutcome.bytesDownloaded)}) from ${fetchOutcome.repoUrl}")

            // Record BOM managed versions first so transitive versionless coords can use them.
            fetchOutcome.pomMetadata?.managedVersions?.forEach { (key, value) ->
                bomManaged.putIfAbsent(key, value)
            }

            // Enqueue transitive deps from .module redirects or POM.
            val nextDeps = linkedSetOf<String>()
            nextDeps.addAll(fetchOutcome.moduleRedirectsAndDeps)
            fetchOutcome.pomMetadata?.compileDeps?.let { nextDeps.addAll(it) }
            nextDeps.forEach { dep ->
                val depParts = dep.split(":")
                if (depParts.size < 2) return@forEach
                val depGa = "${depParts[0]}:${depParts[1]}"
                if (isRedundantMultidex(depParts[0], depParts[1], minSdk)) return@forEach
                val depSpec = OfflineDependencyResolver.parseVersionSpec(depParts.getOrNull(2))
                val depFamily = OfflineDependencyResolver.familyKeyOf(depParts[0], depParts[1])
                val depLocked = depFamily?.let { familyLocked[it] }
                val depVer = depLocked ?: depSpec?.version ?: bomManaged[depGa]
                if (hasGuava && OfflineDependencyResolver.isListenableFuture1Coord(depParts[0], depParts[1], depVer)) {
                    return@forEach
                }
                val alreadyVer = downloadedVersionByGa[depGa]
                if (alreadyVer != null && (depVer == null || depLocked != null || OfflineDependencyResolver.compareVersionsAsc(depVer, alreadyVer) <= 0)) {
                    return@forEach
                }
                val depStrict = depSpec?.isStrict == true || depLocked != null
                val finalDep = when {
                    depVer != null -> "$depGa:$depVer"
                    else -> dep
                }
                if (!isSatisfiedLocally(localRepos, cacheDir, depParts[0], depParts[1], depVer, isStrict = depStrict)) {
                    queue.add(finalDep)
                }
            }
        }

        if (queue.isNotEmpty() && downloaded.size >= maxArtifactsPerBuild) {
            val sampleSkipped = queue.take(5).joinToString(", ")
            onLog(
                "[online-WARN] Reached per-build download cap ($maxArtifactsPerBuild artifacts). " +
                    "${queue.size} remaining dep(s) skipped (e.g. $sampleSkipped)."
            )
            queue.take(20).forEach { coord ->
                failed.putIfAbsent(coord, "Skipped: per-build download cap ($maxArtifactsPerBuild) reached")
            }
        }

        return FetchResult(
            downloadedCoordinates = downloaded.toList(),
            skippedAlreadyLocal = skippedLocal,
            failedCoordinates = failed,
            totalBytesDownloaded = totalBytes,
            elapsedMs = System.currentTimeMillis() - startedAt
        )
    }

    private data class ArtifactDownloadOutcome(
        val repoUrl: String,
        val bytesDownloaded: Long,
        val pomMetadata: PomMetadata?,
        val moduleRedirectsAndDeps: List<String>
    )

    private fun downloadArtifactFiles(
        repos: List<String>,
        group: String,
        artifact: String,
        version: String,
        targetDir: File,
        cacheDir: File,
        cacheCanonical: String,
        isCancelled: () -> Boolean = { false }
    ): ArtifactDownloadOutcome? {
        val basePath = "${group.replace('.', '/')}/$artifact/$version/$artifact-$version"
        for (repo in repos) {
            if (isCancelled()) return null
            val pomUrl = "$repo$basePath.pom"
            val pomFile = File(targetDir, "$artifact-$version.pom")
            val pomBytes = downloadToFile(pomUrl, pomFile, cacheCanonical, isCancelled) ?: continue

            var totalBytes = pomBytes
            val pomText = runCatching { pomFile.readText(Charsets.UTF_8) }.getOrDefault("")
            val pomMeta = parsePomMetadata(pomText, group, version)

            // Optional Gradle .module metadata (404 is normal).
            val moduleFile = File(targetDir, "$artifact-$version.module")
            val moduleBytes = downloadToFile("$repo$basePath.module", moduleFile, cacheCanonical, isCancelled)
            val moduleDeps = mutableListOf<String>()
            var hasAvailableAtRedirect = false
            if (moduleBytes != null) {
                totalBytes += moduleBytes
                val moduleText = runCatching { moduleFile.readText(Charsets.UTF_8) }.getOrDefault("")
                val parsedModule = parseGradleModuleMetadata(moduleText)
                hasAvailableAtRedirect = parsedModule.hasAvailableAtRedirect
                moduleDeps.addAll(parsedModule.dependenciesAndRedirects)
            }

            val isPomOnly = pomMeta.packaging == "pom" || artifact.endsWith(".gradle.plugin")
            if (!isPomOnly && !hasAvailableAtRedirect) {
                val extensions = when (pomMeta.packaging) {
                    "aar" -> listOf("aar", "jar")
                    "jar", "bundle" -> listOf("jar", "aar")
                    else -> listOf("aar", "jar")
                }
                var binaryBytes: Long? = null
                for (ext in extensions) {
                    if (isCancelled()) break
                    val binFile = File(targetDir, "$artifact-$version.$ext")
                    val got = downloadToFile("$repo$basePath.$ext", binFile, cacheCanonical, isCancelled)
                    if (got != null && got > 0L) {
                        binaryBytes = got
                        break
                    }
                }
                if (binaryBytes == null) {
                    // Clean up partial directory so OfflineDependencyResolver doesn't see a half-fetched artifact.
                    runCatching { targetDir.deleteRecursively() }
                    continue
                }
                totalBytes += binaryBytes
            }

            // If parent POM is referenced and missing, fetch quietly (non-fatal if absent) to improve property resolution.
            pomMeta.parentCoord?.let { parent ->
                val pParts = parent.split(":")
                if (pParts.size == 3 &&
                    isSafeCoordinateSegment(pParts[0]) &&
                    isSafeCoordinateSegment(pParts[1]) &&
                    isSafeCoordinateSegment(pParts[2])
                ) {
                    val pBase = "${pParts[0].replace('.', '/')}/${pParts[1]}/${pParts[2]}/${pParts[1]}-${pParts[2]}.pom"
                    val pFile = File(cacheDir, pBase)
                    if (!pFile.isFile) {
                        downloadToFile("$repo$pBase", pFile, cacheCanonical, isCancelled)?.let { totalBytes += it }
                    }
                }
            }

            return ArtifactDownloadOutcome(
                repoUrl = repo,
                bytesDownloaded = totalBytes,
                pomMetadata = pomMeta,
                moduleRedirectsAndDeps = moduleDeps.distinct()
            )
        }
        return null
    }

    private fun resolveLatestVersion(
        repos: List<String>,
        group: String,
        artifact: String,
        isCancelled: () -> Boolean = { false }
    ): String? {
        val path = "${group.replace('.', '/')}/$artifact/maven-metadata.xml"
        for (repo in repos) {
            if (isCancelled()) return null
            val xml = downloadText("$repo$path", isCancelled) ?: continue
            val picked = pickBestVersionFromMetadataXml(xml)
            if (picked != null) return picked
        }
        return null
    }

    private fun isSatisfiedLocally(
        bundledDirs: List<File>,
        cacheDir: File,
        group: String,
        artifact: String,
        requestedVersion: String?,
        isStrict: Boolean = false
    ): Boolean {
        val allDirs = bundledDirs + cacheDir
        val allowBundledMajorReuse = !isStrict &&
            (group.startsWith("androidx.") || (group == "org.jetbrains.kotlin" && artifact.startsWith("kotlin-stdlib")))
        for (root in allDirs) {
            val artifactDir = File(root, "${group.replace('.', '/')}/$artifact")
            if (!artifactDir.isDirectory) continue
            if (requestedVersion != null) {
                val exactDir = File(artifactDir, requestedVersion)
                if (isArtifactDirComplete(exactDir)) return true
            }
            // If no specific version requested, any complete local version satisfies it.
            if (requestedVersion == null) {
                if (artifactDir.listFiles()?.any { isArtifactDirComplete(it) } == true) return true
            } else if (allowBundledMajorReuse) {
                // Only skip downloading if a bundled same-major version is >= requestedVersion (never silently downgrade).
                val reqMajor = requestedVersion.substringBefore('.').toIntOrNull()
                if (root != cacheDir && reqMajor != null) {
                    val hasCompatibleUpgrade = artifactDir.listFiles()?.any { verDir ->
                        isArtifactDirComplete(verDir) &&
                            verDir.name.substringBefore('.').toIntOrNull() == reqMajor &&
                            OfflineDependencyResolver.compareVersionsAsc(verDir.name, requestedVersion) >= 0
                    } == true
                    if (hasCompatibleUpgrade) return true
                }
            }
        }
        return false
    }

    private fun isArtifactDirComplete(dir: File): Boolean {
        if (!dir.isDirectory) return false
        val files = dir.listFiles().orEmpty()
        val pom = files.firstOrNull { it.extension == "pom" }
        val mod = files.firstOrNull { it.extension == "module" }
        if (pom == null && mod == null) return false
        val isPomOnly = pom != null && (
            pom.name.contains(".gradle.plugin-") ||
                runCatching { pom.readText(Charsets.UTF_8).contains("<packaging>pom</packaging>") }.getOrDefault(false)
            )
        val hasRedirect = mod != null && runCatching {
            parseGradleModuleMetadata(mod.readText(Charsets.UTF_8)).hasAvailableAtRedirect
        }.getOrDefault(false)
        val hasBin = files.any {
            (it.extension == "jar" || it.extension == "aar") &&
                !it.name.endsWith("-sources.jar") &&
                !it.name.endsWith("-javadoc.jar")
        }
        return isPomOnly || hasRedirect || hasBin
    }

    private fun isRetryableHttpCode(code: Int): Boolean =
        code == 429 || code in 500..599

    private fun sleepBackoff(attempt: Int, isCancelled: () -> Boolean) {
        if (isCancelled() || retryBackoffMs <= 0L) return
        val delayMs = (retryBackoffMs * (attempt + 1)).coerceAtMost(2_000L)
        try {
            Thread.sleep(delayMs)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    private fun downloadText(urlString: String, isCancelled: () -> Boolean = { false }): String? {
        val attempts = maxRetries.coerceAtLeast(1)
        for (attempt in 0 until attempts) {
            if (isCancelled()) return null
            var shouldRetry = false
            var currentUrl = urlString
            for (hop in 0 until 5) {
                if (isCancelled()) return null
                val conn = openValidatedConnection(currentUrl) ?: return null
                try {
                    val code = conn.responseCode
                    if (code in 300..399) {
                        val loc = conn.getHeaderField("Location") ?: return null
                        val next = URI(currentUrl).resolve(loc).toString()
                        if (currentUrl.startsWith("https://") && !next.startsWith("https://")) return null
                        currentUrl = next
                        continue
                    }
                    if (isRetryableHttpCode(code)) {
                        shouldRetry = true
                        break
                    }
                    if (code != HttpURLConnection.HTTP_OK) return null
                    return conn.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                        val sb = StringBuilder()
                        val buf = CharArray(8192)
                        while (true) {
                            val read = reader.read(buf)
                            if (read <= 0) break
                            sb.append(buf, 0, read)
                            if (sb.length > 2 * 1024 * 1024) return null
                        }
                        sb.toString()
                    }
                } catch (_: IOException) {
                    shouldRetry = true
                    break
                } finally {
                    conn.disconnect()
                }
            }
            if (!shouldRetry || attempt == attempts - 1) break
            sleepBackoff(attempt, isCancelled)
        }
        return null
    }

    internal fun hasEnoughStorage(
        dir: File,
        requiredBytes: Long,
        safetyMarginBytes: Long = minStorageMarginBytes
    ): Boolean {
        val checkDir = generateSequence(dir) { it.parentFile }.firstOrNull { it.exists() } ?: return true
        val usable = checkDir.usableSpace
        if (usable <= 0L) return true
        return usable >= requiredBytes.coerceAtLeast(0L) + safetyMarginBytes.coerceAtLeast(0L)
    }

    internal fun computeFileDigest(file: File, algorithm: String): String {
        val digest = MessageDigest.getInstance(algorithm)
        val buf = ByteArray(32 * 1024)
        FileInputStream(file).use { input ->
            while (true) {
                val read = input.read(buf)
                if (read <= 0) break
                digest.update(buf, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /**
     * Verifies a downloaded file against its Maven repository `.sha256` or `.sha1` sidecar file
     * when published. Returns `false` if a published checksum mismatches; returns `true` when
     * verified or when the repository does not expose sidecar checksums.
     */
    internal fun verifyRemoteChecksum(
        urlString: String,
        file: File,
        isCancelled: () -> Boolean = { false }
    ): Boolean {
        if (!verifyChecksums) return true
        val checks = listOf(
            "sha256" to ("SHA-256" to 64),
            "sha1" to ("SHA-1" to 40)
        )
        for ((ext, spec) in checks) {
            if (isCancelled()) return false
            val (algo, expectedLen) = spec
            val raw = downloadText("$urlString.$ext", isCancelled) ?: continue
            val expectedHex = raw.trim()
                .substringBefore(' ')
                .substringBefore('\t')
                .substringBefore('\n')
                .lowercase()
            if (expectedHex.length != expectedLen || !expectedHex.all { it in '0'..'9' || it in 'a'..'f' }) {
                continue
            }
            val actualHex = runCatching { computeFileDigest(file, algo).lowercase() }.getOrNull() ?: return false
            return actualHex == expectedHex
        }
        // Repository did not publish a valid .sha256 or .sha1 sidecar checksum.
        return true
    }

    internal fun downloadToFile(
        urlString: String,
        destFile: File,
        cacheCanonical: String,
        isCancelled: () -> Boolean = { false }
    ): Long? {
        if (!destFile.canonicalPath.startsWith(cacheCanonical)) return null
        val parentDir = destFile.parentFile ?: return null
        if (!hasEnoughStorage(parentDir, 0L)) return null
        parentDir.mkdirs()
        val partFile = File(parentDir, "${destFile.name}.part")
        val attempts = maxRetries.coerceAtLeast(1)
        for (attempt in 0 until attempts) {
            if (isCancelled()) return null
            var shouldRetry = false
            var currentUrl = urlString
            val existingLen = if (partFile.isFile && partFile.length() in 1L..maxArtifactBytes) {
                partFile.length()
            } else {
                if (partFile.exists()) partFile.delete()
                0L
            }
            for (hop in 0 until 5) {
                if (isCancelled()) return null
                val conn = openValidatedConnection(currentUrl) ?: return null
                try {
                    if (existingLen > 0L) {
                        conn.setRequestProperty("Range", "bytes=$existingLen-")
                    }
                    val code = conn.responseCode
                    if (code in 300..399) {
                        val loc = conn.getHeaderField("Location") ?: return null
                        val next = URI(currentUrl).resolve(loc).toString()
                        if (currentUrl.startsWith("https://") && !next.startsWith("https://")) return null
                        currentUrl = next
                        continue
                    }
                    if (code == 416) {
                        partFile.delete()
                        shouldRetry = true
                        break
                    }
                    if (isRetryableHttpCode(code)) {
                        shouldRetry = true
                        break
                    }
                    val isPartial = code == HttpURLConnection.HTTP_PARTIAL && existingLen > 0L
                    if (code != HttpURLConnection.HTTP_OK && !isPartial) return null
                    val contentLength = conn.contentLengthLong
                    val totalExpected = if (isPartial && contentLength > 0L) existingLen + contentLength else contentLength
                    if (totalExpected > maxArtifactBytes) {
                        partFile.delete()
                        return null
                    }
                    val neededBytes = if (contentLength > 0L) contentLength else 0L
                    if (!hasEnoughStorage(parentDir, neededBytes)) {
                        return null
                    }

                    var written = if (isPartial) existingLen else 0L
                    try {
                        conn.inputStream.use { input ->
                            FileOutputStream(partFile, isPartial).use { output ->
                                val buf = ByteArray(32 * 1024)
                                while (true) {
                                    if (isCancelled()) throw IOException("Download cancelled")
                                    val read = input.read(buf)
                                    if (read <= 0) break
                                    written += read
                                    if (written > maxArtifactBytes) {
                                        partFile.delete()
                                        throw IOException("Artifact exceeded max allowed size")
                                    }
                                    output.write(buf, 0, read)
                                }
                            }
                        }
                        if (written <= 0L) {
                            partFile.delete()
                            return null
                        }
                        if (verifyChecksums && !verifyRemoteChecksum(urlString, partFile, isCancelled)) {
                            partFile.delete()
                            return null
                        }
                        if (destFile.exists()) destFile.delete()
                        if (!partFile.renameTo(destFile)) {
                            partFile.copyTo(destFile, overwrite = true)
                            partFile.delete()
                        }
                        return written
                    } catch (_: IOException) {
                        // Preserve .part file for HTTP Range resumption on transient failure.
                        if (isCancelled()) partFile.delete()
                        shouldRetry = !isCancelled()
                        break
                    }
                } catch (_: IOException) {
                    shouldRetry = !isCancelled()
                    break
                } finally {
                    conn.disconnect()
                }
            }
            if (!shouldRetry || attempt == attempts - 1) break
            sleepBackoff(attempt, isCancelled)
        }
        return null
    }

    private fun openValidatedConnection(urlString: String): HttpURLConnection? {
        return runCatching {
            val url = URL(urlString)
            val protocol = url.protocol.lowercase()
            val host = url.host.lowercase()
            val isLocalhost = host == "127.0.0.1" || host == "localhost"
            if (protocol != "https" && !(protocol == "http" && isLocalhost)) {
                return null
            }
            (url.openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = connectTimeoutMs
                readTimeout = readTimeoutMs
                requestMethod = "GET"
                setRequestProperty("User-Agent", "ZIP2APK-Builder/1.0 (Android)")
            }
        }.getOrNull()
    }

    private fun cleanCoordinate(raw: String): String {
        return raw.trim()
            .removePrefix("platform(")
            .removePrefix("enforcedPlatform(")
            .removeSuffix(")")
            .substringBefore(" (")
            .trim('"', '\'', ' ')
    }

    private fun isRedundantMultidex(group: String, artifact: String, minSdk: Int): Boolean {
        if (minSdk < 21) return false
        return (group == "androidx.multidex" && (artifact == "multidex" || artifact == "multidex-instrumentation")) ||
            (group == "com.android.support" && artifact == "multidex")
    }

    private fun formatCompactBytes(bytes: Long): String {
        if (bytes < 1024L) return "$bytes B"
        val kb = bytes / 1024.0
        if (kb < 1024.0) return String.format(java.util.Locale.US, "%.1f KB", kb)
        return String.format(java.util.Locale.US, "%.2f MB", kb / 1024.0)
    }
}
