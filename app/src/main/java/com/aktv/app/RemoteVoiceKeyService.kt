package com.aktv.app

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent

/**
 * Opt-in AccessibilityService that routes TV remote mic/search buttons
 * (`KEYCODE_VOICE_ASSIST`, `KEYCODE_ASSIST`, `KEYCODE_SEARCH`) straight to
 * STREAMR's in-app voice search — ONLY while STREAMR is the foreground app.
 *
 * Every other app (YouTube, Netflix, JioHotstar, Home Launcher) keeps normal
 * Google Assistant behavior. This service never inspects or stores window
 * content (`canRetrieveWindowContent="false"`).
 */
class RemoteVoiceKeyService : AccessibilityService() {

    @Volatile
    private var foregroundPackage: String? = null

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event?.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            val pkg = event.packageName?.toString()
            if (!pkg.isNullOrBlank()) {
                foregroundPackage = pkg
            }
        }
    }

    override fun onInterrupt() = Unit

    override fun onKeyEvent(event: KeyEvent?): Boolean {
        if (event == null) return false
        if (!shouldIntercept(event.keyCode, event.action, foregroundPackage, packageName)) {
            return false
        }
        val intent = Intent(this, MainActivity::class.java).apply {
            action = Intent.ACTION_VOICE_COMMAND
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        runCatching { startActivity(intent) }
        return true
    }

    internal companion object {
        fun isVoiceKey(keyCode: Int): Boolean =
            keyCode == KeyEvent.KEYCODE_VOICE_ASSIST ||
                keyCode == KeyEvent.KEYCODE_ASSIST ||
                keyCode == KeyEvent.KEYCODE_SEARCH

        fun shouldIntercept(
            keyCode: Int,
            action: Int,
            foregroundPackage: String?,
            ownPackage: String
        ): Boolean =
            action == KeyEvent.ACTION_DOWN &&
                isVoiceKey(keyCode) &&
                !foregroundPackage.isNullOrBlank() &&
                foregroundPackage == ownPackage
    }
}
