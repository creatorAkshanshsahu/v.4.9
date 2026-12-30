package com.aktv.app.sync

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class AudioSyncProcessorTest {

    private lateinit var processor: AudioSyncProcessor

    @Before
    fun setUp() {
        processor = AudioSyncProcessor()
        AudioSyncStore.clearAll(RuntimeEnvironment.getApplication())
    }

    private fun pcm16Buffer(frames: Int, channels: Int, fillValue: Short = 1000): ByteBuffer {
        val buf = ByteBuffer.allocateDirect(frames * channels * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (f in 0 until frames) {
            for (c in 0 until channels) {
                buf.putShort(fillValue)
            }
        }
        buf.flip()
        return buf
    }

    private fun pcmFloatBuffer(frames: Int, channels: Int, fillValue: Float = 0.5f): ByteBuffer {
        val buf = ByteBuffer.allocateDirect(frames * channels * 4).order(ByteOrder.LITTLE_ENDIAN)
        for (f in 0 until frames) {
            for (c in 0 until channels) {
                buf.putFloat(fillValue)
            }
        }
        buf.flip()
        return buf
    }

    @Test
    fun `offset clamps to valid range`() {
        processor.setOffsetMs(5_000L)
        assertEquals(AudioSyncProcessor.MAX_OFFSET_MS, processor.getOffsetMs())
        processor.setOffsetMs(-5_000L)
        assertEquals(AudioSyncProcessor.MIN_OFFSET_MS, processor.getOffsetMs())
        processor.setOffsetMs(75L)
        assertEquals(75L, processor.getOffsetMs())
    }

    @Test
    fun `passthrough and unsupported formats return NOT_SET`() {
        val ac3 = AudioFormat(48_000, 6, C.ENCODING_AC3)
        assertEquals(AudioFormat.NOT_SET, processor.configure(ac3))
        assertFalse(processor.isActive)

        val eac3Joc = AudioFormat(48_000, 6, C.ENCODING_E_AC3_JOC)
        assertEquals(AudioFormat.NOT_SET, processor.configure(eac3Joc))
        assertFalse(processor.isActive)

        val pcm24 = AudioFormat(48_000, 2, C.ENCODING_PCM_24BIT)
        assertEquals(AudioFormat.NOT_SET, processor.configure(pcm24))
        assertFalse(processor.isActive)
    }

    @Test
    fun `positive offset inserts frame-aligned silence before audio for stereo 5_1 and 7_1`() {
        for (channels in listOf(2, 6, 8)) {
            val p = AudioSyncProcessor()
            val fmt = AudioFormat(48_000, channels, C.ENCODING_PCM_16BIT)
            assertEquals(fmt, p.configure(fmt))
            p.flush()
            p.setOffsetMs(25L) // 1200 frames @ 48 kHz

            val input = pcm16Buffer(frames = 200, channels = channels, fillValue = 1234)
            p.queueInput(input)
            val silenceOut = p.output.order(ByteOrder.LITTLE_ENDIAN)
            assertEquals(1200 * channels * 2, silenceOut.remaining())
            assertEquals(0, silenceOut.remaining() % fmt.bytesPerFrame)
            while (silenceOut.hasRemaining()) {
                assertEquals(0.toShort(), silenceOut.short)
            }

            // Input buffer must still be intact and emitted on next call with micro-fade-in.
            assertEquals(200 * channels * 2, input.remaining())
            p.queueInput(input)
            val audioOut = p.output.order(ByteOrder.LITTLE_ENDIAN)
            assertEquals(200 * channels * 2, audioOut.remaining())
            assertEquals(0.toShort(), audioOut.getShort(0)) // fade starts at 0
            val lastSample = audioOut.getShort((200 * channels - 1) * 2)
            assertEquals(1234.toShort(), lastSample) // post-fade untouched
        }
    }

    @Test
    fun `negative offset drops frame-aligned leading PCM frames`() {
        val fmt = AudioFormat(48_000, 6, C.ENCODING_PCM_16BIT)
        processor.configure(fmt)
        processor.flush()
        processor.setOffsetMs(-25L) // drop 1200 frames @ 48 kHz

        val input = pcm16Buffer(frames = 1500, channels = 6, fillValue = 4000)
        processor.queueInput(input)
        val out = processor.output.order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(300 * fmt.bytesPerFrame, out.remaining())
        // First frame after drop should trigger fade-in starting at 0.
        assertEquals(0.toShort(), out.getShort(0))
        // Later frames after 64-frame micro-fade should equal original sample.
        assertEquals(4000.toShort(), out.getShort(100 * fmt.bytesPerFrame))
    }

    @Test
    fun `negative offset larger than single buffer drops across multiple queueInput calls`() {
        val fmt = AudioFormat(48_000, 2, C.ENCODING_PCM_16BIT)
        processor.configure(fmt)
        processor.flush()
        processor.setOffsetMs(-50L) // drop 2400 frames

        val chunk1 = pcm16Buffer(frames = 1000, channels = 2, fillValue = 500)
        processor.queueInput(chunk1)
        assertEquals(0, processor.output.remaining())

        val chunk2 = pcm16Buffer(frames = 1000, channels = 2, fillValue = 600)
        processor.queueInput(chunk2)
        assertEquals(0, processor.output.remaining())

        val chunk3 = pcm16Buffer(frames = 1000, channels = 2, fillValue = 700)
        processor.queueInput(chunk3)
        val out = processor.output.order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(600 * fmt.bytesPerFrame, out.remaining())
        // First surviving frame after multi-chunk drop fades in from 0; post-fade preserves sample.
        assertEquals(0.toShort(), out.getShort(0))
        assertEquals(700.toShort(), out.getShort(100 * fmt.bytesPerFrame))
    }

    @Test
    fun `pcm float micro-fade works cleanly after silence insertion`() {
        val fmt = AudioFormat(48_000, 2, C.ENCODING_PCM_FLOAT)
        assertEquals(fmt, processor.configure(fmt))
        processor.flush()
        processor.setOffsetMs(25L)

        val input = pcmFloatBuffer(frames = 200, channels = 2, fillValue = 0.8f)
        processor.queueInput(input)
        val silence = processor.output
        assertEquals(1200 * fmt.bytesPerFrame, silence.remaining())

        processor.queueInput(input)
        val out = processor.output.order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(200 * fmt.bytesPerFrame, out.remaining())
        assertEquals(0f, out.getFloat(0), 0.0001f)
        assertEquals(0.8f, out.getFloat(100 * fmt.bytesPerFrame), 0.0001f)
    }

    @Test
    fun `live offset reversal cancels delta cleanly without stuck state`() {
        val fmt = AudioFormat(48_000, 2, C.ENCODING_PCM_16BIT)
        processor.configure(fmt)
        processor.flush()
        processor.setOffsetMs(25L)
        processor.setOffsetMs(0L)

        val input = pcm16Buffer(frames = 200, channels = 2, fillValue = 999)
        processor.queueInput(input)
        val out = processor.output
        // Net delta is 0 -> exact passthrough length
        assertEquals(200 * fmt.bytesPerFrame, out.remaining())
    }

    @Test
    fun `flush re-arms offset and reset clears offset to zero`() {
        val fmt = AudioFormat(48_000, 2, C.ENCODING_PCM_16BIT)
        processor.configure(fmt)
        processor.flush()
        processor.setOffsetMs(25L)

        val input = pcm16Buffer(frames = 100, channels = 2, fillValue = 111)
        processor.queueInput(input)
        assertEquals(1200 * fmt.bytesPerFrame, processor.output.remaining())

        // Flush keeps requestedOffsetMs=25ms and re-arms silence insertion after seek.
        processor.flush()
        processor.queueInput(input)
        assertEquals(1200 * fmt.bytesPerFrame, processor.output.remaining())

        // Reset zeroes requestedOffsetMs.
        processor.reset()
        assertEquals(0L, processor.getOffsetMs())
    }

    @Test
    fun `concurrent offset updates from UI thread never throw or corrupt state`() {
        val fmt = AudioFormat(48_000, 6, C.ENCODING_PCM_16BIT)
        processor.configure(fmt)
        processor.flush()

        val exec = Executors.newFixedThreadPool(2)
        val done = CountDownLatch(2)
        exec.execute {
            try {
                for (i in 0 until 500) {
                    processor.setOffsetMs(((i % 10) - 5) * 25L)
                }
            } finally {
                done.countDown()
            }
        }
        exec.execute {
            try {
                for (i in 0 until 500) {
                    val buf = pcm16Buffer(frames = 64, channels = 6, fillValue = 100)
                    processor.queueInput(buf)
                    val out = processor.output
                    assertEquals(0, out.remaining() % fmt.bytesPerFrame)
                }
            } finally {
                done.countDown()
            }
        }
        assertTrue(done.await(5, TimeUnit.SECONDS))
        exec.shutdownNow()
    }

    @Test
    fun `framerate drift hint fires after 4 consecutive same-direction nudges and resets on flip`() {
        val hint = FramerateDriftHint(triggerConsecutiveSteps = 4)
        assertFalse(hint.recordAdjustment(25L))
        assertFalse(hint.recordAdjustment(25L))
        assertFalse(hint.recordAdjustment(25L))
        assertTrue(hint.recordAdjustment(25L))
        // Direction reversal resets streak.
        assertFalse(hint.recordAdjustment(-25L))
        assertFalse(hint.recordAdjustment(-25L))
        assertFalse(hint.recordAdjustment(0L))
        assertFalse(hint.recordAdjustment(-25L))
        assertTrue(hint.recordAdjustment(-25L))
        hint.reset()
        assertFalse(hint.recordAdjustment(-25L))
    }

    @Test
    fun `AudioSyncStore enforces precedence clamping listing and badge formatting`() {
        val ctx = RuntimeEnvironment.getApplication()
        val keyHi = AudioSyncStore.SyncKey("movie:100", "4KHub", "hi")
        val keyEn = AudioSyncStore.SyncKey("movie:100", "4KHub", "en")

        // Server default fallback + global output latency
        assertEquals(70L, AudioSyncStore.resolveOffsetMs(ctx, keyHi, outputLatencyMs = 20L, serverDefaultOffsetMs = 50L))

        // Saved global latency applies automatically
        AudioSyncStore.saveOutputLatencyMs(ctx, 25L)
        assertEquals(25L, AudioSyncStore.getOutputLatencyMs(ctx))

        // Server+lang override wins over serverDefaultOffsetMs
        AudioSyncStore.saveServerOffset(ctx, "4KHub", "hi", 100L)
        assertEquals(125L, AudioSyncStore.resolveOffsetMs(ctx, keyHi, serverDefaultOffsetMs = 50L))
        assertEquals(25L, AudioSyncStore.resolveOffsetMs(ctx, keyEn))

        // Exact title+server+lang wins over server+lang
        AudioSyncStore.saveTitleOffset(ctx, keyHi, -75L)
        assertEquals(-50L, AudioSyncStore.resolveOffsetMs(ctx, keyHi))
        assertEquals(mapOf("movie:100" to -75L), AudioSyncStore.savedTitleOffsets(ctx))

        // Clearing title offset falls back to server+lang
        AudioSyncStore.clearTitleOffset(ctx, keyHi)
        assertEquals(125L, AudioSyncStore.resolveOffsetMs(ctx, keyHi))

        // Clearing server offset falls back to global output latency
        AudioSyncStore.clearServerOffset(ctx, "4KHub", "hi")
        assertEquals(25L, AudioSyncStore.resolveOffsetMs(ctx, keyHi))

        // Extreme values clamp cleanly
        AudioSyncStore.saveTitleOffset(ctx, keyHi, 9_999L)
        assertEquals(AudioSyncProcessor.MAX_OFFSET_MS, AudioSyncStore.resolveOffsetMs(ctx, keyHi))

        assertEquals("0 ms · Synced", AudioSyncStore.formatBadge(0L))
        assertEquals("+75 ms (Delay audio)", AudioSyncStore.formatBadge(75L))
        assertEquals("-50 ms (Advance audio)", AudioSyncStore.formatBadge(-50L))

        AudioSyncStore.clearAll(ctx)
        assertTrue(AudioSyncStore.savedTitleOffsets(ctx).isEmpty())
    }

    @Test
    fun `baseOffsetFromTotal prevents compounding global output latency on repeated saves`() {
        val ctx = RuntimeEnvironment.getApplication()
        val key = AudioSyncStore.SyncKey("movie:42", "4KHub", "hi")
        AudioSyncStore.saveOutputLatencyMs(ctx, 50L)

        // Initial resolve with no title override yields global latency (+50 ms)
        val initial = AudioSyncStore.resolveOffsetMs(ctx, key)
        assertEquals(50L, initial)

        // User nudges +25 ms live (total = +75 ms) and saves title offset
        val totalAfterNudge = initial + 25L
        val baseToSave = AudioSyncStore.baseOffsetFromTotal(totalAfterNudge, AudioSyncStore.getOutputLatencyMs(ctx))
        assertEquals(25L, baseToSave)
        AudioSyncStore.saveTitleOffset(ctx, key, baseToSave)

        // Re-resolving must stay +75 ms (NOT +125 ms!)
        val reloaded = AudioSyncStore.resolveOffsetMs(ctx, key)
        assertEquals(75L, reloaded)

        // Re-saving without nudging must be idempotent (+25 ms base, +75 ms total)
        val baseOnSecondSave = AudioSyncStore.baseOffsetFromTotal(reloaded, AudioSyncStore.getOutputLatencyMs(ctx))
        assertEquals(25L, baseOnSecondSave)
        AudioSyncStore.saveTitleOffset(ctx, key, baseOnSecondSave)
        assertEquals(75L, AudioSyncStore.resolveOffsetMs(ctx, key))

        // Extreme values never overflow Long
        assertEquals(
            AudioSyncProcessor.MAX_OFFSET_MS,
            AudioSyncStore.resolveOffsetMs(ctx, key, outputLatencyMs = Long.MAX_VALUE, serverDefaultOffsetMs = Long.MAX_VALUE)
        )
        assertEquals(
            AudioSyncProcessor.MIN_OFFSET_MS,
            AudioSyncStore.baseOffsetFromTotal(Long.MIN_VALUE, Long.MAX_VALUE)
        )
    }

    @Test
    fun `savedTitleOffsets deterministically prefers non-zero calibrated offset over zero`() {
        val ctx = RuntimeEnvironment.getApplication()
        val keyEn = AudioSyncStore.SyncKey("movie:77", "4KHub", "en")
        val keyHi = AudioSyncStore.SyncKey("movie:77", "4KHub", "hi")
        val keyTa = AudioSyncStore.SyncKey("movie:77", "4KHub", "ta")

        AudioSyncStore.saveTitleOffset(ctx, keyEn, 0L)
        AudioSyncStore.saveTitleOffset(ctx, keyHi, 75L)
        AudioSyncStore.saveTitleOffset(ctx, keyTa, 0L)

        assertEquals(mapOf("movie:77" to 75L), AudioSyncStore.savedTitleOffsets(ctx))
    }

    @Test
    fun `micro-fade-in survives unaligned sub-frame buffer after silence insert`() {
        val fmt = AudioFormat(48_000, 2, C.ENCODING_PCM_16BIT) // 4 bytes/frame
        processor.configure(fmt)
        processor.flush()
        processor.setOffsetMs(25L) // 1200 frames silence

        val input = pcm16Buffer(frames = 200, channels = 2, fillValue = 2000)
        processor.queueInput(input)
        assertEquals(1200 * fmt.bytesPerFrame, processor.output.remaining())

        // Stray 2-byte partial frame (< 4 bytes/frame) emits nothing and must NOT swallow fade flag.
        val stray = ByteBuffer.allocateDirect(2)
        stray.put(0); stray.put(0); stray.flip()
        processor.queueInput(stray)
        assertEquals(0, processor.output.remaining())

        // First real audio buffer after stray still receives micro-fade-in starting at 0.
        processor.queueInput(input)
        val out = processor.output.order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(200 * fmt.bytesPerFrame, out.remaining())
        assertEquals(0.toShort(), out.getShort(0))
        assertEquals(2000.toShort(), out.getShort(100 * fmt.bytesPerFrame))
    }
}
