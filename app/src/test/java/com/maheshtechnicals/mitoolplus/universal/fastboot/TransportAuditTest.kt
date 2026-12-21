package com.maheshtechnicals.mitoolplus.universal.fastboot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Universal Flasher audit, transport: A2 (second device), A3 (placeholder serials), A18 (sparse headers). */
class TransportAuditTest {
    @Test fun aSecondPhoneNeverReplacesALiveSession() {
        assertTrue(UsbAttachPolicy.shouldIgnoreSecondDevice(activeSessionLive = true, reconnecting = false, reconnectWaitActive = false))
        assertFalse("no session: connect", UsbAttachPolicy.shouldIgnoreSecondDevice(false, false, false))
        assertFalse("deliberate reboot reconnect", UsbAttachPolicy.shouldIgnoreSecondDevice(true, true, false))
        assertFalse("reconnect wait", UsbAttachPolicy.shouldIgnoreSecondDevice(true, false, true))
    }

    @Test fun placeholderSerialsDoNotIdentifyAPhone() {
        for (s in listOf("Device", "Unknown", "USB", "0123456789ABCDEF", "1234567890ABCDEF", "00000000", "FFFFFFFF", "abc", "", null)) {
            assertTrue("$s", ReconnectIdentityMatcher.isPlaceholderSerial(s))
        }
        for (s in listOf("8A7B6C5D", "ABCD1234EF", "R58M12ABCDE")) {
            assertFalse(s, ReconnectIdentityMatcher.isPlaceholderSerial(s))
        }
    }

    @Test fun twoSerialLessPhonesAreNeverTreatedAsTheSameOne() {
        val expected = ReconnectIdentity(serialNumber = "Device", productName = null, vendorId = null)
        val candidate = ReconnectIdentity(serialNumber = "Device", productName = null, vendorId = null)
        // with two candidates on the bus the match must stay ambiguous, not "same serial"
        assertEquals(ReconnectMatch.AMBIGUOUS, ReconnectIdentityMatcher.evaluate(expected, candidate, candidateCount = 2))
        // a real serial still matches / mismatches as before
        val real = ReconnectIdentity(serialNumber = "8A7B6C5D")
        assertEquals(ReconnectMatch.MATCH, ReconnectIdentityMatcher.evaluate(real, real.copy(), 1))
        assertEquals(ReconnectMatch.MISMATCH, ReconnectIdentityMatcher.evaluate(real, ReconnectIdentity(serialNumber = "99887766"), 1))
    }
}
