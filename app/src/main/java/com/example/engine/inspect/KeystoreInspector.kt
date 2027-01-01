package com.example.engine.inspect

import java.io.InputStream
import java.security.KeyStore
import java.security.MessageDigest
import java.security.cert.X509Certificate
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class KeystoreCertificateInfo(
    val alias: String,
    val subject: String,
    val issuer: String,
    val sha256Fingerprint: String,
    val validFrom: String,
    val validUntil: String,
    val isExpired: Boolean,
    val daysUntilExpiry: Long
)

data class KeystoreInspectionResult(
    val storeType: String,
    val aliases: List<String>,
    val certificates: List<KeystoreCertificateInfo>,
    val isDebugCertificate: Boolean
)

/**
 * Read-only X.509 keystore/certificate inspector.
 * Security rules:
 * - Passwords are used strictly in memory and cleared from char arrays after load.
 * - Never writes keystores or passwords to disk or logs.
 * - Never generates random replacement production keys.
 */
object KeystoreInspector {

    fun inspect(
        inputBytes: ByteArray,
        password: String,
        preferredType: String? = null
    ): Result<KeystoreInspectionResult> {
        val candidateTypes = listOfNotNull(preferredType, "PKCS12", "JKS", "BKS").distinct()
        val pwdChars = password.toCharArray()
        var lastError: Throwable? = null

        try {
            for (type in candidateTypes) {
                val attempt = runCatching {
                    val ks = KeyStore.getInstance(type)
                    inputBytes.inputStream().use { stream ->
                        ks.load(stream, pwdChars)
                    }
                    extractResult(ks, type)
                }
                if (attempt.isSuccess) return attempt
                lastError = attempt.exceptionOrNull()
            }
            return Result.failure(
                IllegalArgumentException(
                    "Unable to open keystore (wrong password or unsupported format). ${lastError?.message.orEmpty()}"
                )
            )
        } finally {
            pwdChars.fill('\u0000')
        }
    }

    fun inspectStream(input: InputStream, password: String): Result<KeystoreInspectionResult> =
        inspect(input.readBytes(), password)

    private fun extractResult(ks: KeyStore, type: String): KeystoreInspectionResult {
        val dateFmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        val nowMs = System.currentTimeMillis()
        val aliases = ks.aliases().toList().sorted()
        val certs = aliases.mapNotNull { alias ->
            val cert = ks.getCertificate(alias) as? X509Certificate ?: return@mapNotNull null
            val digest = MessageDigest.getInstance("SHA-256").digest(cert.encoded)
            val sha256 = digest.joinToString(":") { "%02X".format(it) }
            val notAfter = cert.notAfter.time
            val daysLeft = (notAfter - nowMs) / (1000L * 60L * 60L * 24L)
            KeystoreCertificateInfo(
                alias = alias,
                subject = cert.subjectX500Principal.name,
                issuer = cert.issuerX500Principal.name,
                sha256Fingerprint = sha256,
                validFrom = dateFmt.format(Date(cert.notBefore.time)),
                validUntil = dateFmt.format(Date(notAfter)),
                isExpired = notAfter < nowMs,
                daysUntilExpiry = daysLeft
            )
        }
        val isDebug = certs.any {
            it.alias.equals("androiddebugkey", ignoreCase = true) ||
                it.subject.contains("CN=Android Debug", ignoreCase = true)
        }
        return KeystoreInspectionResult(
            storeType = type,
            aliases = aliases,
            certificates = certs,
            isDebugCertificate = isDebug
        )
    }
}
