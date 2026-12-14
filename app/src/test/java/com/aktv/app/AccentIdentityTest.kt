package com.aktv.app

import androidx.core.graphics.ColorUtils
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** STREAMR Liquid Chrome: polished metal on obsidian, with amber and violet light. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class AccentIdentityTest {

    private fun hsl(color: Int): FloatArray = FloatArray(3).also { ColorUtils.colorToHSL(color, it) }
    private fun hue(color: Int): Float = hsl(color)[0]
    private fun saturation(color: Int): Float = hsl(color)[1]
    private fun lightness(color: Int): Float = hsl(color)[2]

    /** Cool violet band the sampled channel tints fold onto: 252..298 degrees (1 degree of slack). */
    private fun isTintFamily(color: Int): Boolean {
        val h = hue(color)
        return h >= Accent.ARC_START - 1f && h <= Accent.ARC_START + Accent.ARC_SPAN + 1f
    }

    @Test fun `the brand primary is liquid chrome, not a saturated hue`() {
        assertTrue("chrome must stay near-neutral", saturation(Accent.BRAND) * lightness(Accent.BRAND) < 0.35f)
        assertTrue("chrome must stay bright", lightness(Accent.BRAND) > 0.85f)
        assertEquals(0xFFFFFFFF.toInt(), Accent.BRAND_LIGHT)
        assertTrue("steel edge must be darker than chrome", lightness(Accent.BRAND_DEEP) < lightness(Accent.BRAND))
    }

    @Test fun `LIVE wears the amber accent so it reads warm against cold chrome`() {
        assertEquals(0xFFFFC46B.toInt(), Accent.LIVE)
        assertEquals(Accent.GOLD, Accent.LIVE)
        assertTrue(hue(Accent.LIVE) in 25f..45f)
    }

    @Test fun `the ground stays obsidian so chrome glass has something to reflect`() {
        assertEquals(0xFF08080C.toInt(), Accent.ABYSS)
        assertTrue(lightness(Accent.ABYSS) < 0.05f)
        assertTrue(lightness(Accent.SURFACE) < lightness(Accent.SURFACE_HI))
    }

    @Test fun `channel tints sampled from any hue stay in the violet band`() {
        val samples = listOf(0xFFFF0000.toInt(), 0xFF00FF00.toInt(), 0xFF0000FF.toInt(),
            0xFF00FFFF.toInt(), 0xFFE7B969.toInt(), 0xFF8178F5.toInt())
        for (sample in samples) {
            val tint = Accent.normalize(sample)
            assertTrue("sample ${Integer.toHexString(sample)} produced ${Integer.toHexString(tint)}",
                isTintFamily(tint))
        }
    }

    @Test fun `the hue projection covers the whole wheel without leaving the violet arc`() {
        for (degree in 0 until 360) {
            val projected = Accent.projectHue(degree.toFloat())
            assertTrue("hue $degree projected to $projected",
                projected >= Accent.ARC_START - 0.01f && projected <= Accent.ARC_START + Accent.ARC_SPAN + 0.01f)
        }
    }

    @Test fun `greyscale logos and missing logos fall back to the chrome brand`() {
        assertEquals(Accent.BRAND, Accent.normalize(null))
        assertEquals("a grey logo must not invent a hue", Accent.BRAND, Accent.normalize(0xFF808080.toInt()))
    }

    @Test fun `nameless-channel tints are stable and inside the violet band`() {
        val first = Accent.fromName("Sony YAY")
        assertEquals("the same name must always get the same tint", first, Accent.fromName("Sony YAY"))
        for (name in listOf("Sony YAY", "Star Sports", "Zee Cinema", "DD News", "MTV", "Cartoon Network")) {
            assertTrue("$name tinted outside the violet family", isTintFamily(Accent.fromName(name)))
        }
    }

    @Test fun `hero partners stay dark so the panel keeps depth`() {
        for (color in listOf(Accent.BRAND, Accent.BRAND_LIGHT, Accent.BRAND_DEEP)) {
            assertTrue("partner should stay dark for a gradient", lightness(Accent.partner(color)) <= 0.36f)
        }
    }

    @Test fun `the aurora runs chrome through violet mist into amber`() {
        val stops = Accent.aurora()
        assertEquals(3, stops.size)
        assertEquals(Accent.BRAND, stops[0])
        assertEquals(Accent.VIOLET, stops[1])
        assertEquals(Accent.GOLD, stops[2])
    }

    @Test fun `the wordmark runs white into liquid amber`() {
        assertArrayEquals(intArrayOf(0xFFFFFFFF.toInt(), 0xFFFFC46B.toInt()), Accent.WORDMARK_STOPS)
        assertEquals(Accent.BRAND, Accent.SIGNAL)
    }
}
