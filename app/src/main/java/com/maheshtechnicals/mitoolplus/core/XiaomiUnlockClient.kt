package com.maheshtechnicals.mitoolplus.core

import com.maheshtechnicals.mitoolplus.data.model.DataCenterRegion
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Pure Kotlin implementation of Xiaomi's Passport (`migate` SSO) and `miui_unlocktool_client`
 * cryptographic bootloader unlock API (`/api/v2/nonce`, `/api/v2/unlock/device/clear`, `/api/v3/ahaUnlock`).
 */
class XiaomiUnlockClient {

    data class UnlockServiceSession(
        val ssecurity: String,
        val userId: String,
        val cUserId: String,
        val deviceId: String,
        val cookies: Map<String, String>
    ) {
        val serviceToken: String get() = cookies["serviceToken"].orEmpty()

        fun cookiesToJson(): String = JSONObject().apply {
            cookies.forEach { (k, v) -> put(k, v) }
        }.toString()

        fun cookieHeader(): String = cookies.entries.joinToString("; ") { "${it.key}=${it.value}" }

        companion object {
            fun fromJson(
                jsonStr: String,
                ssecurity: String,
                userId: String,
                deviceId: String,
                fallbackServiceToken: String
            ): UnlockServiceSession? {
                if (ssecurity.isBlank()) return null
                val map = linkedMapOf<String, String>()
                if (jsonStr.isNotBlank()) {
                    runCatching {
                        val obj = JSONObject(jsonStr)
                        val keys = obj.keys()
                        while (keys.hasNext()) {
                            val k = keys.next()
                            val v = obj.optString(k)
                            if (v.isNotBlank()) map[k] = v
                        }
                    }
                }
                if (map["serviceToken"].isNullOrBlank() && fallbackServiceToken.isNotBlank()) {
                    map["serviceToken"] = fallbackServiceToken
                }
                if (map["userId"].isNullOrBlank() && userId.isNotBlank()) {
                    map["userId"] = userId
                }
                if (map["serviceToken"].isNullOrBlank()) return null
                return UnlockServiceSession(
                    ssecurity = ssecurity,
                    userId = userId,
                    cUserId = map["cUserId"].orEmpty(),
                    deviceId = deviceId,
                    cookies = map
                )
            }
        }
    }

    data class ClearNoticeResult(
        val cleanOrNot: Boolean,
        val notice: String
    )

    data class AhaUnlockResponse(
        val success: Boolean,
        val code: Int,
        val encryptDataHex: String = "",
        val waitHours: Int? = null,
        val description: String = "",
        val needsRelogin: Boolean = false
    )

    suspend fun detectAccountRegion(
        passToken: String,
        userId: String,
        deviceId: String
    ): DataCenterRegion? = withContext(Dispatchers.IO) {
        if (passToken.isBlank() || userId.isBlank()) return@withContext null
        val cookieHeader = buildPassportCookieHeader(passToken, userId, deviceId)

        // 1. Primary Xiaomi Passport region endpoint
        val regionBody = runCatching {
            httpGet(REGION_URL, cookieHeader = cookieHeader, userAgent = MIGATE_UA)
        }.getOrNull()

        if (!regionBody.isNullOrBlank()) {
            val json = parseXiaomiPrefixJson(regionBody)
            val countryCode = json?.optJSONObject("data")?.optString("region")?.takeIf { it.isNotBlank() }
            val mapped = DataCenterRegion.fromCountryCode(countryCode)
            if (mapped != null) return@withContext mapped
        }

        // 2. Fallback: User ID range mapping from Xiaomi Passport IDC configuration
        val numericUid = userId.toLongOrNull() ?: return@withContext null
        val idcBody = runCatching {
            httpGet("$CONFIGURATION_URL?keys=idc", cookieHeader = "", userAgent = MIGATE_UA)
        }.getOrNull() ?: return@withContext null

        val idcObj = runCatching { JSONObject(idcBody).optJSONObject("data")?.optJSONObject("idc") }.getOrNull()
            ?: return@withContext null

        val zoneKeys = idcObj.keys()
        while (zoneKeys.hasNext()) {
            val zoneName = zoneKeys.next()
            val info = idcObj.optJSONObject(zoneName) ?: continue
            val min = info.optLong("userId.min", -1L)
            val max = info.optLong("userId.max", -1L)
            if (min in 1..numericUid && numericUid <= max) {
                return@withContext DataCenterRegion.fromZoneName(zoneName)
            }
            val ext = info.optJSONArray("extend.idRange") ?: JSONArray()
            for (i in 0 until ext.length()) {
                val rangeObj = ext.optJSONObject(i) ?: continue
                val eMin = rangeObj.optLong("userId.min", -1L)
                val eMax = rangeObj.optLong("userId.max", -1L)
                if (eMin in 1..numericUid && numericUid <= eMax) {
                    return@withContext DataCenterRegion.fromZoneName(zoneName)
                }
            }
        }
        null
    }

    /**
     * Silently exchanges persisted `passToken` + `userId` + `deviceId` for `sid=unlockApi`
     * `serviceToken`, `ssecurity`, and session cookies without re-opening WebView or asking OTP.
     */
    suspend fun exchangeServiceSession(
        passToken: String,
        userId: String,
        deviceId: String
    ): Result<UnlockServiceSession> = withContext(Dispatchers.IO) {
        if (passToken.isBlank() || userId.isBlank()) {
            return@withContext Result.failure(
                IllegalStateException("Xiaomi WebView SSO session missing passToken. Please sign in once.")
            )
        }
        val cookieHeader = buildPassportCookieHeader(passToken, userId, deviceId)
        val loginJsonRaw = runCatching {
            httpGet(
                "$SERVICELOGIN_URL?sid=unlockApi&checkSafeAddress=true&_json=true",
                cookieHeader = cookieHeader,
                userAgent = MIGATE_UA
            )
        }.getOrElse { err ->
            return@withContext Result.failure(RuntimeException("Xiaomi auth handshake failed: ${err.message}", err))
        }

        val json = parseXiaomiPrefixJson(loginJsonRaw)
            ?: return@withContext Result.failure(RuntimeException("Unexpected response from Xiaomi Passport"))

        val nonce = json.optString("nonce")
        val ssecurity = json.optString("ssecurity")
        val location = json.optString("location")
        val cUserId = json.optString("cUserId")

        if (nonce.isBlank() || ssecurity.isBlank() || location.isBlank()) {
            val desc = json.optString("description").ifBlank { "Session expired" }
            return@withContext Result.failure(
                IllegalStateException("Xiaomi Passport ticket could not be refreshed ($desc). Please Re-Sign In once.")
            )
        }

        val clientSignRaw = "nonce=$nonce&$ssecurity".toByteArray(StandardCharsets.UTF_8)
        val sha1 = MessageDigest.getInstance("SHA-1").digest(clientSignRaw)
        val clientSign = URLEncoder.encode(Base64.getEncoder().encodeToString(sha1), "UTF-8")
        val separator = if (location.contains('?')) "&" else "?"
        val stsUrl = "$location${separator}clientSign=$clientSign"

        val collectedCookies = linkedMapOf<String, String>()
        runCatching {
            followRedirectsCollectingCookies(stsUrl, passportCookies = cookieHeader, deviceId = deviceId, sink = collectedCookies)
        }.onFailure { err ->
            return@withContext Result.failure(RuntimeException("Unlock service redirect failed: ${err.message}", err))
        }

        if (collectedCookies["serviceToken"].isNullOrBlank()) {
            return@withContext Result.failure(
                IllegalStateException("Xiaomi did not return an unlockApi serviceToken cookie.")
            )
        }
        if (collectedCookies["userId"].isNullOrBlank()) {
            collectedCookies["userId"] = userId
        }
        if (cUserId.isNotBlank() && collectedCookies["cUserId"].isNullOrBlank()) {
            collectedCookies["cUserId"] = cUserId
        }

        Result.success(
            UnlockServiceSession(
                ssecurity = ssecurity,
                userId = userId,
                cUserId = cUserId,
                deviceId = deviceId,
                cookies = collectedCookies
            )
        )
    }

    suspend fun fetchNonce(baseUrl: String, session: UnlockServiceSession): Result<String> = withContext(Dispatchers.IO) {
        val randomR = randomAsciiLower(16)
        val json = sendSignedEncryptedPost(
            path = "/api/v2/nonce",
            params = linkedMapOf("r" to randomR),
            baseUrl = baseUrl,
            session = session
        ).getOrElse { return@withContext Result.failure(it) }

        val code = json.optInt("code", -1)
        val nonce = json.optString("nonce")
        if (code != 0 || nonce.isBlank()) {
            return@withContext Result.failure(RuntimeException(describeRawApiError(json)))
        }
        Result.success(nonce)
    }

    suspend fun checkDeviceClear(
        baseUrl: String,
        session: UnlockServiceSession,
        product: String,
        nonce: String
    ): Result<ClearNoticeResult> = withContext(Dispatchers.IO) {
        val dataObj = JSONObject().put("product", product)
        val json = sendSignedEncryptedPost(
            path = "/api/v2/unlock/device/clear",
            params = linkedMapOf(
                "appId" to "1",
                "data" to dataObj.toString(),
                "nonce" to nonce
            ),
            baseUrl = baseUrl,
            session = session
        ).getOrElse { return@withContext Result.failure(it) }

        val code = json.optInt("code", -1)
        if (code != 0) {
            return@withContext Result.failure(RuntimeException(describeRawApiError(json)))
        }
        Result.success(
            ClearNoticeResult(
                cleanOrNot = json.optInt("cleanOrNot", 1) == 1,
                notice = json.optString("notice").ifBlank { "Device will erase user data when unlocked." }
            )
        )
    }

    suspend fun requestAhaUnlock(
        baseUrl: String,
        session: UnlockServiceSession,
        product: String,
        deviceName: String,
        deviceToken: String,
        boardVersion: String,
        socId: String,
        nonce: String
    ): Result<AhaUnlockResponse> = withContext(Dispatchers.IO) {
        val pcId = md5Hex(session.deviceId.ifBlank { "mitoolplus-default-pcid" })
        val deviceInfo = JSONObject()
            .put("boardVersion", boardVersion)
            .put("deviceName", deviceName)
            .put("product", product)
            .put("socId", socId)

        val dataObj = JSONObject()
            .put("clientId", CLIENT_ID)
            .put("clientVersion", CLIENT_VERSION)
            .put("deviceInfo", deviceInfo)
            .put("deviceToken", deviceToken)
            .put("language", "en")
            .put("operate", "unlock")
            .put("pcId", pcId)
            .put("region", "")
            .put("uid", session.userId)

        val json = sendSignedEncryptedPost(
            path = "/api/v3/ahaUnlock",
            params = linkedMapOf(
                "appId" to "1",
                "data" to dataObj.toString(),
                "nonce" to nonce
            ),
            baseUrl = baseUrl,
            session = session
        ).getOrElse { return@withContext Result.failure(it) }

        val code = json.optInt("code", -1)
        val descEn = json.optString("descEN")
        val desc = json.optString("description")
        if (code == 0) {
            val encryptData = json.optString("encryptData")
            if (encryptData.isBlank()) {
                return@withContext Result.failure(RuntimeException("Xiaomi returned code 0 without encryptData payload"))
            }
            return@withContext Result.success(
                AhaUnlockResponse(
                    success = true,
                    code = 0,
                    encryptDataHex = encryptData,
                    description = desc.ifBlank { descEn.ifBlank { "Signed unlock payload issued" } }
                )
            )
        }

        val mapped = mapUnlockError(code, descEn, desc)
        Result.success(mapped)
    }

    private fun sendSignedEncryptedPost(
        path: String,
        params: MutableMap<String, String>,
        baseUrl: String,
        session: UnlockServiceSession
    ): Result<JSONObject> {
        val built = runCatching {
            buildEncryptedQueryParams(
                path = path,
                paramsRaw = params,
                ssecurity = session.ssecurity
            )
        }.getOrElse { err ->
            return Result.failure(RuntimeException("Crypto setup error: ${err.message}", err))
        }

        val query = built.entries.joinToString("&") { (k, v) ->
            "${URLEncoder.encode(k, "UTF-8")}=${URLEncoder.encode(v, "UTF-8")}"
        }
        val cleanBase = baseUrl.trimEnd('/')
        val fullUrl = "$cleanBase$path?$query"

        val conn = (URL(fullUrl).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 20_000
            readTimeout = 25_000
            doOutput = true
            setRequestProperty("User-Agent", XIAOMI_PC_SUITE_UA)
            setRequestProperty("Cookie", session.cookieHeader())
            setRequestProperty("Content-Length", "0")
        }

        val httpCode = runCatching {
            conn.outputStream.use { /* empty body; MiUnlock sends encrypted params in URL query */ }
            conn.responseCode
        }.getOrElse { err ->
            conn.disconnect()
            return Result.failure(RuntimeException("Network request failed: ${err.message}", err))
        }

        val responseText = runCatching {
            val stream = if (httpCode in 200..299) conn.inputStream else (conn.errorStream ?: conn.inputStream)
            stream.bufferedReader().use { it.readText() }.trim()
        }.getOrDefault("")
        conn.disconnect()

        if (httpCode == 401 || httpCode == 403) {
            return Result.failure(UnauthorizedSessionException("Xiaomi Unlock HTTP $httpCode"))
        }
        if (httpCode !in 200..299) {
            return Result.failure(RuntimeException("Xiaomi Unlock HTTP $httpCode"))
        }
        if (responseText.isBlank()) {
            return Result.failure(RuntimeException("Empty response from Xiaomi Unlock server"))
        }

        val decryptedJson = runCatching {
            decryptUnlockResponse(responseText, session.ssecurity)
        }.getOrElse { err ->
            return Result.failure(RuntimeException("Failed to decrypt server response: ${err.message}", err))
        }

        return Result.success(decryptedJson)
    }

    private fun followRedirectsCollectingCookies(
        startUrl: String,
        passportCookies: String,
        deviceId: String,
        sink: MutableMap<String, String>
    ) {
        var currentUrl = startUrl
        var hops = 0
        while (hops < 8) {
            val conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                instanceFollowRedirects = false
                connectTimeout = 15_000
                readTimeout = 15_000
                setRequestProperty("User-Agent", MIGATE_UA)
                val mergedCookie = listOf(
                    cookieHeaderForHop(currentUrl, passportCookies, deviceId),
                    sink.entries.joinToString("; ") { "${it.key}=${it.value}" }
                ).filter { it.isNotBlank() }.joinToString("; ")
                if (mergedCookie.isNotBlank()) setRequestProperty("Cookie", mergedCookie)
            }

            val code = conn.responseCode
            val setCookies = conn.headerFields.entries
                .filter { it.key != null && it.key.equals("Set-Cookie", ignoreCase = true) }
                .flatMap { it.value }
            for (header in setCookies) {
                val firstPart = header.substringBefore(';').trim()
                val eq = firstPart.indexOf('=')
                if (eq > 0) {
                    val name = firstPart.substring(0, eq).trim()
                    val value = firstPart.substring(eq + 1).trim()
                    // passToken is never kept: the collected cookies go to the unlock hosts with every request.
                    if (name != "passToken" && value.isNotEmpty() && !value.equals("EXPIRED", ignoreCase = true) &&
                        !value.equals("deleted", ignoreCase = true)
                    ) {
                        sink[name] = value
                    }
                }
            }

            val location = conn.getHeaderField("Location")
            conn.disconnect()

            if (code in 300..399 && !location.isNullOrBlank()) {
                currentUrl = URL(URL(currentUrl), location).toString()
                hops++
            } else {
                break
            }
        }
    }

    private fun httpGet(url: String, cookieHeader: String, userAgent: String): String {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 15_000
            readTimeout = 15_000
            setRequestProperty("User-Agent", userAgent)
            setRequestProperty("Accept", "application/json;charset=UTF-8")
            setRequestProperty("Accept-Language", "en-US,en;q=0.9")
            if (cookieHeader.isNotBlank()) setRequestProperty("Cookie", cookieHeader)
        }
        return try {
            val stream = if (conn.responseCode in 200..299) conn.inputStream else (conn.errorStream ?: conn.inputStream)
            stream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    class UnauthorizedSessionException(message: String) : RuntimeException(message)

    companion object {
        const val SERVICELOGIN_URL = "https://account.xiaomi.com/pass/serviceLogin"
        const val REGION_URL = "https://account.xiaomi.com/pass/user/login/region"
        const val CONFIGURATION_URL = "https://api.account.xiaomi.com/pass/configuration"
        const val UNLOCK_SID = "miui_unlocktool_client"
        const val CLIENT_ID = "2"
        const val CLIENT_VERSION = "7.6.727.43"
        private const val MIGATE_UA = "offici5l/migate"
        private const val XIAOMI_PC_SUITE_UA = "XiaomiPCSuite"

        private val HMAC_KEY = "2tBeoEyJTunmWUGq7bQH2Abn0k2NhhurOaqBfyxCuLVgn4AVj7swcawe53uDUno"
            .toByteArray(StandardCharsets.UTF_8)
        private val AES_IV = "0102030405060708".toByteArray(StandardCharsets.US_ASCII)

        fun buildPassportCookieHeader(passToken: String, userId: String, deviceId: String): String {
            val parts = mutableListOf<String>()
            if (deviceId.isNotBlank()) parts += "deviceId=$deviceId"
            if (passToken.isNotBlank()) parts += "passToken=$passToken"
            if (userId.isNotBlank()) parts += "userId=$userId"
            return parts.joinToString("; ")
        }

        /**
         * The long-lived passToken belongs to the Passport host only. The other hosts of the service-ticket redirect
         * chain authenticate by the signed URL, so they get the device id at most.
         */
        fun cookieHeaderForHop(url: String, passportCookies: String, deviceId: String): String {
            val target = runCatching { URL(url) }.getOrNull()
            val isPassport = target?.protocol == "https" && target.host.equals("account.xiaomi.com", ignoreCase = true)
            return when {
                isPassport -> passportCookies
                deviceId.isNotBlank() -> "deviceId=$deviceId"
                else -> ""
            }
        }

        fun parseXiaomiPrefixJson(raw: String): JSONObject? {
            val clean = if (raw.startsWith("&&&START&&&")) raw.substring(11) else raw
            return runCatching { JSONObject(clean.trim()) }.getOrNull()
        }

        fun buildEncryptedQueryParams(
            path: String,
            paramsRaw: Map<String, String>,
            ssecurity: String
        ): LinkedHashMap<String, String> {
            val params = LinkedHashMap<String, String>()
            for ((k, v) in paramsRaw) {
                params[k] = if (k == "data") {
                    Base64.getEncoder().encodeToString(v.toByteArray(StandardCharsets.UTF_8))
                } else {
                    v
                }
            }
            params["sid"] = UNLOCK_SID

            val paramOrder = params.keys.sorted()
            val signParams = paramOrder.joinToString("&") { "$it=${params[it]}" }
            val signStr = "POST\n$path\n$signParams"

            val hmacHexBytes = hmacSha1Hex(signStr.toByteArray(StandardCharsets.UTF_8))
                .toByteArray(StandardCharsets.UTF_8)
            val ssecurityKey = Base64.getDecoder().decode(ssecurity)
            val currentSign = aesCbcEncryptBase64(hmacHexBytes, ssecurityKey)

            val encryptedMap = LinkedHashMap<String, String>()
            val encodedSegments = mutableListOf<String>()
            for (k in paramOrder) {
                val enc = aesCbcEncryptBase64(params[k]!!.toByteArray(StandardCharsets.UTF_8), ssecurityKey)
                encryptedMap[k] = enc
                encodedSegments += "$k=$enc"
            }
            encodedSegments += "sign=$currentSign"
            encodedSegments += ssecurity

            val sha1Input = "POST&$path&${encodedSegments.joinToString("&")}"
            val sha1Bytes = MessageDigest.getInstance("SHA-1")
                .digest(sha1Input.toByteArray(StandardCharsets.UTF_8))
            val signature = Base64.getEncoder().encodeToString(sha1Bytes)

            encryptedMap["sign"] = currentSign
            encryptedMap["signature"] = signature
            return encryptedMap
        }

        fun decryptUnlockResponse(responseBase64: String, ssecurity: String): JSONObject {
            val keyBytes = Base64.getDecoder().decode(ssecurity)
            val outerCipher = Base64.getDecoder().decode(responseBase64.trim())
            val plainInnerBase64 = aesCbcDecryptBytes(outerCipher, keyBytes)
            val innerJsonBytes = Base64.getDecoder().decode(String(plainInnerBase64, StandardCharsets.UTF_8).trim())
            return JSONObject(String(innerJsonBytes, StandardCharsets.UTF_8))
        }

        fun hmacSha1Hex(data: ByteArray): String {
            val mac = Mac.getInstance("HmacSHA1")
            mac.init(SecretKeySpec(HMAC_KEY, "HmacSHA1"))
            return mac.doFinal(data).joinToString("") { "%02x".format(it) }
        }

        fun aesCbcEncryptBase64(plaintext: ByteArray, keyBytes: ByteArray): String {
            val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(keyBytes, "AES"), IvParameterSpec(AES_IV))
            return Base64.getEncoder().encodeToString(cipher.doFinal(plaintext))
        }

        fun aesCbcDecryptBytes(ciphertext: ByteArray, keyBytes: ByteArray): ByteArray {
            val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "AES"), IvParameterSpec(AES_IV))
            return cipher.doFinal(ciphertext)
        }

        fun md5Hex(input: String): String {
            val digest = MessageDigest.getInstance("MD5").digest(input.toByteArray(StandardCharsets.UTF_8))
            return digest.joinToString("") { "%02x".format(it) }
        }

        fun randomAsciiLower(len: Int): String {
            val rng = SecureRandom()
            val chars = "abcdefghijklmnopqrstuvwxyz"
            return buildString(len) {
                repeat(len) { append(chars[rng.nextInt(chars.length)]) }
            }
        }

        fun mapUnlockError(code: Int, descEn: String = "", descCn: String = ""): AhaUnlockResponse {
            val rawDesc = descEn.ifBlank { descCn }
            val extractedHours = Regex("(\\d+)\\s*(?:hours?|hrs?|小时)", RegexOption.IGNORE_CASE)
                .find(rawDesc)
                ?.groupValues?.getOrNull(1)
                ?.toIntOrNull()

            val friendly = when (code) {
                10000 -> "Invalid request parameters (10000): verify device token, product codename, and Data Center zone."
                10005 -> "Expired nonce (10005): retry unlock to generate a fresh nonce."
                10013 -> rawDesc.ifBlank { "Device activation check failed (10013): SIM must be active on this Xiaomi account." }
                10023 -> "Yearly unlock limit reached (10023): this account already unlocked a device this year."
                20030 -> "Monthly unlock token limit reached (20030): retry on the 1st of next month."
                20031 -> "Account not bound to this device (20031): open Developer Options -> Mi Unlock Status -> Add account and device, or switch Data Center Zone."
                20033 -> "Account restricted by Xiaomi security (20033): enable Find Device and retry or use another account."
                20035 -> "Unlock client version rejected (20035): clientVersion $CLIENT_VERSION needs update."
                20036 -> {
                    val hText = if (extractedHours != null) "$extractedHours hours" else "the remaining cooldown"
                    "Wait $hText before unlocking (20036). Do NOT re-add your account in Developer Options or the countdown resets."
                }
                20038 -> "Device is locked via Find Device on another Xiaomi account (20038). Disable Locate Device at i.mi.com."
                20039 -> "Device hardware token verification failed (20039)."
                20041 -> "Mi Account has no linked recovery phone number (20041)."
                20045 -> "Account region does not match device region or selected Data Center Zone (20045). Switch Data Center Zone in Step 1."
                30002 -> "Unlock authorization required (30002): apply in Mi Apply / bind account in Mi Unlock Status, or change Data Center Zone."
                else -> rawDesc.ifBlank { "Xiaomi server rejected unlock request (code $code)." }
            }

            return AhaUnlockResponse(
                success = false,
                code = code,
                waitHours = if (code == 20036 || code == 10013) extractedHours else null,
                description = friendly,
                needsRelogin = code == 401
            )
        }

        private fun describeRawApiError(json: JSONObject): String {
            val code = json.optInt("code", -1)
            val descEn = json.optString("descEN")
            val desc = json.optString("description")
            return mapUnlockError(code, descEn, desc).description
        }
    }
}
