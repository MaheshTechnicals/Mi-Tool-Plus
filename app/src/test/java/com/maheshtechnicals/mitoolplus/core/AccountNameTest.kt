package com.maheshtechnicals.mitoolplus.core

import com.maheshtechnicals.mitoolplus.data.model.MiAccountSession
import com.maheshtechnicals.mitoolplus.ui.screens.waitLeft
import org.junit.Assert.*
import org.junit.Test
import java.net.URLDecoder
import java.security.MessageDigest
import java.util.Base64

class AccountNameTest {
    private val key = Base64.getEncoder().encodeToString(ByteArray(16) { (it * 7).toByte() })

    @Test fun repliesDecryptWithTheSessionKey() {
        val plain = """{"code":0,"data":{"nickname":"Asha","icon":""}}"""
        val wire = XiaomiProfileClient.encrypt(plain, key)
        assertEquals(plain, XiaomiProfileClient.decrypt("  $wire\n", key))
        assertEquals("Asha", XiaomiProfileClient.parseNickname(XiaomiProfileClient.decrypt(wire, key)))
    }

    @Test fun querySignsTheEncryptedValuesBeforeUrlEncoding() {
        val query = XiaomiProfileClient.buildQuery(mapOf("userId" to "42", "flags" to "9"), key)
        val params = query.split('&').associate {
            it.substringBefore('=') to URLDecoder.decode(it.substringAfter('='), "UTF-8")
        }
        assertEquals("42", XiaomiProfileClient.decrypt(params.getValue("userId"), key))
        // Sorted by name, raw Base64 values, ssecurity last.
        val signed = "GET&/pass/v2/safe/user/coreInfo&flags=${params["flags"]}&userId=${params["userId"]}&$key"
        val expected = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-1").digest(signed.toByteArray()))
        assertEquals(expected, params["signature"])
    }

    @Test fun nameIsOnlyTakenFromASuccessfulReply() {
        assertNull(XiaomiProfileClient.parseNickname("""{"code":70016,"data":{"nickname":"x"}}"""))
        assertNull(XiaomiProfileClient.parseNickname("""{"code":0,"data":{"nickname":""}}"""))
        assertNull(XiaomiProfileClient.parseNickname("not json"))
        assertEquals("u1", XiaomiProfileClient.parseNickname("""&&&START&&&{"code":0,"data":{"userName":"u1"}}"""))
    }

    @Test fun screensShowTheNameAndNeverTheId() {
        val unnamed = MiAccountSession(isSignedIn = true, userId = "1234567890")
        assertEquals("Xiaomi User", unnamed.displayName)
        val named = unnamed.copy(nickname = "Asha")
        assertEquals("Asha", named.displayName)
        // The name stays for the same account and goes with a different one.
        assertEquals("Asha", named.afterSignIn("1234567890", "p", null, null, null, "d").displayName)
        assertEquals("Xiaomi User", named.afterSignIn("999", "p", null, null, null, "d").displayName)
    }

    @Test fun waitingTimeReadsInTheLargestUnits() {
        assertEquals("6d 23h", waitLeft((6 * 86_400 + 23 * 3_600 + 59) * 1000L))
        assertEquals("5h 12m", waitLeft((5 * 3_600 + 12 * 60) * 1000L))
        assertEquals("3m 20s", waitLeft(200_000L))
        assertEquals("0m 0s", waitLeft(-5L))
    }
}
