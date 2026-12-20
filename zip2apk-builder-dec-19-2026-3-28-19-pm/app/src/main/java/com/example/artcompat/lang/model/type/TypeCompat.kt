package com.example.artcompat.lang.model.type

import com.example.artcompat.lang.model.AnnotatedConstruct
import com.example.artcompat.lang.model.element.Element

enum class TypeKind {
    BOOLEAN, BYTE, SHORT, INT, LONG, CHAR, FLOAT, DOUBLE, VOID, NONE, NULL,
    ARRAY, DECLARED, ERROR, TYPEVAR, WILDCARD, PACKAGE, EXECUTABLE, OTHER,
    UNION, INTERSECTION, MODULE
}

interface TypeMirror : AnnotatedConstruct {
    fun getKind(): TypeKind
    fun <R, P> accept(v: TypeVisitor<R, P>, p: P): R? = null
}

interface TypeVisitor<R, P> {
    fun visit(t: TypeMirror?, p: P): R? = null
    fun visit(t: TypeMirror?): R? = null
    fun visitPrimitive(t: PrimitiveType?, p: P): R? = null
    fun visitNull(t: NullType?, p: P): R? = null
    fun visitArray(t: ArrayType?, p: P): R? = null
    fun visitDeclared(t: DeclaredType?, p: P): R? = null
    fun visitError(t: ErrorType?, p: P): R? = null
    fun visitTypeVariable(t: TypeVariable?, p: P): R? = null
    fun visitWildcard(t: WildcardType?, p: P): R? = null
    fun visitExecutable(t: ExecutableType?, p: P): R? = null
    fun visitNoType(t: NoType?, p: P): R? = null
    fun visitUnknown(t: TypeMirror?, p: P): R? = null
}

interface NoType : TypeMirror

interface NullType : TypeMirror

interface PrimitiveType : TypeMirror

interface ArrayType : TypeMirror {
    fun getComponentType(): TypeMirror?
}

interface DeclaredType : TypeMirror {
    fun asElement(): Element?
    fun getEnclosingType(): TypeMirror?
    fun getTypeArguments(): List<TypeMirror>
}

interface ErrorType : DeclaredType

interface ExecutableType : TypeMirror {
    fun getTypeVariables(): List<TypeVariable> = emptyList()
    fun getReturnType(): TypeMirror? = null
    fun getParameterTypes(): List<TypeMirror> = emptyList()
    fun getReceiverType(): TypeMirror? = null
    fun getThrownTypes(): List<TypeMirror> = emptyList()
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

open class MirroredTypeException(@Transient private val type: TypeMirror?) :
    RuntimeException("Attempt to access Class object for TypeMirror $type") {
    fun getTypeMirror(): TypeMirror? = type
}

open class MirroredTypesException(@Transient private val types: List<TypeMirror>?) :
    RuntimeException("Attempt to access Class objects for TypeMirrors $types") {
    fun getTypeMirrors(): List<TypeMirror>? = types
}
