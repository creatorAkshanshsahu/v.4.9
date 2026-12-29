package com.aktv.app

import androidx.core.graphics.ColorUtils
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** STREAMR Prism Cinema: obsidian slate ground, electric cyan, royal blue, and violet accents. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class AccentIdentityTest {

    private fun hsl(color: Int): FloatArray = FloatArray(3).also { ColorUtils.colorToHSL(color, it) }
    private fun hue(color: Int): Float = hsl(color)[0]
    private fun saturation(color: Int): Float = hsl(color)[1]
    private fun lightness(color: Int): Float = hsl(color)[2]

    /** Subtle Titanium-Slate band the sampled channel tints fold onto: 205..240 degrees (1 degree slack). */
    private fun isTintFamily(color: Int): Boolean {
        val h = hue(color)
        return h >= Accent.ARC_START - 1f && h <= Accent.ARC_START + Accent.ARC_SPAN + 1f
    }

    @Test fun `the brand primary is electric cyan with sky cyan highlight and royal blue edge`() {
        assertEquals(0xFF00E5FF.toInt(), Accent.BRAND)
        assertTrue("electric cyan must be saturated", saturation(Accent.BRAND) > 0.75f)
        assertEquals(0xFF38BDF8.toInt(), Accent.BRAND_LIGHT)
        assertEquals(0xFF3B82F6.toInt(), Accent.BRAND_DEEP)
    }

    @Test fun `LIVE wears crisp sky cyan over obsidian with ruby LIVE_DOT and amber semantic GOLD`() {
        assertEquals(0xFF38BDF8.toInt(), Accent.LIVE)
        assertEquals(0xFFFF3B5C.toInt(), Accent.LIVE_DOT)
        assertEquals(0xFFF5B942.toInt(), Accent.GOLD)
        assertTrue(hue(Accent.LIVE) in 190f..210f)
    }

    @Test fun `the ground stays deep obsidian slate so glass cards have contrast`() {
        assertEquals(0xFF06080E.toInt(), Accent.ABYSS)
        assertTrue(lightness(Accent.ABYSS) < 0.05f)
        assertTrue(lightness(Accent.SURFACE) < lightness(Accent.SURFACE_HI))
    }

    @Test fun `channel tints sampled from any hue stay in the midnight indigo band`() {
        val samples = listOf(0xFFFF0000.toInt(), 0xFF00FF00.toInt(), 0xFF0000FF.toInt(),
            0xFF00FFFF.toInt(), 0xFFE7B969.toInt(), 0xFF8178F5.toInt())
        for (sample in samples) {
            val tint = Accent.normalize(sample)
            assertTrue("sample ${Integer.toHexString(sample)} produced ${Integer.toHexString(tint)}",
                isTintFamily(tint))
        }
    }

    @Test fun `the hue projection covers the whole wheel without leaving the sapphire-indigo arc`() {
        for (degree in 0 until 360) {
            val projected = Accent.projectHue(degree.toFloat())
            assertTrue("hue $degree projected to $projected",
                projected >= Accent.ARC_START - 0.01f && projected <= Accent.ARC_START + Accent.ARC_SPAN + 0.01f)
        }
    }

    @Test fun `greyscale logos and missing logos fall back to cinema crimson`() {
        assertEquals(Accent.BRAND, Accent.normalize(null))
        assertEquals("a grey logo must not invent a hue", Accent.BRAND, Accent.normalize(0xFF808080.toInt()))
    }

    @Test fun `nameless-channel tints are stable and inside the sapphire-indigo band`() {
        val first = Accent.fromName("Sony YAY")
        assertEquals("the same name must always get the same tint", first, Accent.fromName("Sony YAY"))
        for (name in listOf("Sony YAY", "Star Sports", "Zee Cinema", "DD News", "MTV", "Cartoon Network")) {
            assertTrue("$name tinted outside the indigo family", isTintFamily(Accent.fromName(name)))
        }
    }

    @Test fun `hero partners stay dark so the panel keeps depth`() {
        for (color in listOf(Accent.BRAND, Accent.BRAND_LIGHT, Accent.BRAND_DEEP)) {
            assertTrue("partner should stay dark for a gradient", lightness(Accent.partner(color)) <= 0.36f)
        }
    }

    @Test fun `the aurora runs electric cyan through royal blue into electric violet`() {
        val stops = Accent.aurora()
        assertEquals(3, stops.size)
        assertEquals(Accent.BRAND, stops[0])
        assertEquals(Accent.BRAND_DEEP, stops[1])
        assertEquals(Accent.VIOLET, stops[2])
    }

    @Test fun `the wordmark runs pearl white through sky cyan into electric violet`() {
        assertArrayEquals(intArrayOf(0xFFFFFFFF.toInt(), 0xFF38BDF8.toInt(), 0xFF8B5CF6.toInt()), Accent.WORDMARK_STOPS)
        assertEquals(Accent.BRAND_LIGHT, Accent.SIGNAL)
    }
}
