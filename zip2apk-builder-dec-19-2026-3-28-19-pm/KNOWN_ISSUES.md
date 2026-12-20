# Known Issues & Honest On-Device Limits

## Verified by JVM unit tests
- **Build & packaging:** `./gradlew :app:assembleDebug --console=plain` passes (`BUILD SUCCESSFUL`).
- **`trove4j` & compiler runtime deps (Step 1):** `KotlinCompilerRuntimeDepsTest` confirms `org.jetbrains.intellij.deps:trove4j:1.0.20200330` and all 6 runtime dependencies from `kotlin-compiler-embeddable-2.4.21.pom` are present on `debugRuntimeClasspath`.
- **ART bytecode compatibility scan (Step 2):** `./gradlew :app:verifyArtCompat :app:compileDebugKotlin --console=plain` passes with `Missing java.*/javax.* classes: 0` across 11 scanned jars (excluding `META-INF/versions/*` and documented non-ART-executed refs: `LambdaMetafactory`, `java.rmi.*` in `kotlin-daemon-embeddable`, `java.lang.instrument.*` in `kotlinx-coroutines-core-jvm`). `PathUtil.class` patch remains untouched.
- **Compiler startup self-test (Step 3):** `CompilerSelfTestUnitTest` verifies all 5 key compiler classes load, and missing/blocked classes fail with `"Missing compiler class X (dependency Y)"` (including `gnu.trove.TObjectHashingStrategy` -> `trove4j`).
- **Version substitution & family locks (Step 4):** `VersionSubstitutionRulesUnitTest` verifies strict `[x.y.z]` pins are never substituted, `play-services-ads:23.6.0` family members stay aligned on one version, and `substitutionReasons` are populated. Same-major `kotlinx-coroutines-*` upgrades and non-strict `androidx-compose-core` BOM siblings remain allowed for offline Compose builds.
- **Stage 8–11 E2E Robolectric builds (Step 5):** `Stage8To11EndToEndRobolectricTest` builds both `JavaTestApp` (zero dependencies) and `sample-kotlin-app.zip` into Debug APK, Release APK, and Release AAB. All 4 APKs contain `classes.dex`, `resources.arsc`, and `AndroidManifest.xml` and pass `apksig` (`v2+v3`); both AABs pass structural verification and host JDK `jarsigner -verify` (`exit=0`, `jar verified.`).
- **Regression suites:** `AuditFixesUnitTest`, `OnlineMavenFetcherUnitTest`, `PatchFeaturesUnitTest`, `BuilderCompletenessUnitTest`, and `CompilerFixesUnitTest` all pass (`BUILD SUCCESSFUL`).

## NOT yet verified on a real Android device
- **No physical device / emulator / ADB is available in this build environment**, so none of the following have been executed on real Android ART:
  1. Stage 7 Kotlin/Java compilation on ART (verifying the `trove4j` fix, `javax.*` `artcompat` shims, and `CompilerSelfTest` in-app).
  2. Stages 8–11 on ART (in-process D8/R8, `alignApkPureJvm` fallback if `libzipalign.so` fails, `apksig` signing, `LocalAabBuilder` PKCS#7 signing, and APK installation/launch).
  3. Live online Maven downloads of real Material / Play Services / Firebase / AdMob / CameraX / Glide AARs on a phone.
  4. `bundletool` / Google Play Console validation of generated `.aab` bundles.
  5. Note on `r8-9.6.1.jar` & `ecj-3.33.0.jar` bytecode scans (not in `verifyArtCompat` scope):
     - `r8-9.6.1.jar` contains refs to `java.lang.management.ManagementFactory` (`qz0.dumpHeap`), `java.lang.ProcessHandle` (`fq2`, guarded by tracing flag), and `javax.xml.stream.*` (`rs3`, inside `resourceshrinker`, which is disabled). Never triggered in current JVM runs, but untested on real ART.
     - `ecj-3.33.0.jar` contains refs to `javax.annotation.processing.*`, `javax.lang.model.*`, and `javax.tools.*` inside its `apt`/`tool` packages (unused because `InProcessAndroidCompiler` invokes `org.eclipse.jdt.internal.compiler.batch.Main` directly).

## Still genuinely unsupported or partial on-device (even with internet)
1. **Annotation processors & codegen (#12):** KSP, kapt, and `annotationProcessor` (Room, Hilt, Dagger, Moshi codegen) cannot run inside the on-device compiler. Kotlin projects with processor dependencies stop with a clear message; Java-only projects compile with `-proc:none` (generated classes missing).
2. **ViewBinding vs other compiler plugins (#13, #14, #15):**
   - **ViewBinding IS supported on-device** via `ViewBindingGenerator` (`app/src/main/java/com/example/engine/compiler/ViewBindingGenerator.kt`), which generates Java binding classes from layout XML before compilation.
   - **Still blocked/unsupported:** DataBinding, `kotlin-parcelize`, `kotlinx.serialization`, and Navigation Safe Args require Gradle/AGP or Kotlin compiler plugins not bundled on-device.
3. **Firebase Crashlytics, Perf & Secrets plugins (#11):** `google-services.json` -> `values.xml` IS supported now, but `firebase.crashlytics`, `firebase.firebase-perf`, and `secrets-gradle-plugin` remain blocked/unsupported.
4. **Core library desugaring (#16):** D8 runs without `desugar_jdk_libs`. Java 9+ APIs (`List.of`, `String.isBlank`, `Path.of`, etc.) are detected and warned about based on `minSdk`.
5. **Product flavors, custom Gradle tasks, `buildSrc`, convention plugins (#17):** Product flavors are blocked; custom Gradle tasks are warned and skipped.
6. **AIDL, RenderScript, NDK/CMake builds (#18):** Not built on-device; prebuilt `.so` libraries placed in `jniLibs/` ARE packaged.
7. **On-device AAB signature check (#24):** `ArtifactVerifier.verifyAab` checks archive structure and presence of `META-INF/MANIFEST.MF`, `.SF`, and `.RSA`/`.EC`/`.DSA` entries rather than performing full cryptographic PKCS#7 verification on-device (host JDK `jarsigner -verify` IS run in `Stage8To11EndToEndRobolectricTest`).
8. **Builder APK size & storage (#30):** Bundled offline toolchain packs keep the builder APK large and require extra app storage once extracted (would require an external download host to shrink).
9. **32-bit Android devices & very low RAM (#31, #32):** Large Compose builds need 64-bit devices and sufficient RAM; StackOverflow escalation is capped based on `maxMemory()` to avoid crashes.
10. **Platform & compiler version pinning (#21, #22, #23):** Bundled platform is `android-36`, Compose BOM is `2024.09.00`, and Kotlin compiler is `2.4.21` (older Kotlin projects get compatibility language/API flags).
11. **Custom `files(...)` outside `libs/` (#20):** JARs/AARs inside `libs/` across all modules are picked up automatically; arbitrary paths in `files(...)` outside `libs/` are skipped.
12. **`artcompat` shim testing (#7):** Re-run `verifyArtCompat`, `PatchFeaturesUnitTest`, and `AuditFixesUnitTest` whenever bumping the Kotlin compiler version.
13. **Release R8 single pass (#27):** Release R8 runs once with `-ignorewarnings` (all warnings written to `r8_release_warnings.log`) and falls back to D8 on failure. Debug R8 can be toggled off via the **Debug R8** chip if reflection breaks a debug build (#28).
14. **Java 9+ syntax/API detection (#29):** Regex-based after stripping comments/strings; unusual syntax can still surface as an ECJ error.
