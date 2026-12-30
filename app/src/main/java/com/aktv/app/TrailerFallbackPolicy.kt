package com.aktv.app

/**
 * Tracks failed or unavailable hero-trailer keys so the UI falls back cleanly to the static hero
 * backdrop instead of retrying a broken embed every time the carousel turns over.
 */
internal class TrailerFallbackPolicy(private val maxFailed: Int = 64) {
    private val keyPattern = Regex("[A-Za-z0-9_-]{6,64}")
    private val failedKeys = LinkedHashSet<String>()

    @Synchronized
    fun isValidKey(key: String?): Boolean = key != null && keyPattern.matches(key)

    @Synchronized
    fun shouldAttempt(key: String?): Boolean {
        if (!isValidKey(key)) return false
        return key !in failedKeys
    }

    @Synchronized
    fun markFailed(key: String?) {
        if (!isValidKey(key)) return
        failedKeys.remove(key)
        failedKeys.add(key!!)
        while (failedKeys.size > maxFailed) {
            val oldest = failedKeys.iterator()
            if (oldest.hasNext()) {
                oldest.next()
                oldest.remove()
            } else break
        }
    }

    @Synchronized
    fun markSucceeded(key: String?) {
        if (key != null) failedKeys.remove(key)
    }

    @Synchronized
    fun clear() {
        failedKeys.clear()
    }

    @Synchronized
    fun failedCount(): Int = failedKeys.size

    companion object {
        fun buildMuteScript(muted: Boolean): String =
            if (muted) "try{window._aktvMuted=true;if(window._ytp){window._ytp.mute();}}catch(e){}"
            else "try{window._aktvMuted=false;if(window._ytp){window._ytp.unMute();window._ytp.setVolume(100);}}catch(e){}"
    }
}
