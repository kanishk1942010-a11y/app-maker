package com.example.engine.compiler

import org.w3c.dom.Element
import org.xml.sax.InputSource
import java.io.File
import java.io.StringReader
import java.nio.charset.StandardCharsets
import java.util.zip.ZipFile
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Pure on-device Navigation Safe Args Java code generator (zero external plugins, zero KSP/kapt).
 *
 * Parses `res/navigation/<graph>.xml` graphs and generates:
 * - `<Dest>Directions.java` for every destination with `<action>`s (and `<Graph>Directions.java`
 *   for global actions under `<navigation>`)
 * - `<Dest>Args.java` for every destination with `<argument>`s (including `fromBundle(Bundle)`,
 *   `toBundle()`, typed getters, and a `Builder`).
 *
 * Uses `androidx.navigation.NavDirections` directly when present on the compile classpath,
 * or emits a minimal standalone `androidx.navigation.NavDirections` interface otherwise so
 * generated code always compiles cleanly with ECJ `-1.8` and K2JVMCompiler.
 */
object SafeArgsGenerator {

    private const val ANDROID_NS = "http://schemas.android.com/apk/res/android"
    private const val APP_NS = "http://schemas.android.com/apk/res-auto"

    data class GenerationResult(
        val generatedFiles: List<File>,
        val directionsCount: Int,
        val argsCount: Int,
        val warnings: List<String>
    )

    private data class NavArg(
        val name: String,
        val javaFieldName: String,
        val pascalName: String,
        val rawArgType: String,
        val javaType: String,
        val boxedType: String,
        val isNullable: Boolean,
        val hasDefaultValue: Boolean,
        val defaultValueRaw: String?,
        val kind: ArgKind
    )

    private enum class ArgKind {
        STRING,
        INT,
        LONG,
        FLOAT,
        BOOLEAN,
        REFERENCE,
        STRING_ARRAY,
        INT_ARRAY,
        LONG_ARRAY,
        FLOAT_ARRAY,
        BOOLEAN_ARRAY,
        CUSTOM_OBJECT
    }

    private data class NavAction(
        val idName: String,
        val destinationId: String?,
        val actionArgs: List<NavArg>
    )

    private data class NavDestination(
        val idName: String?,
        val packageName: String,
        val simpleClassName: String,
        val isGraphRoot: Boolean,
        val args: List<NavArg>,
        val actions: List<NavAction>
    )

    private val JAVA_KEYWORDS = setOf(
        "abstract", "assert", "boolean", "break", "byte", "case", "catch", "char", "class",
        "const", "continue", "default", "do", "double", "else", "enum", "extends", "final",
        "finally", "float", "for", "goto", "if", "implements", "import", "instanceof", "int",
        "interface", "long", "native", "new", "package", "private", "protected", "public",
        "return", "short", "static", "strictfp", "super", "switch", "synchronized", "this",
        "throw", "throws", "transient", "try", "void", "volatile", "while", "var", "yield",
        "record", "sealed", "permits", "non-sealed"
    )

    private val IDENT_REGEX by lazy { Regex("""^[A-Za-z_][A-Za-z0-9_]*$""") }
    private val SPLIT_WORDS_REGEX by lazy { Regex("""[_\-.]+""") }

    fun hasNavDirectionsOnClasspath(classpathJars: List<File>): Boolean {
        return classpathJars.any { jar ->
            if (!jar.isFile || !jar.extension.equals("jar", ignoreCase = true)) return@any false
            runCatching {
                ZipFile(jar).use { zf ->
                    zf.getEntry("androidx/navigation/NavDirections.class") != null
                }
            }.getOrDefault(false)
        }
    }

    fun hasNavigationGraphs(resDir: File): Boolean {
        if (!resDir.isDirectory) return false
        val navDir = File(resDir, "navigation")
        if (!navDir.isDirectory) return false
        return navDir.listFiles().orEmpty().any { it.isFile && it.extension.equals("xml", ignoreCase = true) }
    }

    /**
     * When a project uses `res/navigation/<graph>.xml` without bundling `androidx.navigation` AAR
     * resources (which normally declare `attr/startDestination`, `attr/destination`, `attr/argType`,
     * etc.), AAPT2 link fails on `app:*` attributes. This scans used `res-auto` attributes and emits
     * a minimal `values/safeargs_nav_attrs.xml` only for attributes not already declared by any
     * AAR resource package or module `res/values/`.
     */
    fun generateMissingNavAttrsResXml(
        navResDirs: List<File>,
        existingResDirs: List<File>,
        outResDir: File
    ): Pair<File?, List<String>> {
        val navXmlFiles = navResDirs.flatMap { resDir ->
            val navDir = File(resDir, "navigation")
            if (navDir.isDirectory) {
                navDir.listFiles().orEmpty().filter { it.isFile && it.extension.equals("xml", ignoreCase = true) }
            } else emptyList()
        }
        if (navXmlFiles.isEmpty()) return null to emptyList()

        val declaredAttrs = mutableSetOf<String>()
        val attrDeclRegex = Regex("""<attr\s+[^>]*\bname\s*=\s*["']([^"']+)["']""")
        for (resDir in existingResDirs) {
            if (!resDir.isDirectory) continue
            resDir.listFiles().orEmpty()
                .filter { it.isDirectory && (it.name == "values" || it.name.startsWith("values-")) }
                .forEach { valuesDir ->
                    valuesDir.listFiles().orEmpty()
                        .filter { it.isFile && it.extension.equals("xml", ignoreCase = true) }
                        .forEach { xml ->
                            val text = runCatching { xml.readText(StandardCharsets.UTF_8) }.getOrNull() ?: return@forEach
                            if (!text.contains("<attr")) return@forEach
                            attrDeclRegex.findAll(text).forEach { m -> declaredAttrs.add(m.groupValues[1]) }
                        }
                }
        }

        val usedAppAttrs = linkedSetOf<String>()
        val dbf = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
            runCatching { setFeature("http://xml.org/sax/features/external-general-entities", false) }
            runCatching { setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
        }
        val db = dbf.newDocumentBuilder()

        fun collectAttrs(el: Element) {
            val attrs = el.attributes
            for (i in 0 until attrs.length) {
                val a = attrs.item(i)
                val ns = a.namespaceURI
                val local = a.localName ?: continue
                if (ns == APP_NS && local !in declaredAttrs) {
                    usedAppAttrs.add(local)
                }
            }
            val children = el.childNodes
            for (i in 0 until children.length) {
                val child = children.item(i) as? Element ?: continue
                collectAttrs(child)
            }
        }

        for (file in navXmlFiles) {
            val doc = runCatching {
                db.parse(InputSource(StringReader(file.readText(StandardCharsets.UTF_8))))
            }.getOrNull() ?: continue
            collectAttrs(doc.documentElement)
        }

        if (usedAppAttrs.isEmpty()) return null to emptyList()

        val knownFormats = mapOf(
            "startDestination" to "reference",
            "destination" to "reference",
            "popUpTo" to "reference",
            "popUpToInclusive" to "boolean",
            "popUpToSaveState" to "boolean",
            "restoreState" to "boolean",
            "launchSingleTop" to "boolean",
            "enterAnim" to "reference",
            "exitAnim" to "reference",
            "popEnterAnim" to "reference",
            "popExitAnim" to "reference",
            "argType" to "string",
            "nullable" to "boolean",
            "defaultNavHost" to "boolean",
            "navGraph" to "reference",
            "graph" to "reference",
            "uri" to "string",
            "mimeType" to "string",
            "action" to "string",
            "route" to "string",
            "data" to "string",
            "dataPattern" to "string",
            "targetPackage" to "string",
            "moduleName" to "string"
        )

        val valuesDir = File(outResDir, "values").apply { mkdirs() }
        val outXml = File(valuesDir, "safeargs_nav_attrs.xml")
        val content = buildString {
            appendLine("<?xml version=\"1.0\" encoding=\"utf-8\"?>")
            appendLine("<resources>")
            usedAppAttrs.sorted().forEach { attr ->
                val format = knownFormats[attr] ?: "string|reference|boolean|integer|float"
                appendLine("    <attr name=\"$attr\" format=\"$format\" />")
            }
            appendLine("</resources>")
        }
        outXml.writeText(content, StandardCharsets.UTF_8)
        return outResDir to usedAppAttrs.sorted()
    }

    fun generate(
        resDir: File,
        namespace: String,
        outJavaDir: File,
        navDirectionsOnClasspath: Boolean
    ): GenerationResult {
        val navDir = File(resDir, "navigation")
        if (!navDir.isDirectory) return GenerationResult(emptyList(), 0, 0, emptyList())
        val xmlFiles = navDir.listFiles().orEmpty()
            .filter { it.isFile && it.extension.equals("xml", ignoreCase = true) }
            .sortedBy { it.name }
        if (xmlFiles.isEmpty()) return GenerationResult(emptyList(), 0, 0, emptyList())

        val dbf = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
            runCatching { setFeature("http://xml.org/sax/features/external-general-entities", false) }
            runCatching { setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
        }
        val builder = dbf.newDocumentBuilder()
        val warnings = mutableListOf<String>()
        val allDestinations = mutableListOf<NavDestination>()
        val destinationsById = linkedMapOf<String, NavDestination>()

        for (file in xmlFiles) {
            val doc = runCatching {
                builder.parse(InputSource(StringReader(file.readText(StandardCharsets.UTF_8))))
            }.getOrElse { err ->
                warnings.add("Skipped navigation XML '${file.name}': ${err.message}")
                continue
            }
            val root = doc.documentElement
            if (root.tagName != "navigation") {
                warnings.add("Skipped '${file.name}': root tag is <${root.tagName}>, expected <navigation>.")
                continue
            }
            collectDestinations(
                element = root,
                graphFileName = file.nameWithoutExtension,
                namespace = namespace,
                isGraphRoot = true,
                outDestinations = allDestinations,
                byId = destinationsById,
                warnings = warnings
            )
        }

        if (allDestinations.isEmpty()) {
            return GenerationResult(emptyList(), 0, 0, warnings)
        }

        val generated = mutableListOf<File>()
        if (!navDirectionsOnClasspath) {
            val navPkgDir = File(outJavaDir, "androidx/navigation").apply { mkdirs() }
            val navDirFile = File(navPkgDir, "NavDirections.java")
            if (!navDirFile.isFile) {
                navDirFile.writeText(emitStandaloneNavDirectionsInterface(), StandardCharsets.UTF_8)
                generated.add(navDirFile)
            }
        }

        var directionsCount = 0
        var argsCount = 0
        val writtenPaths = mutableSetOf<String>()

        for (dest in allDestinations) {
            val pkgDir = File(outJavaDir, dest.packageName.replace('.', File.separatorChar)).apply { mkdirs() }

            if (!dest.isGraphRoot && dest.args.isNotEmpty()) {
                val argsClass = "${dest.simpleClassName}Args"
                val argsFile = File(pkgDir, "$argsClass.java")
                if (writtenPaths.add(argsFile.canonicalPath)) {
                    val code = emitArgsJava(
                        pkg = dest.packageName,
                        className = argsClass,
                        args = dest.args,
                        namespace = namespace
                    )
                    argsFile.writeText(code, StandardCharsets.UTF_8)
                    generated.add(argsFile)
                    argsCount++
                }
            }

            if (dest.actions.isNotEmpty()) {
                val dirClass = "${dest.simpleClassName}Directions"
                val dirFile = File(pkgDir, "$dirClass.java")
                if (writtenPaths.add(dirFile.canonicalPath)) {
                    val code = emitDirectionsJava(
                        pkg = dest.packageName,
                        className = dirClass,
                        actions = dest.actions,
                        destinationsById = destinationsById,
                        namespace = namespace
                    )
                    dirFile.writeText(code, StandardCharsets.UTF_8)
                    generated.add(dirFile)
                    directionsCount++
                }
            }
        }

        return GenerationResult(
            generatedFiles = generated,
            directionsCount = directionsCount,
            argsCount = argsCount,
            warnings = warnings
        )
    }

    private fun collectDestinations(
        element: Element,
        graphFileName: String,
        namespace: String,
        isGraphRoot: Boolean,
        outDestinations: MutableList<NavDestination>,
        byId: MutableMap<String, NavDestination>,
        warnings: MutableList<String>
    ) {
        val rawId = attr(element, ANDROID_NS, "id", "android:id")
        val idName = extractIdName(rawId)
        val rawName = attr(element, ANDROID_NS, "name", "android:name")

        val args = mutableListOf<NavArg>()
        val actions = mutableListOf<NavAction>()
        val childNodes = element.childNodes
        for (i in 0 until childNodes.length) {
            val child = childNodes.item(i) as? Element ?: continue
            when (child.tagName) {
                "argument" -> parseArgument(child, warnings)?.let { args.add(it) }
                "action" -> parseAction(child, warnings)?.let { actions.add(it) }
                "include" -> {
                    val graphRef = attr(child, APP_NS, "graph", "app:graph")
                    if (graphRef.isNotBlank()) {
                        warnings.add("Safe Args <include app:graph=\"$graphRef\"> detected; referenced graph is parsed separately if present in res/navigation/.")
                    }
                }
                "navigation", "fragment", "dialog", "activity" -> {
                    collectDestinations(
                        element = child,
                        graphFileName = graphFileName,
                        namespace = namespace,
                        isGraphRoot = child.tagName == "navigation",
                        outDestinations = outDestinations,
                        byId = byId,
                        warnings = warnings
                    )
                }
            }
        }

        val (pkg, simpleName) = resolveDestinationClass(
            rawName = rawName,
            idName = idName,
            graphFileName = graphFileName,
            namespace = namespace,
            isGraphRoot = isGraphRoot
        )
        val dest = NavDestination(
            idName = idName,
            packageName = pkg,
            simpleClassName = simpleName,
            isGraphRoot = isGraphRoot,
            args = args,
            actions = actions
        )
        outDestinations.add(dest)
        if (!idName.isNullOrBlank()) {
            byId[idName] = dest
        }
    }

    private fun parseAction(el: Element, warnings: MutableList<String>): NavAction? {
        val rawId = attr(el, ANDROID_NS, "id", "android:id")
        val idName = extractIdName(rawId) ?: run {
            warnings.add("Skipped <action> missing valid android:id.")
            return null
        }
        val destRaw = attr(el, APP_NS, "destination", "app:destination")
        val destId = extractIdName(destRaw)
        val actionArgs = mutableListOf<NavArg>()
        val children = el.childNodes
        for (i in 0 until children.length) {
            val child = children.item(i) as? Element ?: continue
            if (child.tagName == "argument") {
                parseArgument(child, warnings)?.let { actionArgs.add(it) }
            }
        }
        return NavAction(idName = idName, destinationId = destId, actionArgs = actionArgs)
    }

    private fun parseArgument(el: Element, warnings: MutableList<String>): NavArg? {
        val rawName = attr(el, ANDROID_NS, "name", "android:name").trim()
        if (rawName.isBlank() || !IDENT_REGEX.matches(rawName)) {
            warnings.add("Skipped <argument> with invalid android:name='$rawName'.")
            return null
        }
        val rawDefault = el.getAttributeNS(ANDROID_NS, "defaultValue").ifEmpty {
            el.getAttribute("android:defaultValue")
        }
        val hasDefault = el.hasAttributeNS(ANDROID_NS, "defaultValue") || el.hasAttribute("android:defaultValue")
        val rawType = attr(el, APP_NS, "argType", "app:argType").trim()
        val nullable = attr(el, APP_NS, "nullable", "app:nullable").equals("true", ignoreCase = true)

        val inferredType = rawType.ifBlank {
            inferArgTypeFromDefault(rawDefault, hasDefault)
        }
        val (kind, javaType, boxedType) = resolveArgJavaType(inferredType, nullable)
        val fieldName = safeFieldName(rawName)
        val pascal = toPascalCase(rawName)
        return NavArg(
            name = rawName,
            javaFieldName = fieldName,
            pascalName = pascal,
            rawArgType = inferredType,
            javaType = javaType,
            boxedType = boxedType,
            isNullable = nullable,
            hasDefaultValue = hasDefault,
            defaultValueRaw = if (hasDefault) rawDefault else null,
            kind = kind
        )
    }

    private fun inferArgTypeFromDefault(defaultVal: String, hasDefault: Boolean): String {
        if (!hasDefault) return "string"
        if (defaultVal == "@null") return "string"
        if (defaultVal.equals("true", ignoreCase = true) || defaultVal.equals("false", ignoreCase = true)) return "boolean"
        if (defaultVal.startsWith("@string/")) return "string"
        if (defaultVal.startsWith("@integer/") || defaultVal.startsWith("@color/") || defaultVal.startsWith("@drawable/") || defaultVal.startsWith("@id/")) return "reference"
        if (defaultVal.endsWith("L") && defaultVal.dropLast(1).toLongOrNull() != null) return "long"
        if (defaultVal.toIntOrNull() != null) return "integer"
        if (defaultVal.toFloatOrNull() != null) return "float"
        return "string"
    }

    private fun resolveArgJavaType(rawType: String, nullable: Boolean): Triple<ArgKind, String, String> {
        return when (rawType) {
            "string" -> Triple(ArgKind.STRING, "String", "String")
            "integer" -> Triple(ArgKind.INT, if (nullable) "Integer" else "int", "Integer")
            "long" -> Triple(ArgKind.LONG, if (nullable) "Long" else "long", "Long")
            "float" -> Triple(ArgKind.FLOAT, if (nullable) "Float" else "float", "Float")
            "boolean" -> Triple(ArgKind.BOOLEAN, if (nullable) "Boolean" else "boolean", "Boolean")
            "reference" -> Triple(ArgKind.REFERENCE, if (nullable) "Integer" else "int", "Integer")
            "string[]" -> Triple(ArgKind.STRING_ARRAY, "String[]", "String[]")
            "integer[]" -> Triple(ArgKind.INT_ARRAY, "int[]", "int[]")
            "long[]" -> Triple(ArgKind.LONG_ARRAY, "long[]", "long[]")
            "float[]" -> Triple(ArgKind.FLOAT_ARRAY, "float[]", "float[]")
            "boolean[]" -> Triple(ArgKind.BOOLEAN_ARRAY, "boolean[]", "boolean[]")
            else -> Triple(ArgKind.CUSTOM_OBJECT, rawType, rawType)
        }
    }

    private fun resolveDestinationClass(
        rawName: String,
        idName: String?,
        graphFileName: String,
        namespace: String,
        isGraphRoot: Boolean
    ): Pair<String, String> {
        if (!isGraphRoot && rawName.isNotBlank()) {
            val fqcn = if (rawName.startsWith(".")) "$namespace$rawName" else rawName
            val lastDot = fqcn.lastIndexOf('.')
            return if (lastDot > 0) {
                fqcn.substring(0, lastDot) to fqcn.substring(lastDot + 1)
            } else {
                namespace to fqcn
            }
        }
        val base = idName ?: graphFileName
        return namespace to toPascalCase(base)
    }

    private fun attr(el: Element, ns: String, local: String, fallback: String): String {
        return el.getAttributeNS(ns, local).ifBlank { el.getAttribute(fallback) }
    }

    private fun extractIdName(raw: String): String? {
        val trimmed = raw.trim()
        val name = when {
            trimmed.startsWith("@+id/") -> trimmed.removePrefix("@+id/")
            trimmed.startsWith("@id/") -> trimmed.removePrefix("@id/")
            else -> return null
        }
        return name.takeIf { IDENT_REGEX.matches(it) }
    }

    private fun toPascalCase(raw: String): String {
        return raw.split(SPLIT_WORDS_REGEX)
            .filter { it.isNotEmpty() }
            .joinToString("") { part ->
                part.replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() }
            }
            .ifBlank { "Destination" }
    }

    private fun toCamelCase(raw: String): String {
        val parts = raw.split(SPLIT_WORDS_REGEX).filter { it.isNotEmpty() }
        if (parts.isEmpty()) return "arg"
        return buildString {
            append(parts.first().replaceFirstChar { it.lowercaseChar() })
            for (i in 1 until parts.size) {
                append(parts[i].replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() })
            }
        }
    }

    private fun safeFieldName(raw: String): String {
        val camel = toCamelCase(raw)
        val cleaned = if (camel.firstOrNull()?.isDigit() == true) "a_$camel" else camel
        return if (cleaned in JAVA_KEYWORDS) "${cleaned}_" else cleaned
    }

    private fun defaultLiteral(arg: NavArg, namespace: String): String {
        val raw = arg.defaultValueRaw ?: return when (arg.kind) {
            ArgKind.INT, ArgKind.REFERENCE -> "0"
            ArgKind.LONG -> "0L"
            ArgKind.FLOAT -> "0.0f"
            ArgKind.BOOLEAN -> "false"
            else -> "null"
        }
        if (raw == "@null") return "null"
        return when (arg.kind) {
            ArgKind.STRING -> "\"${escapeJavaString(raw)}\""
            ArgKind.INT -> raw.toIntOrNull()?.toString() ?: "0"
            ArgKind.LONG -> {
                val cleaned = raw.removeSuffix("L").removeSuffix("l")
                "${cleaned.toLongOrNull() ?: 0L}L"
            }
            ArgKind.FLOAT -> {
                val cleaned = raw.removeSuffix("f").removeSuffix("F")
                "${cleaned.toFloatOrNull() ?: 0.0f}f"
            }
            ArgKind.BOOLEAN -> if (raw.equals("true", ignoreCase = true)) "true" else "false"
            ArgKind.REFERENCE -> {
                if (raw.startsWith("@") && raw.contains('/')) {
                    val type = raw.substring(1, raw.indexOf('/'))
                    val name = raw.substringAfter('/')
                    "$namespace.R.$type.$name"
                } else {
                    raw.toIntOrNull()?.toString() ?: "0"
                }
            }
            else -> "null"
        }
    }

    private fun escapeJavaString(s: String): String = buildString {
        for (c in s) {
            when (c) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> append(c)
            }
        }
    }

    private fun emitStandaloneNavDirectionsInterface(): String = """
        // Auto-generated standalone compatibility interface by ZIP2APK SafeArgsGenerator
        // because androidx.navigation:navigation-common was not present on the compile classpath.
        package androidx.navigation;

        import android.os.Bundle;

        public interface NavDirections {
          int getActionId();
          Bundle getArguments();
        }
    """.trimIndent() + "\n"

    private fun emitBundlePut(indent: String, bundleVar: String, arg: NavArg, valueExpr: String): String = buildString {
        when (arg.kind) {
            ArgKind.STRING -> appendLine("$indent$bundleVar.putString(\"${arg.name}\", $valueExpr);")
            ArgKind.INT, ArgKind.REFERENCE -> appendLine("$indent$bundleVar.putInt(\"${arg.name}\", $valueExpr);")
            ArgKind.LONG -> appendLine("$indent$bundleVar.putLong(\"${arg.name}\", $valueExpr);")
            ArgKind.FLOAT -> appendLine("$indent$bundleVar.putFloat(\"${arg.name}\", $valueExpr);")
            ArgKind.BOOLEAN -> appendLine("$indent$bundleVar.putBoolean(\"${arg.name}\", $valueExpr);")
            ArgKind.STRING_ARRAY -> appendLine("$indent$bundleVar.putStringArray(\"${arg.name}\", $valueExpr);")
            ArgKind.INT_ARRAY -> appendLine("$indent$bundleVar.putIntArray(\"${arg.name}\", $valueExpr);")
            ArgKind.LONG_ARRAY -> appendLine("$indent$bundleVar.putLongArray(\"${arg.name}\", $valueExpr);")
            ArgKind.FLOAT_ARRAY -> appendLine("$indent$bundleVar.putFloatArray(\"${arg.name}\", $valueExpr);")
            ArgKind.BOOLEAN_ARRAY -> appendLine("$indent$bundleVar.putBooleanArray(\"${arg.name}\", $valueExpr);")
            ArgKind.CUSTOM_OBJECT -> {
                appendLine("${indent}if ($valueExpr instanceof android.os.Parcelable) {")
                appendLine("$indent  $bundleVar.putParcelable(\"${arg.name}\", (android.os.Parcelable) $valueExpr);")
                appendLine("${indent}} else if ($valueExpr instanceof java.io.Serializable) {")
                appendLine("$indent  $bundleVar.putSerializable(\"${arg.name}\", (java.io.Serializable) $valueExpr);")
                appendLine("${indent}}")
            }
        }
    }

    private fun emitBundleGet(arg: NavArg, bundleVar: String): String = when (arg.kind) {
        ArgKind.STRING -> "$bundleVar.getString(\"${arg.name}\")"
        ArgKind.INT, ArgKind.REFERENCE -> "$bundleVar.getInt(\"${arg.name}\")"
        ArgKind.LONG -> "$bundleVar.getLong(\"${arg.name}\")"
        ArgKind.FLOAT -> "$bundleVar.getFloat(\"${arg.name}\")"
        ArgKind.BOOLEAN -> "$bundleVar.getBoolean(\"${arg.name}\")"
        ArgKind.STRING_ARRAY -> "$bundleVar.getStringArray(\"${arg.name}\")"
        ArgKind.INT_ARRAY -> "$bundleVar.getIntArray(\"${arg.name}\")"
        ArgKind.LONG_ARRAY -> "$bundleVar.getLongArray(\"${arg.name}\")"
        ArgKind.FLOAT_ARRAY -> "$bundleVar.getFloatArray(\"${arg.name}\")"
        ArgKind.BOOLEAN_ARRAY -> "$bundleVar.getBooleanArray(\"${arg.name}\")"
        ArgKind.CUSTOM_OBJECT -> "(${arg.javaType}) $bundleVar.get(\"${arg.name}\")"
    }

    private fun emitArgsJava(
        pkg: String,
        className: String,
        args: List<NavArg>,
        namespace: String
    ): String = buildString {
        appendLine("// Auto-generated on-device by ZIP2APK SafeArgsGenerator.")
        appendLine("package $pkg;")
        appendLine()
        appendLine("import android.os.Bundle;")
        appendLine("import java.util.HashMap;")
        appendLine("import java.util.Objects;")
        appendLine()
        appendLine("public class $className {")
        appendLine("  private final HashMap<String, Object> arguments = new HashMap<String, Object>();")
        appendLine()
        appendLine("  private $className() {}")
        appendLine()
        appendLine("  private $className(HashMap<String, Object> argumentsMap) {")
        appendLine("    this.arguments.putAll(argumentsMap);")
        appendLine("  }")
        appendLine()
        appendLine("  public static $className fromBundle(Bundle bundle) {")
        appendLine("    $className result = new $className();")
        appendLine("    bundle.setClassLoader($className.class.getClassLoader());")
        for (arg in args) {
            appendLine("    if (bundle.containsKey(\"${arg.name}\")) {")
            appendLine("      ${arg.javaType} ${arg.javaFieldName} = ${emitBundleGet(arg, "bundle")};")
            if (!arg.isNullable && arg.javaType == arg.boxedType) {
                appendLine("      if (${arg.javaFieldName} == null) {")
                appendLine("        throw new IllegalArgumentException(\"Argument \\\"${arg.name}\\\" is marked as non-null but was passed a null value.\");")
                appendLine("      }")
            }
            appendLine("      result.arguments.put(\"${arg.name}\", ${arg.javaFieldName});")
            appendLine("    } else {")
            if (arg.hasDefaultValue) {
                appendLine("      result.arguments.put(\"${arg.name}\", ${defaultLiteral(arg, namespace)});")
            } else {
                appendLine("      throw new IllegalArgumentException(\"Required argument \\\"${arg.name}\\\" is missing and does not have an android:defaultValue\");")
            }
            appendLine("    }")
        }
        appendLine("    return result;")
        appendLine("  }")
        appendLine()
        for (arg in args) {
            appendLine("  public ${arg.javaType} get${arg.pascalName}() {")
            appendLine("    return (${arg.boxedType}) arguments.get(\"${arg.name}\");")
            appendLine("  }")
            appendLine()
        }
        appendLine("  public Bundle toBundle() {")
        appendLine("    Bundle result = new Bundle();")
        for (arg in args) {
            appendLine("    if (arguments.containsKey(\"${arg.name}\")) {")
            appendLine("      ${arg.javaType} ${arg.javaFieldName} = (${arg.boxedType}) arguments.get(\"${arg.name}\");")
            append(emitBundlePut("      ", "result", arg, arg.javaFieldName))
            if (arg.hasDefaultValue) {
                appendLine("    } else {")
                append(emitBundlePut("      ", "result", arg, defaultLiteral(arg, namespace)))
            }
            appendLine("    }")
        }
        appendLine("    return result;")
        appendLine("  }")
        appendLine()
        appendLine("  @Override")
        appendLine("  public boolean equals(Object object) {")
        appendLine("    if (this == object) return true;")
        appendLine("    if (object == null || getClass() != object.getClass()) return false;")
        appendLine("    $className that = ($className) object;")
        for (arg in args) {
            appendLine("    if (arguments.containsKey(\"${arg.name}\") != that.arguments.containsKey(\"${arg.name}\")) return false;")
            appendLine("    if (!Objects.equals(get${arg.pascalName}(), that.get${arg.pascalName}())) return false;")
        }
        appendLine("    return true;")
        appendLine("  }")
        appendLine()
        appendLine("  @Override")
        appendLine("  public int hashCode() {")
        val hashArgs = args.joinToString(", ") { "get${it.pascalName}()" }
        appendLine("    return Objects.hash($hashArgs);")
        appendLine("  }")
        appendLine()
        appendLine("  @Override")
        appendLine("  public String toString() {")
        val strParts = args.joinToString(" + \", \" + ") { "\"${it.javaFieldName}=\" + get${it.pascalName}()" }
        appendLine("    return \"$className{\" + $strParts + \"}\";")
        appendLine("  }")
        appendLine()
        appendLine("  public static final class Builder {")
        appendLine("    private final HashMap<String, Object> arguments = new HashMap<String, Object>();")
        appendLine()
        val requiredArgs = args.filter { !it.hasDefaultValue }
        val ctorParams = requiredArgs.joinToString(", ") { "${it.javaType} ${it.javaFieldName}" }
        appendLine("    public Builder($ctorParams) {")
        for (arg in requiredArgs) {
            if (!arg.isNullable && arg.javaType == arg.boxedType) {
                appendLine("      if (${arg.javaFieldName} == null) {")
                appendLine("        throw new IllegalArgumentException(\"Argument \\\"${arg.name}\\\" is marked as non-null but was passed a null value.\");")
                appendLine("      }")
            }
            appendLine("      this.arguments.put(\"${arg.name}\", ${arg.javaFieldName});")
        }
        appendLine("    }")
        appendLine()
        appendLine("    public Builder($className original) {")
        appendLine("      this.arguments.putAll(original.arguments);")
        appendLine("    }")
        appendLine()
        appendLine("    public $className build() {")
        appendLine("      return new $className(arguments);")
        appendLine("    }")
        appendLine()
        for (arg in args) {
            appendLine("    public Builder set${arg.pascalName}(${arg.javaType} ${arg.javaFieldName}) {")
            if (!arg.isNullable && arg.javaType == arg.boxedType) {
                appendLine("      if (${arg.javaFieldName} == null) {")
                appendLine("        throw new IllegalArgumentException(\"Argument \\\"${arg.name}\\\" is marked as non-null but was passed a null value.\");")
                appendLine("      }")
            }
            appendLine("      this.arguments.put(\"${arg.name}\", ${arg.javaFieldName});")
            appendLine("      return this;")
            appendLine("    }")
            appendLine()
        }
        appendLine("  }")
        appendLine("}")
    }

    private fun emitDirectionsJava(
        pkg: String,
        className: String,
        actions: List<NavAction>,
        destinationsById: Map<String, NavDestination>,
        namespace: String
    ): String = buildString {
        appendLine("// Auto-generated on-device by ZIP2APK SafeArgsGenerator.")
        appendLine("package $pkg;")
        appendLine()
        appendLine("import android.os.Bundle;")
        appendLine("import androidx.navigation.NavDirections;")
        appendLine("import $namespace.R;")
        appendLine("import java.util.HashMap;")
        appendLine("import java.util.Objects;")
        appendLine()
        appendLine("public class $className {")
        appendLine("  private $className() {}")
        appendLine()

        for (action in actions) {
            val targetArgs = mergeActionArgs(action, destinationsById)
            val methodName = toCamelCase(action.idName)
            val actionClassName = toPascalCase(action.idName)
            val requiredArgs = targetArgs.filter { !it.hasDefaultValue }

            if (targetArgs.isEmpty()) {
                appendLine("  public static NavDirections $methodName() {")
                appendLine("    return new NavDirections() {")
                appendLine("      @Override public int getActionId() { return R.id.${action.idName}; }")
                appendLine("      @Override public Bundle getArguments() { return new Bundle(); }")
                appendLine("    };")
                appendLine("  }")
                appendLine()
            } else {
                val reqParams = requiredArgs.joinToString(", ") { "${it.javaType} ${it.javaFieldName}" }
                val reqCallArgs = requiredArgs.joinToString(", ") { it.javaFieldName }
                appendLine("  public static $actionClassName $methodName($reqParams) {")
                appendLine("    return new $actionClassName($reqCallArgs);")
                appendLine("  }")
                appendLine()
                if (targetArgs.size > requiredArgs.size) {
                    val allParams = targetArgs.joinToString(", ") { "${it.javaType} ${it.javaFieldName}" }
                    appendLine("  public static $actionClassName $methodName($allParams) {")
                    appendLine("    $actionClassName result = new $actionClassName($reqCallArgs);")
                    for (opt in targetArgs.filter { it.hasDefaultValue }) {
                        appendLine("    result.set${opt.pascalName}(${opt.javaFieldName});")
                    }
                    appendLine("    return result;")
                    appendLine("  }")
                    appendLine()
                }

                appendLine("  public static class $actionClassName implements NavDirections {")
                appendLine("    private final HashMap<String, Object> arguments = new HashMap<String, Object>();")
                appendLine()
                appendLine("    private $actionClassName($reqParams) {")
                for (arg in requiredArgs) {
                    if (!arg.isNullable && arg.javaType == arg.boxedType) {
                        appendLine("      if (${arg.javaFieldName} == null) {")
                        appendLine("        throw new IllegalArgumentException(\"Argument \\\"${arg.name}\\\" is marked as non-null but was passed a null value.\");")
                        appendLine("      }")
                    }
                    appendLine("      this.arguments.put(\"${arg.name}\", ${arg.javaFieldName});")
                }
                appendLine("    }")
                appendLine()
                for (arg in targetArgs) {
                    appendLine("    public $actionClassName set${arg.pascalName}(${arg.javaType} ${arg.javaFieldName}) {")
                    if (!arg.isNullable && arg.javaType == arg.boxedType) {
                        appendLine("      if (${arg.javaFieldName} == null) {")
                        appendLine("        throw new IllegalArgumentException(\"Argument \\\"${arg.name}\\\" is marked as non-null but was passed a null value.\");")
                        appendLine("      }")
                    }
                    appendLine("      this.arguments.put(\"${arg.name}\", ${arg.javaFieldName});")
                    appendLine("      return this;")
                    appendLine("    }")
                    appendLine()
                    appendLine("    public ${arg.javaType} get${arg.pascalName}() {")
                    appendLine("      return (${arg.boxedType}) arguments.get(\"${arg.name}\");")
                    appendLine("    }")
                    appendLine()
                }
                appendLine("    @Override")
                appendLine("    public int getActionId() {")
                appendLine("      return R.id.${action.idName};")
                appendLine("    }")
                appendLine()
                appendLine("    @Override")
                appendLine("    public Bundle getArguments() {")
                appendLine("      Bundle result = new Bundle();")
                for (arg in targetArgs) {
                    appendLine("      if (arguments.containsKey(\"${arg.name}\")) {")
                    appendLine("        ${arg.javaType} ${arg.javaFieldName} = (${arg.boxedType}) arguments.get(\"${arg.name}\");")
                    append(emitBundlePut("        ", "result", arg, arg.javaFieldName))
                    if (arg.hasDefaultValue) {
                        appendLine("      } else {")
                        append(emitBundlePut("        ", "result", arg, defaultLiteral(arg, namespace)))
                    }
                    appendLine("      }")
                }
                appendLine("      return result;")
                appendLine("    }")
                appendLine()
                appendLine("    @Override")
                appendLine("    public boolean equals(Object object) {")
                appendLine("      if (this == object) return true;")
                appendLine("      if (object == null || getClass() != object.getClass()) return false;")
                appendLine("      $actionClassName that = ($actionClassName) object;")
                for (arg in targetArgs) {
                    appendLine("      if (!Objects.equals(get${arg.pascalName}(), that.get${arg.pascalName}())) return false;")
                }
                appendLine("      return getActionId() == that.getActionId();")
                appendLine("    }")
                appendLine()
                appendLine("    @Override")
                appendLine("    public int hashCode() {")
                val hashExpr = (targetArgs.map { "get${it.pascalName}()" } + "getActionId()").joinToString(", ")
                appendLine("      return Objects.hash($hashExpr);")
                appendLine("    }")
                appendLine("  }")
                appendLine()
            }
        }
        appendLine("}")
    }

    private fun mergeActionArgs(
        action: NavAction,
        destinationsById: Map<String, NavDestination>
    ): List<NavArg> {
        val merged = linkedMapOf<String, NavArg>()
        action.destinationId?.let { destId ->
            destinationsById[destId]?.args?.forEach { arg ->
                merged[arg.name] = arg
            }
        }
        // Action-level arguments override destination defaults/types if redeclared
        action.actionArgs.forEach { arg ->
            merged[arg.name] = arg
        }
        return merged.values.toList()
    }
}
