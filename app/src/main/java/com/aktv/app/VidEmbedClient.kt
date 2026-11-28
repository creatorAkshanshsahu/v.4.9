package com.aktv.app

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

/**
 * Native client for VidEmbed (`vidembed.sumanonline.com/api/stream/...`), used as the #1 priority
 * source for Movies and Series.
 *
 * Extracts direct multi-audio HLS streams from:
 * - `Citadel` (`server-direct-castle` / `server-direct-castle-tv`) — separate HLS URLs per language
 *   in `audioStreams` (`Hindi`, `English`, `Tamil`, `Telugu`, etc.) + `qualityVariants` + VTT subtitles.
 * - `Toulouse` (`server-vidrift` / `server-vidrift-tv`) — resolves `embed.vidrift.net/api/boot/...`
 *   to `meta.orionStreams` (`Orion · Hindi`, `Orion · Original`, `Orion · Tamil`, etc.) with 1080p/720p/480p.
 * - `Velvet` / `MovieBox` (`server-direct-moviebox`) and `Knight` (`server-direct-moviebox-edge`).
 */
internal object VidEmbedClient {
    const val SITE = "https://vidembed.sumanonline.com"
    const val VIDRIFT_ORIGIN = "https://embed.vidrift.net"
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

        // Resolve Toulouse (embed.vidrift.net) in parallel while parsing VidEmbed direct HLS/MP4 sources.
        val pool = Executors.newSingleThreadExecutor { r -> Thread(r, "aktv-vidrift").apply { isDaemon = true } }
        val toulouseFuture: Future<List<FrostSource>> = pool.submit(Callable {
            resolveToulouse(title, origin, client)
        })
        val directSources = parseResponse(body, baseUrl, client)
        val toulouseSources = try {
            toulouseFuture.get(6_000L, TimeUnit.MILLISECONDS)
        } catch (_: Exception) {
            toulouseFuture.cancel(true)
            emptyList()
        } finally {
            pool.shutdownNow()
        }
        return sortWithHindiFirst(directSources + toulouseSources).distinctBy { it.url }
    }

    internal fun resolveToulouse(
        title: FrostTitle,
        parentOrigin: String = SITE,
        client: OkHttpClient = defaultClient,
        vidriftBase: HttpUrl = VIDRIFT_ORIGIN.toHttpUrl()
    ): List<FrostSource> {
        val origin = ElfuraClient.originString(vidriftBase)
        val bootPath = if (title.isSeries) "/api/boot/tv/${title.id}/${title.season}/${title.episode}"
        else "/api/boot/movie/${title.id}"
        val embedPath = if (title.isSeries) "/embed/tv/${title.id}/${title.season}/${title.episode}"
        else "/embed/movie/${title.id}"
        val req = Request.Builder()
            .url(vidriftBase.newBuilder().encodedPath(bootPath).query(null).build())
            .header("User-Agent", TgHttp.USER_AGENT)
            .header("Accept", "application/json")
            .header("Referer", "$origin$embedPath")
            .header("Origin", origin)
            .header("x-embed-parent", parentOrigin)
            .build()
        val (body, cookieHeader) = try {
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return emptyList()
                val cookies = resp.headers("Set-Cookie")
                    .mapNotNull { it.substringBefore(';').trim().takeIf { kv -> kv.contains('=') } }
                    .joinToString("; ")
                val text = resp.body?.byteStream()?.let {
                    FrostProtocol.readBounded(it, MAX_BYTES).toString(Charsets.UTF_8)
                }.orEmpty()
                text to cookies
            }
        } catch (_: Exception) {
            return emptyList()
        }
        return parseToulouseBoot(body, vidriftBase, cookieHeader)
    }

    internal fun parseToulouseBoot(
        body: String,
        vidriftBase: HttpUrl = VIDRIFT_ORIGIN.toHttpUrl(),
        cookieHeader: String = ""
    ): List<FrostSource> {
        if (body.isBlank()) return emptyList()
        val root = try { JSONObject(body) } catch (_: Exception) { return emptyList() }
        val meta = root.optJSONObject("meta") ?: return emptyList()
        val streams = meta.optJSONArray("orionStreams") ?: return emptyList()
        val origin = ElfuraClient.originString(vidriftBase)
        val headers = buildMap {
            put("User-Agent", TgHttp.USER_AGENT)
            put("Referer", "$origin/")
            put("Origin", origin)
            if (cookieHeader.isNotBlank()) put("Cookie", cookieHeader)
        }
        val out = ArrayList<FrostSource>(streams.length())
        for (i in 0 until minOf(streams.length(), 16)) {
            val item = streams.optJSONObject(i) ?: continue
            val rawUrl = item.optString("url").trim().ifBlank { item.optString("proxyUrl").trim() }
            if (rawUrl.isBlank()) continue
            val fullUrl = when {
                rawUrl.startsWith("https://", true) || rawUrl.startsWith("http://", true) -> rawUrl
                rawUrl.startsWith("/") -> "$origin$rawUrl"
                else -> "$origin/$rawUrl"
            }
            val rawName = item.optString("name").trim()
            val lang = when {
                rawName.contains("Hindi", true) -> "Hindi"
                rawName.contains("Tamil", true) -> "Tamil"
                rawName.contains("Telugu", true) -> "Telugu"
                rawName.contains("Malayalam", true) -> "Malayalam"
                rawName.contains("Kannada", true) -> "Kannada"
                rawName.contains("Bengali", true) -> "Bengali"
                rawName.contains("Original", true) -> "Original"
                else -> rawName.substringAfter('·', "").trim()
            }
            val rungs = item.optJSONArray("rungs")
            val maxHeight = if (rungs != null && rungs.length() > 0) {
                (0 until rungs.length()).maxOfOrNull { idx -> rungs.optJSONObject(idx)?.optInt("height", 0) ?: 0 } ?: 0
            } else 0
            val quality = if (maxHeight > 0) "${maxHeight}p" else ""
            out += FrostSource(
                provider = FrostProvider.OG,
                identity = digest("vidrift|$i|$fullUrl"),
                url = fullUrl,
                format = VodFormat.HLS,
                quality = quality,
                language = lang,
                hevc = null,
                headers = headers,
                subtitles = emptyList(),
                credentialOrigin = origin,
                scraperName = "VidEmbed · Toulouse"
            )
        }
        return sortWithHindiFirst(out)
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
        val out = ArrayList<FrostSource>()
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
            val subs = parseSubtitles(item.optJSONArray("subtitles"))
            val audioStreams = item.optJSONArray("audioStreams")

            // Citadel (and any server with per-language stream URLs in audioStreams) exposes separate
            // HLS URLs for Hindi, English, Tamil, Telugu, etc. Emit each language as its own source.
            if (audioStreams != null && audioStreams.length() > 0) {
                for (aIdx in 0 until minOf(audioStreams.length(), 12)) {
                    val aObj = audioStreams.optJSONObject(aIdx) ?: continue
                    val aUrl = aObj.optString("url").trim()
                    if (!aUrl.startsWith("https://", true) && !aUrl.startsWith("http://", true)) continue
                    val langLabel = normalizeAudioName(aObj.optString("label"), aObj.optString("lang"))
                    if (seenUrls.add("$aUrl|$langLabel")) {
                        out += FrostSource(
                            provider = FrostProvider.OG,
                            identity = digest("vidembed|$id|$langLabel|$aUrl"),
                            url = aUrl,
                            format = format,
                            quality = quality,
                            language = langLabel,
                            hevc = null,
                            headers = headers,
                            subtitles = subs,
                            credentialOrigin = origin,
                            scraperName = "VidEmbed · $name"
                        )
                    }
                }
            }

            if (seenUrls.add("$streamUrl|default")) {
                val fallbackLang = if (audioStreams != null && audioStreams.length() > 0) {
                    val first = audioStreams.optJSONObject(0)
                    normalizeAudioName(first?.optString("label").orEmpty(), first?.optString("lang").orEmpty())
                } else ""
                out += FrostSource(
                    provider = FrostProvider.OG,
                    identity = digest("vidembed|$id|$streamUrl"),
                    url = streamUrl,
                    format = format,
                    quality = quality,
                    language = fallbackLang,
                    hevc = null,
                    headers = headers,
                    subtitles = subs,
                    credentialOrigin = origin,
                    scraperName = "VidEmbed · $name"
                )
            }
        }
        return sortWithHindiFirst(out)
    }

    private fun sortWithHindiFirst(sources: List<FrostSource>): List<FrostSource> {
        fun score(s: FrostSource): Int {
            val isHindi = s.language.contains("Hindi", true)
            val isCitadel = s.scraperName.contains("Citadel", true)
            val isToulouse = s.scraperName.contains("Toulouse", true)
            return when {
                isHindi && isCitadel -> 0
                isHindi && isToulouse -> 1
                isHindi -> 2
                isCitadel -> 3
                isToulouse -> 4
                s.scraperName.contains("Velvet", true) || s.scraperName.contains("MovieBox", true) -> 5
                else -> 6
            }
        }
        return sources.sortedBy(::score)
    }

    private fun normalizeAudioName(label: String, code: String): String {
        val c = code.trim().lowercase(Locale.US)
        val l = label.trim()
        return when {
            c == "hi" || l.equals("Hindi", true) -> "Hindi"
            c == "en" || l.equals("English", true) -> "English"
            l.isNotBlank() -> l
            c.isNotBlank() -> c.uppercase(Locale.US)
            else -> ""
        }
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
