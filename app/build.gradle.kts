import org.gradle.api.DefaultTask
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.TaskAction
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Label
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes
import org.objectweb.asm.commons.ClassRemapper
import org.objectweb.asm.commons.Remapper
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

plugins {
  alias(libs.plugins.android.application)
  alias(libs.plugins.kotlin.compose)
  alias(libs.plugins.google.devtools.ksp)
}

abstract class ArtPatchTask : DefaultTask() {
  @get:InputFiles
  abstract val inputJars: ConfigurableFileCollection

  @get:org.gradle.api.tasks.Input
  abstract val mappingRulesVersion: org.gradle.api.provider.Property<String>

  @get:org.gradle.api.tasks.Input
  abstract val applyPathUtilPatch: org.gradle.api.provider.Property<Boolean>

  @get:OutputFile
  abstract val outputJar: RegularFileProperty

  @TaskAction
  fun patch() {
    val srcJar = inputJars.singleFile
    val dstJar = outputJar.get().asFile
    dstJar.parentFile?.mkdirs()

    val prefixMap = listOf(
      "java/lang/management/" to "com/example/artcompat/management/",
      "javax/management/" to "com/example/artcompat/jmx/",
      "javax/swing/" to "com/example/artcompat/swing/",
      "java/awt/" to "com/example/artcompat/awt/",
      "javax/xml/stream/" to "com/example/artcompat/xml/stream/",
      "javax/annotation/processing/" to "com/example/artcompat/annotation/processing/",
      "javax/lang/model/" to "com/example/artcompat/lang/model/",
      "javax/script/" to "com/example/artcompat/script/",
      "javax/tools/" to "com/example/artcompat/tools/"
    )
    val exactMap = mapOf(
      "java/beans/Introspector" to "com/example/artcompat/beans/Introspector",
      "java/lang/ClassValue" to "com/example/artcompat/lang/ClassValue"
    )
    val remapper = object : Remapper(Opcodes.ASM9) {
      override fun map(internalName: String): String {
        exactMap[internalName]?.let { return it }
        for ((from, to) in prefixMap) {
          if (internalName.startsWith(from)) {
            return to + internalName.substring(from.length)
          }
        }
        return internalName
      }
    }

    val bufferSubtypes = setOf(
      "java/nio/ByteBuffer",
      "java/nio/CharBuffer",
      "java/nio/IntBuffer",
      "java/nio/LongBuffer",
      "java/nio/ShortBuffer",
      "java/nio/FloatBuffer",
      "java/nio/DoubleBuffer",
      "java/nio/MappedByteBuffer"
    )
    val bufferCovariantMethods = setOf("position", "limit", "mark", "reset", "clear", "flip", "rewind")

    val doPathUtil = applyPathUtilPatch.get()
    var patchedPathUtil = false
    val seenEntries = HashSet<String>()
    ZipFile(srcJar).use { zf ->
      ZipOutputStream(FileOutputStream(dstJar)).use { zos ->
        val entries = zf.entries()
        while (entries.hasMoreElements()) {
          val entry = entries.nextElement()
          if (entry.isDirectory || !seenEntries.add(entry.name)) continue
          if (entry.name.startsWith("META-INF/") &&
            (entry.name.endsWith(".SF") || entry.name.endsWith(".DSA") || entry.name.endsWith(".RSA"))
          ) {
            continue
          }
          val rawBytes = zf.getInputStream(entry).use { it.readBytes() }
          val outBytes = if (entry.name.endsWith(".class") && entry.name != "module-info.class") {
            val cr = ClassReader(rawBytes)
            if (doPathUtil && entry.name == "org/jetbrains/kotlin/utils/PathUtil.class") {
              val cw = object : ClassWriter(ClassWriter.COMPUTE_MAXS or ClassWriter.COMPUTE_FRAMES) {
                override fun getCommonSuperClass(type1: String, type2: String): String = "java/lang/Object"
              }
              val pathUtilVisitor = object : ClassVisitor(Opcodes.ASM9, cw) {
                override fun visitMethod(
                  access: Int,
                  name: String,
                  descriptor: String,
                  signature: String?,
                  exceptions: Array<out String>?
                ): MethodVisitor? {
                  if (name == "getResourcePathForClass" && descriptor == "(Ljava/lang/Class;)Ljava/io/File;") {
                    val mv = super.visitMethod(access, name, descriptor, signature, exceptions)
                    if (mv != null) {
                      mv.visitCode()
                      val hasClass = Label()
                      val hasRoot = Label()

                      // if (aClass == null) return new File("<no_path>");
                      mv.visitVarInsn(Opcodes.ALOAD, 0)
                      mv.visitJumpInsn(Opcodes.IFNONNULL, hasClass)
                      mv.visitTypeInsn(Opcodes.NEW, "java/io/File")
                      mv.visitInsn(Opcodes.DUP)
                      mv.visitLdcInsn("<no_path>")
                      mv.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/io/File", "<init>", "(Ljava/lang/String;)V", false)
                      mv.visitInsn(Opcodes.ARETURN)

                      // String path = "/" + aClass.getName().replace('.', '/') + ".class";
                      mv.visitLabel(hasClass)
                      mv.visitTypeInsn(Opcodes.NEW, "java/lang/StringBuilder")
                      mv.visitInsn(Opcodes.DUP)
                      mv.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/StringBuilder", "<init>", "()V", false)
                      mv.visitLdcInsn("/")
                      mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/StringBuilder", "append", "(Ljava/lang/String;)Ljava/lang/StringBuilder;", false)
                      mv.visitVarInsn(Opcodes.ALOAD, 0)
                      mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/Class", "getName", "()Ljava/lang/String;", false)
                      mv.visitIntInsn(Opcodes.BIPUSH, '.'.code)
                      mv.visitIntInsn(Opcodes.BIPUSH, '/'.code)
                      mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/String", "replace", "(CC)Ljava/lang/String;", false)
                      mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/StringBuilder", "append", "(Ljava/lang/String;)Ljava/lang/StringBuilder;", false)
                      mv.visitLdcInsn(".class")
                      mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/StringBuilder", "append", "(Ljava/lang/String;)Ljava/lang/StringBuilder;", false)
                      mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/StringBuilder", "toString", "()Ljava/lang/String;", false)
                      mv.visitVarInsn(Opcodes.ASTORE, 1)

                      // String root = PathManager.getResourceRoot(aClass, path);
                      mv.visitVarInsn(Opcodes.ALOAD, 0)
                      mv.visitVarInsn(Opcodes.ALOAD, 1)
                      mv.visitMethodInsn(
                        Opcodes.INVOKESTATIC,
                        "org/jetbrains/kotlin/com/intellij/openapi/application/PathManager",
                        "getResourceRoot",
                        "(Ljava/lang/Class;Ljava/lang/String;)Ljava/lang/String;",
                        false
                      )
                      mv.visitVarInsn(Opcodes.ASTORE, 2)

                      // if (root == null) return new File("<no_path>"); (ART APKs have DEX, no .class resources)
                      mv.visitVarInsn(Opcodes.ALOAD, 2)
                      mv.visitJumpInsn(Opcodes.IFNONNULL, hasRoot)
                      mv.visitTypeInsn(Opcodes.NEW, "java/io/File")
                      mv.visitInsn(Opcodes.DUP)
                      mv.visitLdcInsn("<no_path>")
                      mv.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/io/File", "<init>", "(Ljava/lang/String;)V", false)
                      mv.visitInsn(Opcodes.ARETURN)

                      // return new File(root).getAbsoluteFile();
                      mv.visitLabel(hasRoot)
                      mv.visitTypeInsn(Opcodes.NEW, "java/io/File")
                      mv.visitInsn(Opcodes.DUP)
                      mv.visitVarInsn(Opcodes.ALOAD, 2)
                      mv.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/io/File", "<init>", "(Ljava/lang/String;)V", false)
                      mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/io/File", "getAbsoluteFile", "()Ljava/io/File;", false)
                      mv.visitInsn(Opcodes.ARETURN)

                      mv.visitMaxs(0, 0)
                      mv.visitEnd()
                      patchedPathUtil = true
                    }
                    return null
                  }
                  return super.visitMethod(access, name, descriptor, signature, exceptions)
                }
              }
              cr.accept(ClassRemapper(pathUtilVisitor, remapper), ClassReader.EXPAND_FRAMES)
              cw.toByteArray()
            } else {
              val cw = ClassWriter(0)
              val methodRewriteVisitor = object : ClassVisitor(Opcodes.ASM9, cw) {
                override fun visitMethod(
                  access: Int,
                  name: String,
                  descriptor: String,
                  signature: String?,
                  exceptions: Array<out String>?
                ): MethodVisitor? {
                  val base = super.visitMethod(access, name, descriptor, signature, exceptions) ?: return null
                  return object : MethodVisitor(Opcodes.ASM9, base) {
                    override fun visitMethodInsn(
                      opcode: Int,
                      owner: String,
                      mName: String,
                      mDesc: String,
                      isInterface: Boolean
                    ) {
                      if (opcode == Opcodes.INVOKESTATIC &&
                        owner == "java/nio/file/Files" &&
                        mName == "readString" &&
                        mDesc == "(Ljava/nio/file/Path;)Ljava/lang/String;"
                      ) {
                        super.visitMethodInsn(
                          Opcodes.INVOKESTATIC,
                          "com/example/artcompat/nio/FilesCompat",
                          "readString",
                          "(Ljava/nio/file/Path;)Ljava/lang/String;",
                          false
                        )
                      } else if (opcode == Opcodes.INVOKEVIRTUAL &&
                        owner in bufferSubtypes &&
                        mName in bufferCovariantMethods &&
                        mDesc.endsWith(")L$owner;")
                      ) {
                        val bufferDesc = mDesc.substringBefore(")") + ")Ljava/nio/Buffer;"
                        super.visitMethodInsn(
                          Opcodes.INVOKEVIRTUAL,
                          "java/nio/Buffer",
                          mName,
                          bufferDesc,
                          false
                        )
                        super.visitTypeInsn(Opcodes.CHECKCAST, owner)
                      } else {
                        super.visitMethodInsn(opcode, owner, mName, mDesc, isInterface)
                      }
                    }
                  }
                }
              }
              cr.accept(ClassRemapper(methodRewriteVisitor, remapper), 0)
              cw.toByteArray()
            }
          } else {
            rawBytes
          }
          zos.putNextEntry(ZipEntry(entry.name))
          zos.write(outBytes)
          zos.closeEntry()
        }
      }
    }
    if (doPathUtil) {
      check(patchedPathUtil) {
        "ArtPatchTask failed to patch org/jetbrains/kotlin/utils/PathUtil.getResourcePathForClass(Ljava/lang/Class;)Ljava/io/File;"
      }
    }
  }
}

val kotlinCompilerRaw: Configuration by configurations.creating {
  isCanBeConsumed = false
  isCanBeResolved = true
  isTransitive = false
}

val kotlinCompilerPom: Configuration by configurations.creating {
  isCanBeConsumed = false
  isCanBeResolved = true
  isTransitive = false
}

val kotlinCompilerDepJars: Configuration by configurations.creating {
  isCanBeConsumed = false
  isCanBeResolved = true
  isTransitive = true
}

val ecjRaw: Configuration by configurations.creating {
  isCanBeConsumed = false
  isCanBeResolved = true
  isTransitive = false
}

val patchedKotlinCompilerJar = layout.buildDirectory.file("art_compat/kotlin-compiler-embeddable-art-2.4.21.jar")
val patchKotlinCompilerForArt by tasks.registering(ArtPatchTask::class) {
  inputJars.from(kotlinCompilerRaw)
  mappingRulesVersion.set("v4-buffer-covariant-compat")
  applyPathUtilPatch.set(true)
  outputJar.set(patchedKotlinCompilerJar)
}

val patchedEcjJar = layout.buildDirectory.file("art_compat/ecj-art-3.33.0.jar")
val patchEcjForArt by tasks.registering(ArtPatchTask::class) {
  inputJars.from(ecjRaw)
  mappingRulesVersion.set("v4-buffer-covariant-compat")
  applyPathUtilPatch.set(false)
  outputJar.set(patchedEcjJar)
}

abstract class VerifyArtCompatTask : DefaultTask() {
  @get:InputFiles
  abstract val jarsToScan: ConfigurableFileCollection

  @get:InputFiles
  abstract val androidJarFile: ConfigurableFileCollection

  @get:OutputFile
  abstract val reportFile: RegularFileProperty

  @get:org.gradle.api.tasks.Input
  abstract val excludedExact: org.gradle.api.provider.ListProperty<String>

  @get:org.gradle.api.tasks.Input
  abstract val excludedPrefixes: org.gradle.api.provider.ListProperty<String>

  @TaskAction
  fun verify() {
    val androidJar = androidJarFile.singleFile
    check(androidJar.isFile) { "android.jar not found at ${androidJar.absolutePath}" }

    val availableInAndroid = HashSet<String>(16384)
    ZipFile(androidJar).use { zf ->
      val entries = zf.entries()
      while (entries.hasMoreElements()) {
        val name = entries.nextElement().name
        if (name.endsWith(".class")) {
          availableInAndroid.add(name.removeSuffix(".class"))
        }
      }
    }

    val excludedExactSet = excludedExact.get().toSet()
    val excludedPrefixList = excludedPrefixes.get()
    fun isExcluded(internalName: String): Boolean {
      if (internalName in excludedExactSet) return true
      return excludedPrefixList.any { internalName.startsWith(it) }
    }

    val missingRefs = sortedMapOf<String, LinkedHashSet<String>>()
    val descRegex = Regex("""L((?:java|javax)/[A-Za-z0-9_$/]+);""")
    var skippedMultiRelease = 0

    fun scanConstantPool(bytes: ByteArray): Set<String> {
      val refs = HashSet<String>()
      if (bytes.size < 10) return refs
      if ((bytes[0].toInt() and 0xFF) != 0xCA || (bytes[1].toInt() and 0xFF) != 0xFE ||
        (bytes[2].toInt() and 0xFF) != 0xBA || (bytes[3].toInt() and 0xFF) != 0xBE
      ) return refs
      fun u2(p: Int) = ((bytes[p].toInt() and 0xFF) shl 8) or (bytes[p + 1].toInt() and 0xFF)
      val cpCount = u2(8)
      val utf8 = arrayOfNulls<String>(cpCount)
      val classIdx = IntArray(cpCount) { -1 }
      val descIdx = IntArray(cpCount) { -1 }
      var pos = 10
      var i = 1
      while (i < cpCount && pos < bytes.size) {
        val tag = bytes[pos++].toInt() and 0xFF
        when (tag) {
          1 -> { // Utf8
            val len = u2(pos); pos += 2
            if (pos + len > bytes.size) return refs
            utf8[i] = String(bytes, pos, len, Charsets.UTF_8)
            pos += len
          }
          3, 4, 9, 10, 11, 17, 18 -> pos += 4
          12 -> { // NameAndType
            pos += 2
            descIdx[i] = u2(pos); pos += 2
          }
          5, 6 -> { pos += 8; i++ }
          7 -> { classIdx[i] = u2(pos); pos += 2 }
          16 -> { descIdx[i] = u2(pos); pos += 2 }
          8, 19, 20 -> pos += 2
          15 -> pos += 3
          else -> return refs
        }
        i++
      }
      for (idx in 1 until cpCount) {
        val ci = classIdx[idx]
        if (ci in 1 until cpCount) {
          val s = utf8[ci]
          if (s != null) {
            val clean = s.trimStart('[')
            if (clean.startsWith("java/") || clean.startsWith("javax/")) {
              refs.add(clean)
            } else if (clean.startsWith("Ljava/") || clean.startsWith("Ljavax/")) {
              descRegex.findAll(clean).forEach { refs.add(it.groupValues[1]) }
            }
          }
        }
        val di = descIdx[idx]
        if (di in 1 until cpCount) {
          val s = utf8[di]
          if (s != null && (s.contains("Ljava/") || s.contains("Ljavax/"))) {
            descRegex.findAll(s).forEach { refs.add(it.groupValues[1]) }
          }
        }
      }
      return refs
    }

    for (jar in jarsToScan.files.sortedBy { it.name }) {
      if (!jar.isFile || !jar.name.endsWith(".jar")) continue
      ZipFile(jar).use { zf ->
        val entries = zf.entries()
        while (entries.hasMoreElements()) {
          val entry = entries.nextElement()
          if (!entry.name.endsWith(".class") || entry.name == "module-info.class") continue
          if (entry.name.startsWith("META-INF/versions/")) {
            skippedMultiRelease++
            continue
          }
          val bytes = zf.getInputStream(entry).use { it.readBytes() }
          for (ref in scanConstantPool(bytes)) {
            if ((ref.startsWith("java/") || ref.startsWith("javax/")) &&
              ref !in availableInAndroid &&
              !isExcluded(ref)
            ) {
              missingRefs.getOrPut(ref) { linkedSetOf() }.add("${jar.name}!${entry.name.removeSuffix(".class")}")
            }
          }
        }
      }
    }

    val out = reportFile.get().asFile
    out.parentFile?.mkdirs()
    val lines = mutableListOf<String>()
    lines.add("verifyArtCompat scan against ${androidJar.absolutePath}")
    lines.add("Scanned jars (${jarsToScan.files.size}):")
    jarsToScan.files.sortedBy { it.name }.forEach { lines.add("  - ${it.name}") }
    lines.add("Skipped META-INF/versions/* MRJAR class entries: $skippedMultiRelease")
    lines.add("Excluded exact (shimmed/D8-desugared): $excludedExactSet")
    lines.add("Excluded prefixes (shimmed/unused JVM-only): $excludedPrefixList")
    lines.add("Missing java.*/javax.* classes: ${missingRefs.size}")
    missingRefs.forEach { (cls, sources) ->
      val sample = sources.take(3).joinToString(", ")
      val extra = if (sources.size > 3) " (+${sources.size - 3} more)" else ""
      lines.add("  MISSING: ${cls.replace('/', '.')} <- $sample$extra")
    }
    out.writeText(lines.joinToString("\n") + "\n")
    println(lines.joinToString("\n"))

    if (missingRefs.isNotEmpty()) {
      throw org.gradle.api.GradleException(
        "verifyArtCompat found ${missingRefs.size} java.*/javax.* class reference(s) missing from android-36/android.jar. See ${out.absolutePath}"
      )
    }
  }
}

val artCompatReportFile = layout.buildDirectory.file("art_compat/verify-art-compat-report.txt")
val verifyArtCompat by tasks.registering(VerifyArtCompatTask::class) {
  dependsOn(patchKotlinCompilerForArt, patchEcjForArt)
  jarsToScan.from(patchedKotlinCompilerJar)
  jarsToScan.from(patchedEcjJar)
  jarsToScan.from(kotlinCompilerDepJars)
  val sdkDir = System.getenv("ANDROID_SDK_ROOT") ?: System.getenv("ANDROID_HOME") ?: "/opt/android/sdk"
  androidJarFile.from(file("$sdkDir/platforms/android-36/android.jar"))
  // Explicit per-class documented exclusions (NO blanket prefix exclusions for unremapped jars!).
  // Remapped classes are already rewritten to com.example.artcompat.* inside patchKotlinCompilerForArt / patchEcjForArt.
  excludedExact.set(
    listOf(
      "java/lang/invoke/LambdaMetafactory",   // invokedynamic bootstrap desugared by D8 (verified in ArtSim + E2E)
      "java/lang/invoke/StringConcatFactory", // invokedynamic bootstrap desugared by D8 (r8-9.6.1.jar)
      "java/lang/ProcessHandle",              // r8 internal fq2 tracing only (guarded by flag; tested in ArtSim D8/R8)
      "java/lang/ProcessHandle\$Info",        // r8 internal fq2 tracing only (guarded by flag; tested in ArtSim D8/R8)
      "java/lang/management/ManagementFactory", // r8 internal qz0.dumpHeap only (debug heap dump; tested in ArtSim D8/R8)
      "java/lang/management/RuntimeMXBean",     // kotlin-daemon-embeddable only (out-of-process daemon; never invoked in-process)
      "java/lang/management/ThreadMXBean",      // kotlin-daemon-embeddable only (out-of-process daemon profiling; never invoked in-process)
      "javax/management/MBeanServer",           // r8 internal qz0.dumpHeap only (debug heap dump; tested in ArtSim D8/R8)
      "javax/management/MBeanServerConnection", // r8 internal qz0.dumpHeap only (debug heap dump; tested in ArtSim D8/R8)
      "javax/xml/stream/Location",            // r8 resourceshrinker rs3 only (resource shrinking disabled; tested in ArtSim D8/R8)
      "javax/xml/stream/XMLInputFactory",     // r8 resourceshrinker rs3 only (resource shrinking disabled; tested in ArtSim D8/R8)
      "javax/xml/stream/XMLStreamException",  // r8 resourceshrinker rs3 only (resource shrinking disabled; tested in ArtSim D8/R8)
      "javax/xml/stream/XMLStreamReader",     // r8 resourceshrinker rs3 only (resource shrinking disabled; tested in ArtSim D8/R8)
      "java/lang/instrument/ClassFileTransformer", // kotlinx-coroutines AgentPremain only (JVM agent; tested in ArtSim Kotlin)
      "java/lang/instrument/Instrumentation"       // kotlinx-coroutines AgentPremain only (JVM agent; tested in ArtSim Kotlin)
    )
  )
  excludedPrefixes.set(
    listOf(
      "java/rmi/" // kotlin-daemon-embeddable only (out-of-process RMI daemon; never invoked in-process, verified in ArtSim Kotlin)
    )
  )
  reportFile.set(artCompatReportFile)
}

abstract class WriteRuntimeClasspathCoordsTask : DefaultTask() {
  @get:InputFiles
  abstract val compilerPomFiles: ConfigurableFileCollection

  @get:org.gradle.api.tasks.Input
  abstract val runtimeCoords: org.gradle.api.provider.ListProperty<String>

  @get:OutputFile
  abstract val outputPomCopy: RegularFileProperty

  @get:OutputFile
  abstract val outputCoordsFile: RegularFileProperty

  @TaskAction
  fun generate() {
    val pom = compilerPomFiles.singleFile
    outputPomCopy.get().asFile.apply {
      parentFile?.mkdirs()
      writeBytes(pom.readBytes())
    }
    outputCoordsFile.get().asFile.apply {
      parentFile?.mkdirs()
      writeText(runtimeCoords.get().sorted().joinToString("\n"))
    }
  }
}

val compilerPomReportFile = layout.buildDirectory.file("art_compat/kotlin-compiler-embeddable.pom")
val runtimeCoordsReportFile = layout.buildDirectory.file("art_compat/debug-runtime-coords.txt")
val writeRuntimeClasspathCoords by tasks.registering(WriteRuntimeClasspathCoordsTask::class) {
  compilerPomFiles.from(kotlinCompilerPom)
  runtimeCoords.set(
    configurations.named("debugRuntimeClasspath").flatMap { cfg ->
      cfg.incoming.resolutionResult.rootComponent.map { root ->
        val seen = linkedSetOf<String>()
        val queue = ArrayDeque<org.gradle.api.artifacts.result.ResolvedComponentResult>()
        queue.add(root)
        while (queue.isNotEmpty()) {
          val comp = queue.removeFirst()
          val mv = comp.moduleVersion
          if (mv != null && seen.add("${mv.group}:${mv.name}:${mv.version}")) {
            comp.dependencies.forEach { dep ->
              if (dep is org.gradle.api.artifacts.result.ResolvedDependencyResult) {
                queue.add(dep.selected)
              }
            }
          }
        }
        seen.toList()
      }
    }
  )
  outputPomCopy.set(compilerPomReportFile)
  outputCoordsFile.set(runtimeCoordsReportFile)
}

android {
  namespace = "com.example"
  compileSdk { version = release(36) { minorApiLevel = 1 } }

  defaultConfig {
    applicationId = "com.aistudio.zip2apk.kvnqrx"
    minSdk = 26
    targetSdk = 36
    versionCode = 1
    versionName = "1.0"

    testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
  }

  // Do not remove or modify these signingConfigs. They are necessary for building, installing,
  // and updating Android apps in AI Studio.
  signingConfigs {
    create("release") {
      val keystorePath = System.getenv("KEYSTORE_PATH") ?: "${rootDir}/my-upload-key.jks"
      storeFile = file(keystorePath)
      storePassword = System.getenv("STORE_PASSWORD")
      keyAlias = "upload"
      keyPassword = System.getenv("KEY_PASSWORD")
    }
    create("debugConfig") {
      storeFile = file("${rootDir}/debug.keystore")
      storePassword = "android"
      keyAlias = "androiddebugkey"
      keyPassword = "android"
    }
  }

  buildTypes {
    release {
      isCrunchPngs = false
      isMinifyEnabled = false
      proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
      // Do not remove or modify this signingConfig assignment. It is necessary for Android apps in
      // AI Studio.
      signingConfig = signingConfigs.getByName("release")
    }
    debug {
      // Do not remove or modify this signingConfig assignment. It is necessary for Android apps in
      // AI Studio.
      signingConfig = signingConfigs.getByName("debugConfig")
    }
  }
  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_11
    targetCompatibility = JavaVersion.VERSION_11
  }
  buildFeatures {
    compose = true
    buildConfig = true
  }
  testOptions { unitTests { isIncludeAndroidResources = true } }
  androidResources {
    noCompress += listOf("zip")
  }
  packaging {
    jniLibs {
      useLegacyPackaging = true
    }
    resources {
      excludes += listOf(
        "META-INF/INDEX.LIST",
        "META-INF/DEPENDENCIES",
        "META-INF/LICENSE*",
        "META-INF/NOTICE*",
        "META-INF/eclipse.inf",
        "META-INF/AL2.0",
        "META-INF/LGPL2.1"
      )
      pickFirsts += listOf(
        "META-INF/*.kotlin_module",
        "META-INF/versions/**",
        "kotlin/**/*.kotlin_builtins",
        "kotlin/*.kotlin_builtins",
        "kotlin-tooling-metadata.json",
        "about.html",
        "jdtCompilerAdapter.jar"
      )
    }
  }
  dependenciesInfo {
    includeInApk = false
    includeInBundle = true
  }
}

tasks.withType<Test>().configureEach {
  dependsOn(writeRuntimeClasspathCoords)
  maxHeapSize = "2g"
  systemProperty("zip2apk.compilerPomPath", compilerPomReportFile.get().asFile.absolutePath)
  systemProperty("zip2apk.runtimeCoordsPath", runtimeCoordsReportFile.get().asFile.absolutePath)
  val appUserM2 = file("/home/appuser/.m2/repository")
  if (appUserM2.isDirectory) {
    systemProperty("maven.repo.local", appUserM2.absolutePath)
  }
  providers.systemProperty("zip2apk.exportSample").orNull?.let {
    systemProperty("zip2apk.exportSample", it)
  }
}

// Some unused dependencies are commented out below instead of being removed.
// This makes it easy to add them back in the future if needed.
dependencies {
  implementation(platform(libs.androidx.compose.bom))
  // implementation(platform(libs.firebase.bom))
  // implementation(libs.accompanist.permissions)
  implementation(libs.androidx.activity.compose)
  // implementation(libs.androidx.camera.camera2)
  // implementation(libs.androidx.camera.core)
  // implementation(libs.androidx.camera.lifecycle)
  // implementation(libs.androidx.camera.view)
  implementation(libs.androidx.compose.material.icons.core)
  implementation(libs.androidx.compose.material.icons.extended)
  implementation(libs.androidx.compose.material3)
  implementation(libs.androidx.compose.ui)
  implementation(libs.androidx.compose.ui.graphics)
  implementation(libs.androidx.compose.ui.tooling.preview)
  implementation(libs.androidx.core.ktx)
  // implementation(libs.androidx.datastore.preferences)
  implementation(libs.androidx.lifecycle.runtime.compose)
  implementation(libs.androidx.lifecycle.runtime.ktx)
  implementation(libs.androidx.lifecycle.viewmodel.compose)
  implementation(libs.androidx.navigation.compose)
  // implementation(libs.androidx.room.ktx)
  // implementation(libs.androidx.room.runtime)
  // implementation(libs.coil.compose)
  // implementation(libs.converter.moshi)
  // implementation(libs.firebase.ai)
  // Uncomment to use Firestore:
  // implementation(libs.firebase.firestore)

  // Uncomment ALL FOUR of the following dependencies together to use Firebase Auth and Google
  // Sign-In via Credential Manager:
  // implementation(libs.firebase.auth)
  // implementation(libs.androidx.credentials)
  // implementation(libs.androidx.credentials.play.services)
  // implementation(libs.googleid)
  // implementation(libs.firebase.appcheck.recaptcha)
  // implementation(libs.firebase.appcheck.debug)
  implementation(libs.kotlinx.coroutines.android)
  implementation(libs.kotlinx.coroutines.core)
  implementation(libs.android.apksig)
  ecjRaw(libs.ecj)
  implementation(files(patchedEcjJar.get().asFile) { builtBy(patchEcjForArt) })
  implementation(libs.android.r8)
  kotlinCompilerRaw(libs.kotlin.compiler.embeddable)
  kotlinCompilerPom("org.jetbrains.kotlin:kotlin-compiler-embeddable:${libs.versions.kotlin.get()}@pom")
  kotlinCompilerDepJars("org.jetbrains.intellij.deps:trove4j:1.0.20200330")
  kotlinCompilerDepJars("org.jetbrains.kotlin:kotlin-build-tools-api:${libs.versions.kotlin.get()}")
  kotlinCompilerDepJars("org.jetbrains.kotlin:kotlin-script-runtime:${libs.versions.kotlin.get()}")
  kotlinCompilerDepJars("org.jetbrains.kotlin:kotlin-daemon-embeddable:${libs.versions.kotlin.get()}")
  kotlinCompilerDepJars("org.jetbrains.kotlin:kotlin-reflect:1.6.10")
  kotlinCompilerDepJars(libs.kotlin.compose.compiler.plugin.embeddable)
  kotlinCompilerDepJars("org.jetbrains.kotlin:kotlin-stdlib:${libs.versions.kotlin.get()}")
  kotlinCompilerDepJars("org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm:1.10.2")
  kotlinCompilerDepJars("org.jetbrains.kotlinx:kotlinx-serialization-core-jvm:1.6.3")
  kotlinCompilerDepJars(libs.android.r8)
  kotlinCompilerDepJars(libs.android.apksig)
  implementation(files(patchedKotlinCompilerJar.get().asFile) { builtBy(patchKotlinCompilerForArt) })
  implementation("org.jetbrains.intellij.deps:trove4j:1.0.20200330")
  implementation("org.jetbrains.kotlin:kotlin-build-tools-api:${libs.versions.kotlin.get()}")
  implementation("org.jetbrains.kotlin:kotlin-script-runtime:${libs.versions.kotlin.get()}")
  implementation("org.jetbrains.kotlin:kotlin-daemon-embeddable:${libs.versions.kotlin.get()}")
  implementation("org.jetbrains.kotlin:kotlin-reflect:1.6.10")
  implementation(libs.kotlin.compose.compiler.plugin.embeddable)
  // implementation(libs.logging.interceptor)
  // implementation(libs.moshi.kotlin)
  // implementation(libs.okhttp)
  // implementation(libs.play.services.location)
  // implementation(libs.retrofit)
  testImplementation(libs.androidx.compose.ui.test.junit4)
  testImplementation(libs.androidx.core)
  testImplementation(libs.androidx.junit)
  testImplementation(libs.junit)
  testImplementation(libs.kotlinx.coroutines.test)
  testImplementation(libs.robolectric)
  androidTestImplementation(platform(libs.androidx.compose.bom))
  androidTestImplementation(libs.androidx.compose.ui.test.junit4)
  androidTestImplementation(libs.androidx.espresso.core)
  androidTestImplementation(libs.androidx.junit)
  androidTestImplementation(libs.androidx.runner)
  debugImplementation(libs.androidx.compose.ui.test.manifest)
  debugImplementation(libs.androidx.compose.ui.tooling)
  // "ksp"(libs.androidx.room.compiler)
  // "ksp"(libs.moshi.kotlin.codegen)
}
