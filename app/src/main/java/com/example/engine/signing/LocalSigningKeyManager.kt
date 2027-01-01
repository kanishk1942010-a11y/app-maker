package com.example.engine.signing

import java.io.ByteArrayOutputStream
import java.io.File
import java.math.BigInteger
import java.nio.charset.StandardCharsets
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.Properties
import java.util.TimeZone

/**
 * Pure-JVM / Android-ART compatible ASN.1 DER X.509 v3 self-signed certificate generator
 * and automatic local .jks keystore manager (stored in PKCS#12 format with .jks extension,
 * compatible with Android ART, Java 9+ keytool, apksigner, and Gradle).
 */
class LocalSigningKeyManager {

    data class LocalSigningIdentity(
        val keystoreFile: File,
        val alias: String,
        val privateKey: PrivateKey,
        val certificate: X509Certificate,
        val sha256Fingerprint: String,
        val reusedExisting: Boolean = false,
        val isCustomKeystore: Boolean = false,
        val certificateChain: List<X509Certificate> = listOf(certificate)
    )

    data class CustomKeystoreSummary(
        val fileName: String,
        val alias: String,
        val sha256Fingerprint: String
    )

    fun ensureLocalUploadJks(
        keystoreFile: File,
        alias: String = DEFAULT_ALIAS,
        forceRegenerate: Boolean = false
    ): LocalSigningIdentity {
        val parentDir = keystoreFile.parentFile ?: File(".")
        parentDir.mkdirs()
        val configFile = File(parentDir, "${keystoreFile.nameWithoutExtension}_config.properties")
        val password = loadOrCreateStorePassword(configFile)

        if (!forceRegenerate && keystoreFile.isFile && keystoreFile.length() > 0L) {
            val loaded = loadExistingKeystoreIdentity(keystoreFile, alias, password)
            if (loaded != null) {
                val issues = validateCertificateForPlayStore(loaded.certificate)
                if (issues.isEmpty()) {
                    return loaded
                }
                // Back up an expired, weak, or UTCTime-corrupted certificate (e.g. 2051 decoded as 1951)
                // instead of silently producing Play-Console-rejected signatures.
                val backupFile = File(parentDir, "${keystoreFile.name}.expired_${System.currentTimeMillis()}")
                runCatching { keystoreFile.copyTo(backupFile, overwrite = true) }
            } else {
                // Keep a backup of the unreadable file instead of silently erasing user identity
                val backupFile = File(parentDir, "${keystoreFile.name}.corrupt_${System.currentTimeMillis()}")
                runCatching { keystoreFile.copyTo(backupFile, overwrite = true) }
            }
        }

        val ks = KeyStore.getInstance("PKCS12")
        val keyPairGenerator = KeyPairGenerator.getInstance("RSA")
        keyPairGenerator.initialize(2048)
        val keyPair = keyPairGenerator.generateKeyPair()
        val cert = createSelfSignedCertificate(keyPair, commonName = "ZIP2APK Local Upload Signer")

        ks.load(null, password)
        ks.setKeyEntry(alias, keyPair.private, password, arrayOf(cert))

        val tempFile = File(parentDir, "${keystoreFile.name}.tmp_${System.nanoTime()}")
        tempFile.outputStream().use { ks.store(it, password) }
        if (!tempFile.renameTo(keystoreFile)) {
            tempFile.copyTo(keystoreFile, overwrite = true)
            tempFile.delete()
        }

        return LocalSigningIdentity(
            keystoreFile = keystoreFile,
            alias = alias,
            privateKey = keyPair.private,
            certificate = cert,
            sha256Fingerprint = sha256Hex(cert.encoded),
            reusedExisting = false
        )
    }

    fun importCustomKeystore(
        sourceFile: File,
        destFile: File,
        storePassword: String,
        alias: String? = null,
        keyPassword: String? = null,
        displayName: String = sourceFile.name
    ): Result<LocalSigningIdentity> = runCatching {
        require(sourceFile.isFile && sourceFile.length() > 0L) {
            "Selected keystore file is missing or empty."
        }
        require(storePassword.isNotEmpty()) {
            "Keystore password is required."
        }
        val storeChars = storePassword.toCharArray()
        val keyChars = (keyPassword?.takeIf { it.isNotEmpty() } ?: storePassword).toCharArray()
        val identity = loadKeystoreWithPasswords(
            keystoreFile = sourceFile,
            preferredAlias = alias?.trim()?.takeIf { it.isNotEmpty() },
            storePassword = storeChars,
            keyPassword = keyChars,
            isCustom = true
        ) ?: error("Could not unlock keystore (wrong password, unsupported format, or missing private key entry).")

        // Cryptographically verify private key matches certificate public key before persisting.
        val challenge = "zip2apk-key-check".toByteArray(StandardCharsets.UTF_8)
        val alg = when (identity.privateKey.algorithm.uppercase(Locale.US)) {
            "EC" -> "SHA256withECDSA"
            "DSA" -> "SHA256withDSA"
            else -> "SHA256withRSA"
        }
        val signer = Signature.getInstance(alg)
        signer.initSign(identity.privateKey)
        signer.update(challenge)
        val sig = signer.sign()
        val verifier = Signature.getInstance(alg)
        verifier.initVerify(identity.certificate.publicKey)
        verifier.update(challenge)
        require(verifier.verify(sig)) {
            "Keystore private key does not match its X.509 certificate."
        }

        val parentDir = destFile.parentFile ?: File(".")
        parentDir.mkdirs()
        val tmpDest = File(parentDir, "${destFile.name}.tmp_${System.nanoTime()}")
        try {
            sourceFile.copyTo(tmpDest, overwrite = true)
            if (!tmpDest.renameTo(destFile)) {
                tmpDest.copyTo(destFile, overwrite = true)
                tmpDest.delete()
            }
        } catch (t: Throwable) {
            tmpDest.delete()
            throw t
        }

        val cfgFile = customConfigFile(destFile)
        val props = Properties().apply {
            setProperty("store_password", storePassword)
            setProperty("key_password", String(keyChars))
            setProperty("alias", identity.alias)
            setProperty("display_name", displayName)
            setProperty("sha256", identity.sha256Fingerprint)
        }
        val tmpCfg = File(parentDir, "${cfgFile.name}.tmp_${System.nanoTime()}")
        tmpCfg.outputStream().use { props.store(it, "App-private custom signing keystore config") }
        if (!tmpCfg.renameTo(cfgFile)) {
            tmpCfg.copyTo(cfgFile, overwrite = true)
            tmpCfg.delete()
        }

        identity.copy(keystoreFile = destFile, reusedExisting = true, isCustomKeystore = true)
    }

    fun loadCustomKeystore(destFile: File): LocalSigningIdentity? {
        val cfgFile = customConfigFile(destFile)
        if (!destFile.isFile || !cfgFile.isFile) return null
        return runCatching {
            val props = Properties().apply { cfgFile.inputStream().use { load(it) } }
            val storePw = props.getProperty("store_password")?.takeIf { it.isNotEmpty() } ?: return@runCatching null
            val keyPw = props.getProperty("key_password")?.takeIf { it.isNotEmpty() } ?: storePw
            val alias = props.getProperty("alias")?.takeIf { it.isNotEmpty() }
            loadKeystoreWithPasswords(
                keystoreFile = destFile,
                preferredAlias = alias,
                storePassword = storePw.toCharArray(),
                keyPassword = keyPw.toCharArray(),
                isCustom = true
            )
        }.getOrNull()
    }

    fun getCustomKeystoreSummary(destFile: File): CustomKeystoreSummary? {
        val cfgFile = customConfigFile(destFile)
        if (!destFile.isFile || !cfgFile.isFile) return null
        return runCatching {
            val props = Properties().apply { cfgFile.inputStream().use { load(it) } }
            val alias = props.getProperty("alias").orEmpty()
            val sha = props.getProperty("sha256").orEmpty()
            val name = props.getProperty("display_name") ?: destFile.name
            if (alias.isBlank() || sha.isBlank()) return@runCatching null
            CustomKeystoreSummary(fileName = name, alias = alias, sha256Fingerprint = sha)
        }.getOrNull()
    }

    fun clearCustomKeystore(destFile: File) {
        destFile.delete()
        customConfigFile(destFile).delete()
    }

    data class UploadKeyBackupInfo(
        val keystoreFile: File,
        val alias: String,
        val password: String,
        val sha256Fingerprint: String,
        val notAfterLabel: String
    )

    fun getUploadKeyBackupInfo(
        keystoreFile: File,
        alias: String = DEFAULT_ALIAS
    ): UploadKeyBackupInfo? {
        if (!keystoreFile.isFile || keystoreFile.length() == 0L) return null
        val parentDir = keystoreFile.parentFile ?: File(".")
        val cfgFile = File(parentDir, "${keystoreFile.nameWithoutExtension}_config.properties")
        if (!cfgFile.isFile) return null
        return runCatching {
            val props = Properties().apply { cfgFile.inputStream().use { load(it) } }
            val pw = props.getProperty("store_secret")?.takeIf { it.isNotEmpty() } ?: return@runCatching null
            val identity = loadExistingKeystoreIdentity(keystoreFile, alias, pw.toCharArray())
                ?: return@runCatching null
            val fmt = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }
            UploadKeyBackupInfo(
                keystoreFile = keystoreFile,
                alias = identity.alias,
                password = pw,
                sha256Fingerprint = identity.sha256Fingerprint,
                notAfterLabel = fmt.format(identity.certificate.notAfter)
            )
        }.getOrNull()
    }

    fun exportUploadKeystore(
        keystoreFile: File,
        outputStream: java.io.OutputStream
    ): Boolean = runCatching {
        if (!keystoreFile.isFile || keystoreFile.length() == 0L) return@runCatching false
        keystoreFile.inputStream().use { it.copyTo(outputStream) }
        outputStream.flush()
        true
    }.getOrDefault(false)

    private fun customConfigFile(destFile: File): File =
        File(destFile.parentFile ?: File("."), "${destFile.nameWithoutExtension}_custom.properties")

    private fun loadExistingKeystoreIdentity(
        keystoreFile: File,
        alias: String,
        password: CharArray
    ): LocalSigningIdentity? = loadKeystoreWithPasswords(
        keystoreFile = keystoreFile,
        preferredAlias = alias,
        storePassword = password,
        keyPassword = password,
        isCustom = false
    )

    private fun loadKeystoreWithPasswords(
        keystoreFile: File,
        preferredAlias: String?,
        storePassword: CharArray,
        keyPassword: CharArray,
        isCustom: Boolean
    ): LocalSigningIdentity? {
        for (storeType in listOf("PKCS12", "JKS")) {
            val loaded = runCatching {
                val ks = KeyStore.getInstance(storeType)
                keystoreFile.inputStream().use { ks.load(it, storePassword) }
                val effectiveAlias = if (!preferredAlias.isNullOrBlank() && ks.containsAlias(preferredAlias)) {
                    preferredAlias
                } else if (preferredAlias.isNullOrBlank() || !isCustom) {
                    ks.aliases().toList().firstOrNull { ks.isKeyEntry(it) } ?: return@runCatching null
                } else {
                    return@runCatching null
                }
                val key = ks.getKey(effectiveAlias, keyPassword) as? PrivateKey ?: return@runCatching null
                val rawChain = ks.getCertificateChain(effectiveAlias)
                    ?.mapNotNull { it as? X509Certificate }
                    .orEmpty()
                val cert = rawChain.firstOrNull()
                    ?: (ks.getCertificate(effectiveAlias) as? X509Certificate)
                    ?: return@runCatching null
                val fullChain = if (rawChain.isNotEmpty()) rawChain else listOf(cert)
                LocalSigningIdentity(
                    keystoreFile = keystoreFile,
                    alias = effectiveAlias,
                    privateKey = key,
                    certificate = cert,
                    sha256Fingerprint = sha256Hex(cert.encoded),
                    reusedExisting = true,
                    isCustomKeystore = isCustom,
                    certificateChain = fullChain
                )
            }.getOrNull()
            if (loaded != null) return loaded
        }
        return null
    }

    private fun loadOrCreateStorePassword(configFile: File): CharArray {
        val props = Properties()
        if (configFile.isFile) {
            runCatching {
                configFile.inputStream().use { props.load(it) }
                props.getProperty("store_secret")?.takeIf { it.length >= 16 }?.let {
                    return it.toCharArray()
                }
            }
        }
        val alphabet = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz23456789"
        val random = SecureRandom()
        val generated = CharArray(24) { alphabet[random.nextInt(alphabet.length)] }
        props.setProperty("store_secret", String(generated))
        val tmpCfg = File(configFile.parentFile ?: File("."), "${configFile.name}.tmp_${System.nanoTime()}")
        tmpCfg.outputStream().use { props.store(it, "App-private local JKS configuration") }
        if (!tmpCfg.renameTo(configFile)) {
            tmpCfg.copyTo(configFile, overwrite = true)
            tmpCfg.delete()
        }
        return generated
    }

    fun createSelfSignedCertificate(keyPair: KeyPair, commonName: String): X509Certificate {
        val now = System.currentTimeMillis()
        val notBefore = Date(now - 60_000L)
        val notAfter = Date(now + 1000L * 60L * 60L * 24L * 365L * 25L) // 25 years

        // Strictly positive RFC 5280 serial number (<= 20 octets, non-zero).
        val serial = BigInteger(159, SecureRandom()).setBit(158)

        val sha256WithRsaOid = derOid(intArrayOf(1, 2, 840, 113549, 1, 1, 11))
        val sigAlgId = derSequence(sha256WithRsaOid + derNull())

        val cnOid = derOid(intArrayOf(2, 5, 4, 3))
        val nameAttr = derSequence(cnOid + derUtf8String(commonName))
        val rdn = derSet(nameAttr)
        val subjectAndIssuer = derSequence(rdn)

        val validity = derSequence(derAsn1Time(notBefore) + derAsn1Time(notAfter))
        val spki = keyPair.public.encoded

        val versionExplicit0 = derExplicitTag(0, derInteger(BigInteger.valueOf(2)))

        // X.509v3 SubjectKeyIdentifier (2.5.29.14) matching JDK keytool -genkeypair.
        val skiBytes = computeSubjectKeyIdentifier(spki)
        val skiExt = if (skiBytes != null) {
            val skiOid = derOid(intArrayOf(2, 5, 29, 14))
            val skiVal = derWrap(0x04, derWrap(0x04, skiBytes))
            derExplicitTag(3, derSequence(derSequence(skiOid + skiVal)))
        } else {
            ByteArray(0)
        }

        val tbsCertificate = derSequence(
            versionExplicit0 +
                derInteger(serial) +
                sigAlgId +
                subjectAndIssuer +
                validity +
                subjectAndIssuer +
                spki +
                skiExt
        )

        val signer = Signature.getInstance("SHA256withRSA")
        signer.initSign(keyPair.private)
        signer.update(tbsCertificate)
        val signatureBytes = signer.sign()

        val fullCertDer = derSequence(
            tbsCertificate +
                sigAlgId +
                derBitString(signatureBytes)
        )

        val certFactory = CertificateFactory.getInstance("X.509")
        return certFactory.generateCertificate(fullCertDer.inputStream()) as X509Certificate
    }

    private fun sha256Hex(bytes: ByteArray): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString(":") { "%02X".format(it) }
    }

    private fun derSequence(content: ByteArray): ByteArray = derWrap(0x30, content)

    private fun derSet(content: ByteArray): ByteArray = derWrap(0x31, content)

    private fun derExplicitTag(tagNumber: Int, content: ByteArray): ByteArray =
        derWrap(0xA0 or tagNumber, content)

    private fun derInteger(value: BigInteger): ByteArray = derWrap(0x02, value.toByteArray())

    private fun derNull(): ByteArray = byteArrayOf(0x05, 0x00)

    private fun derBitString(bytes: ByteArray): ByteArray =
        derWrap(0x03, byteArrayOf(0x00) + bytes)

    private fun derUtf8String(text: String): ByteArray =
        derWrap(0x0C, text.toByteArray(StandardCharsets.UTF_8))

    /**
     * Encodes an X.509 Time per RFC 5280 Section 4.1.2.5:
     * years 1950..2049 use UTCTime (0x17); years >= 2050 (or < 1950) use GeneralizedTime (0x18).
     */
    private fun derAsn1Time(date: Date): ByteArray {
        val cal = java.util.Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
            time = date
        }
        val year = cal.get(java.util.Calendar.YEAR)
        return if (year in 1950..2049) {
            val fmt = SimpleDateFormat("yyMMddHHmmss'Z'", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }
            derWrap(0x17, fmt.format(date).toByteArray(StandardCharsets.US_ASCII))
        } else {
            val fmt = SimpleDateFormat("yyyyMMddHHmmss'Z'", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }
            derWrap(0x18, fmt.format(date).toByteArray(StandardCharsets.US_ASCII))
        }
    }

    private fun derOid(nodes: IntArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(nodes[0] * 40 + nodes[1])
        for (i in 2 until nodes.size) {
            var value = nodes[i]
            if (value == 0) {
                out.write(0)
            } else {
                val stack = mutableListOf<Int>()
                while (value > 0) {
                    stack.add(value and 0x7F)
                    value = value ushr 7
                }
                for (j in stack.indices.reversed()) {
                    val b = stack[j] or if (j > 0) 0x80 else 0
                    out.write(b)
                }
            }
        }
        return derWrap(0x06, out.toByteArray())
    }

    private fun derWrap(tag: Int, content: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(tag)
        val len = content.size
        if (len < 128) {
            out.write(len)
        } else {
            val lenBytes = mutableListOf<Byte>()
            var rem = len
            while (rem > 0) {
                lenBytes.add((rem and 0xFF).toByte())
                rem = rem ushr 8
            }
            out.write(0x80 or lenBytes.size)
            for (i in lenBytes.indices.reversed()) {
                out.write(lenBytes[i].toInt() and 0xFF)
            }
        }
        out.write(content)
        return out.toByteArray()
    }

    private fun computeSubjectKeyIdentifier(spkiDer: ByteArray): ByteArray? {
        return runCatching {
            // SPKI = SEQUENCE { AlgorithmIdentifier, BIT STRING (unusedBits + keyBytes) }
            if (spkiDer.isEmpty() || (spkiDer[0].toInt() and 0xFF) != 0x30) return null
            var pos = 1
            val (_, afterSeqLen) = readDerLength(spkiDer, pos) ?: return null
            pos = afterSeqLen
            // Skip AlgorithmIdentifier SEQUENCE
            if (pos >= spkiDer.size || (spkiDer[pos].toInt() and 0xFF) != 0x30) return null
            val (algLen, afterAlgLen) = readDerLength(spkiDer, pos + 1) ?: return null
            pos = afterAlgLen + algLen
            // Read BIT STRING
            if (pos >= spkiDer.size || (spkiDer[pos].toInt() and 0xFF) != 0x03) return null
            val (bitLen, afterBitLen) = readDerLength(spkiDer, pos + 1) ?: return null
            if (bitLen <= 1 || afterBitLen + bitLen > spkiDer.size) return null
            val keyPayload = spkiDer.copyOfRange(afterBitLen + 1, afterBitLen + bitLen)
            java.security.MessageDigest.getInstance("SHA-1").digest(keyPayload)
        }.getOrNull()
    }

    private fun readDerLength(data: ByteArray, offset: Int): Pair<Int, Int>? {
        if (offset >= data.size) return null
        val first = data[offset].toInt() and 0xFF
        if ((first and 0x80) == 0) return first to (offset + 1)
        val numBytes = first and 0x7F
        if (numBytes == 0 || numBytes > 4 || offset + 1 + numBytes > data.size) return null
        var len = 0
        for (i in 0 until numBytes) {
            len = (len shl 8) or (data[offset + 1 + i].toInt() and 0xFF)
        }
        return len to (offset + 1 + numBytes)
    }

    companion object {
        const val DEFAULT_ALIAS = "upload"
        private const val PLAY_STORE_MIN_CERT_EXPIRY_YEAR = 2033

        /**
         * Validates an upload certificate against Google Play Console requirements:
         * non-inverted validity, not expired, and RSA >= 2048 / EC >= 256 / DSA >= 2048 bits.
         */
        fun validateCertificateForPlayStore(cert: X509Certificate, now: Date = Date()): List<String> {
            val issues = mutableListOf<String>()
            if (cert.notAfter.before(cert.notBefore)) {
                issues.add("Signing certificate validity dates are inverted (notAfter ${cert.notAfter} < notBefore ${cert.notBefore}).")
            }
            if (cert.notAfter.before(now)) {
                issues.add("Signing certificate expired on ${cert.notAfter}.")
            }
            val pub = cert.publicKey
            when {
                pub is java.security.interfaces.RSAPublicKey && pub.modulus.bitLength() < 2048 ->
                    issues.add("RSA signing key is too weak (${pub.modulus.bitLength()} bits; Google Play requires >= 2048 bits).")
                pub is java.security.interfaces.ECPublicKey && pub.params.order.bitLength() < 256 ->
                    issues.add("EC signing key is too weak (${pub.params.order.bitLength()} bits; Google Play requires >= 256 bits).")
                pub is java.security.interfaces.DSAPublicKey && pub.params.p.bitLength() < 2048 ->
                    issues.add("DSA signing key is too weak (${pub.params.p.bitLength()} bits; Google Play requires >= 2048 bits).")
            }
            return issues
        }

        fun certificateExpiresBeforePlayCutoff(cert: X509Certificate): Boolean {
            val cutoff = java.util.Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
                set(PLAY_STORE_MIN_CERT_EXPIRY_YEAR, java.util.Calendar.OCTOBER, 22, 0, 0, 0)
                set(java.util.Calendar.MILLISECOND, 0)
            }.time
            return cert.notAfter.before(cutoff)
        }
    }
}
