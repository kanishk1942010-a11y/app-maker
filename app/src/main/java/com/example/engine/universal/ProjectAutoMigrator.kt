package com.example.engine.universal

import java.io.File

/**
 * Automatic compatibility migrations applied to imported Android Gradle/Eclipse projects
 * before on-device preflight & compilation:
 * 1. Jetifier-Lite: rewrites legacy android.support.* imports & XML tags to AndroidX/Material.
 * 2. @Parcelize preprocessor: generates real Parcelable boilerplate (writeToParcel,
 *    describeContents, CREATOR) for @Parcelize data classes so Kotlin compiles without the
 *    kotlin-parcelize compiler plugin.
 * 3. android:exported API 31+ fixer: adds android:exported="true" to launcher/intent-filter
 *    components missing the attribute.
 * 4. Missing launcher icon guard: generates multi-density launcher icons if manifest references
 *    @mipmap/ic_launcher and none exist in res/mipmap*.
 */
object ProjectAutoMigrator {

    data class MigrationReport(
        val jetifiedFiles: Int = 0,
        val parcelizedClasses: Int = 0,
        val untransformedParcelizeFiles: Int = 0,
        val exportedAttributesAdded: Int = 0,
        val generatedMissingIcon: Boolean = false,
        val messages: List<String> = emptyList()
    ) {
        val allParcelizeResolved: Boolean
            get() = untransformedParcelizeFiles == 0
    }

    private val SUPPORT_REPLACEMENTS: List<Pair<String, String>> = listOf(
        "android.support.v7.app.AppCompatActivity" to "androidx.appcompat.app.AppCompatActivity",
        "android.support.v7.app.AlertDialog" to "androidx.appcompat.app.AlertDialog",
        "android.support.v7.app.ActionBar" to "androidx.appcompat.app.ActionBar",
        "android.support.v7.widget.RecyclerView" to "androidx.recyclerview.widget.RecyclerView",
        "android.support.v7.widget.LinearLayoutManager" to "androidx.recyclerview.widget.LinearLayoutManager",
        "android.support.v7.widget.GridLayoutManager" to "androidx.recyclerview.widget.GridLayoutManager",
        "android.support.v7.widget.CardView" to "androidx.cardview.widget.CardView",
        "android.support.v7.widget.Toolbar" to "androidx.appcompat.widget.Toolbar",
        "android.support.v7.widget.SwitchCompat" to "androidx.appcompat.widget.SwitchCompat",
        "android.support.v7.widget.SearchView" to "androidx.appcompat.widget.SearchView",
        "android.support.v4.app.FragmentActivity" to "androidx.fragment.app.FragmentActivity",
        "android.support.v4.app.FragmentManager" to "androidx.fragment.app.FragmentManager",
        "android.support.v4.app.FragmentTransaction" to "androidx.fragment.app.FragmentTransaction",
        "android.support.v4.app.Fragment" to "androidx.fragment.app.Fragment",
        "android.support.v4.app.ActivityCompat" to "androidx.core.app.ActivityCompat",
        "android.support.v4.app.NotificationCompat" to "androidx.core.app.NotificationCompat",
        "android.support.v4.content.ContextCompat" to "androidx.core.content.ContextCompat",
        "android.support.v4.content.FileProvider" to "androidx.core.content.FileProvider",
        "android.support.v4.view.ViewPager" to "androidx.viewpager.widget.ViewPager",
        "android.support.v4.widget.SwipeRefreshLayout" to "androidx.swiperefreshlayout.widget.SwipeRefreshLayout",
        "android.support.v4.widget.DrawerLayout" to "androidx.drawerlayout.widget.DrawerLayout",
        "android.support.v4.widget.NestedScrollView" to "androidx.core.widget.NestedScrollView",
        "android.support.constraint.ConstraintLayout" to "androidx.constraintlayout.widget.ConstraintLayout",
        "android.support.constraint.Guideline" to "androidx.constraintlayout.widget.Guideline",
        "android.support.design.widget.FloatingActionButton" to "com.google.android.material.floatingactionbutton.FloatingActionButton",
        "android.support.design.widget.Snackbar" to "com.google.android.material.snackbar.Snackbar",
        "android.support.design.widget.TabLayout" to "com.google.android.material.tabs.TabLayout",
        "android.support.design.widget.BottomNavigationView" to "com.google.android.material.bottomnavigation.BottomNavigationView",
        "android.support.design.widget.NavigationView" to "com.google.android.material.navigation.NavigationView",
        "android.support.design.widget.CoordinatorLayout" to "androidx.coordinatorlayout.widget.CoordinatorLayout",
        "android.support.design.widget.AppBarLayout" to "com.google.android.material.appbar.AppBarLayout",
        "android.support.design.widget.TextInputLayout" to "com.google.android.material.textfield.TextInputLayout",
        "android.support.design.widget.TextInputEditText" to "com.google.android.material.textfield.TextInputEditText",
        "android.support.annotation." to "androidx.annotation.",
        "android.arch.lifecycle." to "androidx.lifecycle."
    )

    private val PARCELIZE_DATA_CLASS_REGEX by lazy {
        Regex(
            """@Parcelize\s+(?:data\s+)?class\s+([A-Za-z_][A-Za-z0-9_]*)\s*\(([^)]*)\)\s*:\s*([^{\n]*?Parcelable[^{\n]*?)(?:\s*\{|\s*$)""",
            setOf(RegexOption.MULTILINE)
        )
    }

    private val EXPORTED_COMPONENT_REGEX by lazy {
        Regex(
            """<(activity|service|receiver)\b([^>]*)>([\s\S]*?)</\1>""",
            setOf(RegexOption.IGNORE_CASE)
        )
    }

    fun migrateProject(projectRoot: File, appNameHint: String = "My App"): MigrationReport {
        if (!projectRoot.isDirectory) return MigrationReport()
        val messages = mutableListOf<String>()
        var jetifiedFiles = 0
        var parcelizedClasses = 0
        var untransformedParcelizeFiles = 0
        var exportedAdded = 0
        var generatedIcon = false

        val files = projectRoot.walkTopDown()
            .filter { it.isFile }
            .filterNot { f ->
                val p = f.invariantSeparatorsPath
                p.contains("/build/") || p.contains("/.gradle/")
            }
            .toList()

        // 1. Jetifier-Lite + 2. @Parcelize preprocessor
        for (file in files) {
            val ext = file.extension.lowercase()
            if (ext !in setOf("kt", "java", "xml")) continue
            val original = runCatching { file.readText(Charsets.UTF_8) }.getOrNull() ?: continue
            var updated = original

            if (updated.contains("android.support.") || updated.contains("android.arch.lifecycle.")) {
                for ((from, to) in SUPPORT_REPLACEMENTS) {
                    updated = updated.replace(from, to)
                }
                if (updated != original) {
                    jetifiedFiles++
                }
            }

            if (ext == "kt" && updated.contains("@Parcelize")) {
                val (transformed, count, remaining) = transformParcelizeKotlin(updated)
                if (count > 0) {
                    updated = transformed
                    parcelizedClasses += count
                }
                if (remaining) {
                    untransformedParcelizeFiles++
                }
            }

            if (updated != original) {
                runCatching { file.writeText(updated, Charsets.UTF_8) }
            }
        }

        if (jetifiedFiles > 0) {
            messages.add("Jetifier-Lite migrated legacy support imports/tags in $jetifiedFiles file(s).")
        }
        if (parcelizedClasses > 0) {
            messages.add("@Parcelize preprocessor generated Parcelable boilerplate for $parcelizedClasses data class(es).")
        }
        if (untransformedParcelizeFiles > 0) {
            messages.add("Warning: $untransformedParcelizeFiles file(s) still contain unsupported @Parcelize declarations.")
        }

        // 3. android:exported API 31+ fixer on all AndroidManifest.xml files
        val manifests = files.filter { it.name.equals("AndroidManifest.xml", ignoreCase = true) }
        for (manifest in manifests) {
            val original = runCatching { manifest.readText(Charsets.UTF_8) }.getOrNull() ?: continue
            var addedInFile = 0
            val patched = EXPORTED_COMPONENT_REGEX.replace(original) { m ->
                val tag = m.groupValues[1]
                val attrs = m.groupValues[2]
                val body = m.groupValues[3]
                if (!body.contains("<intent-filter", ignoreCase = true) ||
                    attrs.contains("android:exported", ignoreCase = true)
                ) {
                    m.value
                } else {
                    addedInFile++
                    "<$tag$attrs android:exported=\"true\">$body</$tag>"
                }
            }
            if (addedInFile > 0 && patched != original) {
                runCatching { manifest.writeText(patched, Charsets.UTF_8) }
                exportedAdded += addedInFile
            }
        }
        if (exportedAdded > 0) {
            messages.add("Added android:exported=\"true\" to $exportedAdded manifest component(s) with intent-filter (API 31+).")
        }

        // 4. Missing launcher icon guard
        for (manifest in manifests) {
            val text = runCatching { manifest.readText(Charsets.UTF_8) }.getOrNull() ?: continue
            if (!text.contains("@mipmap/ic_launcher")) continue
            val resDir = File(manifest.parentFile, "res")
            val hasIcon = resDir.isDirectory && resDir.walkTopDown().any { f ->
                f.isFile && f.parentFile?.name?.startsWith("mipmap") == true &&
                    f.nameWithoutExtension == "ic_launcher"
            }
            if (!hasIcon) {
                val resolvedAppName = extractAppNameFromRes(resDir) ?: appNameHint
                runCatching {
                    AndroidIconGenerator.generateLauncherIcons(
                        resDir = resDir.apply { mkdirs() },
                        appName = resolvedAppName,
                        sourceImageBytes = null
                    )
                    generatedIcon = true
                }
            }
        }
        if (generatedIcon) {
            messages.add("Generated missing @mipmap/ic_launcher adaptive & PNG icons.")
        }

        return MigrationReport(
            jetifiedFiles = jetifiedFiles,
            parcelizedClasses = parcelizedClasses,
            untransformedParcelizeFiles = untransformedParcelizeFiles,
            exportedAttributesAdded = exportedAdded,
            generatedMissingIcon = generatedIcon,
            messages = messages
        )
    }

    private data class ParcelizeParam(
        val name: String,
        val type: String,
        val nullable: Boolean
    )

    internal data class ParcelizeResult(
        val source: String,
        val transformedCount: Int,
        val hasRemainingUnsupported: Boolean
    )

    internal fun transformParcelizeKotlin(source: String): ParcelizeResult {
        var count = 0
        var unsupported = false

        val transformed = PARCELIZE_DATA_CLASS_REGEX.replace(source) { match ->
            val className = match.groupValues[1]
            val paramsRaw = match.groupValues[2].trim()
            val superTypes = match.groupValues[3].trim()
            val endsWithBrace = match.value.trimEnd().endsWith("{")
            val params = parseSimpleParams(paramsRaw)
            if (params == null) {
                unsupported = true
                return@replace match.value
            }
            val writeLines = params.mapNotNull { generateWriteLine(it) }
            val readExprs = params.mapNotNull { generateReadExpr(it) }
            if (writeLines.size != params.size || readExprs.size != params.size) {
                unsupported = true
                return@replace match.value
            }
            count++
            val readArgs = readExprs.joinToString(",\n                ")
            val writeBody = writeLines.joinToString("\n        ")
            val header = if (paramsRaw.isEmpty()) {
                "data class $className() : $superTypes {"
            } else {
                "data class $className($paramsRaw) : $superTypes {"
            }
            val boilerplate = """
    constructor(parcel: android.os.Parcel) : this(
        $readArgs
    )

    override fun writeToParcel(parcel: android.os.Parcel, flags: Int) {
        $writeBody
    }

    override fun describeContents(): Int = 0

    companion object CREATOR : android.os.Parcelable.Creator<$className> {
        override fun createFromParcel(parcel: android.os.Parcel): $className = $className(parcel)
        override fun newArray(size: Int): Array<$className?> = arrayOfNulls(size)
    }"""
            if (endsWithBrace) {
                "$header$boilerplate\n"
            } else {
                "$header$boilerplate\n}"
            }
        }

        var finalSrc = transformed
        if (count > 0 && !finalSrc.contains("@Parcelize")) {
            finalSrc = finalSrc
                .replace(Regex("""(?m)^\s*import\s+kotlinx\.parcelize\.Parcelize\s*\n?"""), "")
                .replace(Regex("""(?m)^\s*import\s+kotlinx\.android\.parcel\.Parcelize\s*\n?"""), "")
        }
        val stillHasParcelize = finalSrc.contains("@Parcelize")
        return ParcelizeResult(finalSrc, count, unsupported || stillHasParcelize)
    }

    private fun parseSimpleParams(paramsRaw: String): List<ParcelizeParam>? {
        if (paramsRaw.isBlank()) return emptyList()
        val parts = splitTopLevelCommas(paramsRaw)
        val out = mutableListOf<ParcelizeParam>()
        for (raw in parts) {
            val cleaned = raw.substringBefore('=').trim()
                .replace(Regex("""^(?:override|private|internal|public|protected)\s+"""), "")
                .replace(Regex("""^(?:val|var)\s+"""), "")
            val colonIdx = cleaned.indexOf(':')
            if (colonIdx <= 0) return null
            val name = cleaned.substring(0, colonIdx).trim()
            val fullType = cleaned.substring(colonIdx + 1).trim()
            if (!name.matches(Regex("""[A-Za-z_][A-Za-z0-9_]*"""))) return null
            val nullable = fullType.endsWith("?")
            val baseType = fullType.removeSuffix("?").trim()
            out.add(ParcelizeParam(name, baseType, nullable))
        }
        return out
    }

    private fun splitTopLevelCommas(text: String): List<String> {
        val result = mutableListOf<String>()
        val cur = StringBuilder()
        var angle = 0
        var paren = 0
        for (ch in text) {
            when (ch) {
                '<' -> angle++
                '>' -> angle = (angle - 1).coerceAtLeast(0)
                '(' -> paren++
                ')' -> paren = (paren - 1).coerceAtLeast(0)
                ',' -> if (angle == 0 && paren == 0) {
                    result.add(cur.toString())
                    cur.setLength(0)
                    continue
                }
            }
            cur.append(ch)
        }
        if (cur.isNotBlank()) result.add(cur.toString())
        return result
    }

    private fun generateWriteLine(p: ParcelizeParam): String? {
        val n = p.name
        return when (p.type) {
            "String" -> "parcel.writeString($n)"
            "Int" -> if (p.nullable) "parcel.writeValue($n)" else "parcel.writeInt($n)"
            "Long" -> if (p.nullable) "parcel.writeValue($n)" else "parcel.writeLong($n)"
            "Short" -> if (p.nullable) "parcel.writeValue($n)" else "parcel.writeInt($n.toInt())"
            "Double" -> if (p.nullable) "parcel.writeValue($n)" else "parcel.writeDouble($n)"
            "Float" -> if (p.nullable) "parcel.writeValue($n)" else "parcel.writeFloat($n)"
            "Boolean" -> if (p.nullable) "parcel.writeValue($n)" else "parcel.writeByte(if ($n) 1 else 0)"
            "Byte" -> if (p.nullable) "parcel.writeValue($n)" else "parcel.writeByte($n)"
            "Char" -> if (p.nullable) "parcel.writeValue($n)" else "parcel.writeInt($n.code)"
            "IntArray" -> "parcel.writeIntArray($n)"
            "LongArray" -> "parcel.writeLongArray($n)"
            "FloatArray" -> "parcel.writeFloatArray($n)"
            "DoubleArray" -> "parcel.writeDoubleArray($n)"
            "BooleanArray" -> "parcel.writeBooleanArray($n)"
            "ByteArray" -> "parcel.writeByteArray($n)"
            "Array<String>" -> "parcel.writeStringArray($n)"
            "List<String>", "MutableList<String>", "ArrayList<String>" -> "parcel.writeStringList($n)"
            else -> null
        }
    }

    private fun generateReadExpr(p: ParcelizeParam): String? {
        return when (p.type) {
            "String" -> if (p.nullable) "parcel.readString()" else "parcel.readString() ?: \"\""
            "Int" -> if (p.nullable) "parcel.readValue(Int::class.java.classLoader) as? Int" else "parcel.readInt()"
            "Long" -> if (p.nullable) "parcel.readValue(Long::class.java.classLoader) as? Long" else "parcel.readLong()"
            "Short" -> if (p.nullable) "parcel.readValue(Short::class.java.classLoader) as? Short" else "parcel.readInt().toShort()"
            "Double" -> if (p.nullable) "parcel.readValue(Double::class.java.classLoader) as? Double" else "parcel.readDouble()"
            "Float" -> if (p.nullable) "parcel.readValue(Float::class.java.classLoader) as? Float" else "parcel.readFloat()"
            "Boolean" -> if (p.nullable) "parcel.readValue(Boolean::class.java.classLoader) as? Boolean" else "parcel.readByte() != 0.toByte()"
            "Byte" -> if (p.nullable) "parcel.readValue(Byte::class.java.classLoader) as? Byte" else "parcel.readByte()"
            "Char" -> if (p.nullable) "parcel.readValue(Char::class.java.classLoader) as? Char" else "parcel.readInt().toChar()"
            "IntArray" -> if (p.nullable) "parcel.createIntArray()" else "parcel.createIntArray() ?: IntArray(0)"
            "LongArray" -> if (p.nullable) "parcel.createLongArray()" else "parcel.createLongArray() ?: LongArray(0)"
            "FloatArray" -> if (p.nullable) "parcel.createFloatArray()" else "parcel.createFloatArray() ?: FloatArray(0)"
            "DoubleArray" -> if (p.nullable) "parcel.createDoubleArray()" else "parcel.createDoubleArray() ?: DoubleArray(0)"
            "BooleanArray" -> if (p.nullable) "parcel.createBooleanArray()" else "parcel.createBooleanArray() ?: BooleanArray(0)"
            "ByteArray" -> if (p.nullable) "parcel.createByteArray()" else "parcel.createByteArray() ?: ByteArray(0)"
            "Array<String>" -> if (p.nullable) "parcel.createStringArray()" else "parcel.createStringArray() ?: emptyArray()"
            "List<String>" -> if (p.nullable) "parcel.createStringArrayList()" else "parcel.createStringArrayList() ?: emptyList()"
            "MutableList<String>", "ArrayList<String>" -> if (p.nullable) "parcel.createStringArrayList()" else "parcel.createStringArrayList() ?: ArrayList()"
            else -> null
        }
    }

    private fun extractAppNameFromRes(resDir: File): String? {
        val stringsFile = File(resDir, "values/strings.xml")
        if (!stringsFile.isFile) return null
        val text = runCatching { stringsFile.readText(Charsets.UTF_8) }.getOrNull() ?: return null
        return Regex("""<string\s+name="app_name"[^>]*>([^<]+)</string>""")
            .find(text)?.groupValues?.get(1)?.trim()?.takeIf { it.isNotBlank() }
    }
}
