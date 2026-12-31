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
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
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
    private val loading = AtomicBoolean(false)
    private val epgIo = Executors.newSingleThreadExecutor { r ->
        Thread(r, "aktv-epg-loader").apply {
            isDaemon = true
            priority = Thread.NORM_PRIORITY - 1
        }
    }
    @Volatile private var index: Map<String, List<Programme>>? = null
    /** XMLTV display-name → channel id, so a playlist channel can be matched by the name it is known by. */
    @Volatile private var aliases: Map<String, String> = emptyMap()
    /** XMLTV channel id → icon URL from `<channel><icon src="..."/></channel>`. */
    @Volatile private var icons: Map<String, String> = emptyMap()
    @Volatile private var loadedAt = 0L
    @Volatile private var retryAt = 0L

    private val NORM_PREFIX_RX = Regex("""^\s*(?:\[?[a-z0-9]{1,4}\]?\s*[:|\-/·.]\s*)+""")
    private val NORM_PAREN_QUAL_RX = Regex("""\((?:4k|uhd|fhd|hd|sd|hevc)\)""")
    private val NORM_BRACKET_QUAL_RX = Regex("""\[(?:4k|uhd|fhd|hd|sd|hevc)\]""")
    private val NORM_WORD_QUAL_RX = Regex("""\b(fhd|uhd|4k|hd|sd|hevc|1080p|720p|raw|vip|starshare|maxtv|fusion|jio|in|ind)\b""")
    private val normalizeCache = ConcurrentHashMap<String, String>(512)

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
        val schedules = getOrTriggerLoad(context, nowSec) ?: return null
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
    internal fun normalize(name: String): String {
        if (name.isBlank()) return ""
        normalizeCache[name]?.let { return it }
        val stripped = name.lowercase(Locale.ROOT)
            .replace(NORM_PREFIX_RX, "")
            .replace(NORM_PAREN_QUAL_RX, "")
            .replace(NORM_BRACKET_QUAL_RX, "")
            .replace(NORM_WORD_QUAL_RX, "")
        val sb = StringBuilder(stripped.length)
        for (i in 0 until stripped.length) {
            val ch = stripped[i]
            if (ch in 'a'..'z' || ch in '0'..'9') sb.append(ch)
        }
        val res = sb.toString()
        if (normalizeCache.size < 4096) normalizeCache[name] = res
        return res
    }

    /**
     * Non-blocking accessor for `guide()`: returns the current in-memory schedule map immediately and
     * dispatches any cold-load or refresh onto the single dedicated `epgIo` thread so `aktv-io` workers
     * never pile up waiting on an 8 MB gzip download/parse.
     */
    private fun getOrTriggerLoad(context: Context, nowSec: Long): Map<String, List<Programme>>? {
        val current = index
        val now = System.currentTimeMillis()
        val due = current == null || now - loadedAt >= REFRESH_MS
        if (due && now >= retryAt && loading.compareAndSet(false, true)) {
            val app = context.applicationContext ?: context
            epgIo.execute {
                try {
                    loadIndexSync(app, System.currentTimeMillis() / 1000)
                } finally {
                    loading.set(false)
                }
            }
        }
        return current
    }

    /** Refreshes a due feed on the caller's background executor, without requiring a guide panel to be open. */
    fun refreshIfDue(context: Context, nowSec: Long = System.currentTimeMillis() / 1000): Boolean {
        val file = cacheFile(context)
        val now = System.currentTimeMillis()
        val due = index == null || now - loadedAt >= REFRESH_MS || !file.isFile || now - file.lastModified() >= REFRESH_MS
        if (!due || now < retryAt) return false
        if (!loading.compareAndSet(false, true)) return false
        return try {
            val before = if (file.isFile) file.lastModified() else 0L
            loadIndexSync(context, nowSec)
            file.isFile && file.lastModified() > before
        } finally {
            loading.set(false)
        }
    }

    private fun cacheFile(context: Context) = File(context.cacheDir, "epg/jiotv-xmltv.xml.gz")

    private fun loadIndexSync(context: Context, nowSec: Long): Map<String, List<Programme>>? = synchronized(lock) {
        val now = System.currentTimeMillis()
        val current = index
        val file = cacheFile(context)
        file.parentFile?.mkdirs()
        val fileExists = file.isFile
        val age = if (fileExists) now - file.lastModified() else Long.MAX_VALUE
        if (current != null && now - loadedAt < REFRESH_MS && fileExists && age < REFRESH_MS) return@synchronized current
        if (now < retryAt) return@synchronized current

        // Paint from valid offline disk cache immediately before attempting any slow network refresh.
        if (current == null && fileExists && age < OFFLINE_MAX_AGE_MS) {
            runCatching {
                val names = HashMap<String, String>(512)
                val channelIcons = HashMap<String, String>(512)
                val parsed = EpgXmlTv.parse(file, nowSec, names, channelIcons)
                aliases = names
                icons = channelIcons
                index = parsed
                loadedAt = now - age.coerceAtMost(REFRESH_MS)
            }
            if (age < REFRESH_MS && index != null) return@synchronized index
        }

        retryAt = now + RETRY_MS
        if (!file.isFile || age >= REFRESH_MS) {
            try {
                val names = HashMap<String, String>(512)
                val channelIcons = HashMap<String, String>(512)
                val parsed = downloadAndParse(file, nowSec, names, channelIcons)
                aliases = names
                icons = channelIcons
                index = parsed
                loadedAt = System.currentTimeMillis()
                return@synchronized parsed
            } catch (_: Exception) {
                if (!file.isFile || now - file.lastModified() >= OFFLINE_MAX_AGE_MS) return@synchronized index
            }
        }
        if (index != null) return@synchronized index
        try {
            val names = HashMap<String, String>(512)
            val channelIcons = HashMap<String, String>(512)
            val parsed = EpgXmlTv.parse(file, nowSec, names, channelIcons)
            aliases = names
            icons = channelIcons
            index = parsed
            val fileAge = (System.currentTimeMillis() - file.lastModified()).coerceAtLeast(0L)
            loadedAt = System.currentTimeMillis() - fileAge.coerceAtMost(REFRESH_MS)
            parsed
        } catch (_: Exception) { index }
    }

    private fun downloadAndParse(
        destination: File,
        nowSec: Long,
        names: MutableMap<String, String>,
        icons: MutableMap<String, String>
    ): Map<String, List<Programme>> {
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
            // Single-pass parse validates the gzip stream and XML structure before replacing the offline cache.
            val parsed = EpgXmlTv.parse(temporary, nowSec, names, icons)
            if (!temporary.renameTo(destination)) {
                destination.delete()
                if (!temporary.renameTo(destination)) throw IOException("Unable to save EPG cache")
            }
            destination.setLastModified(System.currentTimeMillis())
            return parsed
        } finally {
            temporary.delete()
            connection.disconnect()
        }
    }
}

/** Streaming XMLTV parser: retains only current and near-future JioTV channel schedules. */
internal object EpgXmlTv {
    private const val KEEP_PAST_SECONDS = 2 * 60 * 60L
    private const val KEEP_FUTURE_SECONDS = 8 * 60 * 60L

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
        GZIPInputStream(BufferedInputStream(FileInputStream(file), 32 * 1024), 32 * 1024).use { input ->
            parser.setInput(input, "UTF-8")
            var event = parser.eventType
            var channel = ""
            var start = 0L
            var stop = 0L
            var inWindow = false
            var title = ""
            var desc = ""
            var category = ""
            var declaredId = ""
            var declaredName = ""
            var declaredIcon = ""
            val minStop = nowSec - KEEP_PAST_SECONDS
            val maxStart = nowSec + KEEP_FUTURE_SECONDS
            while (event != XmlPullParser.END_DOCUMENT) {
                when (event) {
                    XmlPullParser.START_TAG -> when (parser.name) {
                        "programme" -> {
                            channel = parser.getAttributeValue(null, "channel").orEmpty()
                            start = parseXmlTvTime(parser.getAttributeValue(null, "start").orEmpty())
                            stop = parseXmlTvTime(parser.getAttributeValue(null, "stop").orEmpty())
                            inWindow = channel.isNotBlank() && channel.length <= 32 &&
                                stop > start && stop >= minStop && start <= maxStart
                            title = ""; desc = ""; category = ""
                        }
                        "channel" -> { declaredId = parser.getAttributeValue(null, "id").orEmpty(); declaredName = ""; declaredIcon = "" }
                        "display-name" -> if (declaredId.isNotBlank()) declaredName = parser.nextText().trim().take(120)
                        "icon" -> if (declaredId.isNotBlank() && declaredIcon.isBlank()) {
                            declaredIcon = parser.getAttributeValue(null, "src").orEmpty().trim()
                                .takeIf { it.startsWith("http://", true) || it.startsWith("https://", true) }.orEmpty()
                        }
                        "title" -> if (inWindow) title = parser.nextText().trim().take(180)
                        "desc" -> if (inWindow) desc = parser.nextText().trim().take(480)
                        "category" -> if (inWindow && category.isEmpty()) category = parser.nextText().trim().take(80)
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
                        if (inWindow && title.isNotBlank()) {
                            result.getOrPut(channel) { ArrayList() }.add(Programme(
                                title, start, stop, "", "", desc, category, ""
                            ))
                        }
                        channel = ""
                        inWindow = false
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

    private val fallbackParsers = ThreadLocal<List<SimpleDateFormat>>()

    /**
     * Zero-allocation fast path for standard XMLTV timestamps (`YYYYMMDDHHmmss` and `YYYYMMDDHHmmss ±HHMM`),
     * eliminating 200,000+ `SimpleDateFormat` instantiations per feed refresh.
     */
    internal fun parseXmlTvTime(raw: String): Long {
        var startIdx = 0
        var endIdx = raw.length
        while (startIdx < endIdx && raw[startIdx] <= ' ') startIdx++
        while (endIdx > startIdx && raw[endIdx - 1] <= ' ') endIdx--
        val len = endIdx - startIdx
        if (len < 14) return 0L

        run FastPath@{
            for (i in 0 until 14) {
                val c = raw[startIdx + i]
                if (c < '0' || c > '9') return@FastPath
            }
            fun two(off: Int): Int = (raw[startIdx + off] - '0') * 10 + (raw[startIdx + off + 1] - '0')
            val year = two(0) * 100 + two(2)
            val month = two(4)
            val day = two(6)
            val hour = two(8)
            val minute = two(10)
            val second = two(12)
            if (month !in 1..12 || day !in 1..maxDaysInMonth(year, month) ||
                hour !in 0..23 || minute !in 0..59 || second !in 0..59
            ) return 0L

            var offsetSec = 0
            if (len > 14) {
                var p = startIdx + 14
                while (p < endIdx && raw[p] == ' ') p++
                if (endIdx - p != 5) return@FastPath
                val sign = when (raw[p]) {
                    '+' -> 1
                    '-' -> -1
                    else -> return@FastPath
                }
                for (i in 1..4) {
                    val c = raw[p + i]
                    if (c < '0' || c > '9') return@FastPath
                }
                val tzH = (raw[p + 1] - '0') * 10 + (raw[p + 2] - '0')
                val tzM = (raw[p + 3] - '0') * 10 + (raw[p + 4] - '0')
                if (tzH > 23 || tzM > 59) return 0L
                offsetSec = sign * (tzH * 3600 + tzM * 60)
            }
            val days = daysFromCivil(year, month, day)
            return days * 86_400L + hour * 3_600L + minute * 60L + second - offsetSec
        }

        val trimmed = raw.substring(startIdx, endIdx)
        val parsers = fallbackParsers.get() ?: listOf(
            SimpleDateFormat("yyyyMMddHHmmss Z", Locale.US).apply {
                isLenient = false; timeZone = TimeZone.getTimeZone("UTC")
            },
            SimpleDateFormat("yyyyMMddHHmmss", Locale.US).apply {
                isLenient = false; timeZone = TimeZone.getTimeZone("UTC")
            }
        ).also { fallbackParsers.set(it) }
        for (parser in parsers) {
            val position = ParsePosition(0)
            val parsed: Date? = parser.parse(trimmed, position)
            if (parsed != null && position.index == trimmed.length) return parsed.time / 1000
        }
        return 0L
    }

    private fun maxDaysInMonth(year: Int, month: Int): Int = when (month) {
        1, 3, 5, 7, 8, 10, 12 -> 31
        4, 6, 9, 11 -> 30
        2 -> if ((year % 4 == 0 && year % 100 != 0) || (year % 400 == 0)) 29 else 28
        else -> 0
    }

    private fun daysFromCivil(year: Int, month: Int, day: Int): Long {
        val y = year - if (month <= 2) 1 else 0
        val era = if (y >= 0) y / 400 else (y - 399) / 400
        val yoe = y - era * 400
        val doy = (153 * (month + if (month > 2) -3 else 9) + 2) / 5 + day - 1
        val doe = yoe * 365 + yoe / 4 - yoe / 100 + doy
        return era * 146_097L + doe - 719_468L
    }
}
