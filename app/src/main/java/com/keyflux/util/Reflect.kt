package com.keyflux.util

import android.app.Application
import java.lang.reflect.Field
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method

// Plain reflection helpers replacing legacy XposedHelpers and AndroidAppHelper
// under libxposed API 102 (which forbids calling de.robv.android.xposed APIs).
internal object Reflect {

    fun findClass(name: String, classLoader: ClassLoader?): Class<*> =
        Class.forName(name, false, classLoader)

    fun findMethod(clazz: Class<*>, name: String, vararg paramTypes: Class<*>): Method {
        var current: Class<*>? = clazz
        while (current != null) {
            try {
                return current.getDeclaredMethod(name, *paramTypes).apply { isAccessible = true }
            } catch (_: NoSuchMethodException) {
                current = current.superclass
            }
        }
        throw NoSuchMethodException("${clazz.name}#$name(${paramTypes.joinToString { it.name }})")
    }

    fun findMethod(
        className: String,
        classLoader: ClassLoader?,
        name: String,
        vararg paramTypes: Class<*>
    ): Method = findMethod(findClass(className, classLoader), name, *paramTypes)

    fun findField(clazz: Class<*>, name: String): Field {
        var current: Class<*>? = clazz
        while (current != null) {
            try {
                return current.getDeclaredField(name).apply { isAccessible = true }
            } catch (_: NoSuchFieldException) {
                current = current.superclass
            }
        }
        throw NoSuchFieldException("${clazz.name}#$name")
    }

    fun getField(obj: Any, name: String): Any? = findField(obj.javaClass, name).get(obj)

    fun setField(obj: Any, name: String, value: Any?) {
        findField(obj.javaClass, name).set(obj, value)
    }

    fun setBooleanField(obj: Any, name: String, value: Boolean) {
        findField(obj.javaClass, name).setBoolean(obj, value)
    }

    fun call(obj: Any, name: String, vararg args: Any?): Any? {
        val method = resolveMethod(obj.javaClass, name, args)
            ?: throw NoSuchMethodException("${obj.javaClass.name}#$name/${args.size}")
        method.isAccessible = true
        return try {
            method.invoke(obj, *args)
        } catch (e: InvocationTargetException) {
            throw e.targetException ?: e
        }
    }

    @Suppress("PrivateApi")
    fun currentApplication(): Application? = try {
        Class.forName("android.app.ActivityThread")
            .getMethod("currentApplication")
            .invoke(null) as? Application
    } catch (_: Throwable) {
        null
    }

    private fun resolveMethod(start: Class<*>, name: String, args: Array<out Any?>): Method? {
        var fallback: Method? = null
        var current: Class<*>? = start
        while (current != null) {
            for (method in current.declaredMethods) {
                if (method.name != name || method.parameterTypes.size != args.size) continue
                if (matches(method.parameterTypes, args, exact = true)) return method
                if (fallback == null && matches(method.parameterTypes, args, exact = false)) {
                    fallback = method
                }
            }
            current = current.superclass
        }
        return fallback
    }

    private fun matches(params: Array<Class<*>>, args: Array<out Any?>, exact: Boolean): Boolean {
        for (i in params.indices) {
            val arg = args[i]
            val p = params[i]
            if (arg == null) {
                if (p.isPrimitive) return false
                continue
            }
            val boxed = box(p)
            if (exact) {
                if (boxed != arg.javaClass) return false
            } else {
                if (!boxed.isInstance(arg)) return false
            }
        }
        return true
    }

    private fun box(type: Class<*>): Class<*> = if (!type.isPrimitive) type else when (type) {
        Boolean::class.javaPrimitiveType -> Boolean::class.javaObjectType
        Int::class.javaPrimitiveType -> Int::class.javaObjectType
        Long::class.javaPrimitiveType -> Long::class.javaObjectType
        Float::class.javaPrimitiveType -> Float::class.javaObjectType
        Double::class.javaPrimitiveType -> Double::class.javaObjectType
        Byte::class.javaPrimitiveType -> Byte::class.javaObjectType
        Short::class.javaPrimitiveType -> Short::class.javaObjectType
        Char::class.javaPrimitiveType -> Char::class.javaObjectType
        else -> type
    }
}
