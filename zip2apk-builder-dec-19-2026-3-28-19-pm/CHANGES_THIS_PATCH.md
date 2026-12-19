# Patch notes (Compiled & Verified)

## Fixed in this update
- **#1 & #6 (`PathUtil.class` / `PathUtil.NO_PATH`):** `PatchKotlinCompilerTask` in `app/build.gradle.kts` now replaces `GETSTATIC PathUtil.NO_PATH` with `new java.io.File("<no_path>")` so the patched Kotlin compiler never depends on an internal static field across Kotlin version upgrades. Verified against the actual patched `PathUtil.class` bytecode in unit tests.
- **#2 (Builder custom configurations):** `AndroidProjectAnalyzer.extractDependencyExpressions` ignores non-standard configurations like `kotlinCompilerRaw(...)`.
- **#3 & #4 (Unbundled libraries / hybrid online cache):** On-demand `OnlineMavenFetcher` fetches missing Maven dependencies (Material Components, Firebase, Play Services, AdMob, CameraX, Glide, Retrofit, OkHttp, etc.) from Google Maven, Maven Central, and JitPack when the user enables internet and taps **Download & Continue**, caching them in `filesDir/online_m2_cache` for offline reuse. `androidx.multidex` is automatically skipped for `minSdk >= 21`.
- **#8 (Library manifest merger):** `InProcessAndroidCompiler.prepareStagedManifest` now ignores library `<uses-sdk>`, respects `tools:node="remove"` / `removeAll` and `tools:node="replace"` on root & application elements, deduplicates `<queries>` children, merges `androidx.startup.InitializationProvider` `<meta-data>`/`<property>`, substitutes `${applicationId}` / `${packageName}`, and strips `tools:*` attributes.
- **#9 (Gradle `.module` parser):** Replaced regex parsing in `OnlineMavenFetcher` with a strict pure-Kotlin RFC 8259 JSON parser (`MiniJsonParser`) that selects `androidJvm` / `java-runtime` / `java-api` variants, ignores `documentation`/`sources`/`javadoc`, and handles `available-at` redirects. Raised per-build download cap from 260 to 400 artifacts.
- **#11 (`google-services.json`):** Added `GoogleServicesJsonGenerator` to generate `res/values/google_services_generated.xml` (`project_id`, `gcm_defaultSenderId`, `google_app_id`, `google_api_key`, `google_storage_bucket`, `default_web_client_id`, `firebase_database_url`) and compile it via AAPT2 before app resources. Removed `com.google.gms.google-services` from the blocked plugin list.
- **#19 (Variant dependency configs):** Extended `AndroidProjectAnalyzer.extractDependencyExpressions` to also parse `debugImplementation`, `releaseImplementation`, `debugApi`, `releaseApi`, `debugCompileOnly`, `releaseCompileOnly`, `debugRuntimeOnly`, and `releaseRuntimeOnly`.
- **#28 (Debug R8 toggle):** Added a **Debug R8** `FilterChip` in the Build Options card so users can disable debug tree-shaking for reflection-heavy debug APKs with one tap.
- **#31 (Low-RAM StackOverflow retry):** Capped `STACK_ESCALATION_BYTES` dynamically using `Runtime.getRuntime().maxMemory()` (`>= 768 MB`: 128/256 MB, `>= 512 MB`: 128 MB, `< 512 MB`: no escalation beyond 64 MB).

## Previously fixed & retained
- Streaming APK assembly and streaming two-pass AAB signing (RSA/EC/DSA).
- `META-INF/services` merging across classpath JARs and `src/main/resources/`.
- Sub-module `libs/*.jar|*.aar`, `assets`, and `jniLibs` inclusion.
- Variant-specific `aapt2 link` when debug/release `applicationIdSuffix` differs.
- ABI filter chips (Universal / `arm64-v8a` / `armeabi-v7a` / `x86_64`) and custom keystore import UI.
- Real-time `BuildStatusState.NeedsInternet` dialog & status card + Diagnostics Maven cache stats & Clear Cache.
