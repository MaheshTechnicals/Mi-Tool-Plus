package com.maheshtechnicals.mitoolplus.core

import java.util.UUID

/**
 * Extracts and redacts Xiaomi Account, Passport (`passToken`), and Community tokens
 * from WebView CookieManager headers and Set-Cookie responses.
 */
object XiaomiCookieParser {
    private val BBS_TOKEN_REGEX = Regex("(?:^|[;\\s,])new_bbs_serviceToken=([^;\\s\"']+)", RegexOption.IGNORE_CASE)
    private val SERVICE_TOKEN_REGEX = Regex("(?:^|[;\\s,])serviceToken=([^;\\s\"']+)", RegexOption.IGNORE_CASE)
    private val PASS_TOKEN_REGEX = Regex("(?:^|[;\\s,])passToken=([^;\\s\"']+)", RegexOption.IGNORE_CASE)
    private val DEVICE_ID_REGEX = Regex("(?:^|[;\\s,])deviceId=([^;\\s\"']+)", RegexOption.IGNORE_CASE)
    private val USER_ID_REGEX = Regex("(?:^|[;\\s,])userId=([^;\\s\"']+)", RegexOption.IGNORE_CASE)
    private val C_USER_ID_REGEX = Regex("(?:^|[;\\s,])cUserId=([^;\\s\"']+)", RegexOption.IGNORE_CASE)
    private val ALLOWED_LOGIN_HOST_SUFFIXES = listOf("mi.com", "xiaomi.com", "miui.com")

    data class ExtractedXiaomiAuth(
        val userId: String?,
        val cUserId: String? = null,
        val passToken: String? = null,
        val deviceId: String? = null,
        val communityToken: String? = null,
        val unlockServiceToken: String? = null
    ) {
        val serviceToken: String get() = communityToken.orEmpty()
        val hasAnyAuth: Boolean get() = !passToken.isNullOrBlank() || !communityToken.isNullOrBlank()
    }

    private fun isValidCookieValue(value: String?, minLen: Int = 1): Boolean {
        val clean = value?.trim().orEmpty()
        if (clean.length < minLen) return false
        return !clean.equals("deleted", ignoreCase = true) &&
            !clean.equals("EXPIRED", ignoreCase = true) &&
            !clean.equals("null", ignoreCase = true) &&
            !clean.equals("none", ignoreCase = true)
    }

    fun extractServiceTokenFromCookies(cookieHeader: String): String? {
        if (cookieHeader.isBlank()) return null
        return BBS_TOKEN_REGEX.findAll(cookieHeader)
            .map { it.groupValues[1].trim() }
            .firstOrNull { isValidCookieValue(it, minLen = 16) }
    }

    fun extractUnlockServiceTokenFromCookies(cookieHeader: String): String? {
        if (cookieHeader.isBlank()) return null
        return SERVICE_TOKEN_REGEX.findAll(cookieHeader)
            .map { it.groupValues[1].trim() }
            .firstOrNull { isValidCookieValue(it, minLen = 16) }
    }

    fun extractPassTokenFromCookies(cookieHeader: String): String? {
        if (cookieHeader.isBlank()) return null
        return PASS_TOKEN_REGEX.findAll(cookieHeader)
            .map { it.groupValues[1].trim() }
            .firstOrNull { isValidCookieValue(it, minLen = 12) }
    }

    fun extractDeviceIdFromCookies(cookieHeader: String): String? {
        if (cookieHeader.isBlank()) return null
        return DEVICE_ID_REGEX.findAll(cookieHeader)
            .map { it.groupValues[1].trim() }
            .firstOrNull { isValidCookieValue(it, minLen = 6) }
    }

    fun extractUserIdFromCookies(cookieHeader: String): String? {
        if (cookieHeader.isBlank()) return null
        val direct = USER_ID_REGEX.findAll(cookieHeader)
            .map { it.groupValues[1].trim() }
            .firstOrNull { isValidCookieValue(it) && it != "0" }
        if (direct != null) return direct
        return C_USER_ID_REGEX.findAll(cookieHeader)
            .map { it.groupValues[1].trim() }
            .firstOrNull { isValidCookieValue(it) && it != "0" }
    }

    fun extractCUserIdFromCookies(cookieHeader: String): String? {
        if (cookieHeader.isBlank()) return null
        return C_USER_ID_REGEX.findAll(cookieHeader)
            .map { it.groupValues[1].trim() }
            .firstOrNull { isValidCookieValue(it) && it != "0" }
    }

    /**
     * Extracts all Xiaomi Passport (`passToken`, `userId`, `deviceId`) and Community (`new_bbs_serviceToken`)
     * session tokens from one or more concatenated WebView `CookieManager` headers.
     */
    fun extractFullAuthFromCookies(
        allCookiesHeader: String,
        unlockHostCookiesHeader: String = ""
    ): ExtractedXiaomiAuth? {
        val communityToken = extractServiceTokenFromCookies(allCookiesHeader)
        val passToken = extractPassTokenFromCookies(allCookiesHeader)
        val userId = extractUserIdFromCookies(allCookiesHeader)
        val cUserId = extractCUserIdFromCookies(allCookiesHeader)
        val deviceId = extractDeviceIdFromCookies(allCookiesHeader)
        val unlockSvc = extractUnlockServiceTokenFromCookies(unlockHostCookiesHeader)
        val auth = ExtractedXiaomiAuth(
            userId = userId,
            cUserId = cUserId,
            passToken = passToken,
            deviceId = deviceId,
            communityToken = communityToken,
            unlockServiceToken = unlockSvc
        )
        return if (auth.hasAnyAuth) auth else null
    }

    /**
     * Extracts minimal auth when at least `new_bbs_serviceToken` is required (kept for Mi Apply / tests).
     */
    fun extractAuthFromCookies(cookieHeader: String): ExtractedXiaomiAuth? {
        val token = extractServiceTokenFromCookies(cookieHeader) ?: return null
        val userId = extractUserIdFromCookies(cookieHeader)
        return ExtractedXiaomiAuth(
            userId = userId,
            cUserId = extractCUserIdFromCookies(cookieHeader),
            passToken = extractPassTokenFromCookies(cookieHeader),
            deviceId = extractDeviceIdFromCookies(cookieHeader),
            communityToken = token
        )
    }

    /**
     * Extracts token value either from raw pasted token text or a full Cookie string containing new_bbs_serviceToken=...
     */
    fun extractTokenFromInput(input: String): String {
        val trimmed = input.trim()
        if (trimmed.isEmpty()) return ""
        val fromCookies = extractServiceTokenFromCookies(trimmed)
        if (fromCookies != null) return fromCookies
        if (trimmed.contains(';') || trimmed.contains("new_bbs_serviceToken=", ignoreCase = true) || trimmed.contains('=')) {
            return ""
        }
        return trimmed
    }

    fun maskTokenPreview(token: String): String {
        val clean = token.trim()
        if (clean.isEmpty()) return ""
        if (clean.length <= 12) return "••••" + clean.takeLast(minOf(4, clean.length))
        return "${clean.take(6)}••••••••${clean.takeLast(4)}"
    }

    fun isAllowedXiaomiHost(host: String?): Boolean {
        val normalized = host?.lowercase()?.trim().orEmpty()
        if (normalized.isEmpty()) return false
        return ALLOWED_LOGIN_HOST_SUFFIXES.any { suffix ->
            normalized == suffix || normalized.endsWith(".$suffix")
        }
    }

    fun generateDeviceId(): String = "wb_" + UUID.randomUUID().toString()
}
