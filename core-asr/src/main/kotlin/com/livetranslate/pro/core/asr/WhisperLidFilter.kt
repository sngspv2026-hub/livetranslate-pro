package com.livetranslate.pro.core.asr

/**
 * Pure-Kotlin Whisper language normalization & hallucination guard.
 * Preserves numeric/digit utterances ("20", "30", "100") while rejecting unsupported non-Latin/non-Cyrillic noise.
 */
object WhisperLidFilter {

    fun normalizeWhisperLangCode(raw: String?): String =
        raw.orEmpty()
            .replace("<|", "")
            .replace("|>", "")
            .trim()
            .lowercase()

    fun isUnsupportedNoiseHallucination(text: String): Boolean {
        if (text.isBlank()) return true
        val contentChars = text.filter { it.isLetterOrDigit() }
        if (contentChars.isEmpty()) return true
        // Digits ("20", "30", "100") are ALWAYS valid speech content, never hallucinations!
        val supportedCount = contentChars.count { ch ->
            ch.isDigit() ||
                ch in 'a'..'z' || ch in 'A'..'Z' ||
                ch in '\u0400'..'\u04FF' ||
                ch in "çğışöüÇĞİŞÖÜâîûÂÎÛ"
        }
        return supportedCount.toFloat() / contentChars.length.toFloat() < 0.6f
    }

    fun resolveAllowedLanguage(rawLang: String, text: String, allowedLangs: Set<String>): String {
        val cyrillic = text.count { it in '\u0400'..'\u04FF' }
        val turkishDiacritics = text.count { it in "çğışöüÇĞİŞÖÜ" }

        if (cyrillic >= 2) return "ru"
        if (turkishDiacritics >= 1) return "tr"

        if (rawLang in allowedLangs) return rawLang

        return when (rawLang) {
            "uk", "be", "bg", "sr", "kk", "ky", "mn" -> "ru"
            "az", "uz", "tk" -> "tr"
            else -> if ("en" in allowedLangs) "en" else allowedLangs.firstOrNull() ?: "en"
        }
    }
}
