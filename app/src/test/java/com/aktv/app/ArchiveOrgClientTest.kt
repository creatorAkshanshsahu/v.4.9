package com.aktv.app

import org.junit.Assert.*
import org.junit.Test

class ArchiveOrgClientTest {
    @Test fun `parses archive advancedsearch response and picks playable MP4 metadata streams`() {
        val searchJson = """
            {"response":{"docs":[
              {"identifier":"night_of_the_living_dead_1968","title":"Night of the Living Dead","year":"1968"},
              {"identifier":"incomplete_no_title"}
            ]}}
        """.trimIndent()
        val hits = ArchiveOrgClient.parseSearchJson(searchJson)
        assertEquals(1, hits.size)
        assertEquals("night_of_the_living_dead_1968", hits[0].identifier)
        assertEquals("1968", hits[0].year)

        val metaJson = """
            {"files":[
              {"name":"trailer_sample.mp4","format":"MPEG4","size":"12000000","height":"720"},
              {"name":"tiny_clip.mp4","format":"MPEG4","size":"1000000","height":"480"},
              {"name":"Night.1968.1080p.mp4","format":"MPEG4","size":"1400000000","height":"1080"},
              {"name":"Night.1968.720p.mkv","format":"Matroska","size":"700000000","height":"720"},
              {"name":"metadata.xml","format":"Metadata","size":"1234"}
            ]}
        """.trimIndent()
        val streams = ArchiveOrgClient.parseMetadataStreams("night_of_the_living_dead_1968", metaJson, "Night of the Living Dead")
        assertEquals(2, streams.size)
        assertEquals("1080p", streams[0].quality)
        assertEquals("https://archive.org/download/night_of_the_living_dead_1968/Night.1968.1080p.mp4", streams[0].url)
        assertEquals("ArchiveHD", streams[0].scraperName)
        assertEquals("720p · MKV", streams[1].quality)
    }
}
