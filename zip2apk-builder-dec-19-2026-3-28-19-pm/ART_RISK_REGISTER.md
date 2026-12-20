# ART Risk Register (ZIP2APK Builder)

Target platform: Android ART (`android-36/android.jar`, app `minSdk = 26`, `targetSdk = 36`).
Simulated verification uses `ArtSimClassLoader` (`app/src/test/java/com/example/ArtSimClassLoader.kt`) on JVM 21.
**Honest scope note:** Everything below is verified by static bytecode scan (`verifyArtCompat`) and/or JVM ART-simulation (`ArtSimToolchainTest`). **Real-phone ART verification is NOT possible inside this container.**

## 1. Remapped & Shimmed Packages / Classes (`ArtPatchTask` -> `com.example.artcompat.*`)

Applied to both `kotlin-compiler-embeddable-art-2.4.21.jar` and `ecj-art-3.33.0.jar` (`mappingRulesVersion = "v3-ecj-sourceversion-filescompat"`):

| Original JDK Class / Prefix | Disposition | Shim Location | Evidence / Test |
|---|---|---|---|
| `javax.lang.model.*` (incl. `SourceVersion`, `ElementKind`, `TypeKind`, `ModuleElement`, `RecordComponentElement`, `TypeVisitor`, `ElementVisitor`, `AnnotationValueVisitor`, etc.) | **REMAPPED + SHIMMED** | `com.example.artcompat.lang.model.*` | Fixes E1 (`FileSystem.<clinit>` -> `SourceVersion.valueOf("RELEASE_12")`); `verifyArtCompat` 0 missing; `EcjArtCompatUnitTest`; `ArtSimToolchainTest.ecjCompilesClassLambdaAndRConstantInArtSim` |
| `javax.annotation.processing.*` (incl. `FilerException`) | **REMAPPED + SHIMMED** | `com.example.artcompat.annotation.processing.*` | `verifyArtCompat` 0 missing; ECJ runs with `-proc:none` and APT classes blocked (`ArtSimToolchainTest.ecjCompilesClassLambdaAndRConstantInArtSim`) |
| `javax.tools.*` (incl. `Diagnostic`, `FileObject`, `JavaCompiler`, `SimpleJavaFileObject`, `ForwardingJavaFileObject`, `StandardLocation`) | **REMAPPED + SHIMMED** | `com.example.artcompat.tools.*` | `verifyArtCompat` 0 missing; `@JvmField` prevents `CONFLICTING_JVM_DECLARATIONS` with `getKind()` |
| `java.nio.file.Files.readString(Path)` (direct member call in ECJ `AbstractCommentParser`) | **REMAPPED + SHIMMED** | `com.example.artcompat.nio.FilesCompat.readString(Path)` | Bytecode check confirms `AbstractCommentParser.class` calls `FilesCompat` (`java/nio/file/Files` absent) |
| `java.beans.Introspector` | **REMAPPED + SHIMMED** | `com.example.artcompat.beans.Introspector` | `verifyArtCompat` 0 missing; `ArtSimToolchainTest.kotlinAndComposePluginCompileInArtSim` |
| `java.lang.ClassValue` | **REMAPPED + SHIMMED** | `com.example.artcompat.lang.ClassValue` | `verifyArtCompat` 0 missing; `ArtSimToolchainTest.kotlinAndComposePluginCompileInArtSim` |
| `java.lang.management.*` | **REMAPPED + SHIMMED** | `com.example.artcompat.management.*` | Applied in `kotlin-compiler-embeddable-art` & `ecj-art`; `verifyArtCompat` 0 missing |
| `javax.management.*` | **REMAPPED + SHIMMED** | `com.example.artcompat.jmx.*` | Applied in `kotlin-compiler-embeddable-art` & `ecj-art`; `verifyArtCompat` 0 missing |
| `java.awt.*`, `javax.swing.*` | **REMAPPED + SHIMMED** | `com.example.artcompat.awt.*`, `swing.*` | Applied in `kotlin-compiler-embeddable-art` & `ecj-art`; `verifyArtCompat` 0 missing |
| `javax.xml.stream.*` | **REMAPPED + SHIMMED** | `com.example.artcompat.xml.stream.*` | Applied in `kotlin-compiler-embeddable-art` & `ecj-art`; `verifyArtCompat` 0 missing |
| `javax.script.*` | **REMAPPED + SHIMMED** | `com.example.artcompat.script.*` | Applied in `kotlin-compiler-embeddable-art` & `ecj-art`; `verifyArtCompat` 0 missing |
| `org.jetbrains.kotlin.utils.PathUtil.getResourcePathForClass` | **BYTECODE-PATCHED** | `ArtPatchTask` (`applyPathUtilPatch = true`) | Returns `<no_path>` when `PathManager.getResourceRoot` returns null on DEX/ART; `CompilerSelfTestUnitTest` |

## 2. Explicit `verifyArtCompat` Exclusions (Unremapped Dependency Jars)

Every exclusion below is exact (except `java/rmi/` for the unused out-of-process daemon jar). No blanket exclusions exist for `ecj-art` or `kotlin-compiler-embeddable-art`.

| Missing Class / Prefix | Referencing Jar & Class | Disposition | Reason & Proof |
|---|---|---|---|
| `java.lang.invoke.LambdaMetafactory` | All Java 8+ jars (`ecj-art`, `kotlin-compiler-art`, `r8`, `apksig`) | **D8-DESUGARED** (+ compile stub for ECJ) | D8 desugars `invokedynamic` lambdas when building the app APK; ECJ receives `ensureLambdaStubsDir()` on `-bootclasspath`. Allowed in `ArtSimClassLoader.D8_DESUGARED_BOOTSTRAP_CLASSES`; passed all 5 `ArtSimToolchainTest` cases. |
| `java.lang.invoke.StringConcatFactory` | `r8-9.6.1.jar` | **D8-DESUGARED** | D8 desugars `invokedynamic` string concat when building the app APK. Allowed in `ArtSimClassLoader.D8_DESUGARED_BOOTSTRAP_CLASSES`; passed `ArtSimToolchainTest` D8 & R8. |
| `java.lang.ProcessHandle`, `java.lang.ProcessHandle$Info` | `r8-9.6.1.jar` (`internal/fq2`) | **UNREACHABLE-PROVEN** (ArtSim) | Tracing helper only; guarded by diagnostic flag. Not hit in `ArtSimToolchainTest.d8MinSdk26And24RunInArtSim` or `r8ReleaseShrinkWithIgnoreWarningsRunsInArtSim` (`blocked=[]`). |
| `java.lang.management.ManagementFactory`, `javax.management.MBeanServer`, `javax.management.MBeanServerConnection` | `r8-9.6.1.jar` (`internal/qz0`) | **UNREACHABLE-PROVEN** (ArtSim) | Debug `dumpHeap` utility only. Not hit in `ArtSimToolchainTest.d8MinSdk26And24RunInArtSim` or `r8ReleaseShrinkWithIgnoreWarningsRunsInArtSim` (`blocked=[]`). |
| `javax.xml.stream.{Location,XMLInputFactory,XMLStreamException,XMLStreamReader}` | `r8-9.6.1.jar` (`resourceshrinker/rs3`) | **UNREACHABLE-PROVEN** (ArtSim) | Resource shrinking is not enabled in on-device R8 runs. Not hit in `ArtSimToolchainTest.r8ReleaseShrinkWithIgnoreWarningsRunsInArtSim` (`blocked=[]`). |
| `java.lang.instrument.{ClassFileTransformer,Instrumentation}` | `kotlinx-coroutines-core-jvm-1.10.2.jar` (`AgentPremain`) | **UNREACHABLE-PROVEN** (ArtSim) | JVM `-javaagent` hook only; never loaded on Android ART or `ArtSimToolchainTest.kotlinAndComposePluginCompileInArtSim`. |
| `java.lang.management.{RuntimeMXBean,ThreadMXBean}` | `kotlin-daemon-embeddable-2.4.21.jar` | **UNREACHABLE-PROVEN** (ArtSim) | Out-of-process daemon profiling only; builder invokes `K2JVMCompiler` in-process. Not hit in `ArtSimToolchainTest.kotlinAndComposePluginCompileInArtSim`. |
| `java.rmi.*` (prefix) | `kotlin-daemon-embeddable-2.4.21.jar` | **UNREACHABLE-PROVEN** (ArtSim) | Out-of-process RMI daemon protocol; never invoked in-process. Not hit in `ArtSimToolchainTest.kotlinAndComposePluginCompileInArtSim`. |

## 3. Runtime Observations from `ArtSimClassLoader`

| Observed Class / Pattern | Tool | Disposition | Details |
|---|---|---|---|
| `sun.misc.Unsafe` | `kotlin-compiler-embeddable-art-2.4.21.jar` (`ReflectionUtil.<clinit>`) | **ART-HIDDEN (allowed)** | Not in public `android-36/android.jar` stub, but present in Android ART's libcore bootclasspath (and proven runnable on phone by E2). Allowed explicitly in `ArtSimClassLoader.ART_RUNTIME_HIDDEN_CLASSES`. **Must still re-verify on real phone via Step 3 smoke test.** |
| `java.util.Map.Entry` (dot instead of `$`) | `K2JVMCompiler` (observed in stdout, exit=OK) | **BENIGN LOOKUP** | `java.util.Map$Entry` IS in `android-36/android.jar`; Kotlin reflection lookup probes dot-name harmlessly and continues (`exit=OK`). |
| `org.eclipse.jdt.internal.compiler.apt.*` / `BatchAnnotationProcessorManager` | `ecj-art-3.33.0.jar` | **UNREACHABLE-PROVEN** | Blocked actively in `ArtSimClassLoader(blockAptClasses = true)` and `EcjArtCompatUnitTest`; with `-proc:none`, ECJ never loads APT classes. |

## 4. Residual Risks Requiring Real-Phone Verification

1. **Java 9 `ByteBuffer`/`CharBuffer` covariant overrides (API 26–27)**: Bytecode scan found 1 class in `ecj-art` (`org/eclipse/jdt/internal/compiler/tool/Util.class`) and 28 classes in `kotlin-compiler-embeddable-art` referencing `()Ljava/nio/ByteBuffer;` or `(I)Ljava/nio/ByteBuffer;`. Android API 28+ supports these in libcore; **API 26–27 devices may throw `NoSuchMethodError`** unless tested or `minSdk` raised / bytecode rewritten.
2. **Real-device memory limits (`OutOfMemoryError`)**: JVM tests run with `-Xmx2g`; phones vary widely (even with `android:largeHeap="true"`).
3. **`sun.misc.Unsafe` OEM/ART variance**: While present in standard Android ART libcore, must confirm via in-app Diagnostics smoke test on target Android versions (API 26–36).
4. **ECJ `.properties` / `.rsc` loading via ART `BaseDexClassLoader`**: Verified all 93/93 resources exist inside `app-debug.apk` (`verifyArtCompat` + unzip check). Runtime retrieval on ART still needs real-phone verification.
5. **Not verified on a real phone**: No emulator or ADB exists in this build container.
