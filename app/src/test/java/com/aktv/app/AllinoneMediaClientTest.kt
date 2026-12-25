package com.aktv.app

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AllinoneMediaClientTest {

    @Test
    fun `parseSonyJson builds direct and sliv-proxy HLS candidates with suniliv CORS headers`() {
        val raw = """
            [
              {
                "id": "set_hd",
                "name": "Sony SET HD",
                "category": "Entertainment",
                "logo": "https://example.com/set.png",
                "url": "https://mini.allinonereborn.site/sony-new/playlists/Sony_HD.m3u8"
              }
            ]
        """.trimIndent()

        val entries = AllinoneMediaClient.parseSonyJson(raw)
        assertEquals(1, entries.size)
        val entry = entries.single()
        assertEquals("sony_set_hd", entry.id)
        assertFalse(entry.isLiveEvent)
        assertEquals(2, entry.streams.size)

        val direct = entry.streams[0]
        val proxy = entry.streams[1]
        assertEquals("hls", direct.type)
        assertEquals("https://mini.allinonereborn.site/sony-new/playlists/Sony_HD.m3u8", direct.url)
        assertEquals("https://suniliv.pages.dev", direct.requestOrigin)
        assertFalse(direct.omitOrigin)
        assertFalse(direct.omitReferrer)

        // Verify StreamRequestPolicy emits the exact Origin + Referer required by mini.allinonereborn.site
        val directReq = StreamRequestPolicy(direct).request(direct.url)
        assertEquals("https://suniliv.pages.dev", directReq.headers["Origin"])
        assertEquals("https://suniliv.pages.dev/", directReq.headers["Referer"])

        assertEquals("https://mini.allinonereborn.site/sony-new/playlists/Sony_HD.m3u8", proxy.url)
        val proxyReq = StreamRequestPolicy(proxy).request(proxy.url)
        assertEquals("https://allinonereborn2.online", proxyReq.headers["Origin"])
        assertEquals("https://allinonereborn2.online/sony/", proxyReq.headers["Referer"])
    }

    @Test
    fun `parseSonyJson supports object-map format from sliv3 json`() {
        val raw = """
            {
              "sony-hd": {
                "title": "SONY HD",
                "genre": "Entertainment",
                "m3u8": "https://mini.allinonereborn.site/sony-new/playlists/sony_hd.m3u8"
              },
              "sony-sab": {
                "title": "SONY SAB HD",
                "genre": "Entertainment",
                "m3u8": "https://mini.allinonereborn.site/sony-new/playlists/sony_sab.m3u8"
              }
            }
        """.trimIndent()
        val entries = AllinoneMediaClient.parseSonyJson(raw)
        assertEquals(2, entries.size)
        assertTrue(entries.any { it.id == "sony_sony-hd" })
        assertTrue(entries.any { it.id == "sony_sony-sab" })
        assertEquals("hls", entries[0].streams[0].type)
    }

    @Test
    fun `inferStreamType detects http-flv sports streams`() {
        assertEquals("flv", AllinoneMediaClient.inferStreamType("https://live1080.nyxelledgepipeline.com/live/channel21.flv", "", false))
    }

    @Test
    fun `parseZee5Html decodes XOR-reversed ClearKey DASH channels`() {
        val kid = "11223344556677889900aabbccddeeff"
        val key = "ffeeddccbbaa00998877665544332211"
        val json = """{"name":"Zee Cinema HD","logo":"https://example.com/zc.png","mpd":"https://d75dqofg5kmfk.cloudfront.net/bpk-tv/Zeecinemahd/default/manifest.mpd","clearkey":{"keyId":"$kid","key":"$key"}}"""
        val raw = json.toByteArray(Charsets.UTF_8)
        val xorKey = "A7x!kQ9#mZ2@pL5\$vR8&nW3^tY6*bC1".toByteArray(Charsets.UTF_8)
        for (i in raw.indices) raw[i] = (raw[i].toInt() xor xorKey[i % xorKey.size].toInt()).toByte()
        raw.reverse()
        val payload = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(raw)
        val html = """<a class="channel-card" href="https://z5byallinone.site.je/z5/player.html#c=$payload">Zee Cinema HD</a>"""
        val entries = AllinoneMediaClient.parseZee5Html(html)
        assertEquals(1, entries.size)
        val stream = entries.single().streams.single()
        assertEquals("dash", stream.type)
        assertNotNull(stream.drm)
        assertEquals(1, ClearKey.pairs(requireNotNull(stream.drm)).size)
    }

    @Test
    fun `parseSportsJson prioritizes LIVE over UPCOMING excludes ENDED and wires ClearKey DRM`() {
        val kidHex = "11223344556677889900aabbccddeeff"
        val keyHex = "ffeeddccbbaa00998877665544332211"
        val raw = """
            {
              "matches": [
                {
                  "status": "ENDED",
                  "Category": "Football",
                  "event_name": "La Liga",
                  "eventInfo": { "teamA": "Real Madrid", "teamB": "Getafe" },
                  "streams": [
                    { "channel_name": "LALIGA TV", "stream_url": "https://cdn.example.com/ended.m3u8" }
                  ]
                },
                {
                  "status": "UPCOMING",
                  "Category": "Football",
                  "event_name": "Premier League",
                  "eventInfo": {
                    "teamA": "Arsenal",
                    "teamB": "Chelsea",
                    "startTime": "20:00 IST"
                  },
                  "streams": [
                    { "channel_name": "TNT SPORTS FHD", "stream_url": "https://cdn.example.com/tnt.mpd", "kid": "$kidHex", "key": "$keyHex" }
                  ]
                },
                {
                  "status": "LIVE",
                  "Category": "Cricket",
                  "event_name": "Border-Gavaskar Trophy",
                  "eventInfo": {
                    "teamA": "India",
                    "teamB": "Australia",
                    "event_logo": "https://cdn.example.com/bgt.png"
                  },
                  "streams": [
                    { "channel_name": "WILLOW FHD", "stream_url": "https://cdn.example.com/willow.mpd", "kid": "$kidHex", "key": "$keyHex" },
                    { "channel_name": "FANCODE FHD", "stream_url": "https://cdn.example.com/fancode.m3u8" }
                  ]
                }
              ]
            }
        """.trimIndent()

        val entries = AllinoneMediaClient.parseSportsJson(raw)
        // ENDED match excluded because LIVE & UPCOMING matches exist
        assertEquals(2, entries.size)

        val live = entries[0]
        assertTrue(live.isLiveEvent)
        assertEquals("LIVE · India vs Australia", live.name)
        assertEquals("Live Sports · Cricket", live.category)
        assertEquals(2, live.streams.size)

        val willow = live.streams[0]
        assertEquals("dash", willow.type)
        assertNotNull(willow.drm)
        val licenseBytes = ClearKey.license(requireNotNull(willow.drm))
        assertNotNull(licenseBytes)
        val licenseJson = JSONObject(String(requireNotNull(licenseBytes)))
        assertEquals(1, licenseJson.getJSONArray("keys").length())
        assertTrue(willow.omitOrigin)
        assertTrue(willow.omitReferrer)

        val fancode = live.streams[1]
        assertEquals("hls", fancode.type)

        val upcoming = entries[1]
        assertFalse(upcoming.isLiveEvent)
        assertEquals("Arsenal vs Chelsea (Upcoming)", upcoming.name)
    }
}
