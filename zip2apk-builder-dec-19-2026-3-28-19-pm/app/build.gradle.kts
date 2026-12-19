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

abstract class PatchKotlinCompilerTask : DefaultTask() {
  @get:InputFiles
  abstract val inputJars: ConfigurableFileCollection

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
      "javax/xml/stream/" to "com/example/artcompat/xml/stream/"
    )
    val exactMap = mapOf(
      "java/beans/Introspector" to "com/example/artcompat/beans/Introspector"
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
            if (entry.name == "org/jetbrains/kotlin/utils/PathUtil.class") {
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
              cr.accept(ClassRemapper(cw, remapper), 0)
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
    check(patchedPathUtil) {
      "PatchKotlinCompilerTask failed to patch org/jetbrains/kotlin/utils/PathUtil.getResourcePathForClass(Ljava/lang/Class;)Ljava/io/File;"
    }
  }
}

val kotlinCompilerRaw: Configuration by configurations.creating {
  isCanBeConsumed = false
  isCanBeResolved = true
  isTransitive = false
}

val patchedKotlinCompilerJar = layout.buildDirectory.file("art_compat/kotlin-compiler-embeddable-art-2.4.21.jar")
val patchKotlinCompilerForArt by tasks.registering(PatchKotlinCompilerTask::class) {
  inputJars.from(kotlinCompilerRaw)
  outputJar.set(patchedKotlinCompilerJar)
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
  maxHeapSize = "2g"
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
  implementation(libs.ecj)
  implementation(libs.android.r8)
  kotlinCompilerRaw(libs.kotlin.compiler.embeddable)
  implementation(files(patchedKotlinCompilerJar.get().asFile) { builtBy(patchKotlinCompilerForArt) })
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
