package com.example

import com.example.engine.build.CompilerSelfTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CompilerSelfTestUnitTest {

    private class BlockingClassLoader(
        parent: ClassLoader,
        private val blockedClassNames: Set<String>
    ) : ClassLoader(parent) {
        override fun loadClass(name: String, resolve: Boolean): Class<*> {
            if (name in blockedClassNames) {
                throw ClassNotFoundException(name)
            }
            return super.loadClass(name, resolve)
        }
    }

    @Test
    fun `all 5 key Kotlin compiler classes pass startup self-test on current classpath`() {
        val result = CompilerSelfTest.verify()
        assertTrue(
            "Expected CompilerSelfTest to pass, but failed: ${result.summaryMessage}",
            result.passed
        )
        assertEquals(5, result.checkedClasses.size)
        assertTrue(result.summaryMessage.contains("OK"))
    }

    @Test
    fun `missing K2JVMCompiler class produces clear Missing compiler class X (dependency Y) message`() {
        val blocked = "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler"
        val loader = BlockingClassLoader(CompilerSelfTest::class.java.classLoader!!, setOf(blocked))

        val result = CompilerSelfTest.verify(
            requiredClasses = listOf(
                CompilerSelfTest.RequiredClass(
                    className = blocked,
                    dependency = "org.jetbrains.kotlin:kotlin-compiler-embeddable"
                )
            ),
            classLoader = loader
        )

        assertFalse(result.passed)
        assertEquals(1, result.failures.size)
        assertEquals(
            "Missing compiler class $blocked (dependency org.jetbrains.kotlin:kotlin-compiler-embeddable)",
            result.summaryMessage
        )
    }

    @Test
    fun `missing gnu_trove class in FileUtil reports trove4j dependency clearly`() {
        val result = CompilerSelfTest.verify(
            requiredClasses = listOf(
                CompilerSelfTest.RequiredClass(
                    className = "org.jetbrains.kotlin.com.intellij.openapi.util.io.FileUtil",
                    dependency = "org.jetbrains.kotlin:kotlin-compiler-embeddable"
                )
            ),
            classLoader = object : ClassLoader(CompilerSelfTest::class.java.classLoader!!) {
                override fun loadClass(name: String, resolve: Boolean): Class<*> {
                    if (name == "org.jetbrains.kotlin.com.intellij.openapi.util.io.FileUtil") {
                        throw NoClassDefFoundError("Failed resolution of: Lgnu/trove/TObjectHashingStrategy;")
                    }
                    return super.loadClass(name, resolve)
                }
            }
        )

        assertFalse(result.passed)
        assertEquals(
            "Missing compiler class gnu.trove.TObjectHashingStrategy (dependency org.jetbrains.intellij.deps:trove4j)",
            result.summaryMessage
        )
    }
}
