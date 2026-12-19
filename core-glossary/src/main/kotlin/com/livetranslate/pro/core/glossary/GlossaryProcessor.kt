package com.livetranslate.pro.core.glossary

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import javax.inject.Inject
import javax.inject.Singleton

data class MaskedTranslationInput(
    val maskedText: String,
    val placeholders: Map<String, GlossaryTermEntity>,
    val appliedPairs: List<String>
)

/**
 * Applies technical glossaries before & after translation:
 * - For Marian / OPUS-MT: replaces matched terms with `<T1>`, `<T2>` placeholders before MT,
 *   then restores approved target terms after MT (tolerating minor spacing/case drift by NMT).
 * - For future LLM "Quality" mode: builds concise constraint prompt instructions.
 * - Supports full CSV and JSON import/export.
 */
@Singleton
class GlossaryProcessor @Inject constructor() {

    private val json = Json {
        prettyPrint = true
        ignoreUnknownKeys = true
    }

    fun maskForTranslation(sourceText: String, terms: List<GlossaryTermEntity>): MaskedTranslationInput {
        if (sourceText.isBlank() || terms.isEmpty()) {
            return MaskedTranslationInput(sourceText, emptyMap(), emptyList())
        }
        val matcher = AhoCorasickMatcher(terms)
        val spans = matcher.findNonOverlappingMatches(sourceText)
        if (spans.isEmpty()) {
            return MaskedTranslationInput(sourceText, emptyMap(), emptyList())
        }

        val sb = StringBuilder(sourceText.length + spans.size * 6)
        val placeholders = LinkedHashMap<String, GlossaryTermEntity>()
        val applied = ArrayList<String>(spans.size)
        var cursor = 0
        var idx = 1

        for (span in spans) {
            sb.append(sourceText, cursor, span.start)
            val tag = "<T$idx>"
            idx++
            sb.append(tag)
            placeholders[tag] = span.term
            applied.add("${span.term.sourceTerm} → ${span.term.targetTerm}")
            cursor = span.endExclusive
        }
        sb.append(sourceText, cursor, sourceText.length)

        return MaskedTranslationInput(
            maskedText = sb.toString(),
            placeholders = placeholders,
            appliedPairs = applied.distinct()
        )
    }

    fun restoreAfterTranslation(translatedText: String, masked: MaskedTranslationInput): String {
        if (masked.placeholders.isEmpty()) return translatedText
        var result = translatedText
        for ((tag, term) in masked.placeholders) {
            val number = tag.removePrefix("<T").removeSuffix(">")
            // Tolerate NMT whitespace/case drift such as "< T1 >", "<t1>", "T1" wrapped in angle brackets
            val flexibleRegex = Regex("""<\s*[Tt]\s*$number\s*>""")
            result = result.replace(flexibleRegex, term.targetTerm)
        }
        return result
    }

    /**
     * Generates deterministic terminology prompt constraints for future Local LLM / Quality mode.
     */
    fun buildLlmPromptHints(sourceText: String, terms: List<GlossaryTermEntity>): String {
        val matcher = AhoCorasickMatcher(terms)
        val spans = matcher.findNonOverlappingMatches(sourceText)
        if (spans.isEmpty()) return ""
        val lines = spans.map { it.term }.distinctBy { it.sourceTerm.lowercase() }
            .joinToString("\n") { "- \"${it.sourceTerm}\" => \"${it.targetTerm}\"" }
        return "Mandatory technical glossary:\n$lines"
    }

    fun exportCsv(terms: List<GlossaryTermEntity>): String {
        val sb = StringBuilder("domain,source_lang,target_lang,source_term,target_term,priority,case_sensitive,match_inflections\n")
        for (t in terms) {
            sb.append(
                listOf(
                    t.domain,
                    t.sourceLang,
                    t.targetLang,
                    csvEscape(t.sourceTerm),
                    csvEscape(t.targetTerm),
                    t.priority.toString(),
                    t.caseSensitive.toString(),
                    t.matchInflections.toString()
                ).joinToString(",")
            ).append('\n')
        }
        return sb.toString()
    }

    fun importCsv(csvText: String, dictionaryId: String = "imported_csv"): List<GlossaryTermEntity> {
        val lines = csvText.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        if (lines.isEmpty()) return emptyList()
        val startIdx = if (lines.first().lowercase().contains("source_term")) 1 else 0
        val out = ArrayList<GlossaryTermEntity>()
        for (i in startIdx until lines.size) {
            val cols = parseCsvLine(lines[i])
            if (cols.size >= 5) {
                out.add(
                    GlossaryTermEntity(
                        dictionaryId = dictionaryId,
                        domain = cols[0].ifBlank { "drilling" },
                        sourceLang = cols[1].ifBlank { "en" },
                        targetLang = cols[2].ifBlank { "ru" },
                        sourceTerm = cols[3].trim(),
                        targetTerm = cols[4].trim(),
                        priority = cols.getOrNull(5)?.toIntOrNull() ?: 10,
                        caseSensitive = cols.getOrNull(6)?.toBooleanStrictOrNull() ?: false,
                        matchInflections = cols.getOrNull(7)?.toBooleanStrictOrNull() ?: true
                    )
                )
            } else if (cols.size >= 2) {
                out.add(
                    GlossaryTermEntity(
                        dictionaryId = dictionaryId,
                        domain = "drilling",
                        sourceLang = "en",
                        targetLang = "ru",
                        sourceTerm = cols[0].trim(),
                        targetTerm = cols[1].trim()
                    )
                )
            }
        }
        return out.filter { it.sourceTerm.isNotBlank() && it.targetTerm.isNotBlank() }
    }

    fun exportJson(terms: List<GlossaryTermEntity>): String = json.encodeToString(terms)

    fun importJson(rawJson: String, dictionaryId: String = "imported_json"): List<GlossaryTermEntity> {
        return runCatching {
            json.decodeFromString<List<GlossaryTermEntity>>(rawJson).map {
                it.copy(id = 0L, dictionaryId = dictionaryId)
            }
        }.getOrDefault(emptyList())
    }

    private fun csvEscape(value: String): String {
        return if (value.contains(',') || value.contains('"') || value.contains('\n')) {
            "\"${value.replace("\"", "\"\"")}\""
        } else {
            value
        }
    }

    private fun parseCsvLine(line: String): List<String> {
        val result = ArrayList<String>()
        val sb = StringBuilder()
        var inQuotes = false
        var i = 0
        while (i < line.length) {
            val c = line[i]
            when {
                c == '"' && inQuotes && i + 1 < line.length && line[i + 1] == '"' -> {
                    sb.append('"')
                    i++
                }
                c == '"' -> inQuotes = !inQuotes
                c == ',' && !inQuotes -> {
                    result.add(sb.toString())
                    sb.clear()
                }
                else -> sb.append(c)
            }
            i++
        }
        result.add(sb.toString())
        return result
    }
}
