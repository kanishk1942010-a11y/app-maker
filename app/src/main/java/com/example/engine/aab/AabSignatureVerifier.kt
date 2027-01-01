package com.example.engine.aab

import com.example.engine.signing.LocalSigningKeyManager
import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.Base64
import java.util.Locale
import java.util.zip.ZipFile

/**
 * Real pure-Kotlin JAR signature (v1) + RFC 5652 / PKCS#7 CMS `SignedData` verifier for `.aab` files.
 *
 * Verifies:
 * 1. Every physical line in `META-INF/MANIFEST.MF` and `META-INF/<ALIAS>.SF` is <= 72 UTF-8 bytes.
 * 2. Every non-signature entry in the bundle matches its digest in `MANIFEST.MF`.
 * 3. `MANIFEST.MF` digest and main attributes digest match `*.SF`.
 * 4. `*.RSA` / `*.EC` / `*.DSA` parses as valid DER PKCS#7 `SignedData`, embeds a valid X.509
 *    certificate (unexpired, >= 2048-bit RSA / >= 256-bit EC), and cryptographically verifies the
 *    signature over `*.SF` (supporting both `signedAttrs` and direct-content `SignerInfo`).
 */
object AabSignatureVerifier {

    data class SignatureCheckResult(
        val valid: Boolean,
        val error: String? = null,
        val warnings: List<String> = emptyList(),
        val signerCertificate: X509Certificate? = null,
        val verifiedEntryCount: Int = 0
    )

    fun verify(aabFile: java.io.File): SignatureCheckResult {
        val warnings = mutableListOf<String>()
        return runCatching {
            ZipFile(aabFile).use { zf ->
                val allEntries = zf.entries().toList()
                val manifestEntry = allEntries.firstOrNull {
                    it.name.equals("META-INF/MANIFEST.MF", ignoreCase = true)
                } ?: return@use SignatureCheckResult(false, "AAB is missing META-INF/MANIFEST.MF.")

                val sfEntry = allEntries.firstOrNull {
                    val u = it.name.uppercase(Locale.US)
                    u.startsWith("META-INF/") && !u.substringAfter("META-INF/").contains('/') && u.endsWith(".SF")
                } ?: return@use SignatureCheckResult(false, "AAB is missing META-INF/<ALIAS>.SF signature file.")

                val baseName = sfEntry.name.substringBeforeLast('.')
                val sigEntry = allEntries.firstOrNull {
                    val u = it.name.uppercase(Locale.US)
                    val baseU = baseName.uppercase(Locale.US)
                    u == "$baseU.RSA" || u == "$baseU.EC" || u == "$baseU.DSA"
                } ?: return@use SignatureCheckResult(
                    false,
                    "AAB is missing PKCS#7 signature block matching ${sfEntry.name} (.RSA / .EC / .DSA)."
                )

                val manifestBytes = zf.getInputStream(manifestEntry).use { it.readBytes() }
                val sfBytes = zf.getInputStream(sfEntry).use { it.readBytes() }
                val cmsBytes = zf.getInputStream(sigEntry).use { it.readBytes() }

                // 1. Validate 72-byte UTF-8 line length rule (RFC/JAR spec)
                val manifestLineErr = checkMaxLineLength(manifestBytes, manifestEntry.name)
                if (manifestLineErr != null) return@use SignatureCheckResult(false, manifestLineErr)
                val sfLineErr = checkMaxLineLength(sfBytes, sfEntry.name)
                if (sfLineErr != null) return@use SignatureCheckResult(false, sfLineErr)

                // 2. Parse MANIFEST.MF
                val parsedManifest = parseManifestSections(manifestBytes)
                if (parsedManifest.sections.isEmpty()) {
                    return@use SignatureCheckResult(false, "META-INF/MANIFEST.MF has no signed entry sections.")
                }

                // 3. Parse *.SF and verify manifest digest + main attrs digest
                val parsedSf = parseManifestSections(sfBytes)
                val manifestDigestCheck = verifyHeaderDigest(
                    headers = parsedSf.mainHeaders,
                    prefix = "Digest-Manifest",
                    data = manifestBytes,
                    label = "META-INF/MANIFEST.MF"
                )
                if (manifestDigestCheck != null) {
                    return@use SignatureCheckResult(false, manifestDigestCheck)
                }
                val mainAttrsDigestErr = verifyOptionalHeaderDigest(
                    headers = parsedSf.mainHeaders,
                    prefix = "Digest-Manifest-Main-Attributes",
                    data = parsedManifest.mainBytes,
                    label = "META-INF/MANIFEST.MF main attributes"
                )
                if (mainAttrsDigestErr != null) {
                    return@use SignatureCheckResult(false, mainAttrsDigestErr)
                }

                // 4. Verify every non-signature entry in ZIP against MANIFEST.MF
                val buf = ByteArray(64 * 1024)
                val seenInZip = HashSet<String>()
                var verifiedCount = 0
                for (entry in allEntries) {
                    if (entry.isDirectory) continue
                    if (LocalAabBuilder.isExistingSignatureEntry(entry.name)) continue
                    seenInZip.add(entry.name)
                    val section = parsedManifest.sections[entry.name]
                        ?: return@use SignatureCheckResult(
                            false,
                            "Entry '${entry.name}' is not signed in META-INF/MANIFEST.MF."
                        )
                    val digestErr = zf.getInputStream(entry).use { ins ->
                        verifySectionDigestStream(section.headers, ins, buf, entry.name)
                    }
                    if (digestErr != null) {
                        return@use SignatureCheckResult(false, digestErr)
                    }
                    verifiedCount++
                }
                val staleCount = parsedManifest.sections.keys.count { it !in seenInZip }
                if (staleCount > 0) {
                    warnings.add("MANIFEST.MF references $staleCount entry(ies) no longer present in the archive.")
                }

                // 5. Cryptographically verify PKCS#7 / CMS SignedData over sfBytes
                val cmsCheck = verifyPkcs7OverContent(cmsBytes, sfBytes, sigEntry.name)
                if (!cmsCheck.valid) {
                    return@use SignatureCheckResult(false, cmsCheck.error)
                }
                val cert = cmsCheck.signerCertificate
                if (cert != null) {
                    val certIssues = LocalSigningKeyManager.validateCertificateForPlayStore(cert)
                    if (certIssues.isNotEmpty()) {
                        return@use SignatureCheckResult(false, certIssues.joinToString(" "), warnings, cert, verifiedCount)
                    }
                    if (LocalSigningKeyManager.certificateExpiresBeforePlayCutoff(cert)) {
                        warnings.add("Signing certificate expires before Oct 22, 2033 (${cert.notAfter}); Google Play requires longer validity for new apps.")
                    }
                }

                SignatureCheckResult(
                    valid = true,
                    warnings = warnings,
                    signerCertificate = cert,
                    verifiedEntryCount = verifiedCount
                )
            }
        }.getOrElse { err ->
            SignatureCheckResult(false, "AAB signature verification failed: ${err.message ?: err::class.java.simpleName}")
        }
    }

    private fun checkMaxLineLength(bytes: ByteArray, fileName: String): String? {
        val text = String(bytes, StandardCharsets.UTF_8)
        val lines = text.split("\r\n", "\n")
        for ((idx, line) in lines.withIndex()) {
            val lineUtf8Len = line.toByteArray(StandardCharsets.UTF_8).size
            // RFC/JAR limit is 72 bytes including CRLF -> max 70 content bytes per line.
            if (lineUtf8Len > 70) {
                return "$fileName line ${idx + 1} exceeds 72-byte JAR manifest limit ($lineUtf8Len content bytes)."
            }
        }
        return null
    }

    private data class ManifestSection(
        val name: String,
        val headers: Map<String, String>,
        val rawBytes: ByteArray
    )

    private data class ParsedManifest(
        val mainHeaders: Map<String, String>,
        val mainBytes: ByteArray,
        val sections: LinkedHashMap<String, ManifestSection>
    )

    private fun parseManifestSections(bytes: ByteArray): ParsedManifest {
        val raw = String(bytes, StandardCharsets.UTF_8)
        val blocks = mutableListOf<Pair<String, ByteArray>>()
        var start = 0
        var i = 0
        while (i < raw.length) {
            val sepLen = when {
                raw.startsWith("\r\n\r\n", i) -> 4
                raw.startsWith("\n\n", i) -> 2
                else -> 0
            }
            if (sepLen > 0) {
                val blockStr = raw.substring(start, i + sepLen)
                if (blockStr.isNotBlank()) {
                    blocks.add(blockStr to blockStr.toByteArray(StandardCharsets.UTF_8))
                }
                i += sepLen
                start = i
            } else {
                i++
            }
        }
        if (start < raw.length) {
            val tail = raw.substring(start)
            if (tail.isNotBlank()) {
                blocks.add(tail to tail.toByteArray(StandardCharsets.UTF_8))
            }
        }

        val mainHeaders = if (blocks.isNotEmpty()) parseHeaders(blocks[0].first) else emptyMap()
        val mainBytes = if (blocks.isNotEmpty()) blocks[0].second else ByteArray(0)
        val sections = LinkedHashMap<String, ManifestSection>()
        for (idx in 1 until blocks.size) {
            val (text, rawBytes) = blocks[idx]
            val headers = parseHeaders(text)
            val name = headers["Name"] ?: continue
            sections[name] = ManifestSection(name, headers, rawBytes)
        }
        return ParsedManifest(mainHeaders, mainBytes, sections)
    }

    private fun parseHeaders(block: String): Map<String, String> {
        val unfolded = mutableListOf<String>()
        for (line in block.split("\r\n", "\n")) {
            if (line.isEmpty()) continue
            if (line.startsWith(" ") && unfolded.isNotEmpty()) {
                unfolded[unfolded.lastIndex] = unfolded.last() + line.substring(1)
            } else {
                unfolded.add(line)
            }
        }
        val map = linkedMapOf<String, String>()
        for (line in unfolded) {
            val colon = line.indexOf(':')
            if (colon > 0) {
                val k = line.substring(0, colon).trim()
                val v = line.substring(colon + 1).trim()
                map[k] = v
            }
        }
        return map
    }

    private val SUPPORTED_DIGEST_ALGS = listOf(
        "SHA-256" to "SHA-256",
        "SHA-384" to "SHA-384",
        "SHA-512" to "SHA-512",
        "SHA1" to "SHA-1",
        "SHA-1" to "SHA-1"
    )

    private fun verifyHeaderDigest(
        headers: Map<String, String>,
        prefix: String,
        data: ByteArray,
        label: String
    ): String? {
        for ((hdrPrefix, jcaAlg) in SUPPORTED_DIGEST_ALGS) {
            val expectedB64 = headers["$hdrPrefix-$prefix"] ?: continue
            val actualB64 = Base64.getEncoder().encodeToString(MessageDigest.getInstance(jcaAlg).digest(data))
            return if (expectedB64 == actualB64) null
            else "Digest mismatch for $label ($hdrPrefix-$prefix)."
        }
        return "Signature file is missing $prefix header for $label."
    }

    private fun verifyOptionalHeaderDigest(
        headers: Map<String, String>,
        prefix: String,
        data: ByteArray,
        label: String
    ): String? {
        for ((hdrPrefix, jcaAlg) in SUPPORTED_DIGEST_ALGS) {
            val expectedB64 = headers["$hdrPrefix-$prefix"] ?: continue
            val actualB64 = Base64.getEncoder().encodeToString(MessageDigest.getInstance(jcaAlg).digest(data))
            return if (expectedB64 == actualB64) null
            else "Digest mismatch for $label ($hdrPrefix-$prefix)."
        }
        return null
    }

    private fun verifySectionDigestStream(
        headers: Map<String, String>,
        ins: java.io.InputStream,
        buf: ByteArray,
        entryName: String
    ): String? {
        for ((hdrPrefix, jcaAlg) in SUPPORTED_DIGEST_ALGS) {
            val expectedB64 = headers["$hdrPrefix-Digest"] ?: continue
            val md = MessageDigest.getInstance(jcaAlg)
            while (true) {
                val n = ins.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
            val actualB64 = Base64.getEncoder().encodeToString(md.digest())
            return if (expectedB64 == actualB64) null
            else "Entry '$entryName' digest mismatch ($hdrPrefix-Digest); archive may be corrupted or tampered."
        }
        return "Entry '$entryName' has no supported digest header in META-INF/MANIFEST.MF."
    }

    // --- Minimal DER parser for PKCS#7 / CMS SignedData ---
    private data class DerNode(
        val tag: Int,
        val start: Int,
        val headerEnd: Int,
        val end: Int,
        val data: ByteArray
    ) {
        fun contentBytes(): ByteArray = data.copyOfRange(headerEnd, end)
        fun fullBytes(): ByteArray = data.copyOfRange(start, end)
        fun children(): List<DerNode> {
            val out = mutableListOf<DerNode>()
            var pos = headerEnd
            while (pos < end) {
                val child = parseDer(data, pos, end) ?: break
                out.add(child)
                pos = child.end
            }
            return out
        }
    }

    private fun parseDer(data: ByteArray, offset: Int, limit: Int = data.size): DerNode? {
        if (offset + 2 > limit) return null
        val tag = data[offset].toInt() and 0xFF
        var pos = offset + 1
        val firstLen = data[pos++].toInt() and 0xFF
        val contentLen = if ((firstLen and 0x80) == 0) {
            firstLen
        } else {
            val numBytes = firstLen and 0x7F
            if (numBytes == 0 || numBytes > 4 || pos + numBytes > limit) return null
            var len = 0
            for (i in 0 until numBytes) {
                len = (len shl 8) or (data[pos++].toInt() and 0xFF)
            }
            len
        }
        val end = pos + contentLen
        if (end > limit || end < pos) return null
        return DerNode(tag, offset, pos, end, data)
    }

    private fun verifyPkcs7OverContent(
        cmsBytes: ByteArray,
        sfBytes: ByteArray,
        sigEntryName: String
    ): SignatureCheckResult {
        val contentInfo = parseDer(cmsBytes, 0)
            ?: return SignatureCheckResult(false, "Malformed PKCS#7 block in $sigEntryName.")
        if (contentInfo.tag != 0x30) {
            return SignatureCheckResult(false, "$sigEntryName is not a valid ASN.1 SEQUENCE.")
        }
        val ciChildren = contentInfo.children()
        if (ciChildren.size < 2 || ciChildren[1].tag != 0xA0) {
            return SignatureCheckResult(false, "$sigEntryName is missing SignedData wrapper.")
        }
        val signedData = ciChildren[1].children().firstOrNull { it.tag == 0x30 }
            ?: return SignatureCheckResult(false, "$sigEntryName is missing SignedData SEQUENCE.")
        val sdChildren = signedData.children()
        val certsWrapper = sdChildren.firstOrNull { it.tag == 0xA0 }
            ?: return SignatureCheckResult(false, "$sigEntryName embeds no X.509 certificate.")
        val certNodes = certsWrapper.children().filter { it.tag == 0x30 }
        if (certNodes.isEmpty()) {
            return SignatureCheckResult(false, "$sigEntryName certificate set is empty.")
        }
        val cf = CertificateFactory.getInstance("X.509")
        val certs = certNodes.mapNotNull { node ->
            runCatching {
                cf.generateCertificate(ByteArrayInputStream(node.fullBytes())) as X509Certificate
            }.getOrNull()
        }
        val signerCert = certs.firstOrNull()
            ?: return SignatureCheckResult(false, "Unable to parse X.509 certificate from $sigEntryName.")

        val signerInfosSet = sdChildren.lastOrNull { it.tag == 0x31 }
            ?: return SignatureCheckResult(false, "$sigEntryName is missing SignerInfos.")
        val signerInfo = signerInfosSet.children().firstOrNull { it.tag == 0x30 }
            ?: return SignatureCheckResult(false, "$sigEntryName SignerInfos is empty.")
        val siChildren = signerInfo.children()
        // SignerInfo: version, sid, digestAlgorithm, [0] signedAttrs (opt), signatureAlgorithm, signature
        var idx = 3
        if (siChildren.size < 5) {
            return SignatureCheckResult(false, "$sigEntryName SignerInfo is truncated.")
        }
        val digestAlgOid = decodeOid(siChildren[2].children().firstOrNull()?.contentBytes())
        val digestJca = oidToDigestAlg(digestAlgOid) ?: "SHA-256"

        var signedAttrsNode: DerNode? = null
        if (idx < siChildren.size && siChildren[idx].tag == 0xA0) {
            signedAttrsNode = siChildren[idx]
            idx++
        }
        if (idx + 1 >= siChildren.size) {
            return SignatureCheckResult(false, "$sigEntryName SignerInfo is missing signatureAlgorithm/signature.")
        }
        val sigAlgOid = decodeOid(siChildren[idx].children().firstOrNull()?.contentBytes())
        val rawSigBytes = siChildren[idx + 1].contentBytes()

        val jcaSigAlg = resolveSignatureAlgorithm(digestJca, sigAlgOid, signerCert.publicKey.algorithm)
            ?: return SignatureCheckResult(false, "Unsupported signature algorithm OID '$sigAlgOid' in $sigEntryName.")

        val dataToVerify = if (signedAttrsNode != null) {
            // Verify messageDigest attribute matches digest(sfBytes)
            val sfDigest = MessageDigest.getInstance(digestJca).digest(sfBytes)
            var foundMsgDigest = false
            for (attr in signedAttrsNode.children()) {
                val attrKids = attr.children()
                if (attrKids.size >= 2) {
                    val attrOid = decodeOid(attrKids[0].contentBytes())
                    if (attrOid == "1.2.840.113549.1.9.4") { // messageDigest
                        val valOctet = attrKids[1].children().firstOrNull { it.tag == 0x04 }
                        val attrDigest = valOctet?.contentBytes()
                        if (attrDigest == null || !attrDigest.contentEquals(sfDigest)) {
                            return SignatureCheckResult(false, "$sigEntryName signedAttrs messageDigest does not match .SF content.")
                        }
                        foundMsgDigest = true
                    }
                }
            }
            if (!foundMsgDigest) {
                return SignatureCheckResult(false, "$sigEntryName signedAttrs is missing messageDigest attribute.")
            }
            // RFC 5652 §5.4: replace [0] IMPLICIT tag (0xA0) with SET OF tag (0x31) when verifying.
            val full = signedAttrsNode.fullBytes()
            full[0] = 0x31
            full
        } else {
            sfBytes
        }

        // Match signer certificate by issuerAndSerial if multiple certs exist in chain.
        val verifier = Signature.getInstance(jcaSigAlg)
        var verified = false
        var matchedCert: X509Certificate = signerCert
        for (candidate in certs) {
            val ok = runCatching {
                verifier.initVerify(candidate.publicKey)
                verifier.update(dataToVerify)
                verifier.verify(rawSigBytes)
            }.getOrDefault(false)
            if (ok) {
                verified = true
                matchedCert = candidate
                break
            }
        }
        if (!verified) {
            return SignatureCheckResult(false, "Cryptographic PKCS#7 signature verification failed for $sigEntryName.")
        }
        return SignatureCheckResult(true, signerCertificate = matchedCert)
    }

    private fun decodeOid(bytes: ByteArray?): String {
        if (bytes == null || bytes.isEmpty()) return ""
        val first = bytes[0].toInt() and 0xFF
        val sb = StringBuilder()
        if (first < 40) {
            sb.append("0.").append(first)
        } else if (first < 80) {
            sb.append("1.").append(first - 40)
        } else {
            sb.append("2.").append(first - 80)
        }
        var i = 1
        while (i < bytes.size) {
            var value = 0L
            while (i < bytes.size) {
                val b = bytes[i++].toInt() and 0xFF
                value = (value shl 7) or (b and 0x7F).toLong()
                if ((b and 0x80) == 0) break
            }
            sb.append('.').append(value)
        }
        return sb.toString()
    }

    private fun oidToDigestAlg(oid: String): String? = when (oid) {
        "2.16.840.1.101.3.4.2.1" -> "SHA-256"
        "2.16.840.1.101.3.4.2.2" -> "SHA-384"
        "2.16.840.1.101.3.4.2.3" -> "SHA-512"
        "1.3.14.3.2.26" -> "SHA-1"
        else -> null
    }

    private fun resolveSignatureAlgorithm(digestAlg: String, sigOid: String, keyAlg: String): String? {
        val digestPrefix = digestAlg.replace("-", "")
        return when (sigOid) {
            "1.2.840.113549.1.1.1" -> "${digestPrefix}withRSA"
            "1.2.840.113549.1.1.11" -> "SHA256withRSA"
            "1.2.840.113549.1.1.12" -> "SHA384withRSA"
            "1.2.840.113549.1.1.13" -> "SHA512withRSA"
            "1.2.840.113549.1.1.5" -> "SHA1withRSA"
            "1.2.840.10045.4.3.2" -> "SHA256withECDSA"
            "1.2.840.10045.4.3.3" -> "SHA384withECDSA"
            "1.2.840.10045.4.3.4" -> "SHA512withECDSA"
            "1.2.840.10045.2.1" -> "${digestPrefix}withECDSA"
            "2.16.840.1.101.3.4.3.2" -> "SHA256withDSA"
            "1.2.840.10040.4.1" -> "${digestPrefix}withDSA"
            else -> when (keyAlg.uppercase(Locale.US)) {
                "RSA" -> "${digestPrefix}withRSA"
                "EC", "ECDSA" -> "${digestPrefix}withECDSA"
                "DSA" -> "${digestPrefix}withDSA"
                else -> null
            }
        }
    }
}
