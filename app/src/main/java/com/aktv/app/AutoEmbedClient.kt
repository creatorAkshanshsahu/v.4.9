package com.aktv.app

import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorCompletionService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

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
    private const val NXSHA_AES_SECRET = "38c8cd65d781936f4b9fe1fd985234fd7335699855051abf76ea3493bcfc0120"

    private val SERVERS = listOf(2, 1, 3, 4)

    data class NxshaResolveResult(
        val sources: List<FrostSource>,
        val subtitles: List<FrostSubtitle>,
        val embedUrl: String? = null
    )

    private data class NxshaCacheEntry(val untilMs: Long, val res: NxshaResolveResult)
    private const val NXSHA_CACHE_TTL_MS = 10 * 60_000L
    private val nxshaCache = ConcurrentHashMap<String, NxshaCacheEntry>()
    private val nxshaInFlight = ConcurrentHashMap<String, Future<NxshaResolveResult>>()
    private val warmPool = Executors.newFixedThreadPool(2) { r ->
        Thread(r, "aktv-nx-warm").apply { isDaemon = true }
    }

    private fun cacheKey(title: FrostTitle, scraper: String) =
        "${title.type}:${title.id}:${title.season.coerceAtLeast(1)}:${title.episode.coerceAtLeast(1)}:$scraper"

    fun cachedNxshaSources(title: FrostTitle, preferHindi: Boolean = true): List<FrostSource> {
        val prefix = "${title.type}:${title.id}:${title.season.coerceAtLeast(1)}:${title.episode.coerceAtLeast(1)}:"
        val now = System.currentTimeMillis()
        val combined = ArrayList<FrostSource>()
        val seen = HashSet<String>()
        for ((k, entry) in nxshaCache) {
            if (k.startsWith(prefix) && entry.untilMs > now) {
                for (src in entry.res.sources) {
                    if (seen.add(src.url)) combined += src
                }
            }
        }
        return sortNxshaSources(combined, preferHindi)
    }

    fun warmMahalalaInBackground(title: FrostTitle, preferHindi: Boolean = true) {
        val mahalala = DEFAULT_NXSHA_SERVERS[0]
        val key = cacheKey(title, mahalala.scraper)
        val now = System.currentTimeMillis()
        if (nxshaCache[key]?.untilMs?.let { it > now } == true) return
        nxshaInFlight.computeIfAbsent(key) {
            warmPool.submit(Callable {
                try {
                    resolveNxshaServer(title, mahalala, preferHindi = preferHindi, interactive = true)
                } finally {
                    nxshaInFlight.remove(key)
                }
            })
        }
    }

    private fun sortNxshaSources(sources: List<FrostSource>, preferHindi: Boolean): List<FrostSource> {
        val dvSupported = NativePlaybackPolicy.supportsDolbyVision()
        return sources.sortedWith(
            compareByDescending<FrostSource> { langScore(it.language, preferHindi) }
                .thenBy { if (it.url.contains("hubcloud", true) || it.url.contains("hubdrive", true)) 1 else 0 }
                .thenBy {
                    val isDvOnly = Regex("""\bDV\b|dolby\s*vision|dovi""", RegexOption.IGNORE_CASE).containsMatchIn(it.quality)
                    if (isDvOnly && !dvSupported) 1 else 0
                }
                .thenBy { if (it.hevc == true && !it.quality.contains("1080")) 1 else 0 }
                .thenByDescending { playableResRank(it.quality) }
        )
    }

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
        AutoServerEntry("nx_vidhindi", "VidHindi", "em-8", "Hindi", "4K", "offline"),
        AutoServerEntry("nx_castvid", "CastVid", "castle", "Hindi / IN", "HD/SD/FHD"),
        AutoServerEntry("nx_nitro", "Nitro - [Multi-Lang]", "nitro", "Multi-Lang", "HD/SD/FHD"),
        AutoServerEntry("nx_awsply", "AwsPly-[Multi-Lang]", "awsind", "Multi-Lang", "HD/SD/FHD"),
        AutoServerEntry("nx_multibill", "Multi-bill-[Multi-Lang]", "watchout", "Multi-Lang", "HD/SD/FHD"),
        AutoServerEntry("nx_icemango", "Icemango", "icemango", "Hindi / IN", "HD/SD/FHD"),
        AutoServerEntry("nx_stremfx", "StremFx", "streamflix", "Original", "HD/SD/FHD"),
        AutoServerEntry("nx_purewave", "PureWave", "purstream", "Original", "HD/SD/FHD"),
        AutoServerEntry("nx_vixo", "Vixo", "vixolity", "Original", "Auto"),
        AutoServerEntry("nx_multiblue", "Multi-blue-[Multi-Lang]", "bdxs", "Multi-Lang", "HD/SD/FHD"),
        AutoServerEntry("nx_stvvid", "Stvvid", "stvv", "Original", "HD/SD/FHD"),
        AutoServerEntry("nx_ophm", "Ophm", "ophim", "Original", "HD/SD/FHD"),
        AutoServerEntry("nx_k4khub", "4k-Hub", "k4khdhub", "Hindi / Multi", "4K/FHD"),
        AutoServerEntry("nx_k4khub_link", "4k-Hublink", "k4khdhub-direct", "Hindi / Multi", "4K/FHD"),
        AutoServerEntry("nx_md4k", "MD-4K", "moviesdrive", "Hindi / 4K", "4K/FHD", "offline"),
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

    fun fetchNxshaServers(isSeries: Boolean): List<AutoServerEntry> =
        fetchNxshaServers(if (isSeries) FrostTitle(1399, "tv", 1, 1) else FrostTitle(550, "movie"))

    fun fetchNxshaServers(title: FrostTitle): List<AutoServerEntry> {
        val type = if (title.isSeries) "tv" else "movie"
        val payload = JSONObject().apply {
            put("tmdbId", title.id)
            put("imdb_id", JSONObject.NULL)
            put("type", type)
            if (title.isSeries) {
                put("season", title.season.coerceAtLeast(1))
                put("episode", title.episode.coerceAtLeast(1))
            }
        }
        val q = URLEncoder.encode(encryptNxshaPayload(payload), "UTF-8")
        val referer = if (title.isSeries) {
            "$PLAYER_SITE/embed/tv/${title.id}/${title.season.coerceAtLeast(1)}/${title.episode.coerceAtLeast(1)}"
        } else {
            "$PLAYER_SITE/embed/movie/${title.id}"
        }
        val candidates = listOf(
            "$PLAYER_SITE/api/servers?q=$q",
            "$PLAYER_SITE/api/ItsNitroX/servers?type=$type"
        )
        for (url in candidates) {
            val parsed = runCatching {
                http.newCall(
                    Request.Builder()
                        .url(url)
                        .header("User-Agent", UA)
                        .header("Referer", referer)
                        .header("Origin", PLAYER_SITE)
                        .build()
                ).execute().use { resp ->
                    if (!resp.isSuccessful) return@use emptyList()
                    val body = resp.body?.string().orEmpty()
                    val root = JSONObject(body)
                    val decoded = root.optString("_hash").takeIf { it.isNotBlank() }?.let(::decryptNxshaHash) ?: root
                    val arr = decoded.optJSONArray("servers") ?: return@use emptyList()
                    val out = ArrayList<AutoServerEntry>()
                    for (i in 0 until arr.length()) {
                        val o = arr.optJSONObject(i) ?: continue
                        if (o.optBoolean("isDisable", false) || o.optBoolean("isDisabled", false)) continue
                        val name = o.optString("name", "").trim()
                        if (name.isBlank()) continue
                        val scraper = o.optString("scraper", name.lowercase()).trim()
                        if (scraper == "showbox-online") continue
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
                    out
                }
            }.getOrDefault(emptyList())
            if (parsed.isNotEmpty()) return parsed
        }
        return DEFAULT_NXSHA_SERVERS
    }

    fun fetchNxshaSubtitles(title: FrostTitle): List<FrostSubtitle> {
        val type = if (title.isSeries) "tv" else "movie"
        val payload = JSONObject().apply {
            put("tmdbId", title.id)
            put("type", type)
            if (title.isSeries) {
                put("season", title.season.coerceAtLeast(1))
                put("episode", title.episode.coerceAtLeast(1))
            }
        }
        val q = URLEncoder.encode(encryptNxshaPayload(payload), "UTF-8")
        return runCatching {
            http.newCall(
                Request.Builder()
                    .url("$PLAYER_SITE/api/subtitles?q=$q")
                    .header("User-Agent", UA)
                    .header("Referer", "$PLAYER_SITE/embed/$type/${title.id}")
                    .header("Origin", PLAYER_SITE)
                    .build()
            ).execute().use { resp ->
                if (!resp.isSuccessful) return@use emptyList()
                val root = JSONObject(resp.body?.string().orEmpty())
                val decoded = root.optString("_hash").takeIf { it.isNotBlank() }?.let(::decryptNxshaHash) ?: root
                val arr = decoded.optJSONArray("subtitles") ?: return@use emptyList()
                val out = ArrayList<FrostSubtitle>()
                for (i in 0 until minOf(arr.length(), 25)) {
                    val item = arr.optJSONObject(i) ?: continue
                    val uri = item.optString("uri").ifBlank { item.optString("url") }.trim()
                    if (!uri.startsWith("http", ignoreCase = true)) continue
                    val lang = item.optString("language").trim().ifBlank { null }
                    val label = item.optString("title").ifBlank { item.optString("label") }.ifBlank { lang ?: "Subtitles" }
                    val rawType = item.optString("type").lowercase()
                    val mime = if (rawType.contains("vtt") || uri.contains(".vtt", true)) {
                        androidx.media3.common.MimeTypes.TEXT_VTT
                    } else {
                        androidx.media3.common.MimeTypes.APPLICATION_SUBRIP
                    }
                    out += FrostSubtitle(uri, label, lang, mime, lang.equals("en", true) && out.none { it.default })
                }
                // Keep top English & Hindi subtitles (never attach 25 OpenSubtitles downloads inside MergingMediaSource at 4K startup).
                val unique = out.distinctBy { it.url }
                val priority = unique.filter {
                    val l = (it.language ?: it.label).lowercase()
                    l.startsWith("en") || l.startsWith("hi")
                }
                (priority + unique.filterNot { it in priority }).take(4)
            }
        }.getOrDefault(emptyList())
    }

    fun resolveNxshaServer(
        title: FrostTitle,
        entry: AutoServerEntry,
        preferHindi: Boolean = true,
        sharedSubtitles: List<FrostSubtitle>? = null,
        imdbIdHint: String? = null,
        allowTmdbFetch: Boolean = true,
        interactive: Boolean = false
    ): NxshaResolveResult {
        val key = cacheKey(title, entry.scraper)
        val nowMs = System.currentTimeMillis()
        nxshaCache[key]?.takeIf { it.untilMs > nowMs && it.res.sources.isNotEmpty() }?.let { hit ->
            return hit.res.copy(sources = sortNxshaSources(hit.res.sources, preferHindi))
        }
        if (entry.scraper == "k4khdhub" || entry.scraper == "k4khdhub-direct") {
            val direct4k = runCatching { FourKHubClient.resolve(title, preferHindi) }.getOrDefault(emptyList())
            if (direct4k.isNotEmpty()) {
                val res = NxshaResolveResult(direct4k, emptyList(), null)
                nxshaCache[key] = NxshaCacheEntry(nowMs + NXSHA_CACHE_TTL_MS, res)
                return res
            }
        }
        val existingFuture = nxshaInFlight[key]
        if (interactive && existingFuture != null) {
            val waited = runCatching { existingFuture.get(22, TimeUnit.SECONDS) }.getOrNull()
            if (waited != null && waited.sources.isNotEmpty()) {
                return waited.copy(sources = sortNxshaSources(waited.sources, preferHindi))
            }
        }
        val type = if (title.isSeries) "tv" else "movie"
        val cachedImdb = imdbIdHint?.takeIf { it.startsWith("tt") } ?: TmdbMeta.cached(title)?.imdbId
        val referer = if (title.isSeries) {
            "$PLAYER_SITE/embed/tv/${title.id}/${title.season.coerceAtLeast(1)}/${title.episode.coerceAtLeast(1)}"
        } else {
            "$PLAYER_SITE/embed/movie/${title.id}"
        }
        // Fetch subtitles and missing IMDb ID in parallel with bounded waits so blocked TMDB never stalls /api/sources.
        val auxPool = if (sharedSubtitles == null || (cachedImdb == null && allowTmdbFetch)) {
            Executors.newFixedThreadPool(2) { r ->
                Thread(r, "aktv-nx-aux").apply { isDaemon = true }
            }
        } else null
        val subFuture: Future<List<FrostSubtitle>>? = if (sharedSubtitles == null) {
            auxPool?.submit(Callable<List<FrostSubtitle>> { runCatching { fetchNxshaSubtitles(title) }.getOrDefault(emptyList()) })
        } else null
        val imdbFuture: Future<String?>? = if (cachedImdb == null && allowTmdbFetch) {
            auxPool?.submit(Callable<String?> { runCatching { TmdbMeta.lookup(title)?.imdbId }.getOrNull() })
        } else null
        val resolvedImdb = cachedImdb ?: runCatching {
            imdbFuture?.get(900, TimeUnit.MILLISECONDS)
        }.getOrNull()
        val basePayload = JSONObject().apply {
            put("ex_lang", true)
            put("provider", entry.scraper)
            put("tmdbId", title.id)
            put("imdb_id", resolvedImdb ?: JSONObject.NULL)
            put("type", type)
            if (title.isSeries) {
                put("season", title.season.coerceAtLeast(1))
                put("episode", title.episode.coerceAtLeast(1))
            }
        }
        val reqClient = if (interactive) interactiveHttp else http
        var json: JSONObject? = null
        try {
            // Up to 2 attempts with fresh encrypted salt; cold Nxsha scrapes (e.g. Mahalala 4K) can take 10-16s.
            for (attempt in 1..2) {
                val q = URLEncoder.encode(encryptNxshaPayload(basePayload), "UTF-8")
                var transportError = false
                json = runCatching {
                    reqClient.newCall(
                        Request.Builder()
                            .url("$PLAYER_SITE/api/sources?q=$q")
                            .header("User-Agent", UA)
                            .header("Referer", referer)
                            .header("Origin", PLAYER_SITE)
                            .build()
                    ).execute().use { resp ->
                        if (!resp.isSuccessful) {
                            transportError = resp.code >= 500 || resp.code == 429
                            return@use null
                        }
                        val body = resp.body?.string().orEmpty()
                        if (body.isBlank()) {
                            transportError = true
                            return@use null
                        }
                        val root = JSONObject(body)
                        root.optString("_hash").takeIf { it.isNotBlank() }?.let(::decryptNxshaHash) ?: root
                    }
                }.onFailure { transportError = true }.getOrNull()
                if (json != null || !transportError) break
            }
        } finally {
            auxPool?.shutdown()
        }
        val subs: List<FrostSubtitle> = sharedSubtitles ?: run {
            val f = subFuture ?: return@run emptyList<FrostSubtitle>()
            val waited = runCatching { f.get(1_200, TimeUnit.MILLISECONDS) }.getOrDefault(emptyList())
            auxPool?.shutdownNow()
            waited
        }
        if (json == null) return NxshaResolveResult(emptyList(), subs, null)

        val arr = json.optJSONArray("sources") ?: return NxshaResolveResult(emptyList(), subs, null)
        val direct = ArrayList<FrostSource>()
        var embedFallback: String? = null
        val seenUrls = HashSet<String>()

        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            var url = item.optString("url").ifBlank { item.optString("file") }.trim()
            if (!url.startsWith("http", ignoreCase = true)) continue
            val rawType = item.optString("type").trim().lowercase()
            val isEmbed = item.optBoolean("isEmbed", false) || rawType == "embed"
            if (isEmbed) {
                if (embedFallback == null) embedFallback = url
                continue
            }
            val rawQual = item.optString("quality").ifBlank { item.optString("name") }.trim()
            if (isHtmlLandingUrl(url, rawQual)) {
                url = resolveLandingMediaUrl(url, referer) ?: continue
            }
            if (FourKHubClient.isExpiredSignedUrl(url)) continue
            if (!seenUrls.add(url)) continue
            val (parsedLang, baseQual) = parseNxshaQualityLabel(rawQual, entry.language)
            val parsedQual = if ((rawType == "mkv" || url.substringBefore('?').endsWith(".mkv", true) || url.contains(".mkv", true)) && !baseQual.contains("MKV", true)) {
                "$baseQual · MKV"
            } else baseQual
            val isHlsUrl = url.contains(".m3u8", true) || url.contains("getm3u8", true) || url.contains("playlist", true) || url.contains("/stream2/", true)
            val format = when {
                rawType == "dash" || url.contains(".mpd", true) -> VodFormat.DASH
                rawType == "hls" || rawType == "m3u8" || isHlsUrl -> VodFormat.HLS
                rawType == "mp4" || rawType == "mkv" || url.contains(".mp4", true) || url.contains(".mkv", true) -> VodFormat.MP4
                else -> VodFormat.HLS
            }
            val apiHeaders = LinkedHashMap<String, String>()
            item.optJSONObject("headers")?.let { hObj ->
                val keys = hObj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val v = hObj.optString(k)
                    if (v.isNotBlank()) apiHeaders[k] = v
                }
            }
            val finalHeaders = when {
                VidLinkClient.isMovieBoxCdn(url) -> {
                    // MovieBox edge CDNs (bcdn6.hakunaymatata.com, etc.) answer HTTP 206 fastest with bare
                    // okhttp/4.12.0 UA and no foreign Referer, while returning HTTP 428/429 on Chrome UA / nxsha Referer.
                    apiHeaders.filterKeys {
                        !it.equals("referer", true) && !it.equals("origin", true) && !it.equals("user-agent", true)
                    } + mapOf("User-Agent" to "okhttp/4.12.0")
                }
                url.contains("r2.cloudflarestorage.com", true) || url.contains("pixeldrain.dev", true) -> {
                    mapOf("User-Agent" to UA)
                }
                apiHeaders.isNotEmpty() -> apiHeaders
                else -> mapOf(
                    "User-Agent" to UA,
                    "Referer" to "$PLAYER_SITE/",
                    "Origin" to PLAYER_SITE
                )
            }
            val isHevc = url.contains("/h265", true) || url.contains("h265", true) ||
                url.contains("hevc", true) || rawQual.contains("hevc", true) || rawQual.contains("2160", true)
            direct += FrostSource(
                provider = FrostProvider.OG,
                identity = "${entry.id}_${i}_${url.hashCode()}",
                url = url,
                format = format,
                quality = parsedQual,
                language = parsedLang,
                hevc = isHevc,
                headers = finalHeaders,
                subtitles = subs,
                credentialOrigin = PLAYER_SITE,
                scraperName = entry.name
            )
        }

        val sorted = sortNxshaSources(direct, preferHindi)
        val outRes = NxshaResolveResult(sorted, subs, embedFallback)
        if (sorted.isNotEmpty()) {
            nxshaCache[key] = NxshaCacheEntry(System.currentTimeMillis() + NXSHA_CACHE_TTL_MS, outRes)
        }
        return outRes
    }

    private fun isHtmlLandingUrl(url: String, label: String): Boolean {
        val u = url.lowercase()
        val l = label.lowercase()
        if (u.contains("r2.cloudflarestorage.com") || u.contains("pixeldrain.dev/api/file")) return false
        if (u.contains(".mp4") || u.contains(".mkv") || u.contains(".m3u8")) {
            if (!u.contains("hubcloud.") && !u.contains("hubdrive.") && !u.contains("gamerxyt.")) return false
        }
        return u.contains("hubcloud.") || u.contains("hubdrive.") || u.contains("vcloud.") ||
            u.contains("gamerxyt.") || u.contains("gdflix.") || u.contains("filepress.") ||
            ((l.startsWith("hubcloud") || l.startsWith("hubdrive")) && !u.contains("workers.dev") && !u.contains("fsl"))
    }

    internal fun extractMediaFromLandingHtml(html: String): String? {
        if (html.isBlank()) return null
        if (html.startsWith("http") && !html.contains("<html", true)) return html.trim()
        val directRx = Regex(
            """https?://[^\s"'<>\\]*r2\.cloudflarestorage\.com/[^\s"'<>\\]+|https?://[^\s"'<>\\]+?\.(?:mp4|mkv|m3u8)(?:\?[^\s"'<>\\]*)?|https?://[^\s"'<>\\]*(?:fsl|pixeldrain\.dev/api/file|pub-[a-z0-9]+|workers\.dev)[^\s"'<>\\]*""",
            RegexOption.IGNORE_CASE
        )
        directRx.findAll(html).map { it.value.replace("\\/", "/") }
            .firstOrNull { cand -> !isHtmlLandingUrl(cand, "") && !cand.endsWith(".js", true) && !cand.endsWith(".css", true) }
            ?.let { return it }
        // Next hop (e.g. hubdrive -> hubcloud.mov -> gamerxyt.com/hubcloud.php).
        val hopRx = Regex(
            """https?://[^\s"'<>\\]*(?:gamerxyt\.com/hubcloud\.php|hubcloud\.[a-z]+/drive/|hubdrive\.[a-z]+/file/)[^\s"'<>\\]*""",
            RegexOption.IGNORE_CASE
        )
        return hopRx.find(html)?.value?.replace("\\/", "/")
    }

    private fun resolveLandingMediaUrl(landingUrl: String, referer: String): String? = runCatching {
        var current = landingUrl
        var curRef = referer
        for (hop in 0 until 3) {
            val html = http.newCall(
                Request.Builder()
                    .url(current)
                    .header("User-Agent", UA)
                    .header("Referer", curRef)
                    .build()
            ).execute().use { resp ->
                val ct = resp.header("Content-Type").orEmpty().lowercase()
                if (ct.contains("video/") || ct.contains("octet-stream") || ct.contains("mpegurl")) {
                    return@runCatching resp.request.url.toString()
                }
                if (!resp.isSuccessful) return@use null
                resp.body?.string().orEmpty()
            } ?: return@runCatching null
            val candidate = extractMediaFromLandingHtml(html) ?: return@runCatching null
            if (!isHtmlLandingUrl(candidate, "")) return@runCatching candidate
            curRef = current
            current = candidate
        }
        null
    }.getOrNull()

    private fun parseNxshaQualityLabel(raw: String, defaultLang: String): Pair<String, String> {
        if (raw.isBlank()) return defaultLang to "Auto"
        val clean = raw.trim()
        val colonIdx = clean.indexOf(':')
        if (colonIdx > 0 && colonIdx < clean.length - 1) {
            val left = clean.substring(0, colonIdx).trim()
            val right = clean.substring(colonIdx + 1).trim()
            return left.ifBlank { defaultLang } to right.ifBlank { clean }
        }
        val bracketMatch = Regex("""^\[([^]]+)]\s*[-–]?\s*(.+)$""").find(clean)
        if (bracketMatch != null) {
            return bracketMatch.groupValues[1].trim() to bracketMatch.groupValues[2].trim()
        }
        val lang = when {
            clean.contains("hindi", true) -> "Hindi"
            clean.contains("tamil", true) -> "Tamil"
            clean.contains("telugu", true) -> "Telugu"
            clean.contains("english", true) -> "English"
            clean.contains("original", true) -> "Original Audio"
            clean.contains("french", true) -> "French"
            clean.contains("arabic", true) -> "Arabic"
            clean.contains("multi", true) -> "Multi-Lang"
            else -> defaultLang
        }
        return lang to clean
    }

    private fun langScore(lang: String, preferHindi: Boolean): Int {
        val l = lang.lowercase()
        return if (preferHindi) {
            when {
                l.contains("hindi") -> 100
                l.contains("multi") || l.contains("dual") -> 80
                l.contains("original") || l.contains("english") -> 60
                else -> 10
            }
        } else {
            when {
                l.contains("original") || l.contains("english") -> 100
                l.contains("multi") || l.contains("dual") -> 80
                l.contains("hindi") -> 60
                else -> 10
            }
        }
    }

    private fun playableResRank(q: String): Int = when {
        q.contains("1080") -> 1080
        q.contains("720") -> 720
        q.contains("2160") || q.contains("4k", true) -> 680 // Keep 4K top-ranked per server, start 1080p first when multi-tier
        q.contains("480") -> 480
        q.contains("360") -> 360
        else -> 620
    }

    private fun evpBytesToKey(password: ByteArray, salt: ByteArray): Pair<ByteArray, ByteArray> {
        val md = MessageDigest.getInstance("MD5")
        val derived = ByteArray(48)
        var offset = 0
        var prev = ByteArray(0)
        while (offset < 48) {
            md.reset()
            md.update(prev)
            md.update(password)
            md.update(salt)
            prev = md.digest()
            val copy = minOf(prev.size, 48 - offset)
            System.arraycopy(prev, 0, derived, offset, copy)
            offset += copy
        }
        return derived.copyOfRange(0, 32) to derived.copyOfRange(32, 48)
    }

    private fun encryptNxshaPayload(payload: JSONObject): String {
        val saltChars = "0123456789abcdefghijklmnopqrstuvwxyz"
        val rnd = SecureRandom()
        val saltStr = buildString(10) { repeat(10) { append(saltChars[rnd.nextInt(saltChars.length)]) } }
        val full = JSONObject(payload.toString()).apply {
            put("_req_ts", System.currentTimeMillis())
            put("_req_salt", saltStr)
        }
        NxshaCipher.encrypt(full.toString())?.let { return it }
        val salt = ByteArray(8).also(rnd::nextBytes)
        val (key, iv) = evpBytesToKey(NXSHA_AES_SECRET.toByteArray(Charsets.UTF_8), salt)
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        val ct = cipher.doFinal(full.toString().toByteArray(Charsets.UTF_8))
        val salted = "Salted__".toByteArray(Charsets.US_ASCII) + salt + ct
        return Base64.getEncoder().encodeToString(salted)
            .replace('+', '-').replace('/', '_').trimEnd('=')
    }

    private fun decryptNxshaHash(hash: String): JSONObject? = runCatching {
        if (hash.startsWith("v8.")) {
            val plain = NxshaCipher.decrypt(hash) ?: return@runCatching null
            return@runCatching JSONObject(plain).apply {
                remove("_req_ts")
                remove("_req_salt")
            }
        }
        val b64 = buildString {
            append(hash.replace('-', '+').replace('_', '/'))
            while (length % 4 != 0) append('=')
        }
        val raw = Base64.getDecoder().decode(b64)
        if (raw.size <= 16) return null
        val salt = raw.copyOfRange(8, 16)
        val ct = raw.copyOfRange(16, raw.size)
        val (key, iv) = evpBytesToKey(NXSHA_AES_SECRET.toByteArray(Charsets.UTF_8), salt)
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        val plain = String(cipher.doFinal(ct), Charsets.UTF_8)
        JSONObject(plain).apply {
            remove("_req_ts")
            remove("_req_salt")
        }
    }.getOrNull()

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
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(16, TimeUnit.SECONDS)
        .callTimeout(20, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private val interactiveHttp = http.newBuilder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(24, TimeUnit.SECONDS)
        .callTimeout(28, TimeUnit.SECONDS)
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
        val pool = Executors.newFixedThreadPool(7) { r -> Thread(r, "aktv-nx-resolve").apply { isDaemon = true } }
        val out = ArrayList<FrostSource>()
        val seenUrls = HashSet<String>()
        // Icemango (fast Hindi/Multi HLS), Mahalala (2160p 4K & Hindi 1080p direct MP4s), CastVid, AwsPly, StremFx, and Nitro run in parallel.
        val primaryEntries = listOf(
            DEFAULT_NXSHA_SERVERS[6], // Icemango (Hindi / IN fast HLS)
            DEFAULT_NXSHA_SERVERS[0], // Mahalala - [Multi-Lang] (2160p 4K + Hindi MP4)
            DEFAULT_NXSHA_SERVERS[2], // CastVid
            DEFAULT_NXSHA_SERVERS[4], // AwsPly-[Multi-Lang]
            DEFAULT_NXSHA_SERVERS[7], // StremFx (StreamFlix MKV/MP4)
            DEFAULT_NXSHA_SERVERS[3]  // Nitro - [Multi-Lang]
        )
        var resolvedSubs: List<FrostSubtitle> = emptyList()
        try {
            val cachedImdb = TmdbMeta.cached(title)?.imdbId
            val imdbFuture = if (cachedImdb == null) {
                pool.submit(Callable { runCatching { TmdbMeta.lookup(title)?.imdbId }.getOrNull() })
            } else null
            val subFuture = pool.submit(Callable {
                runCatching { fetchNxshaSubtitles(title) }.getOrDefault(emptyList())
            })
            val sharedImdb = cachedImdb ?: runCatching { imdbFuture?.get(650, TimeUnit.MILLISECONDS) }.getOrNull()
            val cs = ExecutorCompletionService<Pair<String, List<FrostSource>>>(pool)
            for (entry in primaryEntries) {
                cs.submit {
                    entry.scraper to resolveNxshaServer(
                        title,
                        entry,
                        preferHindi = true,
                        sharedSubtitles = emptyList(),
                        imdbIdHint = sharedImdb,
                        allowTmdbFetch = false
                    ).sources
                }
            }
            val startMs = System.currentTimeMillis()
            val hardDeadlineMs = startMs + 11_500L
            var graceDeadlineMs = hardDeadlineMs
            var completed = 0
            var mahalalaFinished = false
            while (completed < primaryEntries.size) {
                val now = System.currentTimeMillis()
                val waitMs = minOf(hardDeadlineMs, graceDeadlineMs) - now
                if (waitMs <= 0L) break
                val done: Future<Pair<String, List<FrostSource>>>? = cs.poll(waitMs, TimeUnit.MILLISECONDS)
                if (done == null) break
                completed++
                val (scraper, list) = runCatching { done.get() }.getOrNull() ?: continue
                if (scraper == DEFAULT_NXSHA_SERVERS[0].scraper) mahalalaFinished = true
                var addedHere = false
                for (src in list) {
                    if (seenUrls.add(src.url)) {
                        out += src
                        addedHere = true
                    }
                }
                if (addedHere) {
                    val waitForMahalala = if (!mahalalaFinished) 3_500L else 800L
                    val afterHitMs = System.currentTimeMillis() + waitForMahalala
                    if (afterHitMs < graceDeadlineMs) graceDeadlineMs = afterHitMs
                }
            }
            if (!mahalalaFinished) {
                // Keep cold Mahalala 2160p scrape warming asynchronously so Quality/Server menus find it ready.
                warmMahalalaInBackground(title, preferHindi = true)
            }
            resolvedSubs = runCatching { subFuture.get(300, TimeUnit.MILLISECONDS) }.getOrDefault(emptyList())
        } catch (_: Throwable) {
            // Bounded timeout or DNS/network failure — return whatever resolved so far.
        } finally {
            pool.shutdownNow()
        }
        val finalList = if (resolvedSubs.isNotEmpty()) {
            out.map { s ->
                if (s.subtitles.isNotEmpty()) s
                else FrostSource(s.provider, s.identity, s.url, s.format, s.quality, s.language, s.hevc, s.headers, resolvedSubs, s.credentialOrigin, s.scraperName)
            }
        } else out
        val sorted = finalList.sortedWith(
            compareByDescending<FrostSource> { langScore(it.language, preferHindi = true) }
                .thenBy {
                    when {
                        it.scraperName.contains("Icemango", true) -> 0
                        it.scraperName.contains("Mahalala", true) -> 0
                        it.scraperName.contains("CastVid", true) -> 1
                        it.scraperName.contains("AwsPly", true) -> 1
                        it.scraperName.contains("Nitro", true) -> 3
                        else -> 2
                    }
                }
                .thenByDescending { playableResRank(it.quality) }
        )
        // Guarantee non-Hindi dubs never crowd out Original 2160p/1080p or Nitro in OgNative's preflight slice.
        val priority = sorted.filter {
            langScore(it.language, preferHindi = true) >= 70 || it.quality.contains("2160") || it.quality.contains("4k", true)
        }
        val tail = sorted.filterNot { it in priority }
        return priority + tail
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
