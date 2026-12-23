package com.example

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

class KotlinCompilerRuntimeDepsTest {

    private data class PomDep(
        val groupId: String,
        val artifactId: String,
        val version: String,
        val scope: String
    )

    private fun parsePomDependencies(pomFile: File): List<PomDep> {
        val factory = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = false
        }
        val doc = factory.newDocumentBuilder().parse(pomFile)
        val depNodes = doc.getElementsByTagName("dependency")
        val deps = mutableListOf<PomDep>()
        for (i in 0 until depNodes.length) {
            val el = depNodes.item(i) as? Element ?: continue
            val groupId = el.getElementsByTagName("groupId").item(0)?.textContent?.trim().orEmpty()
            val artifactId = el.getElementsByTagName("artifactId").item(0)?.textContent?.trim().orEmpty()
            val version = el.getElementsByTagName("version").item(0)?.textContent?.trim().orEmpty()
            val scope = el.getElementsByTagName("scope").item(0)?.textContent?.trim()?.ifEmpty { "compile" } ?: "compile"
            if (groupId.isNotEmpty() && artifactId.isNotEmpty()) {
                deps.add(PomDep(groupId, artifactId, version, scope))
            }
        }
        return deps
    }

    @Test
    fun `every kotlin-compiler-embeddable POM runtime dependency is on app debugRuntimeClasspath`() {
        val pomPath = System.getProperty("zip2apk.compilerPomPath")
        val coordsPath = System.getProperty("zip2apk.runtimeCoordsPath")
        assertNotNull("Missing system property zip2apk.compilerPomPath", pomPath)
        assertNotNull("Missing system property zip2apk.runtimeCoordsPath", coordsPath)

        val pomFile = File(pomPath!!)
        val coordsFile = File(coordsPath!!)
        assertTrue("POM file does not exist: $pomFile", pomFile.isFile)
        assertTrue("Runtime coords file does not exist: $coordsFile", coordsFile.isFile)

        val pomDeps = parsePomDependencies(pomFile)
            .filter { it.scope == "runtime" || it.scope == "compile" }
        assertTrue("Expected kotlin-compiler-embeddable POM to declare dependencies", pomDeps.isNotEmpty())

        val runtimeModulesByGa = coordsFile.readLines()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .mapNotNull { line ->
                val parts = line.split(":")
                if (parts.size >= 3) "${parts[0]}:${parts[1]}" to parts[2] else null
            }
            .toMap()

        val missing = mutableListOf<String>()
        for (dep in pomDeps) {
            val ga = "${dep.groupId}:${dep.artifactId}"
            val resolvedVersion = runtimeModulesByGa[ga]
            if (resolvedVersion == null) {
                missing.add("$ga:${dep.version} (scope=${dep.scope})")
            }
        }

        assertTrue(
            "Missing kotlin-compiler-embeddable POM dependencies on app debugRuntimeClasspath: $missing",
            missing.isEmpty()
        )

        // trove4j is referenced by FileUtil.<clinit> inside kotlin-compiler-embeddable-2.4.21.jar
        // even though it is no longer listed in the POM.
        assertTrue(
            "org.jetbrains.intellij.deps:trove4j must be present on app debugRuntimeClasspath",
            runtimeModulesByGa.containsKey("org.jetbrains.intellij.deps:trove4j")
        )
    }

    @Test
    fun `trove4j TObjectHashingStrategy and IntelliJ FileUtil load without NoClassDefFoundError`() {
        val strategyClass = Class.forName("gnu.trove.TObjectHashingStrategy")
        assertNotNull(strategyClass)
        val fileUtilClass = Class.forName("org.jetbrains.kotlin.com.intellij.openapi.util.io.FileUtil")
        assertNotNull(fileUtilClass)
        val canonicalField = fileUtilClass.getDeclaredField("FILE_HASHING_STRATEGY")
        canonicalField.isAccessible = true
        assertFalse("FILE_HASHING_STRATEGY must not be null", canonicalField.get(null) == null)
    }
}
