package com.aktv.app

import android.content.Context
import android.util.Xml
import org.xmlpull.v1.XmlPullParser
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.text.ParsePosition
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.zip.GZIPInputStream

/**
 * Primary community JioTV XMLTV schedule source. The TG guide endpoint is a fallback only; this feed
 * is schedule metadata only and is never used for channel playback, URLs, tokens, or DRM.
 * Public XMLTV source: mitthu786/tvepg, updated by its maintainer's daily workflow.
 */
object ExternalEpg {
    const val SOURCE = "Community JioTV XMLTV"
    const val FEED_URL = "https://raw.githubusercontent.com/mitthu786/tvepg/main/jiotv/epg.xml.gz"
    private const val MAX_COMPRESSED_BYTES = 8L * 1024 * 1024
    private const val REFRESH_MS = 2 * 60 * 60 * 1000L
    private const val OFFLINE_MAX_AGE_MS = 72 * 60 * 60 * 1000L
    private const val RETRY_MS = 10 * 60 * 1000L
    private val lock = Any()
    @Volatile private var index: Map<String, List<Programme>>? = null
    /** XMLTV display-name → channel id, so a playlist channel can be matched by the name it is known by. */
    @Volatile private var aliases: Map<String, String> = emptyMap()
    /** XMLTV channel id → icon URL from `<channel><icon src="..."/></channel>`. */
    @Volatile private var icons: Map<String, String> = emptyMap()
    @Volatile private var loadedAt = 0L
    @Volatile private var retryAt = 0L

    private val shortAliases = mapOf(
        "cn" to listOf("cartoonnetwork", "cartoonnetworkhd"),
        "sab" to listOf("sonysab", "sonysabhd"),
        "set" to listOf("sonyentertainmenttelevision", "sonyset", "sethd"),
        "ss1" to listOf("starsports1", "starsports1hd"),
        "ss1hindi" to listOf("starsports1hindi", "starsports1hindihd"),
        "ss2" to listOf("starsports2", "starsports2hd"),
        "starplus" to listOf("starplus", "starplushd"),
        "colors" to listOf("colors", "colorstv", "colorshd"),
        "zeetv" to listOf("zeetv", "zeetvhd")
    )

    fun guide(context: Context, channelId: String, name: String = "", nowSec: Long = System.currentTimeMillis() / 1000): Guide? {
        val schedules = loadIndex(context, nowSec) ?: return null
        val directList = schedules[channelId.takeIf { it.isNotBlank() && it.length <= 32 }.orEmpty()].orEmpty()
        val directGuide = EpgXmlTv.guide(directList, nowSec)
        if (directGuide?.now != null) return directGuide
        if (name.isNotBlank()) {
            val norm = normalize(name)
            val candidateKeys = buildList {
                add(norm)
                shortAliases[norm]?.let(::addAll)
                if (!norm.endsWith("hd")) add("${norm}hd")
                if (!norm.endsWith("hindi") && norm.contains("hin")) add(norm.replace("hin", "hindi"))
            }
            for (k in candidateKeys) {
                val id = aliases[k] ?: continue
                val g = EpgXmlTv.guide(schedules[id].orEmpty(), nowSec)
                if (g?.now != null || (directGuide == null && g != null)) return g
            }
            if (norm.length >= 4) {
                val fuzzyId = aliases.entries.firstOrNull { (k, _) ->
                    k.length >= 4 && (k.startsWith(norm) || norm.startsWith(k))
                }?.value
                if (fuzzyId != null) {
                    val g = EpgXmlTv.guide(schedules[fuzzyId].orEmpty(), nowSec)
                    if (g?.now != null || (directGuide == null && g != null)) return g
                }
            }
        }
        return directGuide
    }

    /** Returns a cached XMLTV channel icon URL by channel id or normalized channel name, if indexed. */
    fun logoFor(channelId: String, name: String): String {
        val map = icons
        if (map.isEmpty()) return ""
        val idHit = channelId.takeIf { it.isNotBlank() && it.length <= 32 }?.let { map[it] }
        if (!idHit.isNullOrBlank()) return idHit
        if (name.isNotBlank()) {
            val norm = normalize(name)
            val aliasId = aliases[norm] ?: shortAliases[norm]?.firstNotNullOfOrNull { aliases[it] } ?: return ""
            return map[aliasId].orEmpty()
        }
        return ""
    }

    /** "IN | Sony SAB FHD", "33 · CN HD + (4K)", and "sony sab" are the same channel; region/quality tags are stripped. */
    internal fun normalize(name: String): String =
        // Raw string: in a normal Kotlin string "\b" is a backspace, not a word boundary.
        name.lowercase()
            .replace(Regex("""^\s*(?:\[?[a-z0-9]{1,4}\]?\s*[:|\-/·.]\s*)+"""), "")
            .replace(Regex("""\((?:4k|uhd|fhd|hd|sd|hevc)\)"""), "")
            .replace(Regex("""\[(?:4k|uhd|fhd|hd|sd|hevc)\]"""), "")
            .replace(Regex("""\b(fhd|uhd|4k|hd|sd|hevc|1080p|720p|raw|vip|starshare|maxtv|fusion|jio|in|ind)\b"""), "")
            .replace(Regex("[^a-z0-9]"), "")
            .trim()

    /** Refreshes a due feed on the caller's background executor, without requiring a guide panel to be open. */
    fun refreshIfDue(context: Context, nowSec: Long = System.currentTimeMillis() / 1000): Boolean {
        val file = cacheFile(context)
        val now = System.currentTimeMillis()
        val due = synchronized(lock) {
            index == null || now - loadedAt >= REFRESH_MS || !file.isFile || now - file.lastModified() >= REFRESH_MS
        }
        if (!due) return false
        val before = if (file.isFile) file.lastModified() else 0L
        loadIndex(context, nowSec)
        return file.isFile && file.lastModified() > before
    }

    private fun cacheFile(context: Context) = File(context.cacheDir, "epg/jiotv-xmltv.xml.gz")

    private fun loadIndex(context: Context, nowSec: Long): Map<String, List<Programme>>? = synchronized(lock) {
        val now = System.currentTimeMillis()
        val current = index
        val file = cacheFile(context)
        file.parentFile?.mkdirs()
        val age = now - file.lastModified()
        if (current != null && now - loadedAt < REFRESH_MS && file.isFile && age < REFRESH_MS) return@synchronized current
        if (now < retryAt) return@synchronized current
        retryAt = now + RETRY_MS
        if (!file.isFile || age >= REFRESH_MS) {
            try { download(file) } catch (_: Exception) {
                if (!file.isFile || now - file.lastModified() >= OFFLINE_MAX_AGE_MS) return@synchronized current
            }
        }
        try {
            val names = HashMap<String, String>()
            val channelIcons = HashMap<String, String>()
            val parsed = EpgXmlTv.parse(file, nowSec, names, channelIcons)
            aliases = names
            icons = channelIcons
            index = parsed
            val fileAge = (System.currentTimeMillis() - file.lastModified()).coerceAtLeast(0L)
            loadedAt = System.currentTimeMillis() - fileAge.coerceAtMost(REFRESH_MS)
            parsed
        } catch (_: Exception) { current }
    }

    private fun download(destination: File) {
        val connection = (URL(FEED_URL).openConnection() as HttpURLConnection).apply {
            connectTimeout = 8_000
            readTimeout = 15_000
            instanceFollowRedirects = true
            requestMethod = "GET"
            setRequestProperty("Accept", "application/gzip, application/octet-stream;q=0.9, */*;q=0.5")
            setRequestProperty("Accept-Encoding", "identity")
            setRequestProperty("User-Agent", "STREAMR-EPG/1.0 (Android)")
        }
        val temporary = File(destination.parentFile, destination.name + ".download")
        try {
            if (connection.responseCode != HttpURLConnection.HTTP_OK) throw IOException("EPG feed returned HTTP ${connection.responseCode}")
            val length = connection.contentLengthLong
            if (length > MAX_COMPRESSED_BYTES) throw IOException("EPG feed exceeds size limit")
            var copied = 0L
            connection.inputStream.use { input ->
                BufferedInputStream(input).use { source ->
                    BufferedOutputStream(FileOutputStream(temporary)).use { output ->
                        val buffer = ByteArray(16 * 1024)
                        while (true) {
                            val n = source.read(buffer)
                            if (n < 0) break
                            copied += n
                            if (copied > MAX_COMPRESSED_BYTES) throw IOException("EPG feed exceeds size limit")
                            output.write(buffer, 0, n)
                        }
                    }
                }
            }
            // Validate gzip before replacing a previously good offline cache.
            GZIPInputStream(BufferedInputStream(FileInputStream(temporary))).use { gzip ->
                val buffer = ByteArray(16 * 1024)
                while (gzip.read(buffer) >= 0) { /* exhaust to validate the complete gzip member and checksum */ }
            }
            if (!temporary.renameTo(destination)) {
                destination.delete()
                if (!temporary.renameTo(destination)) throw IOException("Unable to save EPG cache")
            }
            destination.setLastModified(System.currentTimeMillis())
        } finally {
            temporary.delete()
            connection.disconnect()
        }
    }
}

/** Streaming XMLTV parser: retains only current and near-future JioTV channel schedules. */
internal object EpgXmlTv {
    private const val KEEP_PAST_SECONDS = 2 * 60 * 60L
    private const val KEEP_FUTURE_SECONDS = 12 * 60 * 60L

    fun parse(file: File, nowSec: Long): Map<String, List<Programme>> = parse(file, nowSec, null, null)

    /**
     * [names] and [icons], when given, are filled with display-name → channel id and channel id → icon URL
     * from the feed's `<channel>` blocks in the same single pass.
     */
    fun parse(
        file: File,
        nowSec: Long,
        names: MutableMap<String, String>?,
        icons: MutableMap<String, String>? = null
    ): Map<String, List<Programme>> {
        val result = HashMap<String, MutableList<Programme>>()
        val parser = Xml.newPullParser()
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
        GZIPInputStream(BufferedInputStream(FileInputStream(file))).use { input ->
            parser.setInput(input, "UTF-8")
            var event = parser.eventType
            var channel = ""
            var start = 0L
            var stop = 0L
            var title = ""
            var desc = ""
            var category = ""
            var declaredId = ""
            var declaredName = ""
            var declaredIcon = ""
            while (event != XmlPullParser.END_DOCUMENT) {
                when (event) {
                    XmlPullParser.START_TAG -> when (parser.name) {
                        "programme" -> {
                            channel = parser.getAttributeValue(null, "channel").orEmpty()
                            start = parseXmlTvTime(parser.getAttributeValue(null, "start").orEmpty())
                            stop = parseXmlTvTime(parser.getAttributeValue(null, "stop").orEmpty())
                            title = ""; desc = ""; category = ""
                        }
                        "channel" -> { declaredId = parser.getAttributeValue(null, "id").orEmpty(); declaredName = ""; declaredIcon = "" }
                        "display-name" -> if (declaredId.isNotBlank()) declaredName = parser.nextText().trim().take(120)
                        "icon" -> if (declaredId.isNotBlank() && declaredIcon.isBlank()) {
                            declaredIcon = parser.getAttributeValue(null, "src").orEmpty().trim()
                                .takeIf { it.startsWith("http://", true) || it.startsWith("https://", true) }.orEmpty()
                        }
                        "title" -> title = parser.nextText().trim().take(180)
                        "desc" -> desc = parser.nextText().trim().take(480)
                        "category" -> if (category.isEmpty()) category = parser.nextText().trim().take(80) else parser.nextText()
                    }
                    XmlPullParser.END_TAG -> if (parser.name == "channel") {
                        if (names != null && declaredId.isNotBlank() && declaredName.isNotBlank()) {
                            // A name that normalises to nothing (a channel called "HD") is no alias at all.
                            val key = ExternalEpg.normalize(declaredName)
                            if (key.isNotBlank()) names[key] = declaredId
                        }
                        if (icons != null && declaredId.isNotBlank() && declaredIcon.isNotBlank()) {
                            icons[declaredId] = declaredIcon
                        }
                        declaredId = ""; declaredName = ""; declaredIcon = ""
                    } else if (parser.name == "programme") {
                        if (channel.isNotBlank() && channel.length <= 32 && title.isNotBlank() && stop > start &&
                            stop >= nowSec - KEEP_PAST_SECONDS && start <= nowSec + KEEP_FUTURE_SECONDS) {
                            result.getOrPut(channel) { ArrayList() }.add(Programme(
                                title, start, stop, Epg.time(start), Epg.time(stop), desc, category, ""
                            ))
                        }
                        channel = ""
                    }
                }
                event = parser.next()
            }
        }
        return result.mapValues { (_, items) -> items.sortedBy { it.start } }
    }

    fun guide(programmes: List<Programme>, nowSec: Long): Guide? {
        if (programmes.isEmpty()) return null
        val now = programmes.firstOrNull { it.start <= nowSec && nowSec < it.stop }
        val next = programmes.firstOrNull { it.start >= (now?.stop ?: nowSec) }
        val upcoming = programmes.asSequence().filter { it.start >= (next?.stop ?: now?.stop ?: nowSec) }
            .take(4).toList()
        if (now == null && next == null && upcoming.isEmpty()) return null
        return Guide(now, next, upcoming, ExternalEpg.SOURCE)
    }

    private fun parseXmlTvTime(raw: String): Long {
        if (raw.isBlank()) return 0L
        val formats = listOf("yyyyMMddHHmmss Z", "yyyyMMddHHmmss")
        for (pattern in formats) {
            val parser = SimpleDateFormat(pattern, Locale.US).apply {
                isLenient = false
                timeZone = TimeZone.getTimeZone("UTC")
            }
            val position = ParsePosition(0)
            val parsed: Date? = parser.parse(raw.trim(), position)
            if (parsed != null && position.index == raw.trim().length) return parsed.time / 1000
        }
        return 0L
    }
}
