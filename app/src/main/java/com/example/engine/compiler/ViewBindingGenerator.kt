package com.example.engine.compiler

import org.w3c.dom.Element
import org.xml.sax.InputSource
import java.io.File
import java.io.StringReader
import java.nio.charset.StandardCharsets
import java.util.zip.ZipFile
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Pure on-device ViewBinding code generator (zero API keys, zero Gradle daemon, zero KSP/kapt).
 *
 * Parses `res/layout` and `res/layout-*` XML files and generates `<namespace>.databinding.<PascalLayoutName>Binding.java`
 * sources into `genJavaDir` before Kotlin/Java compilation (Stage 7). Supports:
 * - Standard Android widgets (`TextView`, `Button`, `LinearLayout`, `View`, `WebView`, etc.)
 * - Fully-qualified custom/AndroidX views (`androidx.constraintlayout.widget.ConstraintLayout`, etc.)
 * - `<include layout="@layout/..." android:id="@+id/..." />` binding composition
 * - `<merge>` root layouts
 * - `tools:viewBindingIgnore="true"` opt-out
 * - Layout qualifiers (`layout-land/`, `layout-sw600dp/`, etc.): views missing in some variants are
 *   marked optional (no NPE thrown in `bind()`).
 * - Optional `implements androidx.viewbinding.ViewBinding` when that class exists on the compile classpath.
 */
object ViewBindingGenerator {

    data class GenerationResult(
        val generatedFiles: List<File>,
        val skippedIgnoredCount: Int,
        val warnings: List<String>
    )

    private val ANDROID_VIEW_PREFIX_WIDGET = setOf(
        "AbsListView", "AbsSeekBar", "AbsSpinner", "AbsoluteLayout", "AdapterView",
        "AdapterViewAnimator", "AdapterViewFlipper", "AnalogClock", "AutoCompleteTextView",
        "Button", "CalendarView", "CheckBox", "CheckedTextView", "Chronometer", "CompoundButton",
        "DatePicker", "DialerFilter", "DigitalClock", "EditText", "ExpandableListView",
        "FrameLayout", "Gallery", "GridLayout", "GridView", "HorizontalScrollView",
        "ImageButton", "ImageSwitcher", "ImageView", "LinearLayout", "ListView",
        "MediaController", "MultiAutoCompleteTextView", "NumberPicker", "ProgressBar",
        "QuickContactBadge", "RadioButton", "RadioGroup", "RatingBar", "RelativeLayout",
        "ScrollView", "SearchView", "SeekBar", "SlidingDrawer", "Space", "Spinner", "StackView",
        "Switch", "TabHost", "TabWidget", "TableLayout", "TableRow", "TextClock",
        "TextSwitcher", "TextView", "TimePicker", "ToggleButton", "Toolbar",
        "TwoLineListItem", "VideoView", "ViewAnimator", "ViewFlipper", "ViewSwitcher", "ZoomButton",
        "ZoomControls"
    )

    private val ANDROID_VIEW_PREFIX_VIEW = setOf(
        "SurfaceView", "TextureView", "View", "ViewGroup", "ViewStub"
    )

    private val ANDROID_VIEW_PREFIX_WEBKIT = setOf("WebView")

    private val JAVA_KEYWORDS = setOf(
        "abstract", "assert", "boolean", "break", "byte", "case", "catch", "char", "class",
        "const", "continue", "default", "do", "double", "else", "enum", "extends", "final",
        "finally", "float", "for", "goto", "if", "implements", "import", "instanceof", "int",
        "interface", "long", "native", "new", "package", "private", "protected", "public",
        "return", "short", "static", "strictfp", "super", "switch", "synchronized", "this",
        "throw", "throws", "transient", "try", "void", "volatile", "while", "var", "yield",
        "record", "sealed", "permits", "non-sealed"
    )

    private data class ViewField(
        val idName: String,
        val fieldName: String,
        val typeName: String,
        val isIncludeBinding: Boolean,
        val isRequired: Boolean,
        val includeLayoutName: String? = null
    )

    private data class ParsedLayout(
        val rootType: String,
        val isMergeRoot: Boolean,
        val ignore: Boolean,
        val fields: Map<String, ViewField>
    )

    fun hasViewBindingInterfaceOnClasspath(classpathJars: List<File>): Boolean {
        return classpathJars.any { jar ->
            if (!jar.isFile || !jar.extension.equals("jar", ignoreCase = true)) return@any false
            runCatching {
                ZipFile(jar).use { zf ->
                    zf.getEntry("androidx/viewbinding/ViewBinding.class") != null
                }
            }.getOrDefault(false)
        }
    }

    fun generate(
        resDir: File,
        namespace: String,
        outJavaDir: File,
        implementViewBindingInterface: Boolean = false
    ): GenerationResult {
        if (!resDir.isDirectory) return GenerationResult(emptyList(), 0, emptyList())
        val layoutDirs = resDir.listFiles().orEmpty()
            .filter { it.isDirectory && (it.name == "layout" || it.name.startsWith("layout-")) }
            .sortedBy { if (it.name == "layout") "" else it.name }
        if (layoutDirs.isEmpty()) return GenerationResult(emptyList(), 0, emptyList())

        val groupedXml = linkedMapOf<String, MutableList<File>>()
        for (dir in layoutDirs) {
            dir.listFiles().orEmpty()
                .filter { it.isFile && it.extension.equals("xml", ignoreCase = true) }
                .sortedBy { it.name }
                .forEach { file ->
                    val layoutName = file.nameWithoutExtension
                    groupedXml.getOrPut(layoutName) { mutableListOf() }.add(file)
                }
        }
        if (groupedXml.isEmpty()) return GenerationResult(emptyList(), 0, emptyList())

        val dbf = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
            runCatching { setFeature("http://xml.org/sax/features/external-general-entities", false) }
            runCatching { setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
        }
        val builder = dbf.newDocumentBuilder()
        val bindingPkg = "$namespace.databinding"
        val outPkgDir = File(outJavaDir, bindingPkg.replace('.', File.separatorChar)).apply { mkdirs() }
        val generated = mutableListOf<File>()
        val warnings = mutableListOf<String>()
        var skippedIgnored = 0

        val ignoredLayouts = mutableSetOf<String>()
        val parsedByLayout = linkedMapOf<String, List<ParsedLayout>>()

        for ((layoutName, files) in groupedXml) {
            val parsedList = mutableListOf<ParsedLayout>()
            var ignoreLayout = false
            for (file in files) {
                val parsed = runCatching {
                    val xmlText = file.readText(StandardCharsets.UTF_8)
                    val doc = builder.parse(InputSource(StringReader(xmlText)))
                    parseLayoutDocument(doc.documentElement, bindingPkg)
                }.getOrElse { err ->
                    warnings.add("Skipped layout '${file.parentFile?.name}/${file.name}': ${err.message}")
                    continue
                }
                if (parsed.ignore) {
                    ignoreLayout = true
                    break
                }
                parsedList.add(parsed)
            }
            if (ignoreLayout) {
                ignoredLayouts.add(layoutName)
                skippedIgnored++
            } else if (parsedList.isNotEmpty()) {
                parsedByLayout[layoutName] = parsedList
            }
        }

        for ((layoutName, variants) in parsedByLayout) {
            val className = "${toPascalCase(layoutName)}Binding"
            val rootTypes = variants.map { it.rootType }.toSet()
            val mergedRootType = if (rootTypes.size == 1) rootTypes.first() else "android.view.View"
            val isMergeRoot = variants.all { it.isMergeRoot }

            // Merge fields across layout variants (ID missing in any variant becomes optional).
            val allIds = linkedSetOf<String>()
            variants.forEach { allIds.addAll(it.fields.keys) }
            val mergedFields = allIds.map { id ->
                val occurrences = variants.mapNotNull { it.fields[id] }
                val fieldTypes = occurrences.map { it.typeName }.toSet()
                val includeName = occurrences.firstOrNull()?.includeLayoutName
                val isIncludeAll = occurrences.all { it.isIncludeBinding } &&
                    fieldTypes.size == 1 &&
                    includeName != null &&
                    includeName !in ignoredLayouts &&
                    includeName in parsedByLayout
                val resolvedType = when {
                    isIncludeAll -> fieldTypes.first()
                    !occurrences.any { it.isIncludeBinding } && fieldTypes.size == 1 -> fieldTypes.first()
                    else -> "android.view.View"
                }
                val isRequired = occurrences.size == variants.size && occurrences.all { it.isRequired }
                ViewField(
                    idName = id,
                    fieldName = safeFieldName(id),
                    typeName = resolvedType,
                    isIncludeBinding = isIncludeAll,
                    isRequired = isRequired,
                    includeLayoutName = if (isIncludeAll) includeName else null
                )
            }

            // Avoid field collisions with rootView or each other
            val usedFieldNames = mutableSetOf("rootView")
            val finalFields = mergedFields.map { f ->
                var candidate = f.fieldName
                var suffix = 2
                while (!usedFieldNames.add(candidate)) {
                    candidate = "${f.fieldName}$suffix"
                    suffix++
                }
                if (candidate == f.fieldName) f else f.copy(fieldName = candidate)
            }

            val javaSource = emitBindingJava(
                namespace = namespace,
                bindingPkg = bindingPkg,
                layoutName = layoutName,
                className = className,
                rootType = mergedRootType,
                isMergeRoot = isMergeRoot,
                fields = finalFields,
                implementViewBindingInterface = implementViewBindingInterface
            )
            val targetFile = File(outPkgDir, "$className.java")
            targetFile.writeText(javaSource, StandardCharsets.UTF_8)
            generated.add(targetFile)
        }

        return GenerationResult(generated, skippedIgnored, warnings)
    }

    private fun parseLayoutDocument(root: Element, bindingPkg: String): ParsedLayout {
        val toolsNs = "http://schemas.android.com/tools"
        val ignoreAttr = root.getAttributeNS(toolsNs, "viewBindingIgnore")
            .ifBlank { root.getAttribute("tools:viewBindingIgnore") }
        if (ignoreAttr.equals("true", ignoreCase = true)) {
            return ParsedLayout("android.view.View", false, ignore = true, fields = emptyMap())
        }

        val rootTag = root.tagName
        if (rootTag == "layout") {
            return ParsedLayout("android.view.View", false, ignore = true, fields = emptyMap())
        }
        val isMergeRoot = rootTag == "merge"
        val rootType = when {
            isMergeRoot -> "android.view.View"
            else -> resolveViewType(root)
        }

        val fields = linkedMapOf<String, ViewField>()
        fun walk(el: Element, isRoot: Boolean) {
            val androidNs = "http://schemas.android.com/apk/res/android"
            val tag = el.tagName
            if (!isRoot) {
                val rawId = el.getAttributeNS(androidNs, "id").ifBlank { el.getAttribute("android:id") }
                val idName = extractIdName(rawId)
                if (idName != null) {
                    if (tag == "include") {
                        val layoutRef = el.getAttribute("layout")
                        val includedName = layoutRef.removePrefix("@layout/").takeIf {
                            layoutRef.startsWith("@layout/") && it.isNotBlank()
                        }
                        if (includedName != null) {
                            val includeClass = "$bindingPkg.${toPascalCase(includedName)}Binding"
                            fields.putIfAbsent(
                                idName,
                                ViewField(
                                    idName = idName,
                                    fieldName = safeFieldName(idName),
                                    typeName = includeClass,
                                    isIncludeBinding = true,
                                    isRequired = true,
                                    includeLayoutName = includedName
                                )
                            )
                        } else {
                            fields.putIfAbsent(
                                idName,
                                ViewField(
                                    idName = idName,
                                    fieldName = safeFieldName(idName),
                                    typeName = "android.view.View",
                                    isIncludeBinding = false,
                                    isRequired = true
                                )
                            )
                        }
                    } else if (tag != "requestFocus" && tag != "tag") {
                        val viewType = resolveViewType(el)
                        fields.putIfAbsent(
                            idName,
                            ViewField(
                                idName = idName,
                                fieldName = safeFieldName(idName),
                                typeName = viewType,
                                isIncludeBinding = false,
                                isRequired = true
                            )
                        )
                    }
                }
            }
            val children = el.childNodes
            for (i in 0 until children.length) {
                val child = children.item(i)
                if (child is Element) {
                    walk(child, isRoot = false)
                }
            }
        }
        walk(root, isRoot = true)

        return ParsedLayout(
            rootType = rootType,
            isMergeRoot = isMergeRoot,
            ignore = false,
            fields = fields
        )
    }

    private fun resolveViewType(el: Element): String {
        val tag = el.tagName.trim()
        if (tag == "view") {
            val cls = el.getAttribute("class").trim()
            if (isValidClassName(cls)) return cls
            return "android.view.View"
        }
        if (tag == "fragment" || tag == "androidx.fragment.app.FragmentContainerView") {
            return if (tag == "fragment") "android.view.View" else tag
        }
        if ('.' in tag) {
            return if (isValidClassName(tag)) tag else "android.view.View"
        }
        return when {
            tag in ANDROID_VIEW_PREFIX_WIDGET -> "android.widget.$tag"
            tag in ANDROID_VIEW_PREFIX_VIEW -> "android.view.$tag"
            tag in ANDROID_VIEW_PREFIX_WEBKIT -> "android.webkit.$tag"
            tag == "include" || tag == "merge" -> "android.view.View"
            else -> "android.view.View"
        }
    }

    private fun isValidClassName(name: String): Boolean {
        return name.matches(Regex("""[A-Za-z_][A-Za-z0-9_]*(\.[A-Za-z_][A-Za-z0-9_]*)*"""))
    }

    private fun extractIdName(raw: String): String? {
        val trimmed = raw.trim()
        val name = when {
            trimmed.startsWith("@+id/") -> trimmed.removePrefix("@+id/")
            trimmed.startsWith("@id/") -> trimmed.removePrefix("@id/")
            else -> return null
        }
        return name.takeIf { it.matches(Regex("""[A-Za-z_][A-Za-z0-9_]*""")) }
    }

    internal fun toPascalCase(snakeOrRaw: String): String {
        return snakeOrRaw.split(Regex("[_\\-.]+"))
            .filter { it.isNotEmpty() }
            .joinToString("") { part ->
                part.replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() }
            }
            .ifBlank { "Layout" }
    }

    internal fun toCamelCase(snakeOrRaw: String): String {
        val parts = snakeOrRaw.split(Regex("[_\\-.]+")).filter { it.isNotEmpty() }
        if (parts.isEmpty()) return "view"
        return buildString {
            append(parts.first().replaceFirstChar { it.lowercaseChar() })
            for (i in 1 until parts.size) {
                append(parts[i].replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() })
            }
        }
    }

    private fun safeFieldName(rawId: String): String {
        val camel = toCamelCase(rawId)
        val cleaned = if (camel.firstOrNull()?.isDigit() == true) "v_$camel" else camel
        return if (cleaned in JAVA_KEYWORDS) "${cleaned}_" else cleaned
    }

    private fun emitBindingJava(
        namespace: String,
        bindingPkg: String,
        layoutName: String,
        className: String,
        rootType: String,
        isMergeRoot: Boolean,
        fields: List<ViewField>,
        implementViewBindingInterface: Boolean
    ): String = buildString {
        appendLine("// Auto-generated on-device by Zip2Apk ViewBindingGenerator.")
        appendLine("package $bindingPkg;")
        appendLine()
        appendLine("import android.view.LayoutInflater;")
        appendLine("import android.view.View;")
        appendLine("import android.view.ViewGroup;")
        appendLine("import $namespace.R;")
        if (implementViewBindingInterface) {
            appendLine("import androidx.viewbinding.ViewBinding;")
        }
        appendLine()
        val implClause = if (implementViewBindingInterface) " implements ViewBinding" else ""
        appendLine("public final class $className$implClause {")
        appendLine("  private final $rootType rootView;")
        for (f in fields) {
            appendLine("  public final ${f.typeName} ${f.fieldName};")
        }
        appendLine()
        val ctorParams = buildList {
            add("$rootType rootView")
            fields.forEach { add("${it.typeName} ${it.fieldName}") }
        }.joinToString(", ")
        appendLine("  private $className($ctorParams) {")
        appendLine("    this.rootView = rootView;")
        for (f in fields) {
            appendLine("    this.${f.fieldName} = ${f.fieldName};")
        }
        appendLine("  }")
        appendLine()
        if (implementViewBindingInterface) {
            appendLine("  @Override")
        }
        appendLine("  public $rootType getRoot() {")
        appendLine("    return rootView;")
        appendLine("  }")
        appendLine()
        if (isMergeRoot) {
            appendLine("  public static $className inflate(LayoutInflater inflater, ViewGroup parent) {")
            appendLine("    if (parent == null) {")
            appendLine("      throw new NullPointerException(\"parent\");")
            appendLine("    }")
            appendLine("    inflater.inflate(R.layout.$layoutName, parent);")
            appendLine("    return bind(parent);")
            appendLine("  }")
        } else {
            appendLine("  public static $className inflate(LayoutInflater inflater) {")
            appendLine("    return inflate(inflater, null, false);")
            appendLine("  }")
            appendLine()
            appendLine("  public static $className inflate(LayoutInflater inflater, ViewGroup parent, boolean attachToParent) {")
            appendLine("    View root = inflater.inflate(R.layout.$layoutName, parent, false);")
            appendLine("    if (attachToParent && parent != null) {")
            appendLine("      parent.addView(root);")
            appendLine("    }")
            appendLine("    return bind(root);")
            appendLine("  }")
        }
        appendLine()
        appendLine("  public static $className bind(View rootView) {")
        if (fields.isEmpty()) {
            appendLine("    if (rootView == null) {")
            appendLine("      throw new NullPointerException(\"rootView\");")
            appendLine("    }")
            appendLine("    return new $className(($rootType) rootView);")
        } else {
            appendLine("    int id;")
            appendLine("    missingId: {")
            for (f in fields) {
                appendLine("      id = R.id.${f.idName};")
                if (f.isIncludeBinding) {
                    appendLine("      View ${f.fieldName}View = rootView.findViewById(id);")
                    if (f.isRequired) {
                        appendLine("      if (${f.fieldName}View == null) {")
                        appendLine("        break missingId;")
                        appendLine("      }")
                        appendLine("      ${f.typeName} ${f.fieldName} = ${f.typeName}.bind(${f.fieldName}View);")
                    } else {
                        appendLine("      ${f.typeName} ${f.fieldName} = ${f.fieldName}View != null ? ${f.typeName}.bind(${f.fieldName}View) : null;")
                    }
                } else {
                    appendLine("      ${f.typeName} ${f.fieldName} = (${f.typeName}) rootView.findViewById(id);")
                    if (f.isRequired) {
                        appendLine("      if (${f.fieldName} == null) {")
                        appendLine("        break missingId;")
                        appendLine("      }")
                    }
                }
            }
            val args = buildList {
                add("($rootType) rootView")
                fields.forEach { add(it.fieldName) }
            }.joinToString(", ")
            appendLine("      return new $className($args);")
            appendLine("    }")
            appendLine("    String missingId = rootView.getResources().getResourceName(id);")
            appendLine("    throw new NullPointerException(\"Missing required view with ID: \" + missingId);")
        }
        appendLine("  }")
        appendLine("}")
    }
}
