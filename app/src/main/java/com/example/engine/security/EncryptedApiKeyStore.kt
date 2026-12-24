package com.example.engine.security

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.File
import java.security.KeyStore
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Encrypts and stores the user-entered Gemini API key locally using AES-256-GCM.
 * On Android devices, the 256-bit key lives inside `AndroidKeyStore`.
 * Never hardcodes or logs the API key.
 */
class EncryptedApiKeyStore(
    private val storageFile: File,
    private val secretKeyProvider: () -> SecretKey = { getOrCreateAndroidKeystoreKey() }
) {

    constructor(context: Context) : this(
        storageFile = File(context.filesDir, "security/gemini_api_key.enc"),
        secretKeyProvider = { getOrCreateAndroidKeystoreKey() }
    )

    fun saveApiKey(rawKey: String) {
        val trimmed = rawKey.trim()
        if (trimmed.isEmpty()) {
            clearApiKey()
            return
        }
        val key = secretKeyProvider()
        val cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key)
        val iv = cipher.iv
        val ciphertext = cipher.doFinal(trimmed.toByteArray(Charsets.UTF_8))

        val encoder = Base64.getEncoder()
        val payload = "v1:${encoder.encodeToString(iv)}:${encoder.encodeToString(ciphertext)}"

        storageFile.parentFile?.mkdirs()
        val tmp = File(storageFile.parentFile, "${storageFile.name}.tmp")
        tmp.writeText(payload, Charsets.UTF_8)
        if (storageFile.exists()) storageFile.delete()
        if (!tmp.renameTo(storageFile)) {
            tmp.copyTo(storageFile, overwrite = true)
            tmp.delete()
        }
    }

    fun loadApiKey(): String? {
        if (!storageFile.isFile) return null
        return runCatching {
            val payload = storageFile.readText(Charsets.UTF_8).trim()
            val parts = payload.split(':')
            if (parts.size != 3 || parts[0] != "v1") return@runCatching null
            val decoder = Base64.getDecoder()
            val iv = decoder.decode(parts[1])
            val ciphertext = decoder.decode(parts[2])
            if (iv.size != GCM_IV_LENGTH_BYTES || ciphertext.isEmpty()) return@runCatching null

            val key = secretKeyProvider()
            val cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION)
            val spec = GCMParameterSpec(GCM_TAG_LENGTH_BITS, iv)
            cipher.init(Cipher.DECRYPT_MODE, key, spec)
            val plain = String(cipher.doFinal(ciphertext), Charsets.UTF_8).trim()
            plain.ifEmpty { null }
        }.getOrNull()
    }

    fun hasApiKey(): Boolean = !loadApiKey().isNullOrBlank()

    fun getMaskedPreview(): String? {
        val key = loadApiKey() ?: return null
        return maskApiKey(key)
    }

    fun clearApiKey(): Boolean {
        return if (storageFile.exists()) storageFile.delete() else true
    }

    companion object {
        private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
        private const val KEY_ALIAS = "zip2apk_gemini_api_key_v1"
        private const val AES_GCM_TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_IV_LENGTH_BYTES = 12
        private const val GCM_TAG_LENGTH_BITS = 128

        fun maskApiKey(key: String): String {
            val trimmed = key.trim()
            if (trimmed.length <= 8) return "••••••••"
            return "${trimmed.take(4)}••••••••${trimmed.takeLast(4)}"
        }

        private fun getOrCreateAndroidKeystoreKey(): SecretKey {
            val keyStore = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
            val existing = keyStore.getKey(KEY_ALIAS, null) as? SecretKey
            if (existing != null) return existing

            val keyGenerator = KeyGenerator.getInstance(
                KeyProperties.KEY_ALGORITHM_AES,
                KEYSTORE_PROVIDER
            )
            val spec = KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
            keyGenerator.init(spec)
            return keyGenerator.generateKey()
        }

        /** Utility for unit tests running on JVM without AndroidKeyStore. */
        internal fun generateSoftwareTestKey(): SecretKey {
            val keyBytes = ByteArray(32)
            SecureRandom().nextBytes(keyBytes)
            return javax.crypto.spec.SecretKeySpec(keyBytes, "AES")
        }
    }
}
