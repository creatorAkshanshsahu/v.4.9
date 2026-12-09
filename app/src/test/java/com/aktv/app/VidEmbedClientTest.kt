package com.aktv.app

import org.junit.Assert.assertEquals
import org.junit.Test

class VidEmbedClientTest {

    @Test
    fun `parseResponse emits separate Hindi and English Citadel streams with Hindi first`() {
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
                  "id": "server-direct-castle-tv",
                  "name": "Citadel",
                  "label": "Citadel",
                  "url": "https://cdn.example/citadel/en/index.m3u8",
                  "type": "hls",
                  "quality": "720p",
                  "audioStreams": [
                    { "lang": "en", "label": "English", "url": "https://cdn.example/citadel/en/index.m3u8" },
                    { "lang": "hi", "label": "Hindi", "url": "https://cdn.example/citadel/hi/index.m3u8" }
                  ],
                  "subtitles": [
                    { "lang": "hi", "label": "Hindi", "url": "https://cdn.example/sub/hi.vtt" }
                  ]
                },
                {
                  "id": "server-vidsrc",
                  "name": "Bordeaux",
                  "type": "embed",
                  "url": "https://vidsrc.pm/embed/tv/171802/1/1"
                }
              ]
            }
        """.trimIndent()

        val sources = VidEmbedClient.parseResponse(json, client = null)
        assertEquals(3, sources.size)
        assertEquals("VidEmbed · Citadel", sources[0].scraperName)
        assertEquals("Hindi", sources[0].language)
        assertEquals("https://cdn.example/citadel/hi/index.m3u8", sources[0].url)
        assertEquals("English", sources[1].language)
        assertEquals("VidEmbed · Velvet", sources[2].scraperName)
    }

    @Test
    fun `parseToulouseBoot ranks Orion Hindi first with 1080p`() {
        val boot = """
            {
              "meta": {
                "orionStreams": [
                  {
                    "url": "/api/orion/orig/master.m3u8",
                    "name": "Orion · Original",
                    "rungs": [{ "width": 2592, "height": 1080 }]
                  },
                  {
                    "url": "/api/orion/hindi/master.m3u8",
                    "name": "Orion · Hindi",
                    "rungs": [{ "width": 2592, "height": 1080 }, { "width": 1728, "height": 720 }]
                  }
                ]
              }
            }
        """.trimIndent()

        val sources = VidEmbedClient.parseToulouseBoot(boot, cookieHeader = "sid=abc")
        assertEquals(2, sources.size)
        assertEquals("VidEmbed · Toulouse (Orion)", sources[0].scraperName)
        assertEquals("Hindi", sources[0].language)
        assertEquals("1080p", sources[0].quality)
        assertEquals("https://embed.vidrift.net/api/orion/hindi/master.m3u8", sources[0].url)
        assertEquals("sid=abc", sources[0].headers["Cookie"])
        assertEquals("Original", sources[1].language)
    }
}
