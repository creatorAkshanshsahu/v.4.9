package com.aktv.app.sync

import android.content.Context
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.roundToLong

/**
 * Open-source Media3 frame-accurate Audio/Video lip-sync offset processor.
 *
 * Background:
 *   Dual-audio Hindi/English releases on third-party/4K servers occasionally carry a constant
 *   header/PTS muxing drift between the Hindi dub track and the video stream (e.g., mismatched
 *   encoder priming delay of 40-350 ms). Progressive framerate mismatch (23.976 vs 24.000 fps,
 *   ~3.6 s/hr) cannot be fixed by a static offset and should be surfaced via [FramerateDriftHint].
 *
 * Design:
 *   - Positive [offsetMs] (+25 ms .. +2000 ms): Audio plays *later* (inserts zero-valued PCM frames
 *     of silence) to fix audio that arrives ahead of lips.
 *   - Negative [offsetMs] (-2000 ms .. -25 ms): Audio plays *earlier* (discards queued PCM frames)
 *     to fix audio that lags behind lips.
 *   - Thread-safe: caller/UI thread updates [requestedOffsetMs] via [AtomicLong]; playback/audio
 *     thread reads and applies deltas under [stateLock] (eliminates torn counter races).
 *   - Frame-aligned to `channelCount * bytesPerSample` so multi-channel PCM (stereo/5.1/7.1) is
 *     never phase-corrupted or cracked across channel boundaries.
 *   - Uses a reusable zero-filled [ByteArray] for bulk silence writes instead of per-byte loops.
 *   - Applies a 64-frame linear micro-fade at silence/drop boundaries (PCM-16 / PCM-Float) to
 *     suppress audible clicks/pops during live +/-25 ms calibration nudges.
 *   - Passthrough note: Non-PCM bitstreams (e.g., HDMI Dolby Atmos / E-AC-3 JOC passthrough) return
 *     [AudioFormat.NOT_SET]; sync correction on bitstreams requires forcing PCM decode fallback or
 *     sink-level AudioTrack timestamp compensation.
 *   - Zero external proprietary dependencies; integrates via `DefaultAudioSink.Builder` inside
 *     `NativePlaybackPolicy.renderers()`.
 */
@UnstableApi
class AudioSyncProcessor : BaseAudioProcessor() {

    private val requestedOffsetMs = AtomicLong(0L)
    private val stateLock = Any()

    // Guarded by stateLock; derived atomically from requestedOffsetMs on the audio thread.
    private var appliedOffsetSamples: Long = 0L
    private var pendingInsertSamples: Long = 0L
    private var pendingDropSamples: Long = 0L
    private var needsFadeInAfterGap: Boolean = false
    private var bytesPerFrame: Int = 0
    private var channelCount: Int = 0
    private var sampleRateHz: Int = 0
    private var encoding: Int = C.ENCODING_INVALID
    private var zeroBytes: ByteArray = EMPTY_BYTES

    fun setOffsetMs(offsetMs: Long) {
        requestedOffsetMs.set(offsetMs.coerceIn(MIN_OFFSET_MS, MAX_OFFSET_MS))
    }

    fun getOffsetMs(): Long = requestedOffsetMs.get()

    override fun onConfigure(inputAudioFormat: AudioFormat): AudioFormat {
        val supported = inputAudioFormat.encoding == C.ENCODING_PCM_16BIT ||
            inputAudioFormat.encoding == C.ENCODING_PCM_FLOAT
        synchronized(stateLock) {
            if (!supported || inputAudioFormat.bytesPerFrame <= 0 || inputAudioFormat.sampleRate <= 0) {
                bytesPerFrame = 0
                channelCount = 0
                sampleRateHz = 0
                encoding = C.ENCODING_INVALID
                return AudioFormat.NOT_SET
            }
            bytesPerFrame = inputAudioFormat.bytesPerFrame
            channelCount = inputAudioFormat.channelCount
            sampleRateHz = inputAudioFormat.sampleRate
            encoding = inputAudioFormat.encoding
            appliedOffsetSamples = 0L
            pendingInsertSamples = 0L
            pendingDropSamples = 0L
            needsFadeInAfterGap = false
            val needed = MAX_CHUNK_FRAMES * bytesPerFrame
            if (zeroBytes.size < needed) zeroBytes = ByteArray(needed)
            syncPendingDeltaLocked()
        }
        return inputAudioFormat
    }

    private fun syncPendingDeltaLocked() {
        if (sampleRateHz <= 0 || bytesPerFrame <= 0) return
        val targetSamples = ((requestedOffsetMs.get() * sampleRateHz.toDouble()) / 1000.0).roundToLong()
        val delta = targetSamples - appliedOffsetSamples
        if (delta == 0L) return

        if (delta > 0L) {
            pendingInsertSamples += delta
        } else {
            pendingDropSamples += abs(delta)
        }
        val cancel = minOf(pendingInsertSamples, pendingDropSamples)
        pendingInsertSamples -= cancel
        pendingDropSamples -= cancel
        appliedOffsetSamples = targetSamples
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        if (!inputBuffer.hasRemaining()) return

        val localBytesPerFrame: Int
        val localChannelCount: Int
        val localEncoding: Int
        val insertFrames: Int
        val dropFrames: Int
        val applyFadeIn: Boolean

        synchronized(stateLock) {
            if (bytesPerFrame <= 0) return
            syncPendingDeltaLocked()
            localBytesPerFrame = bytesPerFrame
            localChannelCount = channelCount
            localEncoding = encoding

            if (pendingInsertSamples > 0L) {
                insertFrames = pendingInsertSamples.coerceAtMost(MAX_CHUNK_FRAMES.toLong()).toInt()
                pendingInsertSamples -= insertFrames
                needsFadeInAfterGap = true
                dropFrames = 0
                applyFadeIn = false
            } else {
                insertFrames = 0
                val availableFrames = inputBuffer.remaining() / localBytesPerFrame
                if (pendingDropSamples > 0L) {
                    dropFrames = minOf(availableFrames.toLong(), pendingDropSamples).toInt()
                    pendingDropSamples -= dropFrames
                    val hasRemainingAfterDrop = availableFrames > dropFrames
                    if (pendingDropSamples == 0L && hasRemainingAfterDrop) {
                        applyFadeIn = true
                        needsFadeInAfterGap = false
                    } else {
                        applyFadeIn = false
                        needsFadeInAfterGap = true
                    }
                } else {
                    dropFrames = 0
                    applyFadeIn = needsFadeInAfterGap
                }
            }
        }

        // 1. Insert bulk zero-valued silence frames when audio must be delayed (+ms).
        if (insertFrames > 0) {
            val bytesToInsert = insertFrames * localBytesPerFrame
            val silence = replaceOutputBuffer(bytesToInsert)
            silence.put(zeroBytes, 0, bytesToInsert)
            silence.flip()
            return
        }

        // 2. Drop leading frame-aligned PCM frames when audio must be advanced (-ms).
        if (dropFrames > 0) {
            inputBuffer.position(inputBuffer.position() + dropFrames * localBytesPerFrame)
            if (!inputBuffer.hasRemaining()) return
        }

        // 3. Pass remaining frame-aligned PCM straight through.
        val remaining = inputBuffer.remaining()
        val alignedRemaining = remaining - (remaining % localBytesPerFrame)
        if (alignedRemaining <= 0) return

        // Only consume the pending fade-in once we actually emit surviving audio frames.
        if (applyFadeIn) {
            synchronized(stateLock) {
                needsFadeInAfterGap = false
            }
        }

        val out = replaceOutputBuffer(alignedRemaining)
        val startPos = out.position()
        val oldLimit = inputBuffer.limit()
        inputBuffer.limit(inputBuffer.position() + alignedRemaining)
        out.put(inputBuffer)
        inputBuffer.limit(oldLimit)
        out.flip()

        // 4. Short linear micro-fade immediately following a silence insert or frame drop.
        if (applyFadeIn && localChannelCount > 0) {
            applyMicroFadeIn(out, startPos, alignedRemaining / localBytesPerFrame, localChannelCount, localEncoding)
        }
    }

    private fun applyMicroFadeIn(
        buffer: ByteBuffer,
        startPos: Int,
        frameCount: Int,
        channels: Int,
        pcmEncoding: Int
    ) {
        val fadeFrames = minOf(frameCount, FADE_FRAMES)
        if (fadeFrames <= 1) return
        val prevOrder = buffer.order()
        buffer.order(ByteOrder.LITTLE_ENDIAN)
        try {
            when (pcmEncoding) {
                C.ENCODING_PCM_16BIT -> {
                    for (f in 0 until fadeFrames) {
                        val gain = f.toFloat() / fadeFrames.toFloat()
                        val frameOffset = startPos + f * channels * 2
                        for (c in 0 until channels) {
                            val idx = frameOffset + c * 2
                            val sample = buffer.getShort(idx)
                            buffer.putShort(idx, (sample * gain).toInt().toShort())
                        }
                    }
                }
                C.ENCODING_PCM_FLOAT -> {
                    for (f in 0 until fadeFrames) {
                        val gain = f.toFloat() / fadeFrames.toFloat()
                        val frameOffset = startPos + f * channels * 4
                        for (c in 0 until channels) {
                            val idx = frameOffset + c * 4
                            val sample = buffer.getFloat(idx)
                            buffer.putFloat(idx, sample * gain)
                        }
                    }
                }
            }
        } finally {
            buffer.order(prevOrder)
        }
    }

    override fun onFlush() {
        synchronized(stateLock) {
            appliedOffsetSamples = 0L
            pendingInsertSamples = 0L
            pendingDropSamples = 0L
            needsFadeInAfterGap = false
            syncPendingDeltaLocked()
        }
    }

    override fun onReset() {
        requestedOffsetMs.set(0L)
        synchronized(stateLock) {
            appliedOffsetSamples = 0L
            pendingInsertSamples = 0L
            pendingDropSamples = 0L
            needsFadeInAfterGap = false
            bytesPerFrame = 0
            channelCount = 0
            sampleRateHz = 0
            encoding = C.ENCODING_INVALID
            zeroBytes = EMPTY_BYTES
        }
    }

    companion object {
        const val MIN_OFFSET_MS = -2_000L
        const val MAX_OFFSET_MS = 2_000L
        const val STEP_MS = 25L // 0.60 frames @ 24fps
        private const val MAX_CHUNK_FRAMES = 2_048
        private const val FADE_FRAMES = 64 // ~1.3 ms @ 48 kHz
        private val EMPTY_BYTES = ByteArray(0)
    }
}

/**
 * Detects repeated user nudges in the same direction during a single session, flagging
 * progressive framerate mismatch (e.g., 23.976 vs 24.000 fps remux drift) vs fixed offset.
 */
class FramerateDriftHint(private val triggerConsecutiveSteps: Int = 4) {
    private var lastSign: Int = 0
    private var streak: Int = 0

    fun recordAdjustment(deltaMs: Long): Boolean {
        val sign = when {
            deltaMs > 0L -> 1
            deltaMs < 0L -> -1
            else -> return false
        }
        streak = if (sign == lastSign) streak + 1 else 1
        lastSign = sign
        return streak >= triggerConsecutiveSteps
    }

    fun reset() {
        lastSign = 0
        streak = 0
    }
}

/**
 * Persistent calibration store for AV sync offsets.
 * Precedence:
 *   1. User manual override for exact (titleId, serverKey, langCode)
 *   2. User manual override for (serverKey, langCode)
 *   3. Server-profile default priming offset
 *   4. Device Bluetooth / HDMI ARC output latency compensation (global)
 */
object AudioSyncStore {

    private const val PREF_NAME = "streamr_audio_sync"
    private const val KEY_GLOBAL_OUTPUT_LATENCY = "global_output_latency_ms"
    private val memCache = ConcurrentHashMap<String, Long>()

    data class SyncKey(
        val titleId: String,
        val serverKey: String,
        val languageCode: String
    )

    private fun titlePrefKey(key: SyncKey) = "t:${key.titleId}|s:${key.serverKey}|l:${key.languageCode}"
    private fun serverPrefKey(serverKey: String, languageCode: String) = "s:$serverKey|l:$languageCode"

    fun resolveOffsetMs(
        context: Context,
        key: SyncKey,
        outputLatencyMs: Long = getOutputLatencyMs(context),
        serverDefaultOffsetMs: Long = 0L
    ): Long {
        val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val exact = titlePrefKey(key)
        val serverLang = serverPrefKey(key.serverKey, key.languageCode)
        val base = when {
            memCache.containsKey(exact) -> memCache[exact] ?: 0L
            prefs.contains(exact) -> prefs.getLong(exact, 0L).also { memCache[exact] = it }
            memCache.containsKey(serverLang) -> memCache[serverLang] ?: 0L
            prefs.contains(serverLang) -> prefs.getLong(serverLang, 0L).also { memCache[serverLang] = it }
            else -> serverDefaultOffsetMs
        }
        val safeBase = base.coerceIn(AudioSyncProcessor.MIN_OFFSET_MS, AudioSyncProcessor.MAX_OFFSET_MS)
        val safeLatency = outputLatencyMs.coerceIn(AudioSyncProcessor.MIN_OFFSET_MS, AudioSyncProcessor.MAX_OFFSET_MS)
        return (safeBase + safeLatency).coerceIn(
            AudioSyncProcessor.MIN_OFFSET_MS,
            AudioSyncProcessor.MAX_OFFSET_MS
        )
    }

    /**
     * Extracts the per-title / per-server base offset from the live total processor offset so
     * saving never bakes global HDMI/BT output latency into a title/server entry and compounds it.
     */
    fun baseOffsetFromTotal(totalOffsetMs: Long, outputLatencyMs: Long): Long {
        val safeTotal = totalOffsetMs.coerceIn(AudioSyncProcessor.MIN_OFFSET_MS, AudioSyncProcessor.MAX_OFFSET_MS)
        val safeLatency = outputLatencyMs.coerceIn(AudioSyncProcessor.MIN_OFFSET_MS, AudioSyncProcessor.MAX_OFFSET_MS)
        return (safeTotal - safeLatency).coerceIn(
            AudioSyncProcessor.MIN_OFFSET_MS,
            AudioSyncProcessor.MAX_OFFSET_MS
        )
    }

    fun saveTitleOffset(context: Context, key: SyncKey, offsetMs: Long) {
        val clamped = offsetMs.coerceIn(AudioSyncProcessor.MIN_OFFSET_MS, AudioSyncProcessor.MAX_OFFSET_MS)
        val exact = titlePrefKey(key)
        memCache[exact] = clamped
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit().putLong(exact, clamped).apply()
    }

    fun clearTitleOffset(context: Context, key: SyncKey) {
        val exact = titlePrefKey(key)
        memCache.remove(exact)
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit().remove(exact).apply()
    }

    fun saveServerOffset(context: Context, serverKey: String, languageCode: String, offsetMs: Long) {
        val clamped = offsetMs.coerceIn(AudioSyncProcessor.MIN_OFFSET_MS, AudioSyncProcessor.MAX_OFFSET_MS)
        val key = serverPrefKey(serverKey, languageCode)
        memCache[key] = clamped
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit().putLong(key, clamped).apply()
    }

    fun clearServerOffset(context: Context, serverKey: String, languageCode: String) {
        val key = serverPrefKey(serverKey, languageCode)
        memCache.remove(key)
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit().remove(key).apply()
    }

    fun saveOutputLatencyMs(context: Context, latencyMs: Long) {
        val clamped = latencyMs.coerceIn(AudioSyncProcessor.MIN_OFFSET_MS, AudioSyncProcessor.MAX_OFFSET_MS)
        memCache[KEY_GLOBAL_OUTPUT_LATENCY] = clamped
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit().putLong(KEY_GLOBAL_OUTPUT_LATENCY, clamped).apply()
    }

    fun getOutputLatencyMs(context: Context): Long {
        memCache[KEY_GLOBAL_OUTPUT_LATENCY]?.let { return it }
        val stored = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getLong(KEY_GLOBAL_OUTPUT_LATENCY, 0L)
        memCache[KEY_GLOBAL_OUTPUT_LATENCY] = stored
        return stored
    }

    /** Returns deterministic map of persisted titleId -> saved offsetMs (non-zero wins over 0 ms). */
    fun savedTitleOffsets(context: Context): Map<String, Long> {
        val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val result = LinkedHashMap<String, Long>()
        for ((k, v) in prefs.all.entries.sortedBy { it.key }) {
            if (!k.startsWith("t:") || v !is Long) continue
            val titleId = k.removePrefix("t:").substringBefore("|s:")
            if (titleId.isBlank()) continue
            val prev = result[titleId]
            if (prev == null || (prev == 0L && v != 0L) || v != 0L) {
                result[titleId] = v
            }
        }
        return result
    }

    fun clearAll(context: Context) {
        memCache.clear()
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit().clear().apply()
    }

    fun formatBadge(offsetMs: Long): String = when {
        offsetMs == 0L -> "0 ms · Synced"
        offsetMs > 0L -> "+${offsetMs} ms (Delay audio)"
        else -> "${offsetMs} ms (Advance audio)"
    }
}
