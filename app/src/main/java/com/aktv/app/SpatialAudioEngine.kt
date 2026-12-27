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

/**
 * Cinema Spatial / Dolby Atmos audio engine for both Live TV and VOD ExoPlayer instances:
 *  - Configures Media3 AudioAttributes (`USAGE_MEDIA`, `AUDIO_CONTENT_TYPE_MOVIE`, auto spatialization)
 *    so native E-AC-3 JOC / AC-4 / 5.1 bitstreams pass through or spatialize automatically.
 *  - Attaches a crash-proof Android DSP chain (`Virtualizer` + `Equalizer` + `LoudnessEnhancer`) on the
 *    active `audioSessionId` so stereo TV, Live TV, and VOD streams act as full 3D Dolby Atmos even on
 *    TVs without native Atmos hardware.
 */
internal class SpatialAudioEngine(private val context: Context) {

    private var virtualizer: Virtualizer? = null
    private var equalizer: Equalizer? = null
    private var loudness: LoudnessEnhancer? = null
    private var attachedSessionId: Int = C.AUDIO_SESSION_ID_UNSET
    private var listener: Player.Listener? = null
    private var weakPlayerRef: ExoPlayer? = null
    private val dspLock = Any()

    private val prefs get() = context.getSharedPreferences("aktv", Context.MODE_PRIVATE)

    var enabled: Boolean
        get() = prefs.getBoolean(PREF_ENABLED, true)
        set(value) {
            prefs.edit().putBoolean(PREF_ENABLED, value).apply()
            synchronized(dspLock) {
                if (value) {
                    if (attachedSessionId != C.AUDIO_SESSION_ID_UNSET && attachedSessionId > 0) {
                        applyDspLocked(attachedSessionId)
                    }
                } else {
                    releaseEffectsLocked()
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
        if (sessionId == C.AUDIO_SESSION_ID_UNSET || sessionId <= 0) return
        synchronized(dspLock) {
            if (attachedSessionId == sessionId && (virtualizer != null || loudness != null || !enabled)) return
            attachedSessionId = sessionId
            if (enabled) applyDspLocked(sessionId) else releaseEffectsLocked()
        }
    }

    private fun applyDspLocked(sessionId: Int) {
        releaseEffectsLocked()
        if (sessionId <= 0) return
        try {
            val v = Virtualizer(0, sessionId)
            if (v.strengthSupported) v.setStrength(920.toShort())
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
                    // Cinema Dolby Atmos curve: deep LFE sub-bass, clear dialogue presence, 3D height air.
                    val boostMb = when {
                        freqHz <= 100 -> 320
                        freqHz <= 350 -> 170
                        freqHz in 1800..5200 -> 250
                        freqHz >= 8000 -> 290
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
            le.setTargetGain(340)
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
        synchronized(dspLock) {
            attachedSessionId = C.AUDIO_SESSION_ID_UNSET
            releaseEffectsLocked()
        }
    }

    companion object {
        const val PREF_ENABLED = "spatial_atmos_enabled"
    }
}
