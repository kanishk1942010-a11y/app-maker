package com.example.artcompat.annotation.processing

import com.example.artcompat.lang.model.element.Element
import com.example.artcompat.lang.model.util.Elements
import com.example.artcompat.lang.model.util.Types

interface Filer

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
    fun process(annotations: Set<Element>?, roundEnv: RoundEnvironment?): Boolean = false
}

interface RoundEnvironment {
    fun processingOver(): Boolean = true
    fun errorRaised(): Boolean = false
}
