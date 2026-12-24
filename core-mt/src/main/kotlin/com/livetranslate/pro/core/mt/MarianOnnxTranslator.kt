package com.livetranslate.pro.core.mt

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import com.livetranslate.pro.core.common.logging.AppLogger
import com.livetranslate.pro.core.packs.LanguagePackManager
import com.livetranslate.pro.core.packs.PackComponentType
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.nio.FloatBuffer
import java.nio.LongBuffer
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * High-performance on-device OPUS-MT (Marian) int8 neural translation engine powered by ONNX Runtime (`mmap`).
 *
 * v2.2.0 Upgrades:
 * 1. **Unified Single-File KV-Cache (`useKvCache = true`)**:
 *    - `encoder_model.onnx` pre-computes cross-attention K/V once per utterance.
 *    - `decoder_model.onnx` processes strictly 1 token (`[1, 1]`) per step, reusing zero-copy `OrtSession.Result`
 *      `present_self_k/v` tensors directly as `past_self_k/v` on the next step (~2.5x–4x speedup!).
 *    - Automatically falls back to legacy non-KV decoding if an older pack without KV inputs is loaded.
 * 2. **Exact SentencePiece Unigram Viterbi Tokenization (`SentencePieceUnigramTokenizer`)** loaded from `spm_scores.tsv`.
 * 3. Repetition-loop & `<unk>` logit guards + strict native tensor disposal in `finally`.
 */
@Singleton
class MarianOnnxTranslator @Inject constructor(
    private val packManager: LanguagePackManager,
    private val logger: AppLogger
) {
    private data class LoadedMarianPair(
        val encoder: OrtSession,
        val decoder: OrtSession,
        val tokenizer: SentencePieceUnigramTokenizer,
        val eosId: Int,
        val padId: Int,
        val decoderStartId: Int,
        val unkId: Int,
        val useKvCache: Boolean,
        val numDecoderLayers: Int,
        val numAttentionHeads: Int,
        val headDim: Int,
        val targetPrefix: String?
    )

    private val env: OrtEnvironment by lazy { OrtEnvironment.getEnvironment() }
    private val sessions = ConcurrentHashMap<String, LoadedMarianPair>()
    private val json = Json { ignoreUnknownKeys = true }

    @Volatile
    private var numThreads: Int = 4

    @Volatile
    private var useNnapi: Boolean = false

    @Volatile
    var lastError: String? = null
        private set

    fun checkJniLibrary(): Result<Unit> = runCatching {
        OrtEnvironment.getEnvironment()
        Unit
    }.onFailure { err ->
        lastError = "Ошибка загрузки JNI ONNX Runtime: ${err.message}"
        logger.e("MarianONNX", lastError!!, err)
    }

    fun configure(threads: Int, nnapi: Boolean) {
        numThreads = threads.coerceIn(1, 6)
        useNnapi = nnapi
    }

    fun isPairInstalled(sourceLang: String, targetLang: String): Boolean {
        val dir = packManager.findInstalledPackDir(sourceLang, PackComponentType.MT, targetLang) ?: return false
        return File(dir, "encoder_model.onnx").exists() &&
            File(dir, "decoder_model.onnx").exists() &&
            File(dir, "vocab.json").exists()
    }

    fun isPairKvCached(sourceLang: String, targetLang: String): Boolean =
        getOrLoadPair(sourceLang, targetLang)?.useKvCache == true

    fun translateDirect(text: String, sourceLang: String, targetLang: String): String? {
        val pair = getOrLoadPair(sourceLang, targetLang) ?: return null
        return runCatching {
            val inputIds = pair.tokenizer.encode(text, pair.targetPrefix)
            if (pair.useKvCache) {
                translateWithKvCache(inputIds, pair)
            } else {
                translateLegacyNoKv(inputIds, pair)
            }
        }.onFailure { err ->
            lastError = "Ошибка инференса Marian ONNX ($sourceLang→$targetLang): ${err.message}"
            logger.e("MarianONNX", lastError!!, err)
        }.getOrNull()
    }

    /**
     * Zero-copy KV-cache decoding:
     * - Encoder runs once and produces `[cross_k_0, cross_v_0, ..., cross_k_{L-1}, cross_v_{L-1}]`.
     * - Step 0 passes empty `[1, heads, 0, headDim]` past_self_k/v tensors.
     * - Step t >= 1 feeds `present_self_k/v` from `prevDecResult` directly into `decoder.run(...)` with ZERO JVM copies.
     */
    private fun translateWithKvCache(inputIds: LongArray, pair: LoadedMarianPair): String {
        val seqLen = inputIds.size.toLong()
        val attnMask = LongArray(inputIds.size) { 1L }
        val inputIdsTensor = OnnxTensor.createTensor(env, LongBuffer.wrap(inputIds), longArrayOf(1, seqLen))
        val attnMaskTensor = OnnxTensor.createTensor(env, LongBuffer.wrap(attnMask), longArrayOf(1, seqLen))

        val encoderResult = pair.encoder.run(
            mapOf(
                "input_ids" to inputIdsTensor,
                "attention_mask" to attnMaskTensor
            )
        )

        val numLayers = pair.numDecoderLayers
        val emptyShape = longArrayOf(1L, pair.numAttentionHeads.toLong(), 0L, pair.headDim.toLong())
        val initialEmptyK = Array(numLayers) { OnnxTensor.createTensor(env, FloatBuffer.allocate(0), emptyShape) }
        val initialEmptyV = Array(numLayers) { OnnxTensor.createTensor(env, FloatBuffer.allocate(0), emptyShape) }

        val generated = ArrayList<Int>(48)
        generated.add(pair.decoderStartId)
        val maxTokens = (inputIds.size * 2 + 16).coerceIn(16, 128)
        var prevDecResult: OrtSession.Result? = null

        try {
            val crossMap = HashMap<String, OnnxTensor>(numLayers * 2 + 2)
            for (i in 0 until numLayers) {
                crossMap["cross_k_$i"] = encoderResult[i * 2] as OnnxTensor
                crossMap["cross_v_$i"] = encoderResult[i * 2 + 1] as OnnxTensor
            }

            val feed = HashMap<String, OnnxTensor>(numLayers * 4 + 3)
            var currentToken = pair.decoderStartId.toLong()

            for (step in 0 until maxTokens) {
                val decTensor = OnnxTensor.createTensor(env, LongBuffer.wrap(longArrayOf(currentToken)), longArrayOf(1, 1))
                feed.clear()
                feed["input_ids"] = decTensor
                feed["encoder_attention_mask"] = attnMaskTensor
                feed.putAll(crossMap)

                val prev = prevDecResult
                for (i in 0 until numLayers) {
                    if (prev == null) {
                        feed["past_self_k_$i"] = initialEmptyK[i]
                        feed["past_self_v_$i"] = initialEmptyV[i]
                    } else {
                        // Output 0 = logits, outputs 1..2*L = present_self_k_0, present_self_v_0, ...
                        feed["past_self_k_$i"] = prev[1 + i * 2] as OnnxTensor
                        feed["past_self_v_$i"] = prev[1 + i * 2 + 1] as OnnxTensor
                    }
                }

                val decResult = pair.decoder.run(feed)
                decTensor.close()
                prev?.close()
                prevDecResult = decResult

                val logitsObj = decResult[0].value
                val prev1 = generated.lastOrNull() ?: -1
                val prev2 = if (generated.size >= 2) generated[generated.size - 2] else -1
                val penalizeRepeatId = if (prev1 == prev2 && prev1 >= 0) prev1 else -1
                val nextId = argmaxLastStep(logitsObj, penalizeRepeatId = penalizeRepeatId, unkId = pair.unkId)

                if (nextId < 0 || nextId == pair.eosId) break
                generated.add(nextId)
                currentToken = nextId.toLong()
            }
        } finally {
            runCatching { prevDecResult?.close() }
            for (t in initialEmptyK) runCatching { t.close() }
            for (t in initialEmptyV) runCatching { t.close() }
            runCatching { encoderResult.close() }
            runCatching { inputIdsTensor.close() }
            runCatching { attnMaskTensor.close() }
        }

        return pair.tokenizer.decode(generated.drop(1))
    }

    /**
     * Backward-compatible non-KV decoding for legacy packs without `past_self_k_0`.
     */
    private fun translateLegacyNoKv(inputIds: LongArray, pair: LoadedMarianPair): String {
        val seqLen = inputIds.size.toLong()
        val attnMask = LongArray(inputIds.size) { 1L }

        val inputIdsTensor = OnnxTensor.createTensor(env, LongBuffer.wrap(inputIds), longArrayOf(1, seqLen))
        val attnMaskTensor = OnnxTensor.createTensor(env, LongBuffer.wrap(attnMask), longArrayOf(1, seqLen))

        val encoderResult = pair.encoder.run(
            mapOf(
                "input_ids" to inputIdsTensor,
                "attention_mask" to attnMaskTensor
            )
        )
        val encoderHidden = encoderResult[0] as OnnxTensor

        val generated = mutableListOf(pair.decoderStartId.toLong())
        val maxTokens = (inputIds.size * 2 + 16).coerceIn(16, 128)

        try {
            for (step in 0 until maxTokens) {
                val decIds = generated.toLongArray()
                val decTensor = OnnxTensor.createTensor(env, LongBuffer.wrap(decIds), longArrayOf(1, decIds.size.toLong()))
                val decResult = pair.decoder.run(
                    mapOf(
                        "input_ids" to decTensor,
                        "encoder_hidden_states" to encoderHidden,
                        "encoder_attention_mask" to attnMaskTensor
                    )
                )
                val logitsObj = decResult[0].value
                val prev1 = generated.lastOrNull()?.toInt() ?: -1
                val prev2 = if (generated.size >= 2) generated[generated.size - 2].toInt() else -1
                val penalizeRepeatId = if (prev1 == prev2 && prev1 >= 0) prev1 else -1
                val nextId = argmaxLastStep(logitsObj, penalizeRepeatId = penalizeRepeatId, unkId = pair.unkId)
                decResult.close()
                decTensor.close()

                if (nextId < 0 || nextId == pair.eosId) break
                generated.add(nextId.toLong())
            }
        } finally {
            runCatching { encoderResult.close() }
            runCatching { inputIdsTensor.close() }
            runCatching { attnMaskTensor.close() }
        }

        return pair.tokenizer.decode(generated.drop(1).map { it.toInt() })
    }

    fun releaseAll() {
        for ((_, p) in sessions) {
            runCatching { p.encoder.close() }
            runCatching { p.decoder.close() }
        }
        sessions.clear()
    }

    private fun getOrLoadPair(sourceLang: String, targetLang: String): LoadedMarianPair? {
        val key = "${sourceLang.lowercase()}_${targetLang.lowercase()}"
        sessions[key]?.let { return it }

        val dir = packManager.findInstalledPackDir(sourceLang, PackComponentType.MT, targetLang) ?: return null
        val encFile = File(dir, "encoder_model.onnx")
        val decFile = File(dir, "decoder_model.onnx")
        val vocabFile = File(dir, "vocab.json")
        if (!encFile.exists() || !decFile.exists() || !vocabFile.exists()) return null

        return runCatching {
            val opts = OrtSession.SessionOptions().apply {
                setIntraOpNumThreads(numThreads)
                setInterOpNumThreads(1)
                setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                if (useNnapi) runCatching { addNnapi() }
            }
            // File-path overload allows ONNX Runtime to use OS mmap without duplicating weights in JVM heap
            val enc = env.createSession(encFile.absolutePath, opts)
            val dec = env.createSession(decFile.absolutePath, opts)

            val vocabObj = json.parseToJsonElement(vocabFile.readText()).jsonObject
            val tok2Id = HashMap<String, Int>(vocabObj.size)
            val id2Tok = HashMap<Int, String>(vocabObj.size)
            for ((k, v) in vocabObj) {
                val id = v.jsonPrimitive.int
                tok2Id[k] = id
                id2Tok[id] = k
            }

            val metaFile = File(dir, "model_meta.json")
            val metaObj = if (metaFile.exists()) {
                runCatching { json.parseToJsonElement(metaFile.readText()).jsonObject }.getOrNull()
            } else null

            val eosId = metaObj?.get("eosId")?.jsonPrimitive?.intOrNull ?: tok2Id["</s>"] ?: 0
            val padId = metaObj?.get("padId")?.jsonPrimitive?.intOrNull ?: tok2Id["<pad>"] ?: eosId
            val startId = metaObj?.get("decoderStartId")?.jsonPrimitive?.intOrNull ?: padId
            val unkId = metaObj?.get("unkId")?.jsonPrimitive?.intOrNull ?: tok2Id["<unk>"] ?: 1
            val hasKvInputs = dec.inputNames.contains("past_self_k_0")
            val useKv = (metaObj?.get("useKvCache")?.jsonPrimitive?.booleanOrNull ?: hasKvInputs) && hasKvInputs
            val numLayers = metaObj?.get("numDecoderLayers")?.jsonPrimitive?.intOrNull ?: 6
            val numHeads = metaObj?.get("numAttentionHeads")?.jsonPrimitive?.intOrNull ?: 8
            val headDim = metaObj?.get("headDim")?.jsonPrimitive?.intOrNull ?: 64
            val targetPrefix = metaObj?.get("targetPrefix")?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }

            val spmScoresFile = File(dir, "spm_scores.tsv").takeIf { it.exists() }
            val tokenizer = SentencePieceUnigramTokenizer.build(
                tokenToId = tok2Id,
                idToToken = id2Tok,
                eosId = eosId,
                padId = padId,
                unkId = unkId,
                spmScoresFile = spmScoresFile
            )

            val loaded = LoadedMarianPair(
                encoder = enc,
                decoder = dec,
                tokenizer = tokenizer,
                eosId = eosId,
                padId = padId,
                decoderStartId = startId,
                unkId = unkId,
                useKvCache = useKv,
                numDecoderLayers = numLayers,
                numAttentionHeads = numHeads,
                headDim = headDim,
                targetPrefix = targetPrefix
            )
            sessions[key] = loaded
            lastError = null
            logger.i(
                "MarianONNX",
                "Loaded mmap OPUS-MT int8 $key (kvCache=$useKv, layers=$numLayers, heads=$numHeads, viterbi=${tokenizer.usesExactViterbiScores}, threads=$numThreads)"
            )
            loaded
        }.onFailure { err ->
            lastError = "Ошибка загрузки Marian ONNX ($key): ${err.message}"
            logger.e("MarianONNX", lastError!!, err)
        }.getOrNull()
    }

    @Suppress("UNCHECKED_CAST")
    private fun argmaxLastStep(logitsObj: Any?, penalizeRepeatId: Int = -1, unkId: Int = -1): Int {
        val batch = logitsObj as? Array<Array<FloatArray>> ?: return -1
        val seq = batch.firstOrNull() ?: return -1
        val lastLogits = seq.lastOrNull() ?: return -1
        var bestIdx = 0
        var bestVal = Float.NEGATIVE_INFINITY
        for (i in lastLogits.indices) {
            var score = lastLogits[i]
            if (i == penalizeRepeatId) score -= 10.0f
            if (i == unkId) score -= 5.0f
            if (score > bestVal) {
                bestVal = score
                bestIdx = i
            }
        }
        return bestIdx
    }
}
