package com.livetranslate.pro.core.packs

import kotlinx.serialization.Serializable

@Serializable
enum class PackComponentType {
    VAD,
    ASR,
    MT,
    TTS
}

@Serializable
data class PackFileEntry(
    val relativePath: String,
    val sha256: String,
    val sizeBytes: Long,
    val downloadUrl: String = ""
)

@Serializable
data class LanguagePackManifest(
    val schemaVersion: Int = 1,
    val packId: String,
    val language: String,
    val targetLanguage: String? = null,
    val displayName: String,
    val type: PackComponentType,
    val version: String,
    val engine: String,
    val totalSizeBytes: Long,
    val minAppVersionCode: Int = 1,
    val license: String = "Apache-2.0",
    val bundledInAssets: Boolean = false,
    val archiveUrl: String = "",
    val archiveSha256: String = "",
    val files: List<PackFileEntry> = emptyList()
)

@Serializable
data class PackCatalog(
    val catalogVersion: Int = 1,
    val updatedAt: String = "",
    val packs: List<LanguagePackManifest> = emptyList()
)

@Serializable
data class BundledIndexEntry(
    val packId: String,
    val language: String,
    val relativePackDir: String,
    val totalSizeBytes: Long = 0L
)

@Serializable
data class BundledModelsIndex(
    val bundleVersion: Int = 2,
    val packs: List<BundledIndexEntry> = emptyList()
)

enum class PackStatus {
    NOT_INSTALLED,
    DOWNLOADING,
    VERIFYING,
    INSTALLED_BUNDLED,
    INSTALLED,
    UPDATE_AVAILABLE,
    CORRUPTED,
    ERROR
}

data class LanguagePackUiItem(
    val manifest: LanguagePackManifest,
    val installedVersion: String? = null,
    val status: PackStatus = PackStatus.NOT_INSTALLED,
    val progress: Float = 0f,
    val localDirPath: String? = null,
    val errorMessage: String? = null
) {
    val isReady: Boolean
        get() = status == PackStatus.INSTALLED || status == PackStatus.INSTALLED_BUNDLED || status == PackStatus.UPDATE_AVAILABLE
}

data class AssetExtractionState(
    val inProgress: Boolean = false,
    val completed: Boolean = false,
    val progress: Float = 0f,
    val currentPackLabel: String = "",
    val unpackedPackCount: Int = 0,
    val totalPackCount: Int = 0,
    val errorMessage: String? = null
)
