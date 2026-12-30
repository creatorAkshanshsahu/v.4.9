package com.aktv.app.playback

import androidx.media3.exoplayer.DefaultLoadControl
import com.aktv.app.FrostMedia
import com.aktv.app.NativePlaybackPolicy
import com.aktv.app.sync.AudioSyncProcessor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class BufferingProfileTest {

    private fun readPrioritizeTime(loadControl: DefaultLoadControl): Boolean {
        val field = DefaultLoadControl::class.java.getDeclaredField("prioritizeTimeOverSizeThresholds")
        field.isAccessible = true
        return field.getBoolean(loadControl)
    }

    private fun readTargetBytes(loadControl: DefaultLoadControl): Int {
        val field = DefaultLoadControl::class.java.getDeclaredField("targetBufferBytesOverwrite")
        field.isAccessible = true
        return field.getInt(loadControl)
    }

    @Test
    fun `tierFor maps hardware profiles correctly`() {
        assertEquals(
            BufferingProfile.DeviceTier.CONSTRAINED_TV,
            BufferingProfile.tierFor(tv = true, constrainedTv = true)
        )
        assertEquals(
            BufferingProfile.DeviceTier.STANDARD_TV,
            BufferingProfile.tierFor(tv = true, constrainedTv = false)
        )
        assertEquals(
            BufferingProfile.DeviceTier.MOBILE_UNCONSTRAINED,
            BufferingProfile.tierFor(tv = false, constrainedTv = false)
        )
        assertEquals(
            BufferingProfile.DeviceTier.SAFE_COMPAT,
            BufferingProfile.tierFor(tv = true, constrainedTv = true, compatible = true)
        )
    }

    @Test
    fun `constrained TV enforces 14MB byte cap priority even on 4K UltraHD`() {
        val spec4k = BufferingProfile.specFor(BufferingProfile.DeviceTier.CONSTRAINED_TV, isUltraHd = true)
        assertEquals(14 * 1024 * 1024, spec4k.targetBufferBytes)
        assertFalse(spec4k.prioritizeTimeOverSizeThresholds)
        assertEquals(0, spec4k.backBufferMs)
        assertEquals(2160, spec4k.maxVideoHeight)
        assertTrue(spec4k.abrMinDurationToRetainAfterDiscardMs > spec4k.abrMaxDurationForDecreaseMs)

        val lc = BufferingProfile.buildLoadControl(spec4k)
        assertFalse(readPrioritizeTime(lc))
        assertEquals(14 * 1024 * 1024, readTargetBytes(lc))
        assertEquals(0L, lc.backBufferDurationUs)
    }

    @Test
    fun `fastPrefetchedStart reduces playback start buffer without changing cap`() {
        val normal = BufferingProfile.specFor(BufferingProfile.DeviceTier.CONSTRAINED_TV, fastPrefetchedStart = false)
        val fast = BufferingProfile.specFor(BufferingProfile.DeviceTier.CONSTRAINED_TV, fastPrefetchedStart = true)
        assertTrue(fast.bufferForPlaybackMs < normal.bufferForPlaybackMs)
        assertEquals(normal.targetBufferBytes, fast.targetBufferBytes)
    }

    @Test
    fun `all tiers keep abrMinDurationToRetainAfterDiscardMs distinct from decrease threshold`() {
        for (tier in BufferingProfile.DeviceTier.values()) {
            val spec = BufferingProfile.specFor(tier, isUltraHd = true)
            assertTrue("tier=$tier should retain >= 12s", spec.abrMinDurationToRetainAfterDiscardMs >= 12_000)
            assertTrue(
                "tier=$tier retain (${spec.abrMinDurationToRetainAfterDiscardMs}) should exceed decrease (${spec.abrMaxDurationForDecreaseMs})",
                spec.abrMinDurationToRetainAfterDiscardMs > spec.abrMaxDurationForDecreaseMs
            )
            assertNotNull(BufferingProfile.buildAbrFactory(spec))
            assertNotNull(BufferingProfile.buildLoadControl(spec))
        }
    }

    @Test
    fun `FrostMedia and NativePlaybackPolicy respect constrained TV byte ceiling`() {
        val tvProfile = NativePlaybackPolicy.profile(tv = true, lowMemory = false, compatible = false, requestedHeight = 2160)
        assertFalse(readPrioritizeTime(NativePlaybackPolicy.buffers(tvProfile, constrainedTv = true)))
        assertEquals(14 * 1024 * 1024, readTargetBytes(FrostMedia.ultraHdBuffers(tvProfile, constrainedTv = true)))
        assertFalse(readPrioritizeTime(FrostMedia.ultraHdBuffers(tvProfile, constrainedTv = true)))
        assertFalse(readPrioritizeTime(FrostMedia.buffers(tvProfile, constrainedTv = true)))
    }

    @Test
    fun `NativePlaybackPolicy renderers accepts AudioSyncProcessor cleanly`() {
        val ctx = RuntimeEnvironment.getApplication()
        val profile = NativePlaybackPolicy.profile(tv = true, lowMemory = false, compatible = false, requestedHeight = 1080)
        val processor = AudioSyncProcessor()
        val factory = NativePlaybackPolicy.renderers(ctx, profile, audioSyncProcessor = processor)
        assertNotNull(factory)
    }

    @Test
    fun `NativePlaybackPolicy tracks configures selector cleanly for constrained and standard TV`() {
        val ctx = RuntimeEnvironment.getApplication()
        val tvProfile = NativePlaybackPolicy.profile(tv = true, lowMemory = false, compatible = false, requestedHeight = 2160)
        val constrained = NativePlaybackPolicy.tracks(ctx, tvProfile, hindi = true, constrainedTv = true)
        val standard = NativePlaybackPolicy.tracks(ctx, tvProfile, hindi = false, constrainedTv = false)
        assertEquals(2160, constrained.parameters.maxVideoHeight)
        assertEquals(2160, standard.parameters.maxVideoHeight)
        assertTrue(constrained.parameters.preferredAudioLanguages.contains("hi"))
        constrained.release()
        standard.release()
    }
}
