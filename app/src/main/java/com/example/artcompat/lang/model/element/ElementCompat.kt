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

interface AnnotationValueVisitor<R, P> {
    fun visit(av: AnnotationValue?, p: P): R? = null
    fun visit(av: AnnotationValue?): R? = null
    fun visitBoolean(b: Boolean, p: P): R? = null
    fun visitByte(b: Byte, p: P): R? = null
    fun visitChar(c: Char, p: P): R? = null
    fun visitDouble(d: Double, p: P): R? = null
    fun visitFloat(f: Float, p: P): R? = null
    fun visitInt(i: Int, p: P): R? = null
    fun visitLong(i: Long, p: P): R? = null
    fun visitShort(s: Short, p: P): R? = null
    fun visitString(s: String?, p: P): R? = null
    fun visitType(t: TypeMirror?, p: P): R? = null
    fun visitEnumConstant(c: VariableElement?, p: P): R? = null
    fun visitAnnotation(a: AnnotationMirror?, p: P): R? = null
    fun visitArray(vals: List<AnnotationValue>?, p: P): R? = null
    fun visitUnknown(av: AnnotationValue?, p: P): R? = null
}

interface AnnotationMirror {
    fun getAnnotationType(): DeclaredType?
    fun getElementValues(): Map<ExecutableElement, AnnotationValue>
}

enum class ElementKind {
    PACKAGE, ENUM, CLASS, ANNOTATION_TYPE, INTERFACE, ENUM_CONSTANT, FIELD,
    PARAMETER, LOCAL_VARIABLE, EXCEPTION_PARAMETER, METHOD, CONSTRUCTOR,
    STATIC_INIT, INSTANCE_INIT, TYPE_PARAMETER, OTHER, RESOURCE_VARIABLE,
    MODULE, RECORD, RECORD_COMPONENT, BINDING_VARIABLE
}

enum class NestingKind {
    TOP_LEVEL, MEMBER, LOCAL, ANONYMOUS;

    fun isNested(): Boolean = this != TOP_LEVEL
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
    fun <R, P> accept(v: ElementVisitor<R, P>, p: P): R? = null
}

interface ElementVisitor<R, P> {
    fun visit(e: Element?, p: P): R? = null
    fun visit(e: Element?): R? = null
    fun visitPackage(e: PackageElement?, p: P): R? = null
    fun visitType(e: TypeElement?, p: P): R? = null
    fun visitVariable(e: VariableElement?, p: P): R? = null
    fun visitExecutable(e: ExecutableElement?, p: P): R? = null
    fun visitTypeParameter(e: TypeParameterElement?, p: P): R? = null
    fun visitUnknown(e: Element?, p: P): R? = null
    fun visitModule(e: ModuleElement?, p: P): R? = visitUnknown(e, p)
    fun visitRecordComponent(e: RecordComponentElement?, p: P): R? = visitUnknown(e, p)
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
    fun getNestingKind(): NestingKind = NestingKind.TOP_LEVEL
}

interface TypeParameterElement : Element {
    fun getGenericElement(): Element? = null
    fun getBounds(): List<TypeMirror> = emptyList()
}

interface VariableElement : Element {
    fun getConstantValue(): Any? = null
}

interface RecordComponentElement : Element {
    fun getAccessor(): ExecutableElement? = null
}

interface ExecutableElement : Element {
    fun getTypeParameters(): List<TypeParameterElement> = emptyList()
    fun getReturnType(): TypeMirror? = null
    fun getParameters(): List<VariableElement> = emptyList()
    fun isVarArgs(): Boolean = false
    fun getDefaultValue(): AnnotationValue? = null
}

interface ModuleElement : QualifiedNameable {
    fun isOpen(): Boolean = false
    fun isUnnamed(): Boolean = false
    fun getDirectives(): List<Directive> = emptyList()

    enum class DirectiveKind {
        REQUIRES, EXPORTS, OPENS, USES, PROVIDES
    }

    interface Directive {
        fun getKind(): DirectiveKind
        fun <R, P> accept(v: DirectiveVisitor<R, P>, p: P): R? = null
    }

    interface DirectiveVisitor<R, P> {
        fun visit(d: Directive?): R? = null
        fun visit(d: Directive?, p: P): R? = null
        fun visitRequires(d: RequiresDirective?, p: P): R? = null
        fun visitExports(d: ExportsDirective?, p: P): R? = null
        fun visitOpens(d: OpensDirective?, p: P): R? = null
        fun visitUses(d: UsesDirective?, p: P): R? = null
        fun visitProvides(d: ProvidesDirective?, p: P): R? = null
        fun visitUnknown(d: Directive?, p: P): R? = null
    }

    interface RequiresDirective : Directive {
        fun isStatic(): Boolean = false
        fun isTransitive(): Boolean = false
        fun getDependency(): ModuleElement? = null
    }

    interface ExportsDirective : Directive {
        fun getPackage(): PackageElement? = null
        fun getTargetModules(): List<ModuleElement>? = null
    }

    interface OpensDirective : Directive {
        fun getPackage(): PackageElement? = null
        fun getTargetModules(): List<ModuleElement>? = null
    }

    interface UsesDirective : Directive {
        fun getService(): TypeElement? = null
    }

    interface ProvidesDirective : Directive {
        fun getService(): TypeElement? = null
        fun getImplementations(): List<TypeElement> = emptyList()
    }
}
