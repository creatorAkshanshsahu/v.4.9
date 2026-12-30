package com.aktv.app

import androidx.core.graphics.ColorUtils
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** STREAMR Aura Cinema: carbon obsidian ground, champagne gold, burnished bronze, and molten coral accents. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class AccentIdentityTest {

    private fun hsl(color: Int): FloatArray = FloatArray(3).also { ColorUtils.colorToHSL(color, it) }
    private fun hue(color: Int): Float = hsl(color)[0]
    private fun saturation(color: Int): Float = hsl(color)[1]
    private fun lightness(color: Int): Float = hsl(color)[2]

    /** Warm amber-bronze-champagne band the sampled channel tints fold onto: 24..54 degrees (1 degree slack). */
    private fun isTintFamily(color: Int): Boolean {
        val h = hue(color)
        return h >= Accent.ARC_START - 1f && h <= Accent.ARC_START + Accent.ARC_SPAN + 1f
    }

    @Test fun `the brand primary is champagne gold with ivory gold highlight and burnished bronze edge`() {
        assertEquals(0xFFE8B86D.toInt(), Accent.BRAND)
        assertTrue("champagne gold must be saturated", saturation(Accent.BRAND) > 0.65f)
        assertEquals(0xFFF5D69B.toInt(), Accent.BRAND_LIGHT)
        assertEquals(0xFFC98A3E.toInt(), Accent.BRAND_DEEP)
    }

    @Test fun `LIVE wears ivory gold over obsidian with crimson LIVE_DOT and champagne GOLD`() {
        assertEquals(0xFFF5D69B.toInt(), Accent.LIVE)
        assertEquals(0xFFFF4757.toInt(), Accent.LIVE_DOT)
        assertEquals(0xFFE8B86D.toInt(), Accent.GOLD)
        assertTrue(hue(Accent.LIVE) in 30f..48f)
    }

    @Test fun `the ground stays carbon obsidian so glass cards have contrast`() {
        assertEquals(0xFF070709.toInt(), Accent.ABYSS)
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

    @Test fun `the aurora runs champagne gold through burnished bronze into molten coral`() {
        val stops = Accent.aurora()
        assertEquals(3, stops.size)
        assertEquals(Accent.BRAND, stops[0])
        assertEquals(Accent.BRAND_DEEP, stops[1])
        assertEquals(Accent.VIOLET, stops[2])
    }

    @Test fun `the wordmark runs pearl white through ivory gold into burnished bronze`() {
        assertArrayEquals(intArrayOf(0xFFFFFFFF.toInt(), 0xFFF5D69B.toInt(), 0xFFC98A3E.toInt()), Accent.WORDMARK_STOPS)
        assertEquals(Accent.BRAND_LIGHT, Accent.SIGNAL)
    }

    @Test fun `muted and faint text colors pass WCAG AA 4_5 contrast on obsidian and surface`() {
        assertTrue("FlixColors.MUTED on ABYSS must be >= 4.5:1", ColorUtils.calculateContrast(FlixColors.MUTED, Accent.ABYSS) >= 4.5)
        assertTrue("FlixColors.MUTED on SURFACE must be >= 4.5:1", ColorUtils.calculateContrast(FlixColors.MUTED, Accent.SURFACE) >= 4.5)
        assertTrue("Accent.FAINT on ABYSS must be >= 4.5:1", ColorUtils.calculateContrast(Accent.FAINT, Accent.ABYSS) >= 4.5)
        assertTrue("Accent.FAINT on SURFACE must be >= 4.5:1", ColorUtils.calculateContrast(Accent.FAINT, Accent.SURFACE) >= 4.5)
        assertTrue("Accent.DIM on SURFACE_HI must be >= 4.5:1", ColorUtils.calculateContrast(Accent.DIM, Accent.SURFACE_HI) >= 4.5)
    }
}
