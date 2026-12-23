package com.example.artcompat.annotation.processing

import com.example.artcompat.lang.model.SourceVersion
import com.example.artcompat.lang.model.element.Element
import com.example.artcompat.lang.model.element.TypeElement
import com.example.artcompat.lang.model.util.Elements
import com.example.artcompat.lang.model.util.Types
import java.io.IOException

interface Filer

open class FilerException(message: String? = null) : IOException(message)

interface Messager

interface ProcessingEnvironment {
    fun getOptions(): Map<String, String> = emptyMap()
    fun getMessager(): Messager? = null
    fun getFiler(): Filer? = null
    fun getElementUtils(): Elements? = null
    fun getTypeUtils(): Types? = null
}

interface Processor {
    fun init(processingEnv: ProcessingEnvironment?) {}
    fun getSupportedOptions(): Set<String> = emptySet()
    fun getSupportedAnnotationTypes(): Set<String> = emptySet()
    fun getSupportedSourceVersion(): SourceVersion? = SourceVersion.latestSupported()
    fun process(annotations: Set<TypeElement>?, roundEnv: RoundEnvironment?): Boolean = false
}

interface RoundEnvironment {
    fun processingOver(): Boolean = true
    fun errorRaised(): Boolean = false
    fun getRootElements(): Set<Element> = emptySet()
}
