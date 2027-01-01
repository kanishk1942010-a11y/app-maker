package com.example.model

enum class BuildStage(val order: Int, val label: String) {
    ZIP_VALIDATION(1, "ZIP validation"),
    EXTRACTION(2, "Extraction"),
    PROJECT_ANALYSIS(3, "Project analysis"),
    TOOLCHAIN_PREPARATION(4, "Toolchain preparation"),
    DEPENDENCY_RESOLUTION(5, "Dependency resolution"),
    RESOURCE_COMPILATION(6, "Resource compilation"),
    KOTLIN_JAVA_COMPILATION(7, "Kotlin/Java compilation"),
    DEX_GENERATION(8, "DEX generation"),
    APK_PACKAGING(9, "APK packaging"),
    APK_SIGNING(10, "APK signing"),
    SIGNATURE_VERIFICATION(11, "Signature verification")
}

enum class StageStatus {
    PENDING,
    ACTIVE,
    DONE,
    SKIPPED,
    BLOCKED,
    FAILED
}

enum class BuildMode(val label: String, val badge: String, val description: String) {
    LOCAL_NATIVE_BUILD(
        "LOCAL NATIVE BUILD",
        "LOCAL",
        "Compiles directly on-device with bundled Kotlin/ECJ/D8/AAPT2."
    ),
    CLOUD_GRADLE_BUILD(
        "CLOUD GRADLE BUILD",
        "CLOUD CI",
        "Executes the real Gradle build and custom tasks via GitHub Actions."
    ),
    SOURCE_EXPORT_ONLY(
        "SOURCE EXPORT ONLY",
        "EXPORT",
        "Exports the complete original source ZIP preserving all Gradle configs and tasks."
    ),
    DIAGNOSTIC_RECOVERY_APK(
        "DIAGNOSTIC RECOVERY APK",
        "RECOVERY",
        "Offline diagnostic & source recovery APK (NOT the actual application APK)."
    )
}

enum class BuildCapabilityTier {
    LOCAL_COMPATIBLE,
    CLOUD_REQUIRED,
    SOURCE_EXPORT_ONLY
}

data class BuildRequirementsAssessment(
    val capabilityTier: BuildCapabilityTier,
    val recommendedMode: BuildMode,
    val hasRootGradleConfig: Boolean,
    val hasGradleWrapper: Boolean,
    val hasGradleWrapperJar: Boolean,
    val gradleVersion: String?,
    val requiredJdkVersion: String?,
    val agpVersion: String?,
    val kotlinVersion: String?,
    val customGradleTasks: List<String>,
    val artPatchTasks: List<String>,
    val requiredDependencies: List<String>,
    val compileSdkRequired: Int?,
    val hasNativeLibraries: Boolean,
    val nativeAbisFound: List<String>,
    val usesCmakeOrNdk: Boolean,
    val desktopOnlyReasons: List<String>,
    val isBuilderOwnSource: Boolean,
    val ownSourceMarkers: List<String>,
    val summary: String
)

data class BuildSessionContext(
    val sessionId: String,
    val parentSessionId: String? = null,
    val depth: Int = 0,
    val maxDepth: Int = 3,
    val projectFingerprint: String = "",
    val outputIsolationDir: String = "",
    val isSelfSourceBuild: Boolean = false
)

data class CloudBuildConfig(
    val owner: String = "",
    val repo: String = "",
    val branch: String = "main",
    val workflowFile: String = "android-build.yml",
    val artifactName: String = "",
    val buildVariant: String = "debug"
)

data class CloudBuildSnapshot(
    val runId: Long? = null,
    val runNumber: Int? = null,
    val htmlUrl: String? = null,
    val status: String = "",
    val conclusion: String? = null,
    val workflowFile: String = "",
    val branch: String = "",
    val owner: String = "",
    val repo: String = "",
    val artifactId: Long? = null,
    val artifactName: String? = null,
    val apkPackageName: String? = null,
    val apkVersionName: String? = null,
    val apkVersionCode: Long? = null,
    val logsExcerpt: List<String> = emptyList()
)

data class StageProgress(
    val stage: BuildStage,
    val status: StageStatus = StageStatus.PENDING,
    val detail: String = "",
    val processedCount: Long = 0L,
    val totalCount: Long? = null,
    val progressFraction: Float? = null
)

data class SelectedZipInfo(
    val uriString: String,
    val displayName: String,
    val sizeBytes: Long
)

data class BuildOptions(
    val buildDebugApk: Boolean = true,
    val buildReleaseApk: Boolean = true,
    val buildReleaseAab: Boolean = true,
    val reuseSavedSigningKey: Boolean = true,
    val enableR8Shrink: Boolean = true,
    /** Item #10: tree-shake unused library code in the debug APK too (R8 -dontobfuscate -dontoptimize). */
    val shrinkDebugApk: Boolean = true,
    val allowDebugDexFallbackForRelease: Boolean = false,
    /** Empty set = universal APK/AAB containing all ABIs; non-empty keeps only matching native ABI libs. */
    val abiFilters: Set<String> = emptySet(),
    /** Enables full universal conversion for web/HTML, single .kt/.java, source-only ZIP, PDF/docs/media, APK/AAB/split bundles, and any file. */
    val universalAppConfig: UniversalAppConfig = UniversalAppConfig(),
    /** When true, if native compile still fails after safe auto-repair, emit an honest signed Diagnostic & Source Recovery APK. */
    val autoFallbackApkOnError: Boolean = false
)

enum class ScreenOrientationOption(val label: String, val manifestValue: String) {
    AUTO("Auto", "unspecified"),
    PORTRAIT("Portrait", "portrait"),
    LANDSCAPE("Landscape", "landscape")
}

enum class UniversalInputKind(
    val displayTitle: String,
    val badgeLabel: String,
    val isResignPipeline: Boolean = false,
    val usesWebViewTemplate: Boolean = false
) {
    ANDROID_GRADLE_ZIP("Android Gradle Project", "GRADLE"),
    ANDROID_ECLIPSE_ZIP("Legacy Android / Manifest ZIP", "ANDROID"),
    SOURCE_ONLY_ZIP("Kotlin / Java Source ZIP", "SOURCE"),
    WEB_ARCHIVE_ZIP("Web / HTML5 / PWA / Dist ZIP", "WEB APP", usesWebViewTemplate = true),
    SINGLE_HTML("HTML Web Page", "HTML APP", usesWebViewTemplate = true),
    SINGLE_KOTLIN_OR_JAVA("Single Kotlin / Java File", "CODE APP"),
    PYTHON_APP("Python Script / Project (In-APK Engine)", "PYTHON"),
    JS_TS_APP("JavaScript / TypeScript / JSX App", "JS / TS", usesWebViewTemplate = true),
    CSS_PREVIEW_APP("CSS / SCSS Stylesheet Preview App", "CSS APP", usesWebViewTemplate = true),
    C_CPP_APP("C / C++ Program (In-APK Engine)", "C / C++"),
    GO_APP("Go Program (In-APK Engine)", "GO"),
    RUST_APP("Rust Program (In-APK Engine)", "RUST"),
    CSHARP_APP("C# Program (In-APK Engine)", "C#"),
    PHP_APP("PHP Script / Web Template (In-APK Engine)", "PHP", usesWebViewTemplate = true),
    RUBY_APP("Ruby Script (In-APK Engine)", "RUBY"),
    DART_APP("Dart / Flutter Logic (In-APK Engine)", "DART"),
    SWIFT_APP("Swift Script (In-APK Engine)", "SWIFT"),
    LUA_APP("Lua Script (In-APK Engine)", "LUA"),
    SHELL_APP("Shell / Bash Script (In-APK Sandbox)", "SHELL"),
    R_APP("R Statistical Script (In-APK Engine)", "R LANG"),
    PERL_APP("Perl Script (In-APK Engine)", "PERL"),
    SQL_DATABASE_APP("SQL Database App (Native SQLite)", "SQL DB"),
    MARKDOWN_APP("Markdown Rich Document App", "MARKDOWN", usesWebViewTemplate = true),
    DATA_EXPLORER_APP("JSON / CSV Data Explorer App", "DATA APP"),
    EXISTING_APK("Existing APK (Re-Sign & Align)", "APK SIGN", isResignPipeline = true),
    EXISTING_AAB("Existing AAB (Re-Sign & Verify)", "AAB SIGN", isResignPipeline = true),
    SPLIT_APK_BUNDLE("Split APK Bundle (.apks/.xapk/.apkm)", "BUNDLE", isResignPipeline = true),
    PDF_DOCUMENT("PDF Document (Native Reader)", "PDF APP"),
    TEXT_DOCUMENT("Text / Code / Config Reader", "READER"),
    IMAGE_MEDIA("Image File (Native Viewer)", "IMAGE"),
    AUDIO_MEDIA("Audio File (Native Player)", "AUDIO"),
    VIDEO_MEDIA("Video File (Native Player)", "VIDEO"),
    ARCHIVE_GENERIC_ZIP("Generic ZIP (Embedded Browser)", "ARCHIVE"),
    GENERIC_ANY_FILE("Generic File (Native Vault)", "FILE APP")
}

data class UniversalAppConfig(
    val appName: String = "",
    val packageName: String = "",
    val versionName: String = "1.0.0",
    val versionCode: Int = 1,
    val minSdk: Int = 24,
    val targetSdk: Int = 36,
    val orientation: ScreenOrientationOption = ScreenOrientationOption.AUTO,
    val enableJavaScript: Boolean = true,
    val enableZoom: Boolean = true,
    val enableFullscreen: Boolean = false,
    val allowExternalLinks: Boolean = true,
    val darkTheme: Boolean = false,
    val requestInternet: Boolean = true,
    val requestCamera: Boolean = false,
    val requestMicrophone: Boolean = false,
    val requestLocation: Boolean = false,
    val requestVibrate: Boolean = false,
    val requestWakeLock: Boolean = false,
    val customIconUriString: String? = null,
    val customIconDisplayName: String? = null
)

data class UniversalDetectedSummary(
    val kind: UniversalInputKind,
    val suggestedAppName: String,
    val suggestedPackageName: String,
    val suggestedVersionName: String = "1.0.0",
    val suggestedVersionCode: Int = 1,
    val entryDetail: String = "",
    val detectedMimeType: String = "application/octet-stream",
    val hasDetectedIcon: Boolean = false,
    val supportsCustomization: Boolean = true,
    val notes: List<String> = emptyList()
)

data class BuildHistoryEntry(
    val jobId: String,
    val appName: String,
    val packageId: String,
    val inputKindLabel: String,
    val sourceFileName: String,
    val primaryArtifactPath: String,
    val primaryArtifactName: String,
    val variantLabel: String,
    val sizeBytes: Long,
    val sha256: String,
    val timestampMs: Long,
    val outputFolderPath: String
)

enum class ProjectType(val title: String, val isSupportedNativeAndroid: Boolean) {
    KOTLIN_ANDROID_GRADLE("Kotlin Android Gradle Project", true),
    JAVA_ANDROID_GRADLE("Java Android Gradle Project", true),
    ANDROID_STUDIO_MULTI_MODULE("Android Studio Multi-Module Project", true),
    WEB_NATIVE_WRAPPER("Native WebView Android App", true),
    SOURCE_SYNTHESIZED_ANDROID("Synthesized Native Android App", true),
    NATIVE_VIEWER_APP("Native Document / Media / File App", true),
    RESIGNED_APK_PACKAGE("Re-Signed Android APK Package", true),
    RESIGNED_AAB_BUNDLE("Re-Signed Android App Bundle", true),
    RESIGNED_SPLIT_BUNDLE("Re-Signed Split APK Bundle", true),
    UNSUPPORTED_WEB_ARCHIVE("Web / HTML Archive (Unsupported)", false),
    UNSUPPORTED_UNKNOWN("Unsupported Archive Structure", false)
}

data class BuildConfigFieldSpec(
    val type: String,
    val name: String,
    val value: String
)

data class DetectedProjectInfo(
    val projectType: ProjectType,
    val projectRootPath: String,
    val appModuleName: String?,
    val applicationId: String?,
    val namespace: String?,
    val minSdk: Int?,
    val targetSdk: Int?,
    val compileSdk: Int?,
    val versionName: String?,
    val versionCode: Int?,
    val kotlinFileCount: Int,
    val javaFileCount: Int,
    val xmlResourceCount: Int,
    val assetFileCount: Int = 0,
    val localLibCount: Int,
    val gradleWrapperVersion: String?,
    val agpVersion: String?,
    val kotlinPluginVersion: String?,
    val jvmTarget: String? = null,
    val usesCompose: Boolean,
    val modules: List<String>,
    val declaredDependencies: List<String>,
    val appliedPlugins: List<String> = emptyList(),
    val pluginVersions: Map<String, String> = emptyMap(),
    val buildTypes: List<String> = emptyList(),
    val productFlavors: List<String> = emptyList(),
    val manifestPermissions: List<String>,
    val warnings: List<String>,
    val buildConfigFields: List<BuildConfigFieldSpec> = emptyList(),
    val debugBuildConfigFields: List<BuildConfigFieldSpec> = emptyList(),
    val releaseBuildConfigFields: List<BuildConfigFieldSpec> = emptyList(),
    val debugApplicationIdSuffix: String? = null,
    val releaseApplicationIdSuffix: String? = null,
    val debugVersionNameSuffix: String? = null,
    val releaseVersionNameSuffix: String? = null,
    val annotationProcessors: List<String> = emptyList(),
    val customGradleTasks: List<String> = emptyList(),
    val unsupportedLibraries: List<String> = emptyList(),
    val usesViewBinding: Boolean = false,
    val usesDataBinding: Boolean = false,
    val usesParcelize: Boolean = false,
    val usesKotlinSerialization: Boolean = false,
    val usesSafeArgs: Boolean = false,
    val usesCoreLibraryDesugaring: Boolean = false,
    val usesMultidex: Boolean = false,
    val isBuilderOwnSource: Boolean = false,
    val unbundledLibraryStatuses: Map<String, String> = emptyMap(),
    val hasRootGradleConfig: Boolean = false,
    val hasGradleWrapper: Boolean = false,
    val hasGradleWrapperJar: Boolean = false,
    val hasNativeLibraries: Boolean = false,
    val nativeAbisFound: List<String> = emptyList(),
    val usesCmakeOrNdk: Boolean = false,
    val artPatchTasks: List<String> = emptyList(),
    val ownSourceMarkers: List<String> = emptyList(),
    val buildRequirements: BuildRequirementsAssessment? = null
)

enum class ComponentStatus {
    READY,
    MISSING,
    BLOCKED_BY_SANDBOX,
    INCOMPATIBLE_ABI,
    CORRUPTED_OR_INVALID
}

enum class ToolchainComponentKind {
    ELF_BINARY,
    JAR_TOOL,
    ANDROID_PLATFORM,
    DIRECTORY_TREE,
    KEYSTORE,
    IN_PROCESS_LIBRARY
}

data class ManifestComponentSpec(
    val id: String,
    val name: String,
    val version: String,
    val relativePath: String,
    val expectedSha256: String?,
    val kind: ToolchainComponentKind,
    val requiredEntryName: String? = null
)

data class ToolchainPackManifest(
    val schemaVersion: Int,
    val packVersion: String,
    val supportedAbis: List<String>,
    val minAndroidApi: Int,
    val components: List<ManifestComponentSpec>
)

data class ToolchainComponent(
    val id: String,
    val name: String,
    val category: String,
    val requiredFor: String,
    val status: ComponentStatus,
    val resolvedPath: String?,
    val version: String? = null,
    val abi: String? = null,
    val sha256Verified: Boolean = false,
    val executionTested: Boolean = false,
    val detail: String
)

data class DeviceCapabilities(
    val supportedAbis: List<String>,
    val androidApiLevel: Int,
    val availableRamMb: Long,
    val totalRamMb: Long,
    val freeStorageMb: Long,
    val nativeLibDir: String,
    val toolchainDir: String,
    val enforcesNoExecInAppData: Boolean
)

data class ToolchainAssessment(
    val device: DeviceCapabilities,
    val packManifest: ToolchainPackManifest?,
    val manifestValidationError: String?,
    val components: List<ToolchainComponent>,
    val isReadyForNativeCompilation: Boolean,
    val blockerTitle: String?,
    val blockerReason: String?,
    val architecturalNotes: List<String>
)

enum class ArtifactVariant(val label: String) {
    DEBUG_APK("Debug APK"),
    RELEASE_APK("Release APK"),
    RELEASE_AAB("Release AAB")
}

data class BuildArtifact(
    val fileName: String,
    val filePath: String,
    val sizeBytes: Long,
    val sha256: String,
    val variant: ArtifactVariant,
    val isSigned: Boolean,
    val signatureVerified: Boolean = false,
    val signatureScheme: String?,
    val signerSha256: String? = null
)

data class BuildResult(
    val jobId: String,
    val sourceZipName: String,
    val projectInfo: DetectedProjectInfo,
    val debugApk: BuildArtifact?,
    val releaseApk: BuildArtifact?,
    val releaseAab: BuildArtifact? = null,
    val buildDurationMs: Long,
    val logLines: List<String>,
    val outputFolderPath: String? = null,
    val logFilePath: String? = null,
    val releaseDexFallbackWarning: String? = null,
    val aabWarning: String? = null,
    val versionSubstitutions: List<String> = emptyList(),
    val dependencyWarnings: List<String> = emptyList(),
    val autoFixNotes: List<String> = emptyList(),
    val isRecoveryFallbackApk: Boolean = false,
    val recoveryErrorSummary: String? = null,
    val playConsoleNotes: List<String> = emptyList(),
    val buildMode: BuildMode = if (isRecoveryFallbackApk) BuildMode.DIAGNOSTIC_RECOVERY_APK else BuildMode.LOCAL_NATIVE_BUILD,
    val sessionId: String? = null,
    val parentSessionId: String? = null,
    val buildDepth: Int = 0,
    val cloudRunId: Long? = null,
    val cloudRunUrl: String? = null,
    val cloudArtifactName: String? = null,
    val verifiedPackageName: String? = null,
    val verifiedVersionName: String? = null,
    val verifiedVersionCode: Long? = null,
    val exportedSourceZipPath: String? = null
) {
    val primaryApk: BuildArtifact?
        get() = releaseApk ?: debugApk

    val primaryArtifact: BuildArtifact?
        get() = releaseApk ?: debugApk ?: releaseAab

    val hasAnyOutput: Boolean
        get() = debugApk != null || releaseApk != null || releaseAab != null
}

sealed interface InstallStatus {
    data object Idle : InstallStatus
    data class PermissionRequired(val message: String) : InstallStatus
    data class Preparing(val fileName: String) : InstallStatus
    data class PendingUserConfirmation(val fileName: String) : InstallStatus
    data class Succeeded(val fileName: String) : InstallStatus
    data class Cancelled(val fileName: String) : InstallStatus
    data class Failed(val fileName: String, val reason: String) : InstallStatus
}

sealed interface BuildStatusState {
    data object Idle : BuildStatusState

    data class Running(
        val currentStage: BuildStage,
        val statusHeadline: String
    ) : BuildStatusState

    data class Blocked(
        val stage: BuildStage,
        val headline: String,
        val explanation: String,
        val detectedProject: DetectedProjectInfo?,
        val toolchainAssessment: ToolchainAssessment
    ) : BuildStatusState

    data class NeedsInternet(
        val stage: BuildStage,
        val headline: String,
        val message: String,
        val missingCoordinates: List<String>,
        val unbundledHints: List<String>,
        val isInternetCurrentlyOn: Boolean,
        val detectedProject: DetectedProjectInfo? = null,
        val failedDetails: Map<String, String> = emptyMap()
    ) : BuildStatusState

    data class Failed(
        val stage: BuildStage,
        val headline: String,
        val errorMessage: String,
        val logFilePath: String? = null,
        val reasonHindi: String = "",
        val nextStepHindi: String = "",
        val fullLogText: String = "",
        val canAutoRepair: Boolean = false
    ) : BuildStatusState

    data class CloudBuildPrepared(
        val stage: BuildStage,
        val headline: String,
        val explanation: String,
        val detectedProject: DetectedProjectInfo,
        val requirements: BuildRequirementsAssessment,
        val exportedSourceZipPath: String?,
        val exportedSourceZipSize: Long = 0L,
        val exportedSourceSha256: String? = null,
        val workflowFilePath: String,
        val sessionContext: BuildSessionContext,
        val hasGitHubToken: Boolean = false,
        val cloudConfig: CloudBuildConfig = CloudBuildConfig(),
        val cloudSnapshot: CloudBuildSnapshot? = null,
        val isCloudRunning: Boolean = false,
        val cloudError: String? = null
    ) : BuildStatusState

    data class Succeeded(
        val result: BuildResult
    ) : BuildStatusState
}

fun defaultStageList(): List<StageProgress> =
    BuildStage.entries.map { StageProgress(stage = it, status = StageStatus.PENDING) }
