package com.aktv.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NxshaCipherTest {
    @Test
    fun `encrypts to v8 prefix and decrypts back identically`() {
        val payload = """{"a":1}"""
        val encrypted = NxshaCipher.encrypt(payload)
        assertNotNull("NxshaCipher.encrypt should return non-null", encrypted)
        assertTrue("Encrypted payload must start with v8.", encrypted!!.startsWith("v8."))
        val decrypted = NxshaCipher.decrypt(encrypted)
        assertEquals(payload, decrypted)
    }
}
