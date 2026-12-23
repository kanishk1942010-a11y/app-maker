package com.example

import com.example.engine.build.BuildPreflight
import com.example.engine.gradle.OfflineDependencyResolver
import com.example.engine.gradle.OnlineMavenFetcher
import com.example.model.DetectedProjectInfo
import com.example.model.ProjectType
import com.sun.net.httpserver.HttpServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class OnlineMavenFetcherUnitTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun createTinyJarBytes(entryName: String = "com/demo/Sample.class"): ByteArray {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            zos.putNextEntry(ZipEntry(entryName))
            zos.write(byteArrayOf(0xCA.toByte(), 0xFE.toByte(), 0xBA.toByte(), 0xBE.toByte()))
            zos.closeEntry()
        }
        return baos.toByteArray()
    }

    private fun createTinyAarBytes(pkgName: String = "com.google.android.material"): ByteArray {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            zos.putNextEntry(ZipEntry("AndroidManifest.xml"))
            zos.write("""<manifest package="$pkgName" />""".toByteArray(Charsets.UTF_8))
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("classes.jar"))
            zos.write(createTinyJarBytes("com/google/android/material/R.class"))
            zos.closeEntry()
        }
        return baos.toByteArray()
    }

    private fun sampleProject(deps: List<String>) = DetectedProjectInfo(
        projectType = ProjectType.KOTLIN_ANDROID_GRADLE,
        projectRootPath = tempFolder.root.absolutePath,
        appModuleName = "app",
        applicationId = "com.test.hybrid",
        namespace = "com.test.hybrid",
        minSdk = 24,
        targetSdk = 36,
        compileSdk = 36,
        versionName = "1.0",
        versionCode = 1,
        kotlinFileCount = 0,
        javaFileCount = 1,
        xmlResourceCount = 1,
        localLibCount = 0,
        gradleWrapperVersion = "9.0",
        agpVersion = null,
        kotlinPluginVersion = null,
        usesCompose = false,
        modules = listOf(":app"),
        declaredDependencies = deps,
        appliedPlugins = emptyList(),
        manifestPermissions = emptyList(),
        warnings = emptyList()
    )

    @Test
    fun fetchMissingArtifacts_downloadsAarAndTransitiveJar_acrossFallbackRepos_andCachesOffline() {
        val repo1Files = mapOf(
            "/com/google/android/material/material/1.12.0/material-1.12.0.pom" to """
                <project>
                  <groupId>com.google.android.material</groupId>
                  <artifactId>material</artifactId>
                  <version>1.12.0</version>
                  <packaging>aar</packaging>
                  <dependencies>
                    <dependency>
                      <groupId>com.demo</groupId>
                      <artifactId>helper</artifactId>
                      <version>1.0.0</version>
                    </dependency>
                  </dependencies>
                </project>
            """.trimIndent().toByteArray(Charsets.UTF_8),
            "/com/google/android/material/material/1.12.0/material-1.12.0.aar" to createTinyAarBytes()
        )
        val repo2Files = mapOf(
            "/com/demo/helper/1.0.0/helper-1.0.0.pom" to """
                <project>
                  <groupId>com.demo</groupId>
                  <artifactId>helper</artifactId>
                  <version>1.0.0</version>
                  <packaging>jar</packaging>
                </project>
            """.trimIndent().toByteArray(Charsets.UTF_8),
            "/com/demo/helper/1.0.0/helper-1.0.0.jar" to createTinyJarBytes("com/demo/Helper.class")
        )

        val requestCounter = AtomicInteger(0)
        val server1 = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val server2 = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        try {
            server1.createContext("/") { ex ->
                requestCounter.incrementAndGet()
                val body = repo1Files[ex.requestURI.path]
                if (body != null) {
                    ex.sendResponseHeaders(200, body.size.toLong())
                    ex.responseBody.use { it.write(body) }
                } else {
                    ex.sendResponseHeaders(404, -1)
                }
                ex.close()
            }
            server2.createContext("/") { ex ->
                requestCounter.incrementAndGet()
                val body = repo2Files[ex.requestURI.path]
                if (body != null) {
                    ex.sendResponseHeaders(200, body.size.toLong())
                    ex.responseBody.use { it.write(body) }
                } else {
                    ex.sendResponseHeaders(404, -1)
                }
                ex.close()
            }
            server1.start()
            server2.start()

            val fetcher = OnlineMavenFetcher(
                repositories = listOf(
                    "http://127.0.0.1:${server1.address.port}/",
                    "http://127.0.0.1:${server2.address.port}/"
                )
            )
            val cacheDir = tempFolder.newFolder("online_m2_cache")
            val bundledDir = tempFolder.newFolder("bundled_m2")

            val result = fetcher.fetchMissingArtifacts(
                missingCoordinates = listOf("com.google.android.material:material:1.12.0"),
                cacheDir = cacheDir,
                existingLocalM2Dirs = listOf(bundledDir),
                minSdk = 24
            )

            assertFalse("Expected zero failures, got: ${result.failedCoordinates}", result.hasFailures)
            assertTrue(result.downloadedCoordinates.contains("com.google.android.material:material:1.12.0"))
            assertTrue(result.downloadedCoordinates.contains("com.demo:helper:1.0.0"))
            assertTrue(result.totalBytesDownloaded > 0L)

            val stats = OnlineMavenFetcher.computeCacheStats(cacheDir)
            assertEquals(2, stats.artifactCount)
            assertTrue(stats.totalBytes > 0L)

            // Second pass with zero server hits must skip both cached artifacts!
            val hitsBeforeSecondPass = requestCounter.get()
            val second = fetcher.fetchMissingArtifacts(
                missingCoordinates = listOf("com.google.android.material:material:1.12.0", "com.demo:helper:1.0.0"),
                cacheDir = cacheDir,
                existingLocalM2Dirs = listOf(bundledDir),
                minSdk = 24
            )
            assertEquals(0, second.downloadedCoordinates.size)
            assertEquals(2, second.skippedAlreadyLocal)
            assertEquals("Cached artifacts must not re-hit network", hitsBeforeSecondPass, requestCounter.get())

            // Verify OfflineDependencyResolver sees cached AAR + JAR via extraM2Dirs and clears unbundled hint!
            val project = sampleProject(listOf("com.google.android.material:material:1.12.0", "com.demo:helper:1.0.0"))
            val aarWork = tempFolder.newFolder("aar_work")
            val resolved = OfflineDependencyResolver().resolveForInProcessBuild(
                projectInfo = project,
                m2RepositoryDir = bundledDir,
                projectRootDir = tempFolder.root,
                aarExtractDir = aarWork,
                extraM2Dirs = listOf(cacheDir)
            )
            assertTrue("Should resolve cached AAR + JAR offline: ${resolved.summary}", resolved.isResolved)
            assertTrue("Unbundled hint must clear once cached", resolved.missingKnownUnbundled.isEmpty())
            assertTrue(resolved.classpathJars.any { it.name.contains("helper") })
            assertTrue(resolved.aarManifestFiles.isNotEmpty())
            assertTrue(
                BuildPreflight.checkUnbundledLibraries(resolved.missingKnownUnbundled).isEmpty()
            )

            // Clear cache removes everything cleanly.
            assertTrue(OnlineMavenFetcher.clearCache(cacheDir))
            assertEquals(0, OnlineMavenFetcher.computeCacheStats(cacheDir).artifactCount)
        } finally {
            server1.stop(0)
            server2.stop(0)
        }
    }

    @Test
    fun pickBestVersionFromMetadataXml_prefersLatestStableOverPreRelease() {
        val xml = """
            <metadata>
              <versioning>
                <latest>2.0.0-alpha02</latest>
                <release>2.0.0-alpha02</release>
                <versions>
                  <version>1.10.0</version>
                  <version>1.12.0</version>
                  <version>2.0.0-alpha01</version>
                  <version>2.0.0-alpha02</version>
                </versions>
              </versioning>
            </metadata>
        """.trimIndent()
        assertEquals("1.12.0", OnlineMavenFetcher.pickBestVersionFromMetadataXml(xml))
    }

    @Test
    fun fetchMissingArtifacts_rejectsPathTraversalCoordinates() {
        val cacheDir = tempFolder.newFolder("safe_cache")
        val fetcher = OnlineMavenFetcher(repositories = emptyList())
        val result = fetcher.fetchMissingArtifacts(
            missingCoordinates = listOf("../evil:pkg:1.0", "com.ok:../bad:1.0", "com.ok:pkg:../../etc"),
            cacheDir = cacheDir
        )
        assertTrue(result.downloadedCoordinates.isEmpty())
        assertEquals(3, result.failedCoordinates.size)
        assertEquals(0, OnlineMavenFetcher.computeCacheStats(cacheDir).artifactCount)
    }

    @Test
    fun parsePomMetadata_resolvesPropertiesAndExcludesTestAndOptionalDeps() {
        val pom = """
            <project>
              <groupId>com.example</groupId>
              <artifactId>core</artifactId>
              <version>1.2.3</version>
              <properties>
                <okhttp.version>4.12.0</okhttp.version>
              </properties>
              <dependencies>
                <dependency>
                  <groupId>com.squareup.okhttp3</groupId>
                  <artifactId>okhttp</artifactId>
                  <version>${'$'}{okhttp.version}</version>
                </dependency>
                <dependency>
                  <groupId>junit</groupId>
                  <artifactId>junit</artifactId>
                  <version>4.13.2</version>
                  <scope>test</scope>
                </dependency>
                <dependency>
                  <groupId>org.optional</groupId>
                  <artifactId>opt</artifactId>
                  <version>1.0.0</version>
                  <optional>true</optional>
                </dependency>
              </dependencies>
            </project>
        """.trimIndent()
        val meta = OnlineMavenFetcher.parsePomMetadata(pom, "com.example", "1.2.3")
        assertNull(meta.packaging)
        assertNotNull(meta.compileDeps)
        assertEquals(listOf("com.squareup.okhttp3:okhttp:4.12.0"), meta.compileDeps)
    }
}
