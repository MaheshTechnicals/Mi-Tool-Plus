package com.maheshtechnicals.mitoolplus.core

import com.maheshtechnicals.mitoolplus.data.model.AccountApplyState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL

data class RawApiCallResult(
    val httpCode: Int?,
    val body: String,
    val elapsedMs: Long,
    val error: String? = null
)

sealed interface ApplyParseResult {
    data class Approved(val validUntil: String) : ApplyParseResult
    data class QuotaReached(val retryAfter: String) : ApplyParseResult
    data class Blocked(val until: String) : ApplyParseResult
    data object Rejected : ApplyParseResult
    data object MaybeApprovedRecheck : ApplyParseResult
    data object TokenExpired : ApplyParseResult
    data class Unknown(val apiCode: Int?, val applyResult: Int?, val note: String) : ApplyParseResult
}

data class CommunityApiResponse(
    val success: Boolean,
    val approved: Boolean,
    val tokenExpired: Boolean = false,
    val title: String,
    val detail: String,
    /** What the reply says about the account, or null when it says nothing new. */
    val accountState: AccountApplyState? = null
)

/**
 * HTTP client for the Xiaomi Community Global HyperOS Bootloader Unlock API
 * (`sgp-api.buy.mi.com/bbs/api/global/...`).
 */
class XiaomiCommunityClient {

    companion object {
        const val API_HOST = "sgp-api.buy.mi.com"
        private const val BASE_URL = "https://$API_HOST/bbs/api/global"
        private const val STATE_ENDPOINT = "$BASE_URL/user/bl-switch/state"
        private const val APPLY_ENDPOINT = "$BASE_URL/apply/bl-auth"
        private const val VERSION_CODE = "500411"
        private const val VERSION_NAME = "5.4.11"
        private const val USER_AGENT = "okhttp/4.12.0"

        internal fun parseStatusBody(body: String): AccountApplyState {
            val root = runCatching { JSONObject(body.trim()) }.getOrNull()
                ?: return AccountApplyState.Unknown("Malformed JSON response")
            val code = root.optInt("code", -1)
            if (code == 100004) return AccountApplyState.TokenExpired
            val data = root.optJSONObject("data")
                ?: return AccountApplyState.Unknown("code=$code (missing data)")

            val isPass = data.optInt("is_pass", -1)
            val buttonState = data.optInt("button_state", -1)
            val deadline = data.optString("deadline_format", "")

            return when {
                isPass == 1 -> AccountApplyState.Approved(until = deadline.ifBlank { "1 year" })
                buttonState == 1 -> AccountApplyState.ReadyToApply
                isPass == 4 && buttonState == 2 -> AccountApplyState.Blocked(until = deadline.ifBlank { "Unknown" })
                isPass == 4 && buttonState == 3 -> AccountApplyState.AccountTooNew
                else -> AccountApplyState.Unknown("code=$code, is_pass=$isPass, button_state=$buttonState")
            }
        }

        internal fun parseApplyBody(body: String): ApplyParseResult {
            val root = runCatching { JSONObject(body.trim()) }.getOrNull()
                ?: return ApplyParseResult.Unknown(null, null, "Non-JSON response")
            val code = root.optInt("code", -1)
            val data = root.optJSONObject("data")
            val applyResult = if (data != null && data.has("apply_result")) data.optInt("apply_result", -1) else null
            val deadline = data?.optString("deadline_format", "").orEmpty()

            return when (code) {
                0 -> when (applyResult) {
                    1 -> ApplyParseResult.Approved(validUntil = deadline)
                    3 -> ApplyParseResult.QuotaReached(retryAfter = deadline.ifBlank { "Next Beijing midnight" })
                    4 -> ApplyParseResult.Blocked(until = deadline.ifBlank { "Unknown date" })
                    else -> ApplyParseResult.Unknown(code, applyResult, "code=0, apply_result=$applyResult")
                }
                100001 -> ApplyParseResult.Rejected
                100003 -> ApplyParseResult.MaybeApprovedRecheck
                100004 -> ApplyParseResult.TokenExpired
                else -> ApplyParseResult.Unknown(code, applyResult, "code=$code, apply_result=$applyResult")
            }
        }
    }

    suspend fun checkStatusTyped(
        rawToken: String,
        deviceId: String
    ): Pair<AccountApplyState, RawApiCallResult> = withContext(Dispatchers.IO) {
        checkStatusBlocking(rawToken, deviceId)
    }

    fun checkStatusBlocking(
        rawToken: String,
        deviceId: String
    ): Pair<AccountApplyState, RawApiCallResult> {
        val cleanToken = XiaomiCookieParser.extractTokenFromInput(rawToken)
        if (cleanToken.isBlank()) {
            return AccountApplyState.TokenExpired to RawApiCallResult(null, "", 0L, "Invalid token")
        }
        val cookieHeader = buildCookieHeader(cleanToken, deviceId)
        val start = System.nanoTime()
        return try {
            val (code, body) = executeRaw("GET", STATE_ENDPOINT, cookieHeader, null)
            val elapsedMs = (System.nanoTime() - start) / 1_000_000L
            val parsed = if (body.isNotBlank()) parseStatusBody(body) else AccountApplyState.Unknown("HTTP $code")
            parsed to RawApiCallResult(code, redactBody(body, cleanToken), elapsedMs)
        } catch (e: Exception) {
            val elapsedMs = (System.nanoTime() - start) / 1_000_000L
            val msg = (e.message ?: "Network error").replace(cleanToken, "[REDACTED]")
            AccountApplyState.Unknown(msg) to RawApiCallResult(null, "", elapsedMs, msg)
        }
    }

    fun sendApplyBlocking(
        rawToken: String,
        deviceId: String
    ): Pair<ApplyParseResult, RawApiCallResult> {
        val cleanToken = XiaomiCookieParser.extractTokenFromInput(rawToken)
        if (cleanToken.isBlank()) {
            return ApplyParseResult.TokenExpired to RawApiCallResult(null, "", 0L, "Invalid token")
        }
        val cookieHeader = buildCookieHeader(cleanToken, deviceId)
        val start = System.nanoTime()
        return try {
            val (code, body) = executeRaw("POST", APPLY_ENDPOINT, cookieHeader, """{"is_retry":true}""")
            val elapsedMs = (System.nanoTime() - start) / 1_000_000L
            val parsed = parseApplyBody(body)
            parsed to RawApiCallResult(code, redactBody(body, cleanToken), elapsedMs)
        } catch (e: Exception) {
            val elapsedMs = (System.nanoTime() - start) / 1_000_000L
            val msg = (e.message ?: "Network error").replace(cleanToken, "[REDACTED]")
            ApplyParseResult.Unknown(null, null, msg) to RawApiCallResult(null, "", elapsedMs, msg)
        }
    }

    suspend fun preWarmConnection(rawToken: String, deviceId: String): Boolean = withContext(Dispatchers.IO) {
        val results = (1..2).map { async { checkStatusTyped(rawToken, deviceId).second } }.awaitAll()
        results.any { it.httpCode != null }
    }

    suspend fun checkAndApply(
        rawToken: String,
        deviceId: String = XiaomiCookieParser.generateDeviceId()
    ): CommunityApiResponse = withContext(Dispatchers.IO) {
        val (status, rawStatus) = checkStatusTyped(rawToken, deviceId)
        when (status) {
            AccountApplyState.TokenExpired -> return@withContext CommunityApiResponse(
                success = false,
                approved = false,
                tokenExpired = true,
                title = "Cookie Expired or Invalid",
                detail = "Xiaomi returned code 100004. Sign in again via Xiaomi WebView to refresh your token.",
                accountState = status
            )
            is AccountApplyState.Approved -> return@withContext CommunityApiResponse(
                success = true,
                approved = true,
                title = "Bootloader Unlock Approved",
                detail = "Permission active until ${status.until}.",
                accountState = status
            )
            is AccountApplyState.Blocked -> return@withContext CommunityApiResponse(
                success = false,
                approved = false,
                title = "Account Blocked / Cooldown",
                detail = "Blocked until ${status.until}.",
                accountState = status
            )
            AccountApplyState.AccountTooNew -> return@withContext CommunityApiResponse(
                success = false,
                approved = false,
                title = "Account Too New (<30 Days)",
                detail = "Xiaomi Community requires your account to be active for at least 30 days.",
                accountState = status
            )
            is AccountApplyState.Unknown -> return@withContext CommunityApiResponse(
                success = false,
                approved = false,
                title = if (rawStatus.error != null) "Network Error" else "Status Check Notice",
                detail = status.note
            )
            else -> Unit
        }

        val (applyRes, _) = sendApplyBlocking(rawToken, deviceId)
        when (applyRes) {
            is ApplyParseResult.Approved -> CommunityApiResponse(
                success = true,
                approved = true,
                title = "Unlock Permission Granted!",
                detail = if (applyRes.validUntil.isNotBlank()) {
                    "Valid until ${applyRes.validUntil}. Bind device in Developer Options -> Mi Unlock Status."
                } else {
                    "Bind your device in Developer Options -> Mi Unlock Status."
                },
                accountState = AccountApplyState.Approved(applyRes.validUntil.ifBlank { "Active" })
            )
            is ApplyParseResult.QuotaReached -> CommunityApiResponse(
                success = false,
                approved = false,
                title = "Daily Quota Reached",
                detail = "Quota full; retry at next 00:00 CST (${applyRes.retryAfter})."
            )
            is ApplyParseResult.Blocked -> CommunityApiResponse(
                success = false,
                approved = false,
                title = "Account Blocked / Cooldown",
                detail = "Blocked until ${applyRes.until}.",
                accountState = AccountApplyState.Blocked(applyRes.until)
            )
            ApplyParseResult.TokenExpired -> CommunityApiResponse(
                success = false,
                approved = false,
                tokenExpired = true,
                title = "Session Token Expired",
                detail = "Xiaomi returned code 100004. Sign in via WebView again to refresh token.",
                accountState = AccountApplyState.TokenExpired
            )
            ApplyParseResult.Rejected -> CommunityApiResponse(
                success = false,
                approved = false,
                title = "Request Rejected (Code 100001)",
                detail = "Application rejected by Xiaomi Community."
            )
            ApplyParseResult.MaybeApprovedRecheck -> CommunityApiResponse(
                success = false,
                approved = false,
                title = "Status Pending / Recheck",
                detail = "Server returned code 100003. Check eligibility status again."
            )
            is ApplyParseResult.Unknown -> CommunityApiResponse(
                success = false,
                approved = false,
                title = "Apply Response (${applyRes.apiCode ?: "error"})",
                detail = applyRes.note
            )
        }
    }

    private fun redactBody(body: String, token: String): String {
        return if (token.isNotBlank()) body.replace(token, "[REDACTED]") else body
    }

    private fun buildCookieHeader(token: String, deviceId: String): String {
        return "new_bbs_serviceToken=$token;versionCode=$VERSION_CODE;versionName=$VERSION_NAME;deviceId=$deviceId;"
    }

    private fun executeRaw(
        method: String,
        urlStr: String,
        cookieHeader: String,
        body: String?
    ): Pair<Int, String> {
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
            code to text
        } finally {
            conn.disconnect()
        }
    }
}
