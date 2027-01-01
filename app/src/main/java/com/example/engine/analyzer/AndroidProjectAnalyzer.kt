package com.example.engine.analyzer

import android.util.Xml
import com.example.engine.gradle.OfflineDependencyResolver
import com.example.model.BuildCapabilityTier
import com.example.model.BuildConfigFieldSpec
import com.example.model.BuildMode
import com.example.model.BuildRequirementsAssessment
import com.example.model.DetectedProjectInfo
import com.example.model.ProjectType
import org.xmlpull.v1.XmlPullParser
import java.io.File
import java.io.StringReader

class AndroidProjectAnalyzer {

    fun analyze(extractedRoot: File): DetectedProjectInfo {
        val projectRoot = resolveEffectiveProjectRoot(extractedRoot)

        val settingsFile = listOf("settings.gradle.kts", "settings.gradle")
            .map { File(projectRoot, it) }
            .firstOrNull { it.isFile }

        val rootBuildFile = listOf("build.gradle.kts", "build.gradle")
            .map { File(projectRoot, it) }
            .firstOrNull { it.isFile }

        val versionCatalogFile = File(projectRoot, "gradle/libs.versions.toml").takeIf { it.isFile }
        val wrapperPropsFile = File(projectRoot, "gradle/wrapper/gradle-wrapper.properties").takeIf { it.isFile }

        val ignoredWalkDirs = setOf(".gradle", "build", ".git", ".idea", "__MACOSX")
        val allFiles = projectRoot.walkTopDown()
            .onEnter { dir -> dir == projectRoot || dir.name !in ignoredWalkDirs }
            .filter { it.isFile }
            .toList()

        val kotlinFiles = allFiles.filter { it.extension.equals("kt", ignoreCase = true) }
        val javaFiles = allFiles.filter { it.extension.equals("java", ignoreCase = true) }
        val xmlFiles = allFiles.filter {
            it.extension.equals("xml", ignoreCase = true) &&
                it.path.contains("${File.separator}res${File.separator}")
        }
        val assetFiles = allFiles.filter {
            it.path.contains("${File.separator}assets${File.separator}")
        }
        val localLibs = allFiles.filter {
            it.extension.equals("jar", ignoreCase = true) ||
                it.extension.equals("aar", ignoreCase = true)
        }
        val htmlFiles = allFiles.filter {
            it.name.equals("index.html", ignoreCase = true)
        }

        val modules = detectModules(projectRoot, settingsFile)
        val appBuildFile = findAppModuleBuildFile(projectRoot, modules, rootBuildFile)

        val hasGradleProject = settingsFile != null || rootBuildFile != null || appBuildFile != null
        val manifestFile = findPrimaryManifest(projectRoot, modules)

        if (!hasGradleProject && manifestFile == null) {
            if (htmlFiles.isNotEmpty()) {
                return DetectedProjectInfo(
                    projectType = ProjectType.UNSUPPORTED_WEB_ARCHIVE,
                    projectRootPath = projectRoot.absolutePath,
                    appModuleName = null,
                    applicationId = null,
                    namespace = null,
                    minSdk = null,
                    targetSdk = null,
                    compileSdk = null,
                    versionName = null,
                    versionCode = null,
                    kotlinFileCount = kotlinFiles.size,
                    javaFileCount = javaFiles.size,
                    xmlResourceCount = xmlFiles.size,
                    assetFileCount = assetFiles.size,
                    localLibCount = localLibs.size,
                    gradleWrapperVersion = null,
                    agpVersion = null,
                    kotlinPluginVersion = null,
                    usesCompose = false,
                    modules = emptyList(),
                    declaredDependencies = emptyList(),
                    manifestPermissions = emptyList(),
                    warnings = listOf(
                        "Found ${htmlFiles.size} HTML entry file(s) without Android Gradle build scripts. Web-to-APK wrapping is disabled."
                    )
                )
            }

            return DetectedProjectInfo(
                projectType = ProjectType.UNSUPPORTED_UNKNOWN,
                projectRootPath = projectRoot.absolutePath,
                appModuleName = null,
                applicationId = null,
                namespace = null,
                minSdk = null,
                targetSdk = null,
                compileSdk = null,
                versionName = null,
                versionCode = null,
                kotlinFileCount = kotlinFiles.size,
                javaFileCount = javaFiles.size,
                xmlResourceCount = xmlFiles.size,
                assetFileCount = assetFiles.size,
                localLibCount = localLibs.size,
                gradleWrapperVersion = null,
                agpVersion = null,
                kotlinPluginVersion = null,
                usesCompose = false,
                modules = emptyList(),
                declaredDependencies = emptyList(),
                manifestPermissions = emptyList(),
                warnings = listOf(
                    "No settings.gradle(.kts), build.gradle(.kts), or AndroidManifest.xml found in archive."
                )
            )
        }

        val appBuildText = appBuildFile?.readText().orEmpty()
        val rootBuildText = rootBuildFile?.readText().orEmpty()
        val tomlText = versionCatalogFile?.readText().orEmpty()
        val wrapperText = wrapperPropsFile?.readText().orEmpty()

        val manifestData = manifestFile?.let { parseManifest(it.readText()) }

        val cleanedAppBuild = stripComments(appBuildText)
        val cleanedRootBuild = stripComments(rootBuildText)

        val defaultConfigBlock = extractBraceBlock(cleanedAppBuild, "defaultConfig")
        val buildTypesBlock = extractBraceBlock(cleanedAppBuild, "buildTypes")
        val debugBlock = buildTypesBlock?.let { extractVariantBlock(it, "debug") }
        val releaseBlock = buildTypesBlock?.let { extractVariantBlock(it, "release") }

        val applicationId = defaultConfigBlock?.let { extractStringProperty(it, "applicationId") }
            ?: extractStringProperty(cleanedAppBuild, "applicationId")
            ?: manifestData?.packageName
        val namespace = extractStringProperty(cleanedAppBuild, "namespace")
            ?: manifestData?.packageName
            ?: applicationId

        val minSdk = defaultConfigBlock?.let { extractIntProperty(it, "minSdk") }
            ?: extractIntProperty(cleanedAppBuild, "minSdk")
            ?: manifestData?.minSdk
        val targetSdk = defaultConfigBlock?.let { extractIntProperty(it, "targetSdk") }
            ?: extractIntProperty(cleanedAppBuild, "targetSdk")
            ?: manifestData?.targetSdk
        val compileSdk = extractCompileSdk(cleanedAppBuild)
        val versionCode = defaultConfigBlock?.let { extractIntProperty(it, "versionCode") }
            ?: extractIntProperty(cleanedAppBuild, "versionCode")
        val versionName = defaultConfigBlock?.let { extractStringProperty(it, "versionName") }
            ?: extractStringProperty(cleanedAppBuild, "versionName")

        val debugApplicationIdSuffix = debugBlock?.let { extractStringProperty(it, "applicationIdSuffix") }
        val releaseApplicationIdSuffix = releaseBlock?.let { extractStringProperty(it, "applicationIdSuffix") }
        val debugVersionNameSuffix = debugBlock?.let { extractStringProperty(it, "versionNameSuffix") }
        val releaseVersionNameSuffix = releaseBlock?.let { extractStringProperty(it, "versionNameSuffix") }

        val buildConfigFields = defaultConfigBlock?.let { extractBuildConfigFields(it) }.orEmpty()
        val debugBuildConfigFields = debugBlock?.let { extractBuildConfigFields(it) }.orEmpty()
        val releaseBuildConfigFields = releaseBlock?.let { extractBuildConfigFields(it) }.orEmpty()

        val gradleWrapperVersion = extractGradleWrapperVersion(wrapperText)
        val agpVersion = extractTomlOrPluginVersion(tomlText, cleanedRootBuild, "agp", "com.android.application")
        val kotlinPluginVersion = extractTomlOrPluginVersion(
            tomlText,
            cleanedRootBuild,
            "kotlin",
            "org.jetbrains.kotlin.android"
        )
        val jvmTarget = extractJvmTarget(appBuildText, rootBuildText)

        val usesCompose = Regex("""\bcompose\s*=\s*true\b""").containsMatchIn(cleanedAppBuild) ||
            cleanedAppBuild.contains("kotlin.compose") ||
            cleanedAppBuild.contains("org.jetbrains.kotlin.plugin.compose") ||
            cleanedAppBuild.contains("androidx.compose")

        val (allModuleDependencies, allModulePlugins, allModuleCleanedBuilds) = collectProjectModulesData(
            projectRoot = projectRoot,
            appBuildFile = appBuildFile,
            modules = modules,
            appBuildText = appBuildText,
            tomlText = tomlText
        )
        val combinedCleanedBuild = (listOf(cleanedAppBuild) + allModuleCleanedBuilds).joinToString("\n")
        val dependencies = allModuleDependencies
        val appliedPlugins = allModulePlugins
        val pluginVersions = extractPluginVersions(rootBuildText, appBuildText, tomlText)
        val buildTypes = extractNamedBlockKeys(cleanedAppBuild, "buildTypes")
        val productFlavors = extractNamedBlockKeys(cleanedAppBuild, "productFlavors")
        val annotationProcessors = extractAnnotationProcessors(combinedCleanedBuild, tomlText, appliedPlugins)
        val customGradleTasks = extractCustomGradleTasks(
            (listOf(cleanedRootBuild, cleanedAppBuild) + allModuleCleanedBuilds).joinToString("\n")
        )
        val unsupportedLibraries = OfflineDependencyResolver.findUnbundledLibraryHints(dependencies)

        val hasRootGradleConfig = settingsFile != null || rootBuildFile != null
        val hasGradleWrapper = File(projectRoot, "gradlew").isFile || wrapperPropsFile != null
        val hasGradleWrapperJar = File(projectRoot, "gradle/wrapper/gradle-wrapper.jar").isFile
        val nativeSoFiles = allFiles.filter {
            it.extension.equals("so", ignoreCase = true) &&
                (it.path.contains("${File.separator}jniLibs${File.separator}") ||
                    it.path.contains("${File.separator}libs${File.separator}"))
        }
        val nativeAbisFound = nativeSoFiles.mapNotNull { f ->
            val parent = f.parentFile?.name
            parent?.takeIf {
                it in setOf("arm64-v8a", "armeabi-v7a", "x86_64", "x86")
            }
        }.distinct().sorted()
        val hasNativeLibraries = nativeSoFiles.isNotEmpty()
        val hasCmakeLists = allFiles.any { it.name.equals("CMakeLists.txt", ignoreCase = true) }
        val usesCmakeOrNdk = hasCmakeLists ||
            Regex("""\bexternalNativeBuild\b|\bndkVersion\b|\bndkBuild\b|\bcmake\s*\{""").containsMatchIn(combinedCleanedBuild)

        val allGradleFiles = (listOfNotNull(rootBuildFile, File(projectRoot, "app/build.gradle.kts"), File(projectRoot, "app/build.gradle")) +
            allFiles.filter { it.name == "build.gradle.kts" || it.name == "build.gradle" })
            .distinctBy { it.absolutePath }
        val ownSourceMarkers = detectBuilderOwnSourceMarkers(allGradleFiles)
        val isBuilderOwnSource = ownSourceMarkers.isNotEmpty()
        val artPatchTasks = detectArtPatchTasks(allGradleFiles)

        val usesViewBinding = Regex("""\bviewBinding\s*(?:=\s*|\s+)true\b|\bviewBinding\s*\{\s*enable(?:d)?\s*(?:=\s*|\s+)true""").containsMatchIn(combinedCleanedBuild)
        val usesDataBinding = Regex("""\bdataBinding\s*(?:=\s*|\s+)true\b|\bdataBinding\s*\{\s*enable(?:d)?\s*(?:=\s*|\s+)true""").containsMatchIn(combinedCleanedBuild)
        val usesParcelize = appliedPlugins.any {
            it == "kotlin-parcelize" || it == "org.jetbrains.kotlin.plugin.parcelize"
        } || Regex("""\bkotlin\s*\(\s*["']parcelize["']\s*\)""").containsMatchIn(combinedCleanedBuild)
        val usesKotlinSerialization = appliedPlugins.any {
            it == "org.jetbrains.kotlin.plugin.serialization" || it == "kotlinx-serialization"
        } || Regex("""\bkotlin\s*\(\s*["']plugin\.serialization["']\s*\)""").containsMatchIn(combinedCleanedBuild)
        val usesSafeArgs = appliedPlugins.any {
            it.startsWith("androidx.navigation.safeargs")
        }
        val usesCoreLibraryDesugaring = Regex("""\b(?:isCoreLibraryDesugaringEnabled|coreLibraryDesugaringEnabled)\s*(?:=\s*|\s+)true\b""").containsMatchIn(combinedCleanedBuild) ||
            extractTopLevelDependenciesBlocks(combinedCleanedBuild).any { block ->
                Regex("""(?m)^\s*coreLibraryDesugaring\b""").containsMatchIn(block)
            }
        val usesMultidex = Regex("""\bmultiDexEnabled\s*(?:=\s*|\s+)true\b""").containsMatchIn(combinedCleanedBuild) ||
            dependencies.any { it.startsWith("androidx.multidex:") || it.startsWith("com.android.support:multidex:") }

        val projectType = when {
            modules.size > 1 && hasGradleProject -> ProjectType.ANDROID_STUDIO_MULTI_MODULE
            kotlinFiles.isNotEmpty() || cleanedAppBuild.contains("kotlin") || tomlText.contains("kotlin") ->
                ProjectType.KOTLIN_ANDROID_GRADLE
            javaFiles.isNotEmpty() || hasGradleProject -> ProjectType.JAVA_ANDROID_GRADLE
            else -> ProjectType.UNSUPPORTED_UNKNOWN
        }

        val warnings = buildList {
            if (gradleWrapperVersion == null) {
                add("gradle-wrapper.properties missing; Gradle version is unspecified.")
            }
            if (kotlinFiles.isEmpty() && javaFiles.isEmpty()) {
                add("No Kotlin (.kt) or Java (.java) source files detected.")
            }
            if (manifestFile == null) {
                add("Primary AndroidManifest.xml was not found.")
            }
            if (unsupportedLibraries.isNotEmpty()) {
                add(
                    "Unbundled library dependency detected (not included in offline repo): " +
                        unsupportedLibraries.joinToString(", ")
                )
            }
            if (annotationProcessors.isNotEmpty()) {
                add(
                    "Annotation processing detected (${annotationProcessors.joinToString(", ")}). " +
                        "Offline compiler runs ECJ with -proc:none and does not execute KSP/kapt (Room, Hilt, Dagger, Moshi codegen will not run)."
                )
            }
            if (customGradleTasks.isNotEmpty()) {
                add(
                    "Custom Gradle task(s) detected (${customGradleTasks.joinToString(", ")}): " +
                        "on-device offline builder parses build scripts statically and does not execute arbitrary Gradle tasks."
                )
            }
            if (productFlavors.isNotEmpty()) {
                add(
                    "Detected product flavors (${productFlavors.joinToString()}): " +
                        "on-device offline builder does not run flavor-specific Gradle variants; builds default debug/release outputs."
                )
            }
            if (usesViewBinding) {
                add("ViewBinding enabled (viewBinding = true): generating *Binding classes on-device.")
            }
            if (usesDataBinding) {
                add("DataBinding enabled (dataBinding = true): generating one-way <layout> *Binding classes on-device (two-way @={} and custom @BindingAdapter require kapt/full Gradle).")
            }
            if (usesParcelize) {
                add("kotlin-parcelize plugin detected: offline builder does not run the Parcelize compiler plugin.")
            }
            if (usesKotlinSerialization) {
                add("kotlinx.serialization plugin detected: offline builder does not run the Serialization compiler plugin.")
            }
            if (usesSafeArgs) {
                add("Navigation Safe Args plugin detected: generating *Directions / *Args classes on-device from res/navigation/*.xml.")
            }
            if (usesCoreLibraryDesugaring) {
                add("Core library desugaring enabled: D8 runs without desugar_jdk_libs; Java 8+/11+ APIs may fail on older Android versions.")
            }
            if (usesMultidex && (minSdk ?: 24) >= 21) {
                add("Multidex declared with minSdk ${minSdk ?: 24}: ignored automatically because Android API 21+ supports native multidex.")
            }
            val totalCustomBc = buildConfigFields.size + debugBuildConfigFields.size + releaseBuildConfigFields.size
            if (totalCustomBc > 0) {
                add(
                    "Parsed $totalCustomBc custom BuildConfig field(s) from Gradle DSL " +
                        "(default=${buildConfigFields.size}, debug=${debugBuildConfigFields.size}, release=${releaseBuildConfigFields.size})."
                )
            }
        }

        val desktopOnlyReasons = buildList {
            if (artPatchTasks.isNotEmpty()) {
                add("Desktop-only ART bytecode patch task(s) required: ${artPatchTasks.joinToString(", ")}")
            }
            if (ownSourceMarkers.isNotEmpty()) {
                add("ZIP2APK Builder self-source build markers detected (${ownSourceMarkers.joinToString(", ")}) requiring full Gradle compilation")
            }
            if (usesCmakeOrNdk) {
                add("Native CMake/NDK build (externalNativeBuild / CMakeLists.txt) requires desktop Android SDK + NDK")
            }
            val hasRealProcessorArtifacts = annotationProcessors.any { !it.startsWith("plugin:") }
            if (hasRealProcessorArtifacts && kotlinFiles.isNotEmpty()) {
                add("KSP/kapt annotation processors (${annotationProcessors.filterNot { it.startsWith("plugin:") }.joinToString(", ")}) require full Gradle")
            }
            if (usesParcelize) {
                add("kotlin-parcelize compiler plugin requires full Gradle")
            }
            if (usesKotlinSerialization) {
                add("kotlinx.serialization compiler plugin requires full Gradle")
            }
        }

        val capabilityTier = when {
            !hasGradleProject && manifestFile == null -> BuildCapabilityTier.SOURCE_EXPORT_ONLY
            desktopOnlyReasons.isNotEmpty() -> BuildCapabilityTier.CLOUD_REQUIRED
            else -> BuildCapabilityTier.LOCAL_COMPATIBLE
        }

        val recommendedMode = when (capabilityTier) {
            BuildCapabilityTier.LOCAL_COMPATIBLE -> BuildMode.LOCAL_NATIVE_BUILD
            BuildCapabilityTier.CLOUD_REQUIRED -> BuildMode.CLOUD_GRADLE_BUILD
            BuildCapabilityTier.SOURCE_EXPORT_ONLY -> BuildMode.SOURCE_EXPORT_ONLY
        }

        val requirementsSummary = when (capabilityTier) {
            BuildCapabilityTier.LOCAL_COMPATIBLE ->
                "Compatible with on-device native compilation (${recommendedMode.label})."
            BuildCapabilityTier.CLOUD_REQUIRED ->
                "Valid Android project requiring desktop Gradle tooling (${desktopOnlyReasons.size} requirement(s)). Route to ${recommendedMode.label} via GitHub Actions."
            BuildCapabilityTier.SOURCE_EXPORT_ONLY ->
                "Incomplete Gradle/Android structure — available for ${recommendedMode.label}."
        }

        val buildRequirements = BuildRequirementsAssessment(
            capabilityTier = capabilityTier,
            recommendedMode = recommendedMode,
            hasRootGradleConfig = hasRootGradleConfig,
            hasGradleWrapper = hasGradleWrapper,
            hasGradleWrapperJar = hasGradleWrapperJar,
            gradleVersion = gradleWrapperVersion,
            requiredJdkVersion = jvmTarget ?: "17",
            agpVersion = agpVersion,
            kotlinVersion = kotlinPluginVersion,
            customGradleTasks = customGradleTasks,
            artPatchTasks = artPatchTasks,
            requiredDependencies = dependencies,
            compileSdkRequired = compileSdk,
            hasNativeLibraries = hasNativeLibraries,
            nativeAbisFound = nativeAbisFound,
            usesCmakeOrNdk = usesCmakeOrNdk,
            desktopOnlyReasons = desktopOnlyReasons,
            isBuilderOwnSource = isBuilderOwnSource,
            ownSourceMarkers = ownSourceMarkers,
            summary = requirementsSummary
        )

        return DetectedProjectInfo(
            projectType = projectType,
            projectRootPath = projectRoot.absolutePath,
            appModuleName = appBuildFile?.parentFile?.name,
            applicationId = applicationId,
            namespace = namespace,
            minSdk = minSdk,
            targetSdk = targetSdk,
            compileSdk = compileSdk,
            versionName = versionName,
            versionCode = versionCode,
            kotlinFileCount = kotlinFiles.size,
            javaFileCount = javaFiles.size,
            xmlResourceCount = xmlFiles.size,
            assetFileCount = assetFiles.size,
            localLibCount = localLibs.size,
            gradleWrapperVersion = gradleWrapperVersion,
            agpVersion = agpVersion,
            kotlinPluginVersion = kotlinPluginVersion,
            jvmTarget = jvmTarget,
            usesCompose = usesCompose,
            modules = modules,
            declaredDependencies = dependencies,
            appliedPlugins = appliedPlugins,
            pluginVersions = pluginVersions,
            buildTypes = buildTypes,
            productFlavors = productFlavors,
            manifestPermissions = manifestData?.permissions.orEmpty(),
            warnings = warnings,
            buildConfigFields = buildConfigFields,
            debugBuildConfigFields = debugBuildConfigFields,
            releaseBuildConfigFields = releaseBuildConfigFields,
            debugApplicationIdSuffix = debugApplicationIdSuffix,
            releaseApplicationIdSuffix = releaseApplicationIdSuffix,
            debugVersionNameSuffix = debugVersionNameSuffix,
            releaseVersionNameSuffix = releaseVersionNameSuffix,
            annotationProcessors = annotationProcessors,
            customGradleTasks = customGradleTasks,
            unsupportedLibraries = unsupportedLibraries,
            usesViewBinding = usesViewBinding,
            usesDataBinding = usesDataBinding,
            usesParcelize = usesParcelize,
            usesKotlinSerialization = usesKotlinSerialization,
            usesSafeArgs = usesSafeArgs,
            usesCoreLibraryDesugaring = usesCoreLibraryDesugaring,
            usesMultidex = usesMultidex,
            isBuilderOwnSource = isBuilderOwnSource,
            hasRootGradleConfig = hasRootGradleConfig,
            hasGradleWrapper = hasGradleWrapper,
            hasGradleWrapperJar = hasGradleWrapperJar,
            hasNativeLibraries = hasNativeLibraries,
            nativeAbisFound = nativeAbisFound,
            usesCmakeOrNdk = usesCmakeOrNdk,
            artPatchTasks = artPatchTasks,
            ownSourceMarkers = ownSourceMarkers,
            buildRequirements = buildRequirements
        )
    }

    private fun detectBuilderOwnSourceMarkers(gradleFiles: List<File>): List<String> {
        val markers = listOf("kotlinCompilerRaw", "PatchKotlinCompilerTask", "ArtPatchTask")
        val found = linkedSetOf<String>()
        gradleFiles.distinctBy { it.absolutePath }.forEach { f ->
            if (!f.isFile) return@forEach
            runCatching {
                val text = f.readText()
                markers.forEach { marker ->
                    if (text.contains(marker)) found.add(marker)
                }
            }
        }
        return found.toList()
    }

    private fun detectArtPatchTasks(gradleFiles: List<File>): List<String> {
        val taskMarkers = listOf(
            "ArtPatchTask",
            "PatchKotlinCompilerTask",
            "VerifyArtCompatTask",
            "WriteRuntimeClasspathCoordsTask",
            "patchKotlinCompilerForArt",
            "patchEcjForArt",
            "verifyArtCompat"
        )
        val found = linkedSetOf<String>()
        gradleFiles.distinctBy { it.absolutePath }.forEach { f ->
            if (!f.isFile) return@forEach
            runCatching {
                val text = f.readText()
                taskMarkers.forEach { marker ->
                    if (text.contains(marker)) found.add(marker)
                }
            }
        }
        return found.toList()
    }

    private fun resolveEffectiveProjectRoot(extractedRoot: File): File {
        var current = extractedRoot
        repeat(2) {
            val hasMarker = listOf("settings.gradle.kts", "settings.gradle", "build.gradle.kts", "build.gradle")
                .any { File(current, it).isFile }
            if (hasMarker) return current

            val children = current.listFiles()?.filter { !it.name.startsWith("__MACOSX") }.orEmpty()
            if (children.size == 1 && children.first().isDirectory) {
                current = children.first()
            } else {
                return current
            }
        }
        return current
    }

    private fun detectModules(projectRoot: File, settingsFile: File?): List<String> {
        if (settingsFile != null) {
            val content = settingsFile.readText()
            val regex = Regex("""include\s*\(([^)]+)\)|include\s+([^\r\n]+)""")
            val found = mutableListOf<String>()
            regex.findAll(content).forEach { match ->
                val raw = match.groupValues[1].ifBlank { match.groupValues[2] }
                raw.split(",")
                    .map { it.trim().trim('"', '\'') }
                    .filter { it.isNotBlank() }
                    .forEach { found.add(it) }
            }
            if (found.isNotEmpty()) return found.distinct()
        }
        return if (File(projectRoot, "app/build.gradle.kts").isFile || File(projectRoot, "app/build.gradle").isFile) {
            listOf(":app")
        } else {
            emptyList()
        }
    }

    private fun findAppModuleBuildFile(
        projectRoot: File,
        modules: List<String>,
        rootBuildFile: File?
    ): File? {
        val candidateDirs = buildList {
            add(File(projectRoot, "app"))
            modules.forEach { module ->
                val relative = module.removePrefix(":").replace(':', File.separatorChar)
                if (relative.isNotBlank()) add(File(projectRoot, relative))
            }
        }
        for (dir in candidateDirs) {
            listOf("build.gradle.kts", "build.gradle")
                .map { File(dir, it) }
                .firstOrNull { it.isFile }
                ?.let { file ->
                    val text = file.readText()
                    if (text.contains("com.android.application") || text.contains("android.application")) {
                        return file
                    }
                }
        }
        return candidateDirs.firstNotNullOfOrNull { dir ->
            listOf("build.gradle.kts", "build.gradle").map { File(dir, it) }.firstOrNull { it.isFile }
        } ?: rootBuildFile?.takeIf { it.readText().contains("com.android.application") }
    }

    private fun findPrimaryManifest(projectRoot: File, modules: List<String>): File? {
        val candidates = buildList {
            add(File(projectRoot, "app/src/main/AndroidManifest.xml"))
            modules.forEach { module ->
                val relative = module.removePrefix(":").replace(':', File.separatorChar)
                if (relative.isNotBlank()) {
                    add(File(projectRoot, "$relative/src/main/AndroidManifest.xml"))
                }
            }
            add(File(projectRoot, "src/main/AndroidManifest.xml"))
            add(File(projectRoot, "AndroidManifest.xml"))
        }
        return candidates.firstOrNull { it.isFile }
    }

    private fun extractStringProperty(text: String, key: String): String? {
        val regex = Regex("""\b$key(?:\s*=\s*|\s*\(\s*|\s+)["']([^"']+)["']""")
        return regex.find(text)?.groupValues?.getOrNull(1)
    }

    private fun extractIntProperty(text: String, key: String): Int? {
        val regex = Regex("""\b(?:$key|${key}Version)(?:\s*=\s*|\s*\(\s*|\s+)(\d+)""")
        return regex.find(text)?.groupValues?.getOrNull(1)?.toIntOrNull()
    }

    private fun extractCompileSdk(text: String): Int? {
        val releaseRegex = Regex("""compileSdk\s*\{[^}]*release\s*\(\s*(\d+)\s*\)""")
        releaseRegex.find(text)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { return it }
        return extractIntProperty(text, "compileSdk")
    }

    private fun extractGradleWrapperVersion(wrapperText: String): String? {
        val regex = Regex("""gradle-([0-9]+\.[0-9]+(?:\.[0-9]+)?)-""")
        return regex.find(wrapperText)?.groupValues?.getOrNull(1)
    }

    private fun extractTomlOrPluginVersion(
        tomlText: String,
        rootBuildText: String,
        tomlKey: String,
        pluginId: String
    ): String? {
        val tomlRegex = Regex("""(?m)^$tomlKey\s*=\s*["']([^"']+)["']""")
        tomlRegex.find(tomlText)?.groupValues?.getOrNull(1)?.let { return it }

        val pluginRegex = Regex("""id\s*\(\s*["']$pluginId["']\s*\)\s*version\s*["']([^"']+)["']""")
        return pluginRegex.find(rootBuildText)?.groupValues?.getOrNull(1)
    }

    internal fun extractJvmTarget(appBuildText: String, rootBuildText: String = ""): String? {
        val combined = stripComments(appBuildText + "\n" + rootBuildText)

        // kotlin { compilerOptions { jvmTarget.set(JvmTarget.JVM_17) } } or JvmTarget.JVM_1_8
        Regex("""JvmTarget\.JVM_(1_8|8|11|17|21)\b""").find(combined)?.groupValues?.getOrNull(1)?.let {
            return normalizeJvmVersion(it)
        }
        // kotlinOptions { jvmTarget = "17" } or jvmTarget = '1.8'
        Regex("""\bjvmTarget\s*(?:=\s*|\(\s*|\s+)["']?(1\.8|8|11|17|21)["']?""").find(combined)?.groupValues?.getOrNull(1)?.let {
            return normalizeJvmVersion(it)
        }
        // kotlin { jvmToolchain(17) }
        Regex("""\bjvmToolchain\s*\(\s*(8|11|17|21)\s*\)""").find(combined)?.groupValues?.getOrNull(1)?.let {
            return normalizeJvmVersion(it)
        }
        // compileOptions { targetCompatibility / sourceCompatibility = JavaVersion.VERSION_17 }
        Regex("""\b(?:targetCompatibility|sourceCompatibility)\s*(?:=\s*|\s+)(?:JavaVersion\.VERSION_(1_8|8|11|17|21)|["']?(1\.8|8|11|17|21)["']?)""")
            .find(combined)?.let { m ->
                val raw = m.groupValues[1].ifBlank { m.groupValues[2] }
                if (raw.isNotBlank()) return normalizeJvmVersion(raw)
            }
        return null
    }

    private fun normalizeJvmVersion(raw: String): String = when (raw.trim()) {
        "1_8", "1.8", "8" -> "1.8"
        "11" -> "11"
        "17" -> "17"
        "21" -> "21"
        else -> "11"
    }

    /**
     * Strips `//` line comments and `/* ... */` block comments while preserving
     * string literals (`"..."`, `'...'`, and Kotlin `"""..."""`), so URLs like
     * `"https://api.example.com"` inside `buildConfigField` are never truncated.
     */
    internal fun stripComments(text: String): String {
        val sb = StringBuilder(text.length)
        var i = 0
        val n = text.length
        while (i < n) {
            val c = text[i]
            // Triple-quoted Kotlin string literal
            if (c == '"' && i + 2 < n && text[i + 1] == '"' && text[i + 2] == '"') {
                sb.append("\"\"\"")
                i += 3
                while (i < n) {
                    if (text[i] == '"' && i + 2 < n && text[i + 1] == '"' && text[i + 2] == '"') {
                        sb.append("\"\"\"")
                        i += 3
                        break
                    }
                    sb.append(text[i])
                    i++
                }
                continue
            }
            // Regular double- or single-quoted string literal
            if (c == '"' || c == '\'') {
                val quote = c
                sb.append(c)
                i++
                while (i < n) {
                    val ch = text[i]
                    sb.append(ch)
                    if (ch == '\\' && i + 1 < n) {
                        i++
                        sb.append(text[i])
                    } else if (ch == quote) {
                        i++
                        break
                    }
                    i++
                }
                continue
            }
            // Block comment /* ... */
            if (c == '/' && i + 1 < n && text[i + 1] == '*') {
                i += 2
                while (i < n) {
                    if (text[i] == '\n') sb.append('\n')
                    if (text[i] == '*' && i + 1 < n && text[i + 1] == '/') {
                        i += 2
                        break
                    }
                    i++
                }
                continue
            }
            // Line comment // ...
            if (c == '/' && i + 1 < n && text[i + 1] == '/') {
                i += 2
                while (i < n && text[i] != '\n') {
                    i++
                }
                continue
            }
            sb.append(c)
            i++
        }
        return sb.toString()
    }

    internal fun extractBraceBlock(text: String, blockName: String): String? {
        val headerRegex = Regex("""(?<![A-Za-z0-9_.])${Regex.escape(blockName)}\s*\{""")
        val match = headerRegex.find(text) ?: return null
        val braceStart = text.indexOf('{', match.range.first)
        if (braceStart < 0) return null
        return sliceBalancedBraces(text, braceStart)
    }

    internal fun extractVariantBlock(buildTypesBody: String, variantName: String): String? {
        val escaped = Regex.escape(variantName)
        val patterns = listOf(
            Regex("""(?:getByName|named|create|maybeCreate)\s*\(\s*["']$escaped["']\s*\)\s*\{"""),
            Regex("""(?m)^\s*$escaped\s*\{""")
        )
        for (pattern in patterns) {
            val match = pattern.find(buildTypesBody) ?: continue
            val braceStart = buildTypesBody.indexOf('{', match.range.first)
            if (braceStart >= 0) {
                return sliceBalancedBraces(buildTypesBody, braceStart)
            }
        }
        return null
    }

    private fun sliceBalancedBraces(text: String, braceStart: Int): String? {
        var depth = 0
        var i = braceStart
        val n = text.length
        while (i < n) {
            val c = text[i]
            if (c == '"' && i + 2 < n && text[i + 1] == '"' && text[i + 2] == '"') {
                i += 3
                while (i < n) {
                    if (text[i] == '"' && i + 2 < n && text[i + 1] == '"' && text[i + 2] == '"') {
                        i += 3
                        break
                    }
                    i++
                }
                continue
            }
            if (c == '"' || c == '\'') {
                val quote = c
                i++
                while (i < n) {
                    if (text[i] == '\\' && i + 1 < n) {
                        i += 2
                        continue
                    }
                    if (text[i] == quote) {
                        i++
                        break
                    }
                    i++
                }
                continue
            }
            when (c) {
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) {
                        return text.substring(braceStart + 1, i)
                    }
                }
            }
            i++
        }
        return null
    }

    internal fun extractBuildConfigFields(blockText: String): List<BuildConfigFieldSpec> {
        val result = linkedMapOf<String, BuildConfigFieldSpec>()
        val headerRegex = Regex("""(?m)^\s*buildConfigField\b""")
        headerRegex.findAll(blockText).forEach { match ->
            var i = match.range.last + 1
            while (i < blockText.length && blockText[i].isWhitespace() && blockText[i] != '\n') i++
            if (i >= blockText.length) return@forEach

            val rawArgsText = if (blockText[i] == '(') {
                val endIdx = findMatchingCloseParen(blockText, i) ?: return@forEach
                blockText.substring(i + 1, endIdx)
            } else {
                val lineEnd = blockText.indexOf('\n', i).let { if (it < 0) blockText.length else it }
                blockText.substring(i, lineEnd)
            }

            val parts = splitTopLevelCommaArgs(rawArgsText)
            if (parts.size < 3) return@forEach
            val type = unquoteGradleString(parts[0])?.trim().orEmpty()
            val name = unquoteGradleString(parts[1])?.trim().orEmpty()
            val value = unquoteGradleString(parts[2])?.trim().orEmpty()
            if (type.isNotBlank() && name.isNotBlank() && value.isNotBlank()) {
                result[name] = BuildConfigFieldSpec(type = type, name = name, value = value)
            }
        }
        return result.values.toList()
    }

    private fun findMatchingCloseParen(text: String, openIdx: Int): Int? {
        var depth = 0
        var i = openIdx
        val n = text.length
        while (i < n) {
            val c = text[i]
            if (c == '"' && i + 2 < n && text[i + 1] == '"' && text[i + 2] == '"') {
                i += 3
                while (i < n) {
                    if (text[i] == '"' && i + 2 < n && text[i + 1] == '"' && text[i + 2] == '"') {
                        i += 3
                        break
                    }
                    i++
                }
                continue
            }
            if (c == '"' || c == '\'') {
                val quote = c
                i++
                while (i < n) {
                    if (text[i] == '\\' && i + 1 < n) {
                        i += 2
                        continue
                    }
                    if (text[i] == quote) {
                        i++
                        break
                    }
                    i++
                }
                continue
            }
            when (c) {
                '(' -> depth++
                ')' -> {
                    depth--
                    if (depth == 0) return i
                }
            }
            i++
        }
        return null
    }

    private fun splitTopLevelCommaArgs(raw: String): List<String> {
        val out = mutableListOf<String>()
        val cur = StringBuilder()
        var i = 0
        val n = raw.length
        var parenDepth = 0
        while (i < n) {
            val c = raw[i]
            if (c == '"' && i + 2 < n && raw[i + 1] == '"' && raw[i + 2] == '"') {
                cur.append("\"\"\"")
                i += 3
                while (i < n) {
                    if (raw[i] == '"' && i + 2 < n && raw[i + 1] == '"' && raw[i + 2] == '"') {
                        cur.append("\"\"\"")
                        i += 3
                        break
                    }
                    cur.append(raw[i])
                    i++
                }
                continue
            }
            if (c == '"' || c == '\'') {
                val quote = c
                cur.append(c)
                i++
                while (i < n) {
                    val ch = raw[i]
                    cur.append(ch)
                    if (ch == '\\' && i + 1 < n) {
                        i++
                        cur.append(raw[i])
                    } else if (ch == quote) {
                        i++
                        break
                    }
                    i++
                }
                continue
            }
            when {
                c == '(' -> {
                    parenDepth++
                    cur.append(c)
                }
                c == ')' -> {
                    if (parenDepth > 0) parenDepth--
                    cur.append(c)
                }
                c == ',' && parenDepth == 0 -> {
                    out.add(cur.toString().trim())
                    cur.setLength(0)
                }
                else -> cur.append(c)
            }
            i++
        }
        val tail = cur.toString().trim()
        if (tail.isNotEmpty()) out.add(tail)
        return out
    }

    private fun unquoteGradleString(token: String): String? {
        val t = token.trim()
        if (t.length >= 6 && t.startsWith("\"\"\"") && t.endsWith("\"\"\"")) {
            return t.removePrefix("\"\"\"").removeSuffix("\"\"\"")
        }
        if (t.length >= 2 && ((t.startsWith('"') && t.endsWith('"')) || (t.startsWith('\'') && t.endsWith('\'')))) {
            val quote = t.first()
            val inner = t.substring(1, t.length - 1)
            val out = StringBuilder(inner.length)
            var i = 0
            while (i < inner.length) {
                val ch = inner[i]
                if (ch == '\\' && i + 1 < inner.length) {
                    val next = inner[i + 1]
                    when (next) {
                        '"' -> out.append('"')
                        '\'' -> out.append('\'')
                        '\\' -> out.append('\\')
                        'n' -> out.append("\\n")
                        't' -> out.append("\\t")
                        'r' -> out.append("\\r")
                        else -> out.append(next)
                    }
                    i += 2
                } else if (ch == quote) {
                    out.append(ch)
                    i++
                } else {
                    out.append(ch)
                    i++
                }
            }
            return out.toString()
        }
        return t.takeIf { it.isNotBlank() }
    }

    private fun extractTomlSection(tomlText: String, sectionName: String): String {
        val headerRegex = Regex("""(?m)^\s*\[${Regex.escape(sectionName)}\]\s*$""")
        val match = headerRegex.find(tomlText) ?: return ""
        val after = tomlText.substring(match.range.last + 1)
        val nextHeader = Regex("""(?m)^\s*\[[^\]\r\n]+\]\s*$""").find(after)
        return if (nextHeader != null) after.substring(0, nextHeader.range.first) else after
    }

    private fun buildTomlVersionCatalogMaps(tomlText: String): Pair<Map<String, String>, Map<String, List<String>>> {
        val hasSectionHeaders = Regex("""(?m)^\s*\[(versions|libraries|bundles|plugins)\]\s*$""").containsMatchIn(tomlText)
        val versionsSource = if (hasSectionHeaders) extractTomlSection(tomlText, "versions") else tomlText
        val librariesSource = if (hasSectionHeaders) extractTomlSection(tomlText, "libraries") else tomlText

        val versionsMap = mutableMapOf<String, String>()
        val verRegex = Regex("""(?m)^([A-Za-z0-9_-]+)\s*=\s*["']([^"']+)["']""")
        verRegex.findAll(versionsSource).forEach { m ->
            versionsMap[m.groupValues[1]] = m.groupValues[2]
        }

        val tomlLibsByAlias = mutableMapOf<String, String>()
        val tomlStringRegex = Regex("""(?m)^([A-Za-z0-9_-]+)\s*=\s*["']([^"':\s]+:[^"':\s]+(?::[^"'\s]+)?)["']""")
        tomlStringRegex.findAll(librariesSource).forEach { m ->
            val alias = m.groupValues[1]
            val coord = m.groupValues[2]
            val normalizedKey = alias.replace('-', '.').replace('_', '.').lowercase()
            tomlLibsByAlias[normalizedKey] = coord
        }

        val tomlLineRegex = Regex("""(?m)^([A-Za-z0-9_-]+)\s*=\s*\{([^}]+)\}""")
        tomlLineRegex.findAll(librariesSource).forEach { m ->
            val alias = m.groupValues[1]
            val body = m.groupValues[2]
            val moduleVal = Regex("""\bmodule\s*=\s*["']([^"']+)["']""").find(body)?.groupValues?.getOrNull(1)
            val group = moduleVal?.substringBefore(':', "")?.takeIf { it.isNotBlank() }
                ?: Regex("""\bgroup\s*=\s*["']([^"']+)["']""").find(body)?.groupValues?.getOrNull(1)
            val name = moduleVal?.substringAfter(':', "")?.takeIf { it.isNotBlank() }
                ?: Regex("""\bname\s*=\s*["']([^"']+)["']""").find(body)?.groupValues?.getOrNull(1)
            val ref = Regex("""\bversion\.ref\s*=\s*["']([^"']+)["']""").find(body)?.groupValues?.getOrNull(1)
            val directVer = Regex("""\bversion\s*=\s*["']([^"']+)["']""").find(body)?.groupValues?.getOrNull(1)
            val resolvedVer = directVer ?: ref?.let { versionsMap[it] }.orEmpty()
            if (!group.isNullOrBlank() && !name.isNullOrBlank()) {
                val coord = if (resolvedVer.isNotBlank()) "$group:$name:$resolvedVer" else "$group:$name"
                val normalizedKey = alias.replace('-', '.').replace('_', '.').lowercase()
                tomlLibsByAlias[normalizedKey] = coord
            }
        }

        val bundlesMap = mutableMapOf<String, List<String>>()
        val bundlesSectionIdx = tomlText.indexOf("[bundles]")
        if (bundlesSectionIdx >= 0) {
            val afterBundles = tomlText.substring(bundlesSectionIdx + "[bundles]".length)
            val nextSectionIdx = afterBundles.indexOf('\n' + "[")
            val bundlesBody = if (nextSectionIdx >= 0) afterBundles.substring(0, nextSectionIdx) else afterBundles
            val bundleRegex = Regex("""(?ms)^([A-Za-z0-9_-]+)\s*=\s*\[([^\]]*)\]""")
            bundleRegex.findAll(bundlesBody).forEach { m ->
                val bundleAlias = m.groupValues[1].replace('-', '.').replace('_', '.').lowercase()
                val items = Regex("""["']([^"']+)["']""").findAll(m.groupValues[2])
                    .mapNotNull { item ->
                        val libKey = item.groupValues[1].replace('-', '.').replace('_', '.').lowercase()
                        tomlLibsByAlias[libKey]
                    }
                    .toList()
                if (items.isNotEmpty()) {
                    bundlesMap[bundleAlias] = items
                }
            }
        }
        return tomlLibsByAlias to bundlesMap
    }

    private data class ModulesCollectedData(
        val dependencies: List<String>,
        val appliedPlugins: List<String>,
        val extraCleanedBuilds: List<String>
    )

    private fun collectProjectModulesData(
        projectRoot: File,
        appBuildFile: File?,
        modules: List<String>,
        appBuildText: String,
        tomlText: String
    ): ModulesCollectedData {
        val deps = linkedSetOf<String>()
        val plugins = linkedSetOf<String>()
        val extraCleanedBuilds = mutableListOf<String>()
        val visitedDirs = mutableSetOf<String>()
        val queue = ArrayDeque<File>()

        appBuildFile?.let { file ->
            visitedDirs.add(file.parentFile?.canonicalPath ?: file.canonicalPath)
            deps.addAll(extractDependencies(appBuildText, tomlText))
            plugins.addAll(extractPlugins(appBuildText, tomlText))
            extractProjectModuleReferences(stripComments(appBuildText)).forEach { modPath ->
                val rel = modPath.removePrefix(":").replace(':', File.separatorChar)
                if (rel.isNotBlank()) queue.add(File(projectRoot, rel))
            }
        }
        modules.forEach { mod ->
            val rel = mod.removePrefix(":").replace(':', File.separatorChar)
            if (rel.isNotBlank()) queue.add(File(projectRoot, rel))
        }

        while (queue.isNotEmpty()) {
            val modDir = queue.removeFirst()
            if (!modDir.isDirectory) continue
            val canon = modDir.canonicalPath
            if (canon == projectRoot.canonicalPath || !visitedDirs.add(canon)) continue
            val buildFile = listOf("build.gradle.kts", "build.gradle")
                .map { File(modDir, it) }
                .firstOrNull { it.isFile } ?: continue
            val text = runCatching { buildFile.readText() }.getOrNull().orEmpty()
            val cleaned = stripComments(text)
            extraCleanedBuilds.add(cleaned)
            deps.addAll(extractDependencies(text, tomlText))
            plugins.addAll(extractPlugins(text, tomlText))
            extractProjectModuleReferences(cleaned).forEach { refMod ->
                val rel = refMod.removePrefix(":").replace(':', File.separatorChar)
                if (rel.isNotBlank()) queue.add(File(projectRoot, rel))
            }
        }
        return ModulesCollectedData(
            dependencies = deps.toList(),
            appliedPlugins = plugins.toList(),
            extraCleanedBuilds = extraCleanedBuilds
        )
    }

    internal fun extractProjectModuleReferences(cleanedBuild: String): List<String> {
        val refs = linkedSetOf<String>()
        extractDependencyExpressions(cleanedBuild).forEach { expr ->
            val trimmed = expr.trim()
            if (trimmed.startsWith("project(")) {
                Regex("""["'](:[^"']+)["']""").find(trimmed)?.groupValues?.getOrNull(1)?.let {
                    refs.add(it)
                }
            }
        }
        return refs.toList()
    }

    internal fun extractDependencies(buildText: String, tomlText: String): List<String> {
        val cleanedBuild = stripComments(buildText)
        val (tomlLibsByAlias, bundlesMap) = buildTomlVersionCatalogMaps(tomlText)

        val extracted = linkedSetOf<String>()
        extractDependencyExpressions(cleanedBuild).forEach { expr ->
            var raw = expr.trim()
            if (raw.startsWith("project(") || raw.startsWith("fileTree(") || raw.startsWith("files(")) {
                return@forEach
            }
            if (raw.startsWith("platform(") && raw.endsWith(")")) {
                raw = raw.removePrefix("platform(").removeSuffix(")").trim()
            }
            if (raw.startsWith("libs.bundles.")) {
                val bundleKey = raw.removePrefix("libs.bundles.").trim().lowercase()
                bundlesMap[bundleKey]?.let { extracted.addAll(it) }
            } else if (raw.startsWith("libs.")) {
                val key = raw.removePrefix("libs.").trim().lowercase()
                tomlLibsByAlias[key]?.let { extracted.add(it) }
            } else {
                val unquoted = raw.trim('"', '\'')
                if (unquoted.isNotBlank() && unquoted.contains(":")) {
                    extracted.add(unquoted)
                }
            }
        }

        return extracted.toList()
    }

    private fun extractAnnotationProcessors(
        cleanedBuild: String,
        tomlText: String,
        appliedPlugins: List<String>
    ): List<String> {
        val (tomlLibsByAlias, bundlesMap) = buildTomlVersionCatalogMaps(tomlText)
        val found = linkedSetOf<String>()

        val procPlugins = setOf(
            "com.google.devtools.ksp",
            "kotlin-kapt",
            "org.jetbrains.kotlin.kapt",
            "com.google.dagger.hilt.android",
            "dagger.hilt.android.plugin"
        )
        appliedPlugins.filter { it in procPlugins }.forEach { pluginId ->
            found.add("plugin:$pluginId")
        }

        val headerRegex = Regex(
            """(?m)^\s*(ksp|kapt|annotationProcessor|kspDebug|kspRelease|kaptDebug|kaptRelease|debugAnnotationProcessor|releaseAnnotationProcessor)\b"""
        )
        headerRegex.findAll(cleanedBuild).forEach { match ->
            val config = match.groupValues[1]
            val expr = extractCallArgAfter(cleanedBuild, match.range.last + 1) ?: return@forEach
            val raw = expr.trim()
            if (raw.startsWith("libs.bundles.")) {
                val bundleKey = raw.removePrefix("libs.bundles.").trim().lowercase()
                bundlesMap[bundleKey]?.forEach { found.add("$config($it)") }
            } else if (raw.startsWith("libs.")) {
                val key = raw.removePrefix("libs.").trim().lowercase()
                tomlLibsByAlias[key]?.let { found.add("$config($it)") } ?: found.add("$config($raw)")
            } else {
                val unquoted = raw.trim('"', '\'')
                if (unquoted.isNotBlank()) {
                    found.add("$config($unquoted)")
                }
            }
        }
        return found.toList()
    }

    internal fun extractCustomGradleTasks(cleanedBuild: String): List<String> {
        val tasks = linkedSetOf<String>()
        Regex("""\btasks\.(?:register|create)(?:<[^>]+>)?\s*\(\s*["']([^"']+)["']""").findAll(cleanedBuild).forEach {
            tasks.add(it.groupValues[1])
        }
        Regex("""\bval\s+([A-Za-z_][A-Za-z0-9_]*)\s+by\s+tasks\.registering\b""").findAll(cleanedBuild).forEach {
            tasks.add(it.groupValues[1])
        }
        Regex("""(?m)^\s*task\s+([A-Za-z_][A-Za-z0-9_]*)(?:\s*\(|\s*\{|\s*<<|\s+type:)""").findAll(cleanedBuild).forEach {
            tasks.add(it.groupValues[1])
        }
        return tasks.toList()
    }

    internal fun extractTopLevelDependenciesBlocks(cleanedBuild: String): List<String> {
        val blocks = mutableListOf<String>()
        var i = 0
        var depth = 0
        val n = cleanedBuild.length
        while (i < n) {
            val c = cleanedBuild[i]
            if (c == '"' && i + 2 < n && cleanedBuild[i + 1] == '"' && cleanedBuild[i + 2] == '"') {
                i += 3
                while (i < n) {
                    if (cleanedBuild[i] == '"' && i + 2 < n && cleanedBuild[i + 1] == '"' && cleanedBuild[i + 2] == '"') {
                        i += 3
                        break
                    }
                    i++
                }
                continue
            }
            if (c == '"' || c == '\'') {
                val quote = c
                i++
                while (i < n) {
                    if (cleanedBuild[i] == '\\' && i + 1 < n) {
                        i += 2
                        continue
                    }
                    if (cleanedBuild[i] == quote) {
                        i++
                        break
                    }
                    i++
                }
                continue
            }
            if (depth == 0 && (c.isLetter() || c == '_')) {
                val start = i
                while (i < n && (cleanedBuild[i].isLetterOrDigit() || cleanedBuild[i] == '_')) i++
                val word = cleanedBuild.substring(start, i)
                var j = i
                while (j < n && cleanedBuild[j].isWhitespace()) j++
                if (j < n && cleanedBuild[j] == '{') {
                    val body = sliceBalancedBraces(cleanedBuild, j)
                    if (word == "dependencies" && body != null) {
                        blocks.add(body)
                        i = j + body.length + 2
                        continue
                    } else if (word == "buildscript" && body != null) {
                        // Never parse buildscript { dependencies { ... } } as app dependencies.
                        i = j + body.length + 2
                        continue
                    }
                }
                continue
            }
            when (c) {
                '{' -> depth++
                '}' -> if (depth > 0) depth--
            }
            i++
        }
        return blocks
    }

    private fun extractDependencyExpressions(cleanedBuild: String): List<String> {
        val out = mutableListOf<String>()
        val headerRegex = Regex(
            """(?m)^\s*(?:implementation|api|compileOnly|runtimeOnly|debugImplementation|releaseImplementation|debugApi|releaseApi|debugCompileOnly|releaseCompileOnly|debugRuntimeOnly|releaseRuntimeOnly)\b"""
        )
        extractTopLevelDependenciesBlocks(cleanedBuild).forEach { blockBody ->
            headerRegex.findAll(blockBody).forEach { match ->
                extractCallArgAfter(blockBody, match.range.last + 1)?.let { out.add(it) }
            }
        }
        return out
    }

    private fun extractCallArgAfter(cleanedBuild: String, startIndex: Int): String? {
        var i = startIndex
        while (i < cleanedBuild.length && cleanedBuild[i].isWhitespace() && cleanedBuild[i] != '\n') {
            i++
        }
        if (i >= cleanedBuild.length) return null
        return when (cleanedBuild[i]) {
            '(' -> {
                val endIdx = findMatchingCloseParen(cleanedBuild, i) ?: return null
                cleanedBuild.substring(i + 1, endIdx)
            }
            '"', '\'' -> {
                val quote = cleanedBuild[i]
                val start = i + 1
                val end = cleanedBuild.indexOf(quote, start)
                if (end > start) cleanedBuild.substring(start, end) else null
            }
            else -> null
        }
    }

    private fun extractTomlPluginsMap(tomlText: String): Map<String, Pair<String, String?>> {
        val hasSectionHeaders = Regex("""(?m)^\s*\[(versions|libraries|bundles|plugins)\]\s*$""").containsMatchIn(tomlText)
        val versionsSource = if (hasSectionHeaders) extractTomlSection(tomlText, "versions") else tomlText
        val pluginsSource = if (hasSectionHeaders) extractTomlSection(tomlText, "plugins") else tomlText

        val versionsMap = mutableMapOf<String, String>()
        Regex("""(?m)^([A-Za-z0-9_-]+)\s*=\s*["']([^"']+)["']""").findAll(versionsSource).forEach {
            versionsMap[it.groupValues[1]] = it.groupValues[2]
        }
        val map = mutableMapOf<String, Pair<String, String?>>()
        Regex("""(?m)^([A-Za-z0-9_-]+)\s*=\s*\{([^}]*)\}""").findAll(pluginsSource).forEach { m ->
            val alias = m.groupValues[1].replace('-', '.').replace('_', '.').lowercase()
            val body = m.groupValues[2]
            val id = Regex("""\bid\s*=\s*["']([^"']+)["']""").find(body)?.groupValues?.getOrNull(1)
                ?: return@forEach
            val ref = Regex("""\bversion\.ref\s*=\s*["']([^"']+)["']""").find(body)?.groupValues?.getOrNull(1)
            val direct = Regex("""\bversion\s*=\s*["']([^"']+)["']""").find(body)?.groupValues?.getOrNull(1)
            val resolvedVer = direct ?: ref?.let { versionsMap[it] }
            map[alias] = id to resolvedVer
        }
        return map
    }

    private fun extractPlugins(appBuildText: String, tomlText: String): List<String> {
        val cleaned = stripComments(appBuildText)
        val tomlPlugins = extractTomlPluginsMap(tomlText)

        val idRegex = Regex("""id\s*\(\s*["']([^"']+)["']\s*\)""")
        val groovyIdRegex = Regex("""id\s+["']([^"']+)["']""")
        val applyPluginRegex = Regex("""apply\s*(?:\(\s*plugin\s*=\s*|\s+plugin\s*:\s*)["']([^"']+)["']""")
        val aliasRegex = Regex("""alias\s*\(\s*libs\.plugins\.([A-Za-z0-9_.]+)\s*\)""")

        val fromIds = idRegex.findAll(cleaned).map { it.groupValues[1] }
        val fromGroovyIds = groovyIdRegex.findAll(cleaned).map { it.groupValues[1] }
        val fromApply = applyPluginRegex.findAll(cleaned).map { it.groupValues[1] }
        val fromAliases = aliasRegex.findAll(cleaned).mapNotNull { m ->
            val key = m.groupValues[1].lowercase()
            tomlPlugins[key]?.first
        }

        return (fromIds + fromGroovyIds + fromApply + fromAliases).distinct().toList()
    }

    private fun extractPluginVersions(
        rootBuildText: String,
        appBuildText: String,
        tomlText: String
    ): Map<String, String> {
        val result = linkedMapOf<String, String>()
        val combined = stripComments(rootBuildText + "\n" + appBuildText)
        val appliedSet = extractPlugins(appBuildText, tomlText).toSet()
        val tomlPlugins = extractTomlPluginsMap(tomlText)

        appliedSet.forEach { id ->
            tomlPlugins.values.firstOrNull { it.first == id }?.second?.let { ver ->
                result[id] = ver
            }
        }

        Regex("""id\s*\(\s*["']([^"']+)["']\s*\)\s*(?:\.\s*version|version)\s*\(?\s*["']([^"']+)["']\s*\)?""")
            .findAll(combined).forEach {
                if (it.groupValues[1] in appliedSet || appliedSet.isEmpty()) {
                    result[it.groupValues[1]] = it.groupValues[2]
                }
            }
        Regex("""id\s+["']([^"']+)["']\s+version\s+["']([^"']+)["']""")
            .findAll(combined).forEach {
                if (it.groupValues[1] in appliedSet || appliedSet.isEmpty()) {
                    result[it.groupValues[1]] = it.groupValues[2]
                }
            }
        return result
    }

    private fun extractNamedBlockKeys(buildText: String, blockName: String): List<String> {
        val slice = extractBraceBlock(buildText, blockName) ?: return emptyList()
        val ignored = setOf("getByName", "create", "named", "maybeCreate", "matching", "all")
        return Regex("""(?:create|named|getByName|maybeCreate)\s*\(\s*["']([^"']+)["']\s*\)|(?m)^\s*([A-Za-z0-9_-]+)\s*\{""")
            .findAll(slice)
            .mapNotNull { m ->
                val name = m.groupValues[1].ifBlank { m.groupValues[2] }
                name.takeIf { it.isNotBlank() && it !in ignored }
            }
            .distinct()
            .toList()
    }

    private data class ManifestSummary(
        val packageName: String?,
        val permissions: List<String>,
        val minSdk: Int? = null,
        val targetSdk: Int? = null
    )

    private fun parseManifest(xmlContent: String): ManifestSummary {
        var packageName: String? = null
        var minSdk: Int? = null
        var targetSdk: Int? = null
        val permissions = mutableListOf<String>()
        val androidNs = "http://schemas.android.com/apk/res/android"
        try {
            val parser = Xml.newPullParser()
            parser.setInput(StringReader(xmlContent))
            var eventType = parser.eventType
            while (eventType != XmlPullParser.END_DOCUMENT) {
                if (eventType == XmlPullParser.START_TAG) {
                    when (parser.name) {
                        "manifest" -> {
                            packageName = parser.getAttributeValue(null, "package")
                        }
                        "uses-sdk" -> {
                            val rawMin = parser.getAttributeValue(androidNs, "minSdkVersion")
                                ?: parser.getAttributeValue(null, "android:minSdkVersion")
                            val rawTarget = parser.getAttributeValue(androidNs, "targetSdkVersion")
                                ?: parser.getAttributeValue(null, "android:targetSdkVersion")
                            minSdk = rawMin?.toIntOrNull() ?: minSdk
                            targetSdk = rawTarget?.toIntOrNull() ?: targetSdk
                        }
                        "uses-permission" -> {
                            val name = parser.getAttributeValue(androidNs, "name")
                                ?: parser.getAttributeValue(null, "android:name")
                            if (!name.isNullOrBlank()) {
                                permissions.add(name.substringAfterLast('.'))
                            }
                        }
                    }
                }
                eventType = parser.next()
            }
        } catch (_: Exception) {
            // Best-effort manifest inspection; non-fatal if malformed
        }
        return ManifestSummary(
            packageName = packageName,
            permissions = permissions.distinct(),
            minSdk = minSdk,
            targetSdk = targetSdk
        )
    }
}
