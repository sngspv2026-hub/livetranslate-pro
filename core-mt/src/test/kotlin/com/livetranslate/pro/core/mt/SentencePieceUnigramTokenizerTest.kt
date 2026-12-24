package com.livetranslate.pro.core.mt

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SentencePieceUnigramTokenizerTest {

    @Test
    fun viterbiPrefersHigherProbabilitySegmentationOverGreedyLongestMatch() {
        // Greedy longest-match on "▁ab" + "c" would pick "▁ab" (score -10) + "c" (-5) = -15,
        // whereas Viterbi chooses "▁a" (-1) + "bc" (-1) = -2!
        val tok2Id = mapOf(
            "</s>" to 0,
            "<unk>" to 1,
            "<pad>" to 2,
            "\u2581ab" to 10,
            "c" to 11,
            "\u2581a" to 12,
            "bc" to 13
        )
        val id2Tok = tok2Id.entries.associate { it.value to it.key }
        val scores = mapOf(
            10 to -10.0f,
            11 to -5.0f,
            12 to -1.0f,
            13 to -1.0f
        )
        val spm = SentencePieceUnigramTokenizer.fromScoredPieces(
            tokenToId = tok2Id,
            idToToken = id2Tok,
            pieceScoresById = scores,
            eosId = 0,
            padId = 2,
            unkId = 1
        )

        assertTrue(spm.usesExactViterbiScores)
        val ids = spm.encode("abc")
        assertArrayEquals(longArrayOf(12L, 13L, 0L), ids)
        assertEquals("abc", spm.decode(ids.map { it.toInt() }))
    }

    @Test
    fun handlesTurkishAgglutinativeWordAndPrefixToken() {
        val tok2Id = mapOf(
            "</s>" to 0,
            "<unk>" to 1,
            "<pad>" to 2,
            ">>tur<<" to 5,
            "\u2581basınç" to 20,
            "\u2581basınc" to 21,
            "ını" to 22,
            "\u2581kontrol" to 23
        )
        val id2Tok = tok2Id.entries.associate { it.value to it.key }
        val scores = mapOf(20 to -3.0f, 21 to -2.5f, 22 to -2.0f, 23 to -1.8f)
        val spm = SentencePieceUnigramTokenizer.fromScoredPieces(tok2Id, id2Tok, scores, 0, 2, 1)

        val ids = spm.encode("basıncını kontrol", targetPrefix = ">>tur<<")
        assertArrayEquals(longArrayOf(5L, 21L, 22L, 23L, 0L), ids)
        assertEquals("basıncını kontrol", spm.decode(ids.drop(1).map { it.toInt() }))
    }

    @Test
    fun fallsBackToLowercaseBeforeUnkForCapitalizedOovChar() {
        val tok2Id = mapOf(
            "</s>" to 0,
            "<unk>" to 1,
            "<pad>" to 2,
            "\u2581" to 3,
            "п" to 4,
            "ривет" to 5
        )
        val id2Tok = tok2Id.entries.associate { it.value to it.key }
        val spm = SentencePieceUnigramTokenizer.fromScoredPieces(tok2Id, id2Tok, emptyMap(), 0, 2, 1)

        val ids = spm.encode("Привет")
        assertArrayEquals(longArrayOf(3L, 4L, 5L, 0L), ids)
        assertEquals("привет", spm.decode(ids.map { it.toInt() }))
    }
}
