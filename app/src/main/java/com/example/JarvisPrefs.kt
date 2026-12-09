package com.example

import android.content.SharedPreferences
import java.util.Locale

data class WakeWordMatch(
    val detected: Boolean,
    val trailingCommand: String
)

object JarvisPrefs {
    const val PREF_WAKE_WORD_ENABLED = "jarvis_wake_word_enabled"
    const val PREF_VOICE_LANGUAGE = "jarvis_voice_language"
    const val PREF_TTS_FEEDBACK_ENABLED = "jarvis_tts_enabled"

    const val LANG_AUTO = "auto"
    const val LANG_EN_IN = "en-IN"
    const val LANG_HI_IN = "hi-IN"

    fun isWakeWordEnabled(prefs: SharedPreferences): Boolean {
        return prefs.getBoolean(PREF_WAKE_WORD_ENABLED, false)
    }

    fun setWakeWordEnabled(prefs: SharedPreferences, enabled: Boolean) {
        prefs.edit().putBoolean(PREF_WAKE_WORD_ENABLED, enabled).apply()
    }

    fun getVoiceLanguage(prefs: SharedPreferences): String {
        val raw = prefs.getString(PREF_VOICE_LANGUAGE, LANG_AUTO) ?: LANG_AUTO
        return when (raw) {
            LANG_EN_IN, LANG_HI_IN, LANG_AUTO -> raw
            else -> LANG_AUTO
        }
    }

    fun setVoiceLanguage(prefs: SharedPreferences, language: String) {
        val normalized = when (language) {
            LANG_EN_IN, LANG_HI_IN -> language
            else -> LANG_AUTO
        }
        prefs.edit().putString(PREF_VOICE_LANGUAGE, normalized).apply()
    }

    fun isTtsFeedbackEnabled(prefs: SharedPreferences): Boolean {
        return prefs.getBoolean(PREF_TTS_FEEDBACK_ENABLED, false)
    }

    fun setTtsFeedbackEnabled(prefs: SharedPreferences, enabled: Boolean) {
        prefs.edit().putBoolean(PREF_TTS_FEEDBACK_ENABLED, enabled).apply()
    }

    fun resolveSpeechLocaleTag(langPref: String): String {
        return when (langPref) {
            LANG_HI_IN -> LANG_HI_IN
            LANG_EN_IN -> LANG_EN_IN
            else -> LANG_EN_IN
        }
    }

    fun containsDevanagari(text: String): Boolean {
        for (ch in text) {
            if (ch in '\u0900'..'\u097F') return true
        }
        return false
    }

    private val WAKE_PREFIX_REGEX = Regex(
        pattern = "^(?:(?:hey|hi|hello|ok|okay|oye|हे|हाय|हेलो|ओके|अरे)\\s+)?(?:jarvis|jarvish|jarves|जार्विस|जर्विस)[,\\s:;.!?-]*(.*)$",
        option = RegexOption.IGNORE_CASE
    )

    private val WAKE_INLINE_REGEX = Regex(
        pattern = "(?:\\b(?:hey|ok|okay)?\\s*(?:jarvis|jarvish|jarves)\\b|जार्विस|जर्विस)[,\\s:;.!?-]*(.*)$",
        option = RegexOption.IGNORE_CASE
    )

    fun detectWakeWordAndExtractCommand(spokenText: String): WakeWordMatch {
        val cleaned = spokenText.trim()
        if (cleaned.isEmpty()) return WakeWordMatch(detected = false, trailingCommand = "")

        WAKE_PREFIX_REGEX.matchEntire(cleaned)?.let { match ->
            return WakeWordMatch(
                detected = true,
                trailingCommand = match.groupValues.getOrElse(1) { "" }.trim()
            )
        }

        WAKE_INLINE_REGEX.find(cleaned)?.let { match ->
            return WakeWordMatch(
                detected = true,
                trailingCommand = match.groupValues.getOrElse(1) { "" }.trim()
            )
        }

        return WakeWordMatch(detected = false, trailingCommand = "")
    }

    fun languageLabel(langPref: String): String {
        return when (langPref) {
            LANG_EN_IN -> "English (IN)"
            LANG_HI_IN -> "Hindi (हिन्दी)"
            else -> "Auto (EN + HI)"
        }
    }
}
