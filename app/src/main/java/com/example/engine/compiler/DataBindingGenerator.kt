package com.example.engine.compiler

import org.w3c.dom.Document
import org.w3c.dom.Element
import org.w3c.dom.Node
import java.io.File
import java.io.StringReader
import java.io.StringWriter
import java.nio.charset.StandardCharsets
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.transform.OutputKeys
import javax.xml.transform.TransformerFactory
import javax.xml.transform.dom.DOMSource
import javax.xml.transform.stream.StreamResult
import org.xml.sax.InputSource

/**
 * Pure on-device DataBinding layout preprocessor & Java binding class generator
 * (zero kapt/KSP, zero external Gradle daemon).
 *
 * For every `<layout>` XML under `res/layout` and `res/layout-*`:
 * 1. Parses `<data>` `<import>` and `<variable>` declarations (including optional `class="..."`).
 * 2. Captures one-way `@{...}` binding expressions on view attributes, generating synthetic
 *    view IDs only when a bound widget has no `android:id`.
 * 3. Strips `<layout>`, `<data>`, and `@{...}`/`@={...}` expressions into a staged `res/` tree
 *    so `aapt2 compile` produces valid Android resources without DataBinding compiler errors.
 * 4. Emits `<bindingPkg>.<LayoutName>Binding.java` with typed view fields, `set<Var>`/`get<Var>`,
 *    `executeBindings()`, `getRoot()`, `inflate(...)`, and `bind(View)`.
 *
 * Honestly reports unsupported kapt-dependent features (two-way `@={...}` and custom
 * `@BindingAdapter` attributes) in [GenerationResult.warnings] and [GenerationResult.unsupportedFeatures].
 */
object DataBindingGenerator {

    private const val ANDROID_NS = "http://schemas.android.com/apk/res/android"
    private const val TOOLS_NS = "http://schemas.android.com/tools"

    data class GenerationResult(
        val stagedResDir: File?,
        val generatedFiles: List<File>,
        val dataBoundLayoutCount: Int,
        val bindingsGeneratedCount: Int,
        val warnings: List<String>,
        val unsupportedFeatures: List<String>
    )

    private data class DataImport(
        val fqcn: String,
        val alias: String
    )

    private data class DataVariable(
        val name: String,
        val pascalName: String,
        val rawType: String,
        val resolvedType: String
    )

    private data class BoundAttr(
        val viewFieldName: String,
        val viewIdName: String,
        val viewType: String,
        val attrLocalName: String,
        val attrFullName: String,
        val expression: String,
        val isTwoWay: Boolean
    )

    private data class ViewField(
        val idName: String,
        val fieldName: String,
        val typeName: String,
        val isIncludeBinding: Boolean
    )

    private data class ParsedDataLayout(
        val layoutName: String,
        val customPackage: String,
        val customClassName: String,
        val rootType: String,
        val imports: List<DataImport>,
        val variables: List<DataVariable>,
        val fields: List<ViewField>,
        val boundAttrs: List<BoundAttr>,
        val strippedDoc: Document
    )

    private val SUPPORTED_BIND_ATTRS = setOf(
        "text", "hint", "contentDescription", "visibility", "enabled",
        "checked", "selected", "clickable", "alpha", "progress", "max", "onClick"
    )

    private val ANDROID_WIDGETS = setOf(
        "Button", "CheckBox", "CheckedTextView", "CompoundButton", "EditText",
        "FrameLayout", "GridLayout", "HorizontalScrollView", "ImageButton", "ImageView",
        "LinearLayout", "ListView", "ProgressBar", "RadioButton", "RadioGroup",
        "RatingBar", "RelativeLayout", "ScrollView", "SearchView", "SeekBar",
        "Space", "Spinner", "Switch", "TableLayout", "TableRow", "TextView",
        "ToggleButton", "Toolbar", "VideoView"
    )

    private val ANDROID_VIEWS = setOf("SurfaceView", "TextureView", "View", "ViewGroup", "ViewStub")
    private val ANDROID_WEBKIT = setOf("WebView")

    private val JAVA_KEYWORDS = setOf(
        "abstract", "assert", "boolean", "break", "byte", "case", "catch", "char", "class",
        "const", "continue", "default", "do", "double", "else", "enum", "extends", "final",
        "finally", "float", "for", "goto", "if", "implements", "import", "instanceof", "int",
        "interface", "long", "native", "new", "package", "private", "protected", "public",
        "return", "short", "static", "strictfp", "super", "switch", "synchronized", "this",
        "throw", "throws", "transient", "try", "void", "volatile", "while", "var"
    )

    private val EXPR_IDENT_REGEX by lazy { Regex("""^[A-Za-z_][A-Za-z0-9_]*$""") }
    private val EXPR_PROP_REGEX by lazy { Regex("""^([A-Za-z_][A-Za-z0-9_]*)\.([A-Za-z_][A-Za-z0-9_]*)$""") }
    private val EXPR_CALL_REGEX by lazy { Regex("""^([A-Za-z_][A-Za-z0-9_]*)\.([A-Za-z_][A-Za-z0-9_]*)\(\)$""") }
    private val EXPR_TERNARY_REGEX by lazy { Regex("""^([^?]+)\?([^:]+):(.+)$""") }
    private val EXPR_LAMBDA_REGEX by lazy { Regex("""^\(\s*\)\s*->\s*([A-Za-z_][A-Za-z0-9_]*)\.([A-Za-z_][A-Za-z0-9_]*)\(\s*\)$""") }
    private val EXPR_METHOD_REF_REGEX by lazy { Regex("""^([A-Za-z_][A-Za-z0-9_]*)::([A-Za-z_][A-Za-z0-9_]*)$""") }
    private val SPLIT_WORDS_REGEX by lazy { Regex("""[_\-.]+""") }

    fun hasDataBindingLayouts(resDir: File): Boolean {
        if (!resDir.isDirectory) return false
        return resDir.listFiles().orEmpty()
            .filter { it.isDirectory && (it.name == "layout" || it.name.startsWith("layout-")) }
            .any { dir ->
                dir.listFiles().orEmpty().any { f ->
                    f.isFile && f.extension.equals("xml", ignoreCase = true) &&
                        runCatching { f.readText(StandardCharsets.UTF_8).contains("<layout") }.getOrDefault(false)
                }
            }
    }

    fun process(
        resDir: File,
        namespace: String,
        stagedResDir: File,
        outJavaDir: File,
        implementViewBindingInterface: Boolean = false,
        sourceRoots: List<File> = emptyList()
    ): GenerationResult {
        if (!resDir.isDirectory) {
            return GenerationResult(null, emptyList(), 0, 0, emptyList(), emptyList())
        }
        val layoutFiles = resDir.listFiles().orEmpty()
            .filter { it.isDirectory && (it.name == "layout" || it.name.startsWith("layout-")) }
            .flatMap { dir ->
                dir.listFiles().orEmpty()
                    .filter { it.isFile && it.extension.equals("xml", ignoreCase = true) }
            }
            .sortedBy { it.path }

        val dataLayoutFiles = layoutFiles.filter { f ->
            runCatching {
                val txt = f.readText(StandardCharsets.UTF_8)
                txt.contains("<layout") && Regex("""<layout(?:\s|>)""").containsMatchIn(txt)
            }.getOrDefault(false)
        }

        if (dataLayoutFiles.isEmpty()) {
            return GenerationResult(null, emptyList(), 0, 0, emptyList(), emptyList())
        }

        val memberIndex = indexProjectSourceMembers(sourceRoots)

        // Stage a complete copy of resDir so AAPT2 compiles unmodified non-layout resources plus stripped layouts.
        stagedResDir.deleteRecursively()
        stagedResDir.mkdirs()
        resDir.copyRecursively(stagedResDir, overwrite = true)

        val dbf = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
            runCatching { setFeature("http://xml.org/sax/features/external-general-entities", false) }
            runCatching { setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
        }
        val docBuilder = dbf.newDocumentBuilder()
        val bindingPkg = "$namespace.databinding"
        val warnings = mutableListOf<String>()
        val unsupported = mutableListOf<String>()
        val generated = mutableListOf<File>()
        val writtenClassPaths = mutableSetOf<String>()

        var processedCount = 0
        var bindingCount = 0

        for (file in dataLayoutFiles) {
            val relPath = file.relativeTo(resDir).invariantSeparatorsPath
            val layoutName = file.nameWithoutExtension
            val doc = runCatching {
                docBuilder.parse(InputSource(StringReader(file.readText(StandardCharsets.UTF_8))))
            }.getOrElse { err ->
                warnings.add("Skipped DataBinding layout '$relPath': ${err.message}")
                continue
            }
            val root = doc.documentElement
            if (root.tagName != "layout") continue

            val parsed = parseAndStripDataLayout(
                root = root,
                doc = doc,
                layoutName = layoutName,
                defaultBindingPkg = bindingPkg,
                docBuilder = docBuilder,
                warnings = warnings,
                unsupported = unsupported
            ) ?: continue

            // Write stripped layout XML into stagedResDir
            val stagedFile = File(stagedResDir, relPath)
            stagedFile.parentFile?.mkdirs()
            stagedFile.writeText(serializeDocument(parsed.strippedDoc), StandardCharsets.UTF_8)
            processedCount++

            // Write binding Java class (only once for default layout; variants share same binding class)
            val pkgDir = File(outJavaDir, parsed.customPackage.replace('.', File.separatorChar)).apply { mkdirs() }
            val javaFile = File(pkgDir, "${parsed.customClassName}.java")
            if (writtenClassPaths.add(javaFile.canonicalPath)) {
                val javaCode = emitDataBindingJava(
                    namespace = namespace,
                    parsed = parsed,
                    implementViewBindingInterface = implementViewBindingInterface,
                    memberIndex = memberIndex
                )
                javaFile.writeText(javaCode, StandardCharsets.UTF_8)
                generated.add(javaFile)
                bindingCount++
            }
        }

        return GenerationResult(
            stagedResDir = stagedResDir,
            generatedFiles = generated,
            dataBoundLayoutCount = processedCount,
            bindingsGeneratedCount = bindingCount,
            warnings = warnings,
            unsupportedFeatures = unsupported.distinct()
        )
    }

    private fun parseAndStripDataLayout(
        root: Element,
        doc: Document,
        layoutName: String,
        defaultBindingPkg: String,
        docBuilder: javax.xml.parsers.DocumentBuilder,
        warnings: MutableList<String>,
        unsupported: MutableList<String>
    ): ParsedDataLayout? {
        var dataElement: Element? = null
        var viewRoot: Element? = null
        val rootChildren = root.childNodes
        for (i in 0 until rootChildren.length) {
            val child = rootChildren.item(i) as? Element ?: continue
            if (child.tagName == "data" && dataElement == null) {
                dataElement = child
            } else if (viewRoot == null) {
                viewRoot = child
            }
        }
        if (viewRoot == null) {
            warnings.add("DataBinding layout '$layoutName.xml' has no root View element.")
            return null
        }

        // Preserve xmlns:* declarations from <layout> onto the inner view root.
        val rootAttrs = root.attributes
        val xmlnsAttrs = mutableListOf<Pair<String, String>>()
        for (i in 0 until rootAttrs.length) {
            val a = rootAttrs.item(i)
            if (a.nodeName == "xmlns" || a.nodeName.startsWith("xmlns:")) {
                xmlnsAttrs.add(a.nodeName to a.nodeValue)
            }
        }

        val imports = mutableListOf<DataImport>()
        val variables = mutableListOf<DataVariable>()
        var customClassAttr = ""
        if (dataElement != null) {
            customClassAttr = dataElement.getAttribute("class").trim()
            val dChildren = dataElement.childNodes
            for (i in 0 until dChildren.length) {
                val child = dChildren.item(i) as? Element ?: continue
                when (child.tagName) {
                    "import" -> {
                        val type = child.getAttribute("type").trim()
                        val alias = child.getAttribute("alias").trim().ifBlank { type.substringAfterLast('.') }
                        if (type.isNotBlank() && alias.isNotBlank()) {
                            imports.add(DataImport(fqcn = type, alias = alias))
                        }
                    }
                    "variable" -> {
                        val name = child.getAttribute("name").trim()
                        val rawType = child.getAttribute("type").trim()
                        if (name.isNotBlank() && rawType.isNotBlank()) {
                            val resolved = resolveDataType(rawType, imports)
                            variables.add(
                                DataVariable(
                                    name = name,
                                    pascalName = toPascalCase(name),
                                    rawType = rawType,
                                    resolvedType = resolved
                                )
                            )
                        }
                    }
                }
            }
        }

        val (customPkg, customClassName) = resolveBindingClassName(
            customClassAttr = customClassAttr,
            layoutName = layoutName,
            defaultBindingPkg = defaultBindingPkg
        )

        val strippedDoc = docBuilder.newDocument()
        val importedViewRoot = strippedDoc.importNode(viewRoot, true) as Element
        strippedDoc.appendChild(importedViewRoot)
        for ((nsName, nsValue) in xmlnsAttrs) {
            if (!importedViewRoot.hasAttribute(nsName)) {
                importedViewRoot.setAttribute(nsName, nsValue)
            }
        }

        val fields = mutableListOf<ViewField>()
        val usedIds = mutableSetOf<String>()
        val usedFieldNames = mutableSetOf("rootView")
        val boundAttrs = mutableListOf<BoundAttr>()
        var syntheticCounter = 1

        fun uniqueFieldName(idName: String): String {
            var candidate = safeFieldName(idName)
            var suffix = 2
            while (!usedFieldNames.add(candidate)) {
                candidate = "${safeFieldName(idName)}$suffix"
                suffix++
            }
            return candidate
        }

        fun walk(el: Element, isRoot: Boolean) {
            val tag = el.tagName
            val attrsToRemove = mutableListOf<String>()
            val pendingExprs = mutableListOf<Triple<String, String, String>>() // local, full, rawValue

            val attrs = el.attributes
            for (i in 0 until attrs.length) {
                val a = attrs.item(i)
                val value = a.nodeValue?.trim().orEmpty()
                if ((value.startsWith("@{") || value.startsWith("@={")) && value.endsWith("}")) {
                    val local = a.localName ?: a.nodeName.substringAfter(':')
                    attrsToRemove.add(a.nodeName)
                    pendingExprs.add(Triple(local, a.nodeName, value))
                }
            }
            for (name in attrsToRemove) {
                el.removeAttribute(name)
            }

            val rawId = el.getAttributeNS(ANDROID_NS, "id").ifBlank { el.getAttribute("android:id") }
            var idName = extractIdName(rawId)
            val hasExprs = pendingExprs.isNotEmpty()
            if (idName == null && hasExprs && !isRoot) {
                idName = "db_view_${layoutName}_${syntheticCounter++}"
                el.setAttributeNS(ANDROID_NS, "android:id", "@+id/$idName")
                if (!importedViewRoot.hasAttribute("xmlns:android")) {
                    importedViewRoot.setAttribute("xmlns:android", ANDROID_NS)
                }
            }

            val viewType = resolveViewType(el)
            val fieldName: String? = if (!isRoot && idName != null && tag != "requestFocus" && tag != "tag") {
                if (usedIds.add(idName)) {
                    val fn = uniqueFieldName(idName)
                    fields.add(
                        ViewField(
                            idName = idName,
                            fieldName = fn,
                            typeName = if (tag == "include") {
                                val inc = el.getAttribute("layout").removePrefix("@layout/")
                                if (inc.isNotBlank()) "$defaultBindingPkg.${toPascalCase(inc)}Binding" else "android.view.View"
                            } else viewType,
                            isIncludeBinding = tag == "include" && el.getAttribute("layout").startsWith("@layout/")
                        )
                    )
                    fn
                } else {
                    fields.firstOrNull { it.idName == idName }?.fieldName
                }
            } else if (isRoot) {
                "rootView"
            } else {
                null
            }

            for ((local, full, rawVal) in pendingExprs) {
                val isTwoWay = rawVal.startsWith("@={")
                val innerExpr = if (isTwoWay) {
                    rawVal.removePrefix("@={").removeSuffix("}").trim()
                } else {
                    rawVal.removePrefix("@{").removeSuffix("}").trim()
                }
                if (isTwoWay) {
                    val isSupportedTwoWayAttr = local in setOf("text", "checked", "progress")
                    if (!isSupportedTwoWayAttr) {
                        unsupported.add("Two-way binding '$full=\"$rawVal\"' in '$layoutName.xml' requires kapt/InverseBindingAdapter; applied as one-way best-effort.")
                    } else {
                        unsupported.add("Two-way binding '$full=\"$rawVal\"' in '$layoutName.xml': wired on-device listener when target property has a mutable setter (read-only properties fall back to one-way).")
                    }
                }
                if (local !in SUPPORTED_BIND_ATTRS || (!full.startsWith("android:") && full != local)) {
                    unsupported.add("Custom DataBinding attribute '$full=\"$rawVal\"' in '$layoutName.xml' may require a @BindingAdapter (not executed on-device).")
                } else if (fieldName != null) {
                    boundAttrs.add(
                        BoundAttr(
                            viewFieldName = fieldName,
                            viewIdName = idName ?: "",
                            viewType = viewType,
                            attrLocalName = local,
                            attrFullName = full,
                            expression = innerExpr,
                            isTwoWay = isTwoWay
                        )
                    )
                }
            }

            val children = el.childNodes
            for (i in 0 until children.length) {
                val child = children.item(i) as? Element ?: continue
                walk(child, isRoot = false)
            }
        }

        // Remove tools:context ignore noise? Keep harmless tools attrs as AAPT2 ignores tools:
        walk(importedViewRoot, isRoot = true)

        return ParsedDataLayout(
            layoutName = layoutName,
            customPackage = customPkg,
            customClassName = customClassName,
            rootType = resolveViewType(importedViewRoot),
            imports = imports,
            variables = variables,
            fields = fields,
            boundAttrs = boundAttrs,
            strippedDoc = strippedDoc
        )
    }

    private fun resolveBindingClassName(
        customClassAttr: String,
        layoutName: String,
        defaultBindingPkg: String
    ): Pair<String, String> {
        if (customClassAttr.isBlank()) {
            return defaultBindingPkg to "${toPascalCase(layoutName)}Binding"
        }
        return when {
            customClassAttr.startsWith(".") -> defaultBindingPkg to customClassAttr.removePrefix(".")
            '.' in customClassAttr -> {
                val lastDot = customClassAttr.lastIndexOf('.')
                customClassAttr.substring(0, lastDot) to customClassAttr.substring(lastDot + 1)
            }
            else -> defaultBindingPkg to customClassAttr
        }
    }

    private fun resolveDataType(rawType: String, imports: List<DataImport>): String {
        val trimmed = rawType.trim()
        imports.firstOrNull { it.alias == trimmed }?.let { return it.fqcn }
        return when (trimmed) {
            "String" -> "java.lang.String"
            "Boolean" -> "java.lang.Boolean"
            "Integer" -> "java.lang.Integer"
            "Long" -> "java.lang.Long"
            "Float" -> "java.lang.Float"
            "Double" -> "java.lang.Double"
            "CharSequence" -> "java.lang.CharSequence"
            "View" -> "android.view.View"
            else -> trimmed
        }
    }

    private data class SourceMemberIndex(
        val getterMethodByClassAndProp: Map<Pair<String, String>, String>,
        val setterMethodByClassAndProp: Map<Pair<String, String>, String>,
        val fieldNamesByClassAndProp: Set<Pair<String, String>>
    ) {
        fun accessExpr(ownerType: String, ownerVar: String, prop: String): String {
            val simple = ownerType.substringAfterLast('.').substringBefore('<')
            val pascal = toPascalCase(prop)
            val mappedGetter = getterMethodByClassAndProp[simple to prop]
                ?: getterMethodByClassAndProp[simple to "is$pascal"]
            return when {
                mappedGetter != null -> "$ownerVar.$mappedGetter()"
                (simple to prop) in fieldNamesByClassAndProp -> "$ownerVar.$prop"
                else -> "$ownerVar.get$pascal()"
            }
        }

        fun setterMethod(ownerType: String, prop: String): String? {
            val simple = ownerType.substringAfterLast('.').substringBefore('<')
            return setterMethodByClassAndProp[simple to prop]
        }
    }

    private fun indexProjectSourceMembers(sourceRoots: List<File>): SourceMemberIndex {
        val getters = mutableMapOf<Pair<String, String>, String>()
        val setters = mutableMapOf<Pair<String, String>, String>()
        val fields = mutableSetOf<Pair<String, String>>()
        val classRegex = Regex("""\bclass\s+([A-Za-z_][A-Za-z0-9_]*)""")
        val ktPropRegex = Regex("""\b(val|var)\s+([A-Za-z_][A-Za-z0-9_]*)\s*:\s*([A-Za-z0-9_.<>?]+)""")
        val javaGetterRegex = Regex("""\b(get|is)([A-Z][A-Za-z0-9_]*)\s*\(\s*\)""")
        val javaSetterRegex = Regex("""\bpublic\s+void\s+(set([A-Z][A-Za-z0-9_]*))\s*\(""")
        val javaFieldRegex = Regex("""\bpublic\s+(?:final\s+)?[A-Za-z0-9_.<>]+\s+([a-z][A-Za-z0-9_]*)\s*[=;]""")

        for (root in sourceRoots) {
            if (!root.isDirectory) continue
            root.walkTopDown().filter { it.isFile && (it.extension == "kt" || it.extension == "java") }.forEach { f ->
                val text = runCatching { f.readText(StandardCharsets.UTF_8) }.getOrNull() ?: return@forEach
                val cls = classRegex.find(text)?.groupValues?.getOrNull(1) ?: return@forEach
                if (f.extension == "kt") {
                    ktPropRegex.findAll(text).forEach { m ->
                        val isVar = m.groupValues[1] == "var"
                        val propName = m.groupValues[2]
                        if (propName.startsWith("is") && propName.length > 2 && propName[2].isUpperCase()) {
                            getters[cls to propName] = propName
                            val stripped = propName.substring(2).replaceFirstChar { it.lowercaseChar() }
                            getters.putIfAbsent(cls to stripped, propName)
                            if (isVar) {
                                val setterName = "set${propName.substring(2)}"
                                setters[cls to propName] = setterName
                                setters.putIfAbsent(cls to stripped, setterName)
                            }
                        } else {
                            getters[cls to propName] = "get${toPascalCase(propName)}"
                            if (isVar) {
                                setters[cls to propName] = "set${toPascalCase(propName)}"
                            }
                        }
                    }
                } else {
                    javaGetterRegex.findAll(text).forEach { m ->
                        val prefix = m.groupValues[1]
                        val suffix = m.groupValues[2]
                        val prop = suffix.replaceFirstChar { it.lowercaseChar() }
                        getters[cls to prop] = "$prefix$suffix"
                        if (prefix == "is") {
                            getters[cls to "is$suffix"] = "is$suffix"
                        }
                    }
                    javaSetterRegex.findAll(text).forEach { m ->
                        val fullSetter = m.groupValues[1]
                        val suffix = m.groupValues[2]
                        val prop = suffix.replaceFirstChar { it.lowercaseChar() }
                        setters[cls to prop] = fullSetter
                    }
                    javaFieldRegex.findAll(text).forEach { m ->
                        fields.add(cls to m.groupValues[1])
                    }
                }
            }
        }
        return SourceMemberIndex(getters, setters, fields)
    }

    private fun emitDataBindingJava(
        namespace: String,
        parsed: ParsedDataLayout,
        implementViewBindingInterface: Boolean,
        memberIndex: SourceMemberIndex
    ): String = buildString {
        val varMap = parsed.variables.associateBy { it.name }
        val implClause = if (implementViewBindingInterface) " implements ViewBinding" else ""

        appendLine("// Auto-generated on-device by ZIP2APK DataBindingGenerator.")
        appendLine("package ${parsed.customPackage};")
        appendLine()
        appendLine("import android.view.LayoutInflater;")
        appendLine("import android.view.View;")
        appendLine("import android.view.ViewGroup;")
        appendLine("import $namespace.R;")
        for (imp in parsed.imports) {
            appendLine("import ${imp.fqcn};")
        }
        if (implementViewBindingInterface) {
            appendLine("import androidx.viewbinding.ViewBinding;")
        }
        appendLine()
        appendLine("public final class ${parsed.customClassName}$implClause {")
        appendLine("  private final ${parsed.rootType} rootView;")
        for (f in parsed.fields) {
            appendLine("  public final ${f.typeName} ${f.fieldName};")
        }
        appendLine("  private boolean mIsUpdatingBindings = false;")
        for (v in parsed.variables) {
            appendLine("  private ${v.resolvedType} m${v.pascalName};")
        }
        appendLine()

        val twoWayListenerBlocks = parsed.boundAttrs.mapNotNull { b ->
            if (!b.isTwoWay) return@mapNotNull null
            buildTwoWayListenerBlock(b, varMap, memberIndex)
        }

        val ctorParams = buildList {
            add("${parsed.rootType} rootView")
            parsed.fields.forEach { add("${it.typeName} ${it.fieldName}") }
        }.joinToString(", ")
        appendLine("  private ${parsed.customClassName}($ctorParams) {")
        appendLine("    this.rootView = rootView;")
        for (f in parsed.fields) {
            appendLine("    this.${f.fieldName} = ${f.fieldName};")
        }
        if (twoWayListenerBlocks.isNotEmpty()) {
            appendLine("    installTwoWayListeners();")
        }
        appendLine("  }")
        appendLine()

        if (twoWayListenerBlocks.isNotEmpty()) {
            appendLine("  private void installTwoWayListeners() {")
            twoWayListenerBlocks.forEach { block ->
                block.lines().forEach { line -> appendLine("    $line") }
            }
            appendLine("  }")
            appendLine()
        }

        if (implementViewBindingInterface) {
            appendLine("  @Override")
        }
        appendLine("  public ${parsed.rootType} getRoot() {")
        appendLine("    return rootView;")
        appendLine("  }")
        appendLine()

        for (v in parsed.variables) {
            appendLine("  public void set${v.pascalName}(${v.resolvedType} ${v.name}) {")
            appendLine("    this.m${v.pascalName} = ${v.name};")
            appendLine("    executeBindings();")
            appendLine("  }")
            appendLine()
            appendLine("  public ${v.resolvedType} get${v.pascalName}() {")
            appendLine("    return this.m${v.pascalName};")
            appendLine("  }")
            appendLine()
        }

        appendLine("  public void executeBindings() {")
        appendLine("    if (mIsUpdatingBindings) return;")
        appendLine("    mIsUpdatingBindings = true;")
        appendLine("    try {")
        for (b in parsed.boundAttrs) {
            val stmt = translateBindingStatement(b, varMap, memberIndex)
            if (stmt != null) {
                appendLine("      $stmt")
            } else {
                appendLine("      // Skipped complex binding expression on ${b.viewFieldName}.${b.attrLocalName}: @{${b.expression.replace("*/", "")}}")
            }
        }
        appendLine("    } finally {")
        appendLine("      mIsUpdatingBindings = false;")
        appendLine("    }")
        appendLine("  }")
        appendLine()

        appendLine("  public static ${parsed.customClassName} inflate(LayoutInflater inflater) {")
        appendLine("    return inflate(inflater, null, false);")
        appendLine("  }")
        appendLine()
        appendLine("  public static ${parsed.customClassName} inflate(LayoutInflater inflater, ViewGroup parent, boolean attachToParent) {")
        appendLine("    View root = inflater.inflate(R.layout.${parsed.layoutName}, parent, false);")
        appendLine("    if (attachToParent && parent != null) {")
        appendLine("      parent.addView(root);")
        appendLine("    }")
        appendLine("    return bind(root);")
        appendLine("  }")
        appendLine()
        appendLine("  public static ${parsed.customClassName} bind(View rootView) {")
        if (parsed.fields.isEmpty()) {
            appendLine("    if (rootView == null) {")
            appendLine("      throw new NullPointerException(\"rootView\");")
            appendLine("    }")
            appendLine("    return new ${parsed.customClassName}((${parsed.rootType}) rootView);")
        } else {
            appendLine("    int id;")
            appendLine("    missingId: {")
            for (f in parsed.fields) {
                appendLine("      id = R.id.${f.idName};")
                if (f.isIncludeBinding) {
                    appendLine("      View ${f.fieldName}View = rootView.findViewById(id);")
                    appendLine("      if (${f.fieldName}View == null) break missingId;")
                    appendLine("      ${f.typeName} ${f.fieldName} = ${f.typeName}.bind(${f.fieldName}View);")
                } else {
                    appendLine("      ${f.typeName} ${f.fieldName} = (${f.typeName}) rootView.findViewById(id);")
                    appendLine("      if (${f.fieldName} == null) break missingId;")
                }
            }
            val args = (listOf("(${parsed.rootType}) rootView") + parsed.fields.map { it.fieldName }).joinToString(", ")
            appendLine("      return new ${parsed.customClassName}($args);")
            appendLine("    }")
            appendLine("    String missingId = rootView.getResources().getResourceName(id);")
            appendLine("    throw new NullPointerException(\"Missing required view with ID: \" + missingId);")
        }
        appendLine("  }")
        appendLine("}")
    }

    private fun translateBindingStatement(
        b: BoundAttr,
        vars: Map<String, DataVariable>,
        memberIndex: SourceMemberIndex
    ): String? {
        val expr = b.expression.trim()
        if (b.attrLocalName == "onClick") {
            val lam = EXPR_LAMBDA_REGEX.matchEntire(expr) ?: EXPR_METHOD_REF_REGEX.matchEntire(expr)
            if (lam != null) {
                val targetVar = lam.groupValues[1]
                val method = lam.groupValues[2]
                val v = vars[targetVar] ?: return null
                return "this.${b.viewFieldName}.setOnClickListener(new View.OnClickListener() { @Override public void onClick(View v) { if (m${v.pascalName} != null) m${v.pascalName}.$method(); } });"
            }
            return null
        }

        val eval = translateValueExpr(expr, vars, memberIndex) ?: return null
        val tmpVar = "_dbVal"
        return when (b.attrLocalName) {
            "text" -> "{ Object $tmpVar = $eval; this.${b.viewFieldName}.setText($tmpVar == null ? \"\" : String.valueOf($tmpVar)); }"
            "hint" -> "{ Object $tmpVar = $eval; this.${b.viewFieldName}.setHint($tmpVar == null ? \"\" : String.valueOf($tmpVar)); }"
            "contentDescription" -> "{ Object $tmpVar = $eval; this.${b.viewFieldName}.setContentDescription($tmpVar == null ? \"\" : String.valueOf($tmpVar)); }"
            "visibility" -> {
                val isBoolCond = expr.startsWith("!") || (vars[expr]?.resolvedType in setOf("boolean", "java.lang.Boolean"))
                if (isBoolCond) {
                    "this.${b.viewFieldName}.setVisibility(Boolean.TRUE.equals($eval) ? View.VISIBLE : View.GONE);"
                } else {
                    "this.${b.viewFieldName}.setVisibility($eval);"
                }
            }
            "enabled" -> "this.${b.viewFieldName}.setEnabled(Boolean.TRUE.equals($eval));"
            "clickable" -> "this.${b.viewFieldName}.setClickable(Boolean.TRUE.equals($eval));"
            "selected" -> "this.${b.viewFieldName}.setSelected(Boolean.TRUE.equals($eval));"
            "checked" -> "((android.widget.CompoundButton) this.${b.viewFieldName}).setChecked(Boolean.TRUE.equals($eval));"
            "alpha" -> "{ Object $tmpVar = $eval; if ($tmpVar instanceof Number) this.${b.viewFieldName}.setAlpha(((Number) $tmpVar).floatValue()); }"
            "progress" -> "{ Object $tmpVar = $eval; if ($tmpVar instanceof Number) ((android.widget.ProgressBar) this.${b.viewFieldName}).setProgress(((Number) $tmpVar).intValue()); }"
            "max" -> "{ Object $tmpVar = $eval; if ($tmpVar instanceof Number) ((android.widget.ProgressBar) this.${b.viewFieldName}).setMax(((Number) $tmpVar).intValue()); }"
            else -> null
        }
    }

    private fun translateValueExpr(
        raw: String,
        vars: Map<String, DataVariable>,
        memberIndex: SourceMemberIndex
    ): String? {
        val expr = raw.trim()
        if (expr.isEmpty()) return null
        if (expr == "true" || expr == "false" || expr == "null") return expr
        if (expr.toIntOrNull() != null || expr.toFloatOrNull() != null) return expr
        if (expr.startsWith("View.")) return "android.view.$expr"
        if (expr.startsWith("\"") && expr.endsWith("\"")) return expr

        val ternary = EXPR_TERNARY_REGEX.matchEntire(expr)
        if (ternary != null) {
            val cond = translateValueExpr(ternary.groupValues[1], vars, memberIndex) ?: return null
            val tBranch = translateValueExpr(ternary.groupValues[2], vars, memberIndex) ?: return null
            val fBranch = translateValueExpr(ternary.groupValues[3], vars, memberIndex) ?: return null
            return "(Boolean.TRUE.equals($cond) ? ($tBranch) : ($fBranch))"
        }

        // Basic boolean / equality binary operators (top-level split, left-to-right precedence).
        for (op in listOf("||", "&&", "==", "!=")) {
            val idx = findTopLevelOperator(expr, op)
            if (idx > 0) {
                val left = translateValueExpr(expr.substring(0, idx), vars, memberIndex) ?: continue
                val right = translateValueExpr(expr.substring(idx + op.length), vars, memberIndex) ?: continue
                return when (op) {
                    "||" -> "(Boolean.TRUE.equals($left) || Boolean.TRUE.equals($right))"
                    "&&" -> "(Boolean.TRUE.equals($left) && Boolean.TRUE.equals($right))"
                    "==" -> "java.util.Objects.equals($left, $right)"
                    else -> "(!java.util.Objects.equals($left, $right))"
                }
            }
        }

        if (expr.startsWith("!")) {
            val inner = translateValueExpr(expr.substring(1), vars, memberIndex) ?: return null
            return "(!Boolean.TRUE.equals($inner))"
        }

        if (EXPR_IDENT_REGEX.matches(expr)) {
            val v = vars[expr] ?: return null
            return "this.m${v.pascalName}"
        }

        val call = EXPR_CALL_REGEX.matchEntire(expr)
        if (call != null) {
            val v = vars[call.groupValues[1]] ?: return null
            val method = call.groupValues[2]
            return "(this.m${v.pascalName} != null ? this.m${v.pascalName}.$method() : null)"
        }

        val prop = EXPR_PROP_REGEX.matchEntire(expr)
        if (prop != null) {
            val v = vars[prop.groupValues[1]] ?: return null
            val member = prop.groupValues[2]
            val access = memberIndex.accessExpr(v.resolvedType, "this.m${v.pascalName}", member)
            return "(this.m${v.pascalName} != null ? $access : null)"
        }

        return null
    }

    private fun findTopLevelOperator(expr: String, op: String): Int {
        var inQuote = false
        var depth = 0
        var i = 0
        while (i <= expr.length - op.length) {
            val ch = expr[i]
            if (ch == '"' && (i == 0 || expr[i - 1] != '\\')) inQuote = !inQuote
            else if (!inQuote) {
                if (ch == '(') depth++
                else if (ch == ')') depth = (depth - 1).coerceAtLeast(0)
                else if (depth == 0 && expr.startsWith(op, i)) return i
            }
            i++
        }
        return -1
    }

    private fun buildTwoWayListenerBlock(
        b: BoundAttr,
        vars: Map<String, DataVariable>,
        memberIndex: SourceMemberIndex
    ): String? {
        val propMatch = EXPR_PROP_REGEX.matchEntire(b.expression.trim()) ?: return null
        val v = vars[propMatch.groupValues[1]] ?: return null
        val propName = propMatch.groupValues[2]
        val setter = memberIndex.setterMethod(v.resolvedType, propName) ?: return null
        return when (b.attrLocalName) {
            "text" -> """
                this.${b.viewFieldName}.addTextChangedListener(new android.text.TextWatcher() {
                  @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
                  @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
                  @Override public void afterTextChanged(android.text.Editable s) {
                    if (mIsUpdatingBindings || m${v.pascalName} == null) return;
                    mIsUpdatingBindings = true;
                    try {
                      m${v.pascalName}.$setter(s == null ? "" : s.toString());
                    } finally {
                      mIsUpdatingBindings = false;
                    }
                  }
                });
            """.trimIndent()
            "checked" -> """
                ((android.widget.CompoundButton) this.${b.viewFieldName}).setOnCheckedChangeListener(new android.widget.CompoundButton.OnCheckedChangeListener() {
                  @Override public void onCheckedChanged(android.widget.CompoundButton buttonView, boolean isChecked) {
                    if (mIsUpdatingBindings || m${v.pascalName} == null) return;
                    mIsUpdatingBindings = true;
                    try {
                      m${v.pascalName}.$setter(isChecked);
                    } finally {
                      mIsUpdatingBindings = false;
                    }
                  }
                });
            """.trimIndent()
            "progress" -> """
                if (this.${b.viewFieldName} instanceof android.widget.SeekBar) {
                  ((android.widget.SeekBar) this.${b.viewFieldName}).setOnSeekBarChangeListener(new android.widget.SeekBar.OnSeekBarChangeListener() {
                    @Override public void onProgressChanged(android.widget.SeekBar seekBar, int progress, boolean fromUser) {
                      if (!fromUser || mIsUpdatingBindings || m${v.pascalName} == null) return;
                      mIsUpdatingBindings = true;
                      try {
                        m${v.pascalName}.$setter(progress);
                      } finally {
                        mIsUpdatingBindings = false;
                      }
                    }
                    @Override public void onStartTrackingTouch(android.widget.SeekBar seekBar) {}
                    @Override public void onStopTrackingTouch(android.widget.SeekBar seekBar) {}
                  });
                }
            """.trimIndent()
            else -> null
        }
    }

    private fun resolveViewType(el: Element): String {
        val tag = el.tagName.trim()
        if (tag == "view") {
            val cls = el.getAttribute("class").trim()
            return cls.ifBlank { "android.view.View" }
        }
        if ('.' in tag) return tag
        return when {
            tag in ANDROID_WIDGETS -> "android.widget.$tag"
            tag in ANDROID_VIEWS -> "android.view.$tag"
            tag in ANDROID_WEBKIT -> "android.webkit.$tag"
            else -> "android.view.View"
        }
    }

    private fun extractIdName(raw: String): String? {
        val t = raw.trim()
        val name = when {
            t.startsWith("@+id/") -> t.removePrefix("@+id/")
            t.startsWith("@id/") -> t.removePrefix("@id/")
            else -> return null
        }
        return name.takeIf { EXPR_IDENT_REGEX.matches(it) }
    }

    private fun serializeDocument(doc: Document): String {
        val transformer = TransformerFactory.newInstance().newTransformer().apply {
            setOutputProperty(OutputKeys.OMIT_XML_DECLARATION, "no")
            setOutputProperty(OutputKeys.ENCODING, "UTF-8")
            setOutputProperty(OutputKeys.INDENT, "yes")
        }
        val sw = StringWriter()
        transformer.transform(DOMSource(doc), StreamResult(sw))
        return sw.toString()
    }

    private fun toPascalCase(raw: String): String {
        return raw.split(SPLIT_WORDS_REGEX)
            .filter { it.isNotEmpty() }
            .joinToString("") { part ->
                part.replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() }
            }
            .ifBlank { "Binding" }
    }

    private fun toCamelCase(raw: String): String {
        val parts = raw.split(SPLIT_WORDS_REGEX).filter { it.isNotEmpty() }
        if (parts.isEmpty()) return "view"
        return buildString {
            append(parts.first().replaceFirstChar { it.lowercaseChar() })
            for (i in 1 until parts.size) {
                append(parts[i].replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() })
            }
        }
    }

    private fun safeFieldName(raw: String): String {
        val camel = toCamelCase(raw)
        val cleaned = if (camel.firstOrNull()?.isDigit() == true) "v_$camel" else camel
        return if (cleaned in JAVA_KEYWORDS) "${cleaned}_" else cleaned
    }
}
