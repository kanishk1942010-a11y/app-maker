package com.example.artcompat.tools

import java.io.Closeable
import java.io.Flushable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.Reader
import java.io.StringWriter
import java.io.Writer
import java.net.URI
import java.nio.charset.Charset
import java.nio.file.Path
import java.util.Locale

interface Diagnostic<S> {
    enum class Kind {
        ERROR, WARNING, MANDATORY_WARNING, NOTE, OTHER
    }

    fun getKind(): Kind? = Kind.OTHER
    fun getSource(): S? = null
    fun getPosition(): Long = -1L
    fun getStartPosition(): Long = -1L
    fun getEndPosition(): Long = -1L
    fun getLineNumber(): Long = -1L
    fun getColumnNumber(): Long = -1L
    fun getCode(): String? = null
    fun getMessage(locale: Locale?): String? = null
}

interface DiagnosticListener<S> {
    fun report(diagnostic: Diagnostic<out S>?)
}

interface FileObject {
    fun toUri(): URI? = null
    fun getName(): String = ""

    @Throws(IOException::class)
    fun openInputStream(): InputStream? = null

    @Throws(IOException::class)
    fun openOutputStream(): OutputStream? = null

    @Throws(IOException::class)
    fun openReader(ignoreEncodingErrors: Boolean): Reader? = null

    @Throws(IOException::class)
    fun getCharContent(ignoreEncodingErrors: Boolean): CharSequence? = null

    @Throws(IOException::class)
    fun openWriter(): Writer? = StringWriter()

    fun getLastModified(): Long = 0L
    fun delete(): Boolean = false
}

interface JavaFileObject : FileObject {
    enum class Kind(val extension: String) {
        SOURCE(".java"),
        CLASS(".class"),
        HTML(".html"),
        OTHER("")
    }

    fun getKind(): Kind = Kind.OTHER
    fun isNameCompatible(simpleName: String?, kind: Kind?): Boolean = false
}

open class SimpleJavaFileObject protected constructor(
    @JvmField protected val uri: URI?,
    @JvmField protected val kind: JavaFileObject.Kind?
) : JavaFileObject {
    override fun toUri(): URI? = uri
    override fun getName(): String = uri?.path ?: ""
    override fun getKind(): JavaFileObject.Kind = kind ?: JavaFileObject.Kind.OTHER
}

open class ForwardingJavaFileObject<F : JavaFileObject> protected constructor(
    @JvmField protected val fileObject: F
) : JavaFileObject {
    override fun toUri(): URI? = fileObject.toUri()
    override fun getName(): String = fileObject.getName()
    override fun openInputStream(): InputStream? = fileObject.openInputStream()
    override fun openOutputStream(): OutputStream? = fileObject.openOutputStream()
    override fun openReader(ignoreEncodingErrors: Boolean): Reader? = fileObject.openReader(ignoreEncodingErrors)
    override fun getCharContent(ignoreEncodingErrors: Boolean): CharSequence? = fileObject.getCharContent(ignoreEncodingErrors)
    override fun openWriter(): Writer? = fileObject.openWriter()
    override fun getLastModified(): Long = fileObject.getLastModified()
    override fun delete(): Boolean = fileObject.delete()
    override fun getKind(): JavaFileObject.Kind = fileObject.getKind()
}

interface JavaFileManager : Closeable, Flushable {
    interface Location {
        fun getName(): String
        fun isOutputLocation(): Boolean
        fun isModuleOrientedLocation(): Boolean = false
    }

    fun getClassLoader(location: Location?): ClassLoader? = null

    @Throws(IOException::class)
    fun list(
        location: Location?,
        packageName: String?,
        kinds: Set<JavaFileObject.Kind>?,
        recurse: Boolean
    ): Iterable<JavaFileObject> = emptyList()

    fun handleOption(current: String?, remaining: Iterator<String>?): Boolean = false
    fun hasLocation(location: Location?): Boolean = false

    @Throws(IOException::class)
    fun getJavaFileForInput(location: Location?, className: String?, kind: JavaFileObject.Kind?): JavaFileObject? = null

    @Throws(IOException::class)
    fun getJavaFileForOutput(
        location: Location?,
        className: String?,
        kind: JavaFileObject.Kind?,
        sibling: FileObject?
    ): JavaFileObject? = null

    @Throws(IOException::class)
    fun getFileForInput(location: Location?, packageName: String?, relativeName: String?): FileObject? = null

    @Throws(IOException::class)
    fun getFileForOutput(
        location: Location?,
        packageName: String?,
        relativeName: String?,
        sibling: FileObject?
    ): FileObject? = null

    @Throws(IOException::class)
    fun getLocationForModule(location: Location?, moduleName: String?): Location? = null

    @Throws(IOException::class)
    fun contains(location: Location?, fo: FileObject?): Boolean = false

    override fun close() {}
    override fun flush() {}
}

interface StandardJavaFileManager : JavaFileManager {
    fun getLocation(location: JavaFileManager.Location?): Iterable<java.io.File>? = null
    fun getLocationAsPaths(location: JavaFileManager.Location?): Iterable<Path>? = null

    @Throws(IOException::class)
    fun setLocationForModule(
        location: JavaFileManager.Location?,
        moduleName: String?,
        paths: Collection<Path>?
    ) {}
}

enum class StandardLocation : JavaFileManager.Location {
    CLASS_OUTPUT,
    SOURCE_OUTPUT,
    CLASS_PATH,
    SOURCE_PATH,
    ANNOTATION_PROCESSOR_PATH,
    ANNOTATION_PROCESSOR_MODULE_PATH,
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

interface JavaCompiler {
    interface CompilationTask {
        fun call(): Boolean = false
    }

    fun getTask(
        out: Writer?,
        fileManager: JavaFileManager?,
        diagnosticListener: DiagnosticListener<in JavaFileObject>?,
        options: Iterable<String>?,
        classes: Iterable<String>?,
        compilationUnits: Iterable<JavaFileObject>?
    ): CompilationTask? = null

    fun getStandardFileManager(
        diagnosticListener: DiagnosticListener<in JavaFileObject>?,
        locale: Locale?,
        charset: Charset?
    ): StandardJavaFileManager? = null
}
