package com.example.engine.cloud

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import com.example.engine.gradle.ArtifactVerifier
import com.example.engine.signing.LocalApkSigner
import com.example.model.BuildSessionContext
import com.example.model.CloudBuildConfig
import com.example.model.CloudBuildSnapshot
import kotlinx.coroutines.delay
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream

/**
 * Genuine GitHub Actions cloud build client using standard HTTPS HttpURLConnection.
 *
 * Security safeguards:
 * - Enforces HTTPS-only connections restricted to api.github.com (and GitHub artifact CDN redirects).
 * - Never hardcodes, persists, or logs GitHub access tokens.
 * - Validates owner/repo/branch/workflow identifiers before constructing API paths.
 * - Protects all ZIP extractions against Zip Slip path traversal.
 * - Never fabricates a successful build, run ID, signature verification, or APK metadata.
 */
class GitHubActionsCloudBuilder(
    private val artifactVerifier: ArtifactVerifier = ArtifactVerifier(),
    private val apkSigner: LocalApkSigner = LocalApkSigner(),
    private val apiBaseUrl: String = "https://api.github.com"
) {

    data class VerifiedApkMetadata(
        val apkFile: File,
        val sizeBytes: Long,
        val sha256: String,
        val signatureVerified: Boolean,
        val signatureScheme: String,
        val signerSha256: String?,
        val packageName: String?,
        val versionName: String?,
        val versionCode: Long?,
        val errors: List<String>
    )

    sealed interface CloudBuildOutcome {
        data class Success(
            val snapshot: CloudBuildSnapshot,
            val debugApk: VerifiedApkMetadata?,
            val releaseApk: VerifiedApkMetadata?,
            val logs: List<String>,
            val logFile: File?
        ) : CloudBuildOutcome

        data class Failure(
            val errorMessage: String,
            val snapshot: CloudBuildSnapshot?,
            val logs: List<String>
        ) : CloudBuildOutcome
    }

    private data class HttpResult(
        val statusCode: Int,
        val body: String,
        val locationHeader: String? = null
    )

    private val OWNER_REPO_REGEX = Regex("""^[A-Za-z0-9._-]+$""")
    private val BRANCH_REGEX = Regex("""^[A-Za-z0-9._/-]+$""")
    private val WORKFLOW_REGEX = Regex("""^[A-Za-z0-9._-]+\.(?:yml|yaml)$""")

    fun validateConfig(config: CloudBuildConfig): String? {
        val owner = config.owner.trim()
        val repo = config.repo.trim()
        val branch = config.branch.trim()
        val workflow = config.workflowFile.trim()

        if (owner.isEmpty() || !OWNER_REPO_REGEX.matches(owner)) {
            return "Invalid GitHub repository owner."
        }
        if (repo.isEmpty() || !OWNER_REPO_REGEX.matches(repo)) {
            return "Invalid GitHub repository name."
        }
        if (branch.isEmpty() || !BRANCH_REGEX.matches(branch) || branch.contains("..")) {
            return "Invalid Git branch name."
        }
        if (workflow.isEmpty() || !WORKFLOW_REGEX.matches(workflow)) {
            return "Invalid workflow filename (expected e.g. android-build.yml)."
        }
        return null
    }

    suspend fun runRealCloudBuild(
        context: Context?,
        token: String,
        config: CloudBuildConfig,
        session: BuildSessionContext,
        outputDir: File,
        pollIntervalMs: Long = 8_000L,
        maxPollAttempts: Int = 90,
        onStatus: (CloudBuildSnapshot, String) -> Unit,
        onLog: (String) -> Unit
    ): CloudBuildOutcome {
        val cleanToken = token.trim()
        if (cleanToken.isEmpty()) {
            return CloudBuildOutcome.Failure(
                errorMessage = "GitHub Personal Access Token is missing. Add a fine-grained PAT with Actions (read/write) & Contents (read) in Settings.",
                snapshot = null,
                logs = emptyList()
            )
        }
        validateConfig(config)?.let { err ->
            return CloudBuildOutcome.Failure(err, null, listOf("[cloud-ERROR] $err"))
        }

        val logs = mutableListOf<String>()
        fun record(line: String) {
            logs.add(line)
            onLog(line)
        }

        val owner = config.owner.trim()
        val repo = config.repo.trim()
        val branch = config.branch.trim()
        val workflow = config.workflowFile.trim()
        var snapshot = CloudBuildSnapshot(
            owner = owner,
            repo = repo,
            branch = branch,
            workflowFile = workflow,
            status = "validating"
        )
        onStatus(snapshot, "Verifying GitHub repository & workflow...")
        record("[cloud] Target: $owner/$repo@$branch ($workflow) | session=${session.sessionId} depth=${session.depth}/${session.maxDepth}")

        // 1. Validate workflow exists and credentials are accepted.
        val workflowCheck = httpRequest(
            urlStr = "$apiBaseUrl/repos/$owner/$repo/actions/workflows/$workflow",
            method = "GET",
            token = cleanToken
        )
        if (workflowCheck.statusCode !in 200..299) {
            val msg = formatHttpFailure("Workflow lookup", workflowCheck.statusCode, workflowCheck.body)
            record("[cloud-ERROR] $msg")
            return CloudBuildOutcome.Failure(msg, snapshot.copy(status = "failed"), logs)
        }

        // 2. Trigger real workflow_dispatch.
        val triggeredAtMs = System.currentTimeMillis()
        snapshot = snapshot.copy(status = "dispatching")
        onStatus(snapshot, "Triggering GitHub Actions workflow...")

        val inputsPayload = JSONObject().apply {
            put("ref", branch)
            put("inputs", JSONObject().apply {
                put("build_variant", config.buildVariant.ifBlank { "debug" })
                put("session_id", session.sessionId)
                put("parent_session_id", session.parentSessionId ?: "")
                put("build_depth", session.depth.toString())
            })
        }
        var dispatchResp = httpRequest(
            urlStr = "$apiBaseUrl/repos/$owner/$repo/actions/workflows/$workflow/dispatches",
            method = "POST",
            token = cleanToken,
            jsonBody = inputsPayload.toString()
        )
        // If the remote workflow doesn't declare optional dispatch inputs, retry with ref-only payload.
        if (dispatchResp.statusCode == 422 && dispatchResp.body.contains("Unexpected inputs", ignoreCase = true)) {
            record("[cloud] Remote workflow does not declare custom inputs; retrying ref-only dispatch...")
            val refOnlyPayload = JSONObject().apply { put("ref", branch) }
            dispatchResp = httpRequest(
                urlStr = "$apiBaseUrl/repos/$owner/$repo/actions/workflows/$workflow/dispatches",
                method = "POST",
                token = cleanToken,
                jsonBody = refOnlyPayload.toString()
            )
        }
        if (dispatchResp.statusCode !in 200..299) {
            val msg = formatHttpFailure("Workflow dispatch", dispatchResp.statusCode, dispatchResp.body)
            record("[cloud-ERROR] $msg")
            return CloudBuildOutcome.Failure(msg, snapshot.copy(status = "failed"), logs)
        }
        record("[cloud] Dispatched workflow successfully. Waiting for GitHub Actions run ID...")

        // 3. Locate newly created real workflow run ID.
        var runId: Long? = null
        var attempt = 0
        while (runId == null && attempt < 15) {
            attempt++
            delay(minOf(pollIntervalMs, 5_000L))
            val runsResp = httpRequest(
                urlStr = "$apiBaseUrl/repos/$owner/$repo/actions/workflows/$workflow/runs?event=workflow_dispatch&branch=$branch&per_page=10",
                method = "GET",
                token = cleanToken
            )
            if (runsResp.statusCode in 200..299) {
                runCatching {
                    val runsArr = JSONObject(runsResp.body).optJSONArray("workflow_runs")
                    if (runsArr != null) {
                        for (i in 0 until runsArr.length()) {
                            val runObj = runsArr.getJSONObject(i)
                            val createdIso = runObj.optString("created_at")
                            val createdMs = parseIso8601UtcMillis(createdIso) ?: 0L
                            // Allow 10s clock skew between device and GitHub.
                            if (createdMs >= triggeredAtMs - 10_000L) {
                                runId = runObj.optLong("id")
                                snapshot = snapshot.copy(
                                    runId = runId,
                                    runNumber = runObj.optInt("run_number"),
                                    htmlUrl = runObj.optString("html_url").takeIf { it.isNotBlank() },
                                    status = runObj.optString("status", "queued"),
                                    conclusion = runObj.optString("conclusion").takeIf { it.isNotBlank() && it != "null" }
                                )
                                break
                            }
                        }
                    }
                }
            }
        }
        val activeRunId = runId ?: run {
            val msg = "Workflow was dispatched, but GitHub did not expose a new run ID within timeout."
            record("[cloud-ERROR] $msg")
            return CloudBuildOutcome.Failure(msg, snapshot, logs)
        }
        record("[cloud] Tracking workflow run #$activeRunId (${snapshot.htmlUrl ?: ""})")
        onStatus(snapshot, "Monitoring GitHub Actions run #$activeRunId...")

        // 4. Poll real workflow execution until completion.
        var pollCount = 0
        while (snapshot.status != "completed" && pollCount < maxPollAttempts) {
            pollCount++
            val runResp = httpRequest(
                urlStr = "$apiBaseUrl/repos/$owner/$repo/actions/runs/$activeRunId",
                method = "GET",
                token = cleanToken
            )
            if (runResp.statusCode in 200..299) {
                val obj = JSONObject(runResp.body)
                snapshot = snapshot.copy(
                    status = obj.optString("status", snapshot.status),
                    conclusion = obj.optString("conclusion").takeIf { it.isNotBlank() && it != "null" },
                    htmlUrl = obj.optString("html_url").takeIf { it.isNotBlank() } ?: snapshot.htmlUrl,
                    runNumber = obj.optInt("run_number", snapshot.runNumber ?: 0).takeIf { it > 0 }
                )
                onStatus(snapshot, "Run #$activeRunId: ${snapshot.status}${snapshot.conclusion?.let { " ($it)" } ?: ""}")
                if (snapshot.status == "completed") break
            }
            delay(pollIntervalMs)
        }

        if (snapshot.status != "completed") {
            val msg = "Timed out monitoring GitHub Actions run #$activeRunId (last status: ${snapshot.status})."
            record("[cloud-ERROR] $msg")
            return CloudBuildOutcome.Failure(msg, snapshot, logs)
        }

        // 5. Fetch real Gradle logs archive from GitHub Actions.
        outputDir.mkdirs()
        val logFile = File(outputDir, "github_run_${activeRunId}_gradle.log")
        val extractedLogs = fetchAndSaveWorkflowLogs(
            owner = owner,
            repo = repo,
            runId = activeRunId,
            token = cleanToken,
            outLogFile = logFile
        )
        extractedLogs.forEach { record(it) }

        if (snapshot.conclusion != "success") {
            val msg = "GitHub Actions run #$activeRunId finished with conclusion '${snapshot.conclusion ?: "unknown"}'."
            record("[cloud-ERROR] $msg")
            return CloudBuildOutcome.Failure(
                errorMessage = msg,
                snapshot = snapshot.copy(logsExcerpt = extractedLogs.takeLast(120)),
                logs = logs
            )
        }

        // 6. Retrieve and extract real APK artifact.
        onStatus(snapshot, "Downloading APK artifact from run #$activeRunId...")
        val artifactsResp = httpRequest(
            urlStr = "$apiBaseUrl/repos/$owner/$repo/actions/runs/$activeRunId/artifacts",
            method = "GET",
            token = cleanToken
        )
        if (artifactsResp.statusCode !in 200..299) {
            val msg = formatHttpFailure("Artifacts lookup", artifactsResp.statusCode, artifactsResp.body)
            record("[cloud-ERROR] $msg")
            return CloudBuildOutcome.Failure(msg, snapshot, logs)
        }
        val artifactsArr = JSONObject(artifactsResp.body).optJSONArray("artifacts")
        if (artifactsArr == null || artifactsArr.length() == 0) {
            val msg = "Workflow succeeded, but no downloadable APK artifacts were uploaded."
            record("[cloud-ERROR] $msg")
            return CloudBuildOutcome.Failure(msg, snapshot, logs)
        }

        val preferredName = config.artifactName.trim()
        var chosenObj: JSONObject? = null
        for (i in 0 until artifactsArr.length()) {
            val item = artifactsArr.getJSONObject(i)
            val name = item.optString("name")
            if (item.optBoolean("expired", false)) continue
            if (preferredName.isNotEmpty() && name.equals(preferredName, ignoreCase = true)) {
                chosenObj = item
                break
            }
            if (chosenObj == null && name.contains("apk", ignoreCase = true)) {
                chosenObj = item
            }
        }
        if (chosenObj == null) {
            chosenObj = artifactsArr.getJSONObject(0)
        }
        val artifactId = chosenObj.optLong("id")
        val artifactName = chosenObj.optString("name")
        val artifactZip = File(outputDir, "artifact_${artifactId}.zip")
        val apkExtractDir = File(outputDir, "extracted_apks").apply {
            deleteRecursively()
            mkdirs()
        }

        val downloadOk = downloadAuthorizedFile(
            urlStr = "$apiBaseUrl/repos/$owner/$repo/actions/artifacts/$artifactId/zip",
            token = cleanToken,
            destFile = artifactZip
        )
        if (!downloadOk) {
            val msg = "Failed to download artifact '$artifactName' (id=$artifactId) from GitHub Actions."
            record("[cloud-ERROR] $msg")
            return CloudBuildOutcome.Failure(msg, snapshot, logs)
        }
        val extractedApks = extractApksSafely(artifactZip, apkExtractDir)
        if (extractedApks.isEmpty()) {
            val msg = "Downloaded artifact '$artifactName' contained no .apk files."
            record("[cloud-ERROR] $msg")
            return CloudBuildOutcome.Failure(msg, snapshot, logs)
        }

        // 7. Independently verify signature, SHA-256, and package metadata for each APK.
        val verifiedList = extractedApks.map { verifyDownloadedApk(context, it) }
        val debugMeta = verifiedList.firstOrNull { it.apkFile.name.contains("debug", ignoreCase = true) }
        val releaseMeta = verifiedList.firstOrNull { it.apkFile.name.contains("release", ignoreCase = true) }
            ?: if (debugMeta == null) verifiedList.firstOrNull() else null
        val primaryMeta = releaseMeta ?: debugMeta

        val finalSnapshot = snapshot.copy(
            artifactId = artifactId,
            artifactName = artifactName,
            apkPackageName = primaryMeta?.packageName,
            apkVersionName = primaryMeta?.versionName,
            apkVersionCode = primaryMeta?.versionCode,
            logsExcerpt = extractedLogs.takeLast(120)
        )
        if (primaryMeta == null || !primaryMeta.signatureVerified) {
            val reason = primaryMeta?.errors?.joinToString("; ")
                ?.ifBlank { "APK signature verification failed." }
                ?: "No valid signed APK found in artifact."
            record("[cloud-ERROR] Verification failed: $reason")
            return CloudBuildOutcome.Failure(reason, finalSnapshot, logs)
        }

        record("[cloud] Verified APK: ${primaryMeta.apkFile.name} (${primaryMeta.sizeBytes} bytes, SHA-256=${primaryMeta.sha256})")
        record("[cloud] Package: ${primaryMeta.packageName ?: "unknown"} v${primaryMeta.versionName ?: "?"} (${primaryMeta.versionCode ?: 0})")
        record("[cloud] Signature: ${primaryMeta.signatureScheme} | Cert SHA-256=${primaryMeta.signerSha256 ?: "unknown"}")

        return CloudBuildOutcome.Success(
            snapshot = finalSnapshot,
            debugApk = debugMeta,
            releaseApk = releaseMeta,
            logs = logs,
            logFile = logFile.takeIf { it.isFile }
        )
    }

    fun verifyDownloadedApk(context: Context?, apkFile: File): VerifiedApkMetadata {
        val structCheck = artifactVerifier.verifyApk(apkFile)
        val sigCheck = apkSigner.verifySignedApk(apkFile)
        val sha = sha256Of(apkFile)

        var pkgName: String? = null
        var verName: String? = null
        var verCode: Long? = null
        if (context != null) {
            runCatching {
                val pm = context.packageManager
                @Suppress("DEPRECATION")
                val pkgInfo = pm.getPackageArchiveInfo(apkFile.absolutePath, 0)
                if (pkgInfo != null) {
                    pkgName = pkgInfo.packageName
                    verName = pkgInfo.versionName
                    verCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                        pkgInfo.longVersionCode
                    } else {
                        @Suppress("DEPRECATION")
                        pkgInfo.versionCode.toLong()
                    }
                }
            }
        }
        val errors = buildList {
            if (!structCheck.isValid) add(structCheck.reason)
            if (!sigCheck.verified) addAll(sigCheck.errors.ifEmpty { listOf(sigCheck.schemeSummary) })
        }
        return VerifiedApkMetadata(
            apkFile = apkFile,
            sizeBytes = apkFile.length(),
            sha256 = sha,
            signatureVerified = structCheck.isValid && sigCheck.verified,
            signatureScheme = sigCheck.schemeSummary,
            signerSha256 = sigCheck.signerSha256,
            packageName = pkgName,
            versionName = verName,
            versionCode = verCode,
            errors = errors
        )
    }

    private fun fetchAndSaveWorkflowLogs(
        owner: String,
        repo: String,
        runId: Long,
        token: String,
        outLogFile: File
    ): List<String> {
        val tmpZip = File(outLogFile.parentFile, "run_${runId}_logs.zip")
        return try {
            val ok = downloadAuthorizedFile(
                urlStr = "$apiBaseUrl/repos/$owner/$repo/actions/runs/$runId/logs",
                token = token,
                destFile = tmpZip
            )
            if (!ok || !tmpZip.isFile) return listOf("[cloud] Unable to download workflow log archive.")
            val lines = mutableListOf<String>()
            ZipFile(tmpZip).use { zf ->
                zf.entries().asSequence()
                    .filter { !it.isDirectory && it.name.endsWith(".txt", ignoreCase = true) }
                    .sortedBy { it.name }
                    .forEach { entry ->
                        lines.add("=== ${entry.name} ===")
                        zf.getInputStream(entry).bufferedReader(Charsets.UTF_8).useLines { seq ->
                            seq.forEach { line -> lines.add(line) }
                        }
                    }
            }
            outLogFile.writeText(lines.joinToString("\n"), Charsets.UTF_8)
            lines.takeLast(500)
        } catch (t: Throwable) {
            listOf("[cloud] Failed to extract workflow logs: ${t.message ?: t::class.java.simpleName}")
        } finally {
            tmpZip.delete()
        }
    }

    private fun extractApksSafely(zipFile: File, destDir: File): List<File> {
        val outFiles = mutableListOf<File>()
        val destCanonical = destDir.canonicalFile
        val destPrefix = destCanonical.path + File.separator
        ZipInputStream(zipFile.inputStream().buffered()).use { zis ->
            val buf = ByteArray(16 * 1024)
            while (true) {
                val entry = zis.nextEntry ?: break
                if (entry.isDirectory || !entry.name.endsWith(".apk", ignoreCase = true)) {
                    zis.closeEntry()
                    continue
                }
                val safeName = File(entry.name).name.replace(Regex("""[^A-Za-z0-9._-]"""), "_")
                val target = File(destDir, safeName).canonicalFile
                if (!target.path.startsWith(destPrefix)) {
                    zis.closeEntry()
                    continue
                }
                BufferedOutputStream(FileOutputStream(target), 16 * 1024).use { out ->
                    while (true) {
                        val read = zis.read(buf)
                        if (read <= 0) break
                        out.write(buf, 0, read)
                    }
                }
                outFiles.add(target)
                zis.closeEntry()
            }
        }
        return outFiles
    }

    private fun httpRequest(
        urlStr: String,
        method: String,
        token: String,
        jsonBody: String? = null
    ): HttpResult {
        val url = URL(urlStr)
        require(isAllowedGitHubUrl(url)) { "Blocked disallowed URL host or scheme: ${url.protocol}://${url.host}" }
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 15_000
            readTimeout = 30_000
            instanceFollowRedirects = false
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("Authorization", "Bearer $token")
            setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
            setRequestProperty("User-Agent", "ZIP2APK-Builder-CloudClient")
            if (jsonBody != null) {
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
            }
        }
        return try {
            if (jsonBody != null) {
                conn.outputStream.use { it.write(jsonBody.toByteArray(Charsets.UTF_8)) }
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            HttpResult(code, body, conn.getHeaderField("Location"))
        } catch (t: Throwable) {
            HttpResult(0, t.message ?: t::class.java.simpleName)
        } finally {
            conn.disconnect()
        }
    }

    private fun downloadAuthorizedFile(
        urlStr: String,
        token: String,
        destFile: File
    ): Boolean {
        var currentUrl = urlStr
        var sendAuth = true
        repeat(4) {
            val url = URL(currentUrl)
            if (!isAllowedGitHubUrl(url)) return false
            val conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 20_000
                readTimeout = 120_000
                instanceFollowRedirects = false
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("User-Agent", "ZIP2APK-Builder-CloudClient")
                if (sendAuth) {
                    setRequestProperty("Authorization", "Bearer $token")
                }
            }
            try {
                val code = conn.responseCode
                if (code in 300..399) {
                    val loc = conn.getHeaderField("Location") ?: return false
                    currentUrl = loc
                    // Do not forward GitHub Bearer token to pre-signed CDN redirect hosts.
                    sendAuth = false
                } else if (code in 200..299) {
                    destFile.parentFile?.mkdirs()
                    conn.inputStream.use { input ->
                        FileOutputStream(destFile).use { out ->
                            input.copyTo(out, bufferSize = 32 * 1024)
                        }
                    }
                    return true
                } else {
                    return false
                }
            } finally {
                conn.disconnect()
            }
        }
        return false
    }

    internal fun isAllowedGitHubUrl(url: URL): Boolean {
        if (!url.protocol.equals("https", ignoreCase = true)) return false
        val host = url.host.lowercase()
        return host == "api.github.com" ||
            host == "github.com" ||
            host == "codeload.github.com" ||
            host.endsWith(".githubusercontent.com") ||
            host.endsWith(".blob.core.windows.net")
    }

    private fun formatHttpFailure(action: String, statusCode: Int, body: String): String {
        val snippet = body.take(260).replace('\n', ' ')
        return when (statusCode) {
            0 -> "$action network error: $snippet"
            401, 403 -> "$action rejected (HTTP $statusCode). Check your GitHub PAT scopes (Actions write, Contents read)."
            404 -> "$action not found (HTTP 404). Verify owner/repo, branch, and workflow file path."
            else -> "$action failed (HTTP $statusCode): $snippet"
        }
    }

    private fun parseIso8601UtcMillis(raw: String): Long? = runCatching {
        java.time.Instant.parse(raw).toEpochMilli()
    }.getOrNull()

    private fun sha256Of(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(16 * 1024)
            while (true) {
                val read = input.read(buf)
                if (read <= 0) break
                digest.update(buf, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
