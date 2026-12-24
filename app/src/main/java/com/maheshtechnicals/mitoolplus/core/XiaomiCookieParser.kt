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

    // "name=value" is a cookie pair, not a bare token: a base64 token only has "=" at its very end.
    private val COOKIE_PAIR_REGEX = Regex("^[A-Za-z0-9_.-]+=[^=]")

    /** Cookies that make Xiaomi treat the WebView as already signed in. The trusted-device cookies are not listed. */
    val SIGN_IN_COOKIE_NAMES = listOf("passToken", "serviceToken", "new_bbs_serviceToken", "userId", "cUserId")

    /** Addresses whose cookies make up a WebView sign-in. */
    val SIGN_IN_COOKIE_URLS = listOf(
        "https://account.xiaomi.com/",
        "https://account.xiaomi.com/pass/",
        "https://account.xiaomi.com/pass/serviceLogin",
        "https://account.xiaomi.com/fe/service/login",
        "https://.xiaomi.com/",
        "https://unlock.update.miui.com/",
        "https://unlock.update.intl.miui.com/",
        "https://new-ams.c.mi.com/global/",
        "https://c.mi.com/",
        "https://c.mi.com/global/",
        "https://sgp-api.buy.mi.com/",
        "https://sgp-api.buy.mi.com/bbs/api/global/user/login-in"
    )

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
        val isCookieText = trimmed.any { it == ';' || it.isWhitespace() } ||
            trimmed.contains("new_bbs_serviceToken=", ignoreCase = true) ||
            COOKIE_PAIR_REGEX.containsMatchIn(trimmed)
        return if (isCookieText) "" else trimmed
    }

    /** Account IDs stay out of logs that can be shared; three digits are enough to tell two accounts apart. */
    fun maskUserId(userId: String): String {
        val clean = userId.trim()
        return if (clean.length <= 3) "****" else "****" + clean.takeLast(3)
    }

    private fun signInCookiesIn(header: String?, names: List<String>): List<String> =
        header.orEmpty().split(';').mapNotNull { pair ->
            val name = pair.substringBefore('=', "").trim()
            name.takeIf { it in names && isValidCookieValue(pair.substringAfter('=')) }
        }

    /**
     * Expires the cookies called [names]. CookieManager only overwrites a cookie whose domain and path match and does
     * not tell which they are, so every candidate is tried. Returns false when one of them is still there afterwards;
     * the caller then has to drop the whole cookie jar.
     */
    fun expireCookies(
        names: List<String>,
        getCookie: (String) -> String?,
        setCookie: (String, String) -> Unit,
        urls: List<String> = SIGN_IN_COOKIE_URLS
    ): Boolean {
        for (url in urls) {
            val present = signInCookiesIn(getCookie(url), names)
            if (present.isEmpty()) continue
            val address = url.substringAfter("://").substringBefore('?')
            val labels = address.substringBefore('/').trim('.').split('.')
            // No Domain attribute (host-only cookie), the host itself and each parent domain.
            val domains = listOf("") + (0..labels.size - 2).map { "; Domain=" + labels.drop(it).joinToString(".") }
            var prefix = ""
            val paths = mutableListOf("/")
            address.substringAfter('/', "").split('/').filter { it.isNotEmpty() }.forEach { segment ->
                prefix += "/$segment"
                paths += prefix
                paths += "$prefix/"
            }
            for (name in present) for (domain in domains) for (path in paths) {
                setCookie(url, "$name=; Max-Age=0; Path=$path; Secure$domain")
            }
        }
        return urls.none { signInCookiesIn(getCookie(it), names).isNotEmpty() }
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
