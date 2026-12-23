package com.example.engine.compiler

import com.example.engine.gradle.OnlineMavenFetcher
import java.io.File
import java.nio.charset.StandardCharsets

/**
 * Generates Android `res/values/google_services_generated.xml` from `google-services.json`,
 * mirroring the core resource generation step of `com.google.gms.google-services`.
 */
object GoogleServicesJsonGenerator {

    data class GenerationResult(
        val generatedXmlFile: File?,
        val matchedPackageName: String?,
        val resourceCount: Int,
        val warning: String? = null
    )

    fun findGoogleServicesJson(moduleDir: File, projectRoot: File): File? {
        return listOf(
            File(moduleDir, "google-services.json"),
            File(moduleDir, "src/main/google-services.json"),
            File(projectRoot, "google-services.json")
        ).firstOrNull { it.isFile }
    }

    @Suppress("UNCHECKED_CAST")
    fun generateValuesXml(
        googleServicesJsonFile: File,
        applicationId: String,
        outputResDir: File
    ): GenerationResult {
        if (!googleServicesJsonFile.isFile) {
            return GenerationResult(null, null, 0, "google-services.json not found.")
        }
        val raw = runCatching { googleServicesJsonFile.readText(StandardCharsets.UTF_8) }.getOrElse { err ->
            return GenerationResult(null, null, 0, "Unable to read google-services.json: ${err.message}")
        }
        val root = OnlineMavenFetcher.parseJsonObject(raw)
            ?: return GenerationResult(null, null, 0, "Invalid JSON in google-services.json.")

        val projectInfo = root["project_info"] as? Map<String, Any?>
        val clients = (root["client"] as? List<*>)?.mapNotNull { it as? Map<String, Any?> }.orEmpty()
        if (clients.isEmpty()) {
            return GenerationResult(null, null, 0, "google-services.json contains no client entries.")
        }

        fun clientPackage(client: Map<String, Any?>): String? {
            val clientInfo = client["client_info"] as? Map<String, Any?> ?: return null
            val androidInfo = clientInfo["android_client_info"] as? Map<String, Any?> ?: return null
            return (androidInfo["package_name"] as? String)?.takeIf { it.isNotBlank() }
        }

        val exactClient = clients.firstOrNull { clientPackage(it) == applicationId }
        val chosenClient = exactClient ?: clients.first()
        val chosenPkg = clientPackage(chosenClient)
        val warning = if (exactClient == null && chosenPkg != null) {
            "google-services.json has no client for '$applicationId'; using '$chosenPkg'."
        } else null

        val resources = linkedMapOf<String, String>()
        (projectInfo?.get("project_number") as? String)?.takeIf { it.isNotBlank() }
            ?.let { resources["gcm_defaultSenderId"] = it }
        (projectInfo?.get("firebase_url") as? String)?.takeIf { it.isNotBlank() }
            ?.let { resources["firebase_database_url"] = it }
        (projectInfo?.get("project_id") as? String)?.takeIf { it.isNotBlank() }
            ?.let { resources["project_id"] = it }
        (projectInfo?.get("storage_bucket") as? String)?.takeIf { it.isNotBlank() }
            ?.let { resources["google_storage_bucket"] = it }

        val clientInfo = chosenClient["client_info"] as? Map<String, Any?>
        (clientInfo?.get("mobilesdk_app_id") as? String)?.takeIf { it.isNotBlank() }
            ?.let { resources["google_app_id"] = it }

        val apiKeyList = (chosenClient["api_key"] as? List<*>)?.mapNotNull { it as? Map<String, Any?> }.orEmpty()
        val apiKey = apiKeyList.firstNotNullOfOrNull { (it["current_key"] as? String)?.takeIf { k -> k.isNotBlank() } }
        if (apiKey != null) {
            resources["google_api_key"] = apiKey
            resources["google_crash_reporting_api_key"] = apiKey
        }

        val oauthClients = (chosenClient["oauth_client"] as? List<*>)?.mapNotNull { it as? Map<String, Any?> }.orEmpty()
        val webClientId = oauthClients.firstOrNull {
            val typeNum = (it["client_type"] as? Number)?.toInt()
            typeNum == 3
        }?.get("client_id") as? String
        if (!webClientId.isNullOrBlank()) {
            resources["default_web_client_id"] = webClientId
        }

        if (resources.isEmpty()) {
            return GenerationResult(null, chosenPkg, 0, "google-services.json contained no usable Firebase resource values.")
        }

        val valuesDir = File(outputResDir, "values").apply { mkdirs() }
        val xmlFile = File(valuesDir, "google_services_generated.xml")
        val xmlContent = buildString {
            appendLine("""<?xml version="1.0" encoding="utf-8"?>""")
            appendLine("<resources>")
            resources.forEach { (name, value) ->
                appendLine("""    <string name="${escapeXml(name)}" translatable="false">${escapeXml(value)}</string>""")
            }
            appendLine("</resources>")
        }
        xmlFile.writeText(xmlContent, StandardCharsets.UTF_8)
        return GenerationResult(
            generatedXmlFile = xmlFile,
            matchedPackageName = chosenPkg,
            resourceCount = resources.size,
            warning = warning
        )
    }

    private fun escapeXml(input: String): String {
        return buildString(input.length) {
            for (c in input) {
                when (c) {
                    '&' -> append("&amp;")
                    '<' -> append("&lt;")
                    '>' -> append("&gt;")
                    '"' -> append("&quot;")
                    '\'' -> append("\\'")
                    else -> append(c)
                }
            }
        }
    }
}
