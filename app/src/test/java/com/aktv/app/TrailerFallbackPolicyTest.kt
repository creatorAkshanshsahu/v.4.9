package com.aktv.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TrailerFallbackPolicyTest {

    @Test
    fun rejectsInvalidOrBlankKeys() {
        val policy = TrailerFallbackPolicy()
        assertFalse(policy.isValidKey(null))
        assertFalse(policy.isValidKey(""))
        assertFalse(policy.isValidKey("abc"))
        assertFalse(policy.isValidKey("bad key!"))
        assertFalse(policy.shouldAttempt("bad<script>"))
        assertTrue(policy.isValidKey("dQw4w9WgXcQ"))
        assertTrue(policy.shouldAttempt("dQw4w9WgXcQ"))
    }

    @Test
    fun skipsFailedKeysUntilSucceededOrCleared() {
        val policy = TrailerFallbackPolicy()
        val key = "abcDEF_1234"
        assertTrue(policy.shouldAttempt(key))
        policy.markFailed(key)
        assertFalse(policy.shouldAttempt(key))
        assertEquals(1, policy.failedCount())

        policy.markSucceeded(key)
        assertTrue(policy.shouldAttempt(key))
        assertEquals(0, policy.failedCount())

        policy.markFailed(key)
        policy.clear()
        assertTrue(policy.shouldAttempt(key))
    }

    @Test
    fun evictsOldestWhenBoundedLimitExceeded() {
        val policy = TrailerFallbackPolicy(maxFailed = 2)
        policy.markFailed("key_one1")
        policy.markFailed("key_two2")
        policy.markFailed("key_three3")
        assertEquals(2, policy.failedCount())
        assertTrue(policy.shouldAttempt("key_one1"))
        assertFalse(policy.shouldAttempt("key_two2"))
        assertFalse(policy.shouldAttempt("key_three3"))
    }

    @Test
    fun buildMuteScript_usesSeparateStatementsForUnmute() {
        assertTrue(TrailerFallbackPolicy.buildMuteScript(true).contains(".mute()"))
        val unmute = TrailerFallbackPolicy.buildMuteScript(false)
        assertTrue(unmute.contains(".unMute();window._ytp.setVolume(100);"))
        assertFalse(unmute.contains("&&"))
    }
}
