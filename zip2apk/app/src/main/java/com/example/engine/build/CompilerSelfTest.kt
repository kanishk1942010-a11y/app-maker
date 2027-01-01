package com.example.engine.build

/**
 * Startup self-test that verifies key embedded Kotlin compiler classes (and their static
 * initializers, e.g. `FileUtil.<clinit>` referencing `gnu.trove.TObjectHashingStrategy`) can be
 * loaded cleanly before compilation starts. Fails fast with a clear, actionable message instead
 * of a cryptic ART stack trace deep inside Stage 7.
 */
object CompilerSelfTest {

    data class RequiredClass(
        val className: String,
        val dependency: String
    )

    data class SelfTestFailure(
        val missingClass: String,
        val dependency: String,
        val reason: String,
        val isInitFailure: Boolean = false
    ) {
        fun formatMessage(): String = if (isInitFailure) {
            "Class $missingClass failed to initialize: $reason"
        } else {
            "Missing compiler class $missingClass (dependency $dependency)"
        }
    }

    data class SelfTestResult(
        val passed: Boolean,
        val checkedClasses: List<String>,
        val failures: List<SelfTestFailure>
    ) {
        val summaryMessage: String
            get() = if (passed) {
                "Compiler self-test OK (${checkedClasses.size} key classes loaded)"
            } else {
                failures.joinToString("; ") { it.formatMessage() }
            }
    }

    val REQUIRED_COMPILER_CLASSES: List<RequiredClass> = listOf(
        // Kotlin compiler (5)
        RequiredClass(
            className = "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler",
            dependency = "org.jetbrains.kotlin:kotlin-compiler-embeddable"
        ),
        RequiredClass(
            className = "org.jetbrains.kotlin.cli.jvm.compiler.KotlinCoreEnvironment",
            dependency = "org.jetbrains.kotlin:kotlin-compiler-embeddable"
        ),
        RequiredClass(
            className = "org.jetbrains.kotlin.com.intellij.openapi.util.io.FileUtil",
            dependency = "org.jetbrains.kotlin:kotlin-compiler-embeddable / org.jetbrains.intellij.deps:trove4j"
        ),
        RequiredClass(
            className = "org.jetbrains.kotlin.utils.PathUtil",
            dependency = "org.jetbrains.kotlin:kotlin-compiler-embeddable (ART-patched)"
        ),
        RequiredClass(
            className = "org.jetbrains.kotlin.com.intellij.openapi.vfs.impl.jar.CoreJarFileSystem",
            dependency = "org.jetbrains.kotlin:kotlin-compiler-embeddable"
        ),
        // Eclipse ECJ (4)
        RequiredClass(
            className = "org.eclipse.jdt.internal.compiler.batch.Main",
            dependency = "org.eclipse.jdt:ecj (ART-patched)"
        ),
        RequiredClass(
            className = "org.eclipse.jdt.internal.compiler.batch.FileSystem",
            dependency = "org.eclipse.jdt:ecj (ART-patched)"
        ),
        RequiredClass(
            className = "org.eclipse.jdt.internal.compiler.Compiler",
            dependency = "org.eclipse.jdt:ecj (ART-patched)"
        ),
        RequiredClass(
            className = "org.eclipse.jdt.internal.compiler.classfmt.ClassFileReader",
            dependency = "org.eclipse.jdt:ecj (ART-patched)"
        ),
        // D8 / R8 (2)
        RequiredClass(
            className = "com.android.tools.r8.D8",
            dependency = "com.android.tools:r8"
        ),
        RequiredClass(
            className = "com.android.tools.r8.R8",
            dependency = "com.android.tools:r8"
        ),
        // apksig (1)
        RequiredClass(
            className = "com.android.apksig.ApkSigner",
            dependency = "com.android.tools.build:apksig"
        )
    )

    private fun inferDependencyForClass(missingClass: String, fallback: String): String {
        val normalized = missingClass.replace('/', '.')
        return when {
            normalized.startsWith("gnu.trove.") -> "org.jetbrains.intellij.deps:trove4j"
            normalized.startsWith("com.example.artcompat.") -> "app ART compat shim ($normalized)"
            normalized.startsWith("javax.lang.model.") -> "app ART compat shim (com.example.artcompat.lang.model)"
            normalized.startsWith("javax.annotation.processing.") -> "app ART compat shim (com.example.artcompat.annotation.processing)"
            normalized.startsWith("javax.tools.") -> "app ART compat shim (com.example.artcompat.tools)"
            normalized.startsWith("org.eclipse.jdt.") -> "org.eclipse.jdt:ecj (ART-patched)"
            normalized.startsWith("com.android.tools.r8.") -> "com.android.tools:r8"
            normalized.startsWith("com.android.apksig.") -> "com.android.tools.build:apksig"
            normalized.startsWith("kotlinx.coroutines.") -> "org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm"
            normalized.startsWith("kotlinx.serialization.") -> "org.jetbrains.kotlinx:kotlinx-serialization-core-jvm"
            normalized.startsWith("kotlin.reflect.") -> "org.jetbrains.kotlin:kotlin-reflect"
            normalized.startsWith("kotlin.") -> "org.jetbrains.kotlin:kotlin-stdlib"
            normalized.startsWith("org.jetbrains.kotlin.") -> "org.jetbrains.kotlin:kotlin-compiler-embeddable"
            else -> fallback
        }
    }

    private fun hasMissingClassError(error: Throwable): Boolean {
        var cur: Throwable? = error
        var depth = 0
        while (cur != null && depth < 8) {
            if (cur is ClassNotFoundException || cur is NoClassDefFoundError) return true
            cur = cur.cause
            depth++
        }
        return false
    }

    private fun extractMissingClassName(error: Throwable, checkedClassName: String): String {
        var cur: Throwable? = error
        var depth = 0
        while (cur != null && depth < 8) {
            if (cur is ClassNotFoundException || cur is NoClassDefFoundError) {
                val msg = cur.message?.trim().orEmpty()
                val artMatch = Regex("""L([A-Za-z0-9_$/]+);""").find(msg)
                if (artMatch != null) {
                    return artMatch.groupValues[1].replace('/', '.')
                }
                val token = msg.substringBefore(' ').trim()
                if (token.isNotEmpty() && (token.contains('.') || token.contains('/'))) {
                    return token.replace('/', '.')
                }
            }
            cur = cur.cause
            depth++
        }
        return checkedClassName
    }

    private fun formatRootReason(error: Throwable): String {
        var root: Throwable = error
        var depth = 0
        while (root.cause != null && root.cause !== root && depth < 8) {
            root = root.cause!!
            depth++
        }
        return "${root.javaClass.simpleName}: ${root.message ?: "failed to initialize"}"
    }

    fun verify(
        requiredClasses: List<RequiredClass> = REQUIRED_COMPILER_CLASSES,
        classLoader: ClassLoader = CompilerSelfTest::class.java.classLoader
            ?: Thread.currentThread().contextClassLoader
            ?: ClassLoader.getSystemClassLoader(),
        initialize: Boolean = true
    ): SelfTestResult {
        val checked = mutableListOf<String>()
        val failures = mutableListOf<SelfTestFailure>()
        for (req in requiredClasses) {
            checked.add(req.className)
            try {
                Class.forName(req.className, initialize, classLoader)
            } catch (t: Throwable) {
                val isMissing = hasMissingClassError(t)
                if (isMissing) {
                    val missing = extractMissingClassName(t, req.className)
                    val dep = inferDependencyForClass(missing, req.dependency)
                    failures.add(
                        SelfTestFailure(
                            missingClass = missing,
                            dependency = dep,
                            reason = formatRootReason(t),
                            isInitFailure = false
                        )
                    )
                } else {
                    failures.add(
                        SelfTestFailure(
                            missingClass = req.className,
                            dependency = req.dependency,
                            reason = formatRootReason(t),
                            isInitFailure = true
                        )
                    )
                }
            }
        }
        return SelfTestResult(
            passed = failures.isEmpty(),
            checkedClasses = checked,
            failures = failures
        )
    }
}
