# Known Issues & Honest On-Device Limits

## FIXED (needs re-test on real phone): Android 15 launch crash (`PatternSyntaxException`)
- Root cause found via `ZIP2APK Log` crash report: `OnlineMavenFetcher.kt:53` had unescaped trailing `}` in `Regex("""\$\{([^}]+)}""")`.
- Fixed to `Regex("""\$\{([^}]+)\}""")` and made startup regex constants `by lazy` in `OnlineMavenFetcher.kt` and `InProcessAndroidCompiler.kt`.
- JVM tests `java.util.regex` use karte hain, Android ICU alag hai. Isliye regex syntax ka guard test (`AndroidRegexCompatUnitTest`) rakha gaya hai. Ye real-device verification ka replacement NAHI hai.
- Next step: **NOT verified on a real phone** yet — install the newly built APK and confirm the app opens cleanly on Android 15.

## Verified by JVM tests (ART-sim & Robolectric SDK 36)
- **Debug APK assembly:** `./gradlew :app:assembleDebug --console=plain` passes (`app/build/outputs/apk/debug/app-debug.apk`, `165M`).
- **ART bytecode compatibility scan (`verifyArtCompat`):** `./gradlew :app:verifyArtCompat --rerun --console=plain` passes (`EXIT=0`, `Scanned jars (14)`, `Missing java.*/javax.* classes: 0`). Both `kotlin-compiler-embeddable-art-2.4.21.jar` and `ecj-art-3.33.0.jar` are patched via `ArtPatchTask` (`mappingRulesVersion = "v3-ecj-sourceversion-filescompat"`). All exact documented exclusions are tracked in `ART_RISK_REGISTER.md`.
- **ECJ ART-safe unit check (`EcjArtCompatUnitTest`):** 1/1 passed (`1.323s`). Verifies ECJ loads `com.example.artcompat.lang.model.SourceVersion`, compiles with `-proc:none` and APT classes blocked, and uses `ensureLambdaStubsDir()`. All 93/93 ECJ `.properties`/`.rsc` resources exist inside `app-debug.apk`, and raw `ecj` is absent from `debugRuntimeClasspath`.
- **`ArtSimClassLoader` toolchain simulation (`ArtSimToolchainTest`):** 5/5 passed (`15.796s`). Covers ECJ + lambda + `R` constant (APT blocked), Kotlin + Compose compiler plugin, D8 minSdk 26/24, R8 release shrink (`-ignorewarnings`), and apksig sign+verify.
- **In-app Diagnostics smoke test runner (`ToolchainSmokeTestRunnerUnitTest`):** 2/2 passed (`8.872s`). Covers ECJ + lambda, `K2JVMCompiler`, D8 minSdk 26, apksig sign+verify, device info, and shareable report generation.
- **Compiler startup self-test (`CompilerSelfTestUnitTest`):** Passed (`EXIT=0`). Verifies 12 required classes (5 Kotlin, 4 ECJ, 2 D8/R8, 1 apksig) and clean missing-class vs init-failure diagnostics.
- **`trove4j` & compiler runtime dependencies (`KotlinCompilerRuntimeDepsTest`):** Passed (`EXIT=0`). Confirms `org.jetbrains.intellij.deps:trove4j:1.0.20200330` and all POM runtime deps are on `debugRuntimeClasspath`.
- **Step 5 Maven `${...}` guard, builder self-source block & Inspector (`Step5MavenAndSelfSourceUnitTest`):** 2/2 passed (`7.47s`).
- **Step 6 compile error diagnostics (`CompileErrorReportFormatterUnitTest`):** 3/3 passed (`0.111s`).
- **Step 7 heartbeat, OOM message & log deduplication (`Step7HeartbeatAndLogDedupeUnitTest`):** 3/3 passed (`0.338s`).
- **Step 8 end-to-end sample builds (`Stage8To11EndToEndRobolectricTest`):**
  - `JavaTestApp.zip` (Java-only, 2 activities, `assets/hello.txt`, `res/raw/tips.txt`): PASS (`25.568s`), Debug/Release APK `v2+v3`, AAB `jarsigner_exit=0`.
  - `QuickCalcBasic.zip` (plain Kotlin + XML layout): PASS (`33.414s`), Debug/Release APK `v2+v3`, AAB `jarsigner_exit=0`.
  - `TaskFlowCompose.zip` (Compose + Material3 `@Composable`): PASS (`308.412s`), Debug APK `7758244 B` (`dexCount=2`), Release APK `1270122 B` (`dexCount=1`, R8 shrunk), Release AAB `962499 B`, `androidx/compose/material3` verified in DEX, `v2+v3`, `jarsigner_exit=0`.
  - `AppCompatVbDemo.zip` (AppCompat + XML + `viewBinding = true`): PASS (`129.587s`), `ActivityMainBinding` verified in DEX, `v2+v3`, `jarsigner_exit=0`.
  - `sample-kotlin-app.zip`: retained in suite (passed previously in Step 5; not re-run in Step 8 to avoid repeating another 5-minute Material3 R8 pass after `TaskFlowCompose.zip`).

## NOT verified on a real phone (no emulator / ADB in this build environment)
1. **Stage 7 on real Android ART:** `K2JVMCompiler`, `trove4j`, `ecj-art-3.33.0.jar`, `FilesCompat.readString`, and all `com.example.artcompat.*` shims have NOT been executed on a physical phone.
2. **In-app Diagnostics Smoke Test button:** Run it on your real phone first to capture API level, ABIs, `maxMemory()`, `FLAG_LARGE_HEAP`, and per-tool PASS/FAIL.
3. **ECJ `.properties` / `.rsc` loading via ART `BaseDexClassLoader`:** Confirmed bundled (93/93) inside `app-debug.apk`, not yet exercised on real ART.
4. **Java 9 `ByteBuffer`/`CharBuffer` covariant overrides on Android API 26–27:** Static bytecode scan found `1` class in `ecj-art` (`org/eclipse/jdt/internal/compiler/tool/Util.class`) and `28` classes in `kotlin-compiler-embeddable-art`. Android API 28+ libcore supports these; **API 26–27 devices may throw `NoSuchMethodError`**.
5. **`sun.misc.Unsafe` OEM/ART variance:** Explicitly allowed in `ArtSimClassLoader.ART_RUNTIME_HIDDEN_CLASSES` (present on standard Android ART libcore, used by `ReflectionUtil.<clinit>`), must confirm across target Android versions.
6. **Large Compose project OOM / speed / thermal behavior on phone:** JVM tests ran with desktop CPU/RAM; `TaskFlowCompose` R8 took ~5 minutes even on the container CPU. Large multi-module Compose apps may hit `OutOfMemoryError` on low-RAM phones even with `android:largeHeap="true"`.
7. **Stages 8–11 on real ART + APK install/launch:** In-process D8/R8, `alignApkPureJvm`, `apksig`, PKCS#7 AAB signing, and installing/launching generated APKs (`JavaTestApp`, `QuickCalcBasic`, `TaskFlowCompose`, `AppCompatVbDemo`) have NOT been tested on a real device.
8. **Live online Maven downloads on a phone:** Fetching real AARs/JARs over mobile network has not been run on-device.
9. **Google `bundletool` / Play Console validation:** Generated `.aab` bundles are checked structurally on-device and via host JDK `jarsigner -verify` in tests, NOT validated by `bundletool` or Play Console.

## Permanent limits (OUT-OF-SCOPE — not claimed as supported)
1. **Annotation processors & codegen:** KSP, kapt, and `annotationProcessor` (Room, Hilt, Dagger, Moshi codegen) cannot run on-device. Projects requiring them stop with a clear message (Java runs with `-proc:none`).
2. **DataBinding & compiler plugins:** DataBinding, `kotlin-parcelize`, `kotlinx.serialization` compiler plugin, and Navigation Safe Args are unsupported and blocked cleanly. *(ViewBinding IS supported on-device via `ViewBindingGenerator` without needing KSP/kapt.)*
3. **Firebase Crashlytics, Performance & Secrets Gradle plugins:** Unsupported (`google-services.json` -> `values.xml` IS supported).
4. **Core library desugaring:** D8 runs without `desugar_jdk_libs`.
5. **Product flavors, `buildSrc`, convention plugins & custom Gradle tasks:** Product flavors are blocked; custom tasks are warned and skipped.
6. **NDK / CMake / AIDL / RenderScript:** Not compiled on-device (prebuilt `.so` files in `jniLibs/` ARE packaged).
7. **Google `bundletool` / Play Console validation:** Out of scope on-device.
8. **Builder's own source code:** Blocked cleanly in Stage 3 (`BUILDER_SELF_SOURCE`) — build ZIP2APK Builder itself in Android Studio or GitHub Actions.
9. **Builder APK size & storage:** Offline toolchain packs keep `app-debug.apk` large (`165M`) and require extra device storage after extraction.
10. **Pinned toolchain versions:** Bundled platform `android-36`, Compose BOM `2024.09.00`, Kotlin compiler `2.4.21`.
11. **Single-pass Release R8:** Runs once with `-ignorewarnings` (`r8_release_warnings.log`) and falls back to D8 on failure; Debug R8 can be toggled off via the **Debug R8** chip if reflection breaks a debug build.
12. **On-device AAB signature verification:** Checks structure and `META-INF` signature entries rather than full cryptographic PKCS#7 verification on-device (host JDK `jarsigner -verify` runs in Robolectric tests).
