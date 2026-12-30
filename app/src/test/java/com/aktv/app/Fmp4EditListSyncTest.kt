package com.aktv.app

import com.aktv.app.sync.EditListSessionTracker
import com.aktv.app.sync.Fmp4EditListSync
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

class Fmp4EditListSyncTest {

    private fun u32(v: Long): ByteArray = byteArrayOf(
        ((v ushr 24) and 0xFF).toByte(),
        ((v ushr 16) and 0xFF).toByte(),
        ((v ushr 8) and 0xFF).toByte(),
        (v and 0xFF).toByte()
    )

    private fun box(type: String, payload: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(payload.size + 8)
        out.write(u32((payload.size + 8).toLong()))
        out.write(type.toByteArray(Charsets.ISO_8859_1))
        out.write(payload)
        return out.toByteArray()
    }

    private fun packLang(code3: String): ByteArray {
        val c1 = (code3[0].code - 0x60) and 0x1F
        val c2 = (code3[1].code - 0x60) and 0x1F
        val c3 = (code3[2].code - 0x60) and 0x1F
        val packed = (c1 shl 10) or (c2 shl 5) or c3
        return byteArrayOf(((packed ushr 8) and 0xFF).toByte(), (packed and 0xFF).toByte())
    }

    private fun buildInitSegment(
        handler: String,
        mvhdTimescale: Long,
        mdhdTimescale: Long,
        lang3: String,
        elstEntries: List<Pair<Long, Long>>
    ): ByteArray {
        val ftyp = box("ftyp", "iso5\u0000\u0000\u0000\u0001iso5dash".toByteArray(Charsets.ISO_8859_1))

        val mvhdPayload = ByteArrayOutputStream().apply {
            write(0); write(byteArrayOf(0, 0, 0)) // version 0 + flags
            write(u32(0)); write(u32(0)) // creation/mod time
            write(u32(mvhdTimescale))
            write(u32(0)) // duration
        }.toByteArray()

        val elstPayload = ByteArrayOutputStream().apply {
            write(0); write(byteArrayOf(0, 0, 0)) // version 0 + flags
            write(u32(elstEntries.size.toLong()))
            for ((segDur, mediaTime) in elstEntries) {
                write(u32(segDur))
                write(u32(mediaTime and 0xFFFFFFFFL))
                write(byteArrayOf(0, 1, 0, 0)) // media_rate = 1.0
            }
        }.toByteArray()

        val mdhdPayload = ByteArrayOutputStream().apply {
            write(0); write(byteArrayOf(0, 0, 0)) // version 0 + flags
            write(u32(0)); write(u32(0)) // creation/mod time
            write(u32(mdhdTimescale))
            write(u32(0)) // duration
            write(packLang(lang3))
            write(byteArrayOf(0, 0)) // pre_defined
        }.toByteArray()

        val hdlrPayload = ByteArrayOutputStream().apply {
            write(0); write(byteArrayOf(0, 0, 0))
            write(u32(0)) // pre_defined
            write(handler.toByteArray(Charsets.ISO_8859_1))
            write(ByteArray(12))
        }.toByteArray()

        val edts = box("edts", box("elst", elstPayload))
        val mdia = box("mdia", box("mdhd", mdhdPayload) + box("hdlr", hdlrPayload))
        val trak = box("trak", edts + mdia)
        val moov = box("moov", box("mvhd", mvhdPayload) + trak)
        return ftyp + moov
    }

    @Test
    fun `detects exact 702ms Hindi empty-edit delay from Minions and Monsters layout`() {
        val hindiInit = buildInitSegment(
            handler = "soun",
            mvhdTimescale = 1000L,
            mdhdTimescale = 48000L,
            lang3 = "hin",
            elstEntries = listOf(702L to -1L, 0L to 0L)
        )
        val timing = Fmp4EditListSync.parseAudioInitSegment(hindiInit)!!
        assertEquals("soun", timing.handlerType)
        assertEquals("hi", timing.languageCode)
        assertEquals(702L, timing.droppedOffsetMs)
    }

    @Test
    fun `detects exact 192ms delay from Monster 2023 and 41ms English from Minions and Monsters`() {
        val monsterAudio = buildInitSegment("soun", 1000L, 48000L, "und", listOf(192L to -1L, 0L to 0L))
        assertEquals(192L, Fmp4EditListSync.parseAudioInitSegment(monsterAudio)?.droppedOffsetMs)

        val minionsEnglish = buildInitSegment("soun", 1000L, 48000L, "eng", listOf(41L to -1L, 0L to 0L))
        assertEquals(41L, Fmp4EditListSync.parseAudioInitSegment(minionsEnglish)?.droppedOffsetMs)

        val deadpoolHindi = buildInitSegment("soun", 1000L, 48000L, "hin", listOf(83L to -1L, 0L to 0L))
        assertEquals(83L, Fmp4EditListSync.parseAudioInitSegment(deadpoolHindi)?.droppedOffsetMs)
    }

    @Test
    fun `cancels out standard AAC priming delay and ignores single-entry elst and video tracks`() {
        // Standard 1024-sample AAC priming @ 48kHz: (21ms empty, then start at 1024 ticks = 21.33ms) -> 0ms net
        val aacPriming = buildInitSegment("soun", 1000L, 48000L, "eng", listOf(21L to -1L, 0L to 1024L))
        assertEquals(0L, Fmp4EditListSync.parseAudioInitSegment(aacPriming)?.droppedOffsetMs)

        // Single-entry elst is handled natively by Media3 FragmentedMp4Extractor
        val singleEntry = buildInitSegment("soun", 1000L, 48000L, "hin", listOf(0L to 1024L))
        assertNull(Fmp4EditListSync.parseAudioInitSegment(singleEntry)?.droppedOffsetMs)

        // Video tracks must never be returned as audio sync timing
        val videoInit = buildInitSegment("vide", 1000L, 24000L, "und", listOf(83L to -1L, 0L to 1992L))
        assertNull(Fmp4EditListSync.parseAudioInitSegment(videoInit))
    }

    @Test
    fun `EditListSessionTracker switches cleanly between English 41ms and Hindi 702ms without stale bleed`() {
        val tracker = EditListSessionTracker()
        val engInit = buildInitSegment("soun", 1000L, 48000L, "eng", listOf(41L to -1L, 0L to 0L))
        val hinInit = buildInitSegment("soun", 1000L, 48000L, "hin", listOf(702L to -1L, 0L to 0L))

        assertEquals(41L, tracker.recordInitSegment("https://media.punkflix.net/s/abc/28227d7ecd84/6834b6_init.jpg?k=1", engInit))
        // Before Hindi init arrives, asking for "hi" must NOT return English's 41ms
        assertNull(tracker.offsetForLanguage("hi"))
        assertEquals(41L, tracker.offsetForLanguage("en"))

        assertEquals(702L, tracker.recordInitSegment("https://media.punkflix.net/s/abc/6fb23704b66e/6834b6_init.jpg?k=1", hinInit))
        assertEquals(702L, tracker.offsetForLanguage("hi"))
        assertEquals(41L, tracker.offsetForLanguage("en"))

        tracker.reset()
        assertEquals(0, tracker.snapshotCount())
        assertNull(tracker.offsetForLanguage("hi"))
    }

    @Test
    fun `handles truncated garbage and recognizes disguised init URLs safely`() {
        assertNull(Fmp4EditListSync.parseAudioInitSegment(ByteArray(0)))
        assertNull(Fmp4EditListSync.parseAudioInitSegment(byteArrayOf(0, 0, 0, 8, 'x'.code.toByte(), 'y'.code.toByte(), 'z'.code.toByte(), 'w'.code.toByte())))
        assertTrue(Fmp4EditListSync.isLikelyInitSegmentUrl("https://media.punkflix.net/s/abc/6fb23704b66e/6834b6_init.jpg?k=xyz"))
        assertFalse(Fmp4EditListSync.isLikelyInitSegmentUrl("https://media.punkflix.net/s/abc/6fb23704b66e/6834b6_00001.jpg?k=xyz"))
    }

    @Test
    fun `resolves und-tagged multi-audio init segments using master playlist EXT-X-MEDIA mapping`() {
        val master = """
            #EXTM3U
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="audio",NAME="English",LANGUAGE="en",DEFAULT=YES,AUTOSELECT=YES,CHANNELS="6",URI="28227d7ecd84.m3u8?t=1798756200&s=aaa"
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="audio",NAME="Hindi",LANGUAGE="hi",DEFAULT=NO,AUTOSELECT=YES,CHANNELS="6",URI="6fb23704b66e.m3u8?t=1798756200&s=bbb"
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="audio",NAME="Tamil",LANGUAGE="ta",DEFAULT=NO,AUTOSELECT=YES,CHANNELS="6",URI="e9e2c2ac2a0a.m3u8?t=1798756200&s=ccc"
        """.trimIndent()

        val parsed = Fmp4EditListSync.parseMasterPlaylistAudioLanguages(master)
        assertEquals("en", parsed["28227d7ecd84"])
        assertEquals("hi", parsed["6fb23704b66e"])
        assertEquals("ta", parsed["e9e2c2ac2a0a"])

        val tracker = EditListSessionTracker()
        assertEquals(3, tracker.registerMasterPlaylist(master))

        // Both init segments carry mdhd.language = "und" (common in remuxed HLS streams)
        val engUndInit = buildInitSegment("soun", 1000L, 48000L, "und", listOf(41L to -1L, 0L to 0L))
        val hinUndInit = buildInitSegment("soun", 1000L, 48000L, "und", listOf(702L to -1L, 0L to 0L))

        val engUrl = "https://media.punkflix.net/s/abc/28227d7ecd84/6834b6_init.jpg?k=1"
        val hinUrl = "https://media.punkflix.net/s/abc/6fb23704b66e/6834b6_init.jpg?k=1"

        assertEquals(41L, tracker.recordInitSegment(engUrl, engUndInit))
        assertEquals("en", tracker.resolveLanguage(engUrl, "und"))
        assertNull("must not bleed English 41ms to Hindi before Hindi init arrives", tracker.offsetForLanguage("hi"))

        assertEquals(702L, tracker.recordInitSegment(hinUrl, hinUndInit))
        assertEquals("hi", tracker.resolveLanguage(hinUrl, "und"))
        assertEquals(702L, tracker.offsetForLanguage("hi"))
        assertEquals(41L, tracker.offsetForLanguage("en"))
    }

    @Test
    fun `parses 64-bit elst version 1 entries and clamps extreme offsets safely`() {
        val ftyp = box("ftyp", "iso5\u0000\u0000\u0000\u0001iso5dash".toByteArray(Charsets.ISO_8859_1))
        fun u64(v: Long): ByteArray = u32(v ushr 32) + u32(v and 0xFFFFFFFFL)
        val mvhd = box("mvhd", ByteArrayOutputStream().apply {
            write(0); write(byteArrayOf(0, 0, 0))
            write(u32(0)); write(u32(0)); write(u32(1000L)); write(u32(0))
        }.toByteArray())
        val elstV1 = box("elst", ByteArrayOutputStream().apply {
            write(1); write(byteArrayOf(0, 0, 0)) // version 1
            write(u32(2L))
            write(u64(5000L)); write(u64(-1L)); write(byteArrayOf(0, 1, 0, 0))
            write(u64(0L)); write(u64(0L)); write(byteArrayOf(0, 1, 0, 0))
        }.toByteArray())
        val mdhd = box("mdhd", ByteArrayOutputStream().apply {
            write(0); write(byteArrayOf(0, 0, 0))
            write(u32(0)); write(u32(0)); write(u32(48000L)); write(u32(0))
            write(packLang("hin")); write(byteArrayOf(0, 0))
        }.toByteArray())
        val hdlr = box("hdlr", ByteArrayOutputStream().apply {
            write(0); write(byteArrayOf(0, 0, 0)); write(u32(0))
            write("soun".toByteArray(Charsets.ISO_8859_1)); write(ByteArray(12))
        }.toByteArray())
        val init = ftyp + box("moov", mvhd + box("trak", box("edts", elstV1) + box("mdia", mdhd + hdlr)))
        val timing = Fmp4EditListSync.parseAudioInitSegment(init)!!
        assertEquals("hi", timing.languageCode)
        assertEquals(com.aktv.app.sync.AudioSyncProcessor.MAX_OFFSET_MS, timing.droppedOffsetMs)
    }
}
