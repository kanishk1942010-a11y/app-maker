package com.example.artcompat.lang

import java.util.WeakHashMap

/**
 * ART-compatible drop-in shim for `java.lang.ClassValue`, which Android only added in API 34.
 * Required by Kotlin compiler's shaded IntelliJ classes (`MethodHandleCache`, `ClearableClassValue`,
 * `PropertyCollector`, `XmlSerializerPropertyCollectorListClassValue`) on Android 8–13 (API 26–33).
 */
abstract class ClassValue<T> {
    private val cache = WeakHashMap<Class<*>, Box<T>>()

    private class Box<T>(val value: T)

    protected abstract fun computeValue(type: Class<*>): T

    open fun get(type: Class<*>): T {
        synchronized(cache) {
            cache[type]?.let { return it.value }
        }
        val computed = computeValue(type)
        synchronized(cache) {
            val existing = cache[type]
            if (existing != null) return existing.value
            cache[type] = Box(computed)
            return computed
        }
    }

    open fun remove(type: Class<*>) {
        synchronized(cache) {
            cache.remove(type)
        }
    }
}
