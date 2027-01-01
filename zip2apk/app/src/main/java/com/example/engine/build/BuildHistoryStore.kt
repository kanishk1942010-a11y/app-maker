package com.example.engine.build

import com.example.model.BuildHistoryEntry
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Thread-safe persistent JSON store for completed on-device APK/AAB builds and re-signed packages.
 * Zero external database dependencies.
 */
class BuildHistoryStore(
    private val historyFile: File,
    private val maxEntries: Int = 50
) {
    private val lock = Any()

    fun loadAll(): List<BuildHistoryEntry> = synchronized(lock) {
        if (!historyFile.isFile) return emptyList()
        return runCatching {
            val arr = JSONArray(historyFile.readText(Charsets.UTF_8))
            buildList {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    add(
                        BuildHistoryEntry(
                            jobId = o.optString("jobId"),
                            appName = o.optString("appName"),
                            packageId = o.optString("packageId"),
                            inputKindLabel = o.optString("inputKindLabel"),
                            sourceFileName = o.optString("sourceFileName"),
                            primaryArtifactPath = o.optString("primaryArtifactPath"),
                            primaryArtifactName = o.optString("primaryArtifactName"),
                            variantLabel = o.optString("variantLabel"),
                            sizeBytes = o.optLong("sizeBytes"),
                            sha256 = o.optString("sha256"),
                            timestampMs = o.optLong("timestampMs"),
                            outputFolderPath = o.optString("outputFolderPath")
                        )
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    fun record(entry: BuildHistoryEntry): List<BuildHistoryEntry> = synchronized(lock) {
        val current = loadAll().filterNot { it.jobId == entry.jobId }
        val updated = (listOf(entry) + current).take(maxEntries)
        persist(updated)
        updated
    }

    fun remove(jobId: String, deleteOutputFolder: Boolean = false): List<BuildHistoryEntry> = synchronized(lock) {
        val all = loadAll()
        val target = all.firstOrNull { it.jobId == jobId }
        if (deleteOutputFolder && target != null && target.outputFolderPath.isNotBlank()) {
            runCatching { File(target.outputFolderPath).deleteRecursively() }
        }
        val updated = all.filterNot { it.jobId == jobId }
        persist(updated)
        updated
    }

    fun clearAll() = synchronized(lock) {
        runCatching { historyFile.delete() }
    }

    private fun persist(entries: List<BuildHistoryEntry>) {
        historyFile.parentFile?.mkdirs()
        val arr = JSONArray()
        for (e in entries) {
            arr.put(
                JSONObject().apply {
                    put("jobId", e.jobId)
                    put("appName", e.appName)
                    put("packageId", e.packageId)
                    put("inputKindLabel", e.inputKindLabel)
                    put("sourceFileName", e.sourceFileName)
                    put("primaryArtifactPath", e.primaryArtifactPath)
                    put("primaryArtifactName", e.primaryArtifactName)
                    put("variantLabel", e.variantLabel)
                    put("sizeBytes", e.sizeBytes)
                    put("sha256", e.sha256)
                    put("timestampMs", e.timestampMs)
                    put("outputFolderPath", e.outputFolderPath)
                }
            )
        }
        val tmp = File(historyFile.parentFile, "${historyFile.name}.tmp")
        tmp.writeText(arr.toString(2), Charsets.UTF_8)
        if (!tmp.renameTo(historyFile)) {
            historyFile.writeText(arr.toString(2), Charsets.UTF_8)
            tmp.delete()
        }
    }
}
