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

    /** OCR: the last languages picked ("eng", "ind", "eng+ind"); null before the first time. */
    var ocrLanguage: String?
        get() = sp.getString(KEY_OCR_LANGUAGE, null)
        set(value) = sp.edit().putString(KEY_OCR_LANGUAGE, value).apply()

    /** OCR: also write a TXT file. */
    var ocrText: Boolean
        get() = sp.getBoolean(KEY_OCR_TEXT, false)
        set(value) = sp.edit().putBoolean(KEY_OCR_TEXT, value).apply()

    /** Scanner: "colour", "grey" or "bw". */
    var scanColour: String?
        get() = sp.getString(KEY_SCAN_COLOUR, null)
        set(value) = sp.edit().putString(KEY_SCAN_COLOUR, value).apply()

    /** Scanner: the paper's name in [id.filekit.app.core.pdf.Paper]. */
    var scanPaper: String?
        get() = sp.getString(KEY_SCAN_PAPER, null)
        set(value) = sp.edit().putString(KEY_SCAN_PAPER, value).apply()

    private companion object {
        const val KEY_LANGUAGE = "language"
        const val KEY_THEME = "theme"
        const val KEY_OCR_LANGUAGE = "ocr_language"
        const val KEY_OCR_TEXT = "ocr_text"
        const val KEY_SCAN_COLOUR = "scan_colour"
        const val KEY_SCAN_PAPER = "scan_paper"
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
