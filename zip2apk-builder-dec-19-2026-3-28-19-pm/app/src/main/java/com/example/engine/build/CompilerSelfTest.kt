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
        val reason: String
    ) {
        fun formatMessage(): String = "Missing compiler class $missingClass (dependency $dependency)"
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
        )
    )

    private fun inferDependencyForClass(missingClass: String, fallback: String): String {
        val normalized = missingClass.replace('/', '.')
        return when {
            normalized.startsWith("gnu.trove.") -> "org.jetbrains.intellij.deps:trove4j"
            normalized.startsWith("com.example.artcompat.") -> "app ART compat shim ($normalized)"
            normalized.startsWith("kotlinx.coroutines.") -> "org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm"
            normalized.startsWith("kotlinx.serialization.") -> "org.jetbrains.kotlinx:kotlinx-serialization-core-jvm"
            normalized.startsWith("kotlin.reflect.") -> "org.jetbrains.kotlin:kotlin-reflect"
            normalized.startsWith("kotlin.") -> "org.jetbrains.kotlin:kotlin-stdlib"
            normalized.startsWith("org.jetbrains.kotlin.") -> "org.jetbrains.kotlin:kotlin-compiler-embeddable"
            else -> fallback
        }
    }

    private fun extractMissingClassName(error: Throwable, checkedClassName: String): String {
        var cur: Throwable? = error
        while (cur != null) {
            if (cur is ClassNotFoundException || cur is NoClassDefFoundError) {
                val msg = cur.message?.trim().orEmpty()
                // Format examples:
                //   "gnu.trove.TObjectHashingStrategy"
                //   "Failed resolution of: Lgnu/trove/TObjectHashingStrategy;"
                //   "gnu/trove/TObjectHashingStrategy"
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
        }
        return checkedClassName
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
                val missing = extractMissingClassName(t, req.className)
                val dep = inferDependencyForClass(missing, req.dependency)
                failures.add(
                    SelfTestFailure(
                        missingClass = missing,
                        dependency = dep,
                        reason = "${t.javaClass.simpleName}: ${t.message ?: "failed to load"}"
                    )
                )
            }
        }
        return SelfTestResult(
            passed = failures.isEmpty(),
            checkedClasses = checked,
            failures = failures
        )
    }
}
