package id.filekit.app.core

import android.content.Context

/** User settings, stored in plain SharedPreferences (no AndroidX). */
class Prefs(context: Context) {

    private val sp = context.applicationContext
        .getSharedPreferences("filekit", Context.MODE_PRIVATE)

    var language: Language
        get() = Language.fromKey(sp.getString(KEY_LANGUAGE, null))
        set(value) = sp.edit().putString(KEY_LANGUAGE, value.key).apply()

    var theme: ThemeMode
        get() = ThemeMode.fromKey(sp.getString(KEY_THEME, null))
        set(value) = sp.edit().putString(KEY_THEME, value.key).apply()

    private companion object {
        const val KEY_LANGUAGE = "language"
        const val KEY_THEME = "theme"
    }
}

enum class Language(val key: String, val tag: String?) {
    SYSTEM("system", null),
    ENGLISH("en", "en"),
    INDONESIAN("id", "id");

    companion object {
        fun fromKey(key: String?) = values().firstOrNull { it.key == key } ?: SYSTEM
    }
}

enum class ThemeMode(val key: String) {
    SYSTEM("system"),
    LIGHT("light"),
    DARK("dark");

    companion object {
        fun fromKey(key: String?) = values().firstOrNull { it.key == key } ?: SYSTEM
    }
}
