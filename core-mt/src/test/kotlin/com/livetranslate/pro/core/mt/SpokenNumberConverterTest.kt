package com.livetranslate.pro.core.mt

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SpokenNumberConverterTest {

    @Test
    fun `translates standalone 10, 20, 30, 100 into Turkish, Russian, and English words`() {
        assertTrue(SpokenNumberConverter.isStandaloneNumberUtterance("20"))
        assertTrue(SpokenNumberConverter.isStandaloneNumberUtterance("20, 30."))
        assertFalse(SpokenNumberConverter.isStandaloneNumberUtterance("Check 20 bar pressure"))

        assertEquals("Yirmi", SpokenNumberConverter.translateStandaloneNumbers("20", "tr"))
        assertEquals("Otuz", SpokenNumberConverter.translateStandaloneNumbers("30", "tr"))
        assertEquals("On, yirmi, otuz, yüz", SpokenNumberConverter.translateStandaloneNumbers("10, 20, 30, 100", "tr"))
        assertEquals("Двадцать, тридцать", SpokenNumberConverter.translateStandaloneNumbers("20, 30", "ru"))
        assertEquals("Twenty, thirty", SpokenNumberConverter.translateStandaloneNumbers("20, 30", "en"))
    }
}
