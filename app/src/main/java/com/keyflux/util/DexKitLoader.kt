package com.keyflux.util

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.os.Process
import com.keyflux.BuildConfig
import java.io.File
import java.util.zip.ZipFile

// Native loader for libdexkit.so inside hooked target processes.
//
// System.loadLibrary fails when the framework keeps native libs inside the APK
// or after an API 102 hot reload when a prior ClassLoader already loaded the
// same path; falls back to extracting a read-only generation-unique copy into
// codeCacheDir (Android 14+ DCL safe) matched to the running process bitness.
internal class DexKitLoader(
    private val moduleApkPath: () -> String?,
    private val log: (String) -> Unit,
    private val logAlways: (String) -> Unit
) {

    companion object {
        // Match the running process bitness so a 32-bit host on a 64-bit device
        // never tries to dlopen an arm64 libdexkit.so.
        internal fun pickAbi(
            is64Bit: Boolean,
            abis64: Array<String>,
            abis32: Array<String>
        ): String? {
            val list = if (is64Bit) abis64 else abis32
            return list.firstOrNull { it.startsWith("arm") || it.startsWith("x86") }
        }
    }

    @Volatile
    private var ready = false

    @SuppressLint("UnsafeDynamicallyLoadedCode")
    fun load(context: Context): Boolean {
        if (ready) return true
        try {
            System.loadLibrary("dexkit")
            ready = true
            return true
        } catch (_: Throwable) {
            // fall through to apk extraction
        }

        val abi = pickAbi(
            Process.is64Bit(),
            Build.SUPPORTED_64_BIT_ABIS,
            Build.SUPPORTED_32_BIT_ABIS
        ) ?: return false

        val cacheDir = try {
            context.createDeviceProtectedStorageContext().codeCacheDir
        } catch (_: Throwable) {
            context.codeCacheDir
        }
        val entry = "lib/$abi/libdexkit.so"
        val out = File(cacheDir, "libdexkit-$abi-${BuildConfig.VERSION_CODE}-${System.nanoTime()}.so")
        if (!extractModuleEntry(entry, out)) {
            logAlways("no $entry in the module apk")
            return false
        }
        return try {
            // Android 14+ enforces read-only permissions on dynamically loaded code.
            out.setReadOnly()
            System.load(out.absolutePath)
            ready = true
            pruneOldLibs(cacheDir, abi, out.name)
            true
        } catch (t: Throwable) {
            out.delete()
            logAlways("dexkit load failed: ${t.message}")
            false
        }
    }

    private fun extractModuleEntry(entry: String, dest: File): Boolean {
        val apk = try {
            moduleApkPath()
        } catch (_: Throwable) {
            null
        }
        if (!apk.isNullOrEmpty()) {
            try {
                ZipFile(apk).use { zip ->
                    val ze = zip.getEntry(entry)
                    if (ze != null) {
                        zip.getInputStream(ze).use { input ->
                            dest.outputStream().use { output -> input.copyTo(output) }
                        }
                        return true
                    }
                }
            } catch (t: Throwable) {
                log("zip read failed: ${t.message}")
            }
        }
        val stream = javaClass.classLoader?.getResourceAsStream(entry) ?: return false
        return try {
            stream.use { input -> dest.outputStream().use { output -> input.copyTo(output) } }
            true
        } catch (t: Throwable) {
            log("resource extract failed: ${t.message}")
            false
        }
    }

    private fun pruneOldLibs(dir: File, abi: String, keepName: String) {
        val prefix = "libdexkit-$abi-"
        dir.listFiles()?.forEach { file ->
            if (file.name.startsWith(prefix) && file.name != keepName) {
                runCatching { file.delete() }
            }
        }
    }
}
