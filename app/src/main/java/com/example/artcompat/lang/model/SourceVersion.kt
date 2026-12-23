package com.example.artcompat.lang.model

/**
 * ART-safe shim for `javax.lang.model.SourceVersion`, required by ECJ
 * (`org.eclipse.jdt.internal.compiler.batch.FileSystem.<clinit>`) and APT interfaces.
 */
enum class SourceVersion {
    RELEASE_0,
    RELEASE_1,
    RELEASE_2,
    RELEASE_3,
    RELEASE_4,
    RELEASE_5,
    RELEASE_6,
    RELEASE_7,
    RELEASE_8,
    RELEASE_9,
    RELEASE_10,
    RELEASE_11,
    RELEASE_12,
    RELEASE_13,
    RELEASE_14,
    RELEASE_15,
    RELEASE_16,
    RELEASE_17,
    RELEASE_18,
    RELEASE_19,
    RELEASE_20,
    RELEASE_21;

    companion object {
        private val KEYWORDS: Set<String> = setOf(
            "abstract", "assert", "boolean", "break", "byte", "case", "catch", "char",
            "class", "const", "continue", "default", "do", "double", "else", "enum",
            "extends", "false", "final", "finally", "float", "for", "goto", "if",
            "implements", "import", "instanceof", "int", "interface", "long", "native",
            "new", "null", "package", "private", "protected", "public", "return", "short",
            "static", "strictfp", "super", "switch", "synchronized", "this", "throw",
            "throws", "transient", "true", "try", "void", "volatile", "while", "_"
        )

        @JvmStatic
        fun latest(): SourceVersion = RELEASE_21

        @JvmStatic
        fun latestSupported(): SourceVersion = RELEASE_21

        @JvmStatic
        fun isIdentifier(name: CharSequence): Boolean {
            if (name.isEmpty()) return false
            val first = Character.codePointAt(name, 0)
            if (!Character.isJavaIdentifierStart(first)) return false
            var i = Character.charCount(first)
            while (i < name.length) {
                val cp = Character.codePointAt(name, i)
                if (!Character.isJavaIdentifierPart(cp)) return false
                i += Character.charCount(cp)
            }
            return true
        }

        @JvmStatic
        fun isName(name: CharSequence): Boolean = isName(name, latest())

        @JvmStatic
        fun isName(name: CharSequence, version: SourceVersion): Boolean {
            val s = name.toString()
            if (s.isEmpty()) return false
            return s.split('.').all { part -> isIdentifier(part) && !isKeyword(part, version) }
        }

        @JvmStatic
        fun isKeyword(s: CharSequence): Boolean = isKeyword(s, latest())

        @JvmStatic
        fun isKeyword(s: CharSequence, version: SourceVersion): Boolean {
            val str = s.toString()
            if (str == "_") return version >= RELEASE_9
            return str in KEYWORDS
        }
    }
}
