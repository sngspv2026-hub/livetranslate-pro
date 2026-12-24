package com.livetranslate.pro.core.mt

import java.io.File
import java.text.Normalizer

/**
 * Pure-Kotlin SentencePiece Unigram LM tokenizer using exact **Viterbi Dynamic Programming**
 * over a prefix Trie populated from `spm_scores.tsv` (`id\tscore\tpiece` exported from `source.spm`).
 *
 * Improvements over greedy longest-match:
 * - Finds the globally maximum-probability subword segmentation on morphologically rich Russian & Turkish words
 *   (e.g. `basıncını`, `предохранительный`, `çalıştırın`) matching C++ SentencePiece output.
 * - Applies Unicode NFKC normalization & SentencePiece whitespace marker (`\u2581`).
 * - Supports optional Marian multilingual target-language prefix tokens (e.g. `>>tur<<`).
 * - Gracefully degrades to heuristic scores when only `vocab.json` is present (backward compatible).
 */
class SentencePieceUnigramTokenizer private constructor(
    private val root: TrieNode,
    private val tokenToId: Map<String, Int>,
    private val idToToken: Map<Int, String>,
    val eosId: Int,
    val padId: Int,
    val unkId: Int,
    val usesExactViterbiScores: Boolean
) {
    private class TrieNode {
        val children = HashMap<Char, TrieNode>(4)
        var tokenId: Int = -1
        var score: Float = Float.NEGATIVE_INFINITY
    }

    fun encode(text: String, targetPrefix: String? = null): LongArray {
        val normalized = normalizeForSentencePiece(text)
        val out = ArrayList<Long>(normalized.length / 2 + 4)

        if (!targetPrefix.isNullOrBlank()) {
            val prefixId = tokenToId[targetPrefix] ?: tokenToId["\u2581$targetPrefix"]
            if (prefixId != null) {
                out.add(prefixId.toLong())
            }
        }

        if (normalized.isNotEmpty()) {
            val n = normalized.length
            val bestScore = DoubleArray(n + 1) { Double.NEGATIVE_INFINITY }
            val backPtr = IntArray(n + 1) { -1 }
            val backToken = IntArray(n + 1) { unkId }
            bestScore[0] = 0.0

            for (i in 0 until n) {
                val base = bestScore[i]
                if (base == Double.NEGATIVE_INFINITY) continue

                var node: TrieNode? = root
                var matchedAny = false
                var j = i
                while (j < n && node != null) {
                    node = node.children[normalized[j]]
                    j++
                    if (node != null && node.tokenId >= 0) {
                        matchedAny = true
                        val cand = base + node.score.toDouble()
                        if (cand > bestScore[j]) {
                            bestScore[j] = cand
                            backPtr[j] = i
                            backToken[j] = node.tokenId
                        }
                    }
                }

                // OOV character fallback: prefer lowercase piece before <unk>
                if (!matchedAny) {
                    val ch = normalized[i]
                    val lcId = tokenToId[ch.lowercaseChar().toString()]
                    val fallbackId = lcId ?: unkId
                    val penalty = if (lcId != null) -14.0 else -25.0
                    val cand = base + penalty
                    if (cand > bestScore[i + 1]) {
                        bestScore[i + 1] = cand
                        backPtr[i + 1] = i
                        backToken[i + 1] = fallbackId
                    }
                }
            }

            // Backtrack optimal Viterbi path
            val reversedIds = ArrayList<Int>(n / 2 + 2)
            var cur = n
            while (cur > 0) {
                val prev = backPtr[cur]
                if (prev < 0) break
                reversedIds.add(backToken[cur])
                cur = prev
            }
            for (k in reversedIds.size - 1 downTo 0) {
                out.add(reversedIds[k].toLong())
            }
        }

        out.add(eosId.toLong())
        return out.toLongArray()
    }

    fun decode(ids: List<Int>): String {
        val sb = StringBuilder(ids.size * 4)
        for (id in ids) {
            if (id == padId || id == eosId || id == unkId) continue
            val tok = idToToken[id] ?: continue
            if (tok == "<pad>" || tok == "</s>" || tok == "<s>" || tok == "<unk>") continue
            sb.append(tok)
        }
        return sb.toString()
            .replace('\u2581', ' ')
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    companion object {
        private const val SPACE_MARKER = '\u2581'

        fun normalizeForSentencePiece(text: String): String {
            val trimmed = text.trim()
            if (trimmed.isEmpty()) return ""
            val nfkc = Normalizer.normalize(trimmed, Normalizer.Form.NFKC)
            val collapsed = nfkc.replace(Regex("\\s+"), " ")
            return "$SPACE_MARKER${collapsed.replace(' ', SPACE_MARKER)}"
        }

        /**
         * Loads exact Unigram scores from `spm_scores.tsv` (`id\tscore\tpiece`) if available,
         * otherwise falls back cleanly to heuristic piece-length scores from `vocab.json`.
         */
        fun build(
            tokenToId: Map<String, Int>,
            idToToken: Map<Int, String>,
            eosId: Int,
            padId: Int,
            unkId: Int,
            spmScoresFile: File? = null
        ): SentencePieceUnigramTokenizer {
            val scores = if (spmScoresFile != null && spmScoresFile.exists()) {
                parseSpmScoresTsv(spmScoresFile)
            } else {
                emptyMap()
            }
            return fromScoredPieces(
                tokenToId = tokenToId,
                idToToken = idToToken,
                pieceScoresById = scores,
                eosId = eosId,
                padId = padId,
                unkId = unkId
            )
        }

        fun fromScoredPieces(
            tokenToId: Map<String, Int>,
            idToToken: Map<Int, String>,
            pieceScoresById: Map<Int, Float>,
            eosId: Int,
            padId: Int,
            unkId: Int
        ): SentencePieceUnigramTokenizer {
            val root = TrieNode()
            val hasExact = pieceScoresById.isNotEmpty()
            for ((piece, id) in tokenToId) {
                if (piece.isEmpty() || id == padId || id == eosId || id == unkId) continue
                if (piece == "<pad>" || piece == "</s>" || piece == "<s>" || piece == "<unk>") continue
                val score = pieceScoresById[id]
                    ?: if (hasExact) -18.0f else heuristicScore(piece)
                var node = root
                for (ch in piece) {
                    node = node.children.getOrPut(ch) { TrieNode() }
                }
                if (node.tokenId < 0 || score > node.score) {
                    node.tokenId = id
                    node.score = score
                }
            }
            return SentencePieceUnigramTokenizer(
                root = root,
                tokenToId = tokenToId,
                idToToken = idToToken,
                eosId = eosId,
                padId = padId,
                unkId = unkId,
                usesExactViterbiScores = hasExact
            )
        }

        private fun heuristicScore(piece: String): Float {
            // Favor fewer, longer subword pieces when exact log-probs aren't provided
            val lenBonus = piece.length.coerceAtMost(12) * 0.15f
            return -6.0f + lenBonus
        }

        private fun parseSpmScoresTsv(file: File): Map<Int, Float> {
            val map = HashMap<Int, Float>(65536)
            runCatching {
                file.bufferedReader(Charsets.UTF_8).useLines { lines ->
                    for (line in lines) {
                        val t1 = line.indexOf('\t')
                        if (t1 <= 0) continue
                        val t2 = line.indexOf('\t', t1 + 1)
                        if (t2 <= t1) continue
                        val id = line.substring(0, t1).toIntOrNull() ?: continue
                        val score = line.substring(t1 + 1, t2).toFloatOrNull() ?: continue
                        map[id] = score
                    }
                }
            }
            return map
        }
    }
}
