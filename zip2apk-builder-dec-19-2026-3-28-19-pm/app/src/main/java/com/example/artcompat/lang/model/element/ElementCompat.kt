package com.example.artcompat.lang.model.element

import com.example.artcompat.lang.model.AnnotatedConstruct
import com.example.artcompat.lang.model.type.DeclaredType
import com.example.artcompat.lang.model.type.TypeMirror

interface Name : CharSequence {
    fun contentEquals(cs: CharSequence): Boolean
}

interface AnnotationValue {
    fun getValue(): Any?
}

interface AnnotationMirror {
    fun getAnnotationType(): DeclaredType?
    fun getElementValues(): Map<ExecutableElement, AnnotationValue>
}

enum class ElementKind {
    PACKAGE, ENUM, CLASS, ANNOTATION_TYPE, INTERFACE, ENUM_CONSTANT, FIELD,
    PARAMETER, LOCAL_VARIABLE, EXCEPTION_PARAMETER, METHOD, CONSTRUCTOR,
    STATIC_INIT, INSTANCE_INIT, TYPE_PARAMETER, OTHER, RESOURCE_VARIABLE, MODULE
}

enum class Modifier {
    PUBLIC, PROTECTED, PRIVATE, ABSTRACT, DEFAULT, STATIC, SEALED,
    NON_SEALED, FINAL, TRANSIENT, VOLATILE, SYNCHRONIZED, NATIVE, STRICTFP
}

interface Element : AnnotatedConstruct {
    fun asType(): TypeMirror?
    fun getKind(): ElementKind
    fun getModifiers(): Set<Modifier>
    fun getSimpleName(): Name
    fun getEnclosingElement(): Element?
    fun getEnclosedElements(): List<Element>
}

interface QualifiedNameable : Element {
    fun getQualifiedName(): Name
}

interface PackageElement : QualifiedNameable {
    fun isUnnamed(): Boolean = false
}

interface TypeElement : QualifiedNameable {
    fun getSuperclass(): TypeMirror? = null
    fun getInterfaces(): List<TypeMirror> = emptyList()
    fun getTypeParameters(): List<TypeParameterElement> = emptyList()
}

interface TypeParameterElement : Element {
    fun getGenericElement(): Element? = null
    fun getBounds(): List<TypeMirror> = emptyList()
}

interface VariableElement : Element {
    fun getConstantValue(): Any? = null
}

interface ExecutableElement : Element {
    fun getTypeParameters(): List<TypeParameterElement> = emptyList()
    fun getReturnType(): TypeMirror? = null
    fun getParameters(): List<VariableElement> = emptyList()
    fun isVarArgs(): Boolean = false
    fun getDefaultValue(): AnnotationValue? = null
}
