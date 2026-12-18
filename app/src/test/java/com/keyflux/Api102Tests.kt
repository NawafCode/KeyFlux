package com.keyflux

import com.keyflux.util.HookRegistry
import com.keyflux.util.Reflect
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.lang.reflect.Executable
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

    @Test
    fun `pickAbi matches the running process bitness`() {
        val abis64 = arrayOf("arm64-v8a", "x86_64")
        val abis32 = arrayOf("armeabi-v7a", "x86")
        assertEquals("arm64-v8a", PluginEntry.pickAbi(is64Bit = true, abis64 = abis64, abis32 = abis32))
        assertEquals("armeabi-v7a", PluginEntry.pickAbi(is64Bit = false, abis64 = abis64, abis32 = abis32))
        assertNull(PluginEntry.pickAbi(is64Bit = false, abis64 = abis64, abis32 = emptyArray()))
    }

    private class FakeHookHandle(
        private val exec: Executable,
        private val hookId: String?,
        val onReplace: () -> FakeHookHandle,
        val onUnhook: () -> Unit = {}
    ) : XposedInterface.HookHandle {
        var unhooked = false
        override fun getExecutable(): Executable = exec
        override fun getId(): String? = hookId
        override fun unhook() {
            unhooked = true
            onUnhook()
        }
        override fun replaceHook(hooker: XposedInterface.Hooker): XposedInterface.HookHandle = onReplace()
    }

    @Test
    fun `HookRegistry enforces same-generation idempotency and hot-reload replaceHook`() {
        val method = Child::class.java.superclass.getDeclaredMethod("parentMethod", Int::class.javaPrimitiveType)
        var installs = 0
        var replaces = 0

        lateinit var makeHandle: (Executable, String?) -> FakeHookHandle
        makeHandle = { exec, id ->
            FakeHookHandle(exec, id, onReplace = {
                replaces++
                makeHandle(exec, id)
            })
        }

        val registry = HookRegistry(
            install = { exec, id, _, _ ->
                installs++
                makeHandle(exec, id)
            },
            log = {}
        )
        val noop = XposedInterface.Hooker { chain -> chain.proceed() }

        // Installing the same (executable, id) twice must replace, never install twice.
        val first = registry.hookMethod("Test#1", method, hooker = noop)
        registry.hookMethod("Test#1", method, hooker = noop)
        assertEquals(1, installs)
        assertEquals(1, replaces)
        assertEquals(1, registry.activeCount)

        // After unhooking, installing again registers cleanly.
        val current = registry.hookMethod("Test#1", method, hooker = noop)
        registry.unhookHandle(current)
        assertEquals(0, registry.activeCount)
        assertFalse(first === current)

        // Old hot-reload handles are claimed via replaceHook and unclaimed ones are unhooked.
        val oldClaimed = makeHandle(method, "Test#claimed")
        val oldStale = makeHandle(method, "Test#stale")
        registry.registerOldHandles(listOf(oldClaimed, oldStale))

        val beforeReplace = replaces
        registry.hookMethod("Test#claimed", method, hooker = noop)
        assertEquals(beforeReplace + 1, replaces)
        assertEquals(1, registry.drainUnclaimedOldHandles())
        assertTrue(oldStale.unhooked)
        assertFalse(oldClaimed.unhooked)
    }
}
