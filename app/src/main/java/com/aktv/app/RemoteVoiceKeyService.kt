package com.aktv.app

import android.accessibilityservice.AccessibilityService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import android.widget.Toast
import java.util.concurrent.ConcurrentHashMap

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

    private val keyTracker = VoiceKeyStateTracker()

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
        val decision = keyTracker.onKey(
            keyCode = event.keyCode,
            action = event.action,
            repeatCount = event.repeatCount,
            isAppInForeground = StreamrApp.foregroundStateForService(),
            foregroundPackage = foregroundPackage,
            ownPackage = packageName
        )
        return when (decision) {
            KeyDecision.PASS -> false
            KeyDecision.CONSUME_ONLY -> true
            KeyDecision.CONSUME_AND_LAUNCH -> {
                val intent = Intent(this, MainActivity::class.java).apply {
                    action = Intent.ACTION_VOICE_COMMAND
                    addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or
                            Intent.FLAG_ACTIVITY_CLEAR_TOP or
                            Intent.FLAG_ACTIVITY_SINGLE_TOP
                    )
                }
                runCatching { startActivity(intent) }
                true
            }
        }
    }

    internal enum class KeyDecision {
        PASS,
        CONSUME_ONLY,
        CONSUME_AND_LAUNCH
    }

    /**
     * Tracks intercepted `ACTION_DOWN` voice keys so their matching `ACTION_UP`
     * (and any held-key repeats) are also consumed without leaking to Android TV's
     * PhoneWindowManager (which triggers Google Assistant on key release for BLE remotes)
     * and without launching voice search more than once.
     */
    internal class VoiceKeyStateTracker {
        private val interceptedDownKeys = ConcurrentHashMap.newKeySet<Int>()

        fun onKey(
            keyCode: Int,
            action: Int,
            repeatCount: Int = 0,
            isAppInForeground: Boolean? = null,
            foregroundPackage: String?,
            ownPackage: String
        ): KeyDecision {
            if (!isVoiceKey(keyCode)) return KeyDecision.PASS
            return when (action) {
                KeyEvent.ACTION_DOWN -> {
                    val fg = isForeground(isAppInForeground, foregroundPackage, ownPackage)
                    if (fg) {
                        if (repeatCount == 0 && interceptedDownKeys.add(keyCode)) {
                            KeyDecision.CONSUME_AND_LAUNCH
                        } else {
                            KeyDecision.CONSUME_ONLY
                        }
                    } else if (keyCode in interceptedDownKeys) {
                        KeyDecision.CONSUME_ONLY
                    } else {
                        KeyDecision.PASS
                    }
                }
                KeyEvent.ACTION_UP -> {
                    if (interceptedDownKeys.remove(keyCode)) {
                        KeyDecision.CONSUME_ONLY
                    } else {
                        KeyDecision.PASS
                    }
                }
                else -> KeyDecision.PASS
            }
        }
    }

    internal companion object {
        fun isVoiceKey(keyCode: Int): Boolean =
            keyCode == KeyEvent.KEYCODE_VOICE_ASSIST ||
                keyCode == KeyEvent.KEYCODE_ASSIST ||
                keyCode == KeyEvent.KEYCODE_SEARCH

        fun isForeground(
            isAppInForeground: Boolean?,
            foregroundPackage: String?,
            ownPackage: String
        ): Boolean =
            isAppInForeground ?: (!foregroundPackage.isNullOrBlank() && foregroundPackage == ownPackage)

        fun shouldIntercept(
            keyCode: Int,
            action: Int,
            foregroundPackage: String?,
            ownPackage: String,
            isAppInForeground: Boolean? = null
        ): Boolean =
            action == KeyEvent.ACTION_DOWN &&
                isVoiceKey(keyCode) &&
                isForeground(isAppInForeground, foregroundPackage, ownPackage)

        fun isEnabled(context: Context): Boolean {
            val enabled = runCatching {
                Settings.Secure.getString(
                    context.contentResolver,
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
                )
            }.getOrNull() ?: return false
            if (enabled.isBlank()) return false
            val target = ComponentName(context, RemoteVoiceKeyService::class.java)
            return enabled.split(':').any { entry ->
                val cn = ComponentName.unflattenFromString(entry.trim()) ?: return@any false
                cn.packageName == target.packageName && cn.className == target.className
            }
        }

        internal fun isUsableAccessibilityTarget(packageName: String?, className: String?): Boolean {
            if (packageName.isNullOrBlank() || className.isNullOrBlank()) return false
            if (packageName == "com.google.android.tv.frameworkpackagestubs") return false
            if (className.contains("Stubs\$SettingsStub") || className.endsWith("EmptyStubActivity")) return false
            return true
        }

        fun openAccessibilitySettings(context: Context) {
            val accessibilityIntent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            val resolved = runCatching {
                context.packageManager.resolveActivity(accessibilityIntent, 0)?.activityInfo
            }.getOrNull()
            val openedDirect = if (isUsableAccessibilityTarget(resolved?.packageName, resolved?.name)) {
                runCatching {
                    context.startActivity(accessibilityIntent)
                    true
                }.getOrDefault(false)
            } else {
                false
            }
            if (!openedDirect) {
                val settingsIntent = Intent(Settings.ACTION_SETTINGS).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                val openedSettings = runCatching {
                    context.startActivity(settingsIntent)
                    true
                }.getOrDefault(false)
                val msg = if (openedSettings) {
                    "In TV Settings → Accessibility → STREAMR Remote Mic Button"
                } else {
                    "Open TV Settings → Accessibility → STREAMR Remote Mic Button"
                }
                Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
            }
        }
    }
}
