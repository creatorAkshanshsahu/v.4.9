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
 *  - Attaches a safe Android DSP chain (`Virtualizer` + `Equalizer` + `LoudnessEnhancer`) on the
 *    active `audioSessionId` so stereo TV, Live TV, and VOD streams gain 3D spatial depth, cinema
 *    sub-bass, and dialogue clarity.
 */
internal class SpatialAudioEngine(private val context: Context) {

    private var virtualizer: Virtualizer? = null
    private var equalizer: Equalizer? = null
    private var loudness: LoudnessEnhancer? = null
    private var attachedSessionId: Int = C.AUDIO_SESSION_ID_UNSET
    private var listener: Player.Listener? = null
    private var weakPlayerRef: ExoPlayer? = null

    private val prefs get() = context.getSharedPreferences("aktv", Context.MODE_PRIVATE)

    var enabled: Boolean
        get() = prefs.getBoolean(PREF_ENABLED, true)
        set(value) {
            prefs.edit().putBoolean(PREF_ENABLED, value).apply()
            if (value) {
                if (attachedSessionId != C.AUDIO_SESSION_ID_UNSET && attachedSessionId != 0) {
                    applyDsp(attachedSessionId)
                }
            } else {
                releaseEffects()
            }
        }

    fun attach(player: ExoPlayer) {
        detach()
        weakPlayerRef = player
        runCatching {
            val attrs = AudioAttributes.Builder()
                .setUsage(C.USAGE_MEDIA)
                .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                .setSpatializationBehavior(C.SPATIALIZATION_BEHAVIOR_AUTO)
                .build()
            player.setAudioAttributes(attrs, true)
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
        if (sessionId == C.AUDIO_SESSION_ID_UNSET || sessionId == 0) return
        if (attachedSessionId == sessionId && (virtualizer != null || !enabled)) return
        attachedSessionId = sessionId
        if (enabled) applyDsp(sessionId) else releaseEffects()
    }

    private fun applyDsp(sessionId: Int) {
        releaseEffects()
        runCatching {
            val v = Virtualizer(0, sessionId).apply {
                if (strengthSupported) setStrength(900.toShort())
                enabled = true
            }
            virtualizer = v
        }
        runCatching {
            val eq = Equalizer(0, sessionId).apply {
                val bands = numberOfBands.toInt()
                val range = bandLevelRange
                val minLvl = range[0].toInt()
                val maxLvl = range[1].toInt()
                for (b in 0 until bands) {
                    val freqHz = getCenterFreq(b.toShort()) / 1000
                    // Cinema Atmos curve: warm sub-bass, clean mids, crisp dialogue & height air.
                    val boostMb = when {
                        freqHz <= 100 -> 320
                        freqHz <= 350 -> 180
                        freqHz in 2000..5000 -> 240
                        freqHz >= 8000 -> 280
                        else -> 40
                    }
                    setBandLevel(b.toShort(), boostMb.coerceIn(minLvl, maxLvl).toShort())
                }
                enabled = true
            }
            equalizer = eq
        }
        runCatching {
            val le = LoudnessEnhancer(sessionId).apply {
                setTargetGain(360)
                enabled = true
            }
            loudness = le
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
            runCatching {
                val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                am?.spatializer?.isAvailable == true && am.spatializer.isEnabled
            }.getOrDefault(false)
        } else false
        return when {
            nativeAtmos -> "Dolby Atmos · ${ch.coerceAtLeast(6)}ch"
            isDolby && enabled -> "Dolby -> Atmos DSP · ${ch.coerceAtLeast(2)}ch"
            !enabled -> "Standard Stereo"
            sysSpatial -> "Spatial Atmos + DSP"
            else -> "Dolby Atmos DSP"
        }
    }

    private fun releaseEffects() {
        runCatching { virtualizer?.release() }; virtualizer = null
        runCatching { equalizer?.release() }; equalizer = null
        runCatching { loudness?.release() }; loudness = null
    }

    fun detach() {
        listener?.let { l -> runCatching { weakPlayerRef?.removeListener(l) } }
        listener = null
        weakPlayerRef = null
        attachedSessionId = C.AUDIO_SESSION_ID_UNSET
        releaseEffects()
    }

    companion object {
        private const val PREF_ENABLED = "spatial_atmos_enabled"
    }
}
