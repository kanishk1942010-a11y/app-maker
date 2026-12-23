package com.example.artcompat.script

import java.io.Reader

open class ScriptException : Exception {
    constructor(message: String?) : super(message)
    constructor(cause: Throwable?) : super(cause)
    constructor(message: String?, cause: Throwable?) : super(message, cause)
}

interface Bindings : MutableMap<String, Any?>

open class SimpleBindings(
    private val map: MutableMap<String, Any?> = LinkedHashMap()
) : Bindings, MutableMap<String, Any?> by map

interface ScriptContext {
    fun setBindings(bindings: Bindings?, scope: Int)
    fun getBindings(scope: Int): Bindings?
    fun setAttribute(name: String, value: Any?, scope: Int)
    fun getAttribute(name: String, scope: Int): Any?
    fun getAttribute(name: String): Any?
    fun removeAttribute(name: String, scope: Int): Any?

    companion object {
        const val ENGINE_SCOPE: Int = 100
        const val GLOBAL_SCOPE: Int = 200
    }
}

interface ScriptEngineFactory {
    fun getEngineName(): String
    fun getEngineVersion(): String
    fun getExtensions(): List<String>
    fun getMimeTypes(): List<String>
    fun getNames(): List<String>
    fun getLanguageName(): String
    fun getLanguageVersion(): String
    fun getParameter(key: String?): Any?
    fun getMethodCallSyntax(obj: String?, m: String?, vararg args: String?): String
    fun getOutputStatement(toDisplay: String?): String
    fun getProgram(vararg statements: String?): String
    fun getScriptEngine(): ScriptEngine
}

interface ScriptEngine {
    @Throws(ScriptException::class)
    fun eval(script: String?, context: ScriptContext?): Any?

    @Throws(ScriptException::class)
    fun eval(reader: Reader?, context: ScriptContext?): Any?

    @Throws(ScriptException::class)
    fun eval(script: String?): Any?

    @Throws(ScriptException::class)
    fun eval(reader: Reader?): Any?

    @Throws(ScriptException::class)
    fun eval(script: String?, n: Bindings?): Any?

    @Throws(ScriptException::class)
    fun eval(reader: Reader?, n: Bindings?): Any?

    fun put(key: String, value: Any?)
    fun get(key: String): Any?
    fun getBindings(scope: Int): Bindings?
    fun setBindings(bindings: Bindings?, scope: Int)
    fun createBindings(): Bindings
    fun getContext(): ScriptContext?
    fun setContext(context: ScriptContext?)
    fun getFactory(): ScriptEngineFactory
}

abstract class CompiledScript {
    @Throws(ScriptException::class)
    abstract fun eval(context: ScriptContext?): Any?

    @Throws(ScriptException::class)
    open fun eval(bindings: Bindings?): Any? = eval(getEngine().getContext())

    @Throws(ScriptException::class)
    open fun eval(): Any? = eval(getEngine().getContext())

    abstract fun getEngine(): ScriptEngine
}

interface Compilable {
    @Throws(ScriptException::class)
    fun compile(script: String?): CompiledScript

    @Throws(ScriptException::class)
    fun compile(script: Reader?): CompiledScript
}

interface Invocable {
    @Throws(ScriptException::class, NoSuchMethodException::class)
    fun invokeMethod(thiz: Any?, name: String?, vararg args: Any?): Any?

    @Throws(ScriptException::class, NoSuchMethodException::class)
    fun invokeFunction(name: String?, vararg args: Any?): Any?

    fun <T> getInterface(clasz: Class<T>): T?
    fun <T> getInterface(thiz: Any?, clasz: Class<T>): T?
}

abstract class AbstractScriptEngine() : ScriptEngine {
    @JvmField
    protected var context: ScriptContext? = null

    constructor(n: Bindings?) : this() {
        context = null
    }

    override fun setContext(context: ScriptContext?) {
        this.context = context
    }

    override fun getContext(): ScriptContext? = context

    override fun getBindings(scope: Int): Bindings? = context?.getBindings(scope)

    override fun setBindings(bindings: Bindings?, scope: Int) {
        context?.setBindings(bindings, scope)
    }

    override fun put(key: String, value: Any?) {
        getBindings(ScriptContext.ENGINE_SCOPE)?.put(key, value)
    }

    override fun get(key: String): Any? = getBindings(ScriptContext.ENGINE_SCOPE)?.get(key)

    override fun eval(script: String?): Any? = eval(script, context)

    override fun eval(reader: Reader?): Any? = eval(reader, context)

    override fun eval(script: String?, n: Bindings?): Any? = eval(script, context)

    override fun eval(reader: Reader?, n: Bindings?): Any? = eval(reader, context)
}
