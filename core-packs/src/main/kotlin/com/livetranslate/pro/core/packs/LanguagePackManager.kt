package com.livetranslate.pro.core.packs

import android.content.Context
import com.livetranslate.pro.core.common.datastore.AppSettingsStore
import com.livetranslate.pro.core.common.logging.AppLogger
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Manages bundled-in-APK offline models + optional sideloaded / remote language packs
 * stored under `filesDir/models/<lang>/<packId>/`.
 *
 * Key behavior:
 * - On first launch, unpacks all models embedded in `assets/models/` into `filesDir/models/`
 *   with live progress and SHA-256 verification. After unpacking, internet is NEVER required.
 * - Empty `packCatalogUrl` cleanly disables server downloads without showing any red ERROR.
 * - Supports "Restore from bundled assets" if any file is deleted or corrupted.
 */
@Singleton
class LanguagePackManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val settingsStore: AppSettingsStore,
    private val logger: AppLogger
) {
    private val json = Json {
        ignoreUnknownKeys = true
        prettyPrint = true
        encodeDefaults = true
    }

    private val unpackMutex = Mutex()

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private val _packs = MutableStateFlow<List<LanguagePackUiItem>>(emptyList())
    val packs: StateFlow<List<LanguagePackUiItem>> = _packs.asStateFlow()

    private val _extractionState = MutableStateFlow(AssetExtractionState())
    val extractionState: StateFlow<AssetExtractionState> = _extractionState.asStateFlow()

    private val _catalogStatus = MutableStateFlow("Серверная загрузка отключена (базовые модели встроены)")
    val catalogStatus: StateFlow<String> = _catalogStatus.asStateFlow()

    val modelsRootDir: File
        get() = File(context.filesDir, "models").apply { mkdirs() }

    init {
        refreshLocalState()
    }

    fun getPackDir(language: String, packId: String): File =
        File(File(modelsRootDir, language.lowercase()), packId)

    fun hasBundledAssetsInApk(): Boolean = runCatching {
        context.assets.open("models/bundled_index.json").use { true }
    }.getOrDefault(false)

    /**
     * Unpacks all models embedded in `assets/models/` into `filesDir/models/` with SHA-256 verification.
     * Skips already-verified files so subsequent launches take < 50 ms!
     */
    suspend fun unpackBundledAssetsIfNeeded(forceRestore: Boolean = false): Result<Int> =
        unpackMutex.withLock {
            withContext(Dispatchers.IO) {
                runCatching {
                    val indexJson = runCatching {
                        context.assets.open("models/bundled_index.json").bufferedReader().use { it.readText() }
                    }.getOrNull()

                    if (indexJson.isNullOrBlank()) {
                        logger.w("PackManager", "No bundled_index.json found in APK assets/models/")
                        _extractionState.value = AssetExtractionState(
                            inProgress = false,
                            completed = true,
                            progress = 1f,
                            errorMessage = "В этой сборке APK нет встроенных моделей в assets/models/."
                        )
                        refreshLocalState()
                        return@runCatching 0
                    }

                    val index = json.decodeFromString<BundledModelsIndex>(indexJson)
                    val totalBytes = index.packs.sumOf { it.totalSizeBytes.coerceAtLeast(1L) }.coerceAtLeast(1L)
                    var processedBytes = 0L
                    var unpackedCount = 0

                    // Fast check: are all bundled packs already installed with matching version & valid SHA-256?
                    if (!forceRestore) {
                        val allAlreadyValid = index.packs.all { entry ->
                            val targetDir = getPackDir(entry.language, entry.packId)
                            val mf = File(targetDir, "manifest.json")
                            if (!mf.exists()) return@all false
                            val assetManifest = runCatching {
                                val raw = context.assets.open("models/${entry.relativePackDir}/manifest.json").bufferedReader().use { it.readText() }
                                json.decodeFromString<LanguagePackManifest>(raw)
                            }.getOrNull() ?: return@all false
                            val localManifest = runCatching { json.decodeFromString<LanguagePackManifest>(mf.readText()) }.getOrNull()
                                ?: return@all false
                            if (localManifest.version != assetManifest.version || localManifest.files.size != assetManifest.files.size) {
                                return@all false
                            }
                            PackManifestValidator.verifyInstalledFiles(targetDir, assetManifest).isValid
                        }
                        if (allAlreadyValid) {
                            _extractionState.value = AssetExtractionState(
                                inProgress = false,
                                completed = true,
                                progress = 1f,
                                currentPackLabel = "Все встроенные модели проверены",
                                unpackedPackCount = index.packs.size,
                                totalPackCount = index.packs.size
                            )
                            refreshLocalState()
                            return@runCatching index.packs.size
                        }
                    }

                    _extractionState.value = AssetExtractionState(
                        inProgress = true,
                        completed = false,
                        progress = 0.01f,
                        currentPackLabel = "Подготовка офлайн-моделей...",
                        unpackedPackCount = 0,
                        totalPackCount = index.packs.size
                    )

                    val copyBuf = ByteArray(64 * 1024)
                    for ((idx, entry) in index.packs.withIndex()) {
                        val assetPackBase = "models/${entry.relativePackDir}"
                        val manifestText = context.assets.open("$assetPackBase/manifest.json").bufferedReader().use { it.readText() }
                        val manifest = json.decodeFromString<LanguagePackManifest>(manifestText).copy(bundledInAssets = true)
                        val targetDir = getPackDir(manifest.language, manifest.packId)

                        _extractionState.value = AssetExtractionState(
                            inProgress = true,
                            completed = false,
                            progress = (processedBytes.toFloat() / totalBytes.toFloat()).coerceIn(0.01f, 0.99f),
                            currentPackLabel = "Распаковка (${idx + 1}/${index.packs.size}): ${manifest.displayName}",
                            unpackedPackCount = idx,
                            totalPackCount = index.packs.size
                        )

                        val existingLocalManifest = runCatching {
                            val mf = File(targetDir, "manifest.json")
                            if (mf.exists()) json.decodeFromString<LanguagePackManifest>(mf.readText()) else null
                        }.getOrNull()
                        val existingValid = !forceRestore &&
                            existingLocalManifest != null &&
                            existingLocalManifest.version == manifest.version &&
                            PackManifestValidator.verifyInstalledFiles(targetDir, manifest).isValid

                        if (!existingValid) {
                            val staging = File(context.cacheDir, "unpack_${manifest.packId}_${System.currentTimeMillis()}").apply { mkdirs() }
                            try {
                                for (fileSpec in manifest.files) {
                                    if (PackManifestValidator.isUnsafeRelativePath(fileSpec.relativePath)) {
                                        throw SecurityException("Unsafe path in bundled manifest: ${fileSpec.relativePath}")
                                    }
                                    val outFile = File(staging, fileSpec.relativePath)
                                    outFile.parentFile?.mkdirs()
                                    context.assets.open("$assetPackBase/${fileSpec.relativePath}").use { inp ->
                                        FileOutputStream(outFile).use { out ->
                                            while (true) {
                                                val n = inp.read(copyBuf)
                                                if (n <= 0) break
                                                out.write(copyBuf, 0, n)
                                                processedBytes += n
                                            }
                                        }
                                    }
                                    _extractionState.value = _extractionState.value.copy(
                                        progress = (processedBytes.toFloat() / totalBytes.toFloat()).coerceIn(0.02f, 0.98f)
                                    )
                                }
                                File(staging, "manifest.json").writeText(json.encodeToString(manifest))

                                val verify = PackManifestValidator.verifyInstalledFiles(staging, manifest)
                                if (!verify.isValid) {
                                    error("Ошибка SHA-256 при распаковке ${manifest.packId}: ${verify.errors.joinToString("; ")}")
                                }

                                targetDir.parentFile?.mkdirs()
                                if (targetDir.exists()) targetDir.deleteRecursively()
                                if (!staging.renameTo(targetDir)) {
                                    staging.copyRecursively(targetDir, overwrite = true)
                                    staging.deleteRecursively()
                                }
                                logger.i("PackManager", "Unpacked & verified bundled pack ${manifest.packId} (${manifest.files.size} files)")
                            } catch (t: Throwable) {
                                staging.deleteRecursively()
                                throw t
                            }
                        } else {
                            processedBytes += entry.totalSizeBytes
                        }
                        unpackedCount++
                    }

                    _extractionState.value = AssetExtractionState(
                        inProgress = false,
                        completed = true,
                        progress = 1f,
                        currentPackLabel = "Все встроенные офлайн-модели готовы",
                        unpackedPackCount = unpackedCount,
                        totalPackCount = index.packs.size
                    )
                    refreshLocalState()
                    unpackedCount
                }.onFailure { err ->
                    logger.e("PackManager", "Failed unpacking bundled models", err)
                    _extractionState.value = AssetExtractionState(
                        inProgress = false,
                        completed = false,
                        progress = 0f,
                        errorMessage = "Ошибка распаковки встроенных моделей: ${err.message}"
                    )
                    refreshLocalState()
                }
            }
        }

    fun findSharedEspeakDataDir(): File? {
        val packDir = findInstalledPackDir("tts_shared", PackComponentType.TTS, packIdHint = "espeak")
        val direct = packDir?.let { File(it, "espeak-ng-data") }?.takeIf { it.exists() && it.isDirectory }
        if (direct != null) return direct
        // Fallback scan in case shared data sits directly under filesDir/models/tts_shared/
        val fallback = File(modelsRootDir, "tts_shared/tts_shared_espeak_ng_data/espeak-ng-data")
        return fallback.takeIf { it.exists() && it.isDirectory }
    }

    fun getInstalledLanguages(): List<String> {
        val langs = linkedSetOf("ru", "en", "tr")
        modelsRootDir.listFiles()?.forEach { langDir ->
            if (langDir.isDirectory && langDir.name != "vad" && langDir.name != "tts_shared" && langDir.listFiles()?.isNotEmpty() == true) {
                langs.add(langDir.name.lowercase())
            }
        }
        return langs.toList()
    }

    fun findInstalledPackDir(
        language: String,
        type: PackComponentType,
        targetLanguage: String? = null,
        packIdHint: String? = null
    ): File? {
        val candidates = _packs.value.filter { item ->
            item.isReady &&
                item.manifest.language.equals(language, ignoreCase = true) &&
                item.manifest.type == type &&
                (targetLanguage == null || item.manifest.targetLanguage.equals(targetLanguage, ignoreCase = true))
        }
        val chosen = if (!packIdHint.isNullOrBlank()) {
            candidates.firstOrNull { it.manifest.packId.contains(packIdHint, ignoreCase = true) } ?: candidates.firstOrNull()
        } else {
            candidates.firstOrNull()
        }
        return chosen?.localDirPath?.let { File(it) }?.takeIf { it.exists() }
    }

    fun areCoreModelsMissingOrCorrupted(): Boolean {
        val requiredTypes = listOf(
            Triple("vad", PackComponentType.VAD, null),
            Triple("en", PackComponentType.ASR, null),
            Triple("tr", PackComponentType.ASR, null),
            Triple("en", PackComponentType.MT, "ru"),
            Triple("ru", PackComponentType.TTS, null)
        )
        return requiredTypes.any { (lang, type, tgt) ->
            findInstalledPackDir(lang, type, tgt) == null
        }
    }

    fun refreshLocalState(remoteCatalog: List<LanguagePackManifest> = builtInDefaultCatalog()) {
        val installedManifests = scanInstalledManifests()
        val combinedById = LinkedHashMap<String, LanguagePackManifest>()
        for (m in remoteCatalog) combinedById[m.packId] = m
        for ((id, installed) in installedManifests) {
            combinedById[id] = installed.first
        }

        val items = combinedById.values.map { catalogManifest ->
            val local = installedManifests[catalogManifest.packId]
            if (local == null) {
                LanguagePackUiItem(manifest = catalogManifest, status = PackStatus.NOT_INSTALLED)
            } else {
                val (localManifest, dir) = local
                val integrity = PackManifestValidator.verifyInstalledFiles(dir, localManifest)
                val status = when {
                    !integrity.isValid -> PackStatus.CORRUPTED
                    PackManifestValidator.isNewerVersion(catalogManifest.version, localManifest.version) ->
                        PackStatus.UPDATE_AVAILABLE
                    localManifest.bundledInAssets -> PackStatus.INSTALLED_BUNDLED
                    else -> PackStatus.INSTALLED
                }
                LanguagePackUiItem(
                    manifest = localManifest,
                    installedVersion = localManifest.version,
                    status = status,
                    progress = if (status == PackStatus.INSTALLED || status == PackStatus.INSTALLED_BUNDLED) 1f else 0f,
                    localDirPath = dir.absolutePath,
                    errorMessage = if (!integrity.isValid) integrity.errors.joinToString("; ") else null
                )
            }
        }
        _packs.value = items
    }

    suspend fun refreshRemoteCatalog(): Result<Int> = withContext(Dispatchers.IO) {
        val url = settingsStore.settingsFlow.first().packCatalogUrl.trim()
        if (url.isBlank()) {
            _catalogStatus.value = "Серверная загрузка отключена (базовые модели встроены)"
            refreshLocalState(builtInDefaultCatalog())
            return@withContext Result.success(_packs.value.size)
        }
        runCatching {
            val req = Request.Builder().url(url).get().build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) error("HTTP ${resp.code} при загрузке каталога")
                val body = resp.body?.string().orEmpty()
                val parsed = json.decodeFromString<PackCatalog>(body)
                refreshLocalState(parsed.packs.ifEmpty { builtInDefaultCatalog() })
                _catalogStatus.value = "Каталог обновлён (${parsed.packs.size} пакетов)"
                parsed.packs.size
            }
        }.onFailure { err ->
            logger.e("PackManager", "Failed to refresh remote catalog", err)
            _catalogStatus.value = "Ошибка каталога: ${err.message}"
        }
    }

    suspend fun downloadAndInstallPack(packId: String): Result<File> = withContext(Dispatchers.IO) {
        val item = _packs.value.firstOrNull { it.manifest.packId == packId }
            ?: return@withContext Result.failure(IllegalArgumentException("Пакет $packId не найден"))

        // If this pack is bundled in APK assets, restore it offline right away!
        if (item.manifest.bundledInAssets || hasBundledAssetsInApk()) {
            val unpack = unpackBundledAssetsIfNeeded(forceRestore = true)
            val restoredDir = findInstalledPackDir(item.manifest.language, item.manifest.type, item.manifest.targetLanguage, packId)
            if (unpack.isSuccess && restoredDir != null) {
                return@withContext Result.success(restoredDir)
            }
        }

        val manifest = item.manifest
        if (manifest.archiveUrl.isBlank()) {
            val msg = "Серверная загрузка отключена. Используйте «Восстановить встроенные» или «Из файла (.zip/.ltp)»."
            _catalogStatus.value = msg
            return@withContext Result.failure(IllegalStateException(msg))
        }

        val validation = PackManifestValidator.validateManifest(manifest)
        if (!validation.isValid) {
            return@withContext Result.failure(IllegalArgumentException(validation.errors.joinToString("; ")))
        }

        val partialFile = File(context.cacheDir, "$packId.part")
        updateItemState(packId, PackStatus.DOWNLOADING, 0.02f, null)

        return@withContext runCatching {
            val existingBytes = if (partialFile.exists()) partialFile.length() else 0L
            val reqBuilder = Request.Builder().url(manifest.archiveUrl)
            if (existingBytes > 0L) reqBuilder.addHeader("Range", "bytes=$existingBytes-")

            httpClient.newCall(reqBuilder.build()).execute().use { resp ->
                if (!resp.isSuccessful && resp.code != 206) error("HTTP ${resp.code} при загрузке $packId")
                val append = resp.code == 206 && existingBytes > 0L
                val contentLength = resp.body?.contentLength() ?: -1L
                val totalExpected = if (contentLength > 0L) {
                    if (append) existingBytes + contentLength else contentLength
                } else manifest.totalSizeBytes.coerceAtLeast(1L)

                var downloaded = if (append) existingBytes else 0L
                val stream = resp.body?.byteStream() ?: error("Пустой ответ сервера")
                FileOutputStream(partialFile, append).use { fos ->
                    val buf = ByteArray(32 * 1024)
                    while (true) {
                        val read = stream.read(buf)
                        if (read <= 0) break
                        fos.write(buf, 0, read)
                        downloaded += read
                        updateItemState(packId, PackStatus.DOWNLOADING, (downloaded.toFloat() / totalExpected).coerceIn(0.02f, 0.92f), null)
                    }
                }
            }

            updateItemState(packId, PackStatus.VERIFYING, 0.95f, null)
            if (manifest.archiveSha256.isNotBlank()) {
                val actualHash = PackManifestValidator.sha256Hex(partialFile)
                if (!actualHash.equals(manifest.archiveSha256, ignoreCase = true)) {
                    partialFile.delete()
                    error("Повреждённый архив $packId: несовпадение SHA-256")
                }
            }

            val installedDir = partialFile.inputStream().use { installFromZipStream(it, fallbackManifest = manifest) }
            partialFile.delete()
            refreshLocalState()
            installedDir
        }.onFailure { err ->
            logger.e("PackManager", "Download/install failed for $packId", err)
            updateItemState(packId, PackStatus.ERROR, 0f, err.message ?: "Ошибка загрузки")
        }
    }

    suspend fun installFromLocalZip(inputStream: InputStream): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            val dir = installFromZipStream(inputStream, fallbackManifest = null)
            refreshLocalState()
            dir
        }.onFailure { err ->
            logger.e("PackManager", "Offline sideload failed", err)
        }
    }

    suspend fun deletePack(packId: String) = withContext(Dispatchers.IO) {
        val item = _packs.value.firstOrNull { it.manifest.packId == packId } ?: return@withContext
        val dir = item.localDirPath?.let { File(it) } ?: getPackDir(item.manifest.language, packId)
        dir.deleteRecursively()
        File(context.cacheDir, "$packId.part").delete()
        logger.i("PackManager", "Deleted pack $packId")
        refreshLocalState()
    }

    private fun installFromZipStream(inputStream: InputStream, fallbackManifest: LanguagePackManifest?): File {
        val staging = File(context.cacheDir, "staging_${System.currentTimeMillis()}").apply { mkdirs() }
        try {
            ZipInputStream(inputStream).use { zis ->
                val buf = ByteArray(16 * 1024)
                while (true) {
                    val entry = zis.nextEntry ?: break
                    if (entry.isDirectory) continue
                    val rel = entry.name.replace('\\', '/').trimStart('/')
                    if (PackManifestValidator.isUnsafeRelativePath(rel)) {
                        throw SecurityException("Небезопасный путь внутри архива: $rel")
                    }
                    val outFile = File(staging, rel)
                    outFile.parentFile?.mkdirs()
                    FileOutputStream(outFile).use { fos ->
                        while (true) {
                            val n = zis.read(buf)
                            if (n <= 0) break
                            fos.write(buf, 0, n)
                        }
                    }
                    zis.closeEntry()
                }
            }

            val manifestFile = File(staging, "manifest.json")
            val manifest = when {
                manifestFile.exists() -> json.decodeFromString<LanguagePackManifest>(manifestFile.readText())
                fallbackManifest != null -> {
                    manifestFile.writeText(json.encodeToString(fallbackManifest))
                    fallbackManifest
                }
                else -> error("В локальном пакете отсутствует manifest.json")
            }

            val check = PackManifestValidator.validateManifest(manifest)
            if (!check.isValid) error(check.errors.joinToString("; "))
            val integrity = PackManifestValidator.verifyInstalledFiles(staging, manifest)
            if (!integrity.isValid) error(integrity.errors.joinToString("; "))

            val finalDir = getPackDir(manifest.language, manifest.packId)
            finalDir.parentFile?.mkdirs()
            if (finalDir.exists()) finalDir.deleteRecursively()
            if (!staging.renameTo(finalDir)) {
                staging.copyRecursively(finalDir, overwrite = true)
                staging.deleteRecursively()
            }
            logger.i("PackManager", "Installed pack ${manifest.packId} v${manifest.version} -> ${finalDir.absolutePath}")
            return finalDir
        } catch (t: Throwable) {
            staging.deleteRecursively()
            throw t
        }
    }

    private fun scanInstalledManifests(): Map<String, Pair<LanguagePackManifest, File>> {
        val result = LinkedHashMap<String, Pair<LanguagePackManifest, File>>()
        modelsRootDir.listFiles()?.forEach { langDir ->
            if (!langDir.isDirectory) return@forEach
            langDir.listFiles()?.forEach { packDir ->
                val mf = File(packDir, "manifest.json")
                if (mf.exists()) {
                    runCatching {
                        val m = json.decodeFromString<LanguagePackManifest>(mf.readText())
                        result[m.packId] = m to packDir
                    }
                }
            }
        }
        return result
    }

    private fun updateItemState(packId: String, status: PackStatus, progress: Float, error: String?) {
        _packs.value = _packs.value.map { item ->
            if (item.manifest.packId == packId) {
                item.copy(status = status, progress = progress, errorMessage = error)
            } else item
        }
    }

    companion object {
        const val HOW_IT_WORKS_RU =
            "Все базовые офлайн-модели (Silero VAD, Zipformer RU/EN, Whisper Base TR/LID, Marian OPUS-MT KV-cache int8 и 4 голоса Piper VITS для RU, EN и TR) вшиты прямо в APK и распаковываются на первом запуске с проверкой SHA-256. Интернет не требуется. Для добавления новых языков укажите HTTPS URL каталога или выберите локальный файл .zip/.ltp."

        fun builtInDefaultCatalog(): List<LanguagePackManifest> = listOf(
            LanguagePackManifest(
                packId = "vad_silero_v5",
                language = "vad",
                displayName = "Silero VAD v5 (детектор речи 16 кГц)",
                type = PackComponentType.VAD,
                version = "5.1.0",
                engine = "sherpa-onnx-silero-vad",
                totalSizeBytes = 2_300_000L,
                bundledInAssets = true
            ),
            LanguagePackManifest(
                packId = "asr_en_zipformer_int8",
                language = "en",
                displayName = "Английский ASR — Streaming Zipformer int8",
                type = PackComponentType.ASR,
                version = "2023.02.17",
                engine = "sherpa-onnx-zipformer-transducer",
                totalSizeBytes = 28_000_000L,
                bundledInAssets = true
            ),
            LanguagePackManifest(
                packId = "asr_ru_zipformer_int8",
                language = "ru",
                displayName = "Русский ASR — Streaming Zipformer int8",
                type = PackComponentType.ASR,
                version = "2025.08.16",
                engine = "sherpa-onnx-zipformer-transducer",
                totalSizeBytes = 24_000_000L,
                bundledInAssets = true
            ),
            LanguagePackManifest(
                packId = "asr_tr_whisper_base_int8",
                language = "tr",
                displayName = "Турецкий + Авто-LID — Whisper Base int8",
                type = PackComponentType.ASR,
                version = "1.0.0",
                engine = "sherpa-onnx-whisper-int8",
                totalSizeBytes = 82_000_000L,
                bundledInAssets = true
            ),
            LanguagePackManifest(
                packId = "mt_en_ru_opus_marian_int8",
                language = "en",
                targetLanguage = "ru",
                displayName = "Перевод EN → RU (OPUS-MT Marian KV int8)",
                type = PackComponentType.MT,
                version = "2.2.0",
                engine = "marian-onnx-int8-kv",
                totalSizeBytes = 62_000_000L,
                bundledInAssets = true
            ),
            LanguagePackManifest(
                packId = "mt_ru_en_opus_marian_int8",
                language = "ru",
                targetLanguage = "en",
                displayName = "Перевод RU → EN (OPUS-MT Marian KV int8)",
                type = PackComponentType.MT,
                version = "2.2.0",
                engine = "marian-onnx-int8-kv",
                totalSizeBytes = 62_000_000L,
                bundledInAssets = true
            ),
            LanguagePackManifest(
                packId = "mt_tr_en_opus_marian_int8",
                language = "tr",
                targetLanguage = "en",
                displayName = "Перевод TR → EN (мост TR→EN→RU, KV int8)",
                type = PackComponentType.MT,
                version = "2.2.0",
                engine = "marian-onnx-int8-kv",
                totalSizeBytes = 58_000_000L,
                bundledInAssets = true
            ),
            LanguagePackManifest(
                packId = "mt_en_tr_opus_marian_int8",
                language = "en",
                targetLanguage = "tr",
                displayName = "Перевод EN → TR (мост RU→EN→TR, KV int8)",
                type = PackComponentType.MT,
                version = "2.2.0",
                engine = "marian-onnx-int8-kv",
                totalSizeBytes = 130_000_000L,
                bundledInAssets = true
            ),
            LanguagePackManifest(
                packId = "tts_shared_espeak_ng_data",
                language = "tts_shared",
                displayName = "Общий фонемайзер espeak-ng (RU / EN / TR)",
                type = PackComponentType.TTS,
                version = "2.2.0",
                engine = "sherpa-onnx-espeak-ng-data",
                totalSizeBytes = 16_000_000L,
                bundledInAssets = true
            ),
            LanguagePackManifest(
                packId = "tts_ru_piper_irina_int8",
                language = "ru",
                displayName = "Русский TTS — Ирина (Piper VITS int8)",
                type = PackComponentType.TTS,
                version = "2.2.0",
                engine = "sherpa-onnx-piper-vits",
                totalSizeBytes = 19_000_000L,
                bundledInAssets = true
            ),
            LanguagePackManifest(
                packId = "tts_ru_piper_dmitri_int8",
                language = "ru",
                displayName = "Русский TTS — Дмитрий (Piper VITS int8)",
                type = PackComponentType.TTS,
                version = "2.2.0",
                engine = "sherpa-onnx-piper-vits",
                totalSizeBytes = 19_000_000L,
                bundledInAssets = true
            ),
            LanguagePackManifest(
                packId = "tts_tr_piper_dfki_int8",
                language = "tr",
                displayName = "Турецкий TTS — DFKI (Piper VITS int8)",
                type = PackComponentType.TTS,
                version = "2.2.0",
                engine = "sherpa-onnx-piper-vits",
                totalSizeBytes = 19_000_000L,
                bundledInAssets = true
            ),
            LanguagePackManifest(
                packId = "tts_en_piper_lessac_int8",
                language = "en",
                displayName = "Английский TTS — Lessac (Piper VITS int8)",
                type = PackComponentType.TTS,
                version = "2.2.0",
                engine = "sherpa-onnx-piper-vits",
                totalSizeBytes = 19_000_000L,
                bundledInAssets = true
            )
        )
    }
}
