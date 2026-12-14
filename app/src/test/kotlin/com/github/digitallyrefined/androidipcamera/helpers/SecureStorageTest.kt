package com.github.digitallyrefined.androidipcamera.helpers

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Exercises the fail-closed decision logic with an injected store, the way a broken or unavailable
 * Android keystore behaves. No Android runtime is needed: when [SecureStorage] cannot use encrypted
 * storage it must report "no credential" and refuse writes instead of touching plaintext prefs.
 */
class SecureStorageTest {

    private class FakeStore : SecureStore {
        val values = mutableMapOf<String, String?>()
        var failReads = false
        var failWrites = false
        var failRemoves = false
        var failContains = false

        override fun get(key: String): String? {
            if (failReads) throw IllegalStateException("keystore key unavailable")
            return values[key]
        }

        override fun put(key: String, value: String?): Boolean {
            if (failWrites) throw IllegalStateException("keystore key unavailable")
            if (value == null) values.remove(key) else values[key] = value
            return true
        }

        override fun remove(key: String) {
            if (failRemoves) throw IllegalStateException("keystore key unavailable")
            values.remove(key)
        }

        override fun contains(key: String): Boolean {
            if (failContains) throw IllegalStateException("keystore key unavailable")
            return values.containsKey(key)
        }
    }

    @Test
    fun `unavailable encrypted storage reads as no credential and refuses writes`() {
        val reported = mutableListOf<String>()
        val storage = SecureStorage(null) { message, _ -> reported += message }

        assertFalse(storage.isAvailable)
        assertEquals("", storage.getSecureString(SecureStorage.KEY_USERNAME, ""))
        assertNull(storage.getSecureString(SecureStorage.KEY_PASSWORD))
        assertFalse(storage.containsSecureString(SecureStorage.KEY_PASSWORD))
        assertFalse(storage.putSecureString(SecureStorage.KEY_PASSWORD, "unit-test-password"))
        storage.removeSecureString(SecureStorage.KEY_PASSWORD)

        // The failure is surfaced, but never with the credential value.
        assertTrue(reported.isNotEmpty())
        assertFalse(reported.joinToString(" ").contains("unit-test-password"))
    }

    @Test
    fun `a failing read is treated as not configured`() {
        val store = FakeStore().apply {
            values[SecureStorage.KEY_USERNAME] = "admin"
            failReads = true
        }
        val storage = SecureStorage(store) { _, _ -> }

        assertEquals("", storage.getSecureString(SecureStorage.KEY_USERNAME, ""))
        assertNull(storage.getSecureString(SecureStorage.KEY_PASSWORD))
        // The store is still "available"; only this read failed, so callers see no credential.
        assertTrue(storage.isAvailable)
    }

    @Test
    fun `a failing write returns false instead of falling back to plaintext`() {
        val store = FakeStore().apply { failWrites = true }
        val storage = SecureStorage(store) { _, _ -> }

        assertFalse(storage.putSecureString(SecureStorage.KEY_PASSWORD, "unit-test-password"))
        assertNull(store.values[SecureStorage.KEY_PASSWORD])
    }

    @Test
    fun `a failing contains or remove fails closed`() {
        val store = FakeStore().apply {
            values[SecureStorage.KEY_FTP_PASSWORD] = "unit-test-password"
            failContains = true
            failRemoves = true
        }
        val storage = SecureStorage(store) { _, _ -> }

        assertFalse(storage.containsSecureString(SecureStorage.KEY_FTP_PASSWORD))
        storage.removeSecureString(SecureStorage.KEY_FTP_PASSWORD)
    }

    @Test
    fun `transient open failures retry and preserve the existing store`() {
        val store = FakeStore()
        val sleeps = mutableListOf<Long>()
        val reported = mutableListOf<String>()
        var attempts = 0
        val opener = SecureStoreOpener(
            openStorage = {
                attempts++
                if (attempts < 3) throw IllegalStateException("keystore busy")
                store
            },
            sleep = { sleeps += it },
            warn = { _, _ -> },
            report = { message, _ -> reported += message },
        )

        assertTrue(opener.open() === store)
        assertEquals(3, attempts)
        assertEquals(listOf(100L, 200L), sleeps)
        assertTrue(reported.isEmpty())
    }

    @Test
    fun `persistent open failure fails closed without wiping credentials`() {
        val sleeps = mutableListOf<Long>()
        val reported = mutableListOf<String>()
        var attempts = 0
        val opener = SecureStoreOpener(
            openStorage = {
                attempts++
                throw IllegalStateException("keystore unavailable")
            },
            sleep = { sleeps += it },
            warn = { _, _ -> },
            report = { message, _ -> reported += message },
        )

        assertNull(opener.open())
        assertEquals(SecureStoreOpener.RETRY_DELAYS_MS.size, attempts)
        assertEquals(listOf(100L, 200L, 300L), sleeps)
        assertEquals(1, reported.size)
        assertTrue(reported.single().contains("left untouched"))
    }

    @Test
    fun `a working store round trips encrypted values`() {
        val store = FakeStore()
        val storage = SecureStorage(store) { _, _ -> }

        assertTrue(storage.isAvailable)
        assertTrue(storage.putSecureString(SecureStorage.KEY_USERNAME, "admin"))
        assertEquals("admin", storage.getSecureString(SecureStorage.KEY_USERNAME, ""))
        assertTrue(storage.containsSecureString(SecureStorage.KEY_USERNAME))
        storage.removeSecureString(SecureStorage.KEY_USERNAME)
        assertFalse(storage.containsSecureString(SecureStorage.KEY_USERNAME))
        assertEquals("fallback", storage.getSecureString(SecureStorage.KEY_USERNAME, "fallback"))
    }
}
