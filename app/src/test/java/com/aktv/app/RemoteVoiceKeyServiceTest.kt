package com.aktv.app

import android.view.KeyEvent
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RemoteVoiceKeyServiceTest {

    @Test
    fun `intercepts voice and search keys only on KEY_DOWN when STREAMR is foreground`() {
        val own = "com.akshansh.aktv"
        assertTrue(RemoteVoiceKeyService.shouldIntercept(KeyEvent.KEYCODE_VOICE_ASSIST, KeyEvent.ACTION_DOWN, own, own))
        assertTrue(RemoteVoiceKeyService.shouldIntercept(KeyEvent.KEYCODE_ASSIST, KeyEvent.ACTION_DOWN, own, own))
        assertTrue(RemoteVoiceKeyService.shouldIntercept(KeyEvent.KEYCODE_SEARCH, KeyEvent.ACTION_DOWN, own, own))

        // Ignore ACTION_UP
        assertFalse(RemoteVoiceKeyService.shouldIntercept(KeyEvent.KEYCODE_VOICE_ASSIST, KeyEvent.ACTION_UP, own, own))
        // Ignore other apps so Google Assistant still works everywhere else
        assertFalse(RemoteVoiceKeyService.shouldIntercept(KeyEvent.KEYCODE_VOICE_ASSIST, KeyEvent.ACTION_DOWN, "com.google.android.youtube.tv", own))
        assertFalse(RemoteVoiceKeyService.shouldIntercept(KeyEvent.KEYCODE_VOICE_ASSIST, KeyEvent.ACTION_DOWN, null, own))
        // Ignore unrelated keys
        assertFalse(RemoteVoiceKeyService.shouldIntercept(KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.ACTION_DOWN, own, own))
        assertFalse(RemoteVoiceKeyService.shouldIntercept(KeyEvent.KEYCODE_HOME, KeyEvent.ACTION_DOWN, own, own))
    }
}
