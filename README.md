# LiveTranslate Pro — Offline Real-Time Technical Speech Translator

Production-ready modular Android application (`minSdk 26`, `targetSdk 35`) for continuous, 100% offline speech-to-Russian translation focused on engineering & industrial domains (Drilling, Oil & Gas, Mechanical, Electrical, IT), engineered to run for hours with the screen turned off on mid-range smartphones such as **Xiaomi Redmi Note 5G Pro**.

## Architecture (18 Gradle Modules)
- `app`: Hilt application, `LiveTranslateService` (`microphone|mediaPlayback` Foreground Service + renewable `PARTIAL_WAKE_LOCK` + `START_STICKY` + interactive notification), `MainActivity`, `standard` & `offlineOnly` flavors, Baseline Profile (`baseline-prof.txt`).
- `core-common`: Shared state models, DataStore `AppSettingsStore`, PII-free rotating `AppLogger`.
- `core-designsystem`: Deep graphite-blue (`#0A101D`) instrument aesthetic, Cyan (`#00D2FF`), Amber (`#FFB020`), Dark & Light M3 themes.
- `core-audio`: `AudioInput` (`AudioRecord` 16 kHz mono `VOICE_COMMUNICATION`/`UNPROCESSED`), `AudioOutput` (`LowLatencyAudioTrackOutput` with independent gain), `AudioRouter` (`setCommunicationDevice` API 31+ + legacy fallback), `AudioSessionController` (AudioFocus + ducking + phone call pause/resume), `EchoGuardController`, `SileroVadSegmenter` (`sherpa-onnx` Silero VAD + energy/ZCR fallback).
- `core-glossary`: Room multi-dictionary store, **Aho-Corasick** automaton with priority/case/inflection matching, `<T1>` placeholder masking & restoration, LLM prompt builder, CSV/JSON import & export.
- `core-packs`: Manifest JSON v1 validator, path-traversal & SHA-256 verification, resumable HTTP Range downloader, local `.zip`/`.ltp` offline sideload, zero-code language discovery under `filesDir/models/<lang>/`.
- `core-asr`: `Recognizer` interface + `SherpaOnnxRecognizer` (`sherpa-onnx` v2.0.4 static-link AAR: streaming Zipformer for EN/RU, Whisper int8 + `SpokenLanguageIdentification` for TR/auto/multi).
- `core-mt`: `Translator` interface + `MarianOnnxTranslator` (ONNX Runtime mmap OPUS-MT int8 + English pivot bridge) + `HybridOfflineTranslator` (with ML Kit on-device fallback and pluggable NLLB/LLM `"Quality"` architecture).
- `core-tts`: `Synthesizer` interface + `SherpaPiperVitsSynthesizer` (`sherpa-onnx` Piper/VITS Russian voices + pitch/speed control + Android System Offline TTS fallback).
- `core-pipeline`: Single-owner parallel Coroutine `Channel` pipeline, `CatchUpTtsQueue` (>3s skip or TTS speedup), `DeviceHardwareProfiler` & startup thread benchmark, `ThermalBatteryGovernor`, Room `SessionHistoryDatabase` & `SessionExporter` (TXT/SRT/JSON).
- `feature-live`, `feature-history`, `feature-glossary`, `feature-packs`, `feature-settings`, `feature-diagnostics`, `feature-onboarding`: 7 lifecycle-aware Compose UI modules (60 fps zero-allocation Canvas waveform, OLED black-screen dimmer, Xiaomi/HyperOS Setup Wizard).
- `benchmark`: AndroidX Macrobenchmark module for startup & 60 fps frame-timing checks.

## Product Flavors
- `standard`: Includes `INTERNET` strictly for the Language Pack Manager.
- `offlineOnly`: Strips `INTERNET` and `ACCESS_NETWORK_STATE` completely (`tools:node="remove"`), verified automatically in CI with `aapt2 dump permissions`.

## Documentation
- [How to add a new language without code changes](docs/HOW_TO_ADD_LANGUAGE.md)
- [Xiaomi/HyperOS limitations & Redmi Note 5G Pro benchmarking guide](docs/XIAOMI_HYPEROS_LIMITATIONS_AND_BENCHMARKS.md)
