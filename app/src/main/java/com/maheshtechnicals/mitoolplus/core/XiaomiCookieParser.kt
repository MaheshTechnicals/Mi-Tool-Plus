package com.maheshtechnicals.mitoolplus.core

import java.util.UUID

/**
 * Extracts and redacts Xiaomi Account & Community tokens from WebView CookieManager headers.
 */
object XiaomiCookieParser {
    private val BBS_TOKEN_REGEX = Regex("(?:^|[;\\s,])new_bbs_serviceToken=([^;\\s\"']+)", RegexOption.IGNORE_CASE)
    private val USER_ID_REGEX = Regex("(?:^|[;\\s,])(?:userId|cUserId)=([^;\\s\"']+)", RegexOption.IGNORE_CASE)
    private val ALLOWED_LOGIN_HOST_SUFFIXES = listOf("mi.com", "xiaomi.com", "miui.com")

    data class ExtractedXiaomiAuth(
        val serviceToken: String,
        val userId: String?
    )

    fun extractServiceTokenFromCookies(cookieHeader: String): String? {
        if (cookieHeader.isBlank()) return null
        return BBS_TOKEN_REGEX.findAll(cookieHeader)
            .map { it.groupValues[1].trim() }
            .firstOrNull { value ->
                value.length >= 16 &&
                    !value.equals("deleted", ignoreCase = true) &&
                    !value.equals("null", ignoreCase = true) &&
                    !value.equals("none", ignoreCase = true)
            }
    }

    fun extractUserIdFromCookies(cookieHeader: String): String? {
        if (cookieHeader.isBlank()) return null
        return USER_ID_REGEX.findAll(cookieHeader)
            .map { it.groupValues[1].trim() }
            .firstOrNull { value ->
                value.isNotBlank() &&
                    !value.equals("deleted", ignoreCase = true) &&
                    !value.equals("null", ignoreCase = true) &&
                    !value.equals("0", ignoreCase = true)
            }
    }

    fun extractAuthFromCookies(cookieHeader: String): ExtractedXiaomiAuth? {
        val token = extractServiceTokenFromCookies(cookieHeader) ?: return null
        val userId = extractUserIdFromCookies(cookieHeader)
        return ExtractedXiaomiAuth(serviceToken = token, userId = userId)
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

    fun generateDeviceId(): String = UUID.randomUUID().toString().replace("-", "").take(16)
}
