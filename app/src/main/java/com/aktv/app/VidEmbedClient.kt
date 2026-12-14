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
 * Supports:
 * - Direct HLS/MP4 servers: `Citadel` (separate HLS URLs per language in `audioStreams` + `qualityVariants`
 *   + VTT subtitles), `MovieBox` / `Velvet`, `Knight`, `Prime`.
 * - `Toulouse` (`embed.vidrift.net/api/boot/...`) -> `Orion · Hindi`, `Orion · Original`, `Tamil`, `Telugu`, etc.
 * - `Lyon` (`vidlink.pro`) via `VidLinkClient`.
 * - All advertised VidEmbed servers (`Nantes`, `Montpellier`, `Bordeaux`, `Nice`, `Rennes`, `Paris`, `Lille`)
 *   with live server health & latency testing via `/api/stream/health/...`.
 */
internal object VidEmbedClient {
    const val SITE = "https://vidembed.sumanonline.com"
    const val VIDRIFT_ORIGIN = "https://embed.vidrift.net"
    private const val VIDRIFT_UA = "okhttp/4.12.0"
    private const val MAX_BYTES = 2 * 1024 * 1024

    internal data class ServerEntry(
        val id: String,
        val name: String,
        val protocol: String,
        val url: String,
        val resolvePath: String = "",
        val latencyMs: Int? = null,
        val reachable: Boolean? = null
    )

    internal data class HealthResult(
        val id: String,
        val reachable: Boolean,
        val latencyMs: Int?,
        val status: Int?,
        val playable: Boolean?
    )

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

        // Resolve Toulouse (embed.vidrift.net), Lyon (VidLink), and server health in parallel so down servers
        // are deprioritized and playback adapts automatically.
        val pool = Executors.newFixedThreadPool(3) { r -> Thread(r, "aktv-vidembed-sub").apply { isDaemon = true } }
        val toulouseFuture: Future<List<FrostSource>> = pool.submit(Callable {
            resolveToulouse(title, origin, client)
        })
        val lyonFuture: Future<List<FrostSource>> = pool.submit(Callable {
            runCatching {
                VidLinkClient.resolveDefault(title).map { s ->
                    FrostSource(
                        provider = FrostProvider.OG,
                        identity = s.identity,
                        url = s.url,
                        format = s.format,
                        quality = s.quality,
                        language = s.language,
                        hevc = s.hevc,
                        headers = s.headers,
                        subtitles = s.subtitles,
                        credentialOrigin = s.credentialOrigin,
                        scraperName = "VidEmbed · Lyon"
                    )
                }
            }.getOrDefault(emptyList())
        })
        val healthFuture: Future<Map<String, HealthResult>> = pool.submit(Callable {
            runCatching { fetchHealth(title, baseUrl, client) }.getOrDefault(emptyMap())
        })
        val directSources = parseResponse(body, baseUrl, client)
        val subDeadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(if (directSources.isNotEmpty()) 2_200L else 4_800L)
        fun <T> awaitSub(f: Future<T>, fallback: T, capMs: Long): T {
            val rem = minOf((subDeadlineNs - System.nanoTime()).coerceAtLeast(50_000_000L), TimeUnit.MILLISECONDS.toNanos(capMs))
            return try { f.get(rem, TimeUnit.NANOSECONDS) } catch (_: Exception) { f.cancel(true); fallback }
        }
        val toulouseSources = awaitSub(toulouseFuture, emptyList(), 4_500L)
        val lyonSources = awaitSub(lyonFuture, emptyList(), 3_500L)
        val healthMap = try {
            healthFuture.get(700L, TimeUnit.MILLISECONDS)
        } catch (_: Exception) {
            healthFuture.cancel(true)
            emptyMap()
        } finally {
            pool.shutdownNow()
        }
        val combined = sortWithHindiFirst(directSources + toulouseSources + lyonSources).distinctBy { it.url }
        if (healthMap.isEmpty()) return combined
        return combined.sortedBy { src ->
            val h = healthMap.entries.firstOrNull { (id, _) ->
                (id.contains("castle", true) && src.scraperName.contains("Citadel", true)) ||
                (id.contains("vidrift", true) && src.scraperName.contains("Toulouse", true)) ||
                (id.contains("moviebox", true) && (src.scraperName.contains("MovieBox", true) || src.scraperName.contains("Velvet", true) || src.scraperName.contains("Knight", true))) ||
                (id.contains("vidlink", true) && src.scraperName.contains("Lyon", true))
            }?.value
            when {
                h != null && (!h.reachable || h.playable == false) -> 1
                else -> 0
            }
        }
    }

    /** Returns the full server directory advertised by VidEmbed for this title (Citadel, MovieBox, Knight, Toulouse, Nantes, etc.). */
    fun fetchServerDirectory(
        title: FrostTitle,
        baseUrl: HttpUrl = SITE.toHttpUrl(),
        client: OkHttpClient = defaultClient
    ): List<ServerEntry> {
        val origin = ElfuraClient.originString(baseUrl)
        val path = if (title.isSeries) "/api/stream/tv/${title.id}/${title.season}/${title.episode}"
        else "/api/stream/movie/${title.id}"
        val req = Request.Builder()
            .url(baseUrl.newBuilder().encodedPath(path).query(null).build())
            .header("User-Agent", TgHttp.USER_AGENT)
            .header("Accept", "application/json")
            .header("Referer", "$origin/auto")
            .build()
        val body = try {
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return emptyList()
                resp.body?.byteStream()?.let { FrostProtocol.readBounded(it, MAX_BYTES).toString(Charsets.UTF_8) }.orEmpty()
            }
        } catch (_: Exception) {
            return emptyList()
        }
        val root = try { JSONObject(body) } catch (_: Exception) { return emptyList() }
        val arr = root.optJSONArray("sources") ?: return emptyList()
        val out = ArrayList<ServerEntry>(arr.length())
        for (i in 0 until minOf(arr.length(), 24)) {
            val item = arr.optJSONObject(i) ?: continue
            val id = item.optString("id").trim()
            val name = item.optString("label").ifBlank { item.optString("name") }.ifBlank { id }
            val type = item.optString("type").trim().uppercase(Locale.US).ifBlank { "HLS" }
            val url = item.optString("url").trim()
            val resolvePath = item.optString("resolvePath").trim()
            if (url.isNotBlank() || resolvePath.isNotBlank()) {
                out += ServerEntry(id = id, name = name, protocol = type, url = url, resolvePath = resolvePath)
            }
        }
        return out
    }

    /** Tests VidEmbed server health and latency via `/api/stream/health/...`. */
    fun fetchHealth(
        title: FrostTitle,
        baseUrl: HttpUrl = SITE.toHttpUrl(),
        client: OkHttpClient = defaultClient
    ): Map<String, HealthResult> {
        val origin = ElfuraClient.originString(baseUrl)
        val path = if (title.isSeries) "/api/stream/health/tv/${title.id}/${title.season}/${title.episode}"
        else "/api/stream/health/movie/${title.id}"
        val req = Request.Builder()
            .url(baseUrl.newBuilder().encodedPath(path).query(null).build())
            .header("User-Agent", TgHttp.USER_AGENT)
            .header("Accept", "application/json")
            .header("Referer", "$origin/auto")
            .build()
        val body = try {
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return emptyMap()
                resp.body?.byteStream()?.let { FrostProtocol.readBounded(it, MAX_BYTES).toString(Charsets.UTF_8) }.orEmpty()
            }
        } catch (_: Exception) {
            return emptyMap()
        }
        val root = try { JSONObject(body) } catch (_: Exception) { return emptyMap() }
        val arr = root.optJSONArray("results") ?: return emptyMap()
        val out = LinkedHashMap<String, HealthResult>()
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            val id = item.optString("id").trim()
            if (id.isEmpty()) continue
            out[id] = HealthResult(
                id = id,
                reachable = item.optBoolean("reachable", false),
                latencyMs = if (item.has("latencyMs") && !item.isNull("latencyMs")) item.optInt("latencyMs") else null,
                status = if (item.has("status") && !item.isNull("status")) item.optInt("status") else null,
                playable = if (item.has("playable") && !item.isNull("playable")) item.optBoolean("playable") else null
            )
        }
        return out
    }

    /** Crawls an on-demand embed server (Nantes, Montpellier, Bordeaux, Nice, Rennes, Paris, Lille) to native stream URLs. */
    fun resolveEmbedServer(entry: ServerEntry, title: FrostTitle): List<FrostSource> {
        if (entry.id.contains("castle", true) || entry.id.contains("moviebox", true) || entry.id.contains("x7q2", true)) {
            return resolve(title).filter { it.scraperName.contains(entry.name, true) }
        }
        if (entry.id.contains("vidrift", true)) return resolveToulouse(title)
        if (entry.id.contains("vidlink", true)) {
            return runCatching {
                VidLinkClient.resolveDefault(title).map { s ->
                    FrostSource(
                        provider = FrostProvider.OG,
                        identity = s.identity,
                        url = s.url,
                        format = s.format,
                        quality = s.quality,
                        language = s.language,
                        hevc = s.hevc,
                        headers = s.headers,
                        subtitles = s.subtitles,
                        credentialOrigin = s.credentialOrigin,
                        scraperName = "VidEmbed · ${entry.name}"
                    )
                }
            }.getOrDefault(emptyList())
        }
        if (entry.url.startsWith("https://", true)) {
            val hits = runCatching { PageCrawl.crawl(entry.url, "$SITE/", 7_000) }.getOrDefault(emptyList())
            return hits.mapIndexed { idx, hit ->
                FrostSource(
                    provider = FrostProvider.OG,
                    identity = digest("vidembed|crawl|${entry.id}|$idx|${hit.url}"),
                    url = hit.url,
                    format = hit.format,
                    quality = "",
                    language = "",
                    hevc = null,
                    headers = mapOf(
                        "User-Agent" to TgHttp.USER_AGENT,
                        "Referer" to hit.page,
                        "Origin" to (PageCrawl.origin(hit.page) ?: SITE)
                    ),
                    subtitles = emptyList(),
                    credentialOrigin = hit.url,
                    scraperName = "VidEmbed · ${entry.name}"
                )
            }
        }
        return emptyList()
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
            .header("User-Agent", VIDRIFT_UA)
            .header("Accept", "application/json")
            .header("Referer", "$origin$embedPath")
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
        val orionSources = parseToulouseBoot(body, vidriftBase, cookieHeader, client)
        val root = try { JSONObject(body) } catch (_: Exception) { null }
        val token = root?.optJSONObject("meta")?.optString("playbackToken").orEmpty()
        if (token.isBlank()) return orionSources

        val subProviders = listOf("vela" to "Vela", "titan" to "Titan", "atlas" to "Atlas", "lyra" to "Lyra", "evion" to "Evion")
        val subPool = Executors.newFixedThreadPool(5) { r -> Thread(r, "aktv-vidrift-sub").apply { isDaemon = true } }
        val subFutures = subProviders.map { (provId, provLabel) ->
            provLabel to subPool.submit(Callable {
                fetchToulouseSubProvider(title, token, provId, provLabel, vidriftBase, cookieHeader, client)
            })
        }
        val extra = ArrayList<FrostSource>()
        val deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(4_000L)
        for ((_, fut) in subFutures) {
            val rem = (deadlineNs - System.nanoTime()).coerceAtLeast(50_000_000L)
            try { extra += fut.get(rem, TimeUnit.NANOSECONDS) } catch (_: Exception) { fut.cancel(true) }
        }
        subPool.shutdownNow()
        return sortWithHindiFirst(orionSources + extra).distinctBy { it.url }
    }

    private fun fetchToulouseSubProvider(
        title: FrostTitle,
        token: String,
        providerId: String,
        providerLabel: String,
        vidriftBase: HttpUrl,
        cookieHeader: String,
        client: OkHttpClient
    ): List<FrostSource> {
        val origin = ElfuraClient.originString(vidriftBase)
        val sourcePath = if (title.isSeries) "/api/source/tv/${title.id}/${title.season}/${title.episode}"
        else "/api/source/movie/${title.id}"
        val url = vidriftBase.newBuilder()
            .encodedPath(sourcePath)
            .addQueryParameter("token", token)
            .addQueryParameter("provider", providerId)
            .build()
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", VIDRIFT_UA)
            .header("Accept", "application/json")
            .header("Referer", "$origin/")
            .apply { if (cookieHeader.isNotBlank()) header("Cookie", cookieHeader) }
            .build()
        val body = try {
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return emptyList()
                resp.body?.byteStream()?.let { FrostProtocol.readBounded(it, MAX_BYTES).toString(Charsets.UTF_8) }.orEmpty()
            }
        } catch (_: Exception) { return emptyList() }
        val root = try { JSONObject(body) } catch (_: Exception) { return emptyList() }
        val streams = root.optJSONArray("streams") ?: return emptyList()
        val subs = parseSubtitles(root.optJSONArray("subtitles"), origin)
        val headers = buildMap {
            put("User-Agent", VIDRIFT_UA)
            put("Referer", "$origin/")
            if (cookieHeader.isNotBlank()) put("Cookie", cookieHeader)
        }
        val out = ArrayList<FrostSource>(streams.length())
        for (i in 0 until minOf(streams.length(), 8)) {
            val item = streams.optJSONObject(i) ?: continue
            val rawUrl = item.optString("url").trim().ifBlank { item.optString("proxyUrl").trim() }
            if (rawUrl.isBlank()) continue
            val fullUrl = when {
                rawUrl.startsWith("https://", true) || rawUrl.startsWith("http://", true) -> rawUrl
                rawUrl.startsWith("/") -> "$origin$rawUrl"
                else -> "$origin/$rawUrl"
            }
            val name = item.optString("name").ifBlank { item.optString("label") }.trim()
            val lang = if (name.contains("Hindi", true)) "Hindi" else ""
            val format = if (item.optString("type").equals("mp4", true)) VodFormat.MP4 else VodFormat.HLS
            out += FrostSource(
                provider = FrostProvider.OG,
                identity = digest("vidrift|$providerId|$i|$fullUrl"),
                url = fullUrl,
                format = format,
                quality = "",
                language = lang,
                hevc = null,
                headers = headers,
                subtitles = subs,
                credentialOrigin = origin,
                scraperName = "VidEmbed · Toulouse ($providerLabel)"
            )
        }
        return out
    }

    internal fun parseToulouseBoot(
        body: String,
        vidriftBase: HttpUrl = VIDRIFT_ORIGIN.toHttpUrl(),
        cookieHeader: String = "",
        client: OkHttpClient? = null
    ): List<FrostSource> {
        if (body.isBlank()) return emptyList()
        val root = try { JSONObject(body) } catch (_: Exception) { return emptyList() }
        val meta = root.optJSONObject("meta") ?: return emptyList()
        val streams = meta.optJSONArray("orionStreams") ?: return emptyList()
        val origin = ElfuraClient.originString(vidriftBase)
        val headers = buildMap {
            put("User-Agent", VIDRIFT_UA)
            put("Referer", "$origin/")
            if (cookieHeader.isNotBlank()) put("Cookie", cookieHeader)
        }
        var sharedSubs: List<FrostSubtitle> = emptyList()
        val firstSubListUrl = (0 until streams.length()).firstNotNullOfOrNull { idx ->
            streams.optJSONObject(idx)?.optString("subtitleListUrl")?.trim()?.takeIf { it.isNotBlank() }
        }
        if (firstSubListUrl != null && client != null) {
            val fullSubUrl = if (firstSubListUrl.startsWith("http")) firstSubListUrl else "$origin$firstSubListUrl"
            val subReq = Request.Builder().url(fullSubUrl).header("User-Agent", VIDRIFT_UA)
                .header("Referer", "$origin/")
                .apply { if (cookieHeader.isNotBlank()) header("Cookie", cookieHeader) }.build()
            val subJson = runCatching {
                client.newCall(subReq).execute().use { r ->
                    if (r.isSuccessful) r.body?.byteStream()?.let { FrostProtocol.readBounded(it, MAX_BYTES).toString(Charsets.UTF_8) } else null
                }
            }.getOrNull()
            if (!subJson.isNullOrBlank()) {
                runCatching { JSONObject(subJson).optJSONArray("tracks") }.getOrNull()?.let {
                    sharedSubs = parseSubtitles(it, origin)
                }
            }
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
                subtitles = sharedSubs,
                credentialOrigin = origin,
                scraperName = "VidEmbed · Toulouse (Orion)"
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

            // Citadel exposes either distinct per-language URLs in audioStreams (emit each) or a single
            // muxed URL shared across all languages (emit once as Multi-Audio so internal tracks work).
            if (audioStreams != null && audioStreams.length() > 0) {
                val distinctAudioUrls = LinkedHashMap<String, MutableList<String>>()
                for (aIdx in 0 until minOf(audioStreams.length(), 12)) {
                    val aObj = audioStreams.optJSONObject(aIdx) ?: continue
                    val aUrl = aObj.optString("url").trim()
                    if (!aUrl.startsWith("https://", true) && !aUrl.startsWith("http://", true)) continue
                    val langLabel = normalizeAudioName(aObj.optString("label"), aObj.optString("lang"))
                    distinctAudioUrls.getOrPut(aUrl) { ArrayList() }.apply {
                        if (langLabel.isNotBlank() && langLabel !in this) add(langLabel)
                    }
                }
                for ((aUrl, langs) in distinctAudioUrls) {
                    val langLabel = when {
                        langs.size > 1 -> "Multi-Audio (${langs.take(3).joinToString("/")})"
                        langs.size == 1 -> langs.first()
                        else -> ""
                    }
                    if (seenUrls.add(aUrl)) {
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

            if (seenUrls.add(streamUrl)) {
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
                s.scraperName.contains("Lyon", true) -> 5
                s.scraperName.contains("Velvet", true) || s.scraperName.contains("MovieBox", true) -> 6
                else -> 7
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

    private fun parseSubtitles(arr: JSONArray?, baseOrigin: String = SITE): List<FrostSubtitle> {
        if (arr == null || arr.length() == 0) return emptyList()
        val out = ArrayList<FrostSubtitle>(minOf(arr.length(), 16))
        for (i in 0 until minOf(arr.length(), 16)) {
            val obj = arr.optJSONObject(i) ?: continue
            val rawUrl = obj.optString("url").trim()
            val url = when {
                rawUrl.startsWith("https://", true) || rawUrl.startsWith("http://", true) -> rawUrl
                rawUrl.startsWith("/") -> "$baseOrigin$rawUrl"
                else -> ""
            }
            if (url.isEmpty()) continue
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
