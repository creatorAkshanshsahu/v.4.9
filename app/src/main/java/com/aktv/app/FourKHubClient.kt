package com.aktv.app

import android.util.Base64
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorCompletionService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject

/**
 * Direct extractor for **4k-Hub** (`https://4khdhub.fans` / `4khdhub.lol` / `4khdhub.dad`).
 *
 * Extracts movie & series pages directly without relying on third-party aggregator proxies,
 * decodes `greenmotors.(club|cc)` redirect tokens locally in memory, and resolves
 * `hubcloud.mov` / `hubdrive` -> `gamerxyt.com/hubcloud.php` mirrors (FSL R2, PixelServer,
 * Workers) in bounded parallel while filtering dead/expired Cloudflare R2 buckets.
 */
internal object FourKHubClient {

    val DOMAINS = listOf("https://4khdhub.fans", "https://4khdhub.lol", "https://4khdhub.dad")
    private const val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    private const val CACHE_TTL_MS = 12 * 60_000L

    // Known suspended/NotEntitled Cloudflare R2 buckets observed on older HubCloud mirrors.
    private val DEAD_R2_PREFIXES = listOf("e3e6566c13b3d740733c1c229e6b3683.r2.cloudflarestorage.com")

    data class HubCatalogItem(
        val id: String,
        val qualityLabel: String,
        val sizeLabel: String,
        val sizeGb: Double,
        val resolutionRank: Int,
        val language: String,
        val hevc: Boolean,
        val linkUrl: String,
        val referer: String
    ) {
        val displayTitle: String
            get() = buildString {
                append(qualityLabel.ifBlank { "4K" })
                if (sizeLabel.isNotBlank()) append(" · ").append(sizeLabel)
                if (language.isNotBlank()) append(" · ").append(language)
            }
    }

    private data class CacheEntry(val untilMs: Long, val items: List<HubCatalogItem>)
    private data class SourceCacheEntry(val untilMs: Long, val sources: List<FrostSource>)

    private val catalogCache = ConcurrentHashMap<String, CacheEntry>()
    private val itemSourceCache = ConcurrentHashMap<String, SourceCacheEntry>()

    private val http = OkHttpClient.Builder()
        .dns(CatalogDns(fallbackDns = GoogleDohDns()))
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .callTimeout(11, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    private fun keyOf(title: FrostTitle) =
        "${title.type}:${title.id}:${title.season.coerceAtLeast(1)}:${title.episode.coerceAtLeast(1)}"

    fun cachedCatalog(title: FrostTitle): List<HubCatalogItem> {
        val now = System.currentTimeMillis()
        return catalogCache[keyOf(title)]?.takeIf { it.untilMs > now }?.items.orEmpty()
    }

    /** Decodes `s('o', '<token>')` payload from `greenmotors.(club|cc)` HTML locally in 0 ms. */
    fun decodeGreenMotorsToken(token: String): String? = runCatching {
        val b1 = String(Base64.decode(token.trim(), Base64.DEFAULT), Charsets.UTF_8)
        val b2 = String(Base64.decode(b1.trim(), Base64.DEFAULT), Charsets.UTF_8)
        val unrot = rot13(b2)
        val jsonStr = String(Base64.decode(unrot.trim(), Base64.DEFAULT), Charsets.UTF_8)
        val encodedDest = JSONObject(jsonStr).optString("o").trim()
        if (encodedDest.isBlank()) return@runCatching null
        val dest = String(Base64.decode(encodedDest, Base64.DEFAULT), Charsets.UTF_8).trim()
        dest.takeIf { it.startsWith("http", ignoreCase = true) }
    }.getOrNull()

    private fun rot13(s: String): String = buildString(s.length) {
        for (c in s) {
            append(
                when (c) {
                    in 'a'..'z' -> ('a' + (c - 'a' + 13) % 26)
                    in 'A'..'Z' -> ('A' + (c - 'A' + 13) % 26)
                    else -> c
                }
            )
        }
    }

    private fun fetchHtml(url: String, referer: String? = null): Pair<String, String>? = runCatching {
        val req = Request.Builder().url(url).header("User-Agent", UA).apply {
            if (!referer.isNullOrBlank()) header("Referer", referer)
        }.build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return@use null
            val body = resp.body?.string().orEmpty()
            if (body.isBlank() || body.contains("Just a moment...", true)) return@use null
            resp.request.url.toString() to body
        }
    }.getOrNull()

    private fun normalizeTitle(raw: String): String =
        raw.lowercase(Locale.ROOT)
            .replace(Regex("""\[[^\]]*]|\([^)]*\)"""), " ")
            .replace(Regex("""[^a-z0-9]+"""), " ")
            .trim()

    fun fetchCatalog(title: FrostTitle): List<HubCatalogItem> {
        val cacheKey = keyOf(title)
        val now = System.currentTimeMillis()
        catalogCache[cacheKey]?.takeIf { it.untilMs > now && it.items.isNotEmpty() }?.let { return it.items }

        val meta = TmdbMeta.cached(title) ?: TmdbMeta.lookup(title) ?: return emptyList()
        val rawName = meta.name.ifBlank { return emptyList() }
        val encodedQ = URLEncoder.encode(rawName, "UTF-8")

        var detailResult: Pair<String, String>? = null
        val targetNorm = normalizeTitle(rawName)
        val cardRx = Regex(
            """href=["']((?:https?://[^/"']+)?/[^"']+-(?:movie|series)-\d+/?)["'][^>]*aria-label=["']([^"']+?)["']""",
            RegexOption.IGNORE_CASE
        )

        for (domain in DOMAINS) {
            val (searchUrl, searchHtml) = fetchHtml("$domain/?s=$encodedQ", "$domain/") ?: continue
            val origin = searchUrl.substringBefore("/", searchUrl).let {
                val u = okhttp3.HttpUrl.Builder()
                runCatching {
                    val parsed = okhttp3.HttpUrl.Companion.run { searchUrl }
                    parsed.substring(0, parsed.indexOf('/', 8).takeIf { i -> i > 0 } ?: parsed.length)
                }.getOrDefault(domain)
            }
            val candidates = cardRx.findAll(searchHtml).map { m ->
                val rawHref = m.groupValues[1]
                val label = m.groupValues[2].removeSuffix("details").trim()
                val fullUrl = if (rawHref.startsWith("http")) rawHref else origin + (if (rawHref.startsWith("/")) "" else "/") + rawHref
                val start = m.range.first
                val snippet = searchHtml.substring(start, minOf(searchHtml.length, start + 650))
                Triple(fullUrl, label, snippet)
            }.toList()
            if (candidates.isEmpty()) continue

            val wantsSeries = title.isSeries
            val picked = candidates.maxByOrNull { (url, label, snippet) ->
                var score = 0
                val isSeriesUrl = url.contains("-series-", true)
                if (isSeriesUrl == wantsSeries) score += 50
                val normLbl = normalizeTitle(label)
                if (normLbl == targetNorm) score += 100
                else if (normLbl.contains(targetNorm) || targetNorm.contains(normLbl)) score += 60
                if (meta.year.isNotBlank() && snippet.contains(meta.year)) score += 25
                score
            } ?: continue

            detailResult = fetchHtml(picked.first, searchUrl)
            if (detailResult != null) break
        }

        val (pageUrl, detailHtml) = detailResult ?: return emptyList()
        val parsedItems = parseCatalogItems(detailHtml, pageUrl, title)
        if (parsedItems.isNotEmpty()) {
            catalogCache[cacheKey] = CacheEntry(System.currentTimeMillis() + CACHE_TTL_MS, parsedItems)
        }
        return parsedItems
    }

    internal fun parseCatalogItems(html: String, pageUrl: String, title: FrostTitle): List<HubCatalogItem> {
        val linkRx = Regex(
            """href=["'](https?://[^"']*(?:greenmotors\.(?:club|cc)|hubcloud\.[a-z]+|hubdrive\.[a-z]+)[^"']*)["']""",
            RegexOption.IGNORE_CASE
        )
        val badgeRx = Regex("""<span[^>]+class=["'][^"']*badge[^"']*["'][^>]*>([^<]+)</span>""", RegexOption.IGNORE_CASE)
        val sizeRx = Regex("""(\d+(?:\.\d+)?)\s*(GB|MB)""", RegexOption.IGNORE_CASE)
        val out = ArrayList<HubCatalogItem>()
        val seenUrls = HashSet<String>()
        val matches = linkRx.findAll(html).toList()
        val epNeedles = if (title.isSeries) {
            val sPad = title.season.coerceAtLeast(1).toString().padStart(2, '0')
            val ePad = title.episode.coerceAtLeast(1).toString().padStart(2, '0')
            listOf("s${sPad}e${ePad}", "episode ${title.episode}", "episode $ePad", "e$ePad")
        } else emptyList()

        for ((idx, m) in matches.withIndex()) {
            val url = m.groupValues[1].trim()
            if (!seenUrls.add(url)) continue
            val blockStart = maxOf(0, m.range.first - 1200)
            val contextBefore = html.substring(blockStart, m.range.first)
            if (title.isSeries) {
                val cleanCtx = contextBefore.lowercase(Locale.ROOT)
                // If explicit Episode marker appears near the link, keep matching episodes (season packs remain as fallback).
                val hasAnyEp = Regex("""episode\s*\d+|s\d{1,2}e\d{1,2}""", RegexOption.IGNORE_CASE).containsMatchIn(cleanCtx)
                if (hasAnyEp && epNeedles.none { it in cleanCtx }) continue
            }
            val cleanedComments = contextBefore
                .replace(Regex("""<!--\s*span\b""", RegexOption.IGNORE_CASE), "<span")
                .replace(Regex("""</span\s*-->""", RegexOption.IGNORE_CASE), "</span>")
            val badges = badgeRx.findAll(cleanedComments).map {
                it.groupValues[1].replace(Regex("""\s+"""), " ").trim()
            }.filter { it.isNotBlank() && !it.contains("4khdhub", true) }.toList()

            val combined = badges.joinToString(" · ")
            var sizeLabel = ""
            var sizeGb = 0.0
            for (b in badges) {
                val sm = sizeRx.find(b)
                if (sm != null) {
                    sizeLabel = "${sm.groupValues[1]} ${sm.groupValues[2].uppercase(Locale.US)}"
                    val num = sm.groupValues[1].toDoubleOrNull() ?: 0.0
                    sizeGb = if (sm.groupValues[2].equals("MB", true)) num / 1024.0 else num
                }
            }
            val resRank = when {
                combined.contains("2160") || combined.contains("4K", true) -> 2160
                combined.contains("1080") -> 1080
                combined.contains("720") -> 720
                else -> 1080
            }
            val lang = buildString {
                val hasHi = combined.contains("hindi", true)
                val hasEn = combined.contains("english", true)
                when {
                    hasHi && (combined.contains("tamil", true) || combined.contains("telugu", true) || hasEn) -> append("Hindi / Multi")
                    hasHi -> append("Hindi")
                    hasEn -> append("English")
                    else -> append("Multi-Lang")
                }
            }
            val hevc = combined.contains("hevc", true) || combined.contains("h.265", true) || combined.contains("x265", true)
            val tagParts = badges.filter {
                sizeRx.find(it) == null &&
                    !it.contains("hindi", true) &&
                    !it.contains("english", true) &&
                    !it.contains("tamil", true) &&
                    !it.contains("telugu", true)
            }.take(3)
            val qLabel = (listOf(if (resRank >= 2160) "4K (2160p)" else "${resRank}p") + tagParts)
                .distinct().joinToString(" · ")

            out += HubCatalogItem(
                id = "4khub_${idx}_${url.hashCode()}",
                qualityLabel = qLabel,
                sizeLabel = sizeLabel,
                sizeGb = sizeGb,
                resolutionRank = resRank,
                language = lang,
                hevc = hevc,
                linkUrl = url,
                referer = pageUrl
            )
        }
        return out
            .distinctBy { "${it.resolutionRank}|${it.sizeLabel}|${it.linkUrl}" }
            .sortedWith(
                compareByDescending<HubCatalogItem> { if (it.resolutionRank >= 2160) 1 else 0 }
                    .thenBy {
                        // Place practical 4K streaming sizes (12-48 GB) before huge 75-90 GB remuxes on auto sort.
                        when {
                            it.sizeGb in 8.0..48.0 -> 0
                            it.sizeGb > 48.0 -> 1
                            else -> 2
                        }
                    }
                    .thenBy { it.sizeGb }
            )
    }

    fun resolveItem(item: HubCatalogItem): List<FrostSource> {
        val now = System.currentTimeMillis()
        itemSourceCache[item.linkUrl]?.takeIf { it.untilMs > now && it.sources.isNotEmpty() }?.let { return it.sources }

        var targetUrl = item.linkUrl
        var ref = item.referer
        // Step 1: decode greenmotors.(club|cc) locally with no wait timer.
        if (targetUrl.contains("greenmotors.", true)) {
            val (_, gmHtml) = fetchHtml(targetUrl, ref) ?: return emptyList()
            val tok = Regex("""s\s*\(\s*['"]o['"]\s*,\s*['"]([^'"]+)['"]""").find(gmHtml)?.groupValues?.getOrNull(1)
                ?: return emptyList()
            targetUrl = decodeGreenMotorsToken(tok) ?: return emptyList()
            ref = item.linkUrl
        }

        // Step 2: follow HubCloud / HubDrive -> gamerxyt.com/hubcloud.php -> direct R2 / Pixel / Workers mirrors.
        val urls = LinkedHashSet<String>()
        var current = targetUrl
        var curRef = ref
        for (hop in 0 until 3) {
            val (finalUrl, html) = fetchHtml(current, curRef) ?: break
            val gamer = Regex("""https?://[^\s"'<>\\]*gamerxyt\.com/hubcloud\.php[^\s"'<>\\]*""", RegexOption.IGNORE_CASE)
                .find(html)?.value?.replace("&amp;", "&")
            if (gamer != null && !gamer.equals(current, true)) {
                curRef = finalUrl
                current = gamer
                continue
            }
            val directMatches = Regex(
                """https?://[^\s"'<>\\]*(?:r2\.cloudflarestorage\.com|pixeldrain\.dev/api/file|fsl|workers\.dev)[^\s"'<>\\]*""",
                RegexOption.IGNORE_CASE
            ).findAll(html).map { it.value.replace("&amp;", "&").replace("\\/", "/") }.toList()

            for (cand in directMatches) {
                val lower = cand.lowercase(Locale.ROOT)
                if (DEAD_R2_PREFIXES.any { lower.contains(it) }) continue
                if (lower.endsWith(".js") || lower.endsWith(".css") || lower.endsWith(".png")) continue
                if (lower.contains("hbplay.pages.dev")) continue
                urls += cand
            }
            if (urls.isNotEmpty()) break
            val nextHop = Regex(
                """https?://[^\s"'<>\\]*(?:hubcloud\.[a-z]+/drive/|hubdrive\.[a-z]+/file/)[^\s"'<>\\]*""",
                RegexOption.IGNORE_CASE
            ).find(html)?.value?.replace("&amp;", "&") ?: break
            if (nextHop == current) break
            curRef = finalUrl
            current = nextHop
        }

        val qualText = buildString {
            append(item.qualityLabel)
            if (item.sizeLabel.isNotBlank()) append(" · ").append(item.sizeLabel)
            append(" · MKV")
        }
        val orderedUrls = urls.sortedBy { u ->
            val l = u.lowercase(Locale.ROOT)
            when {
                l.contains("pixeldrain.dev") -> 0
                l.contains("r2.cloudflarestorage.com") -> 1
                l.contains("workers.dev") -> 2
                else -> 3
            }
        }
        val out = orderedUrls.mapIndexed { idx, u ->
            val mirrorTag = when {
                u.contains("pixeldrain", true) -> "Pixel"
                u.contains("r2.cloudflarestorage.com", true) -> "FSL R2"
                else -> "Mirror ${idx + 1}"
            }
            FrostSource(
                provider = FrostProvider.OG,
                identity = "${item.id}_m${idx}_${u.hashCode()}",
                url = u,
                format = VodFormat.MP4,
                quality = "$qualText · $mirrorTag",
                language = item.language,
                hevc = item.hevc,
                headers = mapOf("User-Agent" to UA),
                subtitles = emptyList(),
                credentialOrigin = item.referer,
                scraperName = "4k-Hub"
            )
        }
        if (out.isNotEmpty()) {
            itemSourceCache[item.linkUrl] = SourceCacheEntry(System.currentTimeMillis() + CACHE_TTL_MS, out)
        }
        return out
    }

    fun resolve(title: FrostTitle, preferHindi: Boolean = true): List<FrostSource> {
        val catalog = fetchCatalog(title)
        if (catalog.isEmpty()) return emptyList()
        // Pick up to 4 practical items across 1080p and 4K (skip bloating startup with 80+ GB remuxes first).
        val topPicks = catalog
            .filter { it.sizeGb <= 48.0 || catalog.none { c -> c.sizeGb <= 48.0 } }
            .distinctBy { "${it.resolutionRank}|${it.sizeLabel}" }
            .take(4)
            .ifEmpty { catalog.take(3) }

        val pool = Executors.newFixedThreadPool(topPicks.size.coerceAtMost(4)) { r ->
            Thread(r, "aktv-4khub").apply { isDaemon = true }
        }
        val out = ArrayList<FrostSource>()
        try {
            val cs = ExecutorCompletionService<List<FrostSource>>(pool)
            for (item in topPicks) cs.submit(Callable { resolveItem(item) })
            val deadline = System.currentTimeMillis() + 5_000L
            for (i in topPicks.indices) {
                val remain = (deadline - System.currentTimeMillis()).coerceAtLeast(50L)
                val f = cs.poll(remain, TimeUnit.MILLISECONDS) ?: break
                out += runCatching { f.get() }.getOrDefault(emptyList())
            }
        } catch (_: Throwable) {
        } finally {
            pool.shutdownNow()
        }
        return out.sortedWith(
            compareByDescending<FrostSource> {
                if (preferHindi) it.language.contains("hindi", true) || it.language.contains("multi", true)
                else it.language.contains("english", true) || it.language.contains("multi", true)
            }
                .thenBy { if (it.quality.contains("1080")) 0 else 1 }
                .thenByDescending { if (it.quality.contains("4K") || it.quality.contains("2160")) 1 else 0 }
        )
    }
}
