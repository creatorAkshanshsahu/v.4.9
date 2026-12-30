package com.aktv.app

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.speech.RecognizerIntent

/**
 * Shared voice-search helper for TV, tablet, and phone editions.
 *
 * Uses Android's standard `ACTION_RECOGNIZE_SPEECH` activity so no `RECORD_AUDIO` runtime permission
 * prompt is required and the system/Google TV/Alexa voice UI handles microphone capture natively.
 */
internal object VoiceSearchHelper {
    const val DEFAULT_PROMPT = "Say a movie, series, or live channel name"
    private const val MAX_RESULTS = 3
    private const val MAX_QUERY_LEN = 60
    private val TRAILING_PUNCT_RX = Regex("""[.,!?;:]+$""")

    fun buildIntent(prompt: String = DEFAULT_PROMPT, localeTag: String? = null): Intent =
        Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_PROMPT, prompt.ifBlank { DEFAULT_PROMPT })
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, MAX_RESULTS)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
            if (!localeTag.isNullOrBlank()) {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, localeTag)
            }
        }

    fun isAvailable(context: Context): Boolean = runCatching {
        val intent = buildIntent()
        val pm = context.packageManager
        val matches = pm.queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY)
        matches.isNotEmpty() || intent.resolveActivity(pm) != null
    }.getOrDefault(false)

    /** Returns the cleanest non-blank transcript from a speech-recognition result intent, or null. */
    fun extractBestQuery(data: Intent?): String? {
        val list = data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS) ?: return null
        return list.asSequence()
            .map { cleanQuery(it) }
            .firstOrNull { it.isNotEmpty() }
    }

    internal fun cleanQuery(raw: String?): String {
        if (raw.isNullOrBlank()) return ""
        return raw.trim()
            .replace(Regex("""\s+"""), " ")
            .replace(TRAILING_PUNCT_RX, "")
            .trim()
            .take(MAX_QUERY_LEN)
            .trimEnd()
    }

    fun unavailableMessage(): String =
        "Voice search isn't available on this device. Type with the on-screen keyboard instead."

    fun emptyResultMessage(): String =
        "Didn't catch that. Tap Voice to try again."
}
