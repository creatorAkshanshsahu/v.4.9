package com.aktv.app

import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Native AutoEmbed resolver supporting:
 *  - Movies:  https://player.autoembed.app/embed/movie/{id}?server={n}
 *  - Series:  https://player.autoembed.app/embed/tv/{id}/{season}/{episode}?server={n}
 *  - Anime:   https://anime.autoembed.cc/embed/{slug}-episode-{episode}?server={n}
 *  - Drama:   https://drama.autoembed.cc/embed/{slug}-episode-{episode}?server={n}
 *
 * Uses CatalogDns (DoH fallback) and bounded timeouts so an unreachable host never stalls playback.
 */
internal object AutoEmbedClient {
    const val PLAYER_SITE = "https://nxsha.space"
    const val AUTOEMBED_FALLBACK_SITE = "https://player.autoembed.app"
    const val ANIME_SITE = "https://anime.autoembed.cc"
    const val DRAMA_SITE = "https://drama.autoembed.cc"
    private const val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    private val SERVERS = listOf(2, 1, 3, 4)

    data class AutoServerEntry(
        val id: String,
        val name: String,
        val scraper: String,
        val language: String,
        val quality: String,
        val status: String = "online"
    )

    val DEFAULT_NXSHA_SERVERS = listOf(
        AutoServerEntry("nx_mahalala", "Mahalala - [Multi-Lang]", "mahalala", "Multi-Lang", "Auto"),
        AutoServerEntry("nx_vidhindi", "VidHindi", "em-8", "Hindi", "4K"),
        AutoServerEntry("nx_castvid", "CastVid", "castle", "Hindi / IN", "HD/SD/FHD"),
        AutoServerEntry("nx_nitro", "Nitro - [Multi-Lang]", "nitro", "Multi-Lang", "HD/SD/FHD"),
        AutoServerEntry("nx_awsply", "AwsPly-[Multi-Lang]", "awsind", "Multi-Lang", "HD/SD/FHD"),
        AutoServerEntry("nx_multibill", "Multi-bill-[Multi-Lang]", "watchout", "Multi-Lang", "HD/SD/FHD"),
        AutoServerEntry("nx_icemango", "Icemango", "icemango", "Hindi / IN", "HD/SD/FHD"),
        AutoServerEntry("nx_stremfx", "StremFx", "stremfx", "Original", "HD/SD/FHD"),
        AutoServerEntry("nx_purewave", "PureWave", "purewave", "Original", "HD/SD/FHD"),
        AutoServerEntry("nx_vixo", "Vixo", "vixolity", "Original", "Auto"),
        AutoServerEntry("nx_multiblue", "Multi-blue-[Multi-Lang]", "bdxs", "Multi-Lang", "HD/SD/FHD"),
        AutoServerEntry("nx_stvvid", "Stvvid", "stvv", "Original", "HD/SD/FHD"),
        AutoServerEntry("nx_ophm", "Ophm", "ophim", "Original", "HD/SD/FHD"),
        AutoServerEntry("nx_xuhd", "Xuhd-[Multi-Lang]", "showbox-online", "Multi-Lang", "HD/SD/FHD"),
        AutoServerEntry("nx_zoko", "ZokoAnime", "zoko", "Anime", "Auto")
    )

    fun nxshaEmbedUrlFor(title: FrostTitle, serverName: String, preferHindi: Boolean = true): String {
        val enc = java.net.URLEncoder.encode(serverName, "UTF-8")
        val langQ = if (preferHindi) "&lang=hi" else ""
        return if (title.isSeries) {
            "$PLAYER_SITE/embed/tv/${title.id}/${title.season.coerceAtLeast(1)}/${title.episode.coerceAtLeast(1)}?server=$enc&one_server=true&autoplay=true&muted=true$langQ"
        } else {
            "$PLAYER_SITE/embed/movie/${title.id}?server=$enc&one_server=true&autoplay=true&muted=true$langQ"
        }
    }

    fun fetchNxshaServers(isSeries: Boolean): List<AutoServerEntry> {
        val type = if (isSeries) "tv" else "movie"
        val url = "$PLAYER_SITE/api/ItsNitroX/servers?type=$type"
        return try {
            http.newCall(
                Request.Builder()
                    .url(url)
                    .header("User-Agent", UA)
                    .header("Referer", "$PLAYER_SITE/embed")
                    .build()
            ).execute().use { resp ->
                if (!resp.isSuccessful) return DEFAULT_NXSHA_SERVERS
                val body = resp.body?.string().orEmpty()
                val arr = JSONObject(body).optJSONArray("servers") ?: return DEFAULT_NXSHA_SERVERS
                val out = ArrayList<AutoServerEntry>()
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    if (o.optBoolean("isDisable", false)) continue
                    val name = o.optString("name", "").trim()
                    if (name.isBlank()) continue
                    val scraper = o.optString("scraper", name.lowercase())
                    val quality = o.optString("quality", "Auto").ifBlank { "Auto" }
                    val country = o.optString("country", "").lowercase()
                    val status = o.optString("status", "online").ifBlank { "online" }
                    val lang = when {
                        name.contains("hindi", true) -> "Hindi"
                        name.contains("multi", true) -> "Multi-Lang"
                        country == "in" -> "Hindi / IN"
                        name.contains("anime", true) -> "Anime"
                        else -> "Original"
                    }
                    out += AutoServerEntry("nx_$scraper", name, scraper, lang, quality, status)
                }
                if (out.isEmpty()) DEFAULT_NXSHA_SERVERS else out
            }
        } catch (_: Throwable) {
            DEFAULT_NXSHA_SERVERS
        }
    }

    fun resolveServerEntry(title: FrostTitle, entry: AutoServerEntry): List<FrostSource> =
        fetchServer(title, 2).map { src ->
            FrostSource(
                provider = src.provider,
                identity = "${entry.id}_${src.quality.lowercase()}",
                url = src.url,
                format = src.format,
                quality = src.quality,
                language = src.language.ifBlank { entry.language },
                hevc = src.hevc,
                headers = src.headers,
                subtitles = src.subtitles,
                credentialOrigin = src.credentialOrigin,
                scraperName = entry.name
            )
        }

    private val http = OkHttpClient.Builder()
        .dns(CatalogDns(fallbackDns = GoogleDohDns()))
        .connectTimeout(2500, TimeUnit.MILLISECONDS)
        .readTimeout(2500, TimeUnit.MILLISECONDS)
        .callTimeout(3000, TimeUnit.MILLISECONDS)
        .followRedirects(true)
        .build()

    private val M3U8_OR_MP4_RX = Regex(
        """https?://[^\s"'<>\\]+?\.(?:m3u8|mp4)(?:\?[^\s"'<>\\]*)?""",
        RegexOption.IGNORE_CASE
    )
    private val FILE_JSON_RX = Regex(
        """"(?:file|url|src|source|hls|stream)"\s*:\s*"(https?:\\?/\\?/[^"]+)"""",
        RegexOption.IGNORE_CASE
    )
    private val SERVER_LABEL_RX = Regex(
        """(?i)(hindi|dub|multi[\s-]*audio|dual[\s-]*audio|english|eng|tamil|telugu|original|1080p|720p|480p|4k|hd)"""
    )

    fun embedUrlFor(title: FrostTitle, server: Int = 1): String = if (title.isSeries) {
        "$PLAYER_SITE/embed/tv/${title.id}/${title.season.coerceAtLeast(1)}/${title.episode.coerceAtLeast(1)}?server=$server"
    } else {
        "$PLAYER_SITE/embed/movie/${title.id}?server=$server"
    }

    fun animeEmbedUrl(slug: String, episode: Int, server: Int? = null): String {
        val base = "$ANIME_SITE/embed/${slug.trim().lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-')}-episode-${episode.coerceAtLeast(1)}"
        return if (server != null) "$base?server=$server" else base
    }

    fun dramaEmbedUrl(slug: String, episode: Int, server: Int? = null): String {
        val base = "$DRAMA_SITE/embed/${slug.trim().lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-')}-episode-${episode.coerceAtLeast(1)}"
        return if (server != null) "$base?server=$server" else base
    }

    fun resolve(title: FrostTitle): List<FrostSource> {
        val pool = Executors.newFixedThreadPool(4)
        val out = ArrayList<FrostSource>()
        val seenUrls = HashSet<String>()
        try {
            val tasks = SERVERS.map { serverNum ->
                Callable<List<FrostSource>> { fetchServer(title, serverNum) }
            }
            val futures = pool.invokeAll(tasks, 2500, TimeUnit.MILLISECONDS)
            for (future in futures) {
                if (!future.isDone || future.isCancelled) continue
                val list = runCatching { future.get() }.getOrNull().orEmpty()
                for (src in list) {
                    if (seenUrls.add(src.url)) out += src
                }
            }
        } catch (_: Throwable) {
            // Bounded timeout or DNS/network failure — return whatever resolved so far.
        } finally {
            pool.shutdownNow()
        }
        // Prefer Hindi / Multi-audio first, then higher quality.
        return out.sortedWith(
            compareByDescending<FrostSource> { it.language.contains("hindi", ignoreCase = true) }
                .thenByDescending { it.language.contains("multi", ignoreCase = true) || it.language.contains("dual", ignoreCase = true) }
                .thenByDescending { qualityScore(it.quality) }
        )
    }

    private fun fetchServer(title: FrostTitle, serverNum: Int): List<FrostSource> {
        val pageUrl = embedUrlFor(title, serverNum)
        val html = try {
            http.newCall(
                Request.Builder()
                    .url(pageUrl)
                    .header("User-Agent", UA)
                    .header("Referer", "$PLAYER_SITE/")
                    .build()
            ).execute().use { resp ->
                if (!resp.isSuccessful) return emptyList()
                resp.body?.string().orEmpty()
            }
        } catch (_: Throwable) {
            return emptyList()
        }
        if (html.isBlank()) return emptyList()

        val found = LinkedHashMap<String, FrostSource>()
        val headers = mapOf(
            "User-Agent" to UA,
            "Referer" to pageUrl,
            "Origin" to PLAYER_SITE
        )

        // 1) Try structured JSON source objects embedded in page scripts
        for (match in FILE_JSON_RX.findAll(html)) {
            val rawUrl = match.groupValues[1].replace("\\/", "/")
            if (!isPlayableMediaUrl(rawUrl)) continue
            val ctxStart = (match.range.first - 140).coerceAtLeast(0)
            val ctxEnd = (match.range.last + 140).coerceAtMost(html.length)
            val snippet = html.substring(ctxStart, ctxEnd)
            val lang = detectLanguage(snippet, serverNum)
            val qual = detectQuality(snippet, rawUrl)
            found.putIfAbsent(
                rawUrl,
                buildSource(serverNum, rawUrl, qual, lang, headers)
            )
        }

        // 2) Fallback: direct .m3u8 / .mp4 URLs in the HTML/inline scripts
        for (match in M3U8_OR_MP4_RX.findAll(html)) {
            val rawUrl = match.value
            if (!isPlayableMediaUrl(rawUrl) || found.containsKey(rawUrl)) continue
            val ctxStart = (match.range.first - 120).coerceAtLeast(0)
            val ctxEnd = (match.range.last + 120).coerceAtMost(html.length)
            val snippet = html.substring(ctxStart, ctxEnd)
            val lang = detectLanguage(snippet, serverNum)
            val qual = detectQuality(snippet, rawUrl)
            found[rawUrl] = buildSource(serverNum, rawUrl, qual, lang, headers)
        }

        // 3) Check for JSON `sources` arrays if present
        parseJsonSources(html, serverNum, headers).forEach { src ->
            found.putIfAbsent(src.url, src)
        }

        return found.values.toList()
    }

    private fun parseJsonSources(
        html: String,
        serverNum: Int,
        headers: Map<String, String>
    ): List<FrostSource> {
        val out = ArrayList<FrostSource>()
        val rx = Regex("""sources\s*[:=]\s*(\[[\s\S]{10,4000}?])""")
        for (m in rx.findAll(html)) {
            val arr = runCatching { JSONArray(m.groupValues[1]) }.getOrNull() ?: continue
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val url = obj.optString("file").ifBlank { obj.optString("url") }.ifBlank { obj.optString("src") }
                if (!isPlayableMediaUrl(url)) continue
                val label = obj.optString("label").ifBlank { obj.optString("quality") }
                val lang = obj.optString("language").ifBlank { obj.optString("lang") }
                    .ifBlank { detectLanguage(label, serverNum) }
                val qual = detectQuality(label, url)
                out += buildSource(serverNum, url, qual, lang, headers)
            }
        }
        return out
    }

    private fun buildSource(
        serverNum: Int,
        url: String,
        quality: String,
        language: String,
        headers: Map<String, String>
    ): FrostSource {
        val format = if (url.contains(".mp4", ignoreCase = true) && !url.contains(".m3u8", ignoreCase = true)) {
            VodFormat.MP4
        } else {
            VodFormat.HLS
        }
        val scraperName = "AutoEmbed S$serverNum"
        return FrostSource(
            provider = FrostProvider.OG,
            identity = "autoembed_s$serverNum",
            url = url,
            format = format,
            quality = quality,
            language = language,
            hevc = quality.contains("2160") || quality.contains("4K", ignoreCase = true),
            headers = headers,
            subtitles = emptyList(),
            credentialOrigin = PLAYER_SITE,
            scraperName = scraperName
        )
    }

    private fun isPlayableMediaUrl(url: String): Boolean {
        val lower = url.lowercase()
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) return false
        if (lower.contains(".js") || lower.contains(".css") || lower.contains(".png") || lower.contains(".jpg")) return false
        return lower.contains(".m3u8") || lower.contains(".mp4") || lower.contains("/hls/") || lower.contains("/manifest")
    }

    private fun detectLanguage(snippet: String, serverNum: Int): String {
        val s = snippet.lowercase()
        return when {
            s.contains("hindi") -> "Hindi"
            s.contains("multi") || s.contains("dual") -> "Multi-Audio"
            s.contains("tamil") -> "Tamil"
            s.contains("telugu") -> "Telugu"
            s.contains("english") || Regex("""\beng\b""").containsMatchIn(s) -> "English"
            serverNum == 2 -> "Hindi / Multi"
            else -> "Original"
        }
    }

    private fun detectQuality(snippet: String, url: String): String {
        val combined = "$snippet $url".lowercase()
        return when {
            combined.contains("2160") || combined.contains("4k") -> "4K"
            combined.contains("1080") -> "1080p"
            combined.contains("720") -> "720p"
            combined.contains("480") -> "480p"
            combined.contains("360") -> "360p"
            else -> "Auto"
        }
    }

    private fun qualityScore(q: String): Int = when {
        q.contains("4K", ignoreCase = true) || q.contains("2160") -> 2160
        q.contains("1080") -> 1080
        q.contains("720") -> 720
        q.contains("480") -> 480
        q.contains("360") -> 360
        else -> 900
    }
}
