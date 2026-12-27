package com.aktv.app

import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorCompletionService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject

/**
 * Full multi-server native resolver for **VidRift** (`https://vidrift.net` / `https://embed.vidrift.net`).
 *
 * Exposes all VidRift servers (`BigBang`, `Rigel`, `Polaris`, `Orion`, `Titan`, `Atlas`, `Lyra`,
 * `Hindi` (`iarch`), `Evion`, `Vexon`, `Vela`), including:
 * - **BigBang**: all 3 CDN sources (`bigbangUrl`, `bigbangFallback`, `bigbangLast` -> `Source 1..3`),
 *   live HLS master inspection (`4K` / `1080p` + `Hindi / Multi` audio track detection), and
 *   `bigbangSubtitles`.
 * - **Rigel**: direct multi-language MP4 streams (`Original`, `Hindi`, `Tamil`, etc.) with full
 *   multi-resolution `rungs` expansion (`4K 2160p`, `1080p`, `720p`, `480p`, `360p`) and
 *   MovieBox-safe referer-less headers (`bcdnt.hakunaymatata.com`).
 * - **Polaris**, **Orion**, **Titan**, **Atlas**, **Lyra**, **Hindi** (`iarch`), **Evion**, **Vexon**, **Vela**:
 *   queried via `/api/source/{typePath}?token=...&provider={id}&parent=&nofallback=1` over HTTP/2.
 */
internal object VidRiftClient {
    const val SITE = "https://embed.vidrift.net"
    private val EMBED_ORIGINS = listOf("https://embed.vidrift.net", "https://embed.vidrift.in")
    private const val UA =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
    private const val BOOT_CACHE_TTL_MS = 8 * 60_000L
    private const val SERVER_CACHE_TTL_MS = 6 * 60_000L

    data class ServerDef(
        val id: String,
        val name: String,
        val scraperName: String,
        val protocol: String,
        val defaultHint: String
    )

    val SERVERS: List<ServerDef> = listOf(
        ServerDef("bigbang", "BigBang", "VidRift · BigBang", "HLS", "4K / 1080p · Multi-Audio · 3 Sources"),
        ServerDef("rigel", "Rigel", "VidRift · Rigel", "MP4", "4K / 1080p · Hindi / Multi Direct"),
        ServerDef("polaris", "Polaris", "VidRift · Polaris", "HLS", "1080p / HD · Multi-Audio"),
        ServerDef("orion", "Orion", "VidRift · Orion", "MP4", "4K / 1080p · Hindi / Original"),
        ServerDef("titan", "Titan", "VidRift · Titan", "HLS", "1080p / 720p · Multi-Audio"),
        ServerDef("atlas", "Atlas", "VidRift · Atlas", "HLS", "1080p / HD · Adaptive HLS"),
        ServerDef("lyra", "Lyra", "VidRift · Lyra", "HLS", "1080p · Hindi / Regional / Multi"),
        ServerDef("iarch", "Hindi", "VidRift · Hindi", "HLS", "Hindi Dubbed · HD"),
        ServerDef("evion", "Evion", "VidRift · Evion", "HLS", "1080p · Series & Movies"),
        ServerDef("vexon", "Vexon", "VidRift · Vexon", "HLS", "1080p · Movies Direct"),
        ServerDef("vela", "Vela", "VidRift · Vela", "HLS", "1080p · Backup Relay")
    )

    val PROVIDERS: List<String> = SERVERS.map { it.id }

    private data class BootSession(
        val siteOrigin: String,
        val embedUrl: String,
        val meta: JSONObject,
        val token: String,
        val offProviders: Set<String>,
        val client: OkHttpClient,
        val expiresAtMs: Long
    )

    private data class CachedSources(val expiresAtMs: Long, val sources: List<FrostSource>)
    internal data class HlsMasterInfo(val maxQuality: String, val audioSummary: String)

    private val bootCache = ConcurrentHashMap<String, BootSession>()
    private val bootLocks = ConcurrentHashMap<String, Any>()
    private val serverSourceCache = ConcurrentHashMap<String, CachedSources>()
    private val hlsMasterCache = ConcurrentHashMap<String, HlsMasterInfo>()

    private val baseHttp = OkHttpClient.Builder()
        .dns(CatalogDns(fallbackDns = GoogleDohDns()))
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(7, TimeUnit.SECONDS)
        .callTimeout(10, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    private class MemoryCookieJar : CookieJar {
        private val store = ConcurrentHashMap<String, List<Cookie>>()
        override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
            val prev = store[url.host].orEmpty().associateBy { it.name }.toMutableMap()
            cookies.forEach { prev[it.name] = it }
            store[url.host] = prev.values.toList()
        }

        override fun loadForRequest(url: HttpUrl): List<Cookie> = store[url.host].orEmpty()
    }

    fun prettyProvider(raw: String): String = when (raw.lowercase(Locale.US).trim()) {
        "bigbang" -> "BigBang"
        "rigel" -> "Rigel"
        "polaris" -> "Polaris"
        "orion" -> "Orion"
        "titan" -> "Titan"
        "atlas" -> "Atlas"
        "lyra" -> "Lyra"
        "iarch" -> "Hindi"
        "evion" -> "Evion"
        "vexon" -> "Vexon"
        "vela" -> "Vela"
        "selfhost" -> "Direct"
        "anime" -> "Anime"
        "animedub" -> "Anime Dub"
        else -> raw.replaceFirstChar { if (it.isLowerCase()) it.titlecase(Locale.US) else it.toString() }
    }

    fun serverDef(idOrName: String): ServerDef? {
        val clean = idOrName.removePrefix("VidRift · ").trim().lowercase(Locale.US)
        return SERVERS.firstOrNull {
            it.id.equals(clean, true) || it.name.equals(clean, true) || it.scraperName.equals(idOrName.trim(), true)
        }
    }

    fun embedUrlFor(title: FrostTitle, origin: String = SITE): String = if (title.isSeries) {
        "$origin/embed/tv/${title.id}/${title.season.coerceAtLeast(1)}/${title.episode.coerceAtLeast(1)}"
    } else {
        "$origin/embed/movie/${title.id}"
    }

    private fun typePathFor(title: FrostTitle): String = if (title.isSeries) {
        "tv/${title.id}/${title.season.coerceAtLeast(1)}/${title.episode.coerceAtLeast(1)}"
    } else {
        "movie/${title.id}"
    }

    private fun titleKey(title: FrostTitle): String =
        "${title.type}:${title.id}:${title.season.coerceAtLeast(1)}:${title.episode.coerceAtLeast(1)}"

    internal fun classifyResolution(width: Int, height: Int): String = when {
        width >= 3200 || height >= 1800 -> "4K (2160p)"
        width >= 1900 || height >= 1000 -> "1080p"
        width >= 1240 || height >= 700 -> "720p"
        width >= 840 || height >= 460 -> "480p"
        width > 0 || height > 0 -> "360p"
        else -> ""
    }

    internal fun resolutionRank(quality: String): Int = when {
        quality.contains("2160") || quality.contains("4k", true) -> 2160
        quality.contains("1080") -> 1080
        quality.contains("720") -> 720
        quality.contains("480") -> 480
        quality.contains("360") -> 360
        else -> 600
    }

    /** Summarizes top resolution, audio availability (including Hindi), and multi-source count for UI cards. */
    fun summarizeServerSources(sources: List<FrostSource>): String {
        if (sources.isEmpty()) return ""
        val topRank = sources.maxOf { resolutionRank(it.quality) }
        val topQual = when (topRank) {
            2160 -> "4K"
            1080 -> "1080p"
            720 -> "720p"
            480 -> "480p"
            360 -> "360p"
            else -> "HD"
        }
        val langs = sources.map { it.language.trim() }.filter { it.isNotBlank() }
        val hasHindi = langs.any { it.contains("hindi", true) }
        val hasMultiOrOther = langs.any {
            it.contains("multi", true) || (!it.contains("hindi", true))
        }
        val langLabel = when {
            hasHindi && hasMultiOrOther -> "Hindi / Multi"
            hasHindi -> "Hindi"
            langs.any { it.contains("multi", true) } -> "Multi-Audio"
            langs.distinctBy { it.lowercase(Locale.US) }.size > 1 -> "${langs.first()} / Multi"
            langs.isNotEmpty() -> langs.first()
            else -> "Original"
        }
        val distinctUrls = sources.map { it.url }.distinct().size
        val isBigBangMulti = sources.any { it.scraperName.equals("VidRift · BigBang", true) } && distinctUrls > 1
        val countPart = if (isBigBangMulti) " · $distinctUrls Sources" else ""
        return "$topQual · $langLabel$countPart"
    }

    private fun fetchBootSession(title: FrostTitle, forceFresh: Boolean = false): BootSession? {
        val key = titleKey(title)
        val now = System.currentTimeMillis()
        if (!forceFresh) {
            bootCache[key]?.takeIf { it.expiresAtMs > now }?.let { return it }
        }
        val lock = bootLocks.computeIfAbsent(key) { Any() }
        synchronized(lock) {
            val nowInside = System.currentTimeMillis()
            if (!forceFresh) {
                bootCache[key]?.takeIf { it.expiresAtMs > nowInside }?.let { return it }
            }
            for (origin in EMBED_ORIGINS) {
                val jar = MemoryCookieJar()
                val client = baseHttp.newBuilder().cookieJar(jar).build()
                val embedUrl = embedUrlFor(title, origin)
                val html = runCatching {
                    // Do NOT send `Referer: https://vidrift.net/` — Cloudflare WAF blocks spoofed same-site referers
                    // with HTTP 403, whereas standard cross-site iframe navigation succeeds with HTTP 200 over h2.
                    val embedReq = Request.Builder()
                        .url(embedUrl)
                        .header("User-Agent", UA)
                        .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                        .header("Sec-Fetch-Dest", "iframe")
                        .header("Sec-Fetch-Mode", "navigate")
                        .header("Sec-Fetch-Site", "cross-site")
                        .build()
                    client.newCall(embedReq).execute().use { resp ->
                        if (!resp.isSuccessful) "" else resp.body?.string().orEmpty()
                    }
                }.getOrDefault("")
                if (html.isBlank()) continue
                val meta = extractEmbedMeta(html) ?: continue
                val token = meta.optString("playbackToken", "").trim()
                val offSet = HashSet<String>()
                meta.optJSONArray("off")?.let { offArr ->
                    for (i in 0 until offArr.length()) {
                        val p = offArr.optString(i, "").trim().lowercase(Locale.US)
                        if (p.isNotBlank()) offSet += p
                    }
                }
                val session = BootSession(
                    siteOrigin = origin,
                    embedUrl = embedUrl,
                    meta = meta,
                    token = token,
                    offProviders = offSet,
                    client = client,
                    expiresAtMs = System.currentTimeMillis() + BOOT_CACHE_TTL_MS
                )
                bootCache[key] = session
                return session
            }
            return null
        }
    }

    fun isServerMarkedOffline(title: FrostTitle, providerId: String): Boolean {
        val id = providerId.trim().lowercase(Locale.US)
        val session = bootCache[titleKey(title)]?.takeIf { it.expiresAtMs > System.currentTimeMillis() } ?: return false
        if (id in session.offProviders) return true
        if (id == "rigel" && session.meta.has("rigel") && session.meta.optInt("rigel", 1) == 0) return true
        return false
    }

    /** Resolves one specific VidRift server (e.g. `bigbang`, `rigel`, `polaris`, `orion`, `titan`, `atlas`, `lyra`, `iarch`). */
    fun resolveServer(
        title: FrostTitle,
        providerId: String,
        preferHindi: Boolean = true,
        forceFresh: Boolean = false
    ): List<FrostSource> {
        val id = providerId.trim().lowercase(Locale.US)
        val cacheKey = "${titleKey(title)}:$id"
        val now = System.currentTimeMillis()
        if (!forceFresh) {
            serverSourceCache[cacheKey]?.takeIf { it.expiresAtMs > now && it.sources.isNotEmpty() }?.let { cached ->
                return orderServerSources(cached.sources, preferHindi)
            }
        }
        val session = fetchBootSession(title, forceFresh) ?: return emptyList()
        if (id in session.offProviders) return emptyList()

        val found = resolveFromSession(session, title, id)
        if (found.isNotEmpty()) {
            serverSourceCache[cacheKey] = CachedSources(System.currentTimeMillis() + SERVER_CACHE_TTL_MS, found)
        }
        return orderServerSources(found, preferHindi)
    }

    /** Resolves all active VidRift servers in bounded parallel for [title]. */
    fun resolve(title: FrostTitle, preferHindi: Boolean = true, forceFresh: Boolean = false): List<FrostSource> {
        val session = fetchBootSession(title, forceFresh) ?: return emptyList()
        val activeServers = SERVERS.filter { def ->
            def.id !in session.offProviders &&
                !(def.id == "rigel" && session.meta.has("rigel") && session.meta.optInt("rigel", 1) == 0) &&
                !(def.id == "polaris" && session.meta.has("nx") && session.meta.optInt("nx", 1) == 0)
        }
        if (activeServers.isEmpty()) return emptyList()

        val pool = Executors.newFixedThreadPool(activeServers.size.coerceAtMost(6)) { r ->
            Thread(r, "aktv-vidrift").apply { isDaemon = true }
        }
        val cs = ExecutorCompletionService<Pair<String, List<FrostSource>>>(pool)
        for (def in activeServers) {
            cs.submit(Callable {
                val cacheKey = "${titleKey(title)}:${def.id}"
                val now = System.currentTimeMillis()
                val cached = if (!forceFresh) {
                    serverSourceCache[cacheKey]?.takeIf { it.expiresAtMs > now && it.sources.isNotEmpty() }?.sources
                } else null
                val list = cached ?: resolveFromSession(session, title, def.id).also { resolved ->
                    if (resolved.isNotEmpty()) {
                        serverSourceCache[cacheKey] = CachedSources(System.currentTimeMillis() + SERVER_CACHE_TTL_MS, resolved)
                    }
                }
                def.id to list
            })
        }
        val out = ArrayList<FrostSource>()
        val deadlineMs = System.currentTimeMillis() + 5_500L
        var finished = 0
        try {
            while (finished < activeServers.size) {
                val remMs = deadlineMs - System.currentTimeMillis()
                if (remMs <= 0L) break
                val f = cs.poll(remMs, TimeUnit.MILLISECONDS) ?: break
                finished++
                val (_, list) = runCatching { f.get() }.getOrNull() ?: continue
                if (list.isNotEmpty()) out.addAll(list)
            }
        } catch (_: Exception) {
        } finally {
            pool.shutdownNow()
        }
        return orderServerSources(out.distinctBy { "${it.scraperName}|${it.url}" }, preferHindi)
    }

    private fun orderServerSources(sources: List<FrostSource>, preferHindi: Boolean): List<FrostSource> {
        if (sources.size <= 1) return sources
        return sources.sortedWith(
            compareByDescending<FrostSource> { src ->
                if (preferHindi) {
                    src.language.contains("hindi", true)
                } else {
                    src.language.contains("original", true) || src.language.contains("english", true)
                }
            }
                .thenByDescending { src -> src.language.contains("multi", true) }
                .thenByDescending { src -> resolutionRank(src.quality) }
                .thenBy { src ->
                    when {
                        src.quality.contains("Source 1", true) -> 0
                        src.quality.contains("Source 2", true) -> 1
                        src.quality.contains("Source 3", true) -> 2
                        else -> 0
                    }
                }
        )
    }

    private fun resolveFromSession(session: BootSession, title: FrostTitle, providerId: String): List<FrostSource> {
        val meta = session.meta
        val out = LinkedHashSet<FrostSource>()

        when (providerId) {
            "bigbang" -> {
                out += parseBigBangSources(meta, title, session.client, session.siteOrigin)
                if (out.isNotEmpty()) return out.toList()
            }
            "orion" -> {
                meta.optJSONArray("orionStreams")?.let { arr ->
                    parseStreamArray(arr, "Orion", "", title, out, session.client, session.siteOrigin)
                }
                if (out.isNotEmpty()) return out.toList()
            }
            "evion" -> {
                val u = normalizeSiteUrl(meta.optString("evionUrl", ""), session.siteOrigin)
                if (u.isNotBlank()) {
                    val info = inspectHlsMasterIfApplicable(u, session.client, session.siteOrigin)
                    out += toFrostSource(
                        url = u,
                        providerName = "Evion",
                        variantTag = "",
                        lang = info?.audioSummary.orEmpty().ifBlank { "Original" },
                        quality = info?.maxQuality.orEmpty().ifBlank { "1080p" },
                        title = title,
                        subs = emptyList(),
                        siteOrigin = session.siteOrigin
                    )
                    return out.toList()
                }
            }
            "vexon" -> {
                val u = normalizeSiteUrl(meta.optString("vexonUrl", ""), session.siteOrigin)
                if (u.isNotBlank()) {
                    val info = inspectHlsMasterIfApplicable(u, session.client, session.siteOrigin)
                    out += toFrostSource(
                        url = u,
                        providerName = "Vexon",
                        variantTag = "",
                        lang = info?.audioSummary.orEmpty().ifBlank { "Original" },
                        quality = info?.maxQuality.orEmpty().ifBlank { "1080p" },
                        title = title,
                        subs = emptyList(),
                        siteOrigin = session.siteOrigin
                    )
                    return out.toList()
                }
            }
        }

        if (session.token.isBlank()) return out.toList()
        if (providerId == "rigel" && meta.has("rigel") && meta.optInt("rigel", 1) == 0) return emptyList()
        if (providerId == "polaris" && meta.has("nx") && meta.optInt("nx", 1) == 0) return emptyList()

        val typePath = typePathFor(title)
        val encodedToken = URLEncoder.encode(session.token, "UTF-8")
        val apiUrl = "${session.siteOrigin}/api/source/$typePath?token=$encodedToken&provider=$providerId&parent=&nofallback=1"
        val req = Request.Builder()
            .url(apiUrl)
            .header("User-Agent", UA)
            .header("Accept", "*/*")
            .header("Referer", session.embedUrl)
            .header("Sec-Fetch-Dest", "empty")
            .header("Sec-Fetch-Mode", "cors")
            .header("Sec-Fetch-Site", "same-origin")
            .build()
        try {
            session.client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return out.toList()
                val body = resp.body?.string().orEmpty()
                if (!body.trimStart().startsWith("{")) return out.toList()
                val json = JSONObject(body)
                if (json.optBoolean("fellBack", false)) {
                    val actualProv = json.optString("provider", "").lowercase(Locale.US)
                    if (actualProv.isNotBlank() && actualProv != providerId) return out.toList()
                }
                val arr = json.optJSONArray("streams") ?: return out.toList()
                val resLabel = json.optInt("maxRes", 0).let { maxR ->
                    if (maxR > 0) classifyResolution(0, maxR).ifBlank { "${maxR}p" }
                    else normalizeQualityLabel(json.optString("quality", ""))
                }
                val topSubs = parseSubtitles(json.optJSONArray("subtitles"), session.siteOrigin)
                parseStreamArray(arr, prettyProvider(providerId), resLabel, title, out, session.client, session.siteOrigin, topSubs)
            }
        } catch (_: Exception) {
        }
        return out.toList()
    }

    internal fun parseBigBangSources(
        meta: JSONObject,
        title: FrostTitle,
        client: OkHttpClient = baseHttp,
        siteOrigin: String = SITE
    ): List<FrostSource> {
        val urls = listOf(
            normalizeSiteUrl(meta.optString("bigbangUrl", ""), siteOrigin),
            normalizeSiteUrl(meta.optString("bigbangFallback", ""), siteOrigin),
            normalizeSiteUrl(meta.optString("bigbangLast", ""), siteOrigin)
        ).filter { it.isNotBlank() }.distinct()
        if (urls.isEmpty()) return emptyList()

        val codecStr = meta.optString("bigbangCodec", "").lowercase(Locale.US)
        val hevc = when {
            codecStr.contains("hevc") || codecStr.contains("265") -> true
            codecStr.contains("264") || codecStr.contains("avc") -> false
            else -> null
        }
        val subs = parseSubtitles(meta.optJSONArray("bigbangSubtitles"), siteOrigin)
        val masterInfo = inspectHlsMasterIfApplicable(urls.first(), client, siteOrigin)
        val detectedQual = masterInfo?.maxQuality?.ifBlank { null } ?: "1080p"
        val metaLang = mapIsoLanguage(meta.optString("lang", ""))
        val detectedLang = masterInfo?.audioSummary?.ifBlank { null } ?: metaLang.ifBlank { "Multi-Audio" }

        return urls.mapIndexed { idx, u ->
            val srcTag = if (urls.size > 1) "Source ${idx + 1}" else ""
            toFrostSource(
                url = u,
                providerName = "BigBang",
                variantTag = srcTag,
                lang = detectedLang,
                quality = detectedQual,
                title = title,
                subs = subs,
                typeHint = "hls",
                hevcHint = hevc,
                siteOrigin = siteOrigin
            )
        }
    }

    private fun inspectHlsMasterIfApplicable(
        url: String,
        client: OkHttpClient,
        siteOrigin: String
    ): HlsMasterInfo? {
        val cleanPath = url.substringBefore('?').lowercase(Locale.US)
        if (!cleanPath.endsWith(".m3u8") && !url.contains("m3u8", true)) return null
        hlsMasterCache[url]?.let { return it }
        val info = runCatching {
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", UA)
                .header("Referer", "$siteOrigin/")
                .header("Origin", siteOrigin)
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val text = resp.body?.string().orEmpty()
                if (!text.contains("#EXTM3U", true)) return@use null
                parseHlsMasterInfo(text)
            }
        }.getOrNull() ?: return null
        hlsMasterCache[url] = info
        return info
    }

    internal fun parseHlsMasterInfo(manifest: String): HlsMasterInfo {
        var maxRank = 0
        var bestQual = ""
        val resRx = Regex("""RESOLUTION=(\d+)x(\d+)""", RegexOption.IGNORE_CASE)
        for (m in resRx.findAll(manifest)) {
            val w = m.groupValues[1].toIntOrNull() ?: 0
            val h = m.groupValues[2].toIntOrNull() ?: 0
            val q = classifyResolution(w, h)
            val r = resolutionRank(q)
            if (r > maxRank) {
                maxRank = r
                bestQual = q
            }
        }
        val audioNames = LinkedHashSet<String>()
        val audioLineRx = Regex("""#EXT-X-MEDIA:TYPE=AUDIO[^\r\n]*""", RegexOption.IGNORE_CASE)
        val nameAttrRx = Regex("""NAME="([^"]+)"""", RegexOption.IGNORE_CASE)
        val langAttrRx = Regex("""LANGUAGE="([^"]+)"""", RegexOption.IGNORE_CASE)
        for (lineMatch in audioLineRx.findAll(manifest)) {
            val line = lineMatch.value
            val rawName = nameAttrRx.find(line)?.groupValues?.getOrNull(1)?.trim().orEmpty()
            val rawLang = langAttrRx.find(line)?.groupValues?.getOrNull(1)?.trim().orEmpty()
            val mapped = extractLanguage(rawName).ifBlank { mapIsoLanguage(rawLang) }.ifBlank { rawName }
            if (mapped.isNotBlank()) audioNames += mapped
        }
        val hasHindi = audioNames.any { it.contains("hindi", true) }
        val audioSummary = when {
            hasHindi && audioNames.size > 1 -> "Hindi / Multi"
            hasHindi -> "Hindi"
            audioNames.size > 1 -> "${audioNames.first()} / Multi"
            audioNames.size == 1 -> audioNames.first()
            else -> ""
        }
        return HlsMasterInfo(maxQuality = bestQual, audioSummary = audioSummary)
    }

    internal fun extractEmbedMeta(html: String): JSONObject? {
        val marker = "embedMeta ="
        val idx = html.indexOf(marker)
        if (idx < 0) return null
        val start = html.indexOf('{', idx)
        if (start < 0) return null
        var depth = 0
        var inStr = false
        var esc = false
        for (i in start until minOf(html.length, start + 96_000)) {
            val ch = html[i]
            if (esc) {
                esc = false
                continue
            }
            if (ch == '\\' && inStr) {
                esc = true
                continue
            }
            if (ch == '"') {
                inStr = !inStr
                continue
            }
            if (!inStr) {
                if (ch == '{') depth++
                else if (ch == '}') {
                    depth--
                    if (depth == 0) {
                        return try {
                            JSONObject(html.substring(start, i + 1))
                        } catch (_: Exception) {
                            null
                        }
                    }
                }
            }
        }
        return null
    }

    private fun normalizeSiteUrl(raw: String, siteOrigin: String = SITE): String {
        val t = raw.trim()
        if (t.isBlank() || t.equals("null", true)) return ""
        return when {
            t.startsWith("http://", true) || t.startsWith("https://", true) -> t
            t.startsWith("/") -> "$siteOrigin$t"
            else -> ""
        }
    }

    internal fun parseStreamArray(
        arr: JSONArray,
        defaultProvider: String,
        defaultQuality: String,
        title: FrostTitle,
        out: MutableSet<FrostSource>,
        client: OkHttpClient = baseHttp,
        siteOrigin: String = SITE,
        sharedSubs: List<FrostSubtitle> = emptyList()
    ) {
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val prov = prettyProvider(obj.optString("provider", defaultProvider).ifBlank { defaultProvider })
            val rawName = obj.optString("name", "").trim()
            val strippedName = rawName
                .removePrefix("$prov · ")
                .removePrefix("${prov.lowercase(Locale.US)} · ")
                .trim()
            val lang = extractLanguage(strippedName).ifBlank {
                extractLanguage(obj.optString("language", "").ifBlank { obj.optString("lang", "") })
            }
            val typeStr = obj.optString("type", "").lowercase(Locale.US)
            var subs = parseSubtitles(obj.optJSONArray("subtitles"), siteOrigin)
            if (subs.isEmpty()) {
                val subListUrl = normalizeSiteUrl(obj.optString("subtitleListUrl", ""), siteOrigin)
                if (subListUrl.isNotBlank()) subs = fetchSubtitleList(subListUrl, client, siteOrigin)
            }
            if (subs.isEmpty()) subs = sharedSubs

            val rungs = obj.optJSONArray("rungs")
            if (rungs != null && rungs.length() > 0) {
                data class RungItem(val url: String, val quality: String, val rank: Int, val hevc: Boolean?)
                val rungItems = ArrayList<RungItem>()
                for (rIdx in 0 until rungs.length()) {
                    val rObj = rungs.optJSONObject(rIdx) ?: continue
                    val rUrl = normalizeSiteUrl(rObj.optString("url", ""), siteOrigin)
                    if (rUrl.isBlank()) continue
                    val w = rObj.optInt("width", 0)
                    val h = rObj.optInt("height", 0)
                    val q = classifyResolution(w, h).ifBlank { if (h > 0) "${h}p" else defaultQuality.ifBlank { "HD" } }
                    val rHevc = if (rObj.has("hevc")) rObj.optBoolean("hevc") else null
                    rungItems += RungItem(rUrl, q, resolutionRank(q), rHevc)
                }
                rungItems.sortByDescending { it.rank }
                if (rungItems.isNotEmpty()) {
                    for (rung in rungItems.distinctBy { it.url }) {
                        out += toFrostSource(
                            url = rung.url,
                            providerName = prov,
                            variantTag = "",
                            lang = lang.ifBlank { strippedName.ifBlank { "Original" } },
                            quality = rung.quality,
                            title = title,
                            subs = subs,
                            typeHint = typeStr.ifBlank { "mp4" },
                            hevcHint = rung.hevc,
                            siteOrigin = siteOrigin
                        )
                    }
                    continue
                }
            }

            val rawUrl = normalizeSiteUrl(obj.optString("url", ""), siteOrigin)
                .ifBlank { normalizeSiteUrl(obj.optString("proxyUrl", ""), siteOrigin) }
            if (rawUrl.isBlank()) continue

            var quality = normalizeQualityLabel(obj.optString("quality", "")).ifBlank {
                val w = obj.optInt("width", 0)
                val h = obj.optInt("height", 0).takeIf { it > 0 } ?: obj.optInt("res", 0)
                classifyResolution(w, h).ifBlank { if (h > 0) "${h}p" else defaultQuality }
            }
            var resolvedLang = lang
            val isHls = typeStr == "hls" || rawUrl.substringBefore('?').endsWith(".m3u8", true)
            if (isHls && (quality.isBlank() || quality.equals("HD", true) || quality.equals("Auto", true) || resolvedLang.isBlank())) {
                val info = inspectHlsMasterIfApplicable(rawUrl, client, siteOrigin)
                if (info != null) {
                    if (info.maxQuality.isNotBlank()) quality = info.maxQuality
                    if (resolvedLang.isBlank() && info.audioSummary.isNotBlank()) resolvedLang = info.audioSummary
                }
            }
            val variantTag = if (arr.length() > 1 && resolvedLang.isBlank() && strippedName.isNotBlank()) {
                strippedName
            } else ""
            out += toFrostSource(
                url = rawUrl,
                providerName = prov,
                variantTag = variantTag,
                lang = resolvedLang.ifBlank { strippedName.takeIf { it.isNotBlank() && arr.length() == 1 }.orEmpty().ifBlank { "Original" } },
                quality = quality.ifBlank { "1080p" },
                title = title,
                subs = subs,
                typeHint = typeStr,
                siteOrigin = siteOrigin
            )
        }
    }

    private fun normalizeQualityLabel(raw: String): String {
        val t = raw.trim()
        if (t.isBlank() || t.equals("null", true)) return ""
        return when {
            t.contains("2160") || t.equals("4k", true) || t.equals("uhd", true) -> "4K (2160p)"
            t.contains("1080") || t.equals("fhd", true) -> "1080p"
            t.contains("720") -> "720p"
            t.contains("480") -> "480p"
            t.contains("360") -> "360p"
            else -> t
        }
    }

    private fun fetchSubtitleList(url: String, client: OkHttpClient, siteOrigin: String): List<FrostSubtitle> = runCatching {
        client.newCall(
            Request.Builder().url(url).header("User-Agent", UA).header("Referer", "$siteOrigin/").build()
        ).execute().use { resp ->
            if (!resp.isSuccessful) return@use emptyList()
            val root = JSONObject(resp.body?.string().orEmpty())
            parseSubtitles(root.optJSONArray("tracks") ?: root.optJSONArray("subtitles"), siteOrigin)
        }
    }.getOrDefault(emptyList())

    private fun toFrostSource(
        url: String,
        providerName: String,
        variantTag: String,
        lang: String,
        quality: String,
        title: FrostTitle,
        subs: List<FrostSubtitle>,
        typeHint: String = "",
        hevcHint: Boolean? = null,
        siteOrigin: String = SITE
    ): FrostSource {
        val isHls = typeHint == "hls" || url.substringBefore('?').endsWith(".m3u8", true)
        val isMovieBox = VidLinkClient.isMovieBoxCdn(url)
        val fullQual = buildString {
            append(quality.ifBlank { if (isHls) "1080p" else "HD" })
            if (variantTag.isNotBlank() && !contains(variantTag, true)) {
                append(" · ").append(variantTag)
            }
        }
        // MovieBox CDN (`bcdnt.hakunaymatata.com` used by Rigel) returns HTTP 429 when sent an
        // `embed.vidrift.net` Referer, and serves HTTP 206 Partial Content with referer-less native requests.
        val reqHeaders = if (isMovieBox) {
            emptyMap()
        } else {
            mapOf("User-Agent" to UA, "Referer" to "$siteOrigin/", "Origin" to siteOrigin)
        }
        return FrostSource(
            provider = FrostProvider.OG,
            identity = "vidrift:${providerName.lowercase(Locale.US)}:${url.hashCode()}:${title.id}",
            url = url,
            format = if (isHls) VodFormat.HLS else VodFormat.MP4,
            quality = fullQual,
            language = lang.ifBlank { "Original" },
            hevc = hevcHint,
            headers = reqHeaders,
            subtitles = subs,
            credentialOrigin = if (isMovieBox) url else siteOrigin,
            scraperName = "VidRift · $providerName"
        )
    }

    private fun mapIsoLanguage(iso: String): String = when (iso.trim().lowercase(Locale.US).substringBefore('-')) {
        "hi", "hin" -> "Hindi"
        "en", "eng" -> "English"
        "ta", "tam" -> "Tamil"
        "te", "tel" -> "Telugu"
        "ml", "mal" -> "Malayalam"
        "kn", "kan" -> "Kannada"
        "bn", "ben" -> "Bengali"
        "ja", "jpn" -> "Japanese"
        "ko", "kor" -> "Korean"
        "es", "spa" -> "Spanish"
        "fr", "fra" -> "French"
        "de", "deu" -> "German"
        "ru", "rus" -> "Russian"
        else -> ""
    }

    internal fun extractLanguage(name: String): String {
        val lower = name.trim().lowercase(Locale.US)
        if (lower.isBlank()) return ""
        return when {
            "hindi" in lower -> "Hindi"
            "multi" in lower -> "Multi-Audio"
            "original" in lower -> "Original"
            "english" in lower -> "English"
            "tamil" in lower -> "Tamil"
            "telugu" in lower -> "Telugu"
            "malayalam" in lower -> "Malayalam"
            "kannada" in lower -> "Kannada"
            "bengali" in lower -> "Bengali"
            "japanese" in lower -> "Japanese"
            "korean" in lower -> "Korean"
            "spanish" in lower -> "Spanish"
            "french" in lower -> "French"
            "german" in lower -> "German"
            "russian" in lower -> "Russian"
            "italian" in lower -> "Italian"
            "portuguese" in lower -> "Portuguese"
            "dub" in lower -> "Dubbed"
            else -> ""
        }
    }

    private fun parseSubtitles(arr: JSONArray?, siteOrigin: String = SITE): List<FrostSubtitle> {
        if (arr == null || arr.length() == 0) return emptyList()
        data class RawSub(val url: String, val label: String, val lang: String, val mime: String, val priority: Int)
        val raw = ArrayList<RawSub>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val u = normalizeSiteUrl(o.optString("url", "").ifBlank { o.optString("file", "") }, siteOrigin)
            if (u.isBlank()) continue
            val label = o.optString("label", "").replace(Regex("""\s*·\s*BigBang\b""", RegexOption.IGNORE_CASE), "").trim()
                .ifBlank { o.optString("lang", "Subtitles") }
            val langCode = o.optString("lang", "").trim().ifBlank { label }
            val mime = if (u.substringBefore('?').endsWith(".srt", true)) "application/x-subrip" else "text/vtt"
            val prio = when {
                langCode.startsWith("en", true) || label.contains("english", true) -> 0
                langCode.startsWith("hi", true) || label.contains("hindi", true) -> 1
                else -> 2
            }
            raw += RawSub(u, label, langCode, mime, prio)
        }
        val chosen = raw.distinctBy { it.url }.sortedBy { it.priority }.take(8)
        return chosen.mapIndexed { idx, sub ->
            FrostSubtitle(
                url = sub.url,
                label = sub.label,
                language = sub.lang,
                mime = sub.mime,
                default = idx == 0 && sub.priority == 0
            )
        }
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
