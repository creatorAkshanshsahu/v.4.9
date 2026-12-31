package com.aktv.app

import android.view.KeyEvent
import com.aktv.app.RemoteVoiceKeyService.KeyDecision
import com.aktv.app.RemoteVoiceKeyService.VoiceKeyStateTracker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RemoteVoiceKeyServiceTest {

    private val own = "com.akshansh.aktv"

    @Test
    fun `intercepts voice and search keys only on KEY_DOWN when STREAMR is foreground`() {
        assertTrue(RemoteVoiceKeyService.shouldIntercept(KeyEvent.KEYCODE_VOICE_ASSIST, KeyEvent.ACTION_DOWN, own, own))
        assertTrue(RemoteVoiceKeyService.shouldIntercept(KeyEvent.KEYCODE_ASSIST, KeyEvent.ACTION_DOWN, own, own))
        assertTrue(RemoteVoiceKeyService.shouldIntercept(KeyEvent.KEYCODE_SEARCH, KeyEvent.ACTION_DOWN, own, own))

        // Legacy shouldIntercept only flags ACTION_DOWN
        assertFalse(RemoteVoiceKeyService.shouldIntercept(KeyEvent.KEYCODE_VOICE_ASSIST, KeyEvent.ACTION_UP, own, own))
        // Ignore other apps so Google Assistant still works everywhere else
        assertFalse(RemoteVoiceKeyService.shouldIntercept(KeyEvent.KEYCODE_VOICE_ASSIST, KeyEvent.ACTION_DOWN, "com.google.android.youtube.tv", own))
        assertFalse(RemoteVoiceKeyService.shouldIntercept(KeyEvent.KEYCODE_VOICE_ASSIST, KeyEvent.ACTION_DOWN, null, own))
        // Ignore unrelated keys
        assertFalse(RemoteVoiceKeyService.shouldIntercept(KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.ACTION_DOWN, own, own))
        assertFalse(RemoteVoiceKeyService.shouldIntercept(KeyEvent.KEYCODE_HOME, KeyEvent.ACTION_DOWN, own, own))
    }

    @Test
    fun `consumes matching ACTION_UP and repeats without launching twice`() {
        val tracker = VoiceKeyStateTracker()

        // Initial press on Jio remote mic button -> launch once & consume
        assertEquals(
            KeyDecision.CONSUME_AND_LAUNCH,
            tracker.onKey(KeyEvent.KEYCODE_VOICE_ASSIST, KeyEvent.ACTION_DOWN, 0, true, own, own)
        )
        // Held-key repeat -> consume only (no second launch)
        assertEquals(
            KeyDecision.CONSUME_ONLY,
            tracker.onKey(KeyEvent.KEYCODE_VOICE_ASSIST, KeyEvent.ACTION_DOWN, 1, true, own, own)
        )
        // Matching ACTION_UP -> MUST consume so PhoneWindowManager does not launch Google Assistant
        assertEquals(
            KeyDecision.CONSUME_ONLY,
            tracker.onKey(KeyEvent.KEYCODE_VOICE_ASSIST, KeyEvent.ACTION_UP, 0, true, own, own)
        )
        // Stray second ACTION_UP -> pass through
        assertEquals(
            KeyDecision.PASS,
            tracker.onKey(KeyEvent.KEYCODE_VOICE_ASSIST, KeyEvent.ACTION_UP, 0, true, own, own)
        )
        // Unpaired ACTION_UP without prior intercepted ACTION_DOWN -> pass through
        assertEquals(
            KeyDecision.PASS,
            tracker.onKey(KeyEvent.KEYCODE_ASSIST, KeyEvent.ACTION_UP, 0, true, own, own)
        )
    }

    @Test
    fun `in-process foreground signal overrides overwritten systemui package and null`() {
        val tracker = VoiceKeyStateTracker()

        // Volume bar / toast overwrote foregroundPackage with com.android.systemui while STREAMR is resumed
        assertEquals(
            KeyDecision.CONSUME_AND_LAUNCH,
            tracker.onKey(KeyEvent.KEYCODE_ASSIST, KeyEvent.ACTION_DOWN, 0, true, "com.android.systemui", own)
        )
        assertEquals(
            KeyDecision.CONSUME_ONLY,
            tracker.onKey(KeyEvent.KEYCODE_ASSIST, KeyEvent.ACTION_UP, 0, false, "com.android.systemui", own)
        )

        // Service bound while STREAMR already resumed (foregroundPackage still null)
        assertEquals(
            KeyDecision.CONSUME_AND_LAUNCH,
            tracker.onKey(KeyEvent.KEYCODE_SEARCH, KeyEvent.ACTION_DOWN, 0, true, null, own)
        )
        assertEquals(
            KeyDecision.CONSUME_ONLY,
            tracker.onKey(KeyEvent.KEYCODE_SEARCH, KeyEvent.ACTION_UP, 0, true, null, own)
        )

        // User left STREAMR; stale foregroundPackage == own must NOT swallow Google Assistant
        assertEquals(
            KeyDecision.PASS,
            tracker.onKey(KeyEvent.KEYCODE_VOICE_ASSIST, KeyEvent.ACTION_DOWN, 0, false, own, own)
        )

        // Fallback when lifecycle signal is null uses foregroundPackage == own
        assertEquals(
            KeyDecision.CONSUME_AND_LAUNCH,
            tracker.onKey(KeyEvent.KEYCODE_VOICE_ASSIST, KeyEvent.ACTION_DOWN, 0, null, own, own)
        )
        assertEquals(
            KeyDecision.CONSUME_ONLY,
            tracker.onKey(KeyEvent.KEYCODE_VOICE_ASSIST, KeyEvent.ACTION_UP, 0, null, "com.android.systemui", own)
        )
    }

    @Test
    fun `rejects Android TV stub accessibility targets and accepts real settings`() {
        assertFalse(
            RemoteVoiceKeyService.isUsableAccessibilityTarget(
                "com.google.android.tv.frameworkpackagestubs",
                "com.google.android.tv.frameworkpackagestubs.Stubs\$SettingsStub"
            )
        )
        assertFalse(
            RemoteVoiceKeyService.isUsableAccessibilityTarget(
                "com.android.tv.settings",
                "com.android.tv.settings.EmptyStubActivity"
            )
        )
        assertFalse(RemoteVoiceKeyService.isUsableAccessibilityTarget(null, null))
        assertFalse(RemoteVoiceKeyService.isUsableAccessibilityTarget("", "SomeActivity"))
        assertTrue(
            RemoteVoiceKeyService.isUsableAccessibilityTarget(
                "com.android.settings",
                "com.android.settings.Settings\$AccessibilitySettingsActivity"
            )
        )
    }
}
