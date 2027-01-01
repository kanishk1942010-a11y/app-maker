package com.example.engine.aab

import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets

/**
 * Pure-Kotlin reader and surgical rewriter for AAPT2 proto-format `AndroidManifest.xml`
 * (`com.android.aapt.XmlNode`), matching the exact field layout of `aapt2-proto`:
 *
 * - `XmlNode`: element=1, text=2, source=3
 * - `XmlElement`: namespace_declaration=1, namespace_uri=2, name=3, attribute=4, child=5
 * - `XmlAttribute`: namespace_uri=1, name=2, value=3, source=4, resource_id=5, compiled_item=6
 * - `Item`: ref=1, str=2, raw_str=3, styled_str=4, file=5, id=6, prim=7
 * - `Primitive`: int_decimal_value=6, int_hexadecimal_value=7, boolean_value=8
 *
 * Preserves every unknown field byte-for-byte so `bundletool` and Google Play Console accept
 * rewritten manifests without losing namespaces, resource IDs, or source positions.
 */
object ProtoManifestTool {

    const val ANDROID_NS = "http://schemas.android.com/apk/res/android"
    private const val ATTR_RES_ID_DEBUGGABLE = 0x0101000F
    private const val ATTR_RES_ID_TEST_ONLY = 0x01010272
    private const val ATTR_RES_ID_EXPORTED = 0x01010010

    private const val ATTR_RES_ID_TARGET_SDK = 0x01010270

    private val RESTRICTED_PLAY_PERMISSIONS = setOf(
        "android.permission.READ_EXTERNAL_STORAGE",
        "android.permission.WRITE_EXTERNAL_STORAGE",
        "android.permission.READ_MEDIA_IMAGES",
        "android.permission.READ_MEDIA_VIDEO",
        "android.permission.MANAGE_EXTERNAL_STORAGE",
        "android.permission.REQUEST_INSTALL_PACKAGES",
        "android.permission.QUERY_ALL_PACKAGES"
    )

    data class ManifestReport(
        val isValidProtoXml: Boolean,
        val packageName: String? = null,
        val versionCode: Int? = null,
        val versionName: String? = null,
        val minSdkVersion: Int? = null,
        val targetSdkVersion: Int? = null,
        val debuggable: Boolean = false,
        val testOnly: Boolean = false,
        val extractNativeLibs: Boolean? = null,
        val sharedUserId: String? = null,
        val componentsMissingExported: List<String> = emptyList(),
        val restrictedPermissions: List<String> = emptyList()
    )

    data class SanitizeResult(
        val bytes: ByteArray,
        val clearedDebuggable: Boolean,
        val clearedTestOnly: Boolean,
        val modified: Boolean,
        val addedExportedComponents: List<String> = emptyList(),
        val upgradedTargetSdk: Boolean = false
    )

    private data class ProtoField(
        val fieldNumber: Int,
        val wireType: Int,
        val rawBytes: ByteArray,
        val varintValue: Long = 0L,
        val payloadBytes: ByteArray = ByteArray(0)
    )

    fun inspect(xmlNodeBytes: ByteArray): ManifestReport {
        if (xmlNodeBytes.isEmpty()) return ManifestReport(isValidProtoXml = false)
        // Reject compiled binary AXML (RES_XML_TYPE = 0x0003 LE).
        if (xmlNodeBytes.size >= 2 &&
            (xmlNodeBytes[0].toInt() and 0xFF) == 0x03 &&
            (xmlNodeBytes[1].toInt() and 0xFF) == 0x00
        ) {
            return ManifestReport(isValidProtoXml = false)
        }
        val rootFields = parseFields(xmlNodeBytes) ?: return ManifestReport(isValidProtoXml = false)
        val manifestElemBytes = rootFields.firstOrNull { it.fieldNumber == 1 && it.wireType == 2 }?.payloadBytes
            ?: return ManifestReport(isValidProtoXml = false)
        val manifestFields = parseFields(manifestElemBytes) ?: return ManifestReport(isValidProtoXml = false)
        val manifestName = readStringField(manifestFields, 3)
        if (manifestName != "manifest") {
            return ManifestReport(isValidProtoXml = false)
        }

        val manifestAttrs = parseAttributes(manifestFields)
        val pkgName = manifestAttrs.firstOrNull { it.namespaceUri.isEmpty() && it.name == "package" }?.value
            ?.takeIf { it.isNotBlank() }
        val versionCode = manifestAttrs.firstOrNull { it.isAndroid("versionCode") }?.intValue()
        val versionName = manifestAttrs.firstOrNull { it.isAndroid("versionName") }?.value
            ?.takeIf { it.isNotBlank() }
        val sharedUserId = manifestAttrs.firstOrNull { it.isAndroid("sharedUserId") }?.value
            ?.takeIf { it.isNotBlank() }

        var minSdk: Int? = null
        var targetSdk: Int? = null
        var debuggable = false
        var testOnly = false
        var extractNativeLibs: Boolean? = null
        val missingExported = mutableListOf<String>()
        val restrictedPermissions = mutableListOf<String>()

        for (childField in manifestFields) {
            if (childField.fieldNumber != 5 || childField.wireType != 2) continue
            val childNodeFields = parseFields(childField.payloadBytes) ?: continue
            val childElemBytes = childNodeFields.firstOrNull { it.fieldNumber == 1 && it.wireType == 2 }?.payloadBytes
                ?: continue
            val childElemFields = parseFields(childElemBytes) ?: continue
            val tagName = readStringField(childElemFields, 3) ?: continue
            val attrs = parseAttributes(childElemFields)

            when (tagName) {
                "uses-permission", "uses-permission-sdk-23" -> {
                    val permName = attrs.firstOrNull { it.isAndroid("name") }?.value
                    if (permName != null && permName in RESTRICTED_PLAY_PERMISSIONS && permName !in restrictedPermissions) {
                        restrictedPermissions.add(permName)
                    }
                }
                "uses-sdk" -> {
                    attrs.firstOrNull { it.isAndroid("minSdkVersion") }?.intValue()?.let { minSdk = it }
                    attrs.firstOrNull { it.isAndroid("targetSdkVersion") }?.intValue()?.let { targetSdk = it }
                }
                "application" -> {
                    if (attrs.firstOrNull { it.isAndroid("debuggable") }?.boolValue() == true) {
                        debuggable = true
                    }
                    if (attrs.firstOrNull { it.isAndroid("testOnly") }?.boolValue() == true) {
                        testOnly = true
                    }
                    attrs.firstOrNull { it.isAndroid("extractNativeLibs") }?.boolValue()?.let {
                        extractNativeLibs = it
                    }
                    // Scan components inside <application> for missing android:exported with <intent-filter>
                    for (compField in childElemFields) {
                        if (compField.fieldNumber != 5 || compField.wireType != 2) continue
                        val compNodeFields = parseFields(compField.payloadBytes) ?: continue
                        val compElemBytes = compNodeFields.firstOrNull { it.fieldNumber == 1 && it.wireType == 2 }?.payloadBytes
                            ?: continue
                        val compElemFields = parseFields(compElemBytes) ?: continue
                        val compTag = readStringField(compElemFields, 3) ?: continue
                        if (compTag !in EXPORTED_REQUIRED_TAGS) continue
                        val compAttrs = parseAttributes(compElemFields)
                        val hasIntentFilter = compElemFields.any { f ->
                            if (f.fieldNumber != 5 || f.wireType != 2) return@any false
                            val nf = parseFields(f.payloadBytes) ?: return@any false
                            val eb = nf.firstOrNull { it.fieldNumber == 1 && it.wireType == 2 }?.payloadBytes ?: return@any false
                            val ef = parseFields(eb) ?: return@any false
                            readStringField(ef, 3) == "intent-filter"
                        }
                        val hasExported = compAttrs.any {
                            it.isAndroid("exported") || it.resourceId == ATTR_RES_ID_EXPORTED
                        }
                        if (hasIntentFilter && !hasExported) {
                            val compName = compAttrs.firstOrNull { it.isAndroid("name") }?.value ?: compTag
                            missingExported.add("$compTag:$compName")
                        }
                    }
                }
            }
        }

        return ManifestReport(
            isValidProtoXml = true,
            packageName = pkgName,
            versionCode = versionCode,
            versionName = versionName,
            minSdkVersion = minSdk,
            targetSdkVersion = targetSdk,
            debuggable = debuggable,
            testOnly = testOnly,
            extractNativeLibs = extractNativeLibs,
            sharedUserId = sharedUserId,
            componentsMissingExported = missingExported,
            restrictedPermissions = restrictedPermissions
        )
    }

    /**
     * Rewrites `android:debuggable="true"` and `android:testOnly="true"` inside `<application>`
     * to `false` in a proto-format `AndroidManifest.xml` without touching any other fields.
     * Optionally adds missing `android:exported` on components with `<intent-filter>` (API 31+)
     * and upgrades `<uses-sdk android:targetSdkVersion>` if below [upgradeTargetSdkTo].
     */
    fun sanitizeForPlayStore(
        xmlNodeBytes: ByteArray,
        autoFixExported: Boolean = false,
        upgradeTargetSdkTo: Int? = null
    ): SanitizeResult {
        val rootFields = parseFields(xmlNodeBytes)
            ?: return SanitizeResult(xmlNodeBytes, false, false, false)
        var clearedDebuggable = false
        var clearedTestOnly = false
        var upgradedTargetSdk = false
        val addedExported = mutableListOf<String>()
        var modified = false

        val newRootOut = ByteArrayOutputStream()
        for (rf in rootFields) {
            if (rf.fieldNumber == 1 && rf.wireType == 2) {
                val manifestFields = parseFields(rf.payloadBytes)
                if (manifestFields == null || readStringField(manifestFields, 3) != "manifest") {
                    newRootOut.write(rf.rawBytes)
                    continue
                }
                val newManifestOut = ByteArrayOutputStream()
                for (mf in manifestFields) {
                    if (mf.fieldNumber == 5 && mf.wireType == 2) {
                        val childNodeFields = parseFields(mf.payloadBytes)
                        val childElemField = childNodeFields?.firstOrNull { it.fieldNumber == 1 && it.wireType == 2 }
                        val childElemFields = childElemField?.let { parseFields(it.payloadBytes) }
                        val childTag = childElemFields?.let { readStringField(it, 3) }
                        if (childNodeFields != null && childElemFields != null && childTag == "uses-sdk" && upgradeTargetSdkTo != null) {
                            val newSdkOut = ByteArrayOutputStream()
                            var sdkChanged = false
                            for (sf in childElemFields) {
                                if (sf.fieldNumber == 4 && sf.wireType == 2) {
                                    val attrFields = parseFields(sf.payloadBytes)
                                    val parsedAttr = attrFields?.let { parseSingleAttribute(it) }
                                    if (attrFields != null && parsedAttr != null &&
                                        (parsedAttr.isAndroid("targetSdkVersion") || parsedAttr.resourceId == ATTR_RES_ID_TARGET_SDK)
                                    ) {
                                        val cur = parsedAttr.intValue()
                                        if (cur != null && cur < upgradeTargetSdkTo) {
                                            newSdkOut.write(encodeBytesField(4, rewriteIntAttr(attrFields, upgradeTargetSdkTo)))
                                            sdkChanged = true
                                            upgradedTargetSdk = true
                                            modified = true
                                            continue
                                        }
                                    }
                                }
                                newSdkOut.write(sf.rawBytes)
                            }
                            if (sdkChanged) {
                                val newChildNodeOut = ByteArrayOutputStream()
                                for (cnf in childNodeFields) {
                                    if (cnf.fieldNumber == 1 && cnf.wireType == 2) {
                                        newChildNodeOut.write(encodeBytesField(1, newSdkOut.toByteArray()))
                                    } else {
                                        newChildNodeOut.write(cnf.rawBytes)
                                    }
                                }
                                newManifestOut.write(encodeBytesField(5, newChildNodeOut.toByteArray()))
                                continue
                            }
                        } else if (childNodeFields != null && childElemFields != null && childTag == "application") {
                            val newAppOut = ByteArrayOutputStream()
                            var appChanged = false
                            for (af in childElemFields) {
                                if (af.fieldNumber == 4 && af.wireType == 2) {
                                    val attrFields = parseFields(af.payloadBytes)
                                    val parsedAttr = attrFields?.let { parseSingleAttribute(it) }
                                    if (attrFields != null && parsedAttr != null) {
                                        val isDebuggable = (parsedAttr.isAndroid("debuggable") || parsedAttr.resourceId == ATTR_RES_ID_DEBUGGABLE) &&
                                            parsedAttr.boolValue() == true
                                        val isTestOnly = (parsedAttr.isAndroid("testOnly") || parsedAttr.resourceId == ATTR_RES_ID_TEST_ONLY) &&
                                            parsedAttr.boolValue() == true
                                        if (isDebuggable || isTestOnly) {
                                            val rewrittenAttr = rewriteBoolAttrToFalse(attrFields)
                                            newAppOut.write(encodeBytesField(4, rewrittenAttr))
                                            if (isDebuggable) clearedDebuggable = true
                                            if (isTestOnly) clearedTestOnly = true
                                            appChanged = true
                                            modified = true
                                            continue
                                        }
                                    }
                                } else if (autoFixExported && af.fieldNumber == 5 && af.wireType == 2) {
                                    val compNodeFields = parseFields(af.payloadBytes)
                                    val compElemField = compNodeFields?.firstOrNull { it.fieldNumber == 1 && it.wireType == 2 }
                                    val compElemFields = compElemField?.let { parseFields(it.payloadBytes) }
                                    val compTag = compElemFields?.let { readStringField(it, 3) }
                                    if (compNodeFields != null && compElemFields != null && compTag in EXPORTED_REQUIRED_TAGS) {
                                        val compAttrs = parseAttributes(compElemFields)
                                        val hasExported = compAttrs.any {
                                            it.isAndroid("exported") || it.resourceId == ATTR_RES_ID_EXPORTED
                                        }
                                        val intentFilters = compElemFields.mapNotNull { cf ->
                                            if (cf.fieldNumber != 5 || cf.wireType != 2) return@mapNotNull null
                                            val nf = parseFields(cf.payloadBytes) ?: return@mapNotNull null
                                            val eb = nf.firstOrNull { it.fieldNumber == 1 && it.wireType == 2 }?.payloadBytes ?: return@mapNotNull null
                                            val ef = parseFields(eb) ?: return@mapNotNull null
                                            if (readStringField(ef, 3) == "intent-filter") ef else null
                                        }
                                        if (!hasExported && intentFilters.isNotEmpty()) {
                                            val shouldExport = intentFilters.any { isLauncherOrBrowsableFilter(it) }
                                            val compName = compAttrs.firstOrNull { it.isAndroid("name") }?.value ?: compTag
                                            val newCompOut = ByteArrayOutputStream()
                                            var inserted = false
                                            for (cf in compElemFields) {
                                                newCompOut.write(cf.rawBytes)
                                                if (!inserted && cf.fieldNumber == 3) {
                                                    newCompOut.write(encodeBytesField(4, buildExportedAttr(shouldExport)))
                                                    inserted = true
                                                }
                                            }
                                            if (!inserted) {
                                                newCompOut.write(encodeBytesField(4, buildExportedAttr(shouldExport)))
                                            }
                                            val newCompNodeOut = ByteArrayOutputStream()
                                            for (cnf in compNodeFields) {
                                                if (cnf.fieldNumber == 1 && cnf.wireType == 2) {
                                                    newCompNodeOut.write(encodeBytesField(1, newCompOut.toByteArray()))
                                                } else {
                                                    newCompNodeOut.write(cnf.rawBytes)
                                                }
                                            }
                                            newAppOut.write(encodeBytesField(5, newCompNodeOut.toByteArray()))
                                            addedExported.add("$compTag:$compName=$shouldExport")
                                            appChanged = true
                                            modified = true
                                            continue
                                        }
                                    }
                                }
                                newAppOut.write(af.rawBytes)
                            }
                            if (appChanged) {
                                val newChildNodeOut = ByteArrayOutputStream()
                                for (cnf in childNodeFields) {
                                    if (cnf.fieldNumber == 1 && cnf.wireType == 2) {
                                        newChildNodeOut.write(encodeBytesField(1, newAppOut.toByteArray()))
                                    } else {
                                        newChildNodeOut.write(cnf.rawBytes)
                                    }
                                }
                                newManifestOut.write(encodeBytesField(5, newChildNodeOut.toByteArray()))
                                continue
                            }
                        }
                    }
                    newManifestOut.write(mf.rawBytes)
                }
                newRootOut.write(encodeBytesField(1, newManifestOut.toByteArray()))
            } else {
                newRootOut.write(rf.rawBytes)
            }
        }

        return if (modified) {
            SanitizeResult(
                bytes = newRootOut.toByteArray(),
                clearedDebuggable = clearedDebuggable,
                clearedTestOnly = clearedTestOnly,
                modified = true,
                addedExportedComponents = addedExported,
                upgradedTargetSdk = upgradedTargetSdk
            )
        } else {
            SanitizeResult(xmlNodeBytes, false, false, false)
        }
    }

    private fun isLauncherOrBrowsableFilter(filterElemFields: List<ProtoField>): Boolean {
        val actions = mutableSetOf<String>()
        val categories = mutableSetOf<String>()
        for (f in filterElemFields) {
            if (f.fieldNumber != 5 || f.wireType != 2) continue
            val nf = parseFields(f.payloadBytes) ?: continue
            val eb = nf.firstOrNull { it.fieldNumber == 1 && it.wireType == 2 }?.payloadBytes ?: continue
            val ef = parseFields(eb) ?: continue
            val tag = readStringField(ef, 3) ?: continue
            val nameVal = parseAttributes(ef).firstOrNull { it.isAndroid("name") }?.value ?: continue
            if (tag == "action") actions.add(nameVal)
            if (tag == "category") categories.add(nameVal)
        }
        val isLauncher = "android.intent.action.MAIN" in actions && (
            "android.intent.category.LAUNCHER" in categories ||
                "android.intent.category.LEANBACK_LAUNCHER" in categories
            )
        val isBrowsable = "android.intent.action.VIEW" in actions &&
            "android.intent.category.BROWSABLE" in categories
        return isLauncher || isBrowsable
    }

    private fun buildExportedAttr(exported: Boolean): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(encodeBytesField(1, ANDROID_NS.toByteArray(StandardCharsets.UTF_8)))
        out.write(encodeBytesField(2, "exported".toByteArray(StandardCharsets.UTF_8)))
        out.write(encodeBytesField(3, exported.toString().toByteArray(StandardCharsets.UTF_8)))
        out.write(encodeVarintField(5, ATTR_RES_ID_EXPORTED.toLong() and 0xFFFFFFFFL))
        val primBytes = encodeVarintField(8, if (exported) 1L else 0L)
        out.write(encodeBytesField(6, encodeBytesField(7, primBytes)))
        return out.toByteArray()
    }

    private fun rewriteIntAttr(attrFields: List<ProtoField>, newValue: Int): ByteArray {
        val out = ByteArrayOutputStream()
        var wroteValue = false
        var wroteCompiledItem = false
        for (f in attrFields) {
            when {
                f.fieldNumber == 3 && f.wireType == 2 -> {
                    out.write(encodeBytesField(3, newValue.toString().toByteArray(StandardCharsets.UTF_8)))
                    wroteValue = true
                }
                f.fieldNumber == 6 && f.wireType == 2 -> {
                    out.write(encodeBytesField(6, encodeBytesField(7, encodeVarintField(6, newValue.toLong()))))
                    wroteCompiledItem = true
                }
                else -> out.write(f.rawBytes)
            }
        }
        if (!wroteValue) out.write(encodeBytesField(3, newValue.toString().toByteArray(StandardCharsets.UTF_8)))
        if (!wroteCompiledItem) out.write(encodeBytesField(6, encodeBytesField(7, encodeVarintField(6, newValue.toLong()))))
        return out.toByteArray()
    }

    private fun rewriteBoolAttrToFalse(attrFields: List<ProtoField>): ByteArray {
        val out = ByteArrayOutputStream()
        var wroteValue = false
        var wroteCompiledItem = false
        for (f in attrFields) {
            when {
                f.fieldNumber == 3 && f.wireType == 2 -> {
                    out.write(encodeBytesField(3, "false".toByteArray(StandardCharsets.UTF_8)))
                    wroteValue = true
                }
                f.fieldNumber == 6 && f.wireType == 2 -> {
                    out.write(encodeBytesField(6, encodeBoolFalseItem()))
                    wroteCompiledItem = true
                }
                else -> out.write(f.rawBytes)
            }
        }
        if (!wroteValue) {
            out.write(encodeBytesField(3, "false".toByteArray(StandardCharsets.UTF_8)))
        }
        if (!wroteCompiledItem) {
            out.write(encodeBytesField(6, encodeBoolFalseItem()))
        }
        return out.toByteArray()
    }

    private fun encodeBoolFalseItem(): ByteArray {
        // Item { Primitive prim = 7 { bool boolean_value = 8 (false=0); } }
        val primBytes = encodeVarintField(8, 0L)
        return encodeBytesField(7, primBytes)
    }

    private data class ParsedAttr(
        val namespaceUri: String,
        val name: String,
        val value: String,
        val resourceId: Int,
        val primInt: Int?,
        val primBool: Boolean?
    ) {
        fun isAndroid(attrName: String): Boolean = namespaceUri == ANDROID_NS && name == attrName
        fun intValue(): Int? = primInt ?: value.trim().toIntOrNull()
        fun boolValue(): Boolean? = primBool ?: when (value.trim().lowercase()) {
            "true" -> true
            "false" -> false
            else -> null
        }
    }

    private fun parseAttributes(elemFields: List<ProtoField>): List<ParsedAttr> =
        elemFields.mapNotNull { f ->
            if (f.fieldNumber != 4 || f.wireType != 2) return@mapNotNull null
            val fields = parseFields(f.payloadBytes) ?: return@mapNotNull null
            parseSingleAttribute(fields)
        }

    private fun parseSingleAttribute(fields: List<ProtoField>): ParsedAttr {
        val ns = readStringField(fields, 1).orEmpty()
        val name = readStringField(fields, 2).orEmpty()
        val value = readStringField(fields, 3).orEmpty()
        val resId = fields.firstOrNull { it.fieldNumber == 5 && it.wireType == 0 }?.varintValue?.toInt() ?: 0
        var primInt: Int? = null
        var primBool: Boolean? = null
        val itemBytes = fields.firstOrNull { it.fieldNumber == 6 && it.wireType == 2 }?.payloadBytes
        if (itemBytes != null) {
            val itemFields = parseFields(itemBytes)
            val primBytes = itemFields?.firstOrNull { it.fieldNumber == 7 && it.wireType == 2 }?.payloadBytes
            val primFields = primBytes?.let { parseFields(it) }
            if (primFields != null) {
                primFields.firstOrNull { it.fieldNumber == 6 && it.wireType == 0 }?.let {
                    primInt = it.varintValue.toInt()
                }
                primFields.firstOrNull { it.fieldNumber == 7 && it.wireType == 0 }?.let {
                    primInt = it.varintValue.toInt()
                }
                primFields.firstOrNull { it.fieldNumber == 8 && it.wireType == 0 }?.let {
                    primBool = it.varintValue != 0L
                }
            }
        }
        return ParsedAttr(ns, name, value, resId, primInt, primBool)
    }

    private fun readStringField(fields: List<ProtoField>, fieldNum: Int): String? =
        fields.firstOrNull { it.fieldNumber == fieldNum && it.wireType == 2 }
            ?.let { String(it.payloadBytes, StandardCharsets.UTF_8) }

    private fun parseFields(bytes: ByteArray): List<ProtoField>? {
        val result = mutableListOf<ProtoField>()
        var pos = 0
        while (pos < bytes.size) {
            val start = pos
            val (tag, afterTag) = readVarint(bytes, pos) ?: return null
            pos = afterTag
            val fieldNum = (tag ushr 3).toInt()
            val wireType = (tag and 0x7L).toInt()
            if (fieldNum <= 0) return null
            when (wireType) {
                0 -> {
                    val (v, next) = readVarint(bytes, pos) ?: return null
                    result.add(ProtoField(fieldNum, wireType, bytes.copyOfRange(start, next), varintValue = v))
                    pos = next
                }
                1 -> {
                    val next = pos + 8
                    if (next > bytes.size) return null
                    result.add(ProtoField(fieldNum, wireType, bytes.copyOfRange(start, next)))
                    pos = next
                }
                2 -> {
                    val (len, afterLen) = readVarint(bytes, pos) ?: return null
                    if (len < 0L || len > (bytes.size - afterLen).toLong()) return null
                    val end = afterLen + len.toInt()
                    val payload = bytes.copyOfRange(afterLen, end)
                    result.add(ProtoField(fieldNum, wireType, bytes.copyOfRange(start, end), payloadBytes = payload))
                    pos = end
                }
                5 -> {
                    val next = pos + 4
                    if (next > bytes.size) return null
                    result.add(ProtoField(fieldNum, wireType, bytes.copyOfRange(start, next)))
                    pos = next
                }
                else -> return null
            }
        }
        return result
    }

    private fun readVarint(bytes: ByteArray, start: Int): Pair<Long, Int>? {
        var result = 0L
        var shift = 0
        var pos = start
        while (pos < bytes.size && shift < 64) {
            val b = bytes[pos++].toInt() and 0xFF
            result = result or ((b and 0x7F).toLong() shl shift)
            if ((b and 0x80) == 0) return result to pos
            shift += 7
        }
        return null
    }

    private fun encodeVarint(value: Long): ByteArray {
        val out = ByteArrayOutputStream()
        var v = value
        while (true) {
            if ((v and 0x7FL.inv()) == 0L) {
                out.write(v.toInt())
                break
            } else {
                out.write((v.toInt() and 0x7F) or 0x80)
                v = v ushr 7
            }
        }
        return out.toByteArray()
    }

    private fun encodeVarintField(fieldNumber: Int, value: Long): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(encodeVarint(((fieldNumber shl 3) or 0).toLong()))
        out.write(encodeVarint(value))
        return out.toByteArray()
    }

    private fun encodeBytesField(fieldNumber: Int, data: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(encodeVarint(((fieldNumber shl 3) or 2).toLong()))
        out.write(encodeVarint(data.size.toLong()))
        out.write(data)
        return out.toByteArray()
    }

    private val EXPORTED_REQUIRED_TAGS = setOf("activity", "activity-alias", "service", "receiver")
}
