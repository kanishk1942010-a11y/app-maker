package com.example

import com.example.engine.compiler.InProcessAndroidCompiler
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.lang.reflect.Method
import java.net.URLClassLoader
import java.nio.file.Files
import java.util.Collections

/**
 * Step 1f verification: confirms ECJ (using our ART-patched jar + buildEcjArgs with -proc:none)
 * compiles Java sources + lambda + R-constant without loading annotation-processing (APT) classes.
 */
class EcjArtCompatUnitTest {

    @Test
    fun ecjWithProcNoneDoesNotLoadAptClasses() {
        val tmpDir = Files.createTempDirectory("ecj_proc_none_").toFile()
        try {
            val srcDir = File(tmpDir, "src").apply { mkdirs() }
            val outDir = File(tmpDir, "out").apply { mkdirs() }
            val rFile = File(srcDir, "R.java").apply {
                writeText("public final class R { public static final class id { public static final int btn = 0x7f010001; } }\n")
            }
            val aFile = File(srcDir, "A.java").apply {
                writeText(
                    """
                    public class A {
                        public int id() { return R.id.btn; }
                        public Runnable r() { return () -> {}; }
                    }
                    """.trimIndent() + "\n"
                )
            }
            val sdkDir = System.getenv("ANDROID_SDK_ROOT") ?: System.getenv("ANDROID_HOME") ?: "/opt/android/sdk"
            val androidJar = File(sdkDir, "platforms/android-36/android.jar")
            assertTrue("android-36/android.jar must exist at ${androidJar.absolutePath}", androidJar.isFile)

            val compiler = InProcessAndroidCompiler()
            val lambdaStubs = compiler.ensureLambdaStubsDir(tmpDir, androidJar) {}
            val bootCp = listOfNotNull(androidJar, lambdaStubs)
            val args = compiler.buildEcjArgs(
                bootclasspathEntries = bootCp,
                classpathEntries = emptyList(),
                outputDir = outDir,
                sourceFiles = listOf(rFile, aFile),
                requestedJvmTarget = "1.8",
                forceAndroidBootclasspath = true
            )
            assertTrue("buildEcjArgs must pass -proc:none", args.contains("-proc:none"))

            val ecjJar = File("build/art_compat/ecj-art-3.33.0.jar")
                .takeIf { it.isFile }
                ?: File("app/build/art_compat/ecj-art-3.33.0.jar")
            assertTrue("ecj-art-3.33.0.jar must exist at ${ecjJar.absolutePath}", ecjJar.isFile)

            val loadedClasses = Collections.synchronizedSet(LinkedHashSet<String>())
            val parent = this::class.java.classLoader
            val trackingLoader = object : URLClassLoader(arrayOf(ecjJar.toURI().toURL()), parent) {
                override fun loadClass(name: String, resolve: Boolean): Class<*> {
                    loadedClasses.add(name)
                    if (name.startsWith("org.eclipse.jdt.internal.compiler.apt.") ||
                        name == "org.eclipse.jdt.internal.compiler.tool.BatchAnnotationProcessorManager"
                    ) {
                        throw ClassNotFoundException("APT class must not be loaded with -proc:none: $name")
                    }
                    if (name.startsWith("org.eclipse.jdt.")) {
                        synchronized(this) {
                            var c = findLoadedClass(name)
                            if (c == null) {
                                c = findClass(name)
                            }
                            if (resolve) resolveClass(c)
                            return c
                        }
                    }
                    return super.loadClass(name, resolve)
                }
            }

            val mainClass = Class.forName("org.eclipse.jdt.internal.compiler.batch.Main", true, trackingLoader)
            val compileMethod: Method = mainClass.getMethod(
                "compile",
                Array<String>::class.java,
                PrintWriter::class.java,
                PrintWriter::class.java,
                Class.forName("org.eclipse.jdt.core.compiler.CompilationProgress", true, trackingLoader)
            )
            val outW = StringWriter()
            val errW = StringWriter()
            val ok = compileMethod.invoke(null, args.toTypedArray(), PrintWriter(outW), PrintWriter(errW), null) as Boolean
            assertTrue("ECJ compile failed: $errW\n$outW", ok)
            assertTrue("A.class should be generated", File(outDir, "A.class").isFile)
            assertTrue("R.class should be generated", File(outDir, "R.class").isFile)

            val aptLoaded = loadedClasses.filter {
                it.startsWith("org.eclipse.jdt.internal.compiler.apt.") ||
                    it.contains("BatchAnnotationProcessorManager")
            }
            assertEquals("APT classes must not be loaded under -proc:none", emptyList<String>(), aptLoaded)
            assertFalse(
                "Raw javax.lang.model.SourceVersion must not be referenced by patched ECJ",
                loadedClasses.contains("javax.lang.model.SourceVersion")
            )
            assertTrue(
                "Patched ECJ should load com.example.artcompat.lang.model.SourceVersion",
                loadedClasses.contains("com.example.artcompat.lang.model.SourceVersion")
            )
        } finally {
            tmpDir.deleteRecursively()
        }
    }
}
