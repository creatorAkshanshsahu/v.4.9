package com.aktv.app

import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.net.URI
import java.net.URLEncoder
import java.util.Locale

/**
 * Native stream resolver for:
 *  1. SonyLIV live channels (`https://allinonereborn2.online/sony/sliv3.json`)
 *  2. Allinone Sports3 live & upcoming matches (`https://allinone-sports3.pages.dev/` -> `Sports_data.json`)
 *
 * Every returned [Entry] carries native [TgStream] candidates (HLS with required CORS Origin/Referer
 * headers + proxy relay fallback for SonyLIV; ClearKey DASH `.mpd` and HLS streams for Sports3) so
 * playback runs 100% inside ExoPlayer without WebViews.
 */
internal object AllinoneMediaClient {
    const val SONY_SITE = "https://allinonereborn2.online/sony/"
    const val SONY_CATALOG_URL = "https://allinonereborn2.online/sony/sliv3.json"
    const val SONY_ORIGIN = "https://suniliv.pages.dev"
    const val SONY_PROXY_PREFIX = "https://sliv-proxy.pages.dev/stream_proxy.php?url="

    const val SPORTS_SITE = "https://allinone-sports3.pages.dev/"
    const val SPORTS_DATA_URL =
        "https://raw.githubusercontent.com/sm-monirulislam/Upcoming-and-Live-Sports-Data/main/Sports_data.json"

    private val SONY_HEADERS = linkedMapOf(
        "Origin" to SONY_ORIGIN,
        "Referer" to "$SONY_ORIGIN/",
        "Accept" to "*/*",
        "Accept-Language" to "en-US,en;q=0.9",
        "Sec-Fetch-Dest" to "empty",
        "Sec-Fetch-Mode" to "cors",
        "Sec-Fetch-Site" to "cross-site"
    )

    private val CATALOG_FETCH_HEADERS = mapOf(
        "Accept" to "application/json, text/plain, */*",
        "Accept-Language" to "en-US,en;q=0.9"
    )

    data class Entry(
        val id: String,
        val name: String,
        val category: String,
        val logo: String,
        val subtitle: String,
        val isLiveEvent: Boolean,
        val streams: List<TgStream>
    )

    private val defaultHttp by lazy {
        TgHttp(readTimeoutSeconds = 12, callTimeoutSeconds = 20, maxBodyBytes = 8 * 1024 * 1024)
    }

    fun fetchAll(transport: TgTransport = defaultHttp): List<Entry> {
        val sony = runCatching { fetchSonyChannels(transport) }.getOrDefault(emptyList())
        val sports = runCatching { fetchSportsEvents(transport) }.getOrDefault(emptyList())
        // Put LIVE sports events right at the top when live action is happening, followed by
        // SonyLIV 24/7 channels, then upcoming sports fixtures with ready streams.
        val liveSports = sports.filter { it.isLiveEvent }
        val upcomingSports = sports.filterNot { it.isLiveEvent }
        return liveSports + sony + upcomingSports
    }

    fun fetchSonyChannels(transport: TgTransport = defaultHttp): List<Entry> {
        val resp = transport.get(
            SONY_CATALOG_URL,
            CATALOG_FETCH_HEADERS + ("Referer" to SONY_SITE)
        )
        if (resp.code !in 200..299 || resp.body.isEmpty()) return emptyList()
        return parseSonyJson(resp.body.toString(Charsets.UTF_8))
    }

    fun fetchSportsEvents(transport: TgTransport = defaultHttp): List<Entry> {
        val resp = transport.get(
            SPORTS_DATA_URL,
            CATALOG_FETCH_HEADERS + ("Referer" to SPORTS_SITE)
        )
        if (resp.code !in 200..299 || resp.body.isEmpty()) return emptyList()
        return parseSportsJson(resp.body.toString(Charsets.UTF_8))
    }

    internal fun parseSonyJson(rawJson: String): List<Entry> {
        val trimmed = rawJson.trim().removePrefix("\uFEFF")
        if (trimmed.isEmpty()) return emptyList()
        val root = runCatching { JSONTokener(trimmed).nextValue() }.getOrNull() ?: return emptyList()
        val arr = when (root) {
            is JSONArray -> root
            is JSONObject -> root.optJSONArray("channels")
                ?: root.optJSONArray("data")
                ?: root.optJSONArray("items")
                ?: return emptyList()
            else -> return emptyList()
        }

        val out = ArrayList<Entry>(arr.length())
        val seenIds = HashSet<String>()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val rawName = firstNonBlank(
                obj.optString("name"),
                obj.optString("channel_name"),
                obj.optString("title")
            )
            val streamUrl = firstNonBlank(
                obj.optString("url"),
                obj.optString("m3u8"),
                obj.optString("stream_url"),
                obj.optString("mpd"),
                obj.optString("link")
            ).trim()
            if (rawName.isBlank() || !isHttpUrl(streamUrl)) continue

            val cleanName = ChannelBranding.cleanChannelName(rawName, "SonyLIV")
            val rawId = firstNonBlank(
                obj.optString("id"),
                obj.optString("channel_id"),
                slugOf(cleanName)
            )
            val uniqueId = "sony_$rawId".let { base ->
                if (seenIds.add(base)) base else "${base}_$i".also { seenIds.add(it) }
            }
            val rawCat = firstNonBlank(
                obj.optString("category"),
                obj.optString("group"),
                obj.optString("genre")
            )
            val subCat = ChannelBranding.cleanCategory(rawCat, cleanName)
            val category = if (subCat.equals("General", true) || subCat.equals("SonyLIV", true)) {
                "SonyLIV"
            } else {
                "SonyLIV · $subCat"
            }
            val rawLogo = firstNonBlank(
                obj.optString("logo"),
                obj.optString("tvg-logo"),
                obj.optString("image"),
                obj.optString("icon")
            )
            val logo = ChannelBranding.resolveLogo(cleanName, rawLogo, subCat)
            val drm = extractClearKeyDrm(obj)
            val streams = buildSonyStreams(cleanName, streamUrl, drm)
            if (streams.isEmpty()) continue

            out += Entry(
                id = uniqueId,
                name = cleanName,
                category = category,
                logo = logo,
                subtitle = "SonyLIV HD  ·  ${ChannelBranding.qualityDesignation(rawName, rawCat)}",
                isLiveEvent = false,
                streams = streams
            )
        }
        return out
    }

    internal fun buildSonyStreams(
        channelName: String,
        streamUrl: String,
        drm: JSONObject? = null
    ): List<TgStream> {
        val cleanUrl = streamUrl.trim()
        if (!isHttpUrl(cleanUrl)) return emptyList()
        val type = inferStreamType(cleanUrl, explicitType = "", hasDrm = drm != null)
        val list = ArrayList<TgStream>(2)
        list += TgStream(
            label = "SonyLIV · Direct ($channelName)",
            url = cleanUrl,
            type = type,
            drm = drm,
            headers = SONY_HEADERS,
            requestOrigin = SONY_ORIGIN,
            omitReferrer = false,
            omitOrigin = false
        )
        if (!cleanUrl.startsWith(SONY_PROXY_PREFIX, ignoreCase = true) && type == "hls") {
            val encoded = URLEncoder.encode(cleanUrl, "UTF-8")
            list += TgStream(
                label = "SonyLIV · Proxy Relay ($channelName)",
                url = "$SONY_PROXY_PREFIX$encoded",
                type = "hls",
                drm = drm,
                headers = SONY_HEADERS,
                requestOrigin = SONY_ORIGIN,
                omitReferrer = false,
                omitOrigin = false
            )
        }
        return list
    }

    internal fun parseSportsJson(rawJson: String): List<Entry> {
        val trimmed = rawJson.trim().removePrefix("\uFEFF")
        if (trimmed.isEmpty()) return emptyList()
        val root = runCatching { JSONTokener(trimmed).nextValue() }.getOrNull() ?: return emptyList()
        val arr = when (root) {
            is JSONArray -> root
            is JSONObject -> root.optJSONArray("matches")
                ?: root.optJSONArray("events")
                ?: root.optJSONArray("data")
                ?: return emptyList()
            else -> return emptyList()
        }

        data class RankedEntry(val rank: Int, val order: Int, val entry: Entry)
        val active = ArrayList<RankedEntry>()
        val ended = ArrayList<RankedEntry>()
        val seenIds = HashSet<String>()

        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val status = obj.optString("status").trim().uppercase(Locale.ROOT)
            val isEnded = status == "ENDED" || status == "COMPLETED" || status == "FINISHED"
            val isLive = status == "LIVE" || status == "IN_PROGRESS" || status == "PLAYING"

            val info = obj.optJSONObject("eventInfo")
            val teamA = firstNonBlank(info?.optString("teamA").orEmpty(), obj.optString("teamA"), obj.optString("team_1"))
            val teamB = firstNonBlank(info?.optString("teamB").orEmpty(), obj.optString("teamB"), obj.optString("team_2"))
            val eventName = firstNonBlank(
                obj.optString("event_name"),
                info?.optString("eventName").orEmpty(),
                obj.optString("tournament"),
                obj.optString("league")
            )
            val matchTitle = when {
                teamA.isNotBlank() && teamB.isNotBlank() -> "$teamA vs $teamB"
                obj.optString("match_name").isNotBlank() -> obj.optString("match_name").trim()
                obj.optString("title").isNotBlank() -> obj.optString("title").trim()
                eventName.isNotBlank() -> eventName
                else -> continue
            }

            val sportCat = firstNonBlank(
                obj.optString("Category"),
                obj.optString("category"),
                obj.optString("sport"),
                "Sports"
            ).trim()

            val streams = extractSportsStreams(obj, matchTitle)
            if (streams.isEmpty()) continue

            val displayName = when {
                isLive -> "LIVE · $matchTitle"
                status == "UPCOMING" -> "$matchTitle (Upcoming)"
                else -> matchTitle
            }
            val displayCategory = if (isLive) {
                "Live Sports · $sportCat"
            } else {
                "Sports · $sportCat"
            }

            val rawLogo = firstNonBlank(
                info?.optString("event_logo").orEmpty(),
                obj.optString("src"),
                obj.optString("logo"),
                obj.optString("banner"),
                info?.optString("teamAFlag").orEmpty(),
                info?.optString("teamBFlag").orEmpty()
            )
            val firstBroadcaster = streams.first().label.substringAfter("· ", streams.first().label)
            val logo = if (isHttpUrl(rawLogo)) rawLogo else ChannelBranding.resolveLogo(firstBroadcaster, "", "Sports")

            val startTime = firstNonBlank(info?.optString("startTime").orEmpty(), obj.optString("startTime"))
            val subtitleParts = ArrayList<String>(3)
            if (eventName.isNotBlank()) subtitleParts += eventName
            subtitleParts += "${streams.size} ${if (streams.size == 1) "Stream" else "Streams"}"
            if (startTime.isNotBlank() && !isLive) subtitleParts += startTime
            val subtitle = subtitleParts.joinToString("  ·  ")

            val baseId = "sports_${slugOf("${eventName}_${matchTitle}_$i")}"
            val uniqueId = if (seenIds.add(baseId)) baseId else "${baseId}_$i".also { seenIds.add(it) }

            val entry = Entry(
                id = uniqueId,
                name = displayName,
                category = displayCategory,
                logo = logo,
                subtitle = subtitle,
                isLiveEvent = isLive,
                streams = streams
            )
            val rank = when {
                isLive -> 0
                status == "UPCOMING" -> 1
                else -> 2
            }
            if (isEnded) ended += RankedEntry(3, i, entry) else active += RankedEntry(rank, i, entry)
        }

        val chosen = if (active.isNotEmpty()) active else ended
        return chosen.sortedWith(compareBy<RankedEntry> { it.rank }.thenBy { it.order }).map { it.entry }
    }

    private fun extractSportsStreams(matchObj: JSONObject, matchTitle: String): List<TgStream> {
        val out = ArrayList<TgStream>()
        val streamsArr = matchObj.optJSONArray("streams")
        if (streamsArr != null) {
            for (j in 0 until streamsArr.length()) {
                val sObj = streamsArr.optJSONObject(j) ?: continue
                val url = firstNonBlank(
                    sObj.optString("stream_url"),
                    sObj.optString("url"),
                    sObj.optString("mpd"),
                    sObj.optString("m3u8"),
                    sObj.optString("link")
                ).trim()
                if (!isHttpUrl(url)) continue
                val channelLabel = firstNonBlank(
                    sObj.optString("channel_name"),
                    sObj.optString("name"),
                    sObj.optString("label"),
                    "Feed ${j + 1}"
                )
                val drm = extractClearKeyDrm(sObj)
                val headers = extractHeaders(sObj.optJSONObject("headers"))
                out += buildSportsTgStream(
                    label = "Sports · $channelLabel",
                    url = url,
                    explicitType = sObj.optString("type"),
                    drm = drm,
                    headers = headers
                )
            }
        }
        // Fallback top-level stream URLs used in some Sports_data feeds (`adfree_url`, `dai_url`, `stream_url`).
        for ((field, tag) in listOf("adfree_url" to "Ad-Free HD", "dai_url" to "Main HD", "stream_url" to "Direct HD")) {
            val url = matchObj.optString(field).trim()
            if (isHttpUrl(url) && out.none { it.url == url }) {
                val drm = extractClearKeyDrm(matchObj)
                val headers = extractHeaders(matchObj.optJSONObject("headers"))
                out += buildSportsTgStream(
                    label = "Sports · $tag ($matchTitle)",
                    url = url,
                    explicitType = matchObj.optString("type"),
                    drm = drm,
                    headers = headers
                )
            }
        }
        return out.distinctBy { listOf(it.url, it.drm?.toString().orEmpty(), it.headers.toString()) }
    }

    internal fun buildSportsTgStream(
        label: String,
        url: String,
        explicitType: String = "",
        drm: JSONObject? = null,
        headers: Map<String, String> = emptyMap()
    ): TgStream {
        val cleanUrl = url.trim()
        val type = inferStreamType(cleanUrl, explicitType, hasDrm = drm != null)
        val explicitOrigin = headers.entries.firstOrNull { it.key.equals("Origin", true) }?.value?.trim().orEmpty()
        val explicitReferer = headers.entries.firstOrNull { it.key.equals("Referer", true) }?.value?.trim().orEmpty()
        val derivedOrigin = when {
            isHttpUrl(explicitOrigin) -> originRoot(explicitOrigin)
            isHttpUrl(explicitReferer) -> originRoot(explicitReferer)
            else -> ""
        }
        return if (derivedOrigin.isNotEmpty()) {
            TgStream(
                label = label,
                url = cleanUrl,
                type = type,
                drm = drm,
                headers = headers,
                requestOrigin = derivedOrigin,
                omitReferrer = explicitReferer.isEmpty(),
                omitOrigin = false
            )
        } else {
            TgStream(
                label = label,
                url = cleanUrl,
                type = type,
                drm = drm,
                headers = headers,
                requestOrigin = SPORTS_SITE.trimEnd('/'),
                omitReferrer = true,
                omitOrigin = true
            )
        }
    }

    internal fun extractClearKeyDrm(obj: JSONObject): JSONObject? {
        val pairs = LinkedHashMap<String, String>()

        fun addHexPair(rawKid: String, rawKey: String) {
            val kid = rawKid.trim().replace("-", "").lowercase(Locale.ROOT)
            val key = rawKey.trim().replace("-", "").lowercase(Locale.ROOT)
            if (HEX_32_RX.matches(kid) && HEX_32_RX.matches(key)) {
                pairs[kid] = key
            }
        }

        val kidField = firstNonBlank(obj.optString("kid"), obj.optString("keyId"), obj.optString("key_id"))
        val keyField = firstNonBlank(obj.optString("key"), obj.optString("keyValue"), obj.optString("key_value"))
        if (kidField.isNotBlank() && keyField.isNotBlank()) {
            val kids = kidField.split(',', ';', ' ').filter { it.isNotBlank() }
            val keys = keyField.split(',', ';', ' ').filter { it.isNotBlank() }
            for (idx in 0 until minOf(kids.size, keys.size)) {
                addHexPair(kids[idx], keys[idx])
            }
        }

        for (colonField in listOf("clearkey", "clear_key", "license_key", "drm_key")) {
            val raw = obj.optString(colonField).trim()
            if (raw.contains(':')) {
                raw.split(',', ';').forEach { segment ->
                    val parts = segment.split(':')
                    if (parts.size == 2) addHexPair(parts[0], parts[1])
                }
            }
            val mapObj = obj.optJSONObject(colonField)
            if (mapObj != null) {
                mapObj.keys().forEach { k -> addHexPair(k, mapObj.optString(k)) }
            }
        }

        val keysObj = obj.optJSONObject("keys") ?: obj.optJSONObject("drm")?.optJSONObject("clearkeys")
        if (keysObj != null) {
            keysObj.keys().forEach { k -> addHexPair(k, keysObj.optString(k)) }
        }

        val keysArr = obj.optJSONArray("keys") ?: obj.optJSONObject("drm")?.optJSONArray("keys")
        if (keysArr != null) {
            for (idx in 0 until keysArr.length()) {
                val kObj = keysArr.optJSONObject(idx) ?: continue
                addHexPair(
                    firstNonBlank(kObj.optString("keyId"), kObj.optString("kid")),
                    firstNonBlank(kObj.optString("key"), kObj.optString("k"))
                )
            }
        }

        if (pairs.isEmpty()) return null
        val jsonKeys = JSONArray()
        for ((kid, key) in pairs) {
            jsonKeys.put(JSONObject().put("keyId", kid).put("key", key))
        }
        return JSONObject().put("keys", jsonKeys)
    }

    private fun extractHeaders(headersObj: JSONObject?): Map<String, String> {
        if (headersObj == null) return emptyMap()
        val out = LinkedHashMap<String, String>()
        headersObj.keys().forEach { key ->
            val v = headersObj.optString(key).trim()
            if (key.isNotBlank() && v.isNotBlank()) {
                out[key.trim()] = v
            }
        }
        return out
    }

    internal fun inferStreamType(url: String, explicitType: String, hasDrm: Boolean): String {
        val exp = explicitType.trim().lowercase(Locale.ROOT)
        if (exp == "dash" || exp == "mpd") return "dash"
        if (exp == "hls" || exp == "m3u8") return "hls"
        if (exp == "mp4") return "mp4"
        if (exp == "ts" || exp == "mpegts") return "ts"

        val path = url.substringBefore('?').substringBefore('#').lowercase(Locale.ROOT)
        return when {
            path.endsWith(".mpd") || path.contains(".mpd/") -> "dash"
            path.endsWith(".m3u8") || path.contains(".m3u8/") || url.contains("stream_proxy.php", true) -> "hls"
            path.endsWith(".mp4") -> "mp4"
            path.endsWith(".ts") -> "ts"
            hasDrm -> "dash"
            url.contains("manifest", true) && url.contains("dash", true) -> "dash"
            else -> "hls"
        }
    }

    private fun originRoot(url: String): String = try {
        val u = URI(url)
        val scheme = u.scheme.orEmpty().lowercase(Locale.ROOT)
        val host = u.host.orEmpty().lowercase(Locale.ROOT)
        val port = if (u.port != -1 && !((scheme == "https" && u.port == 443) || (scheme == "http" && u.port == 80))) {
            ":${u.port}"
        } else {
            ""
        }
        if (scheme.isNotEmpty() && host.isNotEmpty()) "$scheme://$host$port" else ""
    } catch (_: Exception) {
        ""
    }

    private fun isHttpUrl(url: String): Boolean =
        url.startsWith("https://", ignoreCase = true) || url.startsWith("http://", ignoreCase = true)

    private fun firstNonBlank(vararg values: String): String =
        values.firstOrNull { it.isNotBlank() && !it.equals("null", ignoreCase = true) }?.trim().orEmpty()

    private fun slugOf(input: String): String =
        input.lowercase(Locale.ROOT).replace(Regex("[^a-z0-9]+"), "_").trim('_').ifBlank { "item" }

    private val HEX_32_RX = Regex("^[0-9a-f]{32}$")
}
