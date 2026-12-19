package com.livetranslate.pro.core.glossary

/**
 * High-speed Aho-Corasick multi-pattern matcher for technical glossaries.
 * Supports:
 * - O(text.length + matches) scanning even with thousands of terms
 * - Priority + longest-match non-overlapping resolution
 * - Case-sensitive and case-insensitive matching
 * - Simple morphological inflection / plural suffix tolerance (`matchInflections = true`)
 */
class AhoCorasickMatcher(terms: List<GlossaryTermEntity>) {

    data class MatchSpan(
        val start: Int,
        val endExclusive: Int,
        val term: GlossaryTermEntity
    )

    private class TrieNode {
        val children = HashMap<Char, TrieNode>()
        var fail: TrieNode? = null
        val outputs = ArrayList<GlossaryTermEntity>()
    }

    private val root = TrieNode()

    init {
        for (term in terms) {
            val cleaned = term.sourceTerm.trim()
            if (cleaned.isEmpty()) continue
            val key = cleaned.lowercase()
            var cur = root
            for (ch in key) {
                cur = cur.children.getOrPut(ch) { TrieNode() }
            }
            cur.outputs.add(term)
        }
        buildFailureLinks()
    }

    private fun buildFailureLinks() {
        val queue = ArrayDeque<TrieNode>()
        for (child in root.children.values) {
            child.fail = root
            queue.addLast(child)
        }
        while (queue.isNotEmpty()) {
            val current = queue.removeFirst()
            for ((ch, next) in current.children) {
                var f = current.fail
                while (f != null && !f.children.containsKey(ch)) {
                    f = f.fail
                }
                next.fail = f?.children?.get(ch) ?: root
                next.fail?.outputs?.let { next.outputs.addAll(it) }
                queue.addLast(next)
            }
        }
    }

    fun findNonOverlappingMatches(text: String): List<MatchSpan> {
        if (text.isEmpty() || root.children.isEmpty()) return emptyList()
        val lower = text.lowercase()
        val candidates = ArrayList<MatchSpan>()

        var node = root
        for (i in lower.indices) {
            val ch = lower[i]
            while (node !== root && !node.children.containsKey(ch)) {
                node = node.fail ?: root
            }
            node = node.children[ch] ?: root

            if (node.outputs.isNotEmpty()) {
                for (term in node.outputs) {
                    val len = term.sourceTerm.trim().length
                    val start = i - len + 1
                    val rawEnd = i + 1
                    if (start < 0) continue

                    // Left word boundary check
                    if (start > 0 && text[start - 1].isLetterOrDigit()) continue

                    // Case sensitivity check
                    if (term.caseSensitive && text.substring(start, rawEnd) != term.sourceTerm.trim()) {
                        continue
                    }

                    // Right boundary / simple inflection tolerance (e.g. EN -s/-es/-ed/-ing, RU/TR up to 3-char ending)
                    var finalEnd = rawEnd
                    if (rawEnd < text.length && text[rawEnd].isLetterOrDigit()) {
                        if (!term.matchInflections) continue
                        var extEnd = rawEnd
                        while (extEnd < text.length && text[extEnd].isLetterOrDigit()) {
                            extEnd++
                        }
                        val suffixLen = extEnd - rawEnd
                        if (suffixLen > MAX_INFLECTION_SUFFIX_CHARS || len < 4) continue
                        finalEnd = extEnd
                    }

                    candidates.add(MatchSpan(start, finalEnd, term))
                }
            }
        }

        if (candidates.isEmpty()) return emptyList()

        // Sort by highest priority first, then longest span, then earliest start
        candidates.sortWith(
            compareByDescending<MatchSpan> { it.term.priority }
                .thenByDescending { it.endExclusive - it.start }
                .thenBy { it.start }
        )

        val chosen = ArrayList<MatchSpan>()
        for (c in candidates) {
            val overlaps = chosen.any { existing ->
                c.start < existing.endExclusive && c.endExclusive > existing.start
            }
            if (!overlaps) {
                chosen.add(c)
            }
        }
        chosen.sortBy { it.start }
        return chosen
    }

    companion object {
        private const val MAX_INFLECTION_SUFFIX_CHARS = 3
    }
}
