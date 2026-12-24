package com.example

import com.example.engine.build.HindiErrorFormatter
import com.example.engine.security.EncryptedApiKeyStore
import com.example.model.BuildStage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class EncryptedApiKeyAndHindiErrorUnitTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun encryptedApiKeyStore_roundTripNeverWritesPlaintext_andClearRemovesFile() {
        val keyFile = File(tempFolder.root, "sec/gemini.enc")
        val testKey = EncryptedApiKeyStore.generateSoftwareTestKey()
        val store = EncryptedApiKeyStore(keyFile) { testKey }
        val secret = "AIzaSyFAKE_TEST_KEY_1234567890"

        store.saveApiKey(secret)
        assertTrue(keyFile.isFile)
        val rawOnDisk = keyFile.readText(Charsets.UTF_8)
        assertFalse("Ciphertext on disk must NOT contain plaintext key", rawOnDisk.contains(secret))
        assertTrue(rawOnDisk.startsWith("v1:"))

        assertEquals(secret, store.loadApiKey())
        assertEquals("AIza••••••••7890", store.getMaskedPreview())

        assertTrue(store.clearApiKey())
        assertNull(store.loadApiKey())
        assertFalse(store.hasApiKey())
    }

    @Test
    fun hindiErrorFormatter_returnsSimpleHindiReasonAndNextStep() {
        val dup = HindiErrorFormatter.explain(
            BuildStage.DEX_GENERATION,
            "DEX generation failed",
            "Type com.google.common.util.concurrent.ListenableFuture is defined multiple times"
        )
        assertTrue(dup.reasonHindi.contains("ListenableFuture"))
        assertTrue(dup.nextStepHindi.isNotBlank())

        val offline = HindiErrorFormatter.explain(
            BuildStage.DEPENDENCY_RESOLUTION,
            "No internet connection",
            "Could not download com.google.android.gms:play-services-ads:23.6.0"
        )
        assertTrue(offline.reasonHindi.contains("ऑफ़लाइन"))

        val charErr = HindiErrorFormatter.explain(
            BuildStage.KOTLIN_JAVA_COMPILATION,
            "Compilation failed",
            "Character: unresolved reference getType, SURROGATE"
        )
        assertTrue(charErr.reasonHindi.contains("Character"))

        val displayErr = HindiErrorFormatter.explain(
            BuildStage.KOTLIN_JAVA_COMPILATION,
            "Compilation failed",
            "actual type is Display!, but View! was expected"
        )
        assertTrue(displayErr.reasonHindi.contains("display"))
    }
}
