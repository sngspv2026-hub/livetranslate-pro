package com.livetranslate.pro.core.packs

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.io.path.createTempDirectory

class PackManifestValidationTest {

    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun `validates manifest and detects SHA-256 corruption on disk`() {
        val tempDir = createTempDirectory("ltp_pack_test").toFile()
        try {
            val modelFile = File(tempDir, "model.int8.onnx").apply { writeText("fake-onnx-weights-v1") }
            val goodHash = PackManifestValidator.sha256Hex(modelFile)

            val manifest = LanguagePackManifest(
                packId = "asr_de_whisper_int8",
                language = "de",
                displayName = "German Whisper int8 (Zero-Code Added)",
                type = PackComponentType.ASR,
                version = "1.2.0",
                engine = "sherpa-onnx-whisper-int8",
                totalSizeBytes = modelFile.length(),
                files = listOf(
                    PackFileEntry(
                        relativePath = "model.int8.onnx",
                        sha256 = goodHash,
                        sizeBytes = modelFile.length()
                    )
                )
            )

            assertTrue(PackManifestValidator.validateManifest(manifest).isValid)
            assertTrue(PackManifestValidator.verifyInstalledFiles(tempDir, manifest).isValid)

            // Corrupt file on disk -> must detect SHA-256 mismatch
            modelFile.writeText("corrupted-bytes")
            val corrupted = PackManifestValidator.verifyInstalledFiles(tempDir, manifest)
            assertFalse(corrupted.isValid)
            assertTrue(corrupted.errors.first().contains("SHA-256"))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `blocks path traversal inside pack manifest`() {
        val evil = LanguagePackManifest(
            packId = "evil_pack",
            language = "en",
            displayName = "Evil",
            type = PackComponentType.MT,
            version = "1.0.0",
            engine = "marian-onnx-int8",
            totalSizeBytes = 10L,
            files = listOf(PackFileEntry(relativePath = "../../system/evil.so", sha256 = "", sizeBytes = 10L))
        )
        val res = PackManifestValidator.validateManifest(evil)
        assertFalse(res.isValid)
    }

    @Test
    fun `deserializes manifest JSON and compares semantic versions`() {
        val raw = """
            {
              "schemaVersion": 1,
              "packId": "asr_fr_zipformer_int8",
              "language": "fr",
              "displayName": "French Streaming ASR",
              "type": "ASR",
              "version": "2.1.0",
              "engine": "sherpa-onnx-zipformer-transducer",
              "totalSizeBytes": 55000000
            }
        """.trimIndent()
        val parsed = json.decodeFromString<LanguagePackManifest>(raw)
        assertEquals("fr", parsed.language)
        assertEquals(PackComponentType.ASR, parsed.type)
        assertTrue(PackManifestValidator.isNewerVersion("2.1.0", "2.0.9"))
        assertFalse(PackManifestValidator.isNewerVersion("1.0.0", "1.0.0"))
    }
}
