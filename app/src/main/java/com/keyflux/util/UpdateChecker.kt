package com.keyflux.util

import android.content.SharedPreferences
import org.json.JSONArray
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

// Lightweight update check against the GitHub releases API.
//
// Reads the latest release tag and page URL using conditional ETag requests so
// SettingsActivity can display an update summary and open the release page in
// the user's browser. Blocking on purpose; callers run it off the UI thread.
internal object UpdateChecker {

    const val REPO = "NawafCode/KeyFlux"
    const val RELEASES_PAGE = "https://github.com/$REPO/releases"
    private const val RELEASES_API = "https://api.github.com/repos/$REPO/releases?per_page="
    private const val MAX_BODY_BYTES = 512 * 1024

    const val KEY_LAST_CHECK = "SP_KEY_UPDATE_CHECKED_AT"
    const val KEY_LAST_TAG = "SP_KEY_UPDATE_TAG"
    const val KEY_UPDATE_PAGE = "SP_KEY_UPDATE_PAGE"
    const val KEY_UPDATE_ETAG = "SP_KEY_UPDATE_ETAG"

    sealed class FetchResult {
        data class Updated(val releases: List<Release>, val etag: String?) : FetchResult()
        object NotModified : FetchResult()
    }

    data class Release(
        val tag: String,
        val pageUrl: String,
        val publishedAt: String = "",
        val prerelease: Boolean = false
    )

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
            .map { it.toIntOrNull() ?: Int.MAX_VALUE }

    // Prefer the first non-prerelease entry, matching GitHub's /releases/latest.
    fun latestRelease(releases: List<Release>): Release? =
        releases.firstOrNull { !it.prerelease } ?: releases.firstOrNull()

    fun parseReleases(jsonText: String): List<Release> {
        val arr = JSONArray(jsonText)
        val out = ArrayList<Release>(arr.length())
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            if (obj.optBoolean("draft", false)) continue
            val tag = obj.optString("tag_name").trim()
            if (tag.isEmpty()) continue
            val page = obj.optString("html_url").trim().takeIf(::isSafeUrl) ?: RELEASES_PAGE
            out.add(
                Release(
                    tag = tag,
                    pageUrl = page,
                    publishedAt = obj.optString("published_at").take(10),
                    prerelease = obj.optBoolean("prerelease", false)
                )
            )
        }
        return out
    }

    // Sends If-None-Match when an ETag is cached so GitHub answers 304 without
    // counting against the 60 req/hr unauthenticated rate limit.
    fun fetchReleasesConditional(
        etag: String? = null,
        limit: Int = 5,
        timeoutMs: Int = 6000
    ): Result<FetchResult> = try {
        val url = URL(RELEASES_API + limit.coerceIn(1, 20))
        val conn = (url.openConnection() as HttpURLConnection).apply {
            connectTimeout = timeoutMs
            readTimeout = timeoutMs
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("User-Agent", "KeyFlux")
            if (!etag.isNullOrBlank()) setRequestProperty("If-None-Match", etag)
        }
        try {
            when (conn.responseCode) {
                HttpURLConnection.HTTP_NOT_MODIFIED -> Result.success(FetchResult.NotModified)
                HttpURLConnection.HTTP_OK -> {
                    val raw = conn.inputStream.use { readBounded(it) }
                    val nextEtag = conn.getHeaderField("ETag")?.trim()?.ifEmpty { null }
                    Result.success(FetchResult.Updated(parseReleases(raw), nextEtag))
                }
                else -> Result.failure(IllegalStateException("HTTP ${conn.responseCode}"))
            }
        } finally {
            conn.disconnect()
        }
    } catch (t: Throwable) {
        Result.failure(t)
    }

    fun saveCache(
        sp: SharedPreferences,
        latest: Release?,
        etag: String?,
        nowMs: Long = System.currentTimeMillis()
    ) {
        val edit = sp.edit().putLong(KEY_LAST_CHECK, nowMs)
        if (!etag.isNullOrBlank()) edit.putString(KEY_UPDATE_ETAG, etag)
        else edit.remove(KEY_UPDATE_ETAG)
        if (latest != null) {
            edit.putString(KEY_LAST_TAG, latest.tag)
                .putString(KEY_UPDATE_PAGE, latest.pageUrl)
        }
        edit.apply()
    }

    // Only sends the cached ETag when a cached release tag exists so 304 always
    // has data to display.
    fun syncWithCache(
        sp: SharedPreferences,
        minIntervalMs: Long = 0L,
        nowMs: Long = System.currentTimeMillis()
    ): Result<Release?> {
        val cachedTag = sp.getString(KEY_LAST_TAG, null)?.takeIf { it.isNotEmpty() }
        val cachedPage = sp.getString(KEY_UPDATE_PAGE, null)?.takeIf(::isSafeUrl) ?: RELEASES_PAGE
        val cached = cachedTag?.let { Release(tag = it, pageUrl = cachedPage) }
        val lastCheck = sp.getLong(KEY_LAST_CHECK, 0L)
        if (minIntervalMs > 0L && cached != null && nowMs - lastCheck < minIntervalMs) {
            return Result.success(cached)
        }
        val etag = if (cached != null) sp.getString(KEY_UPDATE_ETAG, null) else null
        return fetchReleasesConditional(etag = etag).map { result ->
            when (result) {
                FetchResult.NotModified -> {
                    sp.edit().putLong(KEY_LAST_CHECK, nowMs).apply()
                    cached
                }
                is FetchResult.Updated -> {
                    val latest = latestRelease(result.releases)
                    saveCache(sp, latest, result.etag, nowMs)
                    latest
                }
            }
        }
    }
}
