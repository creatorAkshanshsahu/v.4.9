package com.aktv.app

import android.util.Base64
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject

/**
 * Native resolver for **HDPlay4u** (`https://hdplay4u.tv`, powered by HDHub4u).
 *
 * Fetches `/watch/{imdb}` (movies) or `/series/{imdb}/s-XX/ep-XX` (series), parses
 * `window.__PA_PLAY__`, unseals `pa!~` HLS stream URLs using `window.__PA_SEAL_KEY__`,
 * and returns native `FrostSource` items preserving embedded Multi-Audio (`Hindi 5.1`,
 * `English 5.1`, `Tamil 5.1`, `Telugu 5.1`), subtitles, and `IMAX` flags.
 */
internal object HdPlay4uClient {
    const val SITE = "https://hdplay4u.tv"
    private const val DEFAULT_SEAL_KEY = "pa4u-stream-seal-v1"
    private val PA_PLAY_RX = Regex("""window\.__PA_PLAY__\s*=\s*(\{.*?\});""", RegexOption.DOT_MATCHES_ALL)
    private val SEAL_KEY_RX = Regex("""window\.__PA_SEAL_KEY__\s*=\s*"([^"]+)"""")

    private val client = OkHttpClient.Builder()
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(6, TimeUnit.SECONDS)
        .callTimeout(8, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    fun unsealUrl(raw: String, sealKey: String = DEFAULT_SEAL_KEY): String {
        val trimmed = raw.trim()
        if (!trimmed.startsWith("pa!~")) return trimmed
        return runCatching {
            val payload = trimmed.removePrefix("pa!~")
                .replace('-', '+')
                .replace('_', '/')
                .let { b ->
                    val pad = (4 - (b.length % 4)) % 4
                    b + "=".repeat(pad)
                }
            val bytes = Base64.decode(payload, Base64.DEFAULT)
            val key = sealKey.ifBlank { DEFAULT_SEAL_KEY }
            val out = ByteArray(bytes.size)
            for (i in bytes.indices) {
                out[i] = (bytes[i].toInt() xor key[i % key.length].code).toByte()
            }
            String(out, Charsets.UTF_8).trim()
        }.getOrDefault(trimmed)
    }

    fun parseWatchHtml(html: String, preferHindi: Boolean = true): List<FrostSource> = runCatching {
        if (html.isBlank()) return emptyList()
        val match = PA_PLAY_RX.find(html) ?: return emptyList()
        val sealKey = SEAL_KEY_RX.find(html)?.groupValues?.getOrNull(1)?.trim().orEmpty().ifBlank { DEFAULT_SEAL_KEY }
        val root = JSONObject(match.groupValues[1])
        val streams = root.optJSONArray("streams") ?: return emptyList()
        val item = root.optJSONObject("item")
        val itemLangs = item?.optJSONArray("languages")
        val out = ArrayList<FrostSource>(streams.length())
        for (i in 0 until streams.length()) {
            val s = streams.optJSONObject(i) ?: continue
            val sealedUrl = s.optString("m3u8_url").trim()
            if (sealedUrl.isBlank()) continue
            val m3u8Url = unsealUrl(sealedUrl, sealKey)
            if (!m3u8Url.startsWith("http", ignoreCase = true)) continue
            val hasImax = s.optBoolean("has_imax", false) ||
                s.optString("version_slug").contains("imax", true) ||
                s.optString("label").contains("imax", true)
            val langsArr = s.optJSONArray("languages") ?: itemLangs
            val langNames = buildList {
                if (langsArr != null) {
                    for (j in 0 until langsArr.length()) {
                        val n = langsArr.optJSONObject(j)?.optString("name")?.trim().orEmpty()
                        if (n.isNotBlank()) add(n)
                    }
                }
            }
            val hasHindi = langNames.any { it.contains("hindi", true) }
            val langLabel = when {
                hasHindi && langNames.size > 1 -> "Hindi 5.1 / Multi"
                hasHindi -> "Hindi"
                langNames.isNotEmpty() -> langNames.take(3).joinToString(" · ")
                else -> if (preferHindi) "Multi-Audio" else "Original"
            }
            val qArr = s.optJSONArray("qualities") ?: item?.optJSONArray("qualities")
            var maxHeight = 0
            if (qArr != null) {
                for (j in 0 until qArr.length()) {
                    val h = qArr.optJSONObject(j)?.optInt("height", 0) ?: 0
                    if (h > maxHeight) maxHeight = h
                }
            }
            val baseQual = when {
                maxHeight >= 2160 -> "2160p"
                maxHeight >= 1080 -> "1080p"
                maxHeight >= 720 -> "720p"
                else -> "1080p"
            }
            val qual = if (hasImax) "IMAX · $baseQual" else baseQual
            val streamId = s.optInt("id", i)
            val printName = s.optString("print_name").takeIf { it.isNotBlank() && !it.equals("null", true) }.orEmpty()
            val scraperLabel = buildString {
                append("HDPlay4u")
                if (hasImax) append(" IMAX")
                if (printName.isNotBlank()) append(" · ").append(printName)
            }
            out += FrostSource(
                provider = FrostProvider.OG,
                identity = "hdplay4u_${streamId}_${m3u8Url.hashCode()}",
                url = m3u8Url,
                format = VodFormat.HLS,
                quality = qual,
                language = langLabel,
                hevc = false,
                headers = mapOf(
                    "User-Agent" to TgHttp.USER_AGENT,
                    "Referer" to "$SITE/",
                    "Origin" to SITE
                ),
                subtitles = emptyList(),
                credentialOrigin = SITE,
                scraperName = scraperLabel
            )
        }
        out.sortedByDescending { if (it.quality.contains("IMAX", true)) 1 else 0 }
    }.getOrDefault(emptyList())

    fun parseSearchImdb(jsonBody: String, tmdbId: Int): String? = runCatching {
        val items = JSONObject(jsonBody).optJSONArray("items") ?: return@runCatching null
        for (i in 0 until items.length()) {
            val o = items.optJSONObject(i) ?: continue
            val itemTmdb = o.optInt("tmdb_id", 0)
            val imdb = o.optString("imdb_id").ifBlank { o.optString("imdb") }.trim()
            if (imdb.startsWith("tt") && (tmdbId <= 0 || itemTmdb == tmdbId)) return imdb
        }
        null
    }.getOrNull()

    fun resolve(title: FrostTitle, preferHindi: Boolean = true): List<FrostSource> {
        val meta = TmdbMeta.cached(title) ?: TmdbMeta.lookup(title)
        var imdbId = meta?.imdbId
        if (imdbId.isNullOrBlank() && !meta?.name.isNullOrBlank()) {
            val q = URLEncoder.encode(meta?.name.orEmpty(), "UTF-8")
            runCatching {
                client.newCall(
                    Request.Builder().url("$SITE/api/search.php?q=$q")
                        .header("User-Agent", TgHttp.USER_AGENT)
                        .header("Accept", "application/json").build()
                ).execute().use { resp ->
                    if (resp.isSuccessful) {
                        imdbId = parseSearchImdb(resp.body?.string().orEmpty(), title.id)
                    }
                }
            }
        }
        val cleanImdb = imdbId?.takeIf { it.startsWith("tt") } ?: return emptyList()
        val pageUrl = if (title.isSeries) {
            val s = title.season.coerceAtLeast(1).toString().padStart(2, '0')
            val e = title.episode.coerceAtLeast(1).toString().padStart(2, '0')
            "$SITE/series/$cleanImdb/s-$s/ep-$e"
        } else {
            "$SITE/watch/$cleanImdb"
        }
        val html = runCatching {
            client.newCall(
                Request.Builder().url(pageUrl)
                    .header("User-Agent", TgHttp.USER_AGENT)
                    .header("Referer", "$SITE/").build()
            ).execute().use { resp ->
                if (resp.isSuccessful) resp.body?.string().orEmpty() else ""
            }
        }.getOrDefault("")
        return parseWatchHtml(html, preferHindi)
    }
}
