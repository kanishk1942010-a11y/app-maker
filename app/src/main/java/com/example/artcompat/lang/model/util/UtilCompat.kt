package com.example.artcompat.lang.model.util

import com.example.artcompat.lang.model.element.Element
import com.example.artcompat.lang.model.element.TypeElement

interface Elements {
    enum class Origin {
        EXPLICIT, MANDATED, SYNTHETIC
    }

    fun getTypeElement(name: CharSequence): TypeElement? = null
}

interface Types

object ElementFilter {
    @JvmStatic
    fun typesIn(elements: Iterable<Element>): List<TypeElement> =
        elements.filterIsInstance<TypeElement>()

    @JvmStatic
    fun typesIn(elements: Set<Element>): Set<TypeElement> =
        elements.filterIsInstance<TypeElement>().toCollection(linkedSetOf())
}
