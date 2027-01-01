package com.example

import com.example.engine.compiler.InProcessAndroidCompiler
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.PrintStream
import java.io.PrintWriter
import java.io.StringWriter
import java.lang.reflect.Method
import java.nio.file.Files
import java.security.KeyStore
import java.security.PrivateKey
import java.security.cert.X509Certificate
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/**
 * Step 2: Runs real toolchain components (ECJ, K2JVMCompiler + Compose, D8, R8, apksig)
 * inside [ArtSimClassLoader] enforcing android-36/android.jar restrictions.
 */
class ArtSimToolchainTest {

    private fun newArtLoader(blockApt: Boolean = false): ArtSimClassLoader {
        return ArtSimClassLoader(urls = ArtSimClassLoader.buildToolUrls()).apply {
            blockAptClasses = blockApt
        }
    }

    private fun findOnClasspath(nameContains: String): File? {
        val cp = System.getProperty("java.class.path").orEmpty()
        return cp.split(File.pathSeparator)
            .map { File(it) }
            .firstOrNull { it.exists() && it.name.contains(nameContains, ignoreCase = true) }
    }

    private fun findAllOnClasspath(predicate: (File) -> Boolean): List<File> {
        val cp = System.getProperty("java.class.path").orEmpty()
        return cp.split(File.pathSeparator)
            .map { File(it) }
            .filter { it.exists() && predicate(it) }
    }

    private fun zipDirToJar(dir: File, outJar: File) {
        ZipOutputStream(FileOutputStream(outJar)).use { zos ->
            dir.walkTopDown().filter { it.isFile }.forEach { f ->
                val rel = f.relativeTo(dir).path.replace(File.separatorChar, '/')
                zos.putNextEntry(ZipEntry(rel))
                f.inputStream().use { it.copyTo(zos) }
                zos.closeEntry()
            }
        }
    }

    @Test
    fun ecjCompilesClassLambdaAndRConstantInArtSim() {
        val tmpDir = Files.createTempDirectory("artsim_ecj_").toFile()
        try {
            val androidJar = ArtSimClassLoader.defaultAndroidJar()
            val srcDir = File(tmpDir, "src").apply { mkdirs() }
            val outDir = File(tmpDir, "out").apply { mkdirs() }
            val rFile = File(srcDir, "R.java").apply {
                writeText("public final class R { public static final class string { public static final int app = 0x7f020001; } }\n")
            }
            val aFile = File(srcDir, "A.java").apply {
                writeText(
                    """
                    public class A {
                        public int id() { return R.string.app; }
                        public Runnable runIt() { return () -> System.out.println("ok"); }
                    }
                    """.trimIndent() + "\n"
                )
            }

            val compiler = InProcessAndroidCompiler()
            val lambdaStubs = compiler.ensureLambdaStubsDir(tmpDir, androidJar) {}
            val args = compiler.buildEcjArgs(
                bootclasspathEntries = listOfNotNull(androidJar, lambdaStubs),
                classpathEntries = emptyList(),
                outputDir = outDir,
                sourceFiles = listOf(rFile, aFile),
                requestedJvmTarget = "1.8",
                forceAndroidBootclasspath = true
            )
            assertTrue("ECJ args must include -proc:none", args.contains("-proc:none"))

            val loader = newArtLoader(blockApt = true)
            loader.use {
                val mainClass = Class.forName("org.eclipse.jdt.internal.compiler.batch.Main", true, it)
                val progressClass = Class.forName("org.eclipse.jdt.core.compiler.CompilationProgress", true, it)
                val compile: Method = mainClass.getMethod(
                    "compile",
                    Array<String>::class.java,
                    PrintWriter::class.java,
                    PrintWriter::class.java,
                    progressClass
                )
                val outW = StringWriter()
                val errW = StringWriter()
                val ok = compile.invoke(null, args.toTypedArray(), PrintWriter(outW), PrintWriter(errW), null) as Boolean
                assertTrue("ECJ failed in ArtSim: err=$errW out=$outW blocked=${it.blockedClasses}", ok)
                assertTrue("A.class missing", File(outDir, "A.class").isFile)
                assertTrue("R.class missing", File(outDir, "R.class").isFile)
                assertTrue(
                    "Blocked classes in ECJ ArtSim should be empty, was: ${it.blockedClasses}",
                    it.blockedClasses.isEmpty()
                )
                val aptLoaded = it.loadedToolClasses.filter { cls ->
                    cls.startsWith("org.eclipse.jdt.internal.compiler.apt.") ||
                        cls.contains("BatchAnnotationProcessorManager")
                }
                assertEquals("APT classes loaded under -proc:none", emptyList<String>(), aptLoaded)
            }
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun kotlinAndComposePluginCompileInArtSim() {
        val tmpDir = Files.createTempDirectory("artsim_kotlinc_").toFile()
        try {
            val androidJar = ArtSimClassLoader.defaultAndroidJar()
            val srcDir = File(tmpDir, "src").apply { mkdirs() }
            val outDir = File(tmpDir, "out").apply { mkdirs() }
            val ktFile = File(srcDir, "Greeter.kt").apply {
                writeText(
                    """
                    package sample
                    import androidx.compose.runtime.Composable

                    @Composable
                    fun Greeting(name: String): String {
                        return "Hello ${'$'}name"
                    }
                    """.trimIndent() + "\n"
                )
            }

            val composePluginJar = findOnClasspath("kotlin-compose-compiler-plugin-embeddable")
            assertTrue("kotlin-compose-compiler-plugin-embeddable jar must be on classpath", composePluginJar != null)
            val stdlibJar = findOnClasspath("kotlin-stdlib-")
            assertTrue("kotlin-stdlib jar must be on classpath", stdlibJar != null)
            val composeRuntimeJars = findAllOnClasspath { f ->
                f.isFile && f.name.endsWith(".jar") && runCatching {
                    ZipFile(f).use { zf ->
                        zf.getEntry("androidx/compose/runtime/Composable.class") != null ||
                            zf.getEntry("androidx/compose/runtime/Composer.class") != null
                    }
                }.getOrDefault(false)
            }
            assertTrue("Compose runtime jar containing Composable.class must be on test classpath", composeRuntimeJars.isNotEmpty())
            val cpJars = (listOfNotNull(androidJar, stdlibJar) + composeRuntimeJars)
            val args = arrayOf(
                "-no-stdlib",
                "-no-reflect",
                "-jvm-target", "1.8",
                "-Xplugin=${composePluginJar!!.absolutePath}",
                "-cp", cpJars.joinToString(File.pathSeparator) { it.absolutePath },
                "-d", outDir.absolutePath,
                ktFile.absolutePath
            )

            val loader = newArtLoader()
            loader.use {
                val prevCl = Thread.currentThread().contextClassLoader
                Thread.currentThread().contextClassLoader = it
                try {
                    val compilerCls = Class.forName("org.jetbrains.kotlin.cli.jvm.K2JVMCompiler", true, it)
                    val compilerInst = compilerCls.getDeclaredConstructor().newInstance()
                    val execMethod = compilerCls.getMethod("exec", PrintStream::class.java, Array<String>::class.java)
                    val baos = ByteArrayOutputStream()
                    val exitCode = execMethod.invoke(compilerInst, PrintStream(baos), args)
                    val exitStr = exitCode?.toString()
                    val logText = baos.toString("UTF-8")
                    println("ArtSim K2JVMCompiler exit=$exitStr blocked=${it.blockedClasses}")
                    if (exitStr != "OK") {
                        println("ArtSim K2JVMCompiler output:\n$logText")
                    }
                    assertEquals(
                        "K2JVMCompiler+Compose failed in ArtSim: $logText | blocked=${it.blockedClasses}",
                        "OK",
                        exitStr
                    )
                    val generatedClass = File(outDir, "sample/GreeterKt.class")
                    assertTrue("sample/GreeterKt.class missing", generatedClass.isFile)
                    val bytes = generatedClass.readBytes().toString(Charsets.ISO_8859_1)
                    assertTrue(
                        "Compose compiler plugin should inject Composer parameter into Greeting",
                        bytes.contains("Composer")
                    )
                } finally {
                    Thread.currentThread().contextClassLoader = prevCl
                }
            }
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun d8MinSdk26And24RunInArtSim() {
        val tmpDir = Files.createTempDirectory("artsim_d8_").toFile()
        try {
            val androidJar = ArtSimClassLoader.defaultAndroidJar()
            val srcDir = File(tmpDir, "src").apply { mkdirs() }
            val clsDir = File(tmpDir, "classes").apply { mkdirs() }
            File(srcDir, "Hello.java").writeText(
                """
                public class Hello {
                    public static Runnable make() { return () -> System.out.println("d8"); }
                }
                """.trimIndent() + "\n"
            )
            val compiler = InProcessAndroidCompiler()
            val lambdaStubs = compiler.ensureLambdaStubsDir(tmpDir, androidJar) {}
            val args = compiler.buildEcjArgs(
                bootclasspathEntries = listOfNotNull(androidJar, lambdaStubs),
                classpathEntries = emptyList(),
                outputDir = clsDir,
                sourceFiles = listOf(File(srcDir, "Hello.java")),
                requestedJvmTarget = "1.8",
                forceAndroidBootclasspath = true
            )
            val inputJar = File(tmpDir, "hello.jar")

            val loader = newArtLoader()
            loader.use {
                val mainClass = Class.forName("org.eclipse.jdt.internal.compiler.batch.Main", true, it)
                val progressClass = Class.forName("org.eclipse.jdt.core.compiler.CompilationProgress", true, it)
                val compile = mainClass.getMethod(
                    "compile", Array<String>::class.java, PrintWriter::class.java, PrintWriter::class.java, progressClass
                )
                assertTrue(compile.invoke(null, args.toTypedArray(), PrintWriter(StringWriter()), PrintWriter(StringWriter()), null) as Boolean)
                zipDirToJar(clsDir, inputJar)

                val originCls = Class.forName("com.android.tools.r8.origin.Origin", true, it)
                val rootOrigin = originCls.getMethod("root").invoke(null)
                val d8CmdCls = Class.forName("com.android.tools.r8.D8Command", true, it)
                val d8Parse = d8CmdCls.getMethod("parse", Array<String>::class.java, originCls)
                val d8CmdBuilderCls = Class.forName("com.android.tools.r8.D8Command\$Builder", true, it)
                val d8Build = d8CmdBuilderCls.getMethod("build")
                val d8Class = Class.forName("com.android.tools.r8.D8", true, it)
                val d8Run = d8Class.getMethod("run", d8CmdCls)
                for (minSdk in listOf(26, 24)) {
                    val dexOut = File(tmpDir, "dex_$minSdk").apply { mkdirs() }
                    val d8Args = arrayOf(
                        "--min-api", minSdk.toString(),
                        "--lib", androidJar.absolutePath,
                        "--output", dexOut.absolutePath,
                        inputJar.absolutePath
                    )
                    val builder = d8Parse.invoke(null, d8Args, rootOrigin)
                    val cmd = d8Build.invoke(builder)
                    d8Run.invoke(null, cmd)
                    val dexFile = File(dexOut, "classes.dex")
                    assertTrue("D8 minSdk=$minSdk did not produce classes.dex", dexFile.isFile && dexFile.length() > 0L)
                }
                println("ArtSim D8 (minSdk 26 & 24) blocked=${it.blockedClasses}")
                assertTrue("D8 blocked classes in ArtSim: ${it.blockedClasses}", it.blockedClasses.isEmpty())
            }
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun r8ReleaseShrinkWithIgnoreWarningsRunsInArtSim() {
        val tmpDir = Files.createTempDirectory("artsim_r8_").toFile()
        try {
            val androidJar = ArtSimClassLoader.defaultAndroidJar()
            val srcDir = File(tmpDir, "src").apply { mkdirs() }
            val clsDir = File(tmpDir, "classes").apply { mkdirs() }
            File(srcDir, "KeepMe.java").writeText("public class KeepMe { public static String hi() { return \"r8\"; } }\n")
            File(srcDir, "DropMe.java").writeText("public class DropMe { public static int dead() { return 42; } }\n")
            val rulesFile = File(tmpDir, "rules.pro").apply {
                writeText(
                    """
                    -ignorewarnings
                    -dontobfuscate
                    -keep class KeepMe { *; }
                    """.trimIndent() + "\n"
                )
            }
            val compiler = InProcessAndroidCompiler()
            val args = compiler.buildEcjArgs(
                bootclasspathEntries = listOf(androidJar),
                classpathEntries = emptyList(),
                outputDir = clsDir,
                sourceFiles = listOf(File(srcDir, "KeepMe.java"), File(srcDir, "DropMe.java")),
                requestedJvmTarget = "1.8",
                forceAndroidBootclasspath = true
            )
            val inputJar = File(tmpDir, "in.jar")
            val dexOut = File(tmpDir, "r8_dex").apply { mkdirs() }

            val loader = newArtLoader()
            loader.use {
                val mainClass = Class.forName("org.eclipse.jdt.internal.compiler.batch.Main", true, it)
                val progressClass = Class.forName("org.eclipse.jdt.core.compiler.CompilationProgress", true, it)
                val compile = mainClass.getMethod(
                    "compile", Array<String>::class.java, PrintWriter::class.java, PrintWriter::class.java, progressClass
                )
                assertTrue(compile.invoke(null, args.toTypedArray(), PrintWriter(StringWriter()), PrintWriter(StringWriter()), null) as Boolean)
                zipDirToJar(clsDir, inputJar)

                val originCls = Class.forName("com.android.tools.r8.origin.Origin", true, it)
                val rootOrigin = originCls.getMethod("root").invoke(null)
                val r8CmdCls = Class.forName("com.android.tools.r8.R8Command", true, it)
                val r8Parse = r8CmdCls.getMethod("parse", Array<String>::class.java, originCls)
                val r8CmdBuilderCls = Class.forName("com.android.tools.r8.R8Command\$Builder", true, it)
                val r8Build = r8CmdBuilderCls.getMethod("build")
                val r8Class = Class.forName("com.android.tools.r8.R8", true, it)
                val r8Run = r8Class.getMethod("run", r8CmdCls)
                val r8Args = arrayOf(
                    "--release",
                    "--min-api", "26",
                    "--lib", androidJar.absolutePath,
                    "--pg-conf", rulesFile.absolutePath,
                    "--output", dexOut.absolutePath,
                    inputJar.absolutePath
                )
                val builder = r8Parse.invoke(null, r8Args, rootOrigin)
                val cmd = r8Build.invoke(builder)
                r8Run.invoke(null, cmd)
                val dexFile = File(dexOut, "classes.dex")
                assertTrue("R8 did not produce classes.dex", dexFile.isFile && dexFile.length() > 0L)
                val dexBytes = dexFile.readBytes().toString(Charsets.ISO_8859_1)
                assertTrue("R8 should keep KeepMe", dexBytes.contains("KeepMe"))
                assertFalse("R8 should shrink DropMe", dexBytes.contains("DropMe"))
                println("ArtSim R8 blocked=${it.blockedClasses}")
                assertTrue("R8 blocked classes in ArtSim: ${it.blockedClasses}", it.blockedClasses.isEmpty())
            }
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun apksigSignAndVerifyRunsInArtSim() {
        val tmpDir = Files.createTempDirectory("artsim_apksig_").toFile()
        try {
            val unsignedApk = File(tmpDir, "unsigned.apk")
            val signedApk = File(tmpDir, "signed.apk")
            ZipOutputStream(FileOutputStream(unsignedApk)).use { zos ->
                zos.putNextEntry(ZipEntry("AndroidManifest.xml"))
                zos.write(byteArrayOf(3, 0, 8, 0, 8, 0, 0, 0))
                zos.closeEntry()
                zos.putNextEntry(ZipEntry("classes.dex"))
                zos.write("dex\n035\u0000".toByteArray(Charsets.ISO_8859_1))
                zos.closeEntry()
            }

            val keystoreFile = File("../debug.keystore").takeIf { it.isFile }
                ?: File("debug.keystore").takeIf { it.isFile }
            val privateKey: PrivateKey
            val cert: X509Certificate
            if (keystoreFile != null) {
                val ks = KeyStore.getInstance(KeyStore.getDefaultType())
                FileInputStream(keystoreFile).use { ks.load(it, "android".toCharArray()) }
                val alias = "androiddebugkey"
                privateKey = ks.getKey(alias, "android".toCharArray()) as PrivateKey
                cert = ks.getCertificate(alias) as X509Certificate
            } else {
                val kpg = java.security.KeyPairGenerator.getInstance("RSA")
                kpg.initialize(2048)
                val kp = kpg.generateKeyPair()
                privateKey = kp.private
                cert = com.example.engine.signing.LocalSigningKeyManager()
                    .createSelfSignedCertificate(kp, commonName = "ArtSim Ephemeral Debug")
            }

            val loader = newArtLoader()
            loader.use {
                val signerConfigBuilderCls = Class.forName("com.android.apksig.ApkSigner\$SignerConfig\$Builder", true, it)
                val signerConfigBuilder = signerConfigBuilderCls.getConstructor(
                    String::class.java, PrivateKey::class.java, List::class.java
                ).newInstance("debug", privateKey, listOf(cert))
                val signerConfig = signerConfigBuilderCls.getMethod("build").invoke(signerConfigBuilder)

                val signerBuilderCls = Class.forName("com.android.apksig.ApkSigner\$Builder", true, it)
                val signerBuilder = signerBuilderCls.getConstructor(List::class.java).newInstance(listOf(signerConfig))
                signerBuilderCls.getMethod("setInputApk", File::class.java).invoke(signerBuilder, unsignedApk)
                signerBuilderCls.getMethod("setOutputApk", File::class.java).invoke(signerBuilder, signedApk)
                signerBuilderCls.getMethod("setV1SigningEnabled", Boolean::class.javaPrimitiveType).invoke(signerBuilder, true)
                signerBuilderCls.getMethod("setV2SigningEnabled", Boolean::class.javaPrimitiveType).invoke(signerBuilder, true)
                signerBuilderCls.getMethod("setV3SigningEnabled", Boolean::class.javaPrimitiveType).invoke(signerBuilder, true)
                val signer = signerBuilderCls.getMethod("build").invoke(signerBuilder)
                signer.javaClass.getMethod("sign").invoke(signer)
                assertTrue("signed.apk missing", signedApk.isFile && signedApk.length() > 0L)

                val verifierBuilderCls = Class.forName("com.android.apksig.ApkVerifier\$Builder", true, it)
                val verifierBuilder = verifierBuilderCls.getConstructor(File::class.java).newInstance(signedApk)
                val verifier = verifierBuilderCls.getMethod("build").invoke(verifierBuilder)
                val result = verifier.javaClass.getMethod("verify").invoke(verifier)
                val isVerified = result.javaClass.getMethod("isVerified").invoke(result) as Boolean
                assertTrue("apksig verify returned false", isVerified)
                println("ArtSim apksig blocked=${it.blockedClasses}")
                assertTrue("apksig blocked classes in ArtSim: ${it.blockedClasses}", it.blockedClasses.isEmpty())
            }
            ZipFile(signedApk).use { zf ->
                assertTrue("classes.dex missing in signed APK", zf.getEntry("classes.dex") != null)
            }
        } finally {
            tmpDir.deleteRecursively()
        }
    }
}
