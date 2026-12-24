package com.livetranslate.pro.core.asr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WhisperLidFilterTest {

    @Test
    fun `never drops numeric utterances like 20, 30, 100 as noise hallucinations`() {
        assertFalse(WhisperLidFilter.isUnsupportedNoiseHallucination("20"))
        assertFalse(WhisperLidFilter.isUnsupportedNoiseHallucination("30."))
        assertFalse(WhisperLidFilter.isUnsupportedNoiseHallucination("10, 20, 30"))
        assertFalse(WhisperLidFilter.isUnsupportedNoiseHallucination("Раз, два, три"))
        assertFalse(WhisperLidFilter.isUnsupportedNoiseHallucination("Basınç 30 bar"))
    }

    @Test
    fun `drops Arabic or CJK background noise hallucinations`() {
        assertTrue(WhisperLidFilter.isUnsupportedNoiseHallucination("مرحبا بكم"))
        assertTrue(WhisperLidFilter.isUnsupportedNoiseHallucination("..."))
        assertTrue(WhisperLidFilter.isUnsupportedNoiseHallucination(""))
    }

    @Test
    fun `resolves Whisper LID strictly to installed languages with script priority`() {
        val allowed = setOf("ru", "en", "tr")
        assertEquals("ru", WhisperLidFilter.resolveAllowedLanguage("uk", "Раз, два, три", allowed))
        assertEquals("tr", WhisperLidFilter.resolveAllowedLanguage("ar", "Basınç vanası", allowed))
        assertEquals("tr", WhisperLidFilter.resolveAllowedLanguage("tr", "20", allowed))
        assertEquals("en", WhisperLidFilter.resolveAllowedLanguage("ar", "Check pressure", allowed))
        assertEquals("tr", WhisperLidFilter.normalizeWhisperLangCode("<|tr|>"))
    }
}
