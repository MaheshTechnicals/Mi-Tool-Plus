package com.miforge.mitool.data.repository

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.miforge.mitool.data.model.DataCenterRegion
import com.miforge.mitool.data.model.MiAccountSession
import com.miforge.mitool.ui.theme.AppThemeMode
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.mitoolDataStore: DataStore<Preferences> by preferencesDataStore(name = "mitool_settings")

data class PersistedSettings(
    val themeMode: AppThemeMode = AppThemeMode.DARK,
    val account: MiAccountSession = MiAccountSession(),
    val communityToken: String = "",
    val communityAutoSubmit: Boolean = true,
    val communityOffsetMillis: Int = -150
)

/**
 * Persists user preferences, account session metadata, and Mi Apply timing settings via DataStore.
 */
class SettingsRepository(private val context: Context) {

    private object Keys {
        val THEME_MODE = stringPreferencesKey("theme_mode")
        val ACCOUNT_SIGNED_IN = booleanPreferencesKey("account_signed_in")
        val ACCOUNT_USER_ID = stringPreferencesKey("account_user_id")
        val ACCOUNT_REGION = stringPreferencesKey("account_region")
        val COMMUNITY_TOKEN = stringPreferencesKey("community_token")
        val COMMUNITY_AUTO_SUBMIT = booleanPreferencesKey("community_auto_submit")
        val COMMUNITY_OFFSET_MS = intPreferencesKey("community_offset_ms")
    }

    val settingsFlow: Flow<PersistedSettings> = context.mitoolDataStore.data.map { prefs ->
        val theme = prefs[Keys.THEME_MODE]?.let { name ->
            runCatching { AppThemeMode.valueOf(name) }.getOrNull()
        } ?: AppThemeMode.DARK

        val region = prefs[Keys.ACCOUNT_REGION]?.let { code ->
            DataCenterRegion.entries.firstOrNull { it.code == code }
        } ?: DataCenterRegion.AUTO

        val signedIn = prefs[Keys.ACCOUNT_SIGNED_IN] ?: false
        val userId = prefs[Keys.ACCOUNT_USER_ID].orEmpty()

        PersistedSettings(
            themeMode = theme,
            account = MiAccountSession(
                isSignedIn = signedIn && userId.isNotBlank(),
                userId = userId,
                displayName = userId,
                region = region
            ),
            communityToken = prefs[Keys.COMMUNITY_TOKEN].orEmpty(),
            communityAutoSubmit = prefs[Keys.COMMUNITY_AUTO_SUBMIT] ?: true,
            communityOffsetMillis = prefs[Keys.COMMUNITY_OFFSET_MS] ?: -150
        )
    }

    suspend fun setThemeMode(mode: AppThemeMode) {
        context.mitoolDataStore.edit { it[Keys.THEME_MODE] = mode.name }
    }

    suspend fun saveAccountSession(userId: String, region: DataCenterRegion) {
        context.mitoolDataStore.edit { prefs ->
            prefs[Keys.ACCOUNT_SIGNED_IN] = true
            prefs[Keys.ACCOUNT_USER_ID] = userId
            prefs[Keys.ACCOUNT_REGION] = region.code
        }
    }

    suspend fun updateRegion(region: DataCenterRegion) {
        context.mitoolDataStore.edit { it[Keys.ACCOUNT_REGION] = region.code }
    }

    suspend fun clearAccountSession() {
        context.mitoolDataStore.edit { prefs ->
            prefs[Keys.ACCOUNT_SIGNED_IN] = false
            prefs[Keys.ACCOUNT_USER_ID] = ""
        }
    }

    suspend fun saveCommunityConfig(token: String, autoSubmit: Boolean, offsetMillis: Int) {
        context.mitoolDataStore.edit { prefs ->
            prefs[Keys.COMMUNITY_TOKEN] = token
            prefs[Keys.COMMUNITY_AUTO_SUBMIT] = autoSubmit
            prefs[Keys.COMMUNITY_OFFSET_MS] = offsetMillis
        }
    }
}
