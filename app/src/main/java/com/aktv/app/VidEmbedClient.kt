package com.aktv.app

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Native client for VidEmbed (`vidembed.sumanonline.com/api/stream/...`), used as the #1 priority
 * source for Movies and Series.
 *
 * `Citadel` (`server-direct-castle` / `server-direct-castle-tv`) carries multi-audio HLS streams
 * (Hindi, English, Tamil, Telugu, etc.) + VTT subtitles for almost every movie and series, so it is
 * ranked first ahead of `Velvet` (1080p HLS) and `Knight` (resolved MP4).
 */
internal object VidEmbedClient {
    const val SITE = "https://vidembed.sumanonline.com"
    private const val MAX_BYTES = 2 * 1024 * 1024

    @Volatile private var defaultClientRef: OkHttpClient? = null
    private val defaultClient: OkHttpClient
        get() = defaultClientRef ?: synchronized(this) {
            defaultClientRef ?: ElfuraClient.buildSafeHttpClient(5, 8, 10, followSslRedirects = false)
                .also { defaultClientRef = it }
        }

    fun resolve(
        title: FrostTitle,
        baseUrl: HttpUrl = SITE.toHttpUrl(),
        client: OkHttpClient = defaultClient
    ): List<FrostSource> {
        val origin = ElfuraClient.originString(baseUrl)
        val path = if (title.isSeries) "/api/stream/tv/${title.id}/${title.season}/${title.episode}"
        else "/api/stream/movie/${title.id}"
        val url = baseUrl.newBuilder().encodedPath(path).query(null).build()
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", TgHttp.USER_AGENT)
            .header("Accept", "application/json")
            .header("Referer", "$origin/auto")
            .header("Origin", origin)
            .build()
        val body = try {
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return emptyList()
                resp.body?.byteStream()?.let {
                    FrostProtocol.readBounded(it, MAX_BYTES).toString(Charsets.UTF_8)
                }.orEmpty()
            }
        } catch (_: Exception) {
            return emptyList()
        }
        if (body.isBlank()) return emptyList()
        return parseResponse(body, baseUrl, client)
    }

    internal fun parseResponse(
        body: String,
        baseUrl: HttpUrl = SITE.toHttpUrl(),
        client: OkHttpClient? = defaultClient
    ): List<FrostSource> {
        val root = try { JSONObject(body) } catch (_: Exception) { return emptyList() }
        val arr = root.optJSONArray("sources") ?: return emptyList()
        val origin = ElfuraClient.originString(baseUrl)
        val headers = mapOf(
            "User-Agent" to TgHttp.USER_AGENT,
            "Referer" to "$origin/",
            "Origin" to origin
        )
        data class Ranked(val rank: Int, val source: FrostSource)
        val ranked = ArrayList<Ranked>()
        val seenUrls = HashSet<String>()

        for (i in 0 until minOf(arr.length(), 24)) {
            val rawItem = arr.optJSONObject(i) ?: continue
            val type = rawItem.optString("type").trim().lowercase(Locale.US)
            if (type == "embed") continue

            var item = rawItem
            var streamUrl = item.optString("url").trim()
            if (streamUrl.isBlank()) {
                val resolvePath = item.optString("resolvePath").trim()
                if (resolvePath.startsWith("/") && client != null) {
                    val resolved = fetchResolvePath(baseUrl, resolvePath, origin, client)
                    if (resolved != null) {
                        item = resolved
                        streamUrl = item.optString("url").trim()
                    }
                }
            }
            if (!streamUrl.startsWith("https://", true) && !streamUrl.startsWith("http://", true)) continue

            val id = rawItem.optString("id").ifBlank { item.optString("id") }
            val name = rawItem.optString("label").ifBlank { rawItem.optString("name") }.ifBlank { "VidEmbed" }
            val formatStr = item.optString("format").ifBlank { item.optString("type") }.lowercase(Locale.US)
            val format = when {
                formatStr == "mp4" || streamUrl.substringBefore('?').endsWith(".mp4", true) -> VodFormat.MP4
                else -> VodFormat.HLS
            }
            val quality = item.optString("quality").trim()
            val audioLang = buildAudioLabel(item.optJSONArray("audioStreams"))
            val subs = parseSubtitles(item.optJSONArray("subtitles"))
            val isCastle = id.contains("castle", true) || name.equals("Citadel", true)
            val hasHindi = audioLang.contains("Hindi", true)
            val rank = when {
                isCastle && hasHindi -> 0
                isCastle -> 1
                hasHindi -> 2
                id.contains("moviebox-edge", true) -> 4
                id.contains("moviebox", true) -> 3
                else -> 5
            }

            if (seenUrls.add(streamUrl)) {
                ranked += Ranked(
                    rank,
                    FrostSource(
                        provider = FrostProvider.OG,
                        identity = digest("vidembed|$id|$streamUrl"),
                        url = streamUrl,
                        format = format,
                        quality = quality,
                        language = audioLang,
                        hevc = null,
                        headers = headers,
                        subtitles = subs,
                        credentialOrigin = origin,
                        scraperName = "VidEmbed · $name"
                    )
                )
            }
        }
        return ranked.sortedBy { it.rank }.map { it.source }
    }

    private fun fetchResolvePath(baseUrl: HttpUrl, resolvePath: String, origin: String, client: OkHttpClient): JSONObject? {
        val fullPath = if (resolvePath.startsWith("/api/")) resolvePath else "/api$resolvePath"
        val url = baseUrl.newBuilder().encodedPath(fullPath).query(null).build()
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", TgHttp.USER_AGENT)
            .header("Accept", "application/json")
            .header("Referer", "$origin/auto")
            .build()
        return try {
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val text = resp.body?.byteStream()?.let {
                    FrostProtocol.readBounded(it, MAX_BYTES).toString(Charsets.UTF_8)
                }.orEmpty()
                if (text.isBlank()) return@use null
                JSONObject(text).optJSONObject("source")
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun buildAudioLabel(arr: JSONArray?): String {
        if (arr == null || arr.length() == 0) return ""
        val langs = ArrayList<String>(arr.length())
        for (i in 0 until minOf(arr.length(), 12)) {
            val obj = arr.optJSONObject(i) ?: continue
            val label = obj.optString("label").trim()
            val code = obj.optString("lang").trim().lowercase(Locale.US)
            val display = when {
                code == "hi" || label.equals("Hindi", true) -> "Hindi"
                code == "en" || label.equals("English", true) -> "English"
                label.isNotBlank() -> label
                code.isNotBlank() -> code.uppercase(Locale.US)
                else -> ""
            }
            if (display.isNotBlank() && display !in langs) langs += display
        }
        if (langs.isEmpty()) return ""
        val ordered = if ("Hindi" in langs) listOf("Hindi") + langs.filter { it != "Hindi" } else langs
        return if (ordered.size > 1) "Multi-Audio (${ordered.take(3).joinToString("/")})" else ordered.first()
    }

    private fun parseSubtitles(arr: JSONArray?): List<FrostSubtitle> {
        if (arr == null || arr.length() == 0) return emptyList()
        val out = ArrayList<FrostSubtitle>(minOf(arr.length(), 8))
        for (i in 0 until minOf(arr.length(), 8)) {
            val obj = arr.optJSONObject(i) ?: continue
            val url = obj.optString("url").trim()
            if (!url.startsWith("https://", true) && !url.startsWith("http://", true)) continue
            val lang = obj.optString("lang").trim().takeIf { it.isNotBlank() }
            val label = obj.optString("label").trim().ifBlank { lang ?: "Subtitle" }
            val mime = if (url.substringBefore('?').endsWith(".srt", true)) "application/x-subrip" else "text/vtt"
            out += FrostSubtitle(url = url, label = label, language = lang, mime = mime, default = lang.equals("en", true))
        }
        return out
    }

    private fun digest(input: String): String =
        MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
            .take(12).joinToString("") { "%02x".format(it) }
}
