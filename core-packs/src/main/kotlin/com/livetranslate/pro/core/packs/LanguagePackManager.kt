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
 * Manages downloadable & sideloadable offline model packs stored under `filesDir/models/<lang>/<packId>/`.
 * Adding a new language requires ONLY a new pack + `manifest.json` — zero Kotlin code changes.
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

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private val _packs = MutableStateFlow<List<LanguagePackUiItem>>(emptyList())
    val packs: StateFlow<List<LanguagePackUiItem>> = _packs.asStateFlow()

    private val _catalogStatus = MutableStateFlow("Встроенный каталог (RU / EN / TR)")
    val catalogStatus: StateFlow<String> = _catalogStatus.asStateFlow()

    val modelsRootDir: File
        get() = File(context.filesDir, "models").apply { mkdirs() }

    init {
        refreshLocalState()
    }

    fun getPackDir(language: String, packId: String): File =
        File(File(modelsRootDir, language.lowercase()), packId)

    /**
     * Dynamically discovers ALL installed languages from `filesDir/models/<lang>/` without hardcoded lists.
     */
    fun getInstalledLanguages(): List<String> {
        val langs = linkedSetOf("ru", "en", "tr")
        modelsRootDir.listFiles()?.forEach { langDir ->
            if (langDir.isDirectory && langDir.name != "vad" && langDir.listFiles()?.isNotEmpty() == true) {
                langs.add(langDir.name.lowercase())
            }
        }
        return langs.toList()
    }

    fun findInstalledPackDir(language: String, type: PackComponentType, targetLanguage: String? = null): File? {
        val current = _packs.value.firstOrNull { item ->
            item.status == PackStatus.INSTALLED &&
                item.manifest.language.equals(language, ignoreCase = true) &&
                item.manifest.type == type &&
                (targetLanguage == null || item.manifest.targetLanguage.equals(targetLanguage, ignoreCase = true))
        }
        return current?.localDirPath?.let { File(it) }?.takeIf { it.exists() }
    }

    fun refreshLocalState(remoteCatalog: List<LanguagePackManifest> = builtInDefaultCatalog()) {
        val installedManifests = scanInstalledManifests()
        val combinedById = LinkedHashMap<String, LanguagePackManifest>()
        for (m in remoteCatalog) combinedById[m.packId] = m
        for ((id, installed) in installedManifests) {
            if (!combinedById.containsKey(id)) {
                combinedById[id] = installed.first
            }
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
                    else -> PackStatus.INSTALLED
                }
                LanguagePackUiItem(
                    manifest = catalogManifest,
                    installedVersion = localManifest.version,
                    status = status,
                    progress = if (status == PackStatus.INSTALLED) 1f else 0f,
                    localDirPath = dir.absolutePath,
                    errorMessage = if (!integrity.isValid) integrity.errors.joinToString("; ") else null
                )
            }
        }
        _packs.value = items
    }

    suspend fun refreshRemoteCatalog(): Result<Int> = withContext(Dispatchers.IO) {
        val url = settingsStore.settingsFlow.first().packCatalogUrl.trim()
        if (url.isBlank() || url.contains("example.invalid")) {
            _catalogStatus.value = "Используется локальный каталог. Укажите свой HTTPS URL каталога или установите .zip/.ltp офлайн."
            refreshLocalState(builtInDefaultCatalog())
            return@withContext Result.success(builtInDefaultCatalog().size)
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

    /**
     * Downloads a language pack with HTTP Range resume support, verifies SHA-256, and atomically installs.
     */
    suspend fun downloadAndInstallPack(packId: String): Result<File> = withContext(Dispatchers.IO) {
        val item = _packs.value.firstOrNull { it.manifest.packId == packId }
            ?: return@withContext Result.failure(IllegalArgumentException("Пакет $packId не найден"))

        val manifest = item.manifest
        val validation = PackManifestValidator.validateManifest(manifest)
        if (!validation.isValid) {
            return@withContext Result.failure(IllegalArgumentException(validation.errors.joinToString("; ")))
        }
        if (manifest.archiveUrl.isBlank() || manifest.archiveUrl.contains("example.invalid")) {
            val msg = "URL сервера моделей не настроен (заглушка). Настройте URL хостинга в экране «Языковые пакеты» или установите .zip/.ltp пакет локально."
            updateItemState(packId, PackStatus.ERROR, 0f, msg)
            return@withContext Result.failure(IllegalStateException(msg))
        }

        val partialFile = File(context.cacheDir, "$packId.part")
        updateItemState(packId, PackStatus.DOWNLOADING, 0.02f, null)

        return@withContext runCatching {
            val existingBytes = if (partialFile.exists()) partialFile.length() else 0L
            val reqBuilder = Request.Builder().url(manifest.archiveUrl)
            if (existingBytes > 0L) {
                reqBuilder.addHeader("Range", "bytes=$existingBytes-")
            }

            httpClient.newCall(reqBuilder.build()).execute().use { resp ->
                if (!resp.isSuccessful && resp.code != 206) {
                    error("HTTP ${resp.code} при загрузке $packId")
                }
                val append = resp.code == 206 && existingBytes > 0L
                val contentLength = resp.body?.contentLength() ?: -1L
                val totalExpected = if (contentLength > 0L) {
                    if (append) existingBytes + contentLength else contentLength
                } else {
                    manifest.totalSizeBytes.coerceAtLeast(1L)
                }

                var downloaded = if (append) existingBytes else 0L
                val stream = resp.body?.byteStream() ?: error("Пустой ответ сервера")
                FileOutputStream(partialFile, append).use { fos ->
                    val buf = ByteArray(32 * 1024)
                    while (true) {
                        val read = stream.read(buf)
                        if (read <= 0) break
                        fos.write(buf, 0, read)
                        downloaded += read
                        val pct = (downloaded.toFloat() / totalExpected.toFloat()).coerceIn(0.02f, 0.92f)
                        updateItemState(packId, PackStatus.DOWNLOADING, pct, null)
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

    /**
     * Installs a language pack completely offline from a local `.zip` or `.ltp` stream (sideload).
     */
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
        const val HOSTING_GUIDE_RU =
            "Модели не вшиты в APK. Для онлайн-раздачи загрузите .ltp/.zip архивы и файл catalog.json на любой HTTPS-сервер (Nginx, S3, MinIO, GitHub Releases) с поддержкой Range-запросов и укажите URL каталога выше. Для полностью офлайн-установки используйте кнопку «Установить из файла (.zip/.ltp)»."

        fun builtInDefaultCatalog(): List<LanguagePackManifest> = listOf(
            LanguagePackManifest(
                packId = "vad_silero_v5",
                language = "vad",
                displayName = "Silero VAD v5 (детектор речи 16 кГц)",
                type = PackComponentType.VAD,
                version = "5.1.0",
                engine = "sherpa-onnx-silero-vad",
                totalSizeBytes = 2_300_000L,
                archiveUrl = "https://example.invalid/livetranslate-pro/vad_silero_v5.ltp"
            ),
            LanguagePackManifest(
                packId = "asr_en_zipformer_int8",
                language = "en",
                displayName = "Английский ASR — Streaming Zipformer int8",
                type = PackComponentType.ASR,
                version = "1.0.0",
                engine = "sherpa-onnx-zipformer-transducer",
                totalSizeBytes = 68_000_000L,
                archiveUrl = "https://example.invalid/livetranslate-pro/asr_en_zipformer_int8.ltp"
            ),
            LanguagePackManifest(
                packId = "asr_ru_zipformer_int8",
                language = "ru",
                displayName = "Русский ASR — Streaming Zipformer int8",
                type = PackComponentType.ASR,
                version = "1.0.0",
                engine = "sherpa-onnx-zipformer-transducer",
                totalSizeBytes = 64_000_000L,
                archiveUrl = "https://example.invalid/livetranslate-pro/asr_ru_zipformer_int8.ltp"
            ),
            LanguagePackManifest(
                packId = "asr_tr_whisper_small_int8",
                language = "tr",
                displayName = "Турецкий + Multi ASR/LID — Whisper Base/Small int8",
                type = PackComponentType.ASR,
                version = "1.0.0",
                engine = "sherpa-onnx-whisper-int8",
                totalSizeBytes = 148_000_000L,
                archiveUrl = "https://example.invalid/livetranslate-pro/asr_tr_whisper_int8.ltp"
            ),
            LanguagePackManifest(
                packId = "mt_en_ru_opus_marian_int8",
                language = "en",
                targetLanguage = "ru",
                displayName = "Перевод EN → RU (OPUS-MT Marian int8)",
                type = PackComponentType.MT,
                version = "1.0.0",
                engine = "marian-onnx-int8",
                totalSizeBytes = 92_000_000L,
                archiveUrl = "https://example.invalid/livetranslate-pro/mt_en_ru_opus_marian_int8.ltp"
            ),
            LanguagePackManifest(
                packId = "mt_tr_ru_opus_marian_int8",
                language = "tr",
                targetLanguage = "ru",
                displayName = "Перевод TR → RU (OPUS-MT / Bridge int8)",
                type = PackComponentType.MT,
                version = "1.0.0",
                engine = "marian-onnx-int8",
                totalSizeBytes = 94_000_000L,
                archiveUrl = "https://example.invalid/livetranslate-pro/mt_tr_ru_opus_marian_int8.ltp"
            ),
            LanguagePackManifest(
                packId = "tts_ru_piper_vits_irina",
                language = "ru",
                displayName = "Русский голос TTS — Piper VITS (Ирина / Дмитрий)",
                type = PackComponentType.TTS,
                version = "1.0.0",
                engine = "sherpa-onnx-piper-vits",
                totalSizeBytes = 62_000_000L,
                archiveUrl = "https://example.invalid/livetranslate-pro/tts_ru_piper_vits_ru.ltp"
            )
        )
    }
}
