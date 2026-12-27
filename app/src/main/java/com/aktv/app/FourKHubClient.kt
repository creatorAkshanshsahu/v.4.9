package com.aktv.app

import android.util.Base64
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.nio.ByteOrder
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
 * deduplicates sibling `HubCloud` + `HubDrive` buttons on the same release card, decodes
 * `greenmotors.(club|cc)` redirect tokens locally in memory, and resolves `hubcloud.mov` /
 * `hubdrive` -> `gamerxyt.com/hubcloud.php` mirrors — including **TBOX CloudServer**
 * (`/drive/zd/<token>` raw & stored-deflate `.mkv.zip` streams) alongside FSL R2, PixelServer,
 * and Cloudflare Workers — with true magic-byte container detection (`MKV` vs `MP4`).
 */
internal object FourKHubClient {

    val DOMAINS = listOf("https://4khdhub.fans", "https://4khdhub.lol", "https://4khdhub.dad")
    private const val UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    private const val CACHE_TTL_MS = 12 * 60_000L

    // Known suspended/NotEntitled Cloudflare R2 buckets observed on older HubCloud mirrors.
    internal val DEAD_R2_PREFIXES = listOf("e3e6566c13b3d740733c1c229e6b3683.r2.cloudflarestorage.com")

    /** Detects expired CloudFront (`Expires=`) or AWS SigV4 / Cloudflare R2 (`X-Amz-Date` + `X-Amz-Expires`) URLs. */
    internal fun isExpiredSignedUrl(rawUrl: String, nowEpochSec: Long = System.currentTimeMillis() / 1000L): Boolean {
        val cleanUrl = rawUrl.substringBefore('#')
        val lower = cleanUrl.lowercase(Locale.ROOT)
        if (DEAD_R2_PREFIXES.any { lower.contains(it) }) return true
        if (Regex("""//pixel\.[^/]*workers\.dev""").containsMatchIn(lower)) return true

        Regex("""[?&]expires=(\d{9,11})\b""", RegexOption.IGNORE_CASE).find(cleanUrl)?.groupValues?.getOrNull(1)?.toLongOrNull()?.let { exp ->
            if (exp in 1_600_000_000L..4_000_000_000L && exp + 30L < nowEpochSec) return true
        }
        val amzDate = Regex("""[?&]X-Amz-Date=(\d{8}T\d{6}Z)""", RegexOption.IGNORE_CASE).find(cleanUrl)?.groupValues?.getOrNull(1)
        val amzExp = Regex("""[?&]X-Amz-Expires=(\d+)""", RegexOption.IGNORE_CASE).find(cleanUrl)?.groupValues?.getOrNull(1)?.toLongOrNull()
        if (amzDate != null && amzExp != null) {
            val issuedSec = runCatching {
                val sdf = java.text.SimpleDateFormat("yyyyMMdd'T'HHmmss'Z'", Locale.US).apply {
                    timeZone = java.util.TimeZone.getTimeZone("UTC")
                }
                (sdf.parse(amzDate)?.time ?: 0L) / 1000L
            }.getOrDefault(0L)
            if (issuedSec > 1_600_000_000L && issuedSec + amzExp + 30L < nowEpochSec) return true
        }
        return false
    }

    data class HubCatalogItem(
        val id: String,
        val qualityLabel: String,
        val sizeLabel: String,
        val sizeGb: Double,
        val resolutionRank: Int,
        val language: String,
        val hevc: Boolean,
        val linkUrl: String,
        val referer: String,
        val backupLinkUrl: String = ""
    ) {
        val displayTitle: String
            get() = buildString {
                append(qualityLabel.ifBlank { "4K" })
                if (sizeLabel.isNotBlank()) append(" · ").append(sizeLabel)
                if (language.isNotBlank()) append(" · ").append(language)
            }
    }

    internal data class ProbedMirror(
        val url: String,
        val container: String, // "MKV" or "MP4"
        val isTbox: Boolean
    )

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

    internal fun sanitizeMirrorUrl(raw: String): String =
        raw.trim()
            .replace("&amp;", "&")
            .replace("\\/", "/")
            .replace(" ", "%20")
            .replace("[", "%5B")
            .replace("]", "%5D")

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
            val origin = runCatching {
                searchUrl.substring(0, searchUrl.indexOf('/', 8).takeIf { i -> i > 0 } ?: searchUrl.length)
            }.getOrDefault(domain)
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
            val targetTokens = targetNorm.split(' ').filter { it.isNotBlank() }
            val targetYearInt = meta.year.toIntOrNull()
            val yearRx = Regex("""\b(19[5-9]\d|20[0-3]\d)\b""")
            val scored = candidates.map { cand ->
                val (url, label, snippet) = cand
                var score = 0
                val isSeriesUrl = url.contains("-series-", true)
                if (isSeriesUrl == wantsSeries) score += 40
                val normLbl = normalizeTitle(label)
                val lblTokens = normLbl.split(' ').filter { it.isNotBlank() }.toSet()
                if (normLbl == targetNorm) {
                    score += 100
                } else if (targetTokens.isNotEmpty() && targetTokens.all { it in lblTokens }) {
                    score += 70
                }
                if (meta.year.isNotBlank() && snippet.contains(meta.year)) {
                    score += 25
                } else if (targetYearInt != null) {
                    val foundYear = yearRx.find(snippet)?.groupValues?.get(1)?.toIntOrNull()
                    if (foundYear != null && kotlin.math.abs(foundYear - targetYearInt) > 1) score -= 80
                }
                score to cand
            }
            val best = scored.maxByOrNull { it.first }
            if (best == null || best.first < 110) continue
            val picked = best.second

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
        val rawParsed = ArrayList<HubCatalogItem>()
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
            val blockStart = maxOf(0, m.range.first - 1400)
            val contextBefore = html.substring(blockStart, m.range.first)
            if (title.isSeries) {
                val cleanCtx = contextBefore.lowercase(Locale.ROOT)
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
                combined.contains("2160") || combined.contains("4K", true) || combined.contains("UHD", true) -> 2160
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

            rawParsed += HubCatalogItem(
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

        // Merge adjacent sibling buttons (`[HubCloud]` + `[HubDrive]`) on the same release card (matching sizeLabel)
        // so 3 4K releases don't spawn 3 extra mislabeled 1080p HubDrive duplicates while keeping HubDrive as backup.
        val merged = ArrayList<HubCatalogItem>()
        for (item in rawParsed) {
            val prev = merged.lastOrNull()
            if (prev != null && item.sizeLabel.isNotBlank() && prev.sizeLabel == item.sizeLabel && prev.backupLinkUrl.isBlank()) {
                val bestRank = maxOf(prev.resolutionRank, item.resolutionRank)
                val bestQual = if (item.qualityLabel.length > prev.qualityLabel.length && item.resolutionRank >= prev.resolutionRank) {
                    item.qualityLabel
                } else {
                    prev.qualityLabel
                }
                val bestLang = when {
                    prev.language.contains("Hindi", true) -> prev.language
                    item.language.contains("Hindi", true) -> item.language
                    prev.language != "Multi-Lang" -> prev.language
                    else -> item.language
                }
                val preferSecondPrimary = prev.linkUrl.contains("hubdrive.", true) && !item.linkUrl.contains("hubdrive.", true)
                merged[merged.lastIndex] = prev.copy(
                    qualityLabel = bestQual,
                    resolutionRank = bestRank,
                    language = bestLang,
                    hevc = prev.hevc || item.hevc,
                    linkUrl = if (preferSecondPrimary) item.linkUrl else prev.linkUrl,
                    backupLinkUrl = if (preferSecondPrimary) prev.linkUrl else item.linkUrl
                )
            } else {
                merged += item
            }
        }

        return merged
            .distinctBy { "${it.resolutionRank}|${it.sizeLabel}|${it.linkUrl}" }
            .sortedWith(
                compareByDescending<HubCatalogItem> { if (it.resolutionRank >= 2160) 1 else 0 }
                    .thenBy {
                        // Place practical 4K streaming sizes (12-48 GB) before huge 65-90 GB remuxes on auto sort.
                        when {
                            it.sizeGb in 8.0..48.0 -> 0
                            it.sizeGb > 48.0 -> 1
                            else -> 2
                        }
                    }
                    .thenBy { it.sizeGb }
            )
    }

    private val probeHttp: OkHttpClient by lazy {
        http.newBuilder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(7, TimeUnit.SECONDS)
            .callTimeout(10, TimeUnit.SECONDS)
            .build()
    }

    internal fun detectContainerFromMagic(head: ByteArray, offset: Int = 0): String? {
        val rem = head.size - offset
        if (rem < 4) return null
        val ebml = head[offset] == 0x1A.toByte() &&
            head[offset + 1] == 0x45.toByte() &&
            head[offset + 2] == 0xDF.toByte() &&
            head[offset + 3] == 0xA3.toByte()
        if (ebml) return "MKV"
        if (rem >= 8 &&
            head[offset + 4] == 'f'.code.toByte() &&
            head[offset + 5] == 't'.code.toByte() &&
            head[offset + 6] == 'y'.code.toByte() &&
            head[offset + 7] == 'p'.code.toByte()
        ) return "MP4"
        if (head[offset] == 0x47.toByte()) return "TS"
        return null
    }

    /** True when [url] answers a ranged read with real media bytes (Matroska / MP4 / TS), not an error page. */
    internal fun looksLikeMedia(code: Int, contentType: String, head: ByteArray): Boolean {
        if (code !in 200..299) return false
        val ct = contentType.lowercase(Locale.ROOT)
        if (ct.contains("text/html") || ct.contains("json") || ct.contains("xml")) return false
        val detected = detectContainerFromMagic(head, 0)
        return detected != null || ct.startsWith("video/") || (ct.contains("octet-stream") && head.isNotEmpty() && head[0] != '<'.code.toByte() && head[0] != '{'.code.toByte())
    }

    private val quotaExceededKeys = ConcurrentHashMap.newKeySet<String>()

    fun hadQuotaExceeded(title: FrostTitle): Boolean = quotaExceededKeys.contains(keyOf(title))

    private fun u16LE(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xFF) or ((b[off + 1].toInt() and 0xFF) shl 8)

    private fun i64LE(b: ByteArray, off: Int): Long =
        ByteBuffer.wrap(b, off, 8).order(ByteOrder.LITTLE_ENDIAN).long

    /**
     * Inspects a TBOX `.zip` stream's first 512 bytes (`PK\x03\x04`) and last 512 bytes (`PK\x07\x08` / `PK\x01\x02`)
     * to unwrap either method-0 (`STORE`) or method-8 32 KB stored-deflate blocks (`DEFLATE_32K`) into a
     * seekable [ProbedMirror].
     */
    private fun inspectTboxZipIfMedia(url: String, totalZipBytes: Long, head: ByteArray): ProbedMirror? {
        if (head.size < 36 || totalZipBytes <= 64L) return null
        if (head[0] != 'P'.code.toByte() || head[1] != 'K'.code.toByte() || head[2] != 3.toByte() || head[3] != 4.toByte()) {
            return null
        }
        val method = u16LE(head, 8)
        val fnLen = u16LE(head, 26)
        val exLen = u16LE(head, 28)
        val dataOffset = 30 + fnLen + exLen
        if (dataOffset + 16 > head.size) return null

        val mode: TboxZipDataSource.Mode
        val container: String
        when (method) {
            0 -> {
                container = detectContainerFromMagic(head, dataOffset) ?: return null
                mode = TboxZipDataSource.Mode.STORE
            }
            8 -> {
                val hdrByte = head[dataOffset].toInt() and 0xFF
                val bType = (hdrByte ushr 1) and 0x03
                val blkLen = u16LE(head, dataOffset + 1)
                val blkNlen = u16LE(head, dataOffset + 3)
                if (bType != 0 || ((blkLen xor blkNlen) and 0xFFFF) != 0xFFFF || blkLen != 32_768) return null
                container = detectContainerFromMagic(head, dataOffset + 5) ?: return null
                mode = TboxZipDataSource.Mode.DEFLATE_32K
            }
            else -> return null
        }

        val usize = probeZipUncompressedSize(url, totalZipBytes, dataOffset.toLong(), mode) ?: return null
        if (usize <= 0L) return null
        val taggedUrl = url.substringBefore('#') + TboxZipDataSource.formatFragment(mode, dataOffset.toLong(), usize)
        return ProbedMirror(url = taggedUrl, container = if (container == "MP4") "MP4" else "MKV", isTbox = true)
    }

    private fun probeZipUncompressedSize(
        url: String,
        totalZipBytes: Long,
        dataOffset: Long,
        mode: TboxZipDataSource.Mode
    ): Long? = runCatching {
        val tailStart = (totalZipBytes - 512L).coerceAtLeast(0L)
        val req = Request.Builder()
            .url(url.substringBefore('#'))
            .header("User-Agent", UA)
            .header("Range", "bytes=$tailStart-${totalZipBytes - 1L}")
            .build()
        probeHttp.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return@use null
            val tail = resp.body?.bytes() ?: return@use null
            // 1) Look for ZIP64 Data Descriptor signature `PK\x07\x08` (4 sig + 4 crc + 8 csize + 8 usize).
            for (i in 0..(tail.size - 24)) {
                if (tail[i] == 'P'.code.toByte() && tail[i + 1] == 'K'.code.toByte() && tail[i + 2] == 7.toByte() && tail[i + 3] == 8.toByte()) {
                    val usize = i64LE(tail, i + 16)
                    if (usize in 1_000_000L..(totalZipBytes + 1024L)) return@use usize
                }
            }
            // 2) Fallback: compute exact uncompressed size from Central Directory `PK\x01\x02` offset.
            for (i in 0..(tail.size - 46)) {
                if (tail[i] == 'P'.code.toByte() && tail[i + 1] == 'K'.code.toByte() && tail[i + 2] == 1.toByte() && tail[i + 3] == 2.toByte()) {
                    val cdAbs = tailStart + i
                    val payloadBytes = (cdAbs - 24L - dataOffset).coerceAtLeast(0L)
                    if (payloadBytes <= 0L) break
                    return@use if (mode == TboxZipDataSource.Mode.STORE) {
                        payloadBytes
                    } else {
                        val fullBlocks = payloadBytes / TboxZipDataSource.BLOCK_STRIDE
                        val lastPayload = (payloadBytes % TboxZipDataSource.BLOCK_STRIDE) - TboxZipDataSource.BLOCK_HDR
                        if (lastPayload >= 0L) fullBlocks * TboxZipDataSource.BLOCK_DATA + lastPayload else null
                    }
                }
            }
            null
        }
    }.getOrNull()

    private fun extractTboxDownloadUrl(tboxPageUrl: String, referer: String): String? = runCatching {
        val (finalUrl, html) = fetchHtml(tboxPageUrl, referer) ?: return@runCatching null
        val jsonMatch = Regex("""\bS\s*=\s*(\{.*?\});""", setOf(RegexOption.DOT_MATCHES_ALL)).find(html)?.groupValues?.getOrNull(1)
        var sObj = jsonMatch?.let { runCatching { JSONObject(it) }.getOrNull() }
        if (sObj != null && !sObj.optString("state").equals("ready", true)) {
            val tok = Regex("""/drive/zd/([A-Za-z0-9_-]+)""").find(finalUrl)?.groupValues?.getOrNull(1)
            if (!tok.isNullOrBlank()) {
                val origin = finalUrl.substring(0, finalUrl.indexOf('/', 8).takeIf { it > 0 } ?: finalUrl.length)
                val apiPair = fetchHtml("$origin/drive/zd/api.php?t=${URLEncoder.encode(tok, "UTF-8")}&_=${System.currentTimeMillis()}", finalUrl)
                apiPair?.second?.let { apiBody ->
                    runCatching { JSONObject(apiBody) }.getOrNull()?.let { sObj = it }
                }
            }
        }
        val state = sObj?.optString("state").orEmpty()
        if (!state.equals("ready", true)) return@runCatching null
        val linksArr = sObj?.optJSONArray("links")
        if (linksArr != null && linksArr.length() > 1) {
            // Multi-part split archives cannot be streamed as a single linear media file.
            return@runCatching null
        }
        val rawLink = (if (linksArr != null && linksArr.length() == 1) linksArr.optString(0) else "")
            .ifBlank { sObj?.optString("link").orEmpty() }
        sanitizeMirrorUrl(rawLink).takeIf { it.startsWith("http", true) }
    }.getOrNull()

    private fun probeMirrors(candidates: List<Pair<String, Boolean>>, quotaKey: String? = null): List<ProbedMirror> {
        if (candidates.isEmpty()) return emptyList()
        val pool = Executors.newFixedThreadPool(candidates.size.coerceAtMost(4)) { r ->
            Thread(r, "aktv-4khub-probe").apply { isDaemon = true }
        }
        var sawQuotaFailure = false
        val results = try {
            val jobs = candidates.map { (u, isTboxCandidate) ->
                pool.submit(Callable<ProbedMirror?> {
                    runCatching {
                        probeHttp.newCall(
                            Request.Builder().url(u).header("User-Agent", UA).header("Range", "bytes=0-511").build()
                        ).execute().use { resp ->
                            val head = resp.body?.byteStream()?.use { s ->
                                val buf = ByteArray(512)
                                var n = 0
                                while (n < buf.size) {
                                    val r = s.read(buf, n, buf.size - n)
                                    if (r <= 0) break
                                    n += r
                                }
                                buf.copyOf(n)
                            } ?: ByteArray(0)
                            if (resp.code == 403 || resp.code == 429) {
                                val errBody = runCatching { String(head, Charsets.UTF_8) }.getOrDefault("")
                                if (errBody.contains("quota", true) || errBody.contains("limit", true)) {
                                    sawQuotaFailure = true
                                }
                                return@use null
                            }
                            if (resp.code !in 200..299) return@use null
                            val ct = resp.header("Content-Type").orEmpty()
                            val directContainer = detectContainerFromMagic(head, 0)
                            if (directContainer != null) {
                                return@use ProbedMirror(
                                    url = u,
                                    container = if (directContainer == "MP4") "MP4" else "MKV",
                                    isTbox = isTboxCandidate
                                )
                            }
                            // Check if this is a TBOX `.mkv.zip` / `.mp4.zip` (`PK\x03\x04`).
                            if (head.size >= 36 && head[0] == 'P'.code.toByte() && head[1] == 'K'.code.toByte()) {
                                val totalBytes = resp.header("Content-Range")
                                    ?.let { Regex("""/(\d+)""").find(it)?.groupValues?.getOrNull(1)?.toLongOrNull() }
                                    ?: resp.header("Content-Length")?.toLongOrNull()
                                    ?: 0L
                                inspectTboxZipIfMedia(u, totalBytes, head)?.let { return@use it }
                            }
                            if (looksLikeMedia(resp.code, ct, head)) {
                                val fallbackContainer = if (u.substringBefore('?').endsWith(".mp4", true) || ct.contains("mp4", true)) "MP4" else "MKV"
                                ProbedMirror(url = u, container = fallbackContainer, isTbox = isTboxCandidate)
                            } else {
                                null
                            }
                        }
                    }.getOrNull()
                })
            }
            jobs.mapNotNull { f -> runCatching { f.get(10, TimeUnit.SECONDS) }.getOrNull() }
        } finally {
            pool.shutdownNow()
        }
        if (results.isEmpty() && sawQuotaFailure && quotaKey != null) {
            quotaExceededKeys += quotaKey
        } else if (results.isNotEmpty() && quotaKey != null) {
            quotaExceededKeys.remove(quotaKey)
        }
        return results
    }

    private fun collectMirrorsFromStartLink(startLink: String, startReferer: String): List<Pair<String, Boolean>> {
        var targetUrl = startLink
        var ref = startReferer
        if (targetUrl.contains("greenmotors.", true)) {
            val (_, gmHtml) = fetchHtml(targetUrl, ref) ?: return emptyList()
            val tok = Regex("""s\s*\(\s*['"]o['"]\s*,\s*['"]([^'"]+)['"]""").find(gmHtml)?.groupValues?.getOrNull(1)
                ?: return emptyList()
            targetUrl = decodeGreenMotorsToken(tok) ?: return emptyList()
            ref = startLink
        }

        val candidates = ArrayList<Pair<String, Boolean>>()
        val seen = HashSet<String>()
        var current = targetUrl
        var curRef = ref
        for (hop in 0 until 4) {
            val (finalUrl, html) = fetchHtml(current, curRef) ?: break
            val gamer = Regex("""https?://[^\s"'<>\\]*gamerxyt\.com/hubcloud\.php[^\s"'<>\\]*""", RegexOption.IGNORE_CASE)
                .find(html)?.value?.replace("&amp;", "&")
            if (gamer != null && !gamer.equals(current, true)) {
                curRef = finalUrl
                current = gamer
                continue
            }
            val quotedMatches = Regex(
                """(?:href|src)=["'](https?://[^"']*(?:r2\.cloudflarestorage\.com|r2\.dev|pixeldrain\.dev/api/file|fsl|workers\.dev|hubcdn\.[a-z]+|gpdl\.[a-z]+)[^"']*)["']""",
                RegexOption.IGNORE_CASE
            ).findAll(html).map { sanitizeMirrorUrl(it.groupValues[1]) }.toList()

            val directMatches = if (quotedMatches.isNotEmpty()) {
                quotedMatches
            } else {
                Regex(
                    """https?://[^\s"'<>\\]*(?:r2\.cloudflarestorage\.com|r2\.dev|pixeldrain\.dev/api/file|fsl|workers\.dev|hubcdn\.[a-z]+|gpdl\.[a-z]+)[^\s"'<>\\]*""",
                    RegexOption.IGNORE_CASE
                ).findAll(html).map { sanitizeMirrorUrl(it.value) }.toList()
            }

            for (cand in directMatches) {
                val lower = cand.lowercase(Locale.ROOT)
                if (isExpiredSignedUrl(cand)) continue
                if (lower.endsWith(".js") || lower.endsWith(".css") || lower.endsWith(".png") || lower.endsWith(".ico")) continue
                if (lower.contains("hbplay.pages.dev")) continue
                if (seen.add(cand)) candidates += cand to false
            }

            // Also extract HubCloud TBOX CloudServer (`/drive/zd/<token>`) backup mirrors!
            val tboxPages = Regex(
                """href=["'](https?://[^"']*hubcloud\.[a-z]+/drive/zd/[A-Za-z0-9_-]+)["']""",
                RegexOption.IGNORE_CASE
            ).findAll(html).map { it.groupValues[1].trim() }.distinct().toList()
            for (tboxPage in tboxPages) {
                val resolvedTbox = extractTboxDownloadUrl(tboxPage, finalUrl)
                if (!resolvedTbox.isNullOrBlank() && !isExpiredSignedUrl(resolvedTbox) && seen.add(resolvedTbox)) {
                    candidates += resolvedTbox to true
                }
            }

            if (candidates.isNotEmpty()) break
            val nextHop = Regex(
                """https?://[^\s"'<>\\]*(?:hubcloud\.[a-z]+/drive/|hubdrive\.[a-z]+/file/)[^\s"'<>\\]*""",
                RegexOption.IGNORE_CASE
            ).find(html)?.value?.replace("&amp;", "&") ?: break
            if (nextHop == current || nextHop.contains("/drive/admin", true)) break
            curRef = finalUrl
            current = nextHop
        }
        return candidates
    }

    fun resolveItem(item: HubCatalogItem, quotaKey: String? = null): List<FrostSource> {
        val now = System.currentTimeMillis()
        itemSourceCache[item.linkUrl]?.takeIf { it.untilMs > now && it.sources.isNotEmpty() }?.let { return it.sources }

        var candidates = collectMirrorsFromStartLink(item.linkUrl, item.referer)
        if (candidates.isEmpty() && item.backupLinkUrl.isNotBlank()) {
            candidates = collectMirrorsFromStartLink(item.backupLinkUrl, item.referer)
        }

        val baseQualText = buildString {
            append(item.qualityLabel)
            if (item.sizeLabel.isNotBlank()) append(" · ").append(item.sizeLabel)
        }
        // Probe all mirrors (including TBOX `.mkv.zip`) so quota-exceeded (HTTP 403) direct workers
        // seamlessly fall through to healthy TBOX CloudServer / R2 / Pixel streams.
        val orderedMirrors = probeMirrors(candidates, quotaKey).sortedBy { m ->
            val l = m.url.lowercase(Locale.ROOT)
            when {
                !m.isTbox && l.contains("r2.cloudflarestorage.com") -> 0
                !m.isTbox && l.contains("workers.dev") -> 1
                !m.isTbox && l.contains("pixeldrain.dev") -> 2
                m.isTbox -> 3
                else -> 4
            }
        }
        val out = orderedMirrors.mapIndexed { idx, m ->
            val mirrorTag = when {
                m.isTbox -> "TBOX Cloud"
                m.url.contains("pixeldrain", true) -> "Pixel"
                m.url.contains("r2.cloudflarestorage.com", true) -> "FSL R2"
                orderedMirrors.size > 1 -> "Mirror ${idx + 1}"
                else -> ""
            }
            val fullQual = buildString {
                append(baseQualText)
                if (mirrorTag.isNotBlank()) append(" · ").append(mirrorTag)
                append(" · ").append(m.container)
            }
            FrostSource(
                provider = FrostProvider.OG,
                identity = "${item.id}_m${idx}_${m.url.hashCode()}",
                url = m.url,
                format = VodFormat.MP4,
                quality = fullQual,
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
        val tKey = keyOf(title)
        quotaExceededKeys.remove(tKey)
        val topPicks = catalog
            .filter { it.sizeGb <= 52.0 || catalog.none { c -> c.sizeGb <= 52.0 } }
            .distinctBy { "${it.resolutionRank}|${it.sizeLabel}" }
            .take(8)
            .ifEmpty { catalog.take(6) }

        val pool = Executors.newFixedThreadPool(topPicks.size.coerceAtMost(6)) { r ->
            Thread(r, "aktv-4khub").apply { isDaemon = true }
        }
        val out = ArrayList<FrostSource>()
        try {
            val cs = ExecutorCompletionService<List<FrostSource>>(pool)
            for (item in topPicks) cs.submit(Callable { resolveItem(item, tKey) })
            val deadline = System.currentTimeMillis() + 10_500L
            for (i in topPicks.indices) {
                val remain = (deadline - System.currentTimeMillis()).coerceAtLeast(50L)
                val f = cs.poll(remain, TimeUnit.MILLISECONDS) ?: break
                out += runCatching { f.get() }.getOrDefault(emptyList())
            }
        } catch (_: Throwable) {
        } finally {
            pool.shutdownNow()
        }
        if (out.isNotEmpty()) {
            quotaExceededKeys.remove(tKey)
        }
        return out.sortedWith(
            compareByDescending<FrostSource> {
                if (preferHindi) it.language.contains("hindi", true) || it.language.contains("multi", true)
                else it.language.contains("english", true) || it.language.contains("multi", true)
            }
                .thenBy { if (it.quality.contains("#tbox") || it.url.contains("#tbox=")) 1 else 0 }
                .thenByDescending { if (it.quality.contains("4K") || it.quality.contains("2160")) 1 else 0 }
        )
    }
}
