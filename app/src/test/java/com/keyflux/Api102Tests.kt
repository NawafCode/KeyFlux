package com.keyflux

import io.github.libxposed.api.XposedModule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.util.Properties

// Verifies the libxposed API 102 metadata, entry class contract, hot-reload
// state packing, and plain reflection helpers.
class Api102Tests {

    private open class Parent {
        private var hidden = "from-parent"
        private var flag = false

        private fun parentMethod(x: Int): String = "p:$x"
        private fun greet(v: CharSequence): String = "cs:$v"
        private fun greet(v: String): String = "str:$v"
        private fun failWithIo() {
            throw IOException("boom")
        }
    }

    private class Child : Parent() {
        private var childField = 42
    }

    @Test
    fun `PluginEntry extends XposedModule with a public no-arg constructor`() {
        assertTrue(XposedModule::class.java.isAssignableFrom(PluginEntry::class.java))
        val ctor = PluginEntry::class.java.getConstructor()
        assertEquals(0, ctor.parameterCount)
    }

    @Test
    fun `META-INF xposed metadata declares valid API 102 config`() {
        val cl = javaClass.classLoader!!

        val props = Properties()
        cl.getResourceAsStream("META-INF/xposed/module.prop")!!.use { props.load(it) }
        assertEquals("102", props.getProperty("minApiVersion"))
        assertEquals("102", props.getProperty("targetApiVersion"))
        assertEquals("true", props.getProperty("autoHotReload"))
        assertEquals("true", props.getProperty("staticScope"))
        assertEquals("protective", props.getProperty("exceptionMode"))

        val entries = cl.getResourceAsStream("META-INF/xposed/java_init.list")!!
            .bufferedReader().readLines().map(String::trim).filter(String::isNotEmpty)
        assertEquals(listOf(PluginEntry::class.java.name), entries)

        val scope = cl.getResourceAsStream("META-INF/xposed/scope.list")!!
            .bufferedReader().readLines().map(String::trim).filter(String::isNotEmpty)
        assertEquals(listOf(PluginEntry.PACKAGE_NAME), scope)
    }

    @Test
    fun `packReloadState stores only classloader-neutral values`() {
        val state = PluginEntry.packReloadState(
            appContext = null,
            classLoader = null,
            versionCode = 176125094L,
            isCurrentFieldSecure = true,
            currentPackage = "com.example.app",
            lastFocusedPackage = "com.example.prev"
        )
        assertEquals(176125094L, state["versionCode"])
        assertEquals(true, state["isCurrentFieldSecure"])
        assertEquals("com.example.app", state["currentPackage"])
        assertEquals("com.example.prev", state["lastFocusedPackage"])
        assertNull(state["appContext"])

        val moduleLoader = PluginEntry::class.java.classLoader
        for ((key, value) in state) {
            if (value == null) continue
            assertFalse(
                "reload state key '$key' must not hold a module-classloader object",
                value.javaClass.classLoader === moduleLoader
            )
        }
    }

    @Test
    fun `Reflect reads and writes inherited fields`() {
        val obj = Child()
        assertEquals("from-parent", Reflect.getField(obj, "hidden"))
        assertEquals(42, Reflect.getField(obj, "childField"))

        Reflect.setField(obj, "hidden", "updated")
        Reflect.setBooleanField(obj, "flag", true)
        assertEquals("updated", Reflect.getField(obj, "hidden"))
        assertEquals(true, Reflect.getField(obj, "flag"))
    }

    @Test
    fun `Reflect call handles primitives, overloads, and unwraps exceptions`() {
        val obj = Child()
        assertEquals("p:7", Reflect.call(obj, "parentMethod", 7))
        assertEquals("str:hi", Reflect.call(obj, "greet", "hi"))
        assertEquals("cs:buf", Reflect.call(obj, "greet", StringBuilder("buf")))

        try {
            Reflect.call(obj, "failWithIo")
            fail("expected IOException")
        } catch (e: IOException) {
            assertEquals("boom", e.message)
        }
    }

    @Test
    fun `Reflect findMethod walks superclasses and throws on missing`() {
        val m = Reflect.findMethod(Child::class.java, "parentMethod", Int::class.javaPrimitiveType!!)
        assertEquals("p:9", m.invoke(Child(), 9))

        try {
            Reflect.findMethod(Child::class.java, "doesNotExist")
            fail("expected NoSuchMethodException")
        } catch (_: NoSuchMethodException) {
            // expected
        }
    }
}
