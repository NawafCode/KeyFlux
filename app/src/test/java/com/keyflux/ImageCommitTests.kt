package com.keyflux

import android.content.ClipDescription
import android.net.Uri
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputContentInfo
import com.keyflux.hooks.gboard.TextMacroHooker
import io.github.libxposed.api.XposedInterface
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Proxy

// Images sent from Gboard (issue #6), run against a fake framework.
class ImageCommitTests {

    private val loader = javaClass.classLoader!!
    private val hookers = HashMap<String, XposedInterface.Hooker>()

    private inline fun <reified T> fake(handler: InvocationHandler): T =
        Proxy.newProxyInstance(loader, arrayOf(T::class.java), handler) as T

    private fun plugin(): PluginEntry {
        val framework = fake<XposedInterface> { _, method, _ ->
            when (method.name) {
                "hook" -> builder()
                "getApiVersion" -> 102
                else -> null
            }
        }
        return PluginEntry().apply { attachFramework(framework) {} }
    }

    private fun builder(): XposedInterface.HookBuilder {
        var id = ""
        return fake { proxy, method, args ->
            when (method.name) {
                "setId" -> proxy.also { id = args[0] as String }
                "intercept" -> {
                    hookers[id] = args[0] as XposedInterface.Hooker
                    fake<XposedInterface.HookHandle> { _, _, _ -> null }
                }
                else -> proxy
            }
        }
    }

    // InputMethodService#exposeContent grants read access to a committed image
    // only when getCurrentInputConnection() is the connection committing it.
    @Test
    fun `framework sees its own connection while an image is committed`() {
        val plugin = plugin()
        TextMacroHooker.clearCachedProxy()
        TextMacroHooker.initGboard(plugin, loader)
        var real: InputConnection? = null
        fun current() = hookers.getValue("InputConnection").intercept(fake<XposedInterface.Chain> { _, method, _ ->
            if (method.name == "proceed") real else null
        })

        var seenDuringCommit: Any? = null
        var fail = false
        real = fake<InputConnection> { proxy, method, args ->
            when (method.name) {
                "commitContent" -> {
                    seenDuringCommit = current()
                    if (fail) throw IllegalStateException("dead connection")
                    true
                }
                "equals" -> proxy === args[0]
                "hashCode" -> 1
                else -> null
            }
        }

        val wrapper = current() as InputConnection
        assertNotSame(real, wrapper)
        val image = InputContentInfo(Uri.parse("content://x/1"), ClipDescription("", arrayOf("image/png")))
        assertTrue(wrapper.commitContent(image, InputConnection.INPUT_CONTENT_GRANT_READ_URI_PERMISSION, null))
        assertSame(real, seenDuringCommit)
        assertSame(wrapper, current())

        fail = true
        assertTrue(runCatching { wrapper.commitContent(image, 0, null) }.isFailure)
        assertSame(wrapper, current())
    }
}
