<div align="center">
<img width="1200" height="475" alt="GHBanner" src="https://ai.google.dev/static/site-assets/images/share-ais-513315318.png" />
</div>

# Run and deploy your AI Studio app

This contains everything you need to run your app locally.

View your app in AI Studio: https://ai.studio/apps/3df1ea60-dbda-44f8-ab97-078da0f46173

## Run Locally

**Prerequisites:**  [Android Studio](https://developer.android.com/studio)


1. Open Android Studio
2. Select **Open** and choose the directory containing this project
3. Allow Android Studio to fix any incompatibilities as it imports the project.
4. Create a file named `.env` in the project directory and set `GEMINI_API_KEY` in that file to your Gemini API key (see `.env.example` for an example)
5. Remove this line from the app's `build.gradle.kts` file: `signingConfig = signingConfigs.getByName("debugConfig")`
6. Run the app on an emulator or physical device
7. If you have already published your app in AI Studio, please [request upload key reset](https://support.google.com/googleplay/android-developer/answer/9842756#zippy=%2Crequest-an-upload-key-reset) in Google Play Console.

## Changelog (fixes)
- Manifest placeholders `${applicationId}` / `${packageName}` are now resolved before AAPT2 link (FileProvider authorities were left unresolved).
- R.java is generated in the source namespace (`--custom-package`) when applicationId differs from namespace.
- Compose projects now use the Compose compiler plugin from the offline m2repository; if it is missing the build fails with a clear message instead of producing an APK that crashes at runtime.

## Note
`app/src/main/assets/toolchain_pack.zip` (android.jar + m2repository) is not part of this source archive; add it before building the builder app, or import a pack from Engine Diagnostics.

## Merge changelog (old zip -> this archive)
- Added `toolchain_pack_16_extra_libs.zip` (m2 layout + generated POMs): dagger 2.57.2, javax.inject 1, okhttp logging-interceptor 4.10.0. These were in the old zip and missing here. Retrofit/OkHttp/Moshi/Room/SQLite/core-ktx from the old packs 07/08 were already present here, so they were not duplicated.
- Bumped `BUNDLED_PACK_VERSION` to `2026.12.6-embedded` so existing installs re-extract the toolchain and pick up pack 16.
- Added old drawables `ic_zip2apk_fg_1797598729194.jpg`, `img_forge_hero_1797598731493.jpg`.
- Added old-only sources under `app/src/legacy_v1/` (not compiled; see README_LEGACY.md).
- Old zip's SDK parts 1-4, packs 02-05 and icon parts 1-2 were 0-byte placeholders, so there was nothing to import from them.

## Phase 2.1 & 2.2 Upgrades (current archive)
- **Self-source building & recursion safety:** Removed unconditional `BUILDER_SELF_SOURCE` blocking; desktop-only Gradle patch tasks (`ArtPatchTask`, `PatchKotlinCompilerTask`) route cleanly to an optional **GitHub Actions Cloud Gradle Build** (`CloudProjectExporter`, `GitHubActionsCloudBuilder`, `.github/workflows/android-build.yml`) with `BuildRecursionGuard` (unique session IDs, parent tracking, depth limit, duplicate prevention, isolated outputs).
- **Strict BuildMode separation:** `LOCAL_NATIVE_BUILD`, `CLOUD_GRADLE_BUILD`, `SOURCE_EXPORT_ONLY`, and `DIAGNOSTIC_RECOVERY_APK`. `autoFallbackApkOnError` defaults to `false` so Recovery APKs are never silently substituted for real builds.
- **Resumable & verified downloads:** `OnlineMavenFetcher` supports HTTP `Range` (`206 Partial Content` / `416`) resumption via `.part` files, sidecar `.sha256`/`.sha1` verification before atomic commit, and free-storage checks.
- **ZIP security & crash recovery:** `SecureZipProcessor` adds free-storage pre-checks, thread-interruption cancellation inside extraction loops, and `cleanupStaleWorkspaces(...)` invoked at build start.
- **Deep APK & ELF64 verification:** `ArtifactVerifier.verifyApk` verifies Zip Slip entry hygiene, `dex\n` magic headers, stream decompression of `AndroidManifest.xml`/`resources.arsc`, 64-bit ABI pairing warnings, 16 KB ELF64 `PT_LOAD` alignment (`ElfAlignmentChecker.scanApk`), and SHA-256.
- **Structured error classification:** `BuildErrorClassifier` extracts `failedTask`, `filePath`, `lineNumber`, and `reason` from Gradle/Kotlin/Java/AAPT2 errors, surfaced directly in `InspectorScreen`.
- **Backup security rules:** `data_extraction_rules.xml` and `backup_rules.xml` explicitly exclude `security/`, `keystore/`, `online_m2_cache/`, `builds/`, and `repair/`.
- **See `KNOWN_ISSUES.md`** for exact verified JVM/ART-sim test counts and honest permanent/untested limits (physical Android device launch, live GitHub Actions dispatch, Play Console validation).

