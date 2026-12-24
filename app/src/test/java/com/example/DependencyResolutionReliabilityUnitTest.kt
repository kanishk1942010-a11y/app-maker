package com.example

import com.example.engine.gradle.DuplicateClassScanner
import com.example.engine.gradle.OfflineDependencyResolver
import com.example.engine.gradle.OnlineMavenFetcher
import com.example.model.DetectedProjectInfo
import com.example.model.ProjectType
import com.sun.net.httpserver.HttpServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class DependencyResolutionReliabilityUnitTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun writeJar(file: File, entries: List<String>, markerByte: Byte = 1) {
        file.parentFile?.mkdirs()
        ZipOutputStream(FileOutputStream(file)).use { zos ->
            entries.forEach { name ->
                zos.putNextEntry(ZipEntry(name))
                zos.write(byteArrayOf(0xCA.toByte(), 0xFE.toByte(), 0xBA.toByte(), markerByte))
                zos.closeEntry()
            }
        }
    }

    private fun writeMavenJarArtifact(
        repo: File,
        group: String,
        artifact: String,
        version: String,
        classes: List<String>,
        pomDepsXml: String = ""
    ): File {
        val dir = File(repo, "${group.replace('.', '/')}/$artifact/$version").apply { mkdirs() }
        val jar = File(dir, "$artifact-$version.jar")
        writeJar(jar, classes, markerByte = version.hashCode().toByte())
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
        return jar
    }

    private fun tinyJarBytes(entryName: String): ByteArray {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            zos.putNextEntry(ZipEntry(entryName))
            zos.write(byteArrayOf(0xCA.toByte(), 0xFE.toByte(), 0xBA.toByte(), 0xBE.toByte()))
            zos.closeEntry()
        }
        return baos.toByteArray()
    }

    private fun sampleProject(deps: List<String>) = DetectedProjectInfo(
        projectType = ProjectType.KOTLIN_ANDROID_GRADLE,
        projectRootPath = tempFolder.root.absolutePath,
        appModuleName = "app",
        applicationId = "com.demo.app",
        namespace = "com.demo.app",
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
    fun caseD_guavaAndListenableFuture1_excludesListenableFutureAndPassesDuplicateScan() {
        val guavaJar = tempFolder.newFile("guava-31.1-android.jar")
        val lfJar = tempFolder.newFile("listenablefuture-1.0.jar")
        writeJar(
            guavaJar,
            listOf(
                "com/google/common/util/concurrent/ListenableFuture.class",
                "com/google/common/collect/ImmutableList.class"
            ),
            markerByte = 1
        )
        writeJar(
            lfJar,
            listOf("com/google/common/util/concurrent/ListenableFuture.class"),
            markerByte = 2
        )

        val scan = DuplicateClassScanner.scanAndFilter(listOf(lfJar, guavaJar))
        assertFalse("Expected zero remaining conflicts, got ${scan.conflicts}", scan.hasConflicts)
        assertEquals(listOf(guavaJar), scan.filteredJars)
        assertEquals(listOf(lfJar), scan.excludedJars)
        assertTrue(scan.exclusionReasons.any { it.contains("ListenableFuture") })
    }

    @Test
    fun duplicateClassScanner_reportsRealConflictsBeforeD8() {
        val jarA = tempFolder.newFile("lib-a-1.0.jar")
        val jarB = tempFolder.newFile("lib-b-2.0.jar")
        writeJar(jarA, listOf("com/example/Conflict.class"), markerByte = 10)
        writeJar(jarB, listOf("com/example/Conflict.class"), markerByte = 20)

        val scan = DuplicateClassScanner.scanAndFilter(listOf(jarA, jarB))
        assertTrue(scan.hasConflicts)
        assertEquals(1, scan.totalConflictCount)
        val report = DuplicateClassScanner.formatConflictReport(scan)
        assertTrue(report.contains("com.example.Conflict"))
        assertTrue(report.contains("lib-a-1.0.jar"))
        assertTrue(report.contains("lib-b-2.0.jar"))
    }

    @Test
    fun offlineResolver_excludesListenableFuture1WhenGuavaPresent_andResolvesHighestVersion() {
        val repo = tempFolder.newFolder("m2")
        val aarOut = tempFolder.newFolder("aars")

        writeMavenJarArtifact(
            repo,
            "com.google.guava",
            "guava",
            "31.1-android",
            listOf("com/google/common/util/concurrent/ListenableFuture.class", "com/google/common/base/Preconditions.class"),
            pomDepsXml = """
                <dependency>
                  <groupId>com.google.guava</groupId>
                  <artifactId>listenablefuture</artifactId>
                  <version>1.0</version>
                </dependency>
            """.trimIndent()
        )
        writeMavenJarArtifact(
            repo,
            "com.google.guava",
            "listenablefuture",
            "1.0",
            listOf("com/google/common/util/concurrent/ListenableFuture.class")
        )
        // Conflict resolution: app asks for helper 1.0.0 directly, while feature asks for helper 1.4.0 transitively.
        writeMavenJarArtifact(repo, "com.demo", "helper", "1.0.0", listOf("com/demo/Helper.class"))
        writeMavenJarArtifact(repo, "com.demo", "helper", "1.4.0", listOf("com/demo/Helper.class", "com/demo/HelperV2.class"))
        writeMavenJarArtifact(
            repo,
            "com.demo",
            "feature",
            "2.0.0",
            listOf("com/demo/Feature.class"),
            pomDepsXml = """
                <dependency>
                  <groupId>com.demo</groupId>
                  <artifactId>helper</artifactId>
                  <version>1.4.0</version>
                </dependency>
            """.trimIndent()
        )

        val info = sampleProject(
            listOf(
                "com.google.guava:listenablefuture:1.0",
                "com.google.guava:guava:31.1-android",
                "com.demo:helper:1.0.0",
                "com.demo:feature:2.0.0"
            )
        )
        val bundle = OfflineDependencyResolver().resolveForInProcessBuild(info, repo, tempFolder.root, aarOut)
        assertTrue("Expected resolved bundle, got ${bundle.summary}", bundle.isResolved)
        assertTrue("listenablefuture-1.0.jar must be excluded", bundle.classpathJars.none { it.name.contains("listenablefuture-1.0") })
        assertTrue("Expected helper 1.4.0 winner, got ${bundle.resolvedCoordinates}", bundle.resolvedCoordinates.contains("com.demo:helper:1.4.0"))
        assertFalse("helper 1.0.0 must not remain alongside 1.4.0", bundle.resolvedCoordinates.contains("com.demo:helper:1.0.0"))
        assertEquals(1, bundle.resolvedCoordinates.count { it.startsWith("com.demo:helper:") })
    }

    @Test
    fun offlineResolver_neverSilentlyDowngradesAppcompat170To161() {
        val repo = tempFolder.newFolder("m2_no_downgrade")
        val aarOut = tempFolder.newFolder("aars_no_downgrade")
        writeMavenJarArtifact(repo, "androidx.appcompat", "appcompat", "1.6.1", listOf("androidx/appcompat/app/AppCompatActivity.class"))

        val info = sampleProject(listOf("androidx.appcompat:appcompat:1.7.0"))
        val bundle = OfflineDependencyResolver().resolveForInProcessBuild(info, repo, tempFolder.root, aarOut)
        assertFalse("Must not mark appcompat:1.7.0 resolved using bundled 1.6.1", bundle.isResolved)
        assertTrue(bundle.missingCoordinates.contains("androidx.appcompat:appcompat:1.7.0"))
        assertTrue(bundle.substitutionReasons.any { it.contains("refused downgrade") })
    }

    @Test
    fun onlineMavenFetcher_retriesTransient500AndSucceeds_andDoesNotSkipNewerRequestedVersion() {
        val hits = AtomicInteger(0)
        val pom = """
            <project>
              <groupId>androidx.appcompat</groupId>
              <artifactId>appcompat</artifactId>
              <version>1.7.0</version>
              <packaging>jar</packaging>
            </project>
        """.trimIndent().toByteArray(Charsets.UTF_8)
        val jar = tinyJarBytes("androidx/appcompat/app/AppCompatActivity.class")

        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        try {
            server.createContext("/") { ex ->
                val count = hits.incrementAndGet()
                // First request fails with transient HTTP 500 to verify retry logic.
                if (count == 1) {
                    ex.sendResponseHeaders(500, -1)
                    ex.close()
                    return@createContext
                }
                val body = when (ex.requestURI.path) {
                    "/androidx/appcompat/appcompat/1.7.0/appcompat-1.7.0.pom" -> pom
                    "/androidx/appcompat/appcompat/1.7.0/appcompat-1.7.0.jar" -> jar
                    else -> null
                }
                if (body != null) {
                    ex.sendResponseHeaders(200, body.size.toLong())
                    ex.responseBody.use { it.write(body) }
                } else {
                    ex.sendResponseHeaders(404, -1)
                }
                ex.close()
            }
            server.start()

            // Local bundled repo only has OLDER 1.6.1 — fetcher MUST still download requested 1.7.0!
            val bundled = tempFolder.newFolder("bundled_old")
            writeMavenJarArtifact(bundled, "androidx.appcompat", "appcompat", "1.6.1", listOf("androidx/appcompat/app/Old.class"))
            val cache = tempFolder.newFolder("cache_new")

            val fetcher = OnlineMavenFetcher(
                repositories = listOf("http://127.0.0.1:${server.address.port}/"),
                maxRetries = 3,
                retryBackoffMs = 10L
            )
            val result = fetcher.fetchMissingArtifacts(
                missingCoordinates = listOf("androidx.appcompat:appcompat:1.7.0"),
                cacheDir = cache,
                existingLocalM2Dirs = listOf(bundled)
            )
            assertFalse("Expected retry to succeed, got ${result.failedCoordinates}", result.hasFailures)
            assertTrue(result.downloadedCoordinates.contains("androidx.appcompat:appcompat:1.7.0"))
            assertTrue("Should have retried after transient 500", hits.get() >= 3)
        } finally {
            server.stop(0)
        }
    }
}
