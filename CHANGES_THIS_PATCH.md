# Patch Notes — ZIP2APK Builder

## Final Completion Pass (Two-Way DataBinding, `@Parcelize` Expansion & Stale Cloud-Flag Fix, Prebuilt `.so` E2E & Full Test Sweep)

### Fixes & Upgrades Added
1. **Stale `CLOUD_REQUIRED` Fix after Full `@Parcelize` Migration (`LocalBuildEngine.kt`):**
   - After `ProjectAutoMigrator` migrated all `@Parcelize` classes, `analyzed.copy(usesParcelize = false)` previously left `"kotlin-parcelize compiler plugin requires full Gradle"` in `buildRequirements.desktopOnlyReasons` and kept `capabilityTier = CLOUD_REQUIRED`. Now recomputes `buildRequirements` to `LOCAL_COMPATIBLE` / `LOCAL_NATIVE_BUILD` when no other desktop-only reasons remain.
2. **Expanded `@Parcelize` Type Codegen (`ProjectAutoMigrator.kt`):**
   - Added read/write codegen for `Short`, `Char`, `IntArray`, `LongArray`, `FloatArray`, `DoubleArray`, `BooleanArray`, `ByteArray`, and `Array<String>` (both nullable and non-nullable).
3. **Guarded Two-Way DataBinding & Compound Expressions (`DataBindingGenerator.kt`):**
   - Added setter indexing (`setterMethodByClassAndProp`) in `SourceMemberIndex` for Kotlin `var` properties (incl. `is*`) and Java `public void set<Prop>(...)`.
   - Generates re-entrancy-guarded (`mIsUpdatingBindings`) two-way listeners for `text` (`TextWatcher`), `checked` (`OnCheckedChangeListener`), and `progress` (`SeekBar.OnSeekBarChangeListener`) when targeting mutable properties with a setter; read-only properties still fall back to one-way with warning.
   - Added top-level boolean/equality binary operators (`||`, `&&`, `==`, `!=`) via `findTopLevelOperator(...)`.
4. **3 New Real End-to-End Tests (`ComprehensiveFeaturesEndToEndTest.kt`):**
   - `parcelize`: verifies `@Parcelize` migration, expanded array/primitive types, `capabilityTier == LOCAL_COMPATIBLE`, `usesParcelize == false`, and `UserPayload` + `CREATOR` in DEX (`16,783 B` debug / `16,783 B` release / `9,877 B` AAB, `v2+v3`, `jarsigner exit=0`).
   - `databinding_twoway`: verifies `addTextChangedListener`, `setOnCheckedChangeListener`, `setOnSeekBarChangeListener`, `mIsUpdatingBindings`, and `java/util/Objects` in DEX (`16,857 B` debug / `12,761 B` release / `9,493 B` AAB, `v2+v3`, `jarsigner exit=0`).
   - `native_so`: verifies prebuilt `arm64-v8a` (16 KB `0x4000`) and `x86_64` (4 KB `0x1000`) `.so` packaging into APK/AAB plus `ElfAlignmentChecker.scanApk`/`scanAab` accuracy (`41,496 B` debug / `41,496 B` release / `7,385 B` AAB, `v2+v3`, `jarsigner exit=0`).

### Verified Results & Evidence
- `ComprehensiveFeaturesEndToEndTest` (all 8 tests), `AndroidRegexCompatUnitTest`, `BuilderCompletenessUnitTest`, `Phase21SelfBuildAndRecursionUnitTest`, `Phase22HardeningAndVerificationUnitTest`: **PASSED** (`1m 52s`, 0 warnings).
- Batch A (10 previously unexecuted suites: `AuditFixesUnitTest`, `CompilerFixesUnitTest`, `CrashFormatterUnitTest`, `DownloadAndSelfSourceRecoveryUnitTest`, `EncryptedApiKeyAndHindiErrorUnitTest`, `ExampleRobolectricTest`, `ExampleUnitTest`, `KotlinCompilerRuntimeDepsTest`, `PatchFeaturesUnitTest`, `PlayStoreAabComplianceUnitTest`): **PASSED** (`43s`).
- Batch B (3 previously unexecuted heavy E2E suites: `CodingSystemsEndToEndUnitTest`, `Top20CodingSystemsEndToEndUnitTest`, `UniversalInputAndTemplatesUnitTest`): **PASSED** (`1m 43s`).
- `Zip2ApkEngineRobolectricTest` remaining 2 Compose E2E tests:
  - `build engine compiles sample kotlin android project end to end into signed apks offline`: **PASSED** (`54s`).
  - `build engine compiles compose bom sample kotlin app zip end to end offline`: **PASSED** (`3m 2s`).
- `:app:verifyArtCompat --rerun`: **PASSED** (`4s`, `Scanned jars (14)`, `Missing java.*/javax.* classes: 0`).
- `:app:assembleDebug` (builder self-build): **PASSED** (`15s`, `173,433,545 B`, SHA-256 `1a62e0d0e541d92fd37444a8aebcf75a4b7b65b165b5e1360b625ad74faec0aa`, `apksigner v2=true`, `embedded_toolchain_packs=17`; see `EVIDENCE/builder_self_build.txt`).
- Host SDK `apksigner verify` + `aapt2 dump badging` appended to `EVIDENCE/host_sdk_verification.txt`.

## Zero-Skip Completion Pass (DataBinding, Safe Args, Offline Compat Pack 17 & Full Evidence)

### Fixes & Features Added
1. **On-Device Navigation Safe Args (`SafeArgsGenerator.kt`, `InProcessAndroidCompiler.kt`):**
   - Generates `*Directions.java` and `*Args.java` (including global actions, `Builder`, `fromBundle`/`toBundle`, and standalone `androidx.navigation.NavDirections` fallback when absent from classpath).
   - Fixed nested block-comment KDoc syntax error (`res/navigation/*.xml` → `res/navigation/<graph>.xml`).
   - Added `generateMissingNavAttrsResXml(...)` to synthesize missing `res-auto` navigation `<attr>` declarations only when `androidx.navigation` AAR resources are not on the classpath, enabling standalone `aapt2 link`.
2. **On-Device DataBinding (`DataBindingGenerator.kt`, `ViewBindingGenerator.kt`, `InProcessAndroidCompiler.kt`):**
   - Strips `<layout>`, `<data>`, and `@{...}`/`@={...}` expressions into a staged `res/` tree prior to `aapt2 compile` and emits `<pkg>.databinding.<Layout>Binding.java`.
   - Fixed `SourceMemberIndex` to preserve exact Kotlin/Java `is*` boolean getter names and fixed `translateBindingStatement` to box evaluated values into `Object _dbVal` with `instanceof Number` guards for primitive-type safety under ECJ.
   - Updated `ViewBindingGenerator.kt` to skip `<layout>` root XMLs to prevent duplicate binding classes.
   - Honestly logs `[databinding-WARN]` for two-way `@={...}` and custom `@BindingAdapter` attributes requiring kapt/full Gradle.
3. **Groovy DSL & Preflight Alignment (`AndroidProjectAnalyzer.kt`, `BuildPreflight.kt`, `BuilderCompletenessUnitTest.kt`):**
   - Expanded `viewBinding`/`dataBinding` detection regexes for Groovy syntax without `=` (`viewBinding true`, `dataBinding { enabled true }`).
   - Changed `DATA_BINDING_UNSUPPORTED` / `SAFE_ARGS_UNSUPPORTED` (`BLOCK`) to `DATA_BINDING_ON_DEVICE` / `SAFE_ARGS_ON_DEVICE` (`WARN`) and removed both from `desktopOnlyReasons`.
4. **Offline Maven Compat Pack 17 (`app/src/main/assets/toolchain_pack_17_compat_libs.zip`, `LocalToolchainManager.kt`):**
   - Added `org.jetbrains:annotations:23.0.0`, `androidx.emoji2:emoji2:1.3.0`, and `androidx.emoji2:emoji2-views-helper:1.3.0` (`187,269 B`) without weakening strict no-silent-downgrade enforcement, and bumped `BUNDLED_PACK_VERSION` to `"2026.12.9-embedded"`.
5. **Compiler Warning Cleanup (`LocalApkSigner.kt`, `NativeTemplateGenerator.kt`):**
   - Replaced deprecated `ApkSigner.SignerConfig.Builder(String, PrivateKey, List)` with `KeyConfig.Jca(identity.privateKey)`.
   - Removed unnecessary `!!` and redundant `else` branch in `NativeTemplateGenerator.kt`.
   - Main and unit-test Kotlin now compile with **0 errors and 0 warnings**.

### Verified Results & Evidence (`IMPLEMENTATION_CHECKLIST.md`, `EVIDENCE/`)
- `ComprehensiveFeaturesEndToEndTest`: **5/5 PASSED** (`safe_args`, `databinding` Groovy DSL, `java_db_safeargs` ECJ, `multimodule_flavors`, diagnostics/ELF 16 KB/self-source). Verified with host SDK `apksigner` (`v2+v3`), `aapt2 dump badging`, and `jarsigner -verify` (`EVIDENCE/host_sdk_verification.txt`).
- `Stage8To11EndToEndRobolectricTest`: **5/5 PASSED** (`JavaTestApp.zip`, `QuickCalcBasic.zip`, `AppCompatVbDemo`, `TaskFlowCompose.zip` `7,758,244 B` debug / `1,270,122 B` R8 release / `965,922 B` AAB, `sample-kotlin-app.zip` `7,758,244 B` debug / `1,089,898 B` R8 release / `780,693 B` AAB).
- `Zip2ApkEngineRobolectricTest`: `split bundled assets unpack...` **PASSED** and `build engine compiles real jetpack compose app with version catalog into output folder` **PASSED**.
- `:app:verifyArtCompat --rerun`: **PASSED** (`Scanned jars (14)`, `Missing java.*/javax.* classes: 0`).
- `:app:assembleDebug`: **PASSED** (`173,202,782 B`, `apksigner v2=true`, `assets/toolchain_pack_17_compat_libs.zip` verified inside APK; see `EVIDENCE/builder_self_build.txt`).
- All fast regression suites (`AndroidRegexCompatUnitTest`, `BuilderCompletenessUnitTest`, `Phase21SelfBuildAndRecursionUnitTest`, `Phase22HardeningAndVerificationUnitTest`, `ArtSimToolchainTest`, `EcjArtCompatUnitTest`, `ToolchainSmokeTestRunnerUnitTest`, `CompilerSelfTestUnitTest`, plus 9 additional engine/resolver/repair tests): **PASSED**.

## Direct Downloads, History Download Button & Own-Code / Offline Recovery APK

### Fixes Applied
1. **1-Tap `Save to Downloads` (`Zip2ApkViewModel.kt`, `MainActivity.kt`):**
   - Added `saveArtifactToDownloads()` and `saveHistoryEntryToDownloads()` using `MediaStore.Downloads` (`Downloads/ZIP2APK/<fileName>`, zero storage permissions needed on API 29+, `IS_PENDING` 1 -> 0).
   - Automatically falls back to the SAF `Save As…` picker on API 26–28 or if `MediaStore` fails.
2. **Download Actions Always Visible Without Scrolling (`ResultScreen.kt`, `HistoryScreen.kt`, `HomeScreen.kt`):**
   - `ResultScreen.kt`: Pinned a top **`result_quick_actions_card`** right under the status banner showing `result_apk_filename`, `result_apk_size`, **`Install APK`**, **`Save to Downloads`**, **`Save As…`** (`download_apk_button`), and **`Share APK`**, plus added a `SnackbarHost` so save confirmations appear immediately on screen.
   - `HistoryScreen.kt`: Added a **`Save`** (`history_download_<jobId>`) button beside `Install` and `Share` on every saved build card, plus a `SnackbarHost`.
   - `HomeScreen.kt`: Added quick **`Save to Downloads`** (`home_quick_download_button`) inside `ResultSummarySection` next to `Open Result Screen`.
3. **Own-Code (`BUILDER_SELF_SOURCE`) & Offline Recovery APK (`LocalBuildEngine.kt`, `HomeScreen.kt`):**
   - Kept `AndroidProjectAnalyzer.detectBuilderOwnSource()` and `BuildPreflight.checkBuilderOwnSource()` unchanged (strict mode `autoFallbackApkOnError = false` still blocks cleanly as verified by `Step5MavenAndSelfSourceUnitTest`).
   - When `autoFallbackApkOnError = true` (UI default ON), uploading ZIP2APK Builder's own Gradle source (or an unsupported archive structure) now builds a real signed **Diagnostic & Source Recovery APK** (`assets/source_recovery/`) with an honest Hindi+English explanation (desktop patch tasks `ArtPatchTask` / `PatchKotlinCompilerTask` cannot run inside an Android phone sandbox; use Android Studio or GitHub Actions to compile the builder itself).
   - Added `forceRecoveryApk = true` support in `LocalBuildEngine.runBuild()` and an explicit **`Build Recovery APK Offline`** button on `Blocked`, `NeedsInternet`, and `Failed` cards on `HomeScreen.kt`.

### Latest Verification Results (this task)
- `DownloadAndSelfSourceRecoveryUnitTest` -> **PASSED** (`26s`):
  - Own-source ZIP (`ArtPatchTask`): strict mode stays `Failed`, `autoFallbackApkOnError = true` produces signed Recovery APK verified by `ArtifactVerifier` + `apksig` with `assets/source_recovery/`.
  - `forceRecoveryApk = true` builds a valid signed Recovery APK offline on demand.
  - `ResultScreen` pins `result_apk_filename`, `result_apk_size`, `install_apk_button`, `save_to_downloads_button`, `download_apk_button`, and `share_apk_button` above the fold.
  - `HistoryScreen` renders `history_install_h1`, `history_download_h1`, and `history_share_h1`.
- `Step5MavenAndSelfSourceUnitTest` -> **PASSED** (`12s`).
- `AndroidRegexCompatUnitTest` -> **PASSED** (`3s`).
- `Zip2ApkViewModelStartupTest` -> **PASSED** (`13s`).
- `Zip2ApkEngineRobolectricTest.*result screen*` -> **PASSED** (`20s`).
- `Top20CodingSystemsEndToEndUnitTest` -> **PASSED** (`1m 20s`).
- `:app:assembleDebug --console=plain` -> **PASSED** (`27s`, `public/app-debug.apk` `166M`, SHA-256 `5e8f9d071f0694211a20d7a2b89f6f36ea40248e939b462ce803d9a1a8d7c78e`).
- `ZIP2APK-Builder-fixed.zip` -> **verified** (`114M`, `unzip -tq` OK, SHA-256 `da04f124d1ef59b18711c8bb9e79fe2e032584bd1fb251b49944cd1e479e1a93`).

## Top-20 Coding Language Runtimes, Auto-Fix Engine & Diagnostic Recovery APK

### New Complete Systems Added
1. **Shared Pure-Java Polyglot Runtime & Runner UI (`app/src/main/java/com/example/engine/universal/PolyglotCoreSources.kt`):**
   - Zero-dependency, Java 8 / ECJ `-1.8`-compatible `PolyglotRuntime.java` expression evaluator & stdlib (`sqrt`, `pow`, `sin`/`cos`/`tan`, `min`/`max`/`sum`/`mean`, `len`/`length`/`count`, string helpers, `split`/`join`/`paste`/`c`, `range`/`seq`, `input`, `json_encode`, step limit `400000`, `formatPrintf`, and language-specific string interpolation for Ruby `#{}`, Swift `\(...)`, Dart/JS `${}`, PHP/Perl/Shell `$var`).
   - Interactive Android runner Activity (`Run`, `Edit & Re-Run`, `Copy Output`, `Auto-Fix Banner`, `AlertDialog` stdin prompts, optional WebView HTML output toggle for PHP templates).
2. **Brace-Based Top-20 Engine (`app/src/main/java/com/example/engine/universal/CLikeRuntimeSources.kt`):**
   - Real pure-Java subset interpreter (`CLikeEngine.java`) bundled inside generated APKs for **C, C++, C#, Go, Rust, Dart, Swift, and PHP** (including `<?php ... ?>` HTML template mixing).
   - Fixed Go parameter parsing (`name type`) and Swift `\(expr)` interpolation order (evaluated before `unescapeString`).
   - Honestly throws `UnsupportedException` for NDK/OS/external/network deps (`pthread.h`, `net/http`, `tokio`, `mysqli_connect`, etc.) and notes Flutter widget limitations honestly.
3. **Scripting Top-20 Engine (`app/src/main/java/com/example/engine/universal/ScriptingRuntimeSources.kt`):**
   - Real pure-Java subset interpreter (`ScriptingEngine.java`) for **Ruby, Lua, Shell/Bash/Zsh, R, and Perl**.
   - Supports Ruby/R/Perl implicit return of last expression, shell numeric coercion inside `$(( ... ))`, and R default space separator in `cat(...)`.
   - Honestly blocks unsafe/network shell commands (`sudo`, `apt`, `curl`, `wget`, `rm`) with `UnsupportedException`.
4. **Safe Pre-Build Auto-Fixer & Diagnostic Recovery APK (`app/src/main/java/com/example/engine/universal/AutoFixAndFallbackEngine.kt`):**
   - Deterministic repairs: BOM/zero-width/CRLF hygiene, Python tabs -> 4 spaces & Py2 `print`, JSON comments & trailing commas, HTML `<!doctype html>`/UTF-8 wrapper & unclosed common tag closing (`h1`-`h6`, `p`, `div`, `span`, `button`, `section`, `main`, `ul`, `ol`, `li`, `body`, `html`), XML/SVG headers & `xmlns`, Java missing package/imports/ICU regex fix, Kotlin missing package/bare-snippet `fun main()` wrapper/ICU regex fix, brace auto-close (`<= 3` missing `}`) for C-like/CSS.
   - Fixed Android ICU regex compatibility inside `AutoFixAndFallbackEngine.kt:27` (`ICU_REGEX_BRACE_FIX` escaped literal `}` inside `\[^}\]]` caught by `AndroidRegexCompatUnitTest`).
   - Synthesizes an honest signed **Diagnostic & Source Recovery APK** (`assets/source_recovery/`) when `BuildOptions.autoFallbackApkOnError == true` (enabled by default in `Zip2ApkViewModel` UI, `false` default on `BuildOptions` data class to preserve strict unit tests; `BUILDER_SELF_SOURCE` remains strictly blocked).
5. **LocalBuildEngine, ResultScreen, HomeScreen & Code Studio Integration:**
   - `LocalBuildEngine.kt`: collects `autoFixNotes`, runs a **single automatic rule-based + AutoFixAndFallbackEngine retry** on native compile failure (extracted as private member methods `applySafeAutoFixesToProject` and `buildRecoveryFallbackApk` for clean coroutine compilation), and falls back to signed Recovery APK when `autoFallbackApkOnError` is enabled.
   - `HomeScreen.kt` + `Zip2ApkViewModel.kt`: added **`Auto-Fix & Guarantee APK`** `FilterChip` (`option_auto_fallback_apk`).
   - `ResultScreen.kt`: added amber **`Diagnostic & Source Recovery APK`** notice banner and **`Auto-Fixes Applied (N)`** card.
   - `CodeStudioScreen.kt`: added 14 new starter templates (**C, C++, C#, Go, Rust, PHP, Ruby, Dart, Swift, Lua, Shell, R, Perl, and CSS**).

### Latest Verification Results (this task)
- `Top20CodingSystemsEndToEndUnitTest` -> **PASSED** (`2m 8s`):
  - Detector classified all 14 new kinds (`.c`, `.cpp`, `.cs`, `.go`, `.rs`, `.php`, `.rb`, `.dart`, `.swift`, `.lua`, `.sh`, `.R`, `.pl`, `.css`).
  - `PolyglotRuntime.java`, `CLikeEngine.java`, and `ScriptingEngine.java` compiled under strict `javac -source 8 -target 8`, executed real programs across all 13 languages, and threw honest `UnsupportedException` for `pthread.h`, `net/http`, `tokio`, `mysqli_connect`, and `sudo`.
  - `AutoFixAndFallbackEngine.autoFixText` verified across Python, JSON, HTML (including unclosed tag closing), Kotlin bare snippet, and CSS.
  - **14 real signed APKs built & verified** (`ArtifactVerifier` + `apksig`) for all 13 new languages + `.css`.
  - Broken `.java` Gradle ZIP verified both strict failure (`autoFallbackApkOnError = false`) and signed Diagnostic Recovery APK (`autoFallbackApkOnError = true`, `isRecoveryFallbackApk == true`, contains `assets/source_recovery/`).
- `AndroidRegexCompatUnitTest` -> **PASSED** (`7s`, after escaping `}` at `AutoFixAndFallbackEngine.kt:27`).
- `Zip2ApkViewModelStartupTest` -> **PASSED** (`12s`).
- `UniversalInputAndTemplatesUnitTest` -> **PASSED** (`1m 3s`).
- `CodingSystemsEndToEndUnitTest` -> **PASSED** (`47s`).
- `Stage8To11EndToEndRobolectricTest` (`JavaTestApp.zip`) -> **PASSED** (`23s`).
- `:app:assembleDebug --console=plain` -> **PASSED** (`5s`, `public/app-debug.apk` `165M`, SHA-256 `c69a39eca649bba9a209cefe5a66def7f1c74426c9b67f0d41af27659ddbf17f`).

## Coding-to-APK Runtimes, In-App Code Studio & Android Auto-Migrator

### New Complete Systems Added
1. **In-APK Pure-Java Python Runtime (`app/src/main/java/com/example/engine/universal/MiniPythonSources.kt`):**
   - Complete zero-dependency, ECJ `-1.8`-compatible `MiniPythonEngine.java` interpreter bundled directly inside generated Python APKs (works for single `.py` scripts and multi-file `.py` ZIP projects with local `import module` / `from module import ...` from `assets/py/`).
   - Supports variables, numbers, strings, f-strings, lists, dicts, slicing, arithmetic/logic/comparisons, `if/elif/else`, `for/while/range/enumerate`, `break/continue`, `def` with recursion & default args, `try/except`, `math` module, `print()`, and interactive `input()` dialogs.
   - Step limit (`400000`) prevents infinite-loop hangs. Honestly throws `ModuleNotFoundError` for unsupported C/PyPI packages (`numpy`, `flask`, `torch`, etc.) — never fakes output.
2. **JS / TypeScript / React JSX / Auto-Linked Web / SQLite / Markdown / Data Runtimes (`app/src/main/java/com/example/engine/universal/CodingRuntimeTemplates.kt`):**
   - **`.js`/`.mjs`/`.cjs`/`.ts`/`.mts`/`.jsx`/`.tsx`**: Live WebView V8 runner with `console.log/warn/error` capture, REPL eval bar, basic TypeScript type stripping, and lightweight JSX-to-DOM `h`/`React.createElement` runtime.
   - **CSS/JS/TS/JSX ZIP without `index.html`**: Automatically synthesizes `assets/www/index.html` linking all discovered stylesheets and scripts.
   - **`.sql` (single or ZIP)**: Real on-device `android.database.sqlite.SQLiteDatabase` runner with custom query box, Tables button, Reset button, and scrollable `TableLayout` results.
   - **`.md`/`.markdown`**: Offline Markdown-to-HTML rich WebView document app (headings, bold/italic, inline/fenced code, lists, blockquotes, horizontal rules, Dark/Light).
   - **`.json`/`.csv`/`.tsv`**: Interactive Data Explorer with JSON pretty-printing/line search and searchable CSV/TSV `TableLayout`.
   - Fixed JSX template escaping in `transpileJsx` (`${'$'}{$1}` without extraneous backslash).
3. **Android Auto-Migrator (`app/src/main/java/com/example/engine/universal/ProjectAutoMigrator.kt`):**
   - **Jetifier-Lite**: Rewrites legacy `android.support.*` / `android.arch.lifecycle.*` imports and XML tags to AndroidX / Material equivalents before analysis & compile.
   - **`@Parcelize` Preprocessor**: Generates real `describeContents()`, `writeToParcel()`, and `CREATOR` boilerplate for simple `@Parcelize` `data class` types (primitives, `String`, `List<String>`, nullable primitives) and clears `usesParcelize` only when all `@Parcelize` declarations are cleanly transformed.
   - **`android:exported` API 31+ Fixer**: Adds `android:exported="true"` to `<activity>`/`<service>`/`<receiver>` with `<intent-filter>` when missing.
   - **Missing Launcher Icon Guard**: Synthesizes multi-density `@mipmap/ic_launcher` PNG + adaptive XML icons if referenced in the manifest and missing from `res/mipmap*`.
   - Updated `BuildPreflight.kt`: `productFlavors` now emits `WARN` (`PRODUCT_FLAVORS_DEFAULT_VARIANT`) to compile the default/main sourceSet instead of hard-blocking.
4. **In-App Multi-File Code Studio (`app/src/main/java/com/example/ui/screens/CodeStudioScreen.kt`):**
   - Built-in multi-tab code editor accessible from `HomeScreen` header (`ROUTE_STUDIO`) with starter templates for HTML/CSS/JS, Python (multi-file), JS/TS, SQLite SQL, Java Activity, Kotlin, Markdown, and CSV.
   - Add/delete file tabs, edit App Name & Package ID, Save Project ZIP (`CreateDocument`), or **Build APK** directly.
   - Refactored `HeaderSection` in `HomeScreen.kt` so the 4 action icons sit in a dedicated row beneath the logo/title (prevents title squeezing on narrow phones, keeps all touch targets `>= 48.dp`).

### Latest Verification Results (this task)
- `CodingSystemsEndToEndUnitTest` -> **PASSED** (`1m 2s`):
  - Detector classification verified for `.py`, `.js`, `.ts`, `.jsx`, `.sql`, `.md`, `.csv`, `.json`, CSS+JS ZIP (no `index.html`), and multi-file `.py` ZIP.
  - Direct JVM compilation & execution of generated `MiniPythonEngine.java` (`javac` OK): verified recursive `factorial(5) == 120`, `math.sqrt(16) == 4`, local module import `add_two(7, 8) == 15`, `input()`/f-strings, and honest `ModuleNotFoundError` for `import numpy`.
  - **10 real end-to-end signed APKs built & verified** (`ArtifactVerifier` + `apksig`): `.py`, multi-file `.py` ZIP, `.js`, `.ts`, `.jsx`, CSS+JS ZIP (auto-linked `assets/www/index.html`), `.sql`, `.csv`, `.json`, and `.md`.
  - `ProjectAutoMigrator` verified Jetifier-Lite, `@Parcelize` rewrite, `android:exported="true"`, and missing launcher icon generation; `BuildPreflight` verified `productFlavors` emits `WARN`.
- `UniversalInputAndTemplatesUnitTest` -> **PASSED** (`1m 3s`; updated `notes.md` assertion to `UniversalInputKind.MARKDOWN_APP`).
- `AndroidRegexCompatUnitTest` -> **PASSED** (`3s`).
- `Zip2ApkViewModelStartupTest` -> **PASSED** (`12s`).
- `Stage8To11EndToEndRobolectricTest` (`JavaTestApp.zip`) -> **PASSED** (`27s`).
- `:app:assembleDebug --console=plain` -> **PASSED** (`20s`).

## Universal File-to-Native-APK System (Every File Type + Re-Signer + Build History)

### New Complete Systems Added
1. **Universal Input Detector (`app/src/main/java/com/example/engine/universal/UniversalInputDetector.kt`):**
   - Classifies any selected file by magic bytes, extension, and archive contents: Android Gradle ZIP, Legacy/Manifest Android ZIP, Source-Only Kotlin/Java ZIP, Web/HTML5/PWA/React/Vue/Vite/Cordova/Capacitor/Flutter-Web/Unity-WebGL/Godot-HTML5 ZIP, standalone `.html`/`.htm`, single `.kt`/`.java` (`Activity`, `@Composable`, or `fun main()`/`main()`), existing `.apk`, existing `.aab`, split bundles (`.apks`/`.xapk`/`.apkm`), `.pdf`, text/code/Markdown/JSON/XML/CSV, images (`.png`/`.jpg`/`.webp`/`.gif`/`.bmp`/`.svg`), audio (`.mp3`/`.wav`/`.ogg`/`.m4a`/`.flac`/`.aac`), video (`.mp4`/`.webm`/`.mkv`/`.3gp`), generic `.zip`, and any other binary/data file.
   - Extracts metadata automatically (PWA `manifest.json`, Cordova `config.xml`, `package.json`, HTML `<title>`, Kotlin/Java `package`, and bundled app icons).
2. **Adaptive Multi-Density Icon Generator (`app/src/main/java/com/example/engine/universal/AndroidIconGenerator.kt`):**
   - Produces valid `ic_launcher.png` & `ic_launcher_round.png` across `mdpi`..`xxxhdpi` plus adaptive XML from a user-selected image (`PickVisualMedia`), archive icon, or generated monogram icon (with pure-JVM PNG fallback for headless tests).
3. **Zero-Dependency Native Template Engine (`NativeTemplateSources.kt` & `NativeTemplateGenerator.kt`):**
   - Synthesizes complete compilable Android projects compiled through the real 11-stage pipeline (`aapt2` → `ECJ`/`K2JVMCompiler` → `D8`/`R8` → `zipalign` → `apksig` → `ArtifactVerifier`):
     - **WebView App** (JS, DOM storage, zoom, fullscreen, back-history, JS dialogs, file chooser, fullscreen video, permissions, download/external link routing, reload overlay).
     - **PDF Native Reader** (`android.graphics.pdf.PdfRenderer` with Prev/Next, page counter, Zoom +/-, Share via zero-dependency `ExportProvider`).
     - **Text / Code / Markdown / JSON Reader** (live highlight search, font zoom A-/A+, Dark/Light theme, Copy All, Share).
     - **Image / SVG Viewer** (zoom, dark/light backdrop toggle, Share via `ExportProvider`; SVG via offline WebView).
     - **Audio / Video Player** (`MediaPlayer`/`VideoView`, Play/Pause, SeekBar, live timer, Loop toggle, safe pause/release, Share).
     - **Single-File Kotlin/Java Wrapper** (preserves real `Activity`, wraps `@Composable` with Compose, or wraps `main()` inside a native Console UI with Run/Copy).
     - **Source-Only ZIP Synthesizer**, **Generic ZIP Browser**, and **Generic File Vault** (embeds file with real SHA-256, Open With, and Share via `ExportProvider`).
4. **APK / AAB / Split-Bundle Re-Signer (`app/src/main/java/com/example/engine/universal/PackageResigner.kt`):**
   - Strips old `META-INF` signature entries, aligns `.apk` entries (4B data / 16KB `.so`), re-signs with user's custom keystore or upload key (`apksig` v1+v2+v3 for APK & every split in `.apks`/`.xapk`/`.apkm`; RFC 5652 / PKCS#7 for `.aab`), and cryptographically verifies every output.
5. **Persistent Build History (`BuildHistoryStore.kt` & `HistoryScreen.kt`, `Routes.ROUTE_HISTORY`):**
   - Saves completed builds and re-signed packages to `filesDir/history/build_history.json` (max 50 entries) with Install, Share, Delete, and Clear All.
6. **App Customization Card (`UniversalConfigCard.kt`):**
   - Auto-fills App Name, Package ID, Version Name/Code; adds custom icon picker (`PickVisualMedia`), screen orientation, WebView options, and least-privilege permission chips.

### Latest Verification Results
- `UniversalInputAndTemplatesUnitTest` -> **PASSED** (all 6 test methods; **real end-to-end signed APK builds** verified with `ArtifactVerifier` + `ApkVerifier` for: Web/HTML5 ZIP, re-signed `.apk`, re-signed `.apks` split bundle, standalone `.html`, single `.java` Activity, single `.kt` `main()`, `.md` reader, `.pdf` `PdfRenderer`, `.png` viewer, `.svg` viewer, `.mp3` player, `.mp4` player, generic `.zip` browser, source-only `.zip`, and generic `.bin` vault).
- Fixed real compile bug caught by test: `PdfRenderer.RENDER_MODE_FOR_DISPLAY` → `PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY`.
- `AndroidRegexCompatUnitTest` -> **PASSED** (`5s`).
- `Zip2ApkViewModelStartupTest` -> **PASSED** (`13s`).
- `Stage8To11EndToEndRobolectricTest` (`JavaTestApp.zip`) -> **PASSED** (`23s`).
- `EncryptedApiKeyAndHindiErrorUnitTest` -> **PASSED** (`2s`).
- `:app:assembleDebug --console=plain` -> **PASSED** (`22s`, copied to `public/app-debug.apk`).

## Dependency Reliability, Auto-Repair Loop & Hindi Error UX

### 1. Dependencies & Duplicate Class Prevention
- Added `app/src/main/java/com/example/engine/gradle/DuplicateClassScanner.kt`:
  - Deduplicates byte-identical JARs (SHA-256), scans `.class` entries (ignoring `META-INF/*`, `module-info.class`, `package-info.class`, `R.class`, `R$*.class`), auto-excludes redundant `listenablefuture-1.0` when Guava provides `com/google/common/util/concurrent/ListenableFuture.class`, and reports remaining real conflicts with class and JAR names.
- Updated `app/src/main/java/com/example/engine/gradle/OfflineDependencyResolver.kt`:
  - Refuses silent downgrades in `substitutionEligibility` for BOMs and non-strict AndroidX artifacts (same-major upgrades only).
  - Replaced first-seen FIFO loop with Gradle-style highest-version-wins resolution per `group:artifact` (respecting strict pins and `familyLockedVersions`).
  - Excludes `com.google.guava:listenablefuture:1.0` when `com.google.guava:guava` is present (including removing a previously resolved `1.0`).
  - Runs `DuplicateClassScanner.scanAndFilter` before returning `InProcessDependencyBundle`.
- Updated `app/src/main/java/com/example/engine/gradle/OnlineMavenFetcher.kt`:
  - Added retry + backoff (`maxRetries = 3`, `retryBackoffMs = 250L`, HTTP 429 / 5xx) honoring `isCancelled()`.
  - Fixed `isSatisfiedLocally` so `allowBundledMajorReuse` requires `compareVersionsAsc(verDir.name, requestedVersion) >= 0` (never skips downloading a newer requested version such as `appcompat:1.7.0` when `1.6.1` is bundled).
  - Tracks `downloadedVersionByGa` so higher transitive versions are fetched instead of skipped by `visitedGa`, and skips `listenablefuture-1.0` when `guava` is present.
- Updated `app/src/main/java/com/example/engine/compiler/InProcessAndroidCompiler.kt`:
  - Runs `DuplicateClassScanner.scanAndFilter(dependencyBundle.classpathJars)` before D8/R8, writes `logs/duplicate_classes.txt`, and fails cleanly at `BuildStage.DEX_GENERATION` if real conflicts remain.
  - Confirmed `assembleApkArchive` and `LocalAabBuilder.buildUnsignedAab` already package all multidex `dexFiles: List<File>` with `minSdk.coerceAtLeast(21)` and AAR manifest/resource merging.

### 2. Encrypted Gemini API Key & Settings UI
- Added `app/src/main/java/com/example/engine/security/EncryptedApiKeyStore.kt`:
  - Encrypts user-entered Gemini API key via Android Keystore (`AES-256-GCM`, alias `zip2apk_gemini_api_key_v1`) into `filesDir/security/gemini_api_key.enc`; provides masked preview, clear, never logs plaintext, and supports key injection for JVM tests.
- Added `app/src/main/java/com/example/ui/screens/SettingsScreen.kt` and `ROUTE_SETTINGS = "settings"` in `Routes.kt`.

### 3. Auto-Repair Loop (Rule-Based First + Permission-Gated Gemini)
- Added `app/src/main/java/com/example/engine/repair/UnifiedDiffBuilder.kt` (pure-Kotlin LCS unified diff with prefix/suffix fallback).
- Added `app/src/main/java/com/example/engine/repair/RuleBasedCodeRepairer.kt`:
  - **Rule A (`CHARACTER_SHADOWING`)**: qualifies `Character.<member>` → `java.lang.Character.<member>` for JDK members without deleting project `class Character`.
  - **Rule C (`DISPLAY_VIEW_CLASH`)**: renames conflicting `display` field/local var to `displayView` (or uses `findViewById<android.view.View>(R.id.display)` when `R.id.display` exists) without touching `R.id.display`, imports, comments, or strings.
  - **Rule B (diagnostic only)**: records `UnresolvedDiagnostic` with near-match candidate symbols without deleting or faking unresolved references (e.g., `"wing"`).
  - **Rule D (`ICU_REGEX_ESCAPE`)**: fixes unescaped trailing `}` in dollar-brace regex literals inside affected files.
- Added `app/src/main/java/com/example/engine/repair/GeminiRepairClient.kt`:
  - Sends full error log + affected files only to `gemini-2.5-flash:generateContent` via `x-goog-api-key` header (never URL query, never logged).
  - Rejects path traversal, empty/deleted files, >40% shrink, and removed `fun ` declarations.
- Added `app/src/main/java/com/example/engine/repair/AutoRepairCoordinator.kt`:
  - Max 5 attempts on a **COPY** of the project; stops immediately on repeated normalized error fingerprint; produces unified diff and exports repaired ZIP.

### 4. Hindi Failure UX, Copy Log, Diff Viewer & Fixed ZIP Export
- Added `app/src/main/java/com/example/engine/build/HindiErrorFormatter.kt` (simple Hindi `reasonHindi` + `nextStepHindi`).
- Updated `BuildModels.kt`, `LocalBuildEngine.kt` (saves `filesDir/repair/last_failed_input.zip`, adds `runAutoRepair`), `Zip2ApkViewModel.kt`, `MainActivity.kt`, `HomeScreen.kt` (Settings button, Hindi failure card, **Copy Full Log**, **Auto-Repair** with permission dialog, **View Diff** dialog, **Export Fixed ZIP**), and `res/values/strings.xml`.

### Latest Verification Results (this task)
- `VersionSubstitutionRulesUnitTest` -> **PASSED** (`3s`; updated to match no-silent-downgrade requirement).
- `DependencyResolutionReliabilityUnitTest` -> **PASSED** (`2s` on re-run).
- `AutoRepairAndRealErrorsUnitTest` -> **PASSED** (`2s` on re-run).
- `EncryptedApiKeyAndHindiErrorUnitTest` -> **PASSED** (`3s`).
- `OnlineMavenFetcherUnitTest` -> **PASSED** (`4s`).
- `AndroidRegexCompatUnitTest` -> **PASSED** (`5s`; after removing raw broken regex pattern from Rule D comment).
- `Zip2ApkViewModelStartupTest` -> **PASSED** (`13s`).
- `:app:assembleDebug --console=plain` -> **PASSED** (`17s`; copied to `public/app-debug.apk`, `165M`, SHA-256 `06d3b204feb4d8e81d49bd24591e8f047ae7854d64738121f0ab5e3d88f242b5`).
- `ZIP2APK-Builder-fixed.zip` refreshed (`278M`, `unzip -tq` passed with 0 errors).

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
