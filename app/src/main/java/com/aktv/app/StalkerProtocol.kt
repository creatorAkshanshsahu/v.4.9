package com.aktv.app

import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.File
import java.io.Reader
import java.io.Writer
import java.util.Locale

/** One channel as the portal advertises it. [cmd] is the handle the portal trades for a playable URL. */
internal data class StalkerChannel(
    val id: String,
    val name: String,
    val cmd: String,
    val genre: String = "",
    val logo: String = ""
)

/**
 * The Stalker / ministra portal wire format, kept free of Android and of the network so the shapes a
 * portal answers with can be regression tested. Everything arrives as `{"js": …}` JSON when the request
 * carries `JsHttpRequest=1-xml`; a few portals still wrap it in a JSONP comment, which is why parsing
 * starts at the first brace or bracket instead of at position zero.
 */
internal object StalkerProtocol {

    /** The MAG set-top box identity portals expect; a browser User-Agent is refused by most of them. */
    const val MAG_USER_AGENT =
        "Mozilla/5.0 (QtEmbedded; U; Linux; C) AppleWebKit/533.3 (KHTML, like Gecko) MAG200 stbapp ver: 4 rev: 2110 Safari/533.3"
    const val DEVICE_USER_AGENT = "Model: MAG254; Link: WiFi"
    /** The single shelf a channel lands on when the portal gave it no usable genre. */
    const val FALLBACK_CATEGORY = "maxTV"
    private const val MAX_PORTAL_CHANNELS = 35_000

    private fun raw(body: String): Any? {
        val text = body.trim().removePrefix("/**/").trim()
        val start = listOf(text.indexOf('{'), text.indexOf('[')).filter { it >= 0 }.minOrNull() ?: return null
        return runCatching { JSONTokener(text.substring(start)).nextValue() }.getOrNull()
    }

    private fun envelope(body: String): JSONObject? {
        val root = raw(body) as? JSONObject ?: return null
        return root.optJSONObject("js") ?: root
    }

    /** The session token a handshake issues. */
    fun token(body: String): String? =
        envelope(body)?.optString("token")?.trim()?.takeIf { it.isNotEmpty() }

    /** True when the portal says the token is gone, so the caller has to handshake again. */
    fun expired(body: String): Boolean {
        val root = raw(body) as? JSONObject ?: return false
        val js = root.optJSONObject("js") ?: root
        when (val flag = js.opt("not_valid")) {
            is Boolean -> if (flag) return true
            is Number -> if (flag.toInt() != 0) return true
            else -> Unit
        }
        val text = (js.optString("error") + " " + js.optString("msg") + " " + root.optString("error")).lowercase()
        return "authorization failed" in text || "not valid" in text || ("token" in text && "expire" in text)
    }

    /** The portal's own refusal text, when it sent one. */
    fun error(body: String): String? {
        val root = raw(body) as? JSONObject ?: return null
        val js = root.optJSONObject("js") ?: root
        val text = js.optString("error").ifBlank { js.optString("msg") }
            .ifBlank { root.optString("error") }
            .trim()
        return text.takeIf { it.isNotEmpty() }
    }

    /** `get_all_channels`: the `js.data` array of `{id, name, cmd, tv_genre_id, logo}`. */
    fun channels(body: String): List<StalkerChannel> {
        val dataIdx = findStalkerDataArray(body)
        if (dataIdx < 0) return emptyList()
        val out = ArrayList<StalkerChannel>(minOf(2048, (body.length / 120).coerceAtLeast(16)))
        XtreamClient.streamJsonObjects(CharSequenceSliceReader(body, dataIdx)) { item ->
            if (out.size >= MAX_PORTAL_CHANNELS) return@streamJsonObjects
            val cmd = item.optString("cmd").trim()
            val name = item.optString("name").ifBlank { item.optString("title") }.trim()
            val id = item.optString("id").ifBlank { item.optString("ch_id") }.trim()
            // A row without a name or without a handle cannot be shown or played.
            if (cmd.isEmpty() || name.isEmpty()) return@streamJsonObjects
            // Panels disagree on the genre key: the classic `tv_genre_id`, a bare `genre_id`, or a
            // `genre` carrying either an id or the title itself ("Sports").
            val genre = item.optString("tv_genre_id").ifBlank { item.optString("genre_id") }
                .ifBlank { item.optString("tv_genre") }.ifBlank { item.optString("genre") }.trim()
            out.add(StalkerChannel(id.ifEmpty { name }, name, cmd, genre, item.optString("logo").trim()))
        }
        return out
    }

    /** Locates the `[` of `data` inside `{"data":[...]}` or `{"js":{"data":[...]}}` without building a full DOM. */
    private fun findStalkerDataArray(body: String): Int {
        var i = 0
        val n = body.length
        while (i < n && body[i].isWhitespace()) i++
        if (i + 3 < n && body[i] == '/' && body[i + 1] == '*' && body[i + 2] == '*' && body[i + 3] == '/') {
            i += 4
            while (i < n && body[i].isWhitespace()) i++
        }
        while (i < n && body[i] != '{' && body[i] != '[') i++
        if (i >= n || body[i] != '{') return -1

        var depth = 0
        var inJs = false
        while (i < n) {
            when (body[i]) {
                '{' -> {
                    depth++
                    i++
                }
                '}' -> {
                    if (depth == 2 && inJs) inJs = false
                    depth--
                    if (depth <= 0) return -1
                    i++
                }
                '[' -> {
                    depth++
                    i++
                }
                ']' -> {
                    depth--
                    if (depth <= 0) return -1
                    i++
                }
                '"' -> {
                    val strStart = i + 1
                    i++
                    var hasEscape = false
                    while (i < n) {
                        val c = body[i]
                        if (c == '\\') {
                            hasEscape = true
                            i += 2
                            continue
                        }
                        if (c == '"') break
                        i++
                    }
                    val strEnd = i
                    if (i < n) i++
                    var k = i
                    while (k < n && body[k].isWhitespace()) k++
                    if (k < n && body[k] == ':') {
                        i = k + 1
                        while (i < n && body[i].isWhitespace()) i++
                        if (!hasEscape && depth == 1 && strEnd - strStart == 2 &&
                            body[strStart] == 'j' && body[strStart + 1] == 's' &&
                            i < n && body[i] == '{'
                        ) {
                            inJs = true
                            depth = 2
                            i++
                        } else if (!hasEscape && (depth == 1 || (depth == 2 && inJs)) &&
                            strEnd - strStart == 4 &&
                            body[strStart] == 'd' && body[strStart + 1] == 'a' &&
                            body[strStart + 2] == 't' && body[strStart + 3] == 'a' &&
                            i < n && body[i] == '['
                        ) {
                            return i
                        }
                    }
                }
                else -> i++
            }
        }
        return -1
    }

    /** `get_genres`: `[{id, title}]`, or the same array under `js`. Alias keys are read too, because
     * panels disagree here as well; the pseudo "All" row (`*`) is not a shelf and is dropped. */
    fun genres(body: String): Map<String, String> {
        val array = when (val root = raw(body)) {
            is JSONArray -> root
            is JSONObject -> root.optJSONObject("js")?.optJSONArray("data")
                ?: root.optJSONArray("js")
                ?: root.optJSONArray("data")
            else -> null
        } ?: return emptyMap()
        val out = LinkedHashMap<String, String>()
        for (i in 0 until array.length()) {
            val item = array.optJSONObject(i) ?: continue
            val id = item.optString("id").ifBlank { item.optString("tv_genre_id") }
                .ifBlank { item.optString("genre_id") }.trim()
            val title = item.optString("title").ifBlank { item.optString("name") }
                .ifBlank { item.optString("label") }.trim()
            if (id.isEmpty() || title.isEmpty()) continue
            if (id == "*" || title.equals("All", ignoreCase = true)) continue
            out[id] = title
        }
        return out
    }

    /**
     * The shelf a portal channel belongs on. The portal's genre table wins; when the channel's genre
     * value matches nothing — a panel that sends names instead of ids, or no genre table at all — a
     * title-like value is used as-is, then an IPTV-style `PREFIX | Name` prefix, and only then the
     * single fallback that used to swallow the whole playlist into one row.
     */
    fun categoryFor(genres: Map<String, String>, genre: String, name: String): String {
        val id = genre.trim()
        if (id.isNotEmpty()) {
            genres[id]?.takeIf { it.isNotBlank() && it != "*" && !it.equals("All", ignoreCase = true) }?.let { return it }
            // A panel that sends genre names ("Sports") instead of ids ("5") needs no table at all;
            // a numeric value that matches nothing ("99") is not a shelf.
            if (id.length <= 32 && id.any { it.isLetter() }) return id
        }
        prefixCategory(name)?.let { return it }
        return FALLBACK_CATEGORY
    }

    /** `IN | Star Plus` → `IN`: the coarse shelf for channels the portal gave no genre for. */
    fun prefixCategory(name: String): String? {
        val prefix = name.substringBefore('|', "").trim()
        if (prefix.length < 2 || prefix.length > 14) return null
        if (!prefix.any { it.isLetter() }) return null
        // Short codes read as codes ("in" → "IN"); longer labels read as titles ("sports" → "Sports").
        return if (prefix.length <= 4 && prefix.all { !it.isLetter() || it.isLowerCase() }) prefix.uppercase(Locale.ROOT)
        else prefix.replaceFirstChar { it.toString().uppercase(Locale.ROOT) }
    }

    /** `create_link`: the raw `js.cmd` handle, still carrying the player's `ffmpeg ` prefix. */
    fun link(body: String): String? {
        val js = envelope(body) ?: return null
        return js.optString("cmd").trim().takeIf { it.isNotEmpty() }
    }

    /**
     * The URL inside a portal command. Portals answer `ffmpeg http://host/…/index.m3u8`, and some append
     * Kodi-style `|User-Agent=…` parameters that Media3 cannot use, so both are cut away here.
     */
    fun streamUrl(cmd: String): String? {
        val clean = cmd.trim().removePrefix("ffmpeg").trim().substringBefore('|').trim()
        return clean.takeIf {
            it.startsWith("http://", true) || it.startsWith("https://", true) || it.startsWith("rtsp://", true)
        }
    }

    private val CACHE_KEYS = charArrayOf('i', 'n', 'c', 'g', 'l')

    fun saveCache(dir: File, cacheKey: String, channels: List<StalkerChannel>, genres: Map<String, String>) {
        runCatching {
            dir.mkdirs()
            val genresFile = File(dir, "genres-$cacheKey.json")
            val genresJson = JSONObject()
            genres.forEach { (k, v) -> genresJson.put(k, v) }
            genresFile.writeText(genresJson.toString(), Charsets.UTF_8)

            val tmp = File(dir, "portal-$cacheKey.tmp")
            tmp.bufferedWriter(Charsets.UTF_8, 32 * 1024).use { w ->
                for (ch in channels) {
                    w.write("{\"i\":")
                    FastJsonl.writeJsonString(w, ch.id)
                    w.write(",\"n\":")
                    FastJsonl.writeJsonString(w, ch.name)
                    w.write(",\"c\":")
                    FastJsonl.writeJsonString(w, ch.cmd)
                    w.write(",\"g\":")
                    FastJsonl.writeJsonString(w, ch.genre)
                    w.write(",\"l\":")
                    FastJsonl.writeJsonString(w, ch.logo)
                    w.write("}\n")
                }
            }
            val dest = File(dir, "portal-$cacheKey.jsonl")
            if (!tmp.renameTo(dest)) {
                dest.delete()
                tmp.renameTo(dest)
            }
        }
    }

    fun loadCache(dir: File, cacheKey: String): Pair<List<StalkerChannel>, Map<String, String>> = runCatching {
        val file = File(dir, "portal-$cacheKey.jsonl")
        if (!file.exists()) return emptyList<StalkerChannel>() to emptyMap()
        val genres = LinkedHashMap<String, String>()
        val genresFile = File(dir, "genres-$cacheKey.json")
        if (genresFile.exists()) {
            runCatching {
                val obj = JSONObject(genresFile.readText(Charsets.UTF_8))
                obj.keys().forEach { k -> genres[k] = obj.optString(k) }
            }
        }
        val out = ArrayList<StalkerChannel>(2048)
        val fields = arrayOfNulls<String>(5)
        val scratch = StringBuilder(128)
        file.bufferedReader(Charsets.UTF_8, 32 * 1024).useLines { lines ->
            lines.forEach { line ->
                if (line.isNotBlank() && out.size < MAX_PORTAL_CHANNELS) {
                    if (FastJsonl.parseFlatStringObject(line, CACHE_KEYS, fields, scratch)) {
                        val id = fields[0].orEmpty()
                        val name = fields[1].orEmpty()
                        val cmd = fields[2].orEmpty()
                        if (id.isNotEmpty() && name.isNotEmpty() && cmd.isNotEmpty()) {
                            out += StalkerChannel(id, name, cmd, fields[3].orEmpty(), fields[4].orEmpty())
                        }
                    } else {
                        val o = JSONObject(line)
                        val id = o.optString("i")
                        val name = o.optString("n")
                        val cmd = o.optString("c")
                        if (id.isNotEmpty() && name.isNotEmpty() && cmd.isNotEmpty()) {
                            out += StalkerChannel(id, name, cmd, o.optString("g"), o.optString("l"))
                        }
                    }
                }
            }
        }
        out to genres
    }.getOrDefault(emptyList<StalkerChannel>() to emptyMap())
}

/** Zero-copy [Reader] over a slice of an in-memory [CharSequence] so 20 MB JSON payloads are never duplicated. */
internal class CharSequenceSliceReader(
    private val source: CharSequence,
    startIndex: Int = 0
) : Reader() {
    private var pos = startIndex.coerceIn(0, source.length)
    private val end = source.length

    override fun read(): Int = if (pos < end) source[pos++].code else -1

    override fun read(cbuf: CharArray, off: Int, len: Int): Int {
        if (pos >= end) return -1
        if (len <= 0) return 0
        val count = minOf(len, end - pos)
        if (source is String) {
            source.toCharArray(cbuf, off, pos, pos + count)
            pos += count
        } else {
            for (k in 0 until count) {
                cbuf[off + k] = source[pos++]
            }
        }
        return count
    }

    override fun close() = Unit
}

/**
 * Low-allocation RFC 8259 flat string-object serializer/parser for `.jsonl` channel caches
 * (`35,000+` rows per portal), avoiding 35,000 `JSONObject` allocations on disk save & startup load.
 */
internal object FastJsonl {
    private const val HEX = "0123456789abcdef"

    fun writeJsonString(w: Writer, value: String) {
        w.write('"'.code)
        var needsEscape = false
        for (i in 0 until value.length) {
            val c = value[i]
            if (c == '"' || c == '\\' || c.code < 0x20) {
                needsEscape = true
                break
            }
        }
        if (!needsEscape) {
            w.write(value)
            w.write('"'.code)
            return
        }
        for (i in 0 until value.length) {
            when (val ch = value[i]) {
                '"' -> w.write("\\\"")
                '\\' -> w.write("\\\\")
                '\b' -> w.write("\\b")
                '\u000C' -> w.write("\\f")
                '\n' -> w.write("\\n")
                '\r' -> w.write("\\r")
                '\t' -> w.write("\\t")
                else -> {
                    if (ch.code < 0x20) {
                        w.write("\\u00")
                        w.write(HEX[(ch.code shr 4) and 0xF].code)
                        w.write(HEX[ch.code and 0xF].code)
                    } else {
                        w.write(ch.code)
                    }
                }
            }
        }
        w.write('"'.code)
    }

    fun parseFlatStringObject(
        line: String,
        keys: CharArray,
        out: Array<String?>,
        scratch: StringBuilder
    ): Boolean {
        for (k in out.indices) out[k] = null
        val n = line.length
        var i = 0
        while (i < n && line[i].isWhitespace()) i++
        if (i >= n || line[i] != '{') return false
        i++
        while (true) {
            while (i < n && line[i].isWhitespace()) i++
            if (i >= n) return false
            if (line[i] == '}') {
                i++
                while (i < n && line[i].isWhitespace()) i++
                return i == n
            }
            if (line[i] != '"') return false
            i++
            if (i + 1 >= n || line[i] == '\\' || line[i] == '"' || line[i + 1] != '"') return false
            val keyChar = line[i]
            i += 2
            while (i < n && line[i].isWhitespace()) i++
            if (i >= n || line[i] != ':') return false
            i++
            while (i < n && line[i].isWhitespace()) i++
            if (i >= n) return false

            val valueStr: String
            if (line[i] == '"') {
                i++
                val start = i
                var hasEscape = false
                while (i < n) {
                    val c = line[i]
                    if (c == '\\') {
                        hasEscape = true
                        i += 2
                        continue
                    }
                    if (c == '"') break
                    i++
                }
                if (i >= n) return false
                if (!hasEscape) {
                    valueStr = line.substring(start, i)
                } else {
                    scratch.setLength(0)
                    var p = start
                    while (p < i) {
                        val c = line[p++]
                        if (c != '\\') {
                            scratch.append(c)
                        } else {
                            if (p >= i) return false
                            when (val esc = line[p++]) {
                                '"', '\\', '/' -> scratch.append(esc)
                                'b' -> scratch.append('\b')
                                'f' -> scratch.append('\u000C')
                                'n' -> scratch.append('\n')
                                'r' -> scratch.append('\r')
                                't' -> scratch.append('\t')
                                'u' -> {
                                    if (p + 4 > i) return false
                                    var code = 0
                                    for (h in 0 until 4) {
                                        val d = Character.digit(line[p++], 16)
                                        if (d < 0) return false
                                        code = (code shl 4) or d
                                    }
                                    scratch.append(code.toChar())
                                }
                                else -> return false
                            }
                        }
                    }
                    valueStr = scratch.toString()
                }
                i++
            } else if (line.regionMatches(i, "null", 0, 4)) {
                valueStr = ""
                i += 4
            } else {
                return false
            }

            for (kIdx in keys.indices) {
                if (keys[kIdx] == keyChar) {
                    out[kIdx] = valueStr
                    break
                }
            }

            while (i < n && line[i].isWhitespace()) i++
            if (i < n && line[i] == ',') {
                i++
                while (i < n && line[i].isWhitespace()) i++
                if (i >= n || line[i] == '}') return false
            } else if (i >= n || line[i] != '}') {
                return false
            }
        }
    }
}
