package com.example.engine.gradle

import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest
import java.util.zip.ZipFile

/**
 * Scans classpath JARs for duplicate `.class` definitions before D8/R8 runs.
 *
 * Handles the common Google Guava conflict automatically: when `guava` is present on the
 * classpath alongside `listenablefuture-1.0.jar` (or any JAR whose only Guava class is
 * `ListenableFuture`), the redundant `listenablefuture-1.0` JAR is excluded cleanly.
 * Any remaining real duplicate class conflict across distinct JARs is reported with the
 * exact class name(s) and JAR filename(s).
 */
object DuplicateClassScanner {

    private const val LISTENABLE_FUTURE_CLASS = "com/google/common/util/concurrent/ListenableFuture.class"

    data class DuplicateClassConflict(
        val classEntry: String,
        val jarNames: List<String>
    ) {
        val displayClassName: String
            get() = classEntry.removeSuffix(".class").replace('/', '.')
    }

    data class ScanResult(
        val filteredJars: List<File>,
        val excludedJars: List<File>,
        val exclusionReasons: List<String>,
        val conflicts: List<DuplicateClassConflict>,
        val totalConflictCount: Int
    ) {
        val hasConflicts: Boolean get() = totalConflictCount > 0
    }

    fun scanAndFilter(jars: List<File>): ScanResult {
        val distinctByPath = jars.filter { it.isFile }.distinctBy { runCatching { it.canonicalPath }.getOrDefault(it.absolutePath) }
        val excluded = mutableListOf<File>()
        val reasons = mutableListOf<String>()

        // 1. Deduplicate byte-identical JARs (same SHA-256).
        val seenHashes = mutableMapOf<String, File>()
        val uniqueByContent = mutableListOf<File>()
        for (jar in distinctByPath) {
            val hash = sha256Quick(jar)
            val prev = seenHashes[hash]
            if (prev != null) {
                excluded.add(jar)
                reasons.add("Excluded byte-identical duplicate JAR '${jar.name}' (matches '${prev.name}').")
            } else {
                seenHashes[hash] = jar
                uniqueByContent.add(jar)
            }
        }

        // 2. Inspect class entries for each remaining JAR.
        val jarClasses = linkedMapOf<File, Set<String>>()
        val jarNamesByClass = linkedMapOf<String, MutableList<File>>()
        for (jar in uniqueByContent) {
            val classes = readClassEntries(jar)
            jarClasses[jar] = classes
            for (cls in classes) {
                jarNamesByClass.getOrPut(cls) { mutableListOf() }.add(jar)
            }
        }

        // 3. Auto-exclude redundant listenablefuture-1.0 when Guava (or another fuller JAR) also defines ListenableFuture.
        val lfOwners = jarNamesByClass[LISTENABLE_FUTURE_CLASS].orEmpty()
        val hasFullGuava = lfOwners.any { jar ->
            val nameLower = jar.name.lowercase()
            val classes = jarClasses[jar].orEmpty()
            (nameLower.contains("guava") && !nameLower.contains("listenablefuture")) ||
                (classes.size > 10 && classes.any { it.startsWith("com/google/common/") && it != LISTENABLE_FUTURE_CLASS })
        }
        val excludedSet = mutableSetOf<File>()
        if (hasFullGuava) {
            for (jar in lfOwners) {
                if (isRedundantListenableFutureJar(jar, jarClasses[jar].orEmpty())) {
                    excludedSet.add(jar)
                    excluded.add(jar)
                    reasons.add(
                        "Excluded '${jar.name}' because full Guava already provides " +
                            "com.google.common.util.concurrent.ListenableFuture."
                    )
                }
            }
        }

        val finalJars = uniqueByContent.filterNot { it in excludedSet }

        // 4. Recompute remaining real duplicate classes across distinct JARs.
        val remainingOwners = linkedMapOf<String, MutableList<File>>()
        for (jar in finalJars) {
            for (cls in jarClasses[jar].orEmpty()) {
                remainingOwners.getOrPut(cls) { mutableListOf() }.add(jar)
            }
        }

        val allConflicts = remainingOwners.entries
            .filter { it.value.size > 1 }
            .map { (cls, owners) ->
                DuplicateClassConflict(
                    classEntry = cls,
                    jarNames = owners.map { formatJarLabel(it) }
                )
            }

        return ScanResult(
            filteredJars = finalJars,
            excludedJars = excluded,
            exclusionReasons = reasons,
            conflicts = allConflicts.take(30),
            totalConflictCount = allConflicts.size
        )
    }

    fun formatConflictReport(result: ScanResult): String = buildString {
        appendLine("Duplicate class(es) detected before D8 (${result.totalConflictCount} total):")
        result.conflicts.take(15).forEachIndexed { idx, conflict ->
            appendLine("${idx + 1}. ${conflict.displayClassName} -> ${conflict.jarNames.joinToString(", ")}")
        }
        if (result.totalConflictCount > 15) {
            appendLine("... and ${result.totalConflictCount - 15} more duplicate class(es).")
        }
    }.trim()

    fun isRedundantListenableFutureJar(jar: File, classes: Set<String> = emptySet()): Boolean {
        val nameLower = jar.name.lowercase()
        val pathLower = jar.absolutePath.lowercase().replace('\\', '/')
        if (nameLower.startsWith("listenablefuture-1.") ||
            pathLower.contains("/com/google/guava/listenablefuture/1.")
        ) {
            return true
        }
        if (nameLower.contains("listenablefuture") && classes.isNotEmpty() && classes.all { it == LISTENABLE_FUTURE_CLASS }) {
            return true
        }
        return false
    }

    private fun readClassEntries(jar: File): Set<String> {
        val out = linkedSetOf<String>()
        runCatching {
            ZipFile(jar).use { zf ->
                val entries = zf.entries()
                while (entries.hasMoreElements()) {
                    val name = entries.nextElement().name
                    if (shouldIgnoreClassEntry(name)) continue
                    out.add(name)
                }
            }
        }
        return out
    }

    internal fun shouldIgnoreClassEntry(entryName: String): Boolean {
        if (!entryName.endsWith(".class")) return true
        if (entryName.startsWith("META-INF/")) return true
        val simple = entryName.substringAfterLast('/')
        if (simple == "module-info.class" || simple == "package-info.class") return true
        if (simple == "R.class" || simple.startsWith("R$")) return true
        return false
    }

    private fun formatJarLabel(jar: File): String {
        val parent = jar.parentFile?.name
        return if (jar.name == "classes.jar" && !parent.isNullOrBlank()) {
            "$parent/${jar.name}"
        } else {
            jar.name
        }
    }

    private fun sha256Quick(file: File): String {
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
