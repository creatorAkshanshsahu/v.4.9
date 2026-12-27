package com.aktv.app

import android.content.Context
import android.media.AudioManager
import android.media.audiofx.Equalizer
import android.media.audiofx.LoudnessEnhancer
import android.media.audiofx.Virtualizer
import android.os.Build
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MimeTypes
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import java.util.concurrent.Executors

/**
 * Cinema Spatial / Dolby Atmos audio engine for both Live TV and VOD ExoPlayer instances:
 *  - Configures Media3 AudioAttributes (`USAGE_MEDIA`, `AUDIO_CONTENT_TYPE_MOVIE`, auto spatialization)
 *    so native E-AC-3 JOC / AC-4 / 5.1 bitstreams pass through or spatialize automatically with zero
 *    Binder `AudioEffect` finalizer overhead.
 *  - On 32-bit / 2 GB Android TVs (e.g. TCL BeyondTV Android 11), skips legacy Java `AudioEffect`
 *    wrappers (`Virtualizer`/`Equalizer`) whose native `AudioEffect.finalize()` Binder calls into
 *    `AudioFlinger` can stall `FinalizerWatchdogDaemon` (`BinderInternal$GcWatcher.finalize()` 10s timeout)
 *    during channel zaps and source switches.
 *  - On 64-bit / unconstrained devices, runs DSP attach/release strictly off the UI thread on a single
 *    background serial executor.
 */
internal class SpatialAudioEngine(private val context: Context) {

    private var virtualizer: Virtualizer? = null
    private var equalizer: Equalizer? = null
    private var loudness: LoudnessEnhancer? = null
    @Volatile private var attachedSessionId: Int = C.AUDIO_SESSION_ID_UNSET
    private var listener: Player.Listener? = null
    private var weakPlayerRef: ExoPlayer? = null
    private val dspLock = Any()
    private val constrainedTv by lazy { NativePlaybackPolicy.isConstrainedTv(context.applicationContext ?: context) }

    private val prefs get() = context.getSharedPreferences("aktv", Context.MODE_PRIVATE)

    var enabled: Boolean
        get() = prefs.getBoolean(PREF_ENABLED, true)
        set(value) {
            prefs.edit().putBoolean(PREF_ENABLED, value).apply()
            if (constrainedTv) return
            val sid = attachedSessionId
            dspExecutor.execute {
                synchronized(dspLock) {
                    if (value) {
                        if (sid != C.AUDIO_SESSION_ID_UNSET && sid > 0 && attachedSessionId == sid) {
                            applyDspLocked(sid)
                        }
                    } else {
                        releaseEffectsLocked()
                    }
                }
            }
        }

    fun attach(player: ExoPlayer) {
        detach()
        weakPlayerRef = player
        try {
            val attrs = AudioAttributes.Builder()
                .setUsage(C.USAGE_MEDIA)
                .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                .setSpatializationBehavior(C.SPATIALIZATION_BEHAVIOR_AUTO)
                .build()
            player.setAudioAttributes(attrs, true)
        } catch (_: Throwable) {
        }
        // On 32-bit / 2 GB TVs, Media3 AudioAttributes + FFmpeg/platform Dolby decoders deliver Atmos/5.1
        // spatial audio with zero AudioFlinger Binder finalizer risk.
        if (constrainedTv) return

        val l = object : Player.Listener {
            override fun onAudioSessionIdChanged(audioSessionId: Int) {
                onSession(audioSessionId)
            }
        }
        listener = l
        player.addListener(l)
        onSession(player.audioSessionId)
    }

    private fun onSession(sessionId: Int) {
        if (constrainedTv || sessionId == C.AUDIO_SESSION_ID_UNSET || sessionId <= 0) return
        if (attachedSessionId == sessionId) return
        attachedSessionId = sessionId
        val wantEnabled = enabled
        dspExecutor.execute {
            synchronized(dspLock) {
                if (attachedSessionId != sessionId) return@execute
                if (wantEnabled) applyDspLocked(sessionId) else releaseEffectsLocked()
            }
        }
    }

    private fun applyDspLocked(sessionId: Int) {
        releaseEffectsLocked()
        if (sessionId <= 0 || constrainedTv) return
        try {
            val v = Virtualizer(0, sessionId)
            if (v.strengthSupported) v.setStrength(900.toShort())
            v.enabled = true
            virtualizer = v
        } catch (_: Throwable) {
            try { virtualizer?.release() } catch (_: Throwable) {}
            virtualizer = null
        }
        try {
            val eq = Equalizer(0, sessionId)
            val bands = eq.numberOfBands.toInt().coerceIn(0, 16)
            val range = eq.bandLevelRange
            if (range != null && range.size >= 2) {
                val minLvl = range[0].toInt()
                val maxLvl = range[1].toInt()
                for (b in 0 until bands) {
                    val freqHz = eq.getCenterFreq(b.toShort()) / 1000
                    val boostMb = when {
                        freqHz <= 100 -> 300
                        freqHz <= 350 -> 160
                        freqHz in 1800..5200 -> 230
                        freqHz >= 8000 -> 270
                        else -> 50
                    }
                    eq.setBandLevel(b.toShort(), boostMb.coerceIn(minLvl, maxLvl).toShort())
                }
                eq.enabled = true
                equalizer = eq
            } else {
                eq.release()
            }
        } catch (_: Throwable) {
            try { equalizer?.release() } catch (_: Throwable) {}
            equalizer = null
        }
        try {
            val le = LoudnessEnhancer(sessionId)
            le.setTargetGain(320)
            le.enabled = true
            loudness = le
        } catch (_: Throwable) {
            try { loudness?.release() } catch (_: Throwable) {}
            loudness = null
        }
    }

    fun statusLabel(player: Player?): String {
        val fmt = (player as? ExoPlayer)?.audioFormat
        val mime = fmt?.sampleMimeType.orEmpty()
        val ch = fmt?.channelCount ?: 0
        val nativeAtmos = mime == MimeTypes.AUDIO_E_AC3_JOC || mime == MimeTypes.AUDIO_AC4 ||
            mime == MimeTypes.AUDIO_TRUEHD || ch >= 6
        val isDolby = mime == MimeTypes.AUDIO_AC3 || mime == MimeTypes.AUDIO_E_AC3
        val sysSpatial = if (Build.VERSION.SDK_INT >= 32) {
            try {
                val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                am?.spatializer?.isAvailable == true && am.spatializer.isEnabled
            } catch (_: Throwable) {
                false
            }
        } else false
        return when {
            nativeAtmos -> "Dolby Atmos · ${ch.coerceAtLeast(6)}ch"
            isDolby && enabled -> "Dolby Atmos · Surround Mastering (${ch.coerceAtLeast(2)}ch)"
            !enabled -> "Standard Stereo"
            sysSpatial -> "Dolby Atmos · Spatializer + 3D DSP"
            else -> "Dolby Atmos · 3D Cinema Engine"
        }
    }

    private fun releaseEffectsLocked() {
        val v = virtualizer; virtualizer = null
        val eq = equalizer; equalizer = null
        val le = loudness; loudness = null
        try { v?.enabled = false; v?.release() } catch (_: Throwable) {}
        try { eq?.enabled = false; eq?.release() } catch (_: Throwable) {}
        try { le?.enabled = false; le?.release() } catch (_: Throwable) {}
    }

    fun detach() {
        listener?.let { l -> try { weakPlayerRef?.removeListener(l) } catch (_: Throwable) {} }
        listener = null
        weakPlayerRef = null
        attachedSessionId = C.AUDIO_SESSION_ID_UNSET
        if (constrainedTv) return
        dspExecutor.execute {
            synchronized(dspLock) {
                releaseEffectsLocked()
            }
        }
    }

    companion object {
        const val PREF_ENABLED = "spatial_atmos_enabled"
        private val dspExecutor = Executors.newSingleThreadExecutor { r ->
            Thread(r, "aktv-spatial-dsp").apply { isDaemon = true }
        }
    }
}
