package com.aktv.app.sync

import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.roundToLong

/**
 * Pure ISO-BMFF (fMP4) `moov` edit-list (`elst`) inspector for HLS streams.
 *
 * Root cause eliminated (verified against live VidGold / `media.punkflix.net` manifests &
 * `media3-extractor-1.3.1` bytecode):
 *   - `FragmentedMp4Extractor.isEdtsListDurationForEntireMediaTimeline(Track)` returns `false`
 *     whenever `track.editListDurations.length != 1`.
 *   - Multi-audio fMP4 HLS remuxers (e.g., VidGold on *Minions & Monsters* (2026) TMDB 1315772
 *     and *Monster* (2023) TMDB 1050035) encode track presentation delays using a **2-entry**
 *     `elst` box:
 *       entry 0: `(segmentDuration = delayMs, mediaTime = -1)`  // empty edit = silence delay
 *       entry 1: `(segmentDuration = 0,       mediaTime = 0)`   // play media from t = 0
 *     For *Minions & Monsters*:
 *       - English audio carries `elst = (41, -1), (0, 0)`  (+41 ms)
 *       - Hindi / Tamil / Telugu carry `elst = (702, -1), (0, 0)` (+702 ms!)
 *       - Video carries `elst = (83, -1), (0, 1992)` (mdhd.ts=24000, matching `trun` CTO=1992)
 *     For *Monster* (2023):
 *       - Audio carries `elst = (192, -1), (0, 0)` (+192 ms!)
 *   - Because Media3 1.3.1 silently drops 2-entry `elst` boxes, Hindi audio plays up to
 *     ~702 ms (16.8 frames @ 24 fps) ahead of video.
 *   - Standard AAC priming delays such as `(21, -1), (0, 1024)` at 48 kHz cancel out cleanly
 *     (`21.0 - 21.33 = 0 ms`), so healthy streams remain completely untouched.
 */
object Fmp4EditListSync {

    data class EditEntry(
        val segmentDuration: Long,
        val mediaTime: Long
    )

    data class TrackTiming(
        val handlerType: String,
        val mvhdTimescale: Long,
        val mdhdTimescale: Long,
        val languageCode: String,
        val entries: List<EditEntry>,
        /** Net presentation offset dropped by Media3 1.3.1 when `entries.size >= 2`, else `null`. */
        val droppedOffsetMs: Long?
    )

    /**
     * Parses top-level `ftyp` + `moov` boxes from an fMP4 init segment and returns the timing
     * info of the first `soun` (audio) track that carries an `elst`, or `null` if none/invalid.
     */
    fun parseAudioInitSegment(bytes: ByteArray, length: Int = bytes.size): TrackTiming? {
        val safeLen = length.coerceIn(0, bytes.size)
        if (safeLen < 16) return null
        var pos = 0
        while (pos + 8 <= safeLen) {
            val header = readBoxHeader(bytes, pos, safeLen) ?: return null
            if (header.type == "moov") {
                return parseMoov(bytes, header.payloadStart, header.boxEnd)
            }
            pos = header.boxEnd
        }
        return null
    }

    /** Returns `true` when [path] looks like an HLS fMP4 initialization segment. */
    fun isLikelyInitSegmentUrl(url: String): Boolean {
        val cleanPath = url.substringBefore('?').substringBefore('#').lowercase(Locale.ROOT)
        val fileName = cleanPath.substringAfterLast('/')
        return fileName.contains("init") || fileName.contains("map")
    }

    /** Extracts a stable playlist/track folder key (e.g. `6fb23704b66e`) from an init segment URL. */
    fun playlistKeyFromUrl(url: String): String {
        val cleanPath = url.substringBefore('?').substringBefore('#')
        val parent = cleanPath.substringBeforeLast('/', "")
        return parent.substringAfterLast('/').ifBlank { cleanPath }
    }

    /** Extracts a matching playlist key from an `#EXT-X-MEDIA` `URI` (e.g. `6fb23704b66e.m3u8?t=...` -> `6fb23704b66e`). */
    fun playlistKeyFromManifestUri(uri: String): String {
        val cleanPath = uri.trim().substringBefore('?').substringBefore('#')
        val fileName = cleanPath.substringAfterLast('/')
        return fileName.substringBeforeLast('.').ifBlank { fileName }
    }

    private val EXT_X_MEDIA_AUDIO_RX = Regex("""#EXT-X-MEDIA:[^\r\n]*TYPE=AUDIO[^\r\n]*""")
    private val ATTR_URI_RX = Regex("""URI="([^"]+)"""")
    private val ATTR_LANG_RX = Regex("""LANGUAGE="([^"]+)"""")
    private val ATTR_NAME_RX = Regex("""NAME="([^"]+)"""")

    /**
     * Parses `#EXT-X-MEDIA:TYPE=AUDIO` declarations from an HLS master playlist and maps each
     * playlist stem (e.g. `6fb23704b66e`) to its normalized ISO language code (`"hi"`, `"en"`, etc.).
     */
    fun parseMasterPlaylistAudioLanguages(playlistText: String): Map<String, String> {
        if (!playlistText.contains("#EXT-X-MEDIA:")) return emptyMap()
        val out = LinkedHashMap<String, String>()
        for (match in EXT_X_MEDIA_AUDIO_RX.findAll(playlistText)) {
            val line = match.value
            val uri = ATTR_URI_RX.find(line)?.groupValues?.get(1) ?: continue
            val rawLang = ATTR_LANG_RX.find(line)?.groupValues?.get(1)
            val rawName = ATTR_NAME_RX.find(line)?.groupValues?.get(1)
            val lang = normalizeLanguage(rawLang).takeIf { it != "und" }
                ?: normalizeLanguage(rawName)
            if (lang != "und") {
                val key = playlistKeyFromManifestUri(uri)
                if (key.isNotBlank()) out[key] = lang
            }
        }
        return out
    }

    /** Normalizes ISO-639-1 / ISO-639-2 language codes (`hin`, `hi-IN`, `hi` -> `"hi"`). */
    fun normalizeLanguage(raw: String?): String {
        val clean = raw?.trim()?.lowercase(Locale.ROOT).orEmpty()
        return when {
            clean.isEmpty() || clean == "und" -> "und"
            clean == "hin" || clean == "hi" || clean.startsWith("hi-") || clean.startsWith("hi_") || clean.contains("hindi") -> "hi"
            clean == "eng" || clean == "en" || clean.startsWith("en-") || clean.startsWith("en_") || clean.contains("english") -> "en"
            clean == "tam" || clean == "ta" || clean.startsWith("ta-") || clean.contains("tamil") -> "ta"
            clean == "tel" || clean == "te" || clean.startsWith("te-") || clean.contains("telugu") -> "te"
            clean == "mal" || clean == "ml" || clean.startsWith("ml-") -> "ml"
            clean == "kan" || clean == "kn" || clean.startsWith("kn-") -> "kn"
            else -> clean.substringBefore('-').substringBefore('_')
        }
    }

    private data class BoxHeader(
        val type: String,
        val payloadStart: Int,
        val boxEnd: Int
    )

    private fun readBoxHeader(buf: ByteArray, start: Int, limit: Int): BoxHeader? {
        if (start < 0 || start + 8 > limit) return null
        val size32 = readU32BE(buf, start)
        val type = String(buf, start + 4, 4, Charsets.ISO_8859_1)
        val hdrSize: Int
        val totalSize: Long
        when (size32) {
            1L -> {
                if (start + 16 > limit) return null
                totalSize = readU64BE(buf, start + 8)
                hdrSize = 16
            }
            0L -> {
                totalSize = (limit - start).toLong()
                hdrSize = 8
            }
            else -> {
                totalSize = size32
                hdrSize = 8
            }
        }
        if (totalSize < hdrSize || start + totalSize > limit) return null
        return BoxHeader(type, start + hdrSize, (start + totalSize).toInt())
    }

    private fun parseMoov(buf: ByteArray, start: Int, end: Int): TrackTiming? {
        var mvhdTimescale = 0L
        var pos = start
        val trackBounds = ArrayList<Pair<Int, Int>>(2)
        while (pos + 8 <= end) {
            val box = readBoxHeader(buf, pos, end) ?: break
            when (box.type) {
                "mvhd" -> {
                    val ts = parseMvhdTimescale(buf, box.payloadStart, box.boxEnd)
                    if (ts > 0L) mvhdTimescale = ts
                }
                "trak" -> trackBounds += box.payloadStart to box.boxEnd
            }
            pos = box.boxEnd
        }
        if (mvhdTimescale <= 0L) return null
        for ((tStart, tEnd) in trackBounds) {
            val timing = parseTrak(buf, tStart, tEnd, mvhdTimescale)
            if (timing != null && timing.handlerType == "soun") return timing
        }
        return null
    }

    private fun parseMvhdTimescale(buf: ByteArray, start: Int, end: Int): Long {
        if (start + 16 > end) return 0L
        val version = buf[start].toInt() and 0xFF
        val tsOffset = if (version == 1) start + 20 else start + 12
        if (tsOffset + 4 > end) return 0L
        return readU32BE(buf, tsOffset)
    }

    private fun parseTrak(buf: ByteArray, start: Int, end: Int, mvhdTimescale: Long): TrackTiming? {
        var handlerType = ""
        var mdhdTimescale = 0L
        var language = "und"
        var entries: List<EditEntry> = emptyList()
        var pos = start
        while (pos + 8 <= end) {
            val box = readBoxHeader(buf, pos, end) ?: break
            when (box.type) {
                "edts" -> {
                    var ep = box.payloadStart
                    while (ep + 8 <= box.boxEnd) {
                        val sub = readBoxHeader(buf, ep, box.boxEnd) ?: break
                        if (sub.type == "elst") {
                            entries = parseElst(buf, sub.payloadStart, sub.boxEnd)
                        }
                        ep = sub.boxEnd
                    }
                }
                "mdia" -> {
                    var mp = box.payloadStart
                    while (mp + 8 <= box.boxEnd) {
                        val sub = readBoxHeader(buf, mp, box.boxEnd) ?: break
                        when (sub.type) {
                            "mdhd" -> {
                                val parsed = parseMdhd(buf, sub.payloadStart, sub.boxEnd)
                                mdhdTimescale = parsed.first
                                language = parsed.second
                            }
                            "hdlr" -> {
                                if (sub.payloadStart + 12 <= sub.boxEnd) {
                                    handlerType = String(buf, sub.payloadStart + 8, 4, Charsets.ISO_8859_1)
                                }
                            }
                        }
                        mp = sub.boxEnd
                    }
                }
            }
            pos = box.boxEnd
        }
        if (handlerType.isEmpty() || mdhdTimescale <= 0L || entries.isEmpty()) return null
        val dropped = computeDroppedOffsetMs(entries, mvhdTimescale, mdhdTimescale)
        return TrackTiming(
            handlerType = handlerType,
            mvhdTimescale = mvhdTimescale,
            mdhdTimescale = mdhdTimescale,
            languageCode = language,
            entries = entries,
            droppedOffsetMs = dropped
        )
    }

    private fun parseMdhd(buf: ByteArray, start: Int, end: Int): Pair<Long, String> {
        if (start + 24 > end) return 0L to "und"
        val version = buf[start].toInt() and 0xFF
        val tsOffset = if (version == 1) start + 20 else start + 12
        val langOffset = if (version == 1) start + 32 else start + 20
        if (langOffset + 2 > end) return 0L to "und"
        val ts = readU32BE(buf, tsOffset)
        val packed = ((buf[langOffset].toInt() and 0xFF) shl 8) or (buf[langOffset + 1].toInt() and 0xFF)
        val c1 = ((packed ushr 10) and 0x1F) + 0x60
        val c2 = ((packed ushr 5) and 0x1F) + 0x60
        val c3 = (packed and 0x1F) + 0x60
        val raw = if (c1 in 'a'.code..'z'.code && c2 in 'a'.code..'z'.code && c3 in 'a'.code..'z'.code) {
            String(charArrayOf(c1.toChar(), c2.toChar(), c3.toChar()))
        } else {
            "und"
        }
        return ts to normalizeLanguage(raw)
    }

    private fun parseElst(buf: ByteArray, start: Int, end: Int): List<EditEntry> {
        if (start + 8 > end) return emptyList()
        val version = buf[start].toInt() and 0xFF
        val count = readU32BE(buf, start + 4).toInt().coerceIn(0, 16)
        val out = ArrayList<EditEntry>(count)
        var p = start + 8
        for (i in 0 until count) {
            if (version == 1) {
                if (p + 20 > end) break
                val segDur = readU64BE(buf, p)
                val mediaTime = readS64BE(buf, p + 8)
                out += EditEntry(segDur, mediaTime)
                p += 20
            } else {
                if (p + 12 > end) break
                val segDur = readU32BE(buf, p)
                val mediaTime = readS32BE(buf, p + 4)
                out += EditEntry(segDur, mediaTime)
                p += 12
            }
        }
        return out
    }

    /**
     * Computes the audio presentation delay (ms) that Media3 1.3.1 `FragmentedMp4Extractor`
     * silently drops when an `elst` contains 2 or more entries (`editListDurations.length != 1`).
     */
    internal fun computeDroppedOffsetMs(
        entries: List<EditEntry>,
        mvhdTimescale: Long,
        mdhdTimescale: Long
    ): Long? {
        if (entries.size < 2 || mvhdTimescale <= 0L || mdhdTimescale <= 0L) return null
        var emptyDurTicks = 0.0
        var firstMediaTimeTicks: Long? = null
        for (entry in entries) {
            if (entry.mediaTime == -1L) {
                if (firstMediaTimeTicks == null) {
                    emptyDurTicks += entry.segmentDuration.toDouble()
                }
            } else {
                firstMediaTimeTicks = entry.mediaTime
                break
            }
        }
        val mt = firstMediaTimeTicks ?: return null
        val emptyMs = (emptyDurTicks * 1000.0) / mvhdTimescale.toDouble()
        val mediaTimeMs = if (mt > 0L) (mt.toDouble() * 1000.0) / mdhdTimescale.toDouble() else 0.0
        val raw = (emptyMs - mediaTimeMs).roundToLong()
        return raw.coerceIn(AudioSyncProcessor.MIN_OFFSET_MS, AudioSyncProcessor.MAX_OFFSET_MS)
    }

    private fun readU32BE(buf: ByteArray, i: Int): Long =
        ((buf[i].toLong() and 0xFFL) shl 24) or
            ((buf[i + 1].toLong() and 0xFFL) shl 16) or
            ((buf[i + 2].toLong() and 0xFFL) shl 8) or
            (buf[i + 3].toLong() and 0xFFL)

    private fun readS32BE(buf: ByteArray, i: Int): Long =
        readU32BE(buf, i).toInt().toLong()

    private fun readU64BE(buf: ByteArray, i: Int): Long =
        (readU32BE(buf, i) shl 32) or readU32BE(buf, i + 4)

    private fun readS64BE(buf: ByteArray, i: Int): Long = readU64BE(buf, i)
}

/**
 * Thread-safe per-playback-session cache mapping fetched fMP4 audio init segments and
 * languages to their automatically detected `elst` presentation offset.
 *
 * Ensures switching between cached tracks (e.g. English `+41 ms` <-> Hindi `+702 ms`) updates
 * `AudioSyncProcessor` instantaneously with zero extra network calls and zero manual UI.
 */
class EditListSessionTracker {
    private val byPlaylist = ConcurrentHashMap<String, Long>()
    private val byLanguage = ConcurrentHashMap<String, Long>()
    private val playlistLanguages = ConcurrentHashMap<String, String>()
    @Volatile private var lastAudioOffsetMs: Long? = null

    fun reset() {
        byPlaylist.clear()
        byLanguage.clear()
        playlistLanguages.clear()
        lastAudioOffsetMs = null
    }

    /** Registers audio track URI -> language mappings extracted from an HLS master playlist. */
    fun registerMasterPlaylist(playlistText: String): Int {
        val parsed = Fmp4EditListSync.parseMasterPlaylistAudioLanguages(playlistText)
        if (parsed.isNotEmpty()) {
            playlistLanguages.putAll(parsed)
        }
        return parsed.size
    }

    /** Resolves an init segment's language from `mdhd`, falling back to master-playlist metadata. */
    fun resolveLanguage(url: String, mdhdLanguage: String): String {
        val norm = Fmp4EditListSync.normalizeLanguage(mdhdLanguage)
        if (norm != "und") return norm
        val playlistKey = Fmp4EditListSync.playlistKeyFromUrl(url)
        return playlistLanguages[playlistKey] ?: "und"
    }

    /**
     * Inspects a candidate fMP4 init segment. When it belongs to an audio (`soun`) track with
     * a 2+ entry `elst`, records the dropped offset and returns it.
     */
    fun recordInitSegment(url: String, bytes: ByteArray, length: Int = bytes.size): Long? {
        val timing = Fmp4EditListSync.parseAudioInitSegment(bytes, length) ?: return null
        val offset = timing.droppedOffsetMs ?: return null
        val playlistKey = Fmp4EditListSync.playlistKeyFromUrl(url)
        val resolvedLang = resolveLanguage(url, timing.languageCode)
        byPlaylist[playlistKey] = offset
        if (resolvedLang != "und") {
            byLanguage[resolvedLang] = offset
        }
        lastAudioOffsetMs = offset
        return offset
    }

    /** Resolves the best known automatic `elst` offset (ms) for an active audio language. */
    fun offsetForLanguage(langCode: String?): Long? {
        val norm = Fmp4EditListSync.normalizeLanguage(langCode)
        if (norm != "und") {
            byLanguage[norm]?.let { return it }
            // Wait if another language was cached previously — avoid applying English's offset to Hindi.
            if (byLanguage.isNotEmpty()) return null
        }
        return if (byPlaylist.size == 1) lastAudioOffsetMs else null
    }

    fun snapshotCount(): Int = byPlaylist.size
}
