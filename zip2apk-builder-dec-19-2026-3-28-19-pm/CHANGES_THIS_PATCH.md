# Patch notes

## Fixed in this update (Steps 1–5)
- **Step 1 — `trove4j` & compiler runtime dependencies:**
  - Added `implementation("org.jetbrains.intellij.deps:trove4j:1.0.20200330")` in `app/build.gradle.kts` (keeping `kotlinCompilerRaw` `isTransitive = false`).
  - Inspected `kotlin-compiler-embeddable-2.4.21.pom` (6 dependencies: `kotlin-build-tools-api:2.4.21`, `kotlin-stdlib:2.4.21`, `kotlin-script-runtime:2.4.21`, `kotlin-reflect:1.6.10`, `kotlin-daemon-embeddable:2.4.21`, `kotlinx-coroutines-core-jvm:1.8.0` -> resolved `1.10.2`) and added `writeRuntimeClasspathCoords` + `KotlinCompilerRuntimeDepsTest` to verify every POM runtime dependency is on `debugRuntimeClasspath`.
  - Bytecode inspection confirmed `gnu/trove/TObjectHashingStrategy` is referenced by `FileUtil.class` and `FileUtil$2.class` even though `trove4j` is not listed in the compiler POM.
- **Step 2 — `verifyArtCompat` Gradle task & `javax.*` ART shims:**
  - Added `verifyArtCompat` (`VerifyArtCompatTask`) and `kotlinCompilerDepJars` in `app/build.gradle.kts` to scan the patched `kotlin-compiler-embeddable-art-2.4.21.jar` plus 10 dependency jars against `android-36/android.jar` (excluding `META-INF/versions/*` and documented non-ART-executed refs: `java.lang.invoke.LambdaMetafactory`, `java.rmi.*` in `kotlin-daemon-embeddable`, `java.lang.instrument.*` in `kotlinx-coroutines-core-jvm`).
  - Added 7 `artcompat` shim files under `app/src/main/java/com/example/artcompat/` for `javax.annotation.processing.*`, `javax.lang.model.*`, `javax.script.*`, and `javax.tools.*`, and wired prefix remappings + `@Input mappingRulesVersion = "v2-javax-processing-model-script-tools"` into `PatchKotlinCompilerTask` (leaving the existing `PathUtil.class` patch untouched).
- **Step 3 — Compiler startup self-test:**
  - Added `app/src/main/java/com/example/engine/build/CompilerSelfTest.kt`, invoked in `LocalBuildEngine` Stage 4 (`TOOLCHAIN_PREPARATION`), which runs `Class.forName(name, true, classLoader)` on `K2JVMCompiler`, `KotlinCoreEnvironment`, `FileUtil`, `PathUtil`, and `CoreJarFileSystem` and fails clearly with `"Missing compiler class X (dependency Y)"` (e.g., mapping `gnu.trove.*` to `org.jetbrains.intellij.deps:trove4j`).
- **Step 4 — Version substitution & family-lock rules:**
  - Updated `OfflineDependencyResolver.kt` and `OnlineMavenFetcher.kt` to parse strict single-version pins (`[x.y.z]`) and refuse substituting them, lock tightly-coupled families (`gms-play-services-ads` for `play-services-ads{,-lite,-base,-api}`), and log a human-readable `[deps-reason]` for every allowed or refused substitution (keeping `versionSubstitutions` string format compatible with `BuildPreflight`).
  - Fixed `parsePomCompileRuntimeDeps` and `parseBomManagedVersions` to use pure-JVM `OnlineMavenFetcher.parsePomMetadata(...)` instead of `android.util.Xml.newPullParser()`.
  - After Step 5 E2E caught a regression on `sample-kotlin-app.zip`, refined `OfflineDependencyResolver.kt` to allow same-major `kotlinx-coroutines-*` upgrades (non-strict only, e.g., transitive `1.7.3` -> bundled `1.10.2`) and stop non-strict `androidx-compose-core` family locks from marking BOM-managed siblings as `isStrict = true`.
- **Step 5 — Stage 8–11 audit & E2E Robolectric tests:**
  - Audited `LocalApkSigner.kt`, `LocalSigningKeyManager.kt`, `LocalAabBuilder.kt`, `ArtifactVerifier.kt`, `ResultBundlePackager.kt`, `LocalBuildEngine.kt`, and `InProcessAndroidCompiler.kt` Stages 8–9 for ART-incompatible APIs (`java.awt`, `MethodHandles`, `ClassValue`, `javax.*`, `java.nio.file`, `ProcessBuilder`, `sun.*`), and scanned `r8-9.6.1.jar`, `apksig-9.1.1.jar`, and `ecj-3.33.0.jar` bytecode against `android-36/android.jar`.
  - Added `Stage8To11EndToEndRobolectricTest.kt` verifying end-to-end builds (Debug APK, Release APK, Release AAB) for both `JavaTestApp` (zero dependencies) and `sample-kotlin-app.zip`, including `classes.dex`, `resources.arsc`, `AndroidManifest.xml`, `apksig` v2+v3 verification, and host JDK `jarsigner -verify` on both AABs.

## Previously fixed & retained
- `PathUtil.class` / `PathUtil.NO_PATH` patch in `PatchKotlinCompilerTask` (untouched).
- Online Maven download (`OnlineMavenFetcher` + strict `MiniJsonParser` `.module` parser).
- Library manifest merger (`tools:node="remove"`/`removeAll`/`replace`, `<queries>`, `uses-sdk`, `${applicationId}`).
- On-device ViewBinding generation (`ViewBindingGenerator`).
- `google-services.json` -> `res/values/google_services_generated.xml` (`GoogleServicesJsonGenerator`).
- Debug R8 `FilterChip` toggle, low-RAM StackOverflow escalation cap, ABI filter chips, custom keystore import UI, streaming APK assembly, and two-pass streaming AAB signing.

## Verification status

### Verified by JVM unit tests
- `./gradlew :app:verifyArtCompat :app:compileDebugKotlin --console=plain` -> `BUILD SUCCESSFUL` (`Missing java.*/javax.* classes: 0` across 11 scanned jars).
- `./gradlew :app:assembleDebug --console=plain` -> `BUILD SUCCESSFUL`.
- `./gradlew :app:testDebugUnitTest --tests "com.example.KotlinCompilerRuntimeDepsTest" --console=plain` -> passed (2/2).
- `./gradlew :app:testDebugUnitTest --tests "com.example.CompilerSelfTestUnitTest" --tests "com.example.KotlinCompilerRuntimeDepsTest" --console=plain` -> passed (5/5).
- `./gradlew :app:testDebugUnitTest --tests "com.example.Stage8To11EndToEndRobolectricTest" --tests "com.example.VersionSubstitutionRulesUnitTest" --console=plain` -> `BUILD SUCCESSFUL` (`JavaTestApp` Debug APK, Release APK, Release AAB + `sample-kotlin-app.zip` Debug APK, Release APK, Release AAB; `apksig` v2+v3 verified; `jarsigner -verify` exit 0 `jar verified.`).
- Regression batches:
  - `OnlineMavenFetcherUnitTest`, `CompilerSelfTestUnitTest`, `KotlinCompilerRuntimeDepsTest`, `AuditFixesUnitTest`, `PatchFeaturesUnitTest` -> `BUILD SUCCESSFUL`.
  - `BuilderCompletenessUnitTest`, `CompilerFixesUnitTest` -> `BUILD SUCCESSFUL`.

### NOT yet verified on a real Android device
- Stage 7 (`K2JVMCompiler` + `FileUtil` + `trove4j` + newly shimmed `javax.*` classes) running on real Android ART runtime.
- Stages 8–11 (in-process D8/R8, `alignApkPureJvm`, `apksig` signing, PKCS#7 AAB signing, APK install) running on real Android ART runtime.
- Installing and launching the generated `JavaTestApp` and `sample-kotlin-app.zip` APKs on a physical phone.
- Live internet downloads of Material / Play Services / Firebase / AdMob / CameraX / Glide AARs on a physical phone.
- `bundletool` / Google Play Console validation of generated `.aab` bundles.
