# Patch Notes — ZIP2APK Builder

## Launch-crash FIX (Android 15 ART `PatternSyntaxException` in `OnlineMavenFetcher`)
Root cause (from real Android 15 crash log via `ZIP2APK Log`):
- `OnlineMavenFetcher.kt:53` had `private val VERSION_EXPR_REGEX = Regex("""\$\{([^}]+)}""")` with an unescaped trailing `}`.
- Host JVM/Robolectric tests use `java.util.regex` (which tolerates the unescaped `}`), whereas Android ART uses **ICU regex** (which throws `PatternSyntaxException: Syntax error in regexp pattern near index 12`).
- Because `LocalBuildEngine` defaults `onlineMavenFetcher: OnlineMavenFetcher = OnlineMavenFetcher()`, constructing `Zip2ApkViewModel` triggered `OnlineMavenFetcher` companion init and crashed immediately on launch.

Fixes applied:
- Escaped closing brace in `OnlineMavenFetcher.kt:53`: `Regex("""\$\{([^}]+)\}""")`.
- Converted companion/startup regex properties to `by lazy` in `OnlineMavenFetcher.kt` (`SAFE_SEGMENT_REGEX`, `PRE_RELEASE_REGEX`, `VERSION_EXPR_REGEX`) and `InProcessAndroidCompiler.kt` (`java9PlusSyntaxRules`, `java9PlusApiRules`).
- Left `OfflineDependencyResolver.kt:453` and `OnlineMavenFetcher.kt:302` untouched (already `\$\{([^}]+)\}`).
- Full `app/src/main/java` regex audit: **58 source files, 111 regex sites scanned** — **103 static literals** (0 remaining ICU issues after fixing `OnlineMavenFetcher.kt:53`) and **8 runtime template patterns** in `AndroidProjectAnalyzer.kt` (lines 424, 429, 450, 453, 562, 572, 573, 805; lines 562/572/573/805 already use `Regex.escape(...)`).
- Added unit tests:
  - `OnlineMavenFetcherVersionExprUnitTest` (verifies companion init, `parseVersionCatalogVersions(null)`, and `resolveVersionExpressions`).
  - `AndroidRegexCompatUnitTest` (scans all `.kt`/`.java` static regex literals in `app/src/main/java` against Android/ICU rules; self-tests that `\$\{([^}]+)}` fails and `\$\{([^}]+)\}` passes).
  - `Zip2ApkViewModelStartupTest` (Robolectric startup test; documents JVM `java.util.regex` vs Android ICU limitation).
- Note: **JVM tests `java.util.regex` use karte hain, Android ICU alag hai. Isliye regex syntax ka guard test (`AndroidRegexCompatUnitTest`) rakha gaya hai. Ye real-device verification ka replacement NAHI hai.**

## Launch-crash safety net (reported: app closes right after opening)
Root cause NOT identified: no logcat was available, and a static audit of everything that runs at launch
(MainActivity, Zip2ApkViewModel init, HomeScreen first composition, LocalBuildEngine/LocalToolchainManager start-up,
new BuildLogDeduper / ToolchainSmokeTestRunner / FilesCompat / SourceVersion, manifest, build types, ProGuard) found no
definite launch-time defect. What was added so the real error becomes visible and cannot kill start-up:
- `Zip2ApkApplication` (Java) installs `CrashReporter` in `attachBaseContext` (before content providers/activities).
- `CrashReporter` saves the stack trace to `files/last_crash.txt` and opens `CrashReportActivity`
  (separate `:crash` process, plain Views, no app classes) with Copy / Share / Open app / Clear buttons.
  It also lists `ApplicationExitInfo` history (Android 11+), which covers native crashes, ANRs and low-memory kills.
  A second launcher icon "ZIP2APK Log" opens the same viewer at any time.
- `Zip2ApkViewModel`: the three start-up calls that ran without protection
  (`getCustomKeystoreSummary`, `getOnlineCacheStats`, `refreshDiagnostics`) now catch Throwable and show a snackbar.
- Tests: `CrashFormatterUnitTest`. The Java sources were compiled here against android-36 `android.jar` and
  `CrashFormatter` was exercised on a plain JVM (10 checks). Gradle build/tests were NOT run for this change.
- Limits: a hard native crash (SIGSEGV) cannot be caught by a Java handler; it shows up only in the exit history.

## Repo cleanup (packaging only, no source code changed)
- Removed 9 stale duplicate archives from the project root (about 80 MB): `checkpoint_step1.zip` ... `checkpoint_step8.zip` and the incomplete `ZIP2APK-Builder-updated.zip` (it lacked the 16 toolchain packs, sample zip and test resources).
- No duplicate folders were found (no `X/X` or doubled package paths) and no file appears twice across the 16 `toolchain_pack_*.zip` archives.
- Kept on purpose: `ic_launcher.xml` and `ic_launcher_round.xml` (identical content, but the manifest references both via `android:icon` and `android:roundIcon`).
- Kept on purpose: `sample-kotlin-app.zip` and `app/src/test/resources/*.zip` (used by `Stage8To11EndToEndRobolectricTest`).
- `gradlew` is now stored with the executable bit set.

Honest scope note: All checks below were executed on JVM 21 / Robolectric SDK 36 (`ArtSimClassLoader` and real Gradle tasks). **Nothing has been verified on a real Android phone (no emulator or ADB in this build container).**

## Changes in this overhaul (Steps 1–8)

### Step 1 (P0) — ECJ ART-safe (`ecj-art-3.33.0.jar`)
- Generalized `ArtPatchTask` in `app/build.gradle.kts` (`mappingRulesVersion = "v3-ecj-sourceversion-filescompat"`).
- Added `ecjRaw` (`isTransitive = false`) and `patchEcjForArt` -> `app/build/art_compat/ecj-art-3.33.0.jar`, replacing raw `ecj` on `debugRuntimeClasspath` via `implementation(files(patchedEcjJar) { builtBy(patchEcjForArt) })`.
- Rewrote `Files.readString(Path)` -> `com.example.artcompat.nio.FilesCompat.readString(Path)` in ECJ (`AbstractCommentParser.class`) and remapped `javax.lang.model.*` (fixes E1 `FileSystem.<clinit>` -> `SourceVersion`), `javax.annotation.processing.*`, `javax.tools.*`, `java.beans.Introspector`, `java.lang.ClassValue`, `java.lang.management.*`, `javax.management.*`, `java.awt.*`, `javax.swing.*`, `javax.xml.stream.*`, `javax.script.*`.
- Added 4 exact documented exclusions to `verifyArtCompat`: `java/lang/management/RuntimeMXBean`, `java/lang/management/ThreadMXBean`, `javax/management/MBeanServer`, `javax/management/MBeanServerConnection`.
- Verified all 93/93 ECJ `.properties`/`.rsc` resources exist inside `app-debug.apk`, raw `ecj` is absent from `debugRuntimeClasspath`, and `InProcessAndroidCompiler.kt` passes `-proc:none` on all ECJ invocations.
- Added `app/src/test/java/com/example/EcjArtCompatUnitTest.kt`.

### Step 2 (P0) — `ArtSimClassLoader` & `ART_RISK_REGISTER.md`
- Added `app/src/test/java/com/example/ArtSimClassLoader.kt` (child-first, indexes `android-36/android.jar`, blocks non-`android.jar` JDK/internal prefixes with explicit allowlists `D8_DESUGARED_BOOTSTRAP_CLASSES = {LambdaMetafactory, StringConcatFactory}` and `ART_RUNTIME_HIDDEN_CLASSES = {sun.misc.Unsafe}`; supports `blockAptClasses = true`).
- Added `app/src/test/java/com/example/ArtSimToolchainTest.kt` (5 tests: ECJ + lambda + `R` constant with APT blocked, Kotlin + Compose compiler plugin, D8 minSdk 26/24, R8 release shrink with `-ignorewarnings`, and apksig sign+verify).
- Added `ART_RISK_REGISTER.md` at repository root documenting every shim, `verifyArtCompat` exclusion, runtime observation, and API 26–27 `ByteBuffer`/`CharBuffer` covariant override scan (`1` class in `ecj-art`, `28` classes in `kotlin-compiler-embeddable-art`).

### Step 3 (P0) — In-app Diagnostics Smoke Test
- Added `app/src/main/java/com/example/engine/build/ToolchainSmokeTestRunner.kt` (runs ECJ + lambda, `K2JVMCompiler`, D8 minSdk 26, and apksig sign+verify; reports Android API/release, ABIs, `Runtime.maxMemory()`, `FLAG_LARGE_HEAP`, free storage via `StatFs`; saves shareable report to `cacheDir/exports/toolchain_smoke_test_report.txt`).
- Wired into `LocalBuildEngine.runToolchainSmokeTest()`, `Zip2ApkViewModel`, `DiagnosticsScreen.kt` (`run_smoke_test_button`, `share_smoke_report_button`, `48.dp` touch targets), `MainActivity.kt`, and `res/values/strings.xml`.
- Added `app/src/test/java/com/example/ToolchainSmokeTestRunnerUnitTest.kt`.

### Step 4 (P0) — Expanded `CompilerSelfTest`
- Updated `app/src/main/java/com/example/engine/build/CompilerSelfTest.kt` from 5 to **12** required classes: 5 Kotlin (`K2JVMCompiler`, `KotlinCoreEnvironment`, `FileUtil`, `PathUtil`, `CoreJarFileSystem`) + 4 ECJ (`Main`, `FileSystem`, `Compiler`, `ClassFileReader`) + 2 D8/R8 (`D8`, `R8`) + 1 apksig (`ApkSigner`).
- Distinguishes missing class (`"Missing compiler class X (dependency Y)"`) vs initialization failure (`"Class X failed to initialize: reason"`).
- Updated `app/src/test/java/com/example/CompilerSelfTestUnitTest.kt` to verify all 12 classes plus ECJ/D8/apksig blocking and init-failure messages.

### Step 5 (P1) — `${...}` Maven Guard, Builder Self-Source Block & Inspector `"Unbundled (N)"`
- `OnlineMavenFetcher.kt`: added `parseVersionCatalogVersions`, `parseGradleProperties`, and `resolveVersionExpressions`; skips unresolved `${...}` coordinates before HTTP with `"unresolved version expression, skipped: <coord>"` (fixes E3).
- `BuildModels.kt`, `AndroidProjectAnalyzer.kt`, `BuildPreflight.kt`, `LocalBuildEngine.kt`: detects builder's own source (`kotlinCompilerRaw`, `PatchKotlinCompilerTask`, `ArtPatchTask`) and blocks early in Stage 3 (`BUILDER_SELF_SOURCE`).
- Populates `unbundledLibraryStatuses` (`bundled` / `downloaded online` / `missing`) and renders per-library name + color-coded status below `"Unbundled (N)"` in `HomeScreen.kt` (fixes E2).
- Added `app/src/test/java/com/example/Step5MavenAndSelfSourceUnitTest.kt`.

### Step 6 (P1) — Compile Error Diagnostics
- Added `app/src/main/java/com/example/engine/compiler/CompileErrorReportFormatter.kt` parsing Kotlin and ECJ `file:line:column: message` formats.
- Clearly separates `"ERRORS IN YOUR PROJECT'S SOURCE (n errors)"` from `"BUILDER/TOOLCHAIN CRASH (exception)"`, shows first 5 errors + total count, writes full output to `logs/compile_errors.txt`, and appends actionable `"unresolved reference"` hints (missing member, active `versionSubstitutions`, missing unbundled library prompt).
- Wired into `InProcessAndroidCompiler.kt` Kotlin and ECJ error/crash paths.
- Added `app/src/test/java/com/example/CompileErrorReportFormatterUnitTest.kt`.

### Step 7 (P1) — Long-Build UX, Cancel & Log Deduplication
- Added `app/src/main/java/com/example/engine/build/BuildLogDeduper.kt` (`formatStageElapsedLabel`, `formatOomMessage`, `isOutOfMemory`, `dedupeLogs`, `runWithHeartbeat`).
- Wrapped Debug/Release D8 & R8 runs in `InProcessAndroidCompiler.kt` with `BuildLogDeduper.runWithHeartbeat` (alongside existing 15s Kotlin/ECJ heartbeat).
- `LocalBuildEngine.kt`: concise `[preflight-INFO] N versions substituted` summary, clean `CancellationException` handling, and clear `OutOfMemoryError` message with `maxHeap X MB` (fixes E4).
- `Zip2ApkViewModel.kt`, `HomeScreen.kt`, `MainActivity.kt`: added `cancelBuild()`, 1s elapsed timer (`"Stage X chal raha hai: N sources, MM:SS"`), `48.dp` **Cancel** button (`cancel_build_button`), and collapsible `toggle_substituted_versions_button` for deduplicated version substitution logs.
- Added `app/src/test/java/com/example/Step7HeartbeatAndLogDedupeUnitTest.kt`.

### Step 8 (P1) — End-to-End Sample Project Tests
- Created real test project archives in `app/src/test/resources/`:
  - `JavaTestApp.zip` (Java-only, 2 activities, layout, `assets/hello.txt`, `res/raw/tips.txt`)
  - `QuickCalcBasic.zip` (plain Kotlin, `MainActivity.kt` + `Calculator.kt`, XML layout)
  - `TaskFlowCompose.zip` (Jetpack Compose + Material3 `@Composable`, `Scaffold`, `Button`, `remember`)
- Extended `app/src/test/java/com/example/Stage8To11EndToEndRobolectricTest.kt` to build Debug APK, Release APK, and Release AAB for each project (plus existing `sample-kotlin-app.zip` test and an `AppCompat + XML + viewBinding = true` test), checking `classes.dex`, `resources.arsc`, `AndroidManifest.xml`, `apksig` `v2+v3`, `jarsigner -verify`, `assets/hello.txt`, `res/raw/tips.txt`, `androidx/compose/material3` in `classes*.dex`, and `ActivityMainBinding` in DEX.

## Previously fixed & retained (unchanged)
- `PathUtil.class` / `PathUtil.NO_PATH` patch in `ArtPatchTask`.
- `trove4j:1.0.20200330` and `kotlin-compiler-embeddable` runtime dependency checks (`KotlinCompilerRuntimeDepsTest`).
- Strict `[x.y.z]` version substitution & family-lock rules (`VersionSubstitutionRulesUnitTest`).
- Library manifest merger, `ViewBindingGenerator`, `GoogleServicesJsonGenerator`, online Maven download, Debug R8 chip, and update flow.

## Latest real command results (this run)
- `:app:verifyArtCompat --rerun` -> `EXIT=0`, `Scanned jars (14)`, `Missing java.*/javax.* classes: 0`, `BUILD SUCCESSFUL in 4s`.
- `EcjArtCompatUnitTest` -> `EXIT=0` (1/1 passed, `1.323s`).
- `ArtSimToolchainTest` -> `EXIT=0` (5/5 passed, `15.796s`).
- `ToolchainSmokeTestRunnerUnitTest` -> `EXIT=0` (2/2 passed, `8.872s`).
- `Step5MavenAndSelfSourceUnitTest` -> `EXIT=0` (2/2 passed, `7.47s`).
- `CompileErrorReportFormatterUnitTest` -> `EXIT=0` (3/3 passed, `0.111s`).
- `Step7HeartbeatAndLogDedupeUnitTest` -> `EXIT=0` (3/3 passed, `0.338s`).
- `KotlinCompilerRuntimeDepsTest` -> `EXIT=0` (`BUILD SUCCESSFUL in 2s`).
- `CompilerSelfTestUnitTest` -> `EXIT=0` (`BUILD SUCCESSFUL in 2s`).
- `:app:assembleDebug` -> `EXIT=0` (`app/build/outputs/apk/debug/app-debug.apk`, `165M`).
- `Stage8To11EndToEndRobolectricTest`:
  - `JavaTestApp.zip` -> `EXIT=0` (`25.568s`): Debug APK `12961 B`, Release APK `12961 B`, Release AAB `7720 B` (`assets/hello.txt`, `res/raw/tips.txt`, `v2+v3`, `jarsigner_exit=0`).
  - `QuickCalcBasic.zip` -> `EXIT=0` (`33.414s`): Debug APK `12761 B`, Release APK `12761 B`, Release AAB `6782 B` (`v2+v3`, `jarsigner_exit=0`).
  - `TaskFlowCompose.zip` -> `EXIT=0` (`308.412s`): Debug APK `7758244 B` (`dexCount=2`), Release APK `1270122 B` (`dexCount=1`, R8 shrunk), Release AAB `962499 B` (`dexCount=1`), `androidx/compose/material3` in DEX, `v2+v3`, `jarsigner_exit=0`.
  - `AppCompatVbDemo.zip` (AppCompat + XML + `viewBinding = true`) -> `EXIT=0` (`129.587s`): Debug APK `1168208 B`, Release APK `926544 B`, Release AAB `779005 B` (`ActivityMainBinding` in DEX, `v2+v3`, `jarsigner_exit=0`).
  - Note: `sample-kotlin-app.zip` method remains in `Stage8To11EndToEndRobolectricTest.kt` (previously passed in Step 5); it was not re-run individually in Step 8 to avoid repeating another 5-minute Material3 R8 build after `TaskFlowCompose.zip` already covered Compose+Material3.

## Deep Audit & Fix Pass (after Step 9)
Real bugs found and fixed during full codebase re-audit:
1. **Broken/incomplete `ZIP2APK-Builder-updated.zip` on disk (`8.9M`, 199 files):** Missing all 16 `app/src/main/assets/toolchain_pack_*.zip` (`105M`), `sample-kotlin-app.zip`, and all 3 `app/src/test/resources/*.zip`. Rebuilt cleanly excluding only build dirs and `checkpoint_step*.zip` and verified with `unzip -t`.
2. **`CancellationException` / `OutOfMemoryError` swallowed in `InProcessAndroidCompiler.kt`:** Fixed all 7 catch blocks (`K2JVMCompiler`, `ECJ`, Debug R8, Debug D8, Release R8, Release D8, Release AAB) to rethrow `CancellationException` and `OutOfMemoryError` so Cancel stops promptly and `LocalBuildEngine` reports clean `maxHeap X MB` OOM messages.
3. **`CancellationException` swallowed in `LocalBuildEngine.kt` & `SecureZipProcessor.kt`:** Added explicit `catch (ce: CancellationException) { throw ce }` in `importCustomKeystore`, `importToolchainPack`, `extractSafely`, and `verifyArchiveIntegrity`.
4. **Uncaught `startActivity` crash risk in `MainActivity.kt`:** Wrapped `onShareSmokeReportClick` chooser launch in `runCatching { ... }`.
5. **Kotlin nullable warnings in `ArtSimToolchainTest.kt`:** Replaced `exitCode.toString()` with `val exitStr = exitCode?.toString()`.

### Re-audit verification results
- `:app:compileDebugKotlin :app:compileDebugUnitTestKotlin` -> `EXIT=0` (0 warnings on modified files; only 1 pre-existing Java deprecation warning in `LocalApkSigner.kt:30`).
- `:app:verifyArtCompat --rerun` -> `EXIT=0` (`Scanned jars (14)`, `Missing java.*/javax.* classes: 0`).
- `ArtSimToolchainTest` -> `5/5 PASS` (`14.698s`)
- `KotlinCompilerRuntimeDepsTest` -> `2/2 PASS` (`0.087s`)
- `CompilerSelfTestUnitTest` -> `5/5 PASS` (`0.206s`)
- `EcjArtCompatUnitTest` -> `1/1 PASS` (`1.178s`)
- `ToolchainSmokeTestRunnerUnitTest` -> `2/2 PASS` (`7.837s`)
- `Step5MavenAndSelfSourceUnitTest` -> `2/2 PASS` (`7.963s`)
- `CompileErrorReportFormatterUnitTest` -> `3/3 PASS` (`0.114s`)
- `Step7HeartbeatAndLogDedupeUnitTest` -> `3/3 PASS` (`0.33s`)
- `ExampleUnitTest` -> `1/1 PASS`, `ExampleRobolectricTest` -> `1/1 PASS`
- `VersionSubstitutionRulesUnitTest` -> `3/3 PASS`, `OnlineMavenFetcherUnitTest` -> `4/4 PASS`
- `AuditFixesUnitTest` -> `13/13 PASS`, `PatchFeaturesUnitTest` -> `19/19 PASS`
- `BuilderCompletenessUnitTest` -> `12/12 PASS`, `CompilerFixesUnitTest` -> `27/27 PASS`
- `Zip2ApkEngineRobolectricTest` (9 core fast tests: zip-slip, analyzer, artcompat stubs, patched compiler jar, Home/Result UI, signer, verifier) -> `9/9 PASS`
- `Stage8To11EndToEndRobolectricTest`: `JavaTestApp.zip` -> `PASS` (`23.311s`, `v2+v3`, `jarsigner_exit=0`), `QuickCalcBasic.zip` -> `PASS` (`32.443s`, `v2+v3`, `jarsigner_exit=0`)
- `:app:assembleDebug` -> `EXIT=0` (`app/build/outputs/apk/debug/app-debug.apk`, `165M`).
- **Note:** `TaskFlowCompose.zip` and `AppCompatVbDemo.zip` were already verified passing in Step 8 (`308.412s` and `129.587s`) and were not repeated here because the new catch-block rethrows only affect cancellation/OOM paths. `Zip2ApkEngineRobolectricTest` as a single command hit `timeout 300` because it runs multiple heavy Compose builds back-to-back.
