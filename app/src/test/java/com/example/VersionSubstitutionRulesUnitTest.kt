package com.example

import com.example.engine.gradle.OfflineDependencyResolver
import com.example.model.DetectedProjectInfo
import com.example.model.ProjectType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class VersionSubstitutionRulesUnitTest {

    private fun writeFakeJarArtifact(repo: File, group: String, artifact: String, version: String, pomDepsXml: String = "") {
        val dir = File(repo, "${group.replace('.', '/')}/$artifact/$version").apply { mkdirs() }
        File(dir, "$artifact-$version.jar").writeBytes(ByteArray(32) { 0x50 })
        File(dir, "$artifact-$version.pom").writeText(
            """
            <project>
              <modelVersion>4.0.0</modelVersion>
              <groupId>$group</groupId>
              <artifactId>$artifact</artifactId>
              <version>$version</version>
              <packaging>jar</packaging>
              <dependencies>$pomDepsXml</dependencies>
            </project>
            """.trimIndent()
        )
    }

    private fun projectWithDeps(root: File, deps: List<String>) = DetectedProjectInfo(
        projectType = ProjectType.KOTLIN_ANDROID_GRADLE,
        projectRootPath = root.absolutePath,
        appModuleName = "app",
        applicationId = "com.demo.ads",
        namespace = "com.demo.ads",
        minSdk = 24,
        targetSdk = 35,
        compileSdk = 35,
        versionName = "1.0",
        versionCode = 1,
        kotlinFileCount = 0,
        javaFileCount = 1,
        xmlResourceCount = 0,
        localLibCount = 0,
        gradleWrapperVersion = "8.9",
        agpVersion = null,
        kotlinPluginVersion = null,
        usesCompose = false,
        modules = listOf(":app"),
        declaredDependencies = deps,
        manifestPermissions = emptyList(),
        warnings = emptyList()
    )

    @Test
    fun `play-services-ads 23_6_0 never mixes with 25_3_0 or 24_1_0 siblings`() {
        val tempDir = Files.createTempDirectory("zip2apk_ads_family").toFile()
        try {
            val repo = File(tempDir, "m2").apply { mkdirs() }
            val aarOut = File(tempDir, "aars").apply { mkdirs() }

            // Repo has mismatched newer versions lying around (simulating the real phone bug)
            writeFakeJarArtifact(repo, "com.google.android.gms", "play-services-ads-lite", "25.3.0")
            writeFakeJarArtifact(repo, "com.google.android.gms", "play-services-ads-base", "24.1.0")
            writeFakeJarArtifact(
                repo,
                "com.google.android.gms",
                "play-services-ads",
                "23.6.0",
                pomDepsXml = """
                    <dependency>
                      <groupId>com.google.android.gms</groupId>
                      <artifactId>play-services-ads-lite</artifactId>
                      <version>[23.6.0]</version>
                    </dependency>
                    <dependency>
                      <groupId>com.google.android.gms</groupId>
                      <artifactId>play-services-ads-base</artifactId>
                      <version>23.6.0</version>
                    </dependency>
                """.trimIndent()
            )

            val info = projectWithDeps(tempDir, listOf("com.google.android.gms:play-services-ads:23.6.0"))
            val bundle = OfflineDependencyResolver().resolveForInProcessBuild(
                projectInfo = info,
                m2RepositoryDir = repo,
                projectRootDir = tempDir,
                aarExtractDir = aarOut
            )

            assertFalse("Missing 23.6.0 siblings must not silently pass using 25.3.0/24.1.0", bundle.isResolved)
            assertTrue(
                "Must NOT resolve play-services-ads-lite:25.3.0, got ${bundle.resolvedCoordinates}",
                bundle.resolvedCoordinates.none { it.contains("25.3.0") }
            )
            assertTrue(
                "Must NOT resolve play-services-ads-base:24.1.0, got ${bundle.resolvedCoordinates}",
                bundle.resolvedCoordinates.none { it.contains("24.1.0") }
            )
            assertTrue(
                "Expected missing exact 23.6.0 siblings, got ${bundle.missingCoordinates}",
                bundle.missingCoordinates.contains("com.google.android.gms:play-services-ads-lite:23.6.0") &&
                    bundle.missingCoordinates.contains("com.google.android.gms:play-services-ads-base:23.6.0")
            )
            assertTrue(
                "Expected substitutionReasons to explain refusal, got ${bundle.substitutionReasons}",
                bundle.substitutionReasons.any { it.contains("refused substitution") }
            )

            // Now add the matching 23.6.0 siblings: every family member must stay at 23.6.0
            writeFakeJarArtifact(repo, "com.google.android.gms", "play-services-ads-lite", "23.6.0")
            writeFakeJarArtifact(repo, "com.google.android.gms", "play-services-ads-base", "23.6.0")
            val resolvedBundle = OfflineDependencyResolver().resolveForInProcessBuild(
                projectInfo = info,
                m2RepositoryDir = repo,
                projectRootDir = tempDir,
                aarExtractDir = aarOut
            )
            assertTrue("Expected full resolution with matching 23.6.0 family: ${resolvedBundle.summary}", resolvedBundle.isResolved)
            val adsVersions = resolvedBundle.resolvedCoordinates
                .filter { it.startsWith("com.google.android.gms:play-services-ads") }
                .map { it.substringAfterLast(':') }
                .toSet()
            assertEquals("All play-services-ads family members must share exact version 23.6.0", setOf("23.6.0"), adsVersions)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `strict pinned androidx version is refused and silent downgrade is refused while compatible upgrade is allowed`() {
        val tempDir = Files.createTempDirectory("zip2apk_strict_androidx").toFile()
        try {
            val repo = File(tempDir, "m2").apply { mkdirs() }
            val aarOut = File(tempDir, "aars").apply { mkdirs() }
            writeFakeJarArtifact(repo, "androidx.core", "core", "1.13.1")
            writeFakeJarArtifact(repo, "androidx.compose.runtime", "runtime", "1.7.2")
            writeFakeJarArtifact(repo, "androidx.appcompat", "appcompat", "1.6.1")

            val info = projectWithDeps(
                tempDir,
                listOf(
                    "androidx.core:core:[1.15.0]",
                    "androidx.compose.runtime:runtime:1.5.0",
                    "androidx.appcompat:appcompat:1.7.0"
                )
            )
            val bundle = OfflineDependencyResolver().resolveForInProcessBuild(
                projectInfo = info,
                m2RepositoryDir = repo,
                projectRootDir = tempDir,
                aarExtractDir = aarOut
            )

            // Strict pin must stay missing
            assertTrue(bundle.missingCoordinates.contains("androidx.core:core:1.15.0"))
            assertTrue(bundle.substitutionReasons.any { it.contains("androidx.core:core") && it.contains("strict/pinned") })

            // Downgrade (requested 1.7.0, bundled 1.6.1) must be refused
            assertTrue(bundle.missingCoordinates.contains("androidx.appcompat:appcompat:1.7.0"))
            assertTrue(bundle.substitutionReasons.any { it.contains("androidx.appcompat:appcompat") && it.contains("refused downgrade") })

            // Compatible non-strict AndroidX upgrade (requested 1.5.0, bundled 1.7.2) may substitute with logged reason
            assertTrue(bundle.resolvedCoordinates.contains("androidx.compose.runtime:runtime:1.7.2"))
            assertTrue(bundle.versionSubstitutions.any { it.contains("androidx.compose.runtime:runtime: requested 1.5.0 -> using bundled 1.7.2") })
            assertTrue(bundle.substitutionReasons.any { it.contains("androidx.compose.runtime:runtime") && it.contains("compatible bundled AndroidX major 1 upgrade") })
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `incompatible major androidx version is refused instead of substituted`() {
        val tempDir = Files.createTempDirectory("zip2apk_major_mismatch").toFile()
        try {
            val repo = File(tempDir, "m2").apply { mkdirs() }
            val aarOut = File(tempDir, "aars").apply { mkdirs() }
            writeFakeJarArtifact(repo, "androidx.core", "core", "1.13.1")

            val info = projectWithDeps(tempDir, listOf("androidx.core:core:2.0.0"))
            val bundle = OfflineDependencyResolver().resolveForInProcessBuild(
                projectInfo = info,
                m2RepositoryDir = repo,
                projectRootDir = tempDir,
                aarExtractDir = aarOut
            )

            assertFalse(bundle.isResolved)
            assertTrue(bundle.missingCoordinates.contains("androidx.core:core:2.0.0"))
            assertTrue(bundle.substitutionReasons.any { it.contains("incompatible major version") })
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
