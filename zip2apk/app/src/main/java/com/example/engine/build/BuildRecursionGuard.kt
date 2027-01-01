package com.example.engine.build

import com.example.model.BuildMode
import com.example.model.BuildSessionContext
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Tracks active build sessions, parent/child lineage, maximum recursion depth,
 * duplicate active builds, and isolated output directories.
 *
 * Importantly, recursion protection ONLY blocks genuine recursive loops, exceeded
 * depth, or duplicate concurrent builds for the exact same project fingerprint and mode.
 * It NEVER blocks a legitimate first-time build of ZIP2APK Builder's own source code.
 */
object BuildRecursionGuard {

    const val DEFAULT_MAX_BUILD_DEPTH = 3
    const val SESSION_METADATA_FILE = "zip2apk-build-session.json"

    sealed interface GuardDecision {
        data class Allowed(val session: BuildSessionContext) : GuardDecision
        data class Rejected(val code: String, val reason: String) : GuardDecision
    }

    data class IncomingSessionMetadata(
        val sessionId: String?,
        val parentSessionId: String?,
        val depth: Int
    )

    private val lock = Any()
    private val random = SecureRandom()
    private val activeSessions = linkedMapOf<String, BuildSessionContext>()
    private val activeFingerprintKeys = mutableSetOf<String>()

    fun generateSessionId(nowMs: Long = System.currentTimeMillis()): String {
        val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(nowMs))
        val randBytes = ByteArray(4)
        random.nextBytes(randBytes)
        val hex = randBytes.joinToString("") { "%02x".format(it) }
        return "z2a_${ts}_$hex"
    }

    fun computeProjectFingerprint(
        applicationId: String?,
        namespace: String?,
        sourceSha256: String?
    ): String {
        val raw = "${applicationId.orEmpty().trim()}|${namespace.orEmpty().trim()}|${sourceSha256.orEmpty().trim()}"
        val digest = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    fun readIncomingSessionMetadata(projectRoot: File): IncomingSessionMetadata? {
        val metaFile = File(projectRoot, SESSION_METADATA_FILE)
        if (!metaFile.isFile) return null
        return runCatching {
            val json = JSONObject(metaFile.readText(Charsets.UTF_8))
            val sessionId = json.optString("sessionId").takeIf { it.isNotBlank() }
            val parentId = json.optString("parentSessionId").takeIf { it.isNotBlank() }
            val depth = json.optInt("depth", 0).coerceAtLeast(0)
            IncomingSessionMetadata(sessionId = sessionId, parentSessionId = parentId, depth = depth)
        }.getOrNull()
    }

    fun writeSessionMetadataJson(session: BuildSessionContext): String {
        return JSONObject().apply {
            put("sessionId", session.sessionId)
            put("parentSessionId", session.parentSessionId ?: JSONObject.NULL)
            put("depth", session.depth)
            put("maxDepth", session.maxDepth)
            put("projectFingerprint", session.projectFingerprint)
            put("isSelfSourceBuild", session.isSelfSourceBuild)
        }.toString(2)
    }

    fun resolveIsolatedOutputDir(baseBuildsDir: File, sessionId: String, mode: BuildMode): File {
        val safeSession = sessionId.replace(Regex("""[^A-Za-z0-9._-]"""), "_")
        val modeSlug = when (mode) {
            BuildMode.LOCAL_NATIVE_BUILD -> "local_native"
            BuildMode.CLOUD_GRADLE_BUILD -> "cloud_gradle"
            BuildMode.SOURCE_EXPORT_ONLY -> "source_export"
            BuildMode.DIAGNOSTIC_RECOVERY_APK -> "diagnostic_recovery"
        }
        return File(baseBuildsDir, "$safeSession/$modeSlug")
    }

    fun acquire(
        requestedSessionId: String? = null,
        parentSessionId: String? = null,
        incomingDepth: Int = 0,
        maxDepth: Int = DEFAULT_MAX_BUILD_DEPTH,
        projectFingerprint: String,
        mode: BuildMode,
        baseBuildsDir: File,
        isSelfSourceBuild: Boolean
    ): GuardDecision = synchronized(lock) {
        val effectiveSessionId = requestedSessionId?.takeIf { it.isNotBlank() } ?: generateSessionId()
        val effectiveDepth = incomingDepth.coerceAtLeast(0)
        val clampedMaxDepth = maxDepth.coerceAtLeast(1)

        if (effectiveDepth >= clampedMaxDepth) {
            return GuardDecision.Rejected(
                code = "MAX_BUILD_DEPTH_EXCEEDED",
                reason = "Recursive build depth ($effectiveDepth) reached maximum allowed limit ($clampedMaxDepth)."
            )
        }

        if (effectiveSessionId in activeSessions) {
            return GuardDecision.Rejected(
                code = "RECURSIVE_SESSION_LOOP",
                reason = "Build session '$effectiveSessionId' is already active (self-invocation loop detected)."
            )
        }

        if (!parentSessionId.isNullOrBlank()) {
            var cursor: String? = parentSessionId
            val visited = mutableSetOf<String>()
            while (cursor != null) {
                if (cursor == effectiveSessionId || !visited.add(cursor)) {
                    return GuardDecision.Rejected(
                        code = "ANCESTOR_SESSION_CYCLE",
                        reason = "Build session cycle detected involving session '$cursor'."
                    )
                }
                cursor = activeSessions[cursor]?.parentSessionId
            }
        }

        val fpKey = "$mode|$projectFingerprint"
        if (projectFingerprint.isNotBlank() && fpKey in activeFingerprintKeys) {
            return GuardDecision.Rejected(
                code = "DUPLICATE_ACTIVE_BUILD",
                reason = "An identical ${mode.label} is already running for this project."
            )
        }

        val isolatedDir = resolveIsolatedOutputDir(baseBuildsDir, effectiveSessionId, mode)
        val ctx = BuildSessionContext(
            sessionId = effectiveSessionId,
            parentSessionId = parentSessionId?.takeIf { it.isNotBlank() },
            depth = effectiveDepth,
            maxDepth = clampedMaxDepth,
            projectFingerprint = projectFingerprint,
            outputIsolationDir = isolatedDir.absolutePath,
            isSelfSourceBuild = isSelfSourceBuild
        )
        activeSessions[effectiveSessionId] = ctx
        if (projectFingerprint.isNotBlank()) {
            activeFingerprintKeys.add(fpKey)
        }
        return GuardDecision.Allowed(ctx)
    }

    fun release(session: BuildSessionContext?, mode: BuildMode) {
        if (session == null) return
        synchronized(lock) {
            activeSessions.remove(session.sessionId)
            if (session.projectFingerprint.isNotBlank()) {
                activeFingerprintKeys.remove("$mode|${session.projectFingerprint}")
            }
        }
    }

    fun activeCount(): Int = synchronized(lock) { activeSessions.size }

    fun resetForTesting() {
        synchronized(lock) {
            activeSessions.clear()
            activeFingerprintKeys.clear()
        }
    }
}
