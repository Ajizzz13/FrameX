package io.framex.app.ui

import android.content.Context
import android.content.SharedPreferences
import android.content.res.Configuration
import java.util.Locale

enum class AppLanguage(val key: String, val languageTag: String) {
    ENGLISH("en", "en"),
    INDONESIAN("id", "id");

    fun toLocale(): Locale = Locale.forLanguageTag(languageTag)

    companion object {
        fun fromKey(key: String?): AppLanguage = when (key?.lowercase(Locale.ROOT)) {
            "id", "in" -> INDONESIAN
            "en" -> ENGLISH
            else -> ENGLISH
        }
    }
}

class LanguagePreferences(private val prefs: SharedPreferences) {
    fun load(): AppLanguage =
        AppLanguage.fromKey(prefs.getString(KEY_LANGUAGE, AppLanguage.ENGLISH.key))

    fun save(language: AppLanguage) {
        prefs.edit().putString(KEY_LANGUAGE, language.key).apply()
    }

    companion object {
        const val KEY_LANGUAGE = "app_language"
    }
}

fun Context.readSavedAppLanguage(): AppLanguage = runCatching {
    val prefs = getSharedPreferences(ThemePreferences.PREFS_NAME, Context.MODE_PRIVATE)
    LanguagePreferences(prefs).load()
}.getOrDefault(AppLanguage.ENGLISH)

fun Context.wrapWithAppLanguage(language: AppLanguage): Context {
    val locale = language.toLocale()
    Locale.setDefault(locale)
    val config = Configuration(resources.configuration)
    config.setLocale(locale)
    config.setLayoutDirection(locale)
    return createConfigurationContext(config)
}
