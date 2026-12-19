package com.livetranslate.pro.core.glossary

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AhoCorasickGlossaryTest {

    private val processor = GlossaryProcessor()

    @Test
    fun `masks terms into T-placeholders respecting priority and restores after NMT drift`() {
        val terms = listOf(
            GlossaryTermEntity(sourceTerm = "pump", targetTerm = "насос", priority = 5),
            GlossaryTermEntity(sourceTerm = "mud pump", targetTerm = "буровой насос", priority = 20),
            GlossaryTermEntity(sourceTerm = "BOP", targetTerm = "ПВО", priority = 25, caseSensitive = true, matchInflections = false)
        )

        val masked = processor.maskForTranslation("Check the mud pump and BOP pressure now", terms)
        assertEquals("Check the <T1> and <T2> pressure now", masked.maskedText)
        assertEquals(2, masked.placeholders.size)

        // Simulate Marian NMT adding spaces and lowercasing placeholder tokens
        val simulatedMt = "Проверьте < t1 > и давление <T2> сейчас"
        val restored = processor.restoreAfterTranslation(simulatedMt, masked)
        assertEquals("Проверьте буровой насос и давление ПВО сейчас", restored)
    }

    @Test
    fun `respects caseSensitive flag and simple plural inflection matching`() {
        val terms = listOf(
            GlossaryTermEntity(sourceTerm = "PLC", targetTerm = "ПЛК", priority = 20, caseSensitive = true, matchInflections = false),
            GlossaryTermEntity(sourceTerm = "manifold", targetTerm = "манифольд", priority = 10, caseSensitive = false, matchInflections = true)
        )

        val masked = processor.maskForTranslation("Inspect plc wiring and manifolds", terms)
        // lowercase "plc" must NOT match case-sensitive "PLC"; plural "manifolds" MUST match "manifold"
        assertEquals("Inspect plc wiring and <T1>", masked.maskedText)
        assertEquals("Осмотрите plc проводку и манифольд", processor.restoreAfterTranslation("Осмотрите plc проводку и <T1>", masked))
    }

    @Test
    fun `builds concise LLM prompt constraints and round-trips CSV and JSON`() {
        val terms = listOf(
            GlossaryTermEntity(domain = "drilling", sourceLang = "en", targetLang = "ru", sourceTerm = "top drive", targetTerm = "верхний привод (СВП)", priority = 20),
            GlossaryTermEntity(domain = "oil_gas", sourceLang = "tr", targetLang = "ru", sourceTerm = "sondaj çamuru", targetTerm = "буровой раствор", priority = 18)
        )

        val promptHints = processor.buildLlmPromptHints("Start the top drive immediately", terms)
        assertTrue(promptHints.contains("\"top drive\" => \"верхний привод (СВП)\""))

        val csv = processor.exportCsv(terms)
        val fromCsv = processor.importCsv(csv)
        assertEquals(2, fromCsv.size)
        assertEquals("верхний привод (СВП)", fromCsv[0].targetTerm)
        assertEquals("sondaj çamuru", fromCsv[1].sourceTerm)

        val json = processor.exportJson(terms)
        val fromJson = processor.importJson(json)
        assertEquals(2, fromJson.size)
        assertEquals("буровой раствор", fromJson[1].targetTerm)
    }
}
