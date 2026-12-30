package com.aktv.app

import android.content.Intent
import android.speech.RecognizerIntent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class VoiceSearchHelperTest {

    @Test
    fun buildIntent_configuresFreeFormSpeechPrompt() {
        val intent = VoiceSearchHelper.buildIntent("Find a film", "en-IN")
        assertEquals(RecognizerIntent.ACTION_RECOGNIZE_SPEECH, intent.action)
        assertEquals(
            RecognizerIntent.LANGUAGE_MODEL_FREE_FORM,
            intent.getStringExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL)
        )
        assertEquals("Find a film", intent.getStringExtra(RecognizerIntent.EXTRA_PROMPT))
        assertEquals("en-IN", intent.getStringExtra(RecognizerIntent.EXTRA_LANGUAGE))
        assertEquals(3, intent.getIntExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 0))
        assertFalse(intent.getBooleanExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true))
    }

    @Test
    fun extractBestQuery_cleansPunctuationAndWhitespace() {
        val data = Intent().apply {
            putStringArrayListExtra(
                RecognizerIntent.EXTRA_RESULTS,
                arrayListOf("   ", "Star   Sports 1...  ", "fallback")
            )
        }
        assertEquals("Star Sports 1", VoiceSearchHelper.extractBestQuery(data))
    }

    @Test
    fun extractBestQuery_returnsNullForMissingOrBlankResults() {
        assertNull(VoiceSearchHelper.extractBestQuery(null))
        assertNull(VoiceSearchHelper.extractBestQuery(Intent()))
        val empty = Intent().apply {
            putStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS, arrayListOf("", "  "))
        }
        assertNull(VoiceSearchHelper.extractBestQuery(empty))
    }

    @Test
    fun cleanQuery_capsLengthAndStripsTrailingPunctuation() {
        val longRaw = "a".repeat(120) + "?!"
        val cleaned = VoiceSearchHelper.cleanQuery(longRaw)
        assertEquals(60, cleaned.length)
        assertTrue(cleaned.all { it == 'a' })
        val boundarySpace = "a".repeat(59) + " word"
        assertEquals("a".repeat(59), VoiceSearchHelper.cleanQuery(boundarySpace))
    }

    @Test
    fun isAvailable_falseWhenNoSpeechActivityRegistered() {
        val ctx = RuntimeEnvironment.getApplication()
        assertFalse(VoiceSearchHelper.isAvailable(ctx))
    }
}
