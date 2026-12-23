package com.example

import com.example.engine.gradle.OnlineMavenFetcher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Verifies OnlineMavenFetcher companion initialization and version-expression parsing
 * after escaping the closing brace in VERSION_EXPR_REGEX for Android ICU compatibility.
 */
class OnlineMavenFetcherVersionExprUnitTest {

    @Test
    fun `companion initializes cleanly and parseVersionCatalogVersions handles null`() {
        val versions = OnlineMavenFetcher.parseVersionCatalogVersions(null)
        assertTrue(versions.isEmpty())
    }

    @Test
    fun `resolveVersionExpressions resolves catalog and property tokens and rejects unresolved`() {
        val catalog = mapOf("kotlin" to "2.4.21", "compose-bom" to "2024.09.00")
        val props = mapOf("customVer" to "1.5.0")

        assertEquals(
            "org.jetbrains.kotlin:kotlin-stdlib:2.4.21",
            OnlineMavenFetcher.resolveVersionExpressions(
                "org.jetbrains.kotlin:kotlin-stdlib:\${libs.versions.kotlin.get()}",
                catalog,
                props
            )
        )
        assertEquals(
            "androidx.compose:compose-bom:2024.09.00",
            OnlineMavenFetcher.resolveVersionExpressions(
                "androidx.compose:compose-bom:\${libs.versions.compose.bom}",
                catalog,
                props
            )
        )
        assertEquals(
            "com.example:widget:1.5.0",
            OnlineMavenFetcher.resolveVersionExpressions(
                "com.example:widget:\${customVer}",
                catalog,
                props
            )
        )
        assertNull(
            OnlineMavenFetcher.resolveVersionExpressions(
                "com.example:missing:\${missingVer}",
                catalog,
                props
            )
        )
        assertEquals(
            "com.example:plain:2.0.0",
            OnlineMavenFetcher.resolveVersionExpressions(
                "com.example:plain:2.0.0",
                catalog,
                props
            )
        )
    }
}
