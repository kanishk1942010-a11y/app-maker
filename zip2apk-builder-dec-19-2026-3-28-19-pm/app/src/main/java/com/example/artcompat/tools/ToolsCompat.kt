package com.example.artcompat.tools

import java.io.Closeable
import java.io.Flushable
import java.net.URI

interface JavaFileObject {
    enum class Kind(val extension: String) {
        SOURCE(".java"),
        CLASS(".class"),
        HTML(".html"),
        OTHER("")
    }

    fun toUri(): URI? = null
    fun getName(): String = ""
    fun getKind(): Kind = Kind.OTHER
}

interface JavaFileManager : Closeable, Flushable {
    interface Location {
        fun getName(): String
        fun isOutputLocation(): Boolean
    }

    override fun close() {}
    override fun flush() {}
}

enum class StandardLocation : JavaFileManager.Location {
    CLASS_OUTPUT,
    SOURCE_OUTPUT,
    CLASS_PATH,
    SOURCE_PATH,
    ANNOTATION_PROCESSOR_PATH,
    PLATFORM_CLASS_PATH,
    NATIVE_HEADER_OUTPUT,
    MODULE_SOURCE_PATH,
    UPGRADE_MODULE_PATH,
    SYSTEM_MODULES,
    MODULE_PATH,
    PATCH_MODULE_PATH;

    override fun getName(): String = name
    override fun isOutputLocation(): Boolean =
        this == CLASS_OUTPUT || this == SOURCE_OUTPUT || this == NATIVE_HEADER_OUTPUT
}
