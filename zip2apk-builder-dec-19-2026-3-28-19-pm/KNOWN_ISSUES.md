# Known Issues & Honest On-Device Limits

## Verified in automated builds & tests
- Full project compiles cleanly (`./gradlew :app:assembleDebug` and `compile_applet`).
- Patched `PathUtil.class` has zero references to `PathUtil.NO_PATH` and returns `<no_path>` safely when `.class` resources are absent (ART DEX runtime).
- Unit & regression tests cover: `AuditFixesUnitTest` (PathUtil bytecode, `.module` JSON parser, manifest merger `tools:node="replace"`/`remove`/`queries`/`uses-sdk`, `google-services.json` XML generation, `debugImplementation`/`releaseImplementation`), `OnlineMavenFetcherUnitTest`, `BuilderCompletenessUnitTest`, `PatchFeaturesUnitTest`, and `CompilerFixesUnitTest`.
- End-to-end Robolectric builds verify plain Kotlin APK compilation and Jetpack Compose + Material 3 compilation (Debug APK, Release APK, Release AAB).

## Still genuinely unsupported on-device (even with internet)
1. **Annotation processors & codegen (#12):** KSP, kapt, and `annotationProcessor` (Room, Hilt, Dagger, Moshi codegen) cannot run inside the on-device compiler. Kotlin projects with processor dependencies stop with a clear message; Java-only projects compile with `-proc:none` (generated classes missing).
2. **Compiler plugins (#13, #14, #15):** ViewBinding, DataBinding, `kotlin-parcelize`, `kotlinx.serialization`, and Navigation Safe Args are detected and blocked cleanly because their generated sources/bytecode require Gradle/AGP or Kotlin compiler plugins not bundled on-device.
3. **Firebase Crashlytics, Perf & Secrets plugins (#11):** `google-services.json` -> `values.xml` IS supported now, but `firebase.crashlytics`, `firebase.firebase-perf`, and `secrets-gradle-plugin` remain blocked/unsupported.
4. **Core library desugaring (#16):** D8 runs without `desugar_jdk_libs`. Java 9+ APIs (`List.of`, `String.isBlank`, `Path.of`, etc.) are detected and warned about based on `minSdk`.
5. **Product flavors, custom Gradle tasks, `buildSrc`, convention plugins (#17):** Product flavors are blocked; custom Gradle tasks are warned and skipped.
6. **AIDL, RenderScript, NDK/CMake builds (#18):** Not built on-device; prebuilt `.so` libraries placed in `jniLibs/` ARE packaged.
7. **AAB verification (#24):** Release AABs are generated and structurally/PKCS#7 verified locally, but have not been validated with Google `bundletool` or Play Console upload.
8. **Builder APK size & storage (#30):** Bundled offline toolchain packs keep the builder APK ~164 MB and require extra app storage once extracted (would require an external download host to shrink).
9. **32-bit Android devices & very low RAM (#31, #32):** Large Compose builds need 64-bit devices and sufficient RAM; StackOverflow escalation is now capped based on `maxMemory()` to avoid crashes.
10. **Platform & compiler version pinning (#21, #22, #23):** Bundled platform is `android-36`, Compose BOM is `2024.09.00`, and Kotlin compiler is `2.4.21` (older Kotlin projects get compatibility language/API flags).
11. **Device-specific testing (#10):** Downloading real Material/Play Services/Firebase/CameraX/Glide AARs over live internet and installing built APKs must still be smoke-tested on a physical Android phone.
12. **Custom `files(...)` outside `libs/` (#20):** JARs/AARs inside `libs/` across all modules are picked up automatically; arbitrary paths in `files(...)` outside `libs/` are skipped.
13. **`artcompat` shim testing (#7):** Re-verify `PatchFeaturesUnitTest` and `AuditFixesUnitTest` whenever bumping the Kotlin compiler version.
14. **Release R8 single pass (#27):** Release R8 runs once with `-ignorewarnings` (all warnings written to `r8_release_warnings.log`) and falls back to D8 on failure. Debug R8 can now be toggled off via the **Debug R8** chip if reflection breaks a debug build (#28).
15. **Java 9+ syntax/API detection (#29):** Regex-based after stripping comments/strings; unusual syntax can still surface as an ECJ error.
