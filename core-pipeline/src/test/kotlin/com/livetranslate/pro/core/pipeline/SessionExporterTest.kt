package com.livetranslate.pro.core.pipeline

import org.junit.Assert.assertTrue
import org.junit.Test

class SessionExporterTest {

    @Test
    fun `exports session subtitles to valid TXT, SRT, and JSON`() {
        val items = listOf(
            SubtitleEntity(
                id = 1,
                sessionId = 1,
                timestampMs = 1_700_000_000_000L,
                sourceLang = "en",
                targetLang = "ru",
                sourceText = "Check mud pump pressure",
                translatedText = "Проверьте давление бурового насоса",
                asrConfidence = 0.92f,
                latencyMs = 740L
            ),
            SubtitleEntity(
                id = 2,
                sessionId = 1,
                timestampMs = 1_700_000_004_500L,
                sourceLang = "tr",
                targetLang = "ru",
                sourceText = "Basınç vanasını kapatın",
                translatedText = "Закройте предохранительный клапан",
                asrConfidence = 0.89f,
                latencyMs = 910L
            )
        )

        val txt = SessionExporter.toTxt(items)
        assertTrue(txt.contains("EN→RU"))
        assertTrue(txt.contains("Проверьте давление бурового насоса"))

        val srt = SessionExporter.toSrt(items)
        assertTrue(srt.contains("00:00:00,000 --> 00:00:03,500"))
        assertTrue(srt.contains("00:00:04,500 --> 00:00:08,000"))

        val json = SessionExporter.toJson(items)
        assertTrue(json.contains("\"sourceLang\": \"tr\""))
    }
}
