package com.example.artcompat.lang.model

import com.example.artcompat.lang.model.element.AnnotationMirror

interface AnnotatedConstruct {
    fun getAnnotationMirrors(): List<AnnotationMirror> = emptyList()
}
