package com.maheshtechnicals.mitoolplus.data.repository

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.maheshtechnicals.mitoolplus.core.XiaomiCookieParser
import com.maheshtechnicals.mitoolplus.core.timing.BurstEngine
import com.maheshtechnicals.mitoolplus.core.timing.TriggerPlanner
import com.maheshtechnicals.mitoolplus.data.model.DataCenterRegion
import com.maheshtechnicals.mitoolplus.data.model.MiAccountSession
import com.maheshtechnicals.mitoolplus.data.model.MiApplySettings
import com.maheshtechnicals.mitoolplus.data.model.NtpServerOption
import com.maheshtechnicals.mitoolplus.data.model.TimingProfile
import com.maheshtechnicals.mitoolplus.ui.theme.AppThemeMode
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.mitoolDataStore: DataStore<Preferences> by preferencesDataStore(name = "mitoolplus_settings")

data class PersistedSettings(
    val themeMode: AppThemeMode = AppThemeMode.DARK,
    val account: MiAccountSession = MiAccountSession(),
    val communityToken: String = "",
    val communityAutoSubmit: Boolean = true,
    val communityOffsetMillis: Int = -150,
    val deviceId: String = "",
    val applySettings: MiApplySettings = MiApplySettings()
)

/**
 * Persists user preferences, unified Xiaomi WebView SSO account session
 * (`passToken`, `unlockApi` serviceToken/ssecurity, `new_bbs_serviceToken`),
 * auto-detected region, and Mi Apply settings via DataStore.
 */
class SettingsRepository(private val context: Context) {

    private object Keys {
        val THEME_MODE = stringPreferencesKey("theme_mode")
        val ACCOUNT_SIGNED_IN = booleanPreferencesKey("account_signed_in")
        val ACCOUNT_USER_ID = stringPreferencesKey("account_user_id")
        val ACCOUNT_REGION = stringPreferencesKey("account_region")
        val DETECTED_REGION = stringPreferencesKey("detected_region")
        val ACCOUNT_METHOD = stringPreferencesKey("account_method")
        val COMMUNITY_TOKEN = stringPreferencesKey("community_token")
        val PASS_TOKEN = stringPreferencesKey("pass_token")
        val PASSPORT_DEVICE_ID = stringPreferencesKey("passport_device_id")
        val UNLOCK_SERVICE_TOKEN = stringPreferencesKey("unlock_service_token")
        val UNLOCK_SSECURITY = stringPreferencesKey("unlock_ssecurity")
        val UNLOCK_COOKIES_JSON = stringPreferencesKey("unlock_cookies_json")
        val COMMUNITY_AUTO_SUBMIT = booleanPreferencesKey("community_auto_submit")
        val COMMUNITY_OFFSET_MS = intPreferencesKey("community_offset_ms")
        val DEVICE_ID = stringPreferencesKey("device_id")

        val APPLY_PROFILE = stringPreferencesKey("apply_profile")
        val APPLY_CUSTOM_TIMINGS = stringPreferencesKey("apply_custom_timings")
        val APPLY_NTP_SERVER = stringPreferencesKey("apply_ntp_server")
        val APPLY_BURST_COUNT = intPreferencesKey("apply_burst_count")
        val APPLY_BURST_INTERVAL_MS = intPreferencesKey("apply_burst_interval_ms")
        val APPLY_USE_12H = booleanPreferencesKey("apply_use_12h")
        val APPLY_SHOW_MS = booleanPreferencesKey("apply_show_ms")
        val APPLY_KEEP_SCREEN_ON = booleanPreferencesKey("apply_keep_screen_on")
        val APPLY_WAIT_END_MS = longPreferencesKey("apply_wait_end_ms")
        val APPLY_WAIT_HOURS = intPreferencesKey("apply_wait_hours")
    }

    val settingsFlow: Flow<PersistedSettings> = context.mitoolDataStore.data.map { prefs ->
        val theme = prefs[Keys.THEME_MODE]?.let { name ->
            runCatching { AppThemeMode.valueOf(name) }.getOrNull()
        } ?: AppThemeMode.DARK

        val region = prefs[Keys.ACCOUNT_REGION]?.let { code ->
            DataCenterRegion.entries.firstOrNull { it.code == code }
        } ?: DataCenterRegion.AUTO

        val detectedRegion = prefs[Keys.DETECTED_REGION]?.let { code ->
            DataCenterRegion.entries.firstOrNull { it.code == code }
        }

        val signedIn = prefs[Keys.ACCOUNT_SIGNED_IN] ?: false
        val userId = prefs[Keys.ACCOUNT_USER_ID].orEmpty()
        val method = prefs[Keys.ACCOUNT_METHOD] ?: "Xiaomi WebView SSO"
        val token = prefs[Keys.COMMUNITY_TOKEN].orEmpty()
        val passToken = prefs[Keys.PASS_TOKEN].orEmpty()
        val passportDeviceId = prefs[Keys.PASSPORT_DEVICE_ID].orEmpty()
        val unlockServiceToken = prefs[Keys.UNLOCK_SERVICE_TOKEN].orEmpty()
        val unlockSsecurity = prefs[Keys.UNLOCK_SSECURITY].orEmpty()
        val unlockCookiesJson = prefs[Keys.UNLOCK_COOKIES_JSON].orEmpty()
        val deviceId = prefs[Keys.DEVICE_ID].orEmpty()

        val profile = prefs[Keys.APPLY_PROFILE]?.let {
            runCatching { TimingProfile.valueOf(it) }.getOrNull()
        } ?: TimingProfile.AUTO

        val customTimings = prefs[Keys.APPLY_CUSTOM_TIMINGS]
            ?.split(',')
            ?.mapNotNull { it.trim().toIntOrNull() }
            ?.let { TriggerPlanner.validateCustomTimings(it) }
            ?.takeIf { it.isNotEmpty() }
            ?: listOf(59_400, 59_600)

        val ntpServer = prefs[Keys.APPLY_NTP_SERVER]?.let {
            runCatching { NtpServerOption.valueOf(it) }.getOrNull()
        } ?: NtpServerOption.GOOGLE

        val burstCount = (prefs[Keys.APPLY_BURST_COUNT] ?: 20)
            .coerceIn(BurstEngine.MIN_BURST_COUNT, BurstEngine.MAX_BURST_COUNT)
        val burstInterval = (prefs[Keys.APPLY_BURST_INTERVAL_MS] ?: 100)
            .coerceIn(BurstEngine.MIN_BURST_INTERVAL_MS, BurstEngine.MAX_BURST_INTERVAL_MS)

        PersistedSettings(
            themeMode = theme,
            account = MiAccountSession(
                isSignedIn = signedIn && (userId.isNotBlank() || token.isNotBlank() || passToken.isNotBlank()),
                userId = userId,
                displayName = userId.ifBlank { if (token.isNotBlank() || passToken.isNotBlank()) "Xiaomi User" else "" },
                region = region,
                detectedRegion = detectedRegion,
                verificationMethod = method,
                communityToken = token,
                passToken = passToken,
                passportDeviceId = passportDeviceId,
                unlockServiceToken = unlockServiceToken,
                unlockSsecurity = unlockSsecurity,
                unlockCookiesJson = unlockCookiesJson,
                deviceId = deviceId
            ),
            communityToken = token,
            communityAutoSubmit = prefs[Keys.COMMUNITY_AUTO_SUBMIT] ?: true,
            communityOffsetMillis = prefs[Keys.COMMUNITY_OFFSET_MS] ?: -150,
            deviceId = deviceId,
            applySettings = MiApplySettings(
                timingProfile = profile,
                customTimingsMs = customTimings,
                ntpServer = ntpServer,
                burstCount = burstCount,
                burstIntervalMs = burstInterval,
                use12HourClock = prefs[Keys.APPLY_USE_12H] ?: true,
                showMilliseconds = prefs[Keys.APPLY_SHOW_MS] ?: true,
                keepScreenOn = prefs[Keys.APPLY_KEEP_SCREEN_ON] ?: true,
                unlockWaitEndMs = prefs[Keys.APPLY_WAIT_END_MS] ?: 0L,
                unlockWaitHours = prefs[Keys.APPLY_WAIT_HOURS] ?: 0
            )
        )
    }

    suspend fun ensureDeviceId(): String {
        var resolved = ""
        context.mitoolDataStore.edit { prefs ->
            val existing = prefs[Keys.DEVICE_ID]
            if (existing.isNullOrBlank()) {
                resolved = XiaomiCookieParser.generateDeviceId()
                prefs[Keys.DEVICE_ID] = resolved
            } else {
                resolved = existing
            }
        }
        return resolved
    }

    suspend fun setThemeMode(mode: AppThemeMode) {
        context.mitoolDataStore.edit { it[Keys.THEME_MODE] = mode.name }
    }

    suspend fun saveAccountSession(
        userId: String,
        region: DataCenterRegion,
        method: String = "Xiaomi WebView SSO",
        communityToken: String? = null,
        passToken: String? = null,
        passportDeviceId: String? = null,
        unlockServiceToken: String? = null,
        unlockSsecurity: String? = null,
        unlockCookiesJson: String? = null,
        detectedRegion: DataCenterRegion? = null
    ) {
        context.mitoolDataStore.edit { prefs ->
            prefs[Keys.ACCOUNT_SIGNED_IN] = true
            if (userId.isNotBlank()) prefs[Keys.ACCOUNT_USER_ID] = userId
            prefs[Keys.ACCOUNT_REGION] = region.code
            prefs[Keys.ACCOUNT_METHOD] = method
            if (detectedRegion != null) prefs[Keys.DETECTED_REGION] = detectedRegion.code
            if (communityToken != null) prefs[Keys.COMMUNITY_TOKEN] = communityToken
            if (passToken != null) prefs[Keys.PASS_TOKEN] = passToken
            if (passportDeviceId != null) prefs[Keys.PASSPORT_DEVICE_ID] = passportDeviceId
            if (unlockServiceToken != null) prefs[Keys.UNLOCK_SERVICE_TOKEN] = unlockServiceToken
            if (unlockSsecurity != null) prefs[Keys.UNLOCK_SSECURITY] = unlockSsecurity
            if (unlockCookiesJson != null) prefs[Keys.UNLOCK_COOKIES_JSON] = unlockCookiesJson
        }
    }

    suspend fun saveUnlockExchangeResult(
        unlockServiceToken: String,
        unlockSsecurity: String,
        unlockCookiesJson: String,
        detectedRegion: DataCenterRegion? = null
    ) {
        context.mitoolDataStore.edit { prefs ->
            prefs[Keys.UNLOCK_SERVICE_TOKEN] = unlockServiceToken
            prefs[Keys.UNLOCK_SSECURITY] = unlockSsecurity
            prefs[Keys.UNLOCK_COOKIES_JSON] = unlockCookiesJson
            if (detectedRegion != null) prefs[Keys.DETECTED_REGION] = detectedRegion.code
        }
    }

    suspend fun updateRegion(region: DataCenterRegion) {
        context.mitoolDataStore.edit { it[Keys.ACCOUNT_REGION] = region.code }
    }

    suspend fun clearAccountSession() {
        context.mitoolDataStore.edit { prefs ->
            prefs[Keys.ACCOUNT_SIGNED_IN] = false
            prefs[Keys.ACCOUNT_USER_ID] = ""
            prefs.remove(Keys.DETECTED_REGION)
            prefs[Keys.COMMUNITY_TOKEN] = ""
            prefs[Keys.PASS_TOKEN] = ""
            prefs[Keys.PASSPORT_DEVICE_ID] = ""
            prefs[Keys.UNLOCK_SERVICE_TOKEN] = ""
            prefs[Keys.UNLOCK_SSECURITY] = ""
            prefs[Keys.UNLOCK_COOKIES_JSON] = ""
        }
    }

    suspend fun saveCommunityConfig(token: String, autoSubmit: Boolean, offsetMillis: Int) {
        context.mitoolDataStore.edit { prefs ->
            prefs[Keys.COMMUNITY_TOKEN] = token
            prefs[Keys.COMMUNITY_AUTO_SUBMIT] = autoSubmit
            prefs[Keys.COMMUNITY_OFFSET_MS] = offsetMillis
        }
    }

    suspend fun saveApplySettings(settings: MiApplySettings) {
        context.mitoolDataStore.edit { prefs ->
            prefs[Keys.APPLY_PROFILE] = settings.timingProfile.name
            prefs[Keys.APPLY_CUSTOM_TIMINGS] = settings.customTimingsMs.joinToString(",")
            prefs[Keys.APPLY_NTP_SERVER] = settings.ntpServer.name
            prefs[Keys.APPLY_BURST_COUNT] = settings.burstCount
            prefs[Keys.APPLY_BURST_INTERVAL_MS] = settings.burstIntervalMs
            prefs[Keys.APPLY_USE_12H] = settings.use12HourClock
            prefs[Keys.APPLY_SHOW_MS] = settings.showMilliseconds
            prefs[Keys.APPLY_KEEP_SCREEN_ON] = settings.keepScreenOn
            prefs[Keys.APPLY_WAIT_END_MS] = settings.unlockWaitEndMs
            prefs[Keys.APPLY_WAIT_HOURS] = settings.unlockWaitHours
        }
    }
}
