package com.livetranslate.pro.core.packs

import java.io.File
import java.io.InputStream
import java.security.MessageDigest

data class ManifestValidationResult(
    val isValid: Boolean,
    val errors: List<String> = emptyList()
)

object PackManifestValidator {

    fun validateManifest(manifest: LanguagePackManifest, currentAppVersionCode: Int = 1): ManifestValidationResult {
        val errors = mutableListOf<String>()
        if (manifest.schemaVersion != 1) errors.add("Неподдерживаемая версия схемы манифеста: ${manifest.schemaVersion}")
        if (manifest.packId.isBlank() || !manifest.packId.matches(Regex("^[a-zA-Z0-9._-]+$"))) {
            errors.add("Некорректный packId: ${manifest.packId}")
        }
        if (manifest.language.isBlank() || manifest.language.length > 8) {
            errors.add("Некорректный код языка: ${manifest.language}")
        }
        if (manifest.engine.isBlank()) errors.add("Не указан движок (engine)")
        if (manifest.minAppVersionCode > currentAppVersionCode) {
            errors.add("Требуется версия приложения >= ${manifest.minAppVersionCode}")
        }
        for (f in manifest.files) {
            if (isUnsafeRelativePath(f.relativePath)) {
                errors.add("Опасный путь файла (path traversal): ${f.relativePath}")
            }
            if (f.sha256.isNotBlank() && !f.sha256.matches(Regex("^[a-fA-F0-9]{64}$"))) {
                errors.add("Некорректный SHA-256 для ${f.relativePath}")
            }
        }
        return ManifestValidationResult(errors.isEmpty(), errors)
    }

    fun isUnsafeRelativePath(relPath: String): Boolean {
        val norm = relPath.replace('\\', '/')
        return norm.isBlank() || norm.startsWith("/") || norm.contains("..") || norm.contains(":")
    }

    fun verifyInstalledFiles(packDir: File, manifest: LanguagePackManifest): ManifestValidationResult {
        if (!packDir.exists() || !packDir.isDirectory) {
            return ManifestValidationResult(false, listOf("Папка пакета не найдена"))
        }
        val errors = mutableListOf<String>()
        for (entry in manifest.files) {
            if (isUnsafeRelativePath(entry.relativePath)) {
                errors.add("Заблокирован путь: ${entry.relativePath}")
                continue
            }
            val file = File(packDir, entry.relativePath)
            if (!file.exists() || !file.isFile) {
                errors.add("Отсутствует файл: ${entry.relativePath}")
                continue
            }
            if (entry.sha256.isNotBlank()) {
                val actual = sha256Hex(file)
                if (!actual.equals(entry.sha256, ignoreCase = true)) {
                    errors.add("Повреждён файл ${entry.relativePath}: несовпадение SHA-256")
                }
            }
        }
        return ManifestValidationResult(errors.isEmpty(), errors)
    }

    fun sha256Hex(file: File): String = file.inputStream().use { sha256Hex(it) }

    fun sha256Hex(input: InputStream): String {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(16 * 1024)
        while (true) {
            val r = input.read(buf)
            if (r <= 0) break
            md.update(buf, 0, r)
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    fun isNewerVersion(remote: String, installed: String): Boolean {
        val r = remote.split('.').map { it.toIntOrNull() ?: 0 }
        val i = installed.split('.').map { it.toIntOrNull() ?: 0 }
        val maxLen = maxOf(r.size, i.size)
        for (idx in 0 until maxLen) {
            val rv = r.getOrElse(idx) { 0 }
            val iv = i.getOrElse(idx) { 0 }
            if (rv != iv) return rv > iv
        }
        return false
    }
}
