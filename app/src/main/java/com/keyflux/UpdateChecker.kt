package com.keyflux

import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

// Update check against the releases page of the upstream repo.
//
// Only a JSON read, no download and no install: an Xposed module cannot update
// itself, so the update row says what the newest release is and opens the page.
// Runs on a background thread because a settings screen must not touch the net.
internal object UpdateChecker {

    const val REPO = "NawafCode/KeyFlux"
    private const val LATEST = "https://api.github.com/repos/$REPO/releases/latest"
    private const val MAX_BODY_BYTES = 256 * 1024

    fun isSafeUrl(url: String?): Boolean =
        !url.isNullOrBlank() && url.trim().startsWith("https://", ignoreCase = true)

    internal fun readBounded(stream: InputStream, maxBytes: Int = MAX_BODY_BYTES): String {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(4096)
        var total = 0
        while (true) {
            val n = stream.read(buf)
            if (n < 0) break
            total += n
            if (total > maxBytes) throw IllegalStateException("response too large")
            out.write(buf, 0, n)
        }
        return out.toString(Charsets.UTF_8.name())
    }

    data class Release(
        val tag: String,
        val name: String,
        val pageUrl: String,
        val apkUrl: String?,
        val publishedAt: String
    )

    // "1.1.0" and "v1.1.0" are the same thing; anything else is compared piece
    // by piece so 1.10.0 is newer than 1.9.0, which a string compare gets wrong.
    fun newer(remote: String, local: String): Boolean {
        val a = parts(remote)
        val b = parts(local)
        val size = maxOf(a.size, b.size)
        for (i in 0 until size) {
            val x = a.getOrElse(i) { 0 }
            val y = b.getOrElse(i) { 0 }
            if (x != y) return x > y
        }
        return false
    }

    private fun parts(version: String): List<Int> =
        version.trim().removePrefix("v").removePrefix("V")
            .split('.', '-', '+')
            .takeWhile { it.isNotEmpty() && it.all(Char::isDigit) }
            .map { it.toInt() }

    // Blocking on purpose; callers run it off the UI thread.
    fun fetchLatest(timeoutMs: Int = 6000): Result<Release> = try {
        val conn = (URL(LATEST).openConnection() as HttpURLConnection).apply {
            connectTimeout = timeoutMs
            readTimeout = timeoutMs
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("User-Agent", "KeyFlux")
        }
        try {
            if (conn.responseCode != 200) {
                Result.failure(IllegalStateException("HTTP ${conn.responseCode}"))
            } else {
                val json = JSONObject(conn.inputStream.use { readBounded(it) })
                val assets = json.optJSONArray("assets") ?: JSONArray()
                var apk: String? = null
                for (i in 0 until assets.length()) {
                    val a = assets.optJSONObject(i) ?: continue
                    val name = a.optString("name")
                    if (name.endsWith(".apk", ignoreCase = true)) {
                        apk = a.optString("browser_download_url")
                        break
                    }
                }
                Result.success(
                    Release(
                        tag = json.optString("tag_name"),
                        name = json.optString("name"),
                        pageUrl = json.optString("html_url"),
                        apkUrl = apk,
                        publishedAt = json.optString("published_at").take(10)
                    )
                )
            }
        } finally {
            conn.disconnect()
        }
    } catch (t: Throwable) {
        Result.failure(t)
    }
}
