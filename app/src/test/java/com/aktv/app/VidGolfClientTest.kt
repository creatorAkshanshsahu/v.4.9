package com.aktv.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VidGolfClientTest {
    @Test
    fun `parseJson extracts 4K HLS stream subtitles and required VidGolf headers`() {
        val json = """
            {
              "stream": {
                "hls": "https://media.punkflix.net/movie/911430/master.m3u8",
                "width": 3840,
                "codec": "hevc"
              },
              "subtitles": [
                { "url": "https://media.punkflix.net/subs/en.vtt", "language": "en", "title": "English" },
                { "url": "https://media.punkflix.net/subs/hi.srt", "language": "hi", "title": "Hindi" }
              ]
            }
        """.trimIndent()
        val sources = VidGolfClient.parseJson(json, FrostTitle(911430, "movie"))
        assertEquals(1, sources.size)
        val src = sources.single()
        assertEquals("VidGolf", src.scraperName)
        assertEquals(VodFormat.HLS, src.format)
        assertEquals("4K (2160p)", src.quality)
        assertTrue(src.hevc == true)
        assertEquals(VidGolfClient.ORIGIN, src.headers["Origin"])
        assertEquals("${VidGolfClient.ORIGIN}/", src.headers["Referer"])
        assertEquals(2, src.subtitles.size)
        assertEquals(androidx.media3.common.MimeTypes.TEXT_VTT, src.subtitles[0].mime)
        assertEquals(androidx.media3.common.MimeTypes.APPLICATION_SUBRIP, src.subtitles[1].mime)
    }

    @Test
    fun `parseJson reads top-level quality object and Hindi multi-audio tracks from punkflix schema`() {
        val json = """
            {
              "quality": {
                "resolution": "3840x1608",
                "video_codec": "h264",
                "hdr": "HDR"
              },
              "audio": [
                { "codec": "aac", "language": "hin", "title": "Dolby Digital Plus 5.1" },
                { "codec": "aac", "language": "eng", "title": "Dolby TrueHD/Atmos" }
              ],
              "stream": {
                "hls": "https://media.punkflix.net/s/abc/index.m3u8"
              }
            }
        """.trimIndent()
        val src = VidGolfClient.parseJson(json, FrostTitle(533535, "movie")).single()
        assertEquals("4K (2160p) · HDR", src.quality)
        assertEquals("Hindi / Multi", src.language)
        assertTrue(src.hevc == false)
    }
}
