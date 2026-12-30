package com.aktv.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class IndianSportsTest {

    private data class Sample(val name: String, val category: String, val quality: String = "", val subtitle: String = "")

    @Test
    fun `keeps Indian sports channels including Hindi and regional while excluding English and foreign`() {
        val keep = listOf(
            Sample("Star Sports 1 Hindi HD", "Sports"),
            Sample("Star Sports 2 Hindi FHD", "IN | Sports"),
            Sample("Star Sports Khel", "Sports"),
            Sample("Star Sports 1 Tamil", "Sports"),
            Sample("Star Sports 2 Telugu", "Sports"),
            Sample("Sony Sports Ten 3 Hindi HD", "Sports"),
            Sample("Sony Sports Ten 1 HD", "IN | Sports"),
            Sample("Sony Sports Ten 4 Kannada", "Sports"),
            Sample("Sports18 1 Hindi HD", "Sports"),
            Sample("Sports18 Khel", "Sports"),
            Sample("DD Sports", "India Sports"),
            Sample("Eurosport India HD", "Sports"),
            Sample("FanCode Hindi", "Sports"),
            Sample("LIVE · India vs Australia", "Live Sports · Cricket", subtitle = "BCCI Series"),
            Sample("LIVE · India vs England", "Live Sports · Cricket", subtitle = "Test Series"),
            Sample("Pro Kabaddi League Live", "Sports")
        )
        for (s in keep) {
            assertTrue("Expected KEEP for '${s.name}' (${s.category})", IndianSports.isIndianSportsChannel(s.name, s.category, s.subtitle))
        }

        val drop = listOf(
            Sample("Star Sports 1 English HD", "Sports"),
            Sample("Star Sports 2 ENG", "IN | Sports"),
            Sample("StarSports1ENG", "Sports"),
            Sample("StarSportsEnglish", "Sports"),
            Sample("Ten1English", "Sports"),
            Sample("Sony Sports Ten 1 English", "Sports"),
            Sample("Sports18 1 English HD", "Sports"),
            Sample("Star Sports Select 1 English", "Sports"),
            Sample("ESPN India English", "Sports"),
            Sample("Live in HD Sports", "Sports"),
            Sample("Sports in 4K", "Sports"),
            Sample("Willow Cricket", "Sports"),
            Sample("Willow HD", "IN | Sports"),
            Sample("Astro Cricket", "Sports"),
            Sample("Star Sports 1 PK", "Sports"),
            Sample("Star Sports 1 UK", "Sports"),
            Sample("Ten Sports 2 PK", "Sports"),
            Sample("Sky Sports Main Event", "UK Sports"),
            Sample("TNT Sports 1 FHD", "UK Sports"),
            Sample("BT Sport 2 HD", "Sports"),
            Sample("ESPN 2", "US Sports"),
            Sample("Fox Sports 1", "Sports"),
            Sample("beIN Sports 1 HD", "AR Sports"),
            Sample("TSN 1", "CA Sports"),
            Sample("Sportsnet One", "CA Sports"),
            Sample("DAZN 1", "Sports"),
            Sample("Optus Sport 1", "AU Sports"),
            Sample("SuperSport Premier League", "Sports"),
            Sample("PTV Sports HD", "PK Sports"),
            Sample("A Sports HD", "PK Sports"),
            Sample("Geo Super", "PK Sports"),
            Sample("UK| Star Sports 1 HD", "Sports"),
            Sample("PK: Ten Sports", "Sports"),
            Sample("Star Plus HD", "Hindi GEC"),
            Sample("Aaj Tak", "News"),
            Sample("Cartoon Network", "Kids"),
            Sample("Sony SAB", "Entertainment")
        )
        for (s in drop) {
            assertFalse("Expected DROP for '${s.name}' (${s.category})", IndianSports.isIndianSportsChannel(s.name, s.category, s.subtitle))
        }
    }

    @Test
    fun `sorts Indian sports channels with live events first then Hindi Star Sony Sports18 DD Regional`() {
        val raw = listOf(
            Sample("Star Sports 1 Tamil", "Sports", "HD"),
            Sample("DD Sports", "Sports", "SD"),
            Sample("Sports18 1 Hindi HD", "Sports", "HD"),
            Sample("Star Sports 2 Hindi HD", "Sports", "HD"),
            Sample("Star Sports 1 Hindi HD", "Sports", "HD"),
            Sample("Star Sports 1 Hindi FHD", "Sports", "FHD"),
            Sample("Sony Sports Ten 3 Hindi HD", "Sports", "HD"),
            Sample("LIVE · India vs England", "Live Sports · Cricket", "LIVE HD"),
            Sample("Star Sports 1 English HD", "Sports", "HD"),
            Sample("Sky Sports Cricket", "UK Sports", "HD")
        )
        val sorted = IndianSports.filterAndSort(
            items = raw,
            nameOf = { it.name },
            categoryOf = { it.category },
            qualityOf = { it.quality }
        )
        assertEquals(
            listOf(
                "LIVE · India vs England",
                "Star Sports 1 Hindi FHD",
                "Star Sports 1 Hindi HD",
                "Star Sports 2 Hindi HD",
                "Sony Sports Ten 3 Hindi HD",
                "Sports18 1 Hindi HD",
                "DD Sports",
                "Star Sports 1 Tamil"
            ),
            sorted.map { it.name }
        )
    }

    @Test
    fun `AllinoneMediaClient resolves SonyLIV and ZEE5 logos cleanly without swapped arguments`() {
        val sonyJson = """
            [{"id":"1","name":"Sony Sports Ten 3 Hindi","url":"https://cdn.example/ten3.m3u8","category":"Sports","logo":"https://panel.example/4k.png"}]
        """.trimIndent()
        val parsed = AllinoneMediaClient.parseSonyJson(sonyJson)
        assertEquals(1, parsed.size)
        assertTrue(
            "Expected verified Ten_3 logo instead of swapped cleanName, got ${parsed[0].logo}",
            parsed[0].logo.contains("Ten_3")
        )
    }

    @Test
    fun `excludes Star Sports Select without Hindi or regional tag`() {
        val drop = listOf(
            Sample("Star Sports Select 1 HD", "Sports"),
            Sample("Star Sports 1 Select HD", "Sports"),
            Sample("Star Sports Select 2", "IN | Sports"),
            Sample("Star Sport Select 1 FHD", "Sports"),
            Sample("StarSportsSelect1HD", "Sports"),
            Sample("Star Sports Select 2 HD", "India Sports"),
            Sample("Select 1 HD", "Star Sports Select")
        )
        for (s in drop) {
            assertTrue(
                "Expected isEnglishOrForeignSports TRUE for '${s.name}' (${s.category})",
                IndianSports.isEnglishOrForeignSports(s.name, s.category)
            )
            assertFalse(
                "Expected DROP for '${s.name}' (${s.category})",
                IndianSports.isIndianSportsChannel(s.name, s.category, s.subtitle)
            )
        }

        val keep = listOf(
            Sample("Star Sports Select 1 Hindi HD", "Sports"),
            Sample("Star Sports Select 1 हिंदी", "Sports"),
            Sample("StarSportsSelect1Hindi", "Sports"),
            Sample("Star Sports Select 2 Tamil", "Sports"),
            Sample("Star Sports Select 1 Telugu", "IN | Sports")
        )
        for (s in keep) {
            assertFalse(
                "Expected isEnglishOrForeignSports FALSE for '${s.name}' (${s.category})",
                IndianSports.isEnglishOrForeignSports(s.name, s.category)
            )
            assertTrue(
                "Expected KEEP for '${s.name}' (${s.category})",
                IndianSports.isIndianSportsChannel(s.name, s.category, s.subtitle)
            )
        }
    }

    @Test
    fun `handles dotted or glued English markers foreign quality tags and Devanagari Hindi`() {
        val drop = listOf(
            Sample("Star Sports 1 Eng.", "Sports"),
            Sample("Star Sports 1 (Eng.)", "Sports"),
            Sample("Star Sports 1 ENGHD", "Sports"),
            Sample("StarSports1Eng4K", "Sports"),
            Sample("Star Sports 1 HD UK", "Sports"),
            Sample("Star Sports 1 FHD PK", "Sports"),
            Sample("Ten Sports 2 HD PK", "Sports")
        )
        for (s in drop) {
            assertFalse(
                "Expected DROP for '${s.name}' (${s.category})",
                IndianSports.isIndianSportsChannel(s.name, s.category, s.subtitle)
            )
        }

        val keep = listOf(
            Sample("Star Sports 1 हिंदी", "Sports"),
            Sample("StarSports1Hindi", "Sports"),
            Sample("StarSports1Tamil", "Sports")
        )
        for (s in keep) {
            assertTrue(
                "Expected KEEP for '${s.name}' (${s.category})",
                IndianSports.isIndianSportsChannel(s.name, s.category, s.subtitle)
            )
        }
    }
}
