package com.keyflux.util

import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Executable
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

// Tracks active and pending hot-reload hook handles for a single module
// generation. Enforces strict idempotency within the same process (Rule 1.8)
// and atomic HookHandle#replaceHook swaps across API 102 hot reloads.
internal class HookRegistry(
    private val install: (Executable, String, XposedInterface.ExceptionMode, XposedInterface.Hooker) -> XposedInterface.HookHandle,
    private val log: (String) -> Unit
) {

    private val activeHooks =
        ConcurrentHashMap<Pair<Executable, String?>, XposedInterface.HookHandle>()

    private val pendingOldHandles =
        ConcurrentHashMap<Pair<Executable, String?>, XposedInterface.HookHandle>()

    private val initHooks: MutableList<XposedInterface.HookHandle> =
        Collections.synchronizedList(ArrayList())

    val activeCount: Int get() = activeHooks.size

    fun registerOldHandles(oldHandles: Collection<XposedInterface.HookHandle>) {
        for (old in oldHandles) {
            val key = old.executable to old.id
            // Drop any duplicate handle left behind by an earlier generation.
            pendingOldHandles.put(key, old)?.let { dup -> runCatching { dup.unhook() } }
        }
    }

    fun hookMethod(
        id: String,
        executable: Executable,
        mode: XposedInterface.ExceptionMode = XposedInterface.ExceptionMode.DEFAULT,
        hooker: XposedInterface.Hooker
    ): XposedInterface.HookHandle {
        val key = executable to id
        // Idempotent within the same generation: atomically replace an existing
        // hook rather than registering a duplicate on the same executable.
        activeHooks[key]?.let { existing ->
            return try {
                existing.replaceHook(hooker).also { activeHooks[key] = it }
            } catch (t: Throwable) {
                log("same-gen replaceHook failed for $id: ${t.message}")
                existing
            }
        }
        val old = pendingOldHandles.remove(key)
        val handle = if (old != null) {
            try {
                old.replaceHook(hooker)
            } catch (t: Throwable) {
                log("replaceHook failed for $id, reinstalling: ${t.message}")
                runCatching { old.unhook() }
                install(executable, id, mode, hooker)
            }
        } else {
            install(executable, id, mode, hooker)
        }
        activeHooks[key] = handle
        return handle
    }

    fun unhookHandle(handle: XposedInterface.HookHandle) {
        val key = handle.executable to handle.id
        activeHooks.remove(key, handle)
        runCatching { handle.unhook() }
    }

    fun registerInitHook(handle: XposedInterface.HookHandle, alreadyInitialized: Boolean) {
        if (alreadyInitialized) {
            unhookHandle(handle)
            return
        }
        initHooks.add(handle)
    }

    fun unhookInitHooks() {
        val snapshot = synchronized(initHooks) {
            val copy = ArrayList(initHooks)
            initHooks.clear()
            copy
        }
        for (handle in snapshot) unhookHandle(handle)
    }

    // Unhooks every previous-generation handle that was not claimed by
    // replaceHook during onHotReloaded.
    fun drainUnclaimedOldHandles(): Int {
        var removed = 0
        for ((_, old) in pendingOldHandles) {
            runCatching { old.unhook() }
            removed++
        }
        pendingOldHandles.clear()
        return removed
    }
}
