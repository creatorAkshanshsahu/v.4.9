package com.aktv.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VidEmbedClientTest {

    @Test
    fun `parseResponse prioritizes Citadel with Hindi audio ahead of Velvet and skips embeds`() {
        val json = """
            {
              "sources": [
                {
                  "id": "server-direct-moviebox",
                  "name": "Velvet",
                  "label": "Velvet",
                  "url": "https://cdn.example/velvet/index.m3u8",
                  "type": "hls",
                  "quality": "1080p",
                  "subtitles": []
                },
                {
                  "id": "server-direct-castle",
                  "name": "Citadel",
                  "label": "Citadel",
                  "url": "https://cdn.example/citadel/720/index.m3u8",
                  "type": "hls",
                  "quality": "720p",
                  "audioStreams": [
                    { "lang": "en", "label": "English", "url": "https://cdn.example/citadel/720/index.m3u8" },
                    { "lang": "hi", "label": "Hindi", "url": "https://cdn.example/citadel/720/index.m3u8" }
                  ],
                  "subtitles": [
                    { "lang": "hi", "label": "Hindi", "url": "https://cdn.example/sub/hi.vtt" }
                  ]
                },
                {
                  "id": "server-vidsrc",
                  "name": "Bordeaux",
                  "type": "embed",
                  "url": "https://vidsrc.pm/embed/movie/1236045"
                }
              ]
            }
        """.trimIndent()

        val sources = VidEmbedClient.parseResponse(json, client = null)
        assertEquals(2, sources.size)
        assertEquals("VidEmbed · Citadel", sources[0].scraperName)
        assertEquals(VodFormat.HLS, sources[0].format)
        assertTrue(sources[0].language.contains("Hindi"))
        assertEquals(1, sources[0].subtitles.size)
        assertEquals("VidEmbed · Velvet", sources[1].scraperName)
    }
}
