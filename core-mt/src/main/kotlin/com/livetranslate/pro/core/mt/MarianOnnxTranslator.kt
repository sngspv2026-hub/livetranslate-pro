package com.livetranslate.pro.core.mt

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import com.livetranslate.pro.core.common.logging.AppLogger
import com.livetranslate.pro.core.packs.LanguagePackManager
import com.livetranslate.pro.core.packs.PackComponentType
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.nio.LongBuffer
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * On-device OPUS-MT (Marian) int8 neural translation engine powered by ONNX Runtime Android (`mmap`).
 * Reads `model_meta.json` (`eosId`, `padId`, `decoderStartId`, `unkId`) exported by `tools/fetch_models.py`
 * and explicitly checks `OrtEnvironment` JNI availability without swallowing `UnsatisfiedLinkError`.
 */
@Singleton
class MarianOnnxTranslator @Inject constructor(
    private val packManager: LanguagePackManager,
    private val logger: AppLogger
) {
    private data class LoadedMarianPair(
        val encoder: OrtSession,
        val decoder: OrtSession,
        val tokenToId: Map<String, Int>,
        val idToToken: Map<Int, String>,
        val eosId: Int,
        val padId: Int,
        val decoderStartId: Int,
        val unkId: Int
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

    fun translateDirect(text: String, sourceLang: String, targetLang: String): String? {
        val pair = getOrLoadPair(sourceLang, targetLang) ?: return null
        return runCatching {
            val inputIds = encodeTokens(text, pair)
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
                encoderResult.close()
                inputIdsTensor.close()
                attnMaskTensor.close()
            }

            decodeTokens(generated.drop(1).map { it.toInt() }, pair)
        }.onFailure { err ->
            lastError = "Ошибка инференса Marian ONNX ($sourceLang→$targetLang): ${err.message}"
            logger.e("MarianONNX", lastError!!, err)
        }.getOrNull()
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

            val loaded = LoadedMarianPair(enc, dec, tok2Id, id2Tok, eosId, padId, startId, unkId)
            sessions[key] = loaded
            lastError = null
            logger.i("MarianONNX", "Loaded mmap OPUS-MT int8 $key (eos=$eosId, pad=$padId, start=$startId, threads=$numThreads)")
            loaded
        }.onFailure { err ->
            lastError = "Ошибка загрузки Marian ONNX ($key): ${err.message}"
            logger.e("MarianONNX", lastError!!, err)
        }.getOrNull()
    }

    private fun encodeTokens(text: String, pair: LoadedMarianPair): LongArray {
        val ids = ArrayList<Long>()
        val words = text.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        for (w in words) {
            val sp = "\u2581$w"
            val direct = pair.tokenToId[sp] ?: pair.tokenToId[w]
            if (direct != null) {
                ids.add(direct.toLong())
            } else {
                var pos = 0
                val target = sp
                while (pos < target.length) {
                    var matched: Int? = null
                    var end = target.length
                    while (end > pos) {
                        val sub = target.substring(pos, end)
                        val id = pair.tokenToId[sub]
                        if (id != null) {
                            matched = id
                            break
                        }
                        end--
                    }
                    if (matched != null) {
                        ids.add(matched.toLong())
                        pos = end
                    } else {
                        val lc = target[pos].lowercaseChar().toString()
                        val lcId = pair.tokenToId[lc]
                        ids.add((lcId ?: pair.unkId).toLong())
                        pos++
                    }
                }
            }
        }
        ids.add(pair.eosId.toLong())
        return ids.toLongArray()
    }

    private fun decodeTokens(ids: List<Int>, pair: LoadedMarianPair): String {
        val raw = ids.mapNotNull { id ->
            val tok = pair.idToToken[id] ?: return@mapNotNull null
            if (id == pair.padId || id == pair.eosId || id == pair.unkId || tok == "<pad>" || tok == "</s>" || tok == "<s>" || tok == "<unk>") null else tok
        }.joinToString("")
        return raw.replace('\u2581', ' ').replace(Regex("\\s+"), " ").trim()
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
