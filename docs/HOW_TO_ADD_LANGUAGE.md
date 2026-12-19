# Как добавить новый язык в LiveTranslate Pro (без изменения кода)

Архитектура `core-packs` и `LanguagePackManager` обнаруживает языки динамически из каталога `filesDir/models/<lang>/` и `catalog.json`. Для добавления, например, немецкого (`de`) или китайского (`zh`) **не требуется изменять код приложения и пересобирать APK**.

## Шаг 1. Подготовьте файлы моделей
Для нового языка соберите архив `.ltp` (обычный `.zip`):
- **ASR (Whisper int8 или Streaming Zipformer для sherpa-onnx):**
  - `manifest.json`
  - `encoder.int8.onnx`, `decoder.int8.onnx` (и `joiner.int8.onnx` для Zipformer)
  - `tokens.txt`
- **MT (OPUS-MT Marian int8 для ONNX Runtime):**
  - `manifest.json`
  - `encoder_model.onnx`, `decoder_model.onnx`, `vocab.json`
  - Если прямой пары `<lang> -> ru` нет, достаточно пакета `<lang> -> en` — `HybridOfflineTranslator` автоматически построит мост `<lang> → en → ru`.
- **TTS (опционально Piper VITS для sherpa-onnx):**
  - `manifest.json`, `<voice>.onnx`, `tokens.txt`, `lexicon.txt` (если используется).

## Шаг 2. Создайте `manifest.json`
Пример манифеста для немецкого ASR:
```json
{
  "schemaVersion": 1,
  "packId": "asr_de_whisper_int8",
  "language": "de",
  "displayName": "Немецкий ASR — Whisper int8",
  "type": "ASR",
  "version": "1.0.0",
  "engine": "sherpa-onnx-whisper-int8",
  "totalSizeBytes": 145000000,
  "minAppVersionCode": 1,
  "license": "MIT",
  "files": [
    { "relativePath": "encoder.int8.onnx", "sha256": "<64-hex>", "sizeBytes": 50000000 },
    { "relativePath": "decoder.int8.onnx", "sha256": "<64-hex>", "sizeBytes": 94000000 },
    { "relativePath": "tokens.txt", "sha256": "<64-hex>", "sizeBytes": 1000000 }
  ]
}
```
Вычислить SHA-256 можно командой `sha256sum <файл>` (Linux/macOS) или `Get-FileHash -Algorithm SHA256 <файл>` (PowerShell).

## Шаг 3. Установите пакет в приложение
- **Вариант А (полностью офлайн / Sideload):** скопируйте `.ltp` / `.zip` на телефон → откройте вкладку **Пакеты** → **«Из файла»**. Приложение проверит схему манифеста, защиту от path-traversal, SHA-256 всех файлов и атомарно установит пакет в `filesDir/models/de/asr_de_whisper_int8/`.
- **Вариант Б (через собственный HTTPS-хостинг):** выложите архивы и `catalog.json` на Nginx / S3 / MinIO / GitHub Releases с поддержкой HTTP `Range`-запросов (для докачки) и укажите URL `catalog.json` в экране **Пакеты**.

Новый язык сразу появится в выпадающем списке языков на главном экране.
