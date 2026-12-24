package com.livetranslate.pro.core.mt

/**
 * Translates standalone numbers / digit lists (e.g. "20", "30", "10, 20, 30", "100")
 * that Whisper ASR outputs as numeric digits into exact spoken words in RU, EN, or TR.
 * Fixes the classic issue where ASR transcribes "один..десять" as words but "20, 30" as digits.
 */
object SpokenNumberConverter {

    private val PURE_NUMBER_LIST_REGEX = Regex("""^\s*\d+(?:[\s,;.\-]+\d+)*[.!?]?\s*$""")

    fun isStandaloneNumberUtterance(text: String): Boolean =
        text.isNotBlank() && PURE_NUMBER_LIST_REGEX.matches(text)

    fun translateStandaloneNumbers(text: String, targetLang: String): String? {
        if (!isStandaloneNumberUtterance(text)) return null
        val nums = Regex("""\d+""").findAll(text).mapNotNull { it.value.toIntOrNull() }.toList()
        if (nums.isEmpty() || nums.any { it !in 0..9999 }) return null
        val lang = targetLang.lowercase()
        if (lang !in setOf("ru", "en", "tr")) return null
        return nums.joinToString(", ") { numberToWords(it, lang) }
            .replaceFirstChar { it.uppercase() }
    }

    fun numberToWords(n: Int, lang: String): String = when (lang.lowercase()) {
        "tr" -> toTurkish(n)
        "ru" -> toRussian(n)
        "en" -> toEnglish(n)
        else -> n.toString()
    }

    private fun toTurkish(n: Int): String {
        if (n == 0) return "sıfır"
        val ones = arrayOf("", "bir", "iki", "üç", "dört", "beş", "altı", "yedi", "sekiz", "dokuz")
        val tens = arrayOf("", "on", "yirmi", "otuz", "kırk", "elli", "altmış", "yetmiş", "seksen", "doksan")
        val parts = mutableListOf<String>()
        val th = n / 1000
        val hu = (n % 1000) / 100
        val te = (n % 100) / 10
        val on = n % 10
        if (th > 0) parts.add(if (th == 1) "bin" else "${ones[th]} bin")
        if (hu > 0) parts.add(if (hu == 1) "yüz" else "${ones[hu]} yüz")
        if (te > 0) parts.add(tens[te])
        if (on > 0) parts.add(ones[on])
        return parts.joinToString(" ")
    }

    private fun toEnglish(n: Int): String {
        if (n == 0) return "zero"
        val ones = arrayOf(
            "", "one", "two", "three", "four", "five", "six", "seven", "eight", "nine",
            "ten", "eleven", "twelve", "thirteen", "fourteen", "fifteen", "sixteen", "seventeen", "eighteen", "nineteen"
        )
        val tens = arrayOf("", "", "twenty", "thirty", "forty", "fifty", "sixty", "seventy", "eighty", "ninety")
        val parts = mutableListOf<String>()
        val th = n / 1000
        val hu = (n % 1000) / 100
        val rem = n % 100
        if (th > 0) parts.add("${ones[th]} thousand")
        if (hu > 0) parts.add("${ones[hu]} hundred")
        if (rem > 0) {
            if (rem < 20) parts.add(ones[rem])
            else {
                val t = tens[rem / 10]
                val o = ones[rem % 10]
                parts.add(if (o.isEmpty()) t else "$t-$o")
            }
        }
        return parts.joinToString(" ")
    }

    private fun toRussian(n: Int): String {
        if (n == 0) return "ноль"
        val ones = arrayOf(
            "", "один", "два", "три", "четыре", "пять", "шесть", "семь", "восемь", "девять",
            "десять", "одиннадцать", "двенадцать", "тринадцать", "четырнадцать", "пятнадцать",
            "шестнадцать", "семнадцать", "восемнадцать", "девятнадцать"
        )
        val tens = arrayOf("", "", "двадцать", "тридцать", "сорок", "пятьдесят", "шестьдесят", "семьдесят", "восемьдесят", "девяносто")
        val hundreds = arrayOf("", "сто", "двести", "триста", "четыреста", "пятьсот", "шестьсот", "семьсот", "восемьсот", "девятьсот")
        val parts = mutableListOf<String>()
        val th = n / 1000
        val hu = (n % 1000) / 100
        val rem = n % 100
        if (th > 0) {
            val thWord = when (th) {
                1 -> "одна тысяча"
                2 -> "две тысячи"
                3 -> "три тысячи"
                4 -> "четыре тысячи"
                else -> "${ones[th]} тысяч"
            }
            parts.add(thWord)
        }
        if (hu > 0) parts.add(hundreds[hu])
        if (rem > 0) {
            if (rem < 20) parts.add(ones[rem])
            else {
                parts.add(tens[rem / 10])
                if (rem % 10 > 0) parts.add(ones[rem % 10])
            }
        }
        return parts.joinToString(" ")
    }
}
