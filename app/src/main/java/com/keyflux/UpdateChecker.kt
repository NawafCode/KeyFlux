package com.keyflux

import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

// Update check against the releases API of the upstream repo.
//
// Reads release tags, dates, changelogs, and APK links so the settings screen
// can show an update banner and an in-app changelog dialog. Runs on a worker
// thread because a settings screen must not touch the network on the UI thread.
internal object UpdateChecker {

    const val REPO = "NawafCode/KeyFlux"
    const val RELEASES_PAGE = "https://github.com/$REPO/releases"
    private const val RELEASES_API = "https://api.github.com/repos/$REPO/releases?per_page="
    private const val MAX_BODY_BYTES = 512 * 1024
    private const val MAX_NOTES_CHARS = 2000

    const val KEY_LAST_CHECK = "SP_KEY_UPDATE_CHECKED_AT"
    const val KEY_LAST_TAG = "SP_KEY_UPDATE_TAG"
    const val KEY_UPDATE_PAGE = "SP_KEY_UPDATE_PAGE"
    const val KEY_UPDATE_APK = "SP_KEY_UPDATE_APK"
    const val KEY_UPDATE_RELEASES = "SP_KEY_UPDATE_RELEASES"
    const val KEY_UPDATE_ETAG = "SP_KEY_UPDATE_ETAG"

    sealed class FetchResult {
        data class Updated(val releases: List<Release>, val etag: String?) : FetchResult()
        object NotModified : FetchResult()
    }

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
        val publishedAt: String,
        val body: String = "",
        val prerelease: Boolean = false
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

    // Prefer the first non-prerelease entry, matching GitHub's /releases/latest.
    fun latestRelease(releases: List<Release>): Release? =
        releases.firstOrNull { !it.prerelease } ?: releases.firstOrNull()

    fun cleanNotes(raw: String): String {
        if (raw.isBlank()) return ""
        val lines = raw.replace("\r\n", "\n").replace('\r', '\n').lines()
        val out = ArrayList<String>(lines.size)
        for (line in lines) {
            var s = line.trimEnd()
            s = s.replace(Regex("^#{1,6}\\s+"), "")
            s = s.replace("**", "").replace("__", "")
            if (s.startsWith("- ") || s.startsWith("* ")) s = "• " + s.substring(2)
            out.add(s)
        }
        val joined = out.joinToString("\n").replace(Regex("\n{3,}"), "\n\n").trim()
        return if (joined.length <= MAX_NOTES_CHARS) joined else joined.take(MAX_NOTES_CHARS).trimEnd() + "..."
    }

    fun selectApkUrl(assets: List<Pair<String, String>>): String? {
        for ((assetName, rawUrl) in assets) {
            val url = rawUrl.trim()
            if (assetName.endsWith(".apk", ignoreCase = true) && isSafeUrl(url)) return url
        }
        return null
    }

    fun parseReleases(jsonText: String): List<Release> {
        val arr = JSONArray(jsonText)
        val out = ArrayList<Release>(arr.length())
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            if (obj.optBoolean("draft", false)) continue
            val tag = obj.optString("tag_name").trim()
            if (tag.isEmpty()) continue
            val page = obj.optString("html_url").trim().takeIf(::isSafeUrl) ?: RELEASES_PAGE
            val assets = obj.optJSONArray("assets") ?: JSONArray()
            val assetPairs = ArrayList<Pair<String, String>>(assets.length())
            for (j in 0 until assets.length()) {
                val asset = assets.optJSONObject(j) ?: continue
                assetPairs.add(asset.optString("name") to asset.optString("browser_download_url"))
            }
            out.add(
                Release(
                    tag = tag,
                    name = obj.optString("name").trim(),
                    pageUrl = page,
                    apkUrl = selectApkUrl(assetPairs),
                    publishedAt = obj.optString("published_at").take(10),
                    body = cleanNotes(obj.optString("body")),
                    prerelease = obj.optBoolean("prerelease", false)
                )
            )
        }
        return out
    }

    fun serializeCache(releases: List<Release>): String {
        val arr = JSONArray()
        for (r in releases) {
            val obj = JSONObject()
            obj.put("tag", r.tag)
            obj.put("name", r.name)
            obj.put("page", r.pageUrl)
            if (r.apkUrl != null) obj.put("apk", r.apkUrl)
            obj.put("date", r.publishedAt)
            obj.put("body", r.body.take(MAX_NOTES_CHARS))
            if (r.prerelease) obj.put("pre", true)
            arr.put(obj)
        }
        return arr.toString()
    }

    fun parseCache(raw: String?): List<Release> {
        if (raw.isNullOrBlank()) return emptyList()
        return try {
            val arr = JSONArray(raw)
            val out = ArrayList<Release>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val tag = obj.optString("tag").trim()
                if (tag.isEmpty()) continue
                val page = obj.optString("page").trim().takeIf(::isSafeUrl) ?: RELEASES_PAGE
                val apk = obj.optString("apk").trim().takeIf(::isSafeUrl)
                out.add(
                    Release(
                        tag = tag,
                        name = obj.optString("name").trim(),
                        pageUrl = page,
                        apkUrl = apk,
                        publishedAt = obj.optString("date").take(10),
                        body = obj.optString("body"),
                        prerelease = obj.optBoolean("pre", false)
                    )
                )
            }
            out
        } catch (t: Throwable) {
            emptyList()
        }
    }

    fun formatReleasesDialog(
        releases: List<Release>,
        installedLine: String,
        statusLine: String,
        emptyReleasesText: String,
        emptyNotesText: String
    ): String {
        val sb = StringBuilder()
        sb.append(installedLine).append('\n').append(statusLine)
        if (releases.isEmpty()) {
            sb.append("\n\n").append(emptyReleasesText)
            return sb.toString()
        }
        for (r in releases) {
            sb.append("\n\n━━━━━━━━━━━━━━━━━━━━\n")
            sb.append(r.tag)
            if (r.publishedAt.isNotEmpty()) sb.append("  (").append(r.publishedAt).append(')')
            if (r.name.isNotEmpty() && r.name != r.tag) {
                sb.append('\n').append(r.name)
            }
            sb.append('\n')
            sb.append(r.body.ifBlank { emptyNotesText })
        }
        return sb.toString()
    }

    // Blocking on purpose; callers run it off the UI thread.
    // Sends If-None-Match when an ETag is cached so GitHub answers 304 without
    // counting against the 60 req/hr unauthenticated rate limit.
    fun fetchReleasesConditional(
        etag: String? = null,
        limit: Int = 8,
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

    fun fetchReleases(limit: Int = 8, timeoutMs: Int = 6000): Result<List<Release>> =
        fetchReleasesConditional(etag = null, limit = limit, timeoutMs = timeoutMs).map { res ->
            when (res) {
                is FetchResult.Updated -> res.releases
                FetchResult.NotModified -> emptyList()
            }
        }

    fun fetchLatest(timeoutMs: Int = 6000): Result<Release> =
        fetchReleases(limit = 5, timeoutMs = timeoutMs).mapCatching { list ->
            latestRelease(list) ?: throw IllegalStateException("no releases")
        }

    fun saveCache(
        sp: android.content.SharedPreferences,
        releases: List<Release>,
        etag: String?,
        nowMs: Long = System.currentTimeMillis()
    ) {
        val latest = latestRelease(releases)
        val edit = sp.edit()
            .putLong(KEY_LAST_CHECK, nowMs)
            .putString(KEY_UPDATE_RELEASES, serializeCache(releases))
        if (!etag.isNullOrBlank()) edit.putString(KEY_UPDATE_ETAG, etag)
        else edit.remove(KEY_UPDATE_ETAG)
        if (latest != null) {
            edit.putString(KEY_LAST_TAG, latest.tag)
                .putString(KEY_UPDATE_PAGE, latest.pageUrl)
            if (latest.apkUrl != null) edit.putString(KEY_UPDATE_APK, latest.apkUrl)
            else edit.remove(KEY_UPDATE_APK)
        }
        edit.apply()
    }

    // Shared sync path for startup pre-check and settings refresh. Only sends
    // the cached ETag when cached releases exist so 304 always has data to show.
    fun syncWithCache(
        sp: android.content.SharedPreferences,
        minIntervalMs: Long = 0L,
        nowMs: Long = System.currentTimeMillis()
    ): Result<List<Release>> {
        val cached = parseCache(sp.getString(KEY_UPDATE_RELEASES, null))
        val lastCheck = sp.getLong(KEY_LAST_CHECK, 0L)
        if (minIntervalMs > 0L && cached.isNotEmpty() && nowMs - lastCheck < minIntervalMs) {
            return Result.success(cached)
        }
        val etag = if (cached.isNotEmpty()) sp.getString(KEY_UPDATE_ETAG, null) else null
        return fetchReleasesConditional(etag = etag).map { result ->
            when (result) {
                FetchResult.NotModified -> {
                    sp.edit().putLong(KEY_LAST_CHECK, nowMs).apply()
                    cached
                }
                is FetchResult.Updated -> {
                    saveCache(sp, result.releases, result.etag, nowMs)
                    result.releases
                }
            }
        }
    }
}
