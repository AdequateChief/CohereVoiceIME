package com.coherevoiceime

import android.content.Context

enum class TranscriptMode(val optionValue: String) {
    CLEAN("clean"),
    VERBATIM("verbatim"),
}

enum class NewlineStyle(val sequence: String) {
    DOUBLE("\n\n"),
    SINGLE("\n"),
}

/**
 * Lightweight on-device preference store shared between [MainActivity] and [VoiceImeService].
 */
object AppPreferences {
    private const val PREFS_NAME = "cohere_voice_ime_prefs"
    private const val KEY_TRANSCRIPT_MODE = "transcript_mode"
    private const val KEY_VOICE_NEWLINE_ENABLED = "voice_newline_enabled"
    private const val KEY_NEWLINE_STYLE = "newline_style"

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun getTranscriptMode(context: Context): TranscriptMode {
        val stored = prefs(context).getString(KEY_TRANSCRIPT_MODE, null)
        return TranscriptMode.entries.firstOrNull {
            it.optionValue == stored || it.name == stored
        } ?: TranscriptMode.CLEAN
    }

    fun setTranscriptMode(context: Context, mode: TranscriptMode) {
        prefs(context).edit().putString(KEY_TRANSCRIPT_MODE, mode.optionValue).apply()
    }

    fun isVoiceNewlineEnabled(context: Context): Boolean {
        return prefs(context).getBoolean(KEY_VOICE_NEWLINE_ENABLED, true)
    }

    fun setVoiceNewlineEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_VOICE_NEWLINE_ENABLED, enabled).apply()
    }

    fun getNewlineStyle(context: Context): NewlineStyle {
        val stored = prefs(context).getString(KEY_NEWLINE_STYLE, null)
        return NewlineStyle.entries.firstOrNull { it.name == stored } ?: NewlineStyle.DOUBLE
    }

    fun setNewlineStyle(context: Context, style: NewlineStyle) {
        prefs(context).edit().putString(KEY_NEWLINE_STYLE, style.name).apply()
    }
}
