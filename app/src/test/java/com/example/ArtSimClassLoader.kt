package com.example

import java.io.File
import java.net.URL
import java.net.URLClassLoader
import java.util.Collections
import java.util.Enumeration
import java.util.zip.ZipFile

/**
 * Child-first ClassLoader simulating Android ART API 36 bootclasspath restrictions on a desktop JVM.
 *
 * - Indexes every class in `android-36/android.jar`.
 * - For any class under [RESTRICTED_PREFIXES] (`java.*`, `javax.*`, `jdk.*`, `sun.*`, `com.sun.*`,
 *   `org.w3c.*`, `org.xml.*`):
 *     - If present in `android-36/android.jar`, delegates to parent/bootstrap so real JDK classes run.
 *     - Otherwise, records the class in [blockedClasses] and throws [ClassNotFoundException],
 *       matching ART's failure mode.
 * - Loads non-restricted tool/shim classes child-first from [urls] (e.g. `ecj-art`, `kotlin-compiler-art`,
 *   `r8`, `apksig`, `artcompat` shims) and serves jar resources (`.properties`, `.rsc`, `META-INF/extensions`).
 */
class ArtSimClassLoader(
    urls: Array<URL>,
    parent: ClassLoader? = ClassLoader.getSystemClassLoader()?.parent,
    val androidJar: File = defaultAndroidJar()
) : URLClassLoader(urls, parent) {

    private val allowedPlatformClasses: Set<String> = indexAndroidJar(androidJar)

    val blockedClasses: MutableSet<String> = Collections.synchronizedSet(LinkedHashSet())
    val allowedDesugaredClasses: MutableSet<String> = Collections.synchronizedSet(LinkedHashSet())
    val allowedRuntimeHiddenClasses: MutableSet<String> = Collections.synchronizedSet(LinkedHashSet())
    val loadedToolClasses: MutableSet<String> = Collections.synchronizedSet(LinkedHashSet())
    var blockAptClasses: Boolean = false

    override fun loadClass(name: String, resolve: Boolean): Class<*> {
        // 1. Explicitly block APT classes when verifying -proc:none behavior.
        if (blockAptClasses && (
                name.startsWith("org.eclipse.jdt.internal.compiler.apt.") ||
                    name == "org.eclipse.jdt.internal.compiler.tool.BatchAnnotationProcessorManager"
                )
        ) {
            blockedClasses.add(name)
            throw ClassNotFoundException("Blocked APT class under -proc:none: $name")
        }

        // 2. Restrict JDK/desktop packages not present in android-36/android.jar.
        if (isRestrictedPrefix(name)) {
            if (name in allowedPlatformClasses) {
                return super.loadClass(name, resolve)
            }
            if (name in D8_DESUGARED_BOOTSTRAP_CLASSES) {
                allowedDesugaredClasses.add(name)
                return super.loadClass(name, resolve)
            }
            if (name in ART_RUNTIME_HIDDEN_CLASSES) {
                allowedRuntimeHiddenClasses.add(name)
                return super.loadClass(name, resolve)
            }
            blockedClasses.add(name)
            throw ClassNotFoundException(
                "Blocked by ArtSimClassLoader (not in android-36/android.jar): $name"
            )
        }

        // 3. Load tool & app/artcompat classes child-first from provided URLs.
        synchronized(this) {
            val loaded = findLoadedClass(name)
            if (loaded != null) return loaded
            try {
                val c = findClass(name)
                loadedToolClasses.add(name)
                if (resolve) resolveClass(c)
                return c
            } catch (_: ClassNotFoundException) {
                return super.loadClass(name, resolve)
            }
        }
    }

    override fun getResource(name: String): URL? {
        return findResource(name) ?: super.getResource(name)
    }

    override fun getResources(name: String): Enumeration<URL> {
        val local = findResources(name).toList()
        val parentRes = super.getResources(name).toList()
        return Collections.enumeration((local + parentRes).distinct())
    }

    companion object {
        val D8_DESUGARED_BOOTSTRAP_CLASSES = setOf(
            "java.lang.invoke.LambdaMetafactory",
            "java.lang.invoke.StringConcatFactory"
        )

        /**
         * Classes absent from the public `android.jar` compile stub, yet actually provided by
         * Android ART's libcore bootclasspath at runtime (proven by real-phone E2 Kotlin compile).
         */
        val ART_RUNTIME_HIDDEN_CLASSES = setOf(
            "sun.misc.Unsafe"
        )

        val RESTRICTED_PREFIXES = listOf(
            "java.",
            "javax.",
            "jdk.",
            "sun.",
            "com.sun.",
            "org.w3c.",
            "org.xml."
        )

        fun isRestrictedPrefix(className: String): Boolean {
            return RESTRICTED_PREFIXES.any { className.startsWith(it) }
        }

        fun defaultAndroidJar(): File {
            val sdkDir = System.getenv("ANDROID_SDK_ROOT")
                ?: System.getenv("ANDROID_HOME")
                ?: "/opt/android/sdk"
            return File(sdkDir, "platforms/android-36/android.jar").also {
                check(it.isFile) { "android-36/android.jar not found at ${it.absolutePath}" }
            }
        }

        fun indexAndroidJar(jar: File): Set<String> {
            val set = HashSet<String>(16384)
            ZipFile(jar).use { zf ->
                val entries = zf.entries()
                while (entries.hasMoreElements()) {
                    val name = entries.nextElement().name
                    if (name.endsWith(".class")) {
                        set.add(name.removeSuffix(".class").replace('/', '.'))
                    }
                }
            }
            // Note: java.lang.invoke.CallSite/MethodHandle/LambdaConversionException are in android.jar,
            // while LambdaMetafactory is NOT in android.jar (only stubbed at ECJ compile time).
            return set
        }

        /**
         * Builds the full child-first classpath URL array from the current JVM test classpath,
         * explicitly excluding any raw unpatched ecj or kotlin-compiler jars if ever present.
         */
        fun buildToolUrls(): Array<URL> {
            val cp = System.getProperty("java.class.path").orEmpty()
            val urls = mutableListOf<URL>()
            for (entry in cp.split(File.pathSeparator)) {
                if (entry.isBlank()) continue
                val f = File(entry)
                if (!f.exists()) continue
                val lower = f.name.lowercase()
                // Never feed raw unpatched compiler/ecj jars into ART simulation.
                if (lower == "ecj-3.33.0.jar" || lower == "kotlin-compiler-embeddable-2.4.21.jar") {
                    continue
                }
                urls.add(f.toURI().toURL())
            }
            return urls.toTypedArray()
        }
    }
}
