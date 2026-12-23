package com.example.artcompat.nio

import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

/**
 * ART-safe replacement for Java 11 `Files.readString(Path)` which is missing from android-36/android.jar.
 */
object FilesCompat {
    @JvmStatic
    @Throws(IOException::class)
    fun readString(path: Path): String {
        return String(Files.readAllBytes(path), StandardCharsets.UTF_8)
    }
}
