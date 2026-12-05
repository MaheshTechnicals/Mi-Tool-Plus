package com.maheshtechnicals.mitoolplus.universal.fastboot

import com.maheshtechnicals.mitoolplus.core.SecretCipher
import com.maheshtechnicals.mitoolplus.usb.UsbHub
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SecurityAndLockTest {

    @Test
    fun `SecretCipher decrypts legacy plaintext unchanged and handles empty values safely`() {
        assertEquals("", SecretCipher.decrypt(""))
        assertEquals("", SecretCipher.encrypt(""))
        val legacyPlaintext = "legacy_token_abc123"
        assertEquals(legacyPlaintext, SecretCipher.decrypt(legacyPlaintext))
        // Without AndroidKeyStore provider in JVM unit tests, encrypt falls back gracefully without crashing
        assertTrue(SecretCipher.encrypt(legacyPlaintext).isNotEmpty())
    }

    @Test
    fun `UsbHub runExclusive serializes concurrent owners and clears busy flag`() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val first = async {
            UsbHub.runExclusive("first-owner") {
                gate.await()
                "done-1"
            }
        }
        // Wait until first owner enters the mutex
        var spins = 0
        while (!UsbHub.isBusy.value && spins < 50) {
            delay(5)
            spins++
        }
        assertTrue(UsbHub.isBusy.value)
        assertEquals("first-owner", UsbHub.busyReason.value)

        // Second owner must fail fast without colliding
        val secondResult = UsbHub.runExclusive("second-owner") { "should-not-run" }
        assertTrue(secondResult.isFailure)
        assertTrue(secondResult.exceptionOrNull()?.message?.contains("first-owner") == true)

        gate.complete(Unit)
        assertEquals("done-1", first.await().getOrNull())
        assertFalse(UsbHub.isBusy.value)
        assertEquals(null, UsbHub.busyReason.value)
    }
}
