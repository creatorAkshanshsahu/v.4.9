package com.aktv.app

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject

/**
 * Shared, 1-hour in-memory TMDB metadata lookup (`title`, `year`, `imdb_id`) via
 * `append_to_response=external_ids` so `AutoEmbedClient`, `HdPlay4uClient`, and `ArchiveOrgClient`
 * share one cached request per title, using `CatalogDns` (Google DoH fallback) so ISP DNS blocks on
 * `api.themoviedb.org` never stall playback startup.
 */
internal object TmdbMeta {
    private const val TMDB_BASE = "https://api.themoviedb.org/3"
    private const val TMDB_KEY = "e86d249e1b4fc2dcd7d1f1cb09a004f8"
    private const val CACHE_TTL_MS = 60 * 60_000L

    data class Meta(val name: String, val year: String, val imdbId: String?)

    private data class Entry(val until: Long, val meta: Meta?)

    private val cache = ConcurrentHashMap<String, Entry>()
    private val locks = ConcurrentHashMap<String, Any>()

    private val client = OkHttpClient.Builder()
        .dns(CatalogDns(fallbackDns = GoogleDohDns()))
        .connectTimeout(2, TimeUnit.SECONDS)
        .readTimeout(3, TimeUnit.SECONDS)
        .callTimeout(4, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    fun parseJson(isSeries: Boolean, body: String): Meta? = runCatching {
        if (body.isBlank()) return@runCatching null
        val j = JSONObject(body)
        val name = j.optString(if (isSeries) "name" else "title").trim()
        val date = j.optString(if (isSeries) "first_air_date" else "release_date").take(4)
        val ext = j.optJSONObject("external_ids")
        val rawImdb = ext?.optString("imdb_id")?.trim().orEmpty()
        val imdbId = rawImdb.takeIf { it.startsWith("tt") && it.length > 2 }
            ?: j.optString("imdb_id").trim().takeIf { it.startsWith("tt") && it.length > 2 }
        if (name.isBlank() && imdbId == null) return@runCatching null
        Meta(name = name, year = date, imdbId = imdbId)
    }.getOrNull()

    fun cached(title: FrostTitle): Meta? {
        val key = "${title.type}:${title.id}"
        val now = System.currentTimeMillis()
        return cache[key]?.takeIf { it.until > now }?.meta
    }

    fun lookup(title: FrostTitle): Meta? {
        val key = "${title.type}:${title.id}"
        val now = System.currentTimeMillis()
        cache[key]?.takeIf { it.until > now }?.let { return it.meta }
        val lock = locks.computeIfAbsent(key) { Any() }
        synchronized(lock) {
            val freshNow = System.currentTimeMillis()
            cache[key]?.takeIf { it.until > freshNow }?.let { return it.meta }
            val kind = if (title.isSeries) "tv" else "movie"
            val url = "$TMDB_BASE/$kind/${title.id}?api_key=$TMDB_KEY&append_to_response=external_ids"
            val meta = runCatching {
                client.newCall(Request.Builder().url(url).header("User-Agent", TgHttp.USER_AGENT).build()).execute().use { resp ->
                    if (!resp.isSuccessful) null else parseJson(title.isSeries, resp.body?.string().orEmpty())
                }
            }.getOrNull()
            cache[key] = Entry(System.currentTimeMillis() + CACHE_TTL_MS, meta)
            return meta
        }
    }
}
