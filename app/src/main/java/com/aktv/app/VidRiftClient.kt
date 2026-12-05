package com.aktv.app

import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Primary VidRift (`https://vidrift.net` / `https://embed.vidrift.net`) native resolver.
 *
 * Fetches the embed page (which mints the session cookie + `embedMeta.playbackToken` and often
 * includes pre-warmed `orionStreams`), then resolves VidRift's multi-CDN providers (`Orion`, `Lyra`,
 * `Titan`, `Vela`, `Atlas`, `Vexon`, `BigBang`, `Evion`) natively into `FrostSource`s.
 */
internal object VidRiftClient {
    const val SITE = "https://embed.vidrift.net"
    private const val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    val PROVIDERS = listOf("orion", "lyra", "titan", "vela", "atlas", "vexon", "bigbang", "evion")

    data class ServerStatus(val id: String, val name: String, val alive: Boolean, val quality: String = "")

    private val baseHttp = OkHttpClient.Builder()
        .connectTimeout(7, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .callTimeout(12, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private class MemoryCookieJar : CookieJar {
        private val store = ConcurrentHashMap<String, List<Cookie>>()
        override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
            store[url.host] = cookies
        }
        override fun loadForRequest(url: HttpUrl): List<Cookie> = store[url.host].orEmpty()
    }

    fun prettyProvider(raw: String): String = when (raw.lowercase().trim()) {
        "orion" -> "Orion"
        "lyra" -> "Lyra"
        "titan" -> "Titan"
        "vela" -> "Vela"
        "atlas" -> "Atlas"
        "vexon" -> "Vexon"
        "bigbang" -> "BigBang"
        "evion" -> "Evion"
        else -> raw.replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() }
    }

    fun embedUrlFor(title: FrostTitle): String = if (title.isSeries) {
        "$SITE/embed/tv/${title.id}/${title.season.coerceAtLeast(1)}/${title.episode.coerceAtLeast(1)}"
    } else {
        "$SITE/embed/movie/${title.id}"
    }

    private fun typePathFor(title: FrostTitle): String = if (title.isSeries) {
        "tv/${title.id}/${title.season.coerceAtLeast(1)}/${title.episode.coerceAtLeast(1)}"
    } else {
        "movie/${title.id}"
    }

    fun resolve(title: FrostTitle): List<FrostSource> {
        val jar = MemoryCookieJar()
        val client = baseHttp.newBuilder().cookieJar(jar).build()
        val embedUrl = embedUrlFor(title)
        val html = try {
            client.newCall(Request.Builder().url(embedUrl).header("User-Agent", UA).build()).execute().use { resp ->
                if (!resp.isSuccessful) return emptyList()
                resp.body?.string().orEmpty()
            }
        } catch (_: Exception) {
            return emptyList()
        }
        val meta = extractEmbedMeta(html) ?: return emptyList()
        val token = meta.optString("playbackToken", "").trim()
        val out = LinkedHashSet<FrostSource>()

        // 1. Pre-warmed Orion streams embedded directly in embedMeta.
        meta.optJSONArray("orionStreams")?.let { arr ->
            parseStreamArray(arr, "Orion", "", title, out)
        }
        // 2. Direct single-URL fallbacks inside embedMeta.
        for ((field, prov) in listOf("bigbangUrl" to "BigBang", "evionUrl" to "Evion", "vexonUrl" to "Vexon", "selfhostUrl" to "VidRift")) {
            val u = meta.optString(field, "").trim()
            if (u.startsWith("http", true)) {
                out += toFrostSource(u, prov, "", "", "", title, emptyList())
            }
        }

        if (token.isBlank()) return out.toList()

        // 3. Query VidRift's multi-CDN providers in parallel.
        val typePath = typePathFor(title)
        val encodedToken = URLEncoder.encode(token, "UTF-8")
        val pool = Executors.newFixedThreadPool(4) { r -> Thread(r, "aktv-vidrift").apply { isDaemon = true } }
        val tasks = PROVIDERS.map { prov ->
            pool.submit(Callable {
                val url = "$SITE/api/source/$typePath?token=$encodedToken&provider=$prov&parent="
                val req = Request.Builder()
                    .url(url)
                    .header("User-Agent", UA)
                    .header("Referer", embedUrl)
                    .header("Origin", SITE)
                    .build()
                try {
                    client.newCall(req).execute().use { resp ->
                        if (!resp.isSuccessful) return@Callable emptyList<FrostSource>()
                        val body = resp.body?.string().orEmpty()
                        val json = JSONObject(body)
                        val arr = json.optJSONArray("streams") ?: return@Callable emptyList<FrostSource>()
                        val resLabel = json.optInt("maxRes", 0).let { if (it > 0) "${it}p" else json.optString("quality", "") }
                        val collected = LinkedHashSet<FrostSource>()
                        parseStreamArray(arr, prettyProvider(prov), resLabel, title, collected)
                        collected.toList()
                    }
                } catch (_: Exception) {
                    emptyList()
                }
            })
        }
        val deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(6_000L)
        for (f in tasks) {
            val rem = (deadlineNs - System.nanoTime()).coerceAtLeast(50_000_000L)
            try {
                out.addAll(f.get(rem, TimeUnit.NANOSECONDS))
            } catch (_: Exception) {
                f.cancel(true)
            }
        }
        pool.shutdownNow()
        return out.toList()
    }

    private fun extractEmbedMeta(html: String): JSONObject? {
        val marker = "embedMeta ="
        val idx = html.indexOf(marker)
        if (idx < 0) return null
        val start = html.indexOf('{', idx)
        if (start < 0) return null
        var depth = 0
        var inStr = false
        var esc = false
        for (i in start until minOf(html.length, start + 64_000)) {
            val ch = html[i]
            if (esc) { esc = false; continue }
            if (ch == '\\' && inStr) { esc = true; continue }
            if (ch == '"') { inStr = !inStr; continue }
            if (!inStr) {
                if (ch == '{') depth++
                else if (ch == '}') {
                    depth--
                    if (depth == 0) {
                        return try { JSONObject(html.substring(start, i + 1)) } catch (_: Exception) { null }
                    }
                }
            }
        }
        return null
    }

    private fun parseStreamArray(
        arr: JSONArray,
        defaultProvider: String,
        defaultQuality: String,
        title: FrostTitle,
        out: MutableSet<FrostSource>
    ) {
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val rawUrl = obj.optString("url", "").trim().ifBlank { obj.optString("proxyUrl", "").trim() }
            if (!rawUrl.startsWith("http", true)) continue
            val prov = prettyProvider(obj.optString("provider", defaultProvider).ifBlank { defaultProvider })
            val name = obj.optString("name", "").trim()
            val lang = extractLanguage(name)
            val quality = obj.optString("quality", "").ifBlank {
                val res = obj.optInt("height", 0).takeIf { it > 0 } ?: obj.optInt("res", 0)
                if (res > 0) "${res}p" else defaultQuality
            }
            val typeStr = obj.optString("type", "").lowercase()
            val subs = parseSubtitles(obj.optJSONArray("subtitles"))
            out += toFrostSource(rawUrl, prov, name, lang, quality, title, subs, typeStr)
        }
    }

    private fun toFrostSource(
        url: String,
        providerName: String,
        streamName: String,
        lang: String,
        quality: String,
        title: FrostTitle,
        subs: List<FrostSubtitle>,
        typeHint: String = ""
    ): FrostSource {
        val isHls = typeHint == "hls" || url.substringBefore('?').endsWith(".m3u8", true)
        val label = if (streamName.isNotBlank()) "VidRift · $streamName" else "VidRift · $providerName"
        return FrostSource(
            provider = FrostProvider.OG,
            identity = "vidrift:$providerName:${url.hashCode()}:${title.id}",
            url = url,
            format = if (isHls) VodFormat.HLS else VodFormat.MP4,
            quality = quality,
            language = lang,
            hevc = false,
            headers = mapOf("User-Agent" to UA, "Referer" to "$SITE/", "Origin" to SITE),
            subtitles = subs,
            credentialOrigin = SITE,
            scraperName = label
        )
    }

    private fun extractLanguage(name: String): String {
        val lower = name.lowercase()
        return when {
            "hindi" in lower -> "Hindi"
            "tamil" in lower -> "Tamil"
            "telugu" in lower -> "Telugu"
            "malayalam" in lower -> "Malayalam"
            "kannada" in lower -> "Kannada"
            "bengali" in lower -> "Bengali"
            "multi" in lower -> "Multi-audio"
            "dub" in lower -> "Dubbed"
            "original" in lower -> "Original"
            else -> ""
        }
    }

    private fun parseSubtitles(arr: JSONArray?): List<FrostSubtitle> {
        if (arr == null) return emptyList()
        val list = ArrayList<FrostSubtitle>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val u = o.optString("url", "").ifBlank { o.optString("file", "") }.trim()
            if (!u.startsWith("http", true)) continue
            val lang = o.optString("label", "").ifBlank { o.optString("lang", "Subtitles") }
            val mime = if (u.substringBefore('?').endsWith(".srt", true)) "application/x-subrip" else "text/vtt"
            list += FrostSubtitle(url = u, label = lang, language = lang, mime = mime, default = list.isEmpty())
        }
        return list
    }

    /** Fetches intro skip timestamps from TheIntroDB (used by VidRift's "Skip intro" button). */
    fun fetchSkipIntro(tmdbId: Int, isSeries: Boolean, season: Int, episode: Int): Pair<Long, Long>? {
        val url = if (isSeries) {
            "https://api.theintrodb.org/v3/media?tmdb_id=$tmdbId&type=tv&season=${season.coerceAtLeast(1)}&episode=${episode.coerceAtLeast(1)}"
        } else {
            "https://api.theintrodb.org/v3/media?tmdb_id=$tmdbId&type=movie"
        }
        return try {
            baseHttp.newCall(Request.Builder().url(url).header("User-Agent", UA).build()).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val json = JSONObject(resp.body?.string().orEmpty())
                val intro = json.optJSONObject("intro") ?: return null
                val startSec = intro.optDouble("start", -1.0)
                val endSec = intro.optDouble("end", -1.0)
                if (startSec >= 0 && endSec > startSec) {
                    (startSec * 1000).toLong() to (endSec * 1000).toLong()
                } else null
            }
        } catch (_: Exception) {
            null
        }
    }
}
