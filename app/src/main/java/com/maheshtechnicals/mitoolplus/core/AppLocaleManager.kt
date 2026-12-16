package com.maheshtechnicals.mitoolplus.core

import android.content.Context
import android.content.res.Configuration
import java.util.Locale

enum class AppLanguage(val code: String, val nativeName: String) {
    SYSTEM("", "System default"),
    ENGLISH("en", "English"),
    VIETNAMESE("vi", "Tiếng Việt"),
    CHINESE("zh", "中文"),
    HINDI("hi", "हिन्दी"),
    SPANISH("es", "Español"),
    FRENCH("fr", "Français"),
    GERMAN("de", "Deutsch"),
    PORTUGUESE("pt", "Português"),
    RUSSIAN("ru", "Русский"),
    JAPANESE("ja", "日本語"),
    KOREAN("ko", "한국어"),
    ARABIC("ar", "العربية"),
    INDONESIAN("id", "Bahasa Indonesia"),
    TURKISH("tr", "Türkçe"),
    THAI("th", "ไทย"),
    ITALIAN("it", "Italiano"),
    DUTCH("nl", "Nederlands"),
    POLISH("pl", "Polski"),
    UKRAINIAN("uk", "Українська");

    companion object {
        fun fromCode(code: String?): AppLanguage =
            entries.firstOrNull { it.code == code } ?: SYSTEM
    }
}

object AppLocaleManager {
    private const val PREFS_NAME = "mitoolplus_locale"
    private const val LANGUAGE_KEY = "language"
    private const val APPLIED_LANGUAGE_KEY = "applied_language"

    fun attachBaseContext(context: Context): Context {
        val code = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(LANGUAGE_KEY, "")?.trim().orEmpty()
        val language = AppLanguage.fromCode(code)
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(APPLIED_LANGUAGE_KEY, language.code)
            .apply()
        if (language == AppLanguage.SYSTEM) return context

        val locale = Locale.forLanguageTag(language.code)
        val configuration = Configuration(context.resources.configuration)
        configuration.setLocale(locale)
        configuration.setLayoutDirection(locale)
        return context.createConfigurationContext(configuration)
    }

    fun persist(context: Context, language: AppLanguage): Boolean {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val changed = prefs.getString(LANGUAGE_KEY, "") != language.code
        prefs
            .edit()
            .putString(LANGUAGE_KEY, language.code)
            .apply()
        return changed
    }

    fun shouldRecreate(context: Context, language: AppLanguage): Boolean {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val applied = prefs.getString(APPLIED_LANGUAGE_KEY, "")?.trim().orEmpty()
        return applied != language.code
    }
}
