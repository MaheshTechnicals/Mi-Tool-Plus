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
        private const val USER_AGENT = "Mozilla/5.0 (Linux; Android 14; Xiaomi) AppleWebKit/537.36 Chrome/126.0 Mobile Safari/537.36"
    }

    suspend fun checkAndApply(rawToken: String): CommunityApiResponse = withContext(Dispatchers.IO) {
        val cookieHeader = buildCookieHeader(rawToken)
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
                title = "Cookie Expired or Invalid",
                detail = "Xiaomi returned code 100004. Paste a fresh new_bbs_serviceToken cookie."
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

        if (isPass == 4) {
            return@withContext CommunityApiResponse(
                success = true,
                approved = true,
                title = "Bootloader Unlock Approved",
                detail = if (deadline.isNotBlank()) "Permission active until $deadline." else "Account is already approved to unlock."
            )
        }

        if (buttonState == 2 || buttonState == 3) {
            return@withContext CommunityApiResponse(
                success = false,
                approved = false,
                title = "Account Not Eligible Yet",
                detail = if (deadline.isNotBlank()) "Cooldown or quota wait until $deadline." else "Xiaomi Community reported button_state=$buttonState."
            )
        }

        // Submit unlock permission application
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
        if (applyCode != 0) {
            return@withContext CommunityApiResponse(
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

    private fun buildCookieHeader(rawToken: String): String {
        val trimmed = rawToken.trim()
        return if (trimmed.contains("=")) trimmed
        else "new_bbs_serviceToken=$trimmed; popRunToken=$trimmed"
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
