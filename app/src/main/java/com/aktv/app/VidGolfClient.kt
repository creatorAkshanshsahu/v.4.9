package com.aktv.app

import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Native HLS resolver for VidGolf (`https://player.vidgold.net/`) via its public JSON CDN
 * (`https://punkflix.net/movie/{tmdb}.json` and `https://punkflix.net/tv/{tmdb}/{season}/{episode}.json`).
 *
 * Returns 4K (2160p) / 1080p HLS streams with `Origin: https://player.vidgold.net` and
 * `Referer: https://player.vidgold.net/` required by `media.punkflix.net`.
 */
internal object VidGolfClient {
    const val ORIGIN = "https://player.vidgold.net"
    const val CDN_BASE = "https://punkflix.net"
    private const val UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    private val http: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .dns(CatalogDns(fallbackDns = GoogleDohDns()))
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .callTimeout(12, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }

    fun endpointFor(title: FrostTitle): String = if (title.isSeries) {
        "$CDN_BASE/tv/${title.id}/${title.season.coerceAtLeast(1)}/${title.episode.coerceAtLeast(1)}.json"
    } else {
        "$CDN_BASE/movie/${title.id}.json"
    }

    fun resolve(title: FrostTitle): List<FrostSource> = runCatching {
        val req = Request.Builder()
            .url(endpointFor(title))
            .header("User-Agent", UA)
            .header("Accept", "application/json, text/plain, */*")
            .header("Origin", ORIGIN)
            .header("Referer", "$ORIGIN/")
            .build()
        val body = http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return@use null
            resp.body?.string()
        } ?: return emptyList()
        parseJson(body, title)
    }.getOrDefault(emptyList())

    internal fun parseJson(rawJson: String, title: FrostTitle): List<FrostSource> {
        val trimmed = rawJson.trim().removePrefix("\uFEFF")
        if (trimmed.isEmpty()) return emptyList()
        val root = runCatching { JSONObject(trimmed) }.getOrNull() ?: return emptyList()
        val stream = root.optJSONObject("stream") ?: root
        val url = stream.optString("hls").trim()
            .ifBlank { stream.optString("original").trim() }
        if (!url.startsWith("http", ignoreCase = true)) return emptyList()

        val qObj = root.optJSONObject("quality")
        val width = stream.optInt("width", 0).takeIf { it > 0 }
            ?: root.optInt("width", 0).takeIf { it > 0 }
            ?: qObj?.optInt("width", 0) ?: 0
        val resStr = listOf(
            qObj?.optString("resolution").orEmpty(),
            stream.optString("resolution"),
            root.optString("resolution")
        ).firstOrNull { it.isNotBlank() }.orEmpty()
        val parsedW = Regex("""(\d{3,4})\s*[x×]""").find(resStr)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        val effectiveW = maxOf(width, parsedW)
        val hdrTag = qObj?.optString("hdr").orEmpty().trim()
        val baseQuality = when {
            effectiveW >= 3800 || resStr.contains("2160") || resStr.contains("4k", true) -> "4K (2160p)"
            effectiveW >= 1900 || resStr.contains("1080") -> "1080p"
            else -> "720p"
        }
        val quality = when {
            hdrTag.contains("dolby", true) || hdrTag.contains("vision", true) -> "$baseQuality · DV"
            hdrTag.contains("hdr", true) -> "$baseQuality · HDR"
            else -> baseQuality
        }
        val codecStr = listOf(
            qObj?.optString("video_codec").orEmpty(),
            stream.optString("codec"),
            root.optString("codec")
        ).firstOrNull { it.isNotBlank() }.orEmpty()

        val audioLangs = LinkedHashSet<String>()
        var hasHindiAudio = false
        val audioArr = root.optJSONArray("audio")
        if (audioArr != null) {
            for (i in 0 until audioArr.length()) {
                val a = audioArr.optJSONObject(i) ?: continue
                val l = a.optString("language").trim().lowercase(Locale.ROOT)
                val t = a.optString("title").trim().lowercase(Locale.ROOT)
                if (l.isNotBlank() && l != "und") audioLangs += l
                if (l == "hi" || l == "hin" || l.startsWith("hi-") || t.contains("hindi")) {
                    hasHindiAudio = true
                }
            }
        }
        val language = when {
            hasHindiAudio && audioLangs.size > 1 -> "Hindi / Multi"
            hasHindiAudio -> "Hindi"
            audioLangs.size > 1 -> "Multi-Lang"
            else -> "Original"
        }

        val subs = ArrayList<FrostSubtitle>()
        val subsArr = root.optJSONArray("subtitles") ?: stream.optJSONArray("subtitles")
        if (subsArr != null) {
            for (i in 0 until minOf(subsArr.length(), 40)) {
                val s = subsArr.optJSONObject(i) ?: continue
                val sUrl = s.optString("url").ifBlank { s.optString("file") }.trim()
                if (!sUrl.startsWith("http", ignoreCase = true)) continue
                val lang = s.optString("language").ifBlank { s.optString("lang") }.trim().ifBlank { null }
                val label = s.optString("title").ifBlank { s.optString("label") }.trim().ifBlank { lang ?: "Subtitles" }
                val mime = if (sUrl.substringBefore('?').lowercase(Locale.ROOT).endsWith(".srt")) {
                    androidx.media3.common.MimeTypes.APPLICATION_SUBRIP
                } else {
                    androidx.media3.common.MimeTypes.TEXT_VTT
                }
                subs += FrostSubtitle(
                    url = sUrl,
                    label = label,
                    language = lang,
                    mime = mime,
                    default = lang.equals("en", true) && subs.none { it.default }
                )
            }
        }
        val prioritySubs = subs.distinctBy { it.url }.let { unique ->
            val prio = unique.filter {
                val l = (it.language ?: it.label).lowercase(Locale.ROOT)
                l.startsWith("en") || l.startsWith("hi")
            }
            (prio + unique.filterNot { it in prio }).take(4)
        }

        val headers = mapOf(
            "User-Agent" to UA,
            "Origin" to ORIGIN,
            "Referer" to "$ORIGIN/"
        )
        return listOf(
            FrostSource(
                provider = FrostProvider.OG,
                identity = "vidgolf_${title.type}_${title.id}_${url.hashCode()}",
                url = url,
                format = VodFormat.HLS,
                quality = quality,
                language = language,
                hevc = codecStr.contains("hevc", true) || codecStr.contains("h265", true) || codecStr.contains("265"),
                headers = headers,
                subtitles = prioritySubs,
                credentialOrigin = ORIGIN,
                scraperName = "VidGolf"
            )
        )
    }
}
