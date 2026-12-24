package com.maheshtechnicals.mitoolplus.core

import com.maheshtechnicals.mitoolplus.data.model.ConnectedDevice
import com.maheshtechnicals.mitoolplus.data.model.ConnectionMode
import com.maheshtechnicals.mitoolplus.data.model.DataCenterRegion
import com.maheshtechnicals.mitoolplus.data.model.FastbootConnectionTracker
import com.maheshtechnicals.mitoolplus.data.model.MiAccountSession
import com.maheshtechnicals.mitoolplus.data.model.UNKNOWN_USER_ID
import com.maheshtechnicals.mitoolplus.data.model.UnlockStepState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Regressions for the Xiaomi account and Mi Unlock audit. */
class UnlockAuditTest {

    @Test
    fun `base64 padded tokens are accepted and cookie text is not mistaken for a token`() {
        assertEquals("AbCdEf123456==", XiaomiCookieParser.extractTokenFromInput("  AbCdEf123456==\n"))
        assertEquals("AbCdEf123456=", XiaomiCookieParser.extractTokenFromInput("AbCdEf123456="))
        assertEquals("Ab+/EfGh123456==", XiaomiCookieParser.extractTokenFromInput("Ab+/EfGh123456=="))
        assertEquals(
            "AbCdEfGhIjKlMnOp==",
            XiaomiCookieParser.extractTokenFromInput("userId=1; new_bbs_serviceToken=AbCdEfGhIjKlMnOp==; path=/")
        )
        for (cookieText in listOf(
            "userId=198273645",
            "serviceToken=abcdefghijklmnop==",
            "new_bbs_serviceToken=short",
            "new_bbs_serviceToken=",
            "passToken=abc; userId=1",
            "two words of text"
        )) {
            assertEquals(cookieText, "", XiaomiCookieParser.extractTokenFromInput(cookieText))
        }
    }

    @Test
    fun `account id is masked for logs`() {
        assertEquals("****467", XiaomiCookieParser.maskUserId("5707589467"))
        assertEquals("****", XiaomiCookieParser.maskUserId("12"))
    }

    @Test
    fun `re-sign-in removes the old sign-in cookies and keeps the trusted device cookie`() {
        val jar = FakeCookieJar()
        jar.set("https://account.xiaomi.com/", "passToken=V1_pass_token_123456; Domain=xiaomi.com; Path=/")
        jar.set("https://account.xiaomi.com/", "userId=111; Path=/pass")
        jar.set("https://account.xiaomi.com/", "deviceId=wb_trusted; Domain=xiaomi.com; Path=/")
        jar.set("https://c.mi.com/", "new_bbs_serviceToken=CommunityToken123456; Domain=mi.com; Path=/")
        jar.set("https://unlock.update.miui.com/", "serviceToken=UnlockToken1234567890; Path=/")

        assertTrue(XiaomiCookieParser.expireCookies(XiaomiCookieParser.SIGN_IN_COOKIE_NAMES, jar::get, jar::set))

        assertEquals(listOf("deviceId"), jar.names())
    }

    @Test
    fun `expiring only the community token leaves the account signed in`() {
        val jar = FakeCookieJar()
        jar.set("https://account.xiaomi.com/", "passToken=V1_pass_token_123456; Domain=xiaomi.com; Path=/")
        jar.set("https://c.mi.com/", "new_bbs_serviceToken=CommunityToken123456; Domain=mi.com; Path=/")

        assertTrue(XiaomiCookieParser.expireCookies(listOf("new_bbs_serviceToken"), jar::get, jar::set))

        assertEquals(listOf("passToken"), jar.names())
    }

    @Test
    fun `a cookie that survives expiry is reported so the whole jar can be dropped`() {
        val stuck = "passToken=V1_pass_token_123456"
        assertFalse(
            XiaomiCookieParser.expireCookies(XiaomiCookieParser.SIGN_IN_COOKIE_NAMES, { stuck }, { _, _ -> })
        )
    }

    @Test
    fun `passToken is only sent to the passport host over https`() {
        val passport = XiaomiUnlockClient.buildPassportCookieHeader("secretPass", "111", "wb_dev")
        assertEquals(
            passport,
            XiaomiUnlockClient.cookieHeaderForHop("https://account.xiaomi.com/pass/x", passport, "wb_dev")
        )
        for (url in listOf(
            "https://unlock.update.miui.com/sts?d=1",
            "https://account.xiaomi.com.example.org/",
            "http://account.xiaomi.com/pass/x"
        )) {
            assertEquals(url, "deviceId=wb_dev", XiaomiUnlockClient.cookieHeaderForHop(url, passport, "wb_dev"))
        }
        assertEquals("", XiaomiUnlockClient.cookieHeaderForHop("https://unlock.update.miui.com/sts", passport, ""))
    }

    private val accountA = MiAccountSession(
        isSignedIn = true,
        userId = "111",
        nickname = "A",
        region = DataCenterRegion.EUROPE,
        detectedRegion = DataCenterRegion.INDIA,
        communityToken = "communityOfA",
        passToken = "passOfA",
        passportDeviceId = "deviceOfA",
        unlockServiceToken = "serviceOfA",
        unlockSsecurity = "secretOfA",
        unlockCookiesJson = "{}",
        deviceId = "app"
    )

    @Test
    fun `signing in as another account carries nothing over`() {
        val next = accountA.afterSignIn("222", "passOfB", null, "deviceOfB", null, "app")
        assertEquals("222", next.userId)
        assertEquals("passOfB", next.passToken)
        assertEquals("", next.communityToken)
        assertEquals("", next.unlockServiceToken)
        assertEquals("", next.unlockSsecurity)
        assertEquals("", next.unlockCookiesJson)
        assertNull(next.detectedRegion)
        assertEquals(DataCenterRegion.EUROPE, next.region)
    }

    @Test
    fun `signing in to the same account keeps its community token and drops the old ticket`() {
        val next = accountA.afterSignIn("111", "newPass", "", null, null, "app")
        assertEquals("communityOfA", next.communityToken)
        assertEquals("newPass", next.passToken)
        assertEquals("app", next.passportDeviceId)
        assertEquals("", next.unlockSsecurity)
        assertEquals("", next.unlockCookiesJson)
        assertEquals(DataCenterRegion.INDIA, next.detectedRegion)
    }

    @Test
    fun `a community-only capture keeps the passToken of the same account with its device id`() {
        val next = accountA.afterSignIn("111", null, "newCommunity", "other", null, "app")
        assertEquals("passOfA", next.passToken)
        assertEquals("deviceOfA", next.passportDeviceId)
        assertEquals("newCommunity", next.communityToken)
    }

    @Test
    fun `a capture without an account id is not attributed to the previous account`() {
        val next = accountA.afterSignIn(null, null, "newCommunity", null, null, "app")
        assertEquals(UNKNOWN_USER_ID, next.userId)
        assertEquals("", next.passToken)
        assertNull(next.detectedRegion)
    }

    @Test
    fun `a token pasted while signed out survives the first sign-in`() {
        val signedOut = MiAccountSession(communityToken = "pasted", deviceId = "app")
        val next = signedOut.afterSignIn("333", "pass", null, null, null, "app")
        assertEquals("pasted", next.communityToken)
    }

    private fun phone(serial: String, codename: String = "fuxi") = ConnectedDevice(
        mode = ConnectionMode.FASTBOOT,
        codename = codename,
        serialNumber = serial
    )

    @Test
    fun `unlock is refused before any server call for FastbootD and unknown codenames`() {
        assertNull(phone("abc123").unlockBlocker())
        assertEquals("fuxi", phone("abc123").unlockProduct)
        assertTrue(ConnectedDevice().unlockBlocker()!!.contains("Fastboot mode"))
        assertTrue(phone("abc123").copy(isUserspace = true).unlockBlocker()!!.contains("FastbootD"))
        for (codename in listOf("—", "", "Unknown", "Fastboot Device")) {
            assertNull(codename, phone("abc123", codename).unlockProduct)
            assertTrue(codename, phone("abc123", codename).unlockBlocker()!!.contains("codename"))
        }
    }

    @Test
    fun `tracker tells a new phone from the same phone coming back`() {
        val tracker = FastbootConnectionTracker()
        assertNull(tracker.onDevice(ConnectedDevice()))
        assertEquals(false, tracker.onDevice(phone("abc123")))
        assertNull(tracker.onDevice(phone("abc123")))
        assertNull(tracker.onDevice(ConnectedDevice()))
        assertEquals(true, tracker.onDevice(phone("abc123")))
        assertEquals(false, tracker.onDevice(phone("xyz789")))
        // A placeholder serial is shared by many phones, so a reconnect counts as another phone.
        assertEquals(false, tracker.onDevice(phone("0000000000")))
        tracker.onDevice(ConnectedDevice())
        assertEquals(false, tracker.onDevice(phone("0000000000")))
    }

    @Test
    fun `the unlocked result of one phone is not shown for the next`() {
        val unlocked = UnlockStepState(
            currentStep = 3,
            activeStageLabel = "Unlocked",
            isUnlockedSuccess = true,
            deviceWillWipe = true,
            serverNotice = "wipe",
            statusMessage = "Bootloader unlocked successfully on FUXI!",
            unlockLogs = listOf("log")
        )
        for (samePhone in listOf(true, false)) {
            val next = unlocked.forNewConnection(samePhone, signedIn = true)
            assertFalse(next.isUnlockedSuccess)
            assertEquals(1, next.currentStep)
            assertNull(next.serverNotice)
            assertEquals("", next.activeStageLabel)
            assertFalse(next.statusMessage.contains("FUXI"))
            assertEquals(listOf("log"), next.unlockLogs)
        }
    }

    @Test
    fun `a cooldown stays for the same phone and is cleared for another`() {
        val waiting = UnlockStepState(waitHoursRemaining = 168, errorMessage = "Wait 168 hours")
        assertEquals(waiting, waiting.forNewConnection(samePhone = true, signedIn = true))
        val other = waiting.forNewConnection(samePhone = false, signedIn = true)
        assertNull(other.waitHoursRemaining)
        assertNull(other.errorMessage)
    }

    /** Just enough of CookieManager: a cookie is replaced or removed only by the same name, domain and path. */
    private class FakeCookieJar {
        private data class Key(val name: String, val domain: String, val hostOnly: Boolean, val path: String)

        private val cookies = linkedMapOf<Key, String>()

        private fun host(url: String) = url.substringAfter("://").substringBefore('/').trim('.')

        private fun path(url: String) = "/" + url.substringAfter("://").substringAfter('/', "").substringBefore('?')

        fun names(): List<String> = cookies.keys.map { it.name }

        fun get(url: String): String? = cookies.entries.filter { (key, _) ->
            val domainMatches = host(url) == key.domain || (!key.hostOnly && host(url).endsWith(".${key.domain}"))
            val path = path(url)
            domainMatches && (path == key.path || path.startsWith(key.path.trimEnd('/') + "/"))
        }.joinToString("; ") { "${it.key.name}=${it.value}" }.ifEmpty { null }

        fun set(url: String, header: String) {
            val parts = header.split(';').map { it.trim() }
            val attributes = parts.drop(1)
            val domain = attributes.firstOrNull { it.startsWith("Domain=") }?.removePrefix("Domain=")
            val key = Key(
                name = parts[0].substringBefore('='),
                domain = domain ?: host(url),
                hostOnly = domain == null,
                path = attributes.first { it.startsWith("Path=") }.removePrefix("Path=")
            )
            if ("Max-Age=0" in attributes) cookies.remove(key) else cookies[key] = parts[0].substringAfter('=')
        }
    }
}
