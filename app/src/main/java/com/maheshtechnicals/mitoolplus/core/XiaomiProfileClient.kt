package com.maheshtechnicals.mitoolplus.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Reads the signed-in Mi Account's display name, so the app can show a name instead of the numeric account ID.
 *
 * Xiaomi publishes no API for this; it follows what Xiaomi's own apps do: exchange the passToken for a `passportapi`
 * service session, then call `coreInfo`, whose parameters and reply are AES-encrypted with the session's `ssecurity`.
 * Everything here is best effort: on any failure the app simply shows "Xiaomi User".
 */
class XiaomiProfileClient {

    /** [onPassTokenRotated] receives a replacement passToken as soon as Xiaomi issues one, before anything else. */
    suspend fun fetchNickname(
        passToken: String,
        userId: String,
        deviceId: String,
        onPassTokenRotated: suspend (String) -> Unit
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            require(passToken.isNotBlank() && userId.isNotBlank()) { "No passport session" }

            val login = get(
                "${XiaomiUnlockClient.SERVICELOGIN_URL}?sid=$SID&_json=true&_locale=en_US",
                "userId=$userId; passToken=$passToken; deviceId=$deviceId"
            )
            val json = XiaomiUnlockClient.parseXiaomiPrefixJson(login.body) ?: error("Unexpected sign-in reply")
            check(json.optInt("code", -1) == 0) { "Sign-in ticket refused (code ${json.optInt("code", -1)})" }
            val rotated = json.optString("passToken").ifBlank { login.cookie("passToken") }
            if (rotated.isNotBlank() && rotated != passToken) onPassTokenRotated(rotated)

            val ssecurity = json.optString("ssecurity")
            var next: String? = json.optString("location")
            check(ssecurity.isNotBlank() && !next.isNullOrBlank()) { "Sign-in ticket is incomplete" }

            // The redirect chain is authenticated by its signed URL: the passToken never leaves the passport host.
            var serviceToken = ""
            var hops = 0
            while (serviceToken.isBlank() && !next.isNullOrBlank() && hops++ < 5) {
                check(next.startsWith("https://")) { "Refusing a non-HTTPS redirect" }
                val reply = get(next, "userId=$userId; deviceId=$deviceId")
                serviceToken = reply.cookie("serviceToken")
                next = reply.location?.let { URL(URL(next), it).toString() }
            }
            check(serviceToken.isNotBlank()) { "No profile session was issued" }

            val cookies = listOf(
                "serviceToken=$serviceToken",
                "cUserId=${json.optString("cUserId")}",
                "userId=$userId",
                "uLocale=en_US",
                "deviceId=$deviceId"
            ).joinToString("; ")
            val query = buildQuery(
                mapOf("flags" to "9", "sid" to SID, "transId" to randomId(15), "userId" to userId),
                ssecurity
            )
            val info = get("https://api.account.xiaomi.com$CORE_INFO_PATH?$query", cookies)
            check(info.code in 200..299) { "Profile request failed (HTTP ${info.code})" }
            parseNickname(decrypt(info.body, ssecurity)) ?: error("The profile reply has no name")
        }
    }

    private class Reply(val code: Int, val body: String, val setCookies: List<String>, val location: String?) {
        fun cookie(name: String): String = setCookies.asSequence()
            .map { it.substringBefore(';').trim() }
            .firstOrNull { it.startsWith("$name=") }
            ?.substringAfter('=')
            ?.takeUnless { it.equals("EXPIRED", true) || it.equals("deleted", true) }
            .orEmpty()
    }

    private fun get(url: String, cookieHeader: String): Reply {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = false
            connectTimeout = 15_000
            readTimeout = 15_000
            setRequestProperty("User-Agent", USER_AGENT)
            setRequestProperty("Cookie", cookieHeader)
        }
        return try {
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.bufferedReader()?.use { reader ->
                val buffer = CharArray(MAX_REPLY_CHARS)
                var length = 0
                while (length < buffer.size) {
                    val read = reader.read(buffer, length, buffer.size - length)
                    if (read < 0) break
                    length += read
                }
                String(buffer, 0, length)
            }.orEmpty()
            val setCookies = conn.headerFields.entries
                .filter { it.key?.equals("Set-Cookie", ignoreCase = true) == true }
                .flatMap { it.value }
            Reply(code, body, setCookies, conn.getHeaderField("Location"))
        } finally {
            conn.disconnect()
        }
    }

    internal companion object {
        private const val SID = "passportapi"
        private const val CORE_INFO_PATH = "/pass/v2/safe/user/coreInfo"
        private const val USER_AGENT = "offici5l/migate"
        private const val MAX_REPLY_CHARS = 64 * 1024
        private val IV = "0102030405060708".toByteArray(Charsets.US_ASCII)

        private fun cipher(mode: Int, ssecurity: String): Cipher = Cipher.getInstance("AES/CBC/PKCS5Padding").apply {
            init(mode, SecretKeySpec(Base64.getDecoder().decode(ssecurity), "AES"), IvParameterSpec(IV))
        }

        fun encrypt(value: String, ssecurity: String): String = Base64.getEncoder()
            .encodeToString(cipher(Cipher.ENCRYPT_MODE, ssecurity).doFinal(value.toByteArray(Charsets.UTF_8)))

        fun decrypt(reply: String, ssecurity: String): String = String(
            cipher(Cipher.DECRYPT_MODE, ssecurity).doFinal(Base64.getMimeDecoder().decode(reply.trim())),
            Charsets.UTF_8
        )

        /** Signed over the encrypted (not yet URL-encoded) values, sorted by name, followed by ssecurity. */
        fun signature(encrypted: Map<String, String>, ssecurity: String): String {
            val input = buildString {
                append("GET&").append(CORE_INFO_PATH)
                encrypted.toSortedMap().forEach { (key, value) -> append('&').append(key).append('=').append(value) }
                append('&').append(ssecurity)
            }
            return Base64.getEncoder()
                .encodeToString(MessageDigest.getInstance("SHA-1").digest(input.toByteArray(Charsets.UTF_8)))
        }

        fun buildQuery(plain: Map<String, String>, ssecurity: String): String {
            val encrypted = plain.mapValues { encrypt(it.value, ssecurity) }
            return (encrypted + ("signature" to signature(encrypted, ssecurity)))
                .entries.joinToString("&") { "${it.key}=${URLEncoder.encode(it.value, "UTF-8")}" }
        }

        fun parseNickname(reply: String): String? {
            val json = XiaomiUnlockClient.parseXiaomiPrefixJson(reply) ?: return null
            if (json.optInt("code", -1) != 0) return null
            val data: JSONObject = json.optJSONObject("data") ?: return null
            return listOf("nickname", "nickName", "userName", "aliasNick", "miliaoNick")
                .firstNotNullOfOrNull { key -> data.optString(key).trim().takeIf { it.isNotEmpty() && it != "null" } }
                ?.take(40)
        }

        private fun randomId(length: Int): String {
            val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"
            val random = SecureRandom()
            return String(CharArray(length) { alphabet[random.nextInt(alphabet.length)] })
        }
    }
}
