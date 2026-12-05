package com.miforge.mitool.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL

data class CommunityApiResponse(
    val success: Boolean,
    val approved: Boolean,
    val tokenExpired: Boolean = false,
    val title: String,
    val detail: String
)

/**
 * HTTP client for the Xiaomi Community Global HyperOS Bootloader Unlock API
 * (`sgp-api.buy.mi.com/bbs/api/global/...`).
 */
class XiaomiCommunityClient {

    companion object {
        private const val BASE_URL = "https://sgp-api.buy.mi.com/bbs/api/global"
        private const val STATE_ENDPOINT = "$BASE_URL/user/bl-switch/state"
        private const val APPLY_ENDPOINT = "$BASE_URL/apply/bl-auth"
        private const val VERSION_CODE = "500411"
        private const val VERSION_NAME = "5.4.11"
        private const val USER_AGENT = "okhttp/4.12.0"
    }

    suspend fun checkAndApply(
        rawToken: String,
        deviceId: String = XiaomiCookieParser.generateDeviceId()
    ): CommunityApiResponse = withContext(Dispatchers.IO) {
        val cleanToken = XiaomiCookieParser.extractTokenFromInput(rawToken)
        if (cleanToken.isBlank()) {
            return@withContext CommunityApiResponse(
                success = false,
                approved = false,
                tokenExpired = true,
                title = "Invalid Token Format",
                detail = "Sign in via Xiaomi WebView or paste a valid new_bbs_serviceToken."
            )
        }

        val cookieHeader = buildCookieHeader(cleanToken, deviceId)
        val stateResult = runCatching { requestJson("GET", STATE_ENDPOINT, cookieHeader, null) }
        val stateJson = stateResult.getOrElse { err ->
            return@withContext CommunityApiResponse(
                success = false,
                approved = false,
                title = "Network Error",
                detail = err.message ?: "Could not reach Xiaomi Community API"
            )
        }

        val stateCode = stateJson.optInt("code", -1)
        if (stateCode == 100004) {
            return@withContext CommunityApiResponse(
                success = false,
                approved = false,
                tokenExpired = true,
                title = "Cookie Expired or Invalid",
                detail = "Xiaomi returned code 100004. Sign in again via Xiaomi WebView to refresh your token."
            )
        }
        if (stateCode != 0) {
            val msg = stateJson.optString("msg", "Unknown server error")
            return@withContext CommunityApiResponse(
                success = false,
                approved = false,
                title = "Server Returned Code $stateCode",
                detail = msg
            )
        }

        val data = stateJson.optJSONObject("data")
        val isPass = data?.optInt("is_pass", 0) ?: 0
        val buttonState = data?.optInt("button_state", 0) ?: 0
        val deadline = data?.optString("deadline_format", "").orEmpty()

        if (isPass == 1) {
            return@withContext CommunityApiResponse(
                success = true,
                approved = true,
                title = "Bootloader Unlock Approved",
                detail = if (deadline.isNotBlank()) "Permission active until $deadline." else "Account is already approved to unlock."
            )
        }

        if (isPass == 4 && buttonState == 2) {
            return@withContext CommunityApiResponse(
                success = false,
                approved = false,
                title = "Account Blocked / Cooldown",
                detail = if (deadline.isNotBlank()) "Blocked until $deadline." else "Account is currently in cooldown."
            )
        }

        if (isPass == 4 && buttonState == 3) {
            return@withContext CommunityApiResponse(
                success = false,
                approved = false,
                title = "Account Too New (<30 Days)",
                detail = "Xiaomi Community requires your account to be active for at least 30 days."
            )
        }

        // buttonState == 1 (or other eligible states): submit unlock permission application
        val applyResult = runCatching {
            requestJson("POST", APPLY_ENDPOINT, cookieHeader, """{"is_retry":true}""")
        }
        val applyJson = applyResult.getOrElse { err ->
            return@withContext CommunityApiResponse(
                success = false,
                approved = false,
                title = "Apply Request Failed",
                detail = err.message ?: "Network error during bl-auth submission"
            )
        }

        val applyCode = applyJson.optInt("code", -1)
        when (applyCode) {
            100004 -> return@withContext CommunityApiResponse(
                success = false,
                approved = false,
                tokenExpired = true,
                title = "Session Token Expired",
                detail = "Xiaomi returned code 100004. Sign in via WebView again to refresh token."
            )
            100001 -> return@withContext CommunityApiResponse(
                success = false,
                approved = false,
                title = "Request Rejected (Code 100001)",
                detail = "Application rejected by Xiaomi Community."
            )
            100003 -> return@withContext CommunityApiResponse(
                success = false,
                approved = false,
                title = "Status Pending / Recheck",
                detail = "Server returned code 100003. Check eligibility status again."
            )
            0 -> Unit
            else -> return@withContext CommunityApiResponse(
                success = false,
                approved = false,
                title = "Apply Rejected (Code $applyCode)",
                detail = applyJson.optString("msg", "Request rejected by Xiaomi Community")
            )
        }

        val applyData = applyJson.optJSONObject("data")
        val applyResultCode = applyData?.optInt("apply_result", -1) ?: -1
        val applyDeadline = applyData?.optString("deadline_format", "").orEmpty()

        when (applyResultCode) {
            1 -> CommunityApiResponse(
                success = true,
                approved = true,
                title = "Unlock Permission Granted!",
                detail = if (applyDeadline.isNotBlank()) "Valid until $applyDeadline. Bind device in Developer Options -> Mi Unlock Status."
                else "Bind your device in Developer Options -> Mi Unlock Status."
            )
            3 -> CommunityApiResponse(
                success = false,
                approved = false,
                title = "Daily Quota Reached",
                detail = if (applyDeadline.isNotBlank()) "Quota full; retry at next 00:00 CST ($applyDeadline)."
                else "Daily quota reached. Arm Auto-Submit for 00:00 Beijing Time."
            )
            4 -> CommunityApiResponse(
                success = false,
                approved = false,
                title = "Account Blocked / Cooldown",
                detail = if (applyDeadline.isNotBlank()) "Blocked until $applyDeadline." else "Account temporarily blocked from applying."
            )
            else -> CommunityApiResponse(
                success = false,
                approved = false,
                title = "Response Received (apply_result=$applyResultCode)",
                detail = applyJson.toString()
            )
        }
    }

    private fun buildCookieHeader(token: String, deviceId: String): String {
        return "new_bbs_serviceToken=$token;versionCode=$VERSION_CODE;versionName=$VERSION_NAME;deviceId=$deviceId;"
    }

    private fun requestJson(
        method: String,
        urlStr: String,
        cookieHeader: String,
        body: String?
    ): JSONObject {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 10_000
            readTimeout = 10_000
            setRequestProperty("Cookie", cookieHeader)
            setRequestProperty("User-Agent", USER_AGENT)
            setRequestProperty("Accept", "application/json")
            setRequestProperty("Connection", "keep-alive")
            if (body != null) {
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=UTF-8")
            }
        }
        return try {
            if (body != null) {
                OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(body) }
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (text.isBlank()) error("HTTP $code with empty body")
            JSONObject(text)
        } finally {
            conn.disconnect()
        }
    }
}
