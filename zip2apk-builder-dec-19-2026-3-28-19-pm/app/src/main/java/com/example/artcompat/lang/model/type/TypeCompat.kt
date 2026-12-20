package com.example.artcompat.lang.model.type

import com.example.artcompat.lang.model.AnnotatedConstruct
import com.example.artcompat.lang.model.element.Element

enum class TypeKind {
    BOOLEAN, BYTE, SHORT, INT, LONG, CHAR, FLOAT, DOUBLE, VOID, NONE, NULL,
    ARRAY, DECLARED, ERROR, TYPEVAR, WILDCARD, PACKAGE, EXECUTABLE, OTHER, UNION, INTERSECTION
}

interface TypeMirror : AnnotatedConstruct {
    fun getKind(): TypeKind
}

interface NoType : TypeMirror

interface ArrayType : TypeMirror {
    fun getComponentType(): TypeMirror?
}

interface DeclaredType : TypeMirror {
    fun asElement(): Element?
    fun getEnclosingType(): TypeMirror?
    fun getTypeArguments(): List<TypeMirror>
}

interface TypeVariable : TypeMirror {
    fun asElement(): Element?
    fun getUpperBound(): TypeMirror?
    fun getLowerBound(): TypeMirror?
}

interface WildcardType : TypeMirror {
    fun getExtendsBound(): TypeMirror?
    fun getSuperBound(): TypeMirror?
}
