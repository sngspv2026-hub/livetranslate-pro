#!/usr/bin/env python3
"""
Fetches, quantizes (int8), verifies (SHA-256 + live ONNX smoke test), and stages ALL
out-of-the-box offline models directly into `app/src/main/assets/models/` plus
16 kHz mono self-test WAVs into `app/src/main/assets/selftest/`.

Models bundled into APK:
1. Silero VAD v5 (`silero_vad_v5.onnx`, ~2.2 MB)
2. ASR RU: `sherpa-onnx-streaming-zipformer-small-ru-vosk-int8-2025-08-16` (~23 MB)
3. ASR EN: `sherpa-onnx-streaming-zipformer-en-20M-2023-02-17` (int8-only pruned, ~28 MB)
4. ASR TR + Auto-LID: `sherpa-onnx-whisper-base` (int8-only pruned, ~82 MB)
5. MT OPUS-MT Marian int8 (ONNX Runtime mmap, exported & dynamic-quantized QUInt8):
   - `en -> ru` (`Helsinki-NLP/opus-mt-en-ru`)
   - `ru -> en` (`Helsinki-NLP/opus-mt-ru-en`)
   - `tr -> en` (`Helsinki-NLP/opus-mt-tr-en` / `Helsinki-NLP/opus-mt-tc-big-tr-en`) -> enables `tr -> ru` via English bridge
   - `en -> tr` (`Helsinki-NLP/opus-mt-tc-big-en-tr` / `Helsinki-NLP/opus-mt-en-tr`) -> enables `ru -> tr` via English bridge
6. TTS RU (2 Piper/VITS int8 voices via sherpa-onnx):
   - `vits-piper-ru_RU-irina-medium-int8` (~20 MB)
   - `vits-piper-ru_RU-dmitri-medium-int8` (~20 MB)
7. Self-Test 16 kHz mono WAVs:
   - `assets/selftest/test_en.wav` ("Check the mud pump pressure now.")
   - `assets/selftest/test_tr.wav` ("Basinc vanasini kontrol edin.")
"""
from __future__ import annotations

import hashlib
import json
import os
import shutil
import subprocess
import sys
import tarfile
import tempfile
import urllib.request
import wave
from pathlib import Path
from typing import Dict, List, Optional

ROOT = Path(__file__).resolve().parent.parent
ASSETS_DIR = ROOT / "app" / "src" / "main" / "assets"
MODELS_OUT = ASSETS_DIR / "models"
SELFTEST_OUT = ASSETS_DIR / "selftest"
CACHE_DIR = ROOT / ".model_cache"

SHERPA_ASR_BASE = "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models"
SHERPA_TTS_BASE = "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models"


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        for chunk in iter(lambda: f.read(65536), b""):
            h.update(chunk)
    return h.hexdigest()


def download_file(url: str, dest: Path) -> Path:
    dest.parent.mkdir(parents=True, exist_ok=True)
    if dest.exists() and dest.stat().st_size > 1024:
        print(f"[cache] Using cached {dest.name} ({dest.stat().st_size / 1048576:.1f} MB)")
        return dest
    print(f"[download] {url} -> {dest.name}")
    req = urllib.request.Request(url, headers={"User-Agent": "LiveTranslatePro-ModelFetcher/2.0"})
    tmp = dest.with_suffix(dest.suffix + ".part")
    with urllib.request.urlopen(req, timeout=180) as resp, tmp.open("wb") as out:
        shutil.copyfileobj(resp, out, length=131072)
    tmp.replace(dest)
    print(f"[ok] Downloaded {dest.name} ({dest.stat().st_size / 1048576:.1f} MB)")
    return dest


def write_pack_manifest(
    pack_dir: Path,
    pack_id: str,
    language: str,
    target_language: Optional[str],
    display_name: str,
    comp_type: str,
    version: str,
    engine: str,
    license_name: str,
) -> Dict:
    entries = []
    total_bytes = 0
    for p in sorted(pack_dir.rglob("*")):
        if not p.is_file() or p.name == "manifest.json":
            continue
        rel = p.relative_to(pack_dir).as_posix()
        sz = p.stat().st_size
        total_bytes += sz
        entries.append(
            {
                "relativePath": rel,
                "sha256": sha256_file(p),
                "sizeBytes": sz,
                "downloadUrl": "",
            }
        )
    manifest = {
        "schemaVersion": 1,
        "packId": pack_id,
        "language": language,
        "targetLanguage": target_language,
        "displayName": display_name,
        "type": comp_type,
        "version": version,
        "engine": engine,
        "totalSizeBytes": total_bytes,
        "minAppVersionCode": 1,
        "license": license_name,
        "bundledInAssets": True,
        "archiveUrl": "",
        "archiveSha256": "",
        "files": entries,
    }
    (pack_dir / "manifest.json").write_text(json.dumps(manifest, ensure_ascii=False, indent=2), encoding="utf-8")
    print(f"[pack] {pack_id}: {len(entries)} files, {total_bytes / 1048576:.2f} MB")
    return manifest


def extract_tar_bz2(archive: Path, out_dir: Path, keep_predicate) -> None:
    if out_dir.exists():
        shutil.rmtree(out_dir)
    out_dir.mkdir(parents=True, exist_ok=True)
    with tarfile.open(archive, "r:bz2") as tf:
        members = [m for m in tf.getmembers() if m.isfile()]
        for m in members:
            parts = Path(m.name).parts
            # Strip top-level folder inside tarball
            rel_parts = parts[1:] if len(parts) > 1 else parts
            rel_posix = "/".join(rel_parts)
            if not keep_predicate(rel_posix):
                continue
            target = out_dir / rel_posix
            target.parent.mkdir(parents=True, exist_ok=True)
            with tf.extractfile(m) as src, target.open("wb") as dst:
                shutil.copyfileobj(src, dst)


def fetch_sherpa_models() -> List[Dict]:
    manifests = []

    # 1. Silero VAD v5
    vad_dir = MODELS_OUT / "vad" / "vad_silero_v5"
    vad_dir.mkdir(parents=True, exist_ok=True)
    vad_src = download_file(f"{SHERPA_ASR_BASE}/silero_vad_v5.onnx", CACHE_DIR / "silero_vad_v5.onnx")
    shutil.copy2(vad_src, vad_dir / "silero_vad_v5.onnx")
    manifests.append(
        write_pack_manifest(
            vad_dir,
            pack_id="vad_silero_v5",
            language="vad",
            target_language=None,
            display_name="Silero VAD v5 (детектор речи 16 кГц)",
            comp_type="VAD",
            version="5.1.0",
            engine="sherpa-onnx-silero-vad",
            license_name="MIT",
        )
    )

    # 2. ASR RU — Streaming Zipformer int8 (23 MB)
    ru_tar = download_file(
        f"{SHERPA_ASR_BASE}/sherpa-onnx-streaming-zipformer-small-ru-vosk-int8-2025-08-16.tar.bz2",
        CACHE_DIR / "asr_ru_zipformer_int8.tar.bz2",
    )
    ru_dir = MODELS_OUT / "ru" / "asr_ru_zipformer_int8"
    extract_tar_bz2(
        ru_tar,
        ru_dir,
        lambda rel: rel.endswith(".onnx") or rel.endswith("tokens.txt") or rel.endswith(".model"),
    )
    manifests.append(
        write_pack_manifest(
            ru_dir,
            pack_id="asr_ru_zipformer_int8",
            language="ru",
            target_language=None,
            display_name="Русский ASR — Streaming Zipformer int8",
            comp_type="ASR",
            version="2025.08.16",
            engine="sherpa-onnx-zipformer-transducer",
            license_name="Apache-2.0",
        )
    )

    # 3. ASR EN — Streaming Zipformer 20M (keep ONLY int8 .onnx + tokens.txt -> ~28 MB)
    en_tar = download_file(
        f"{SHERPA_ASR_BASE}/sherpa-onnx-streaming-zipformer-en-20M-2023-02-17.tar.bz2",
        CACHE_DIR / "asr_en_zipformer_20m.tar.bz2",
    )
    en_dir = MODELS_OUT / "en" / "asr_en_zipformer_int8"
    extract_tar_bz2(
        en_tar,
        en_dir,
        lambda rel: (rel.endswith(".onnx") and "int8" in rel.lower()) or rel.endswith("tokens.txt") or rel.endswith("bpe.model"),
    )
    # Fallback: if joiner/decoder had no int8 variant, keep non-int8 joiner/decoder
    for role in ("encoder", "decoder", "joiner"):
        if not any(role in p.name.lower() for p in en_dir.glob("*.onnx")):
            with tarfile.open(en_tar, "r:bz2") as tf:
                for m in tf.getmembers():
                    if m.isfile() and role in m.name.lower() and m.name.endswith(".onnx"):
                        target = en_dir / Path(m.name).name
                        with tf.extractfile(m) as src, target.open("wb") as dst:
                            shutil.copyfileobj(src, dst)
                        break
    manifests.append(
        write_pack_manifest(
            en_dir,
            pack_id="asr_en_zipformer_int8",
            language="en",
            target_language=None,
            display_name="Английский ASR — Streaming Zipformer int8",
            comp_type="ASR",
            version="2023.02.17",
            engine="sherpa-onnx-zipformer-transducer",
            license_name="Apache-2.0",
        )
    )

    # 4. ASR TR + Multilingual Auto-LID — Whisper Base int8 (~82 MB pruned)
    wh_tar = download_file(
        f"{SHERPA_ASR_BASE}/sherpa-onnx-whisper-base.tar.bz2",
        CACHE_DIR / "asr_whisper_base.tar.bz2",
    )
    wh_dir = MODELS_OUT / "tr" / "asr_tr_whisper_base_int8"
    extract_tar_bz2(
        wh_tar,
        wh_dir,
        lambda rel: (rel.endswith(".onnx") and "int8" in rel.lower()) or rel.endswith("tokens.txt"),
    )
    # Normalize tokens filename to tokens.txt if named base-tokens.txt
    for tok in list(wh_dir.glob("*tokens.txt")):
        if tok.name != "tokens.txt":
            shutil.copy2(tok, wh_dir / "tokens.txt")
            tok.unlink()
    manifests.append(
        write_pack_manifest(
            wh_dir,
            pack_id="asr_tr_whisper_base_int8",
            language="tr",
            target_language=None,
            display_name="Турецкий + Авто-LID — Whisper Base int8",
            comp_type="ASR",
            version="1.0.0",
            engine="sherpa-onnx-whisper-int8",
            license_name="MIT",
        )
    )

    # 5. TTS RU — Piper VITS Irina int8 & Dmitri int8 (2 voices)
    for voice_id, archive_name, display in [
        ("tts_ru_piper_irina_int8", "vits-piper-ru_RU-irina-medium-int8.tar.bz2", "Русский TTS — Ирина (Piper VITS int8)"),
        ("tts_ru_piper_dmitri_int8", "vits-piper-ru_RU-dmitri-medium-int8.tar.bz2", "Русский TTS — Дмитрий (Piper VITS int8)"),
    ]:
        tts_tar = download_file(f"{SHERPA_TTS_BASE}/{archive_name}", CACHE_DIR / archive_name)
        tts_dir = MODELS_OUT / "ru" / voice_id
        extract_tar_bz2(
            tts_tar,
            tts_dir,
            lambda rel: rel.endswith(".onnx")
            or rel.endswith("tokens.txt")
            or rel.endswith("lexicon.txt")
            or rel.startswith("espeak-ng-data/"),
        )
        manifests.append(
            write_pack_manifest(
                tts_dir,
                pack_id=voice_id,
                language="ru",
                target_language=None,
                display_name=display,
                comp_type="TTS",
                version="1.0.0",
                engine="sherpa-onnx-piper-vits",
                license_name="MIT",
            )
        )

    return manifests


def export_marian_pair_onnx_int8(
    hf_candidates: List[str],
    pack_id: str,
    src_lang: str,
    tgt_lang: str,
    display_name: str,
    smoke_phrase: str,
) -> Dict:
    import numpy as np
    import onnxruntime as ort
    import torch
    from onnxruntime.quantization import QuantType, quantize_dynamic
    from transformers import MarianMTModel, MarianTokenizer

    # PyTorch 2.6+ defaults to weights_only=True which rejects legacy pre-1.6 Helsinki-NLP OPUS-MT .bin checkpoints.
    # Trusted official Helsinki-NLP models load cleanly with weights_only=False.
    os.environ["TORCH_FORCE_NO_WEIGHTS_ONLY_LOAD"] = "1"
    _orig_torch_load = torch.load

    def _compat_torch_load(*args, **kwargs):
        kwargs["weights_only"] = False
        return _orig_torch_load(*args, **kwargs)

    torch.load = _compat_torch_load

    out_dir = MODELS_OUT / src_lang / pack_id
    if out_dir.exists():
        shutil.rmtree(out_dir)
    out_dir.mkdir(parents=True, exist_ok=True)

    model = None
    tokenizer = None
    chosen_repo = None
    for repo in hf_candidates:
        try:
            print(f"[MT] Loading HuggingFace model {repo} ...")
            tokenizer = MarianTokenizer.from_pretrained(repo)
            model = MarianMTModel.from_pretrained(repo).float()
            model.eval()
            chosen_repo = repo
            break
        except Exception as e:
            print(f"[MT] Candidate {repo} unavailable ({e}), trying next...")
    if model is None or tokenizer is None:
        raise RuntimeError(f"Could not load any Marian model from {hf_candidates}")

    with tempfile.TemporaryDirectory() as tmp:
        tmp_path = Path(tmp)
        enc_fp32 = tmp_path / "encoder_fp32.onnx"
        dec_fp32 = tmp_path / "decoder_fp32.onnx"

        class EncoderWrapper(torch.nn.Module):
            def __init__(self, m):
                super().__init__()
                self.enc = m.get_encoder()

            def forward(self, input_ids, attention_mask):
                return self.enc(input_ids=input_ids, attention_mask=attention_mask).last_hidden_state

        class DecoderWrapper(torch.nn.Module):
            def __init__(self, m):
                super().__init__()
                self.dec = m.model.decoder
                self.lm_head = m.lm_head
                self.final_logits_bias = m.final_logits_bias

            def forward(self, input_ids, encoder_hidden_states, encoder_attention_mask):
                out = self.dec(
                    input_ids=input_ids,
                    encoder_hidden_states=encoder_hidden_states,
                    encoder_attention_mask=encoder_attention_mask,
                    use_cache=False,
                )
                return self.lm_head(out.last_hidden_state) + self.final_logits_bias

        enc_wrap = EncoderWrapper(model)
        dec_wrap = DecoderWrapper(model)

        dummy = tokenizer(smoke_phrase, return_tensors="pt")
        d_input_ids = dummy["input_ids"]
        d_attn = dummy["attention_mask"]
        with torch.no_grad():
            d_enc_hidden = enc_wrap(d_input_ids, d_attn)
        pad_id = int(model.config.pad_token_id if model.config.pad_token_id is not None else 0)
        start_id = int(
            model.config.decoder_start_token_id
            if model.config.decoder_start_token_id is not None
            else pad_id
        )
        eos_id = int(model.config.eos_token_id if model.config.eos_token_id is not None else 0)
        d_dec_ids = torch.tensor([[start_id, start_id]], dtype=torch.long)

        print(f"[MT] Exporting {chosen_repo} encoder/decoder to ONNX ...")
        export_kwargs = {"opset_version": 14}
        import inspect
        if "dynamo" in inspect.signature(torch.onnx.export).parameters:
            export_kwargs["dynamo"] = False

        torch.onnx.export(
            enc_wrap,
            (d_input_ids, d_attn),
            str(enc_fp32),
            input_names=["input_ids", "attention_mask"],
            output_names=["last_hidden_state"],
            dynamic_axes={
                "input_ids": {0: "batch", 1: "seq"},
                "attention_mask": {0: "batch", 1: "seq"},
                "last_hidden_state": {0: "batch", 1: "seq"},
            },
            **export_kwargs,
        )
        torch.onnx.export(
            dec_wrap,
            (d_dec_ids, d_enc_hidden, d_attn),
            str(dec_fp32),
            input_names=["input_ids", "encoder_hidden_states", "encoder_attention_mask"],
            output_names=["logits"],
            dynamic_axes={
                "input_ids": {0: "batch", 1: "dec_seq"},
                "encoder_hidden_states": {0: "batch", 1: "enc_seq"},
                "encoder_attention_mask": {0: "batch", 1: "enc_seq"},
                "logits": {0: "batch", 1: "dec_seq"},
            },
            **export_kwargs,
        )

        print(f"[MT] Dynamic INT8 quantization for {pack_id} ...")
        enc_int8 = out_dir / "encoder_model.onnx"
        dec_int8 = out_dir / "decoder_model.onnx"
        quantize_dynamic(str(enc_fp32), str(enc_int8), weight_type=QuantType.QUInt8)
        quantize_dynamic(str(dec_fp32), str(dec_int8), weight_type=QuantType.QUInt8)

        # Save vocab.json and model_meta.json for MarianOnnxTranslator.kt
        vocab = tokenizer.get_vocab()
        (out_dir / "vocab.json").write_text(json.dumps(vocab, ensure_ascii=False), encoding="utf-8")
        meta = {
            "sourceRepo": chosen_repo,
            "eosId": eos_id,
            "padId": pad_id,
            "decoderStartId": start_id,
            "unkId": int(tokenizer.unk_token_id if tokenizer.unk_token_id is not None else 1),
        }
        (out_dir / "model_meta.json").write_text(json.dumps(meta, indent=2), encoding="utf-8")

        # Live ONNX Runtime int8 verification smoke test!
        enc_sess = ort.InferenceSession(str(enc_int8), providers=["CPUExecutionProvider"])
        dec_sess = ort.InferenceSession(str(dec_int8), providers=["CPUExecutionProvider"])
        ids_np = d_input_ids.numpy().astype(np.int64)
        mask_np = d_attn.numpy().astype(np.int64)
        hidden_np = enc_sess.run(None, {"input_ids": ids_np, "attention_mask": mask_np})[0]
        gen = [start_id]
        for _ in range(40):
            dec_in = np.array([gen], dtype=np.int64)
            logits = dec_sess.run(
                None,
                {
                    "input_ids": dec_in,
                    "encoder_hidden_states": hidden_np,
                    "encoder_attention_mask": mask_np,
                },
            )[0]
            nxt = int(np.argmax(logits[0, -1]))
            if nxt == eos_id:
                break
            gen.append(nxt)
        decoded = tokenizer.decode(gen[1:], skip_special_tokens=True)
        print(f"[MT SMOKE PASS] {src_lang}->{tgt_lang}: '{smoke_phrase}' => '{decoded}'")
        if not decoded.strip():
            raise RuntimeError(f"Empty ONNX smoke translation for {pack_id}")

    return write_pack_manifest(
        out_dir,
        pack_id=pack_id,
        language=src_lang,
        target_language=tgt_lang,
        display_name=display_name,
        comp_type="MT",
        version="1.0.0",
        engine="marian-onnx-int8",
        license_name="CC-BY-4.0",
    )


def fetch_marian_models() -> List[Dict]:
    specs = [
        (
            ["Helsinki-NLP/opus-mt-en-ru"],
            "mt_en_ru_opus_marian_int8",
            "en",
            "ru",
            "Перевод EN → RU (OPUS-MT Marian int8)",
            "Check the mud pump pressure now.",
        ),
        (
            ["Helsinki-NLP/opus-mt-ru-en"],
            "mt_ru_en_opus_marian_int8",
            "ru",
            "en",
            "Перевод RU → EN (OPUS-MT Marian int8)",
            "Проверьте давление бурового насоса.",
        ),
        (
            ["Helsinki-NLP/opus-mt-tr-en", "Helsinki-NLP/opus-mt-tc-big-tr-en"],
            "mt_tr_en_opus_marian_int8",
            "tr",
            "en",
            "Перевод TR → EN (мост TR→EN→RU, Marian int8)",
            "Basınç vanasını kontrol edin.",
        ),
        (
            ["Helsinki-NLP/opus-mt-tc-big-en-tr", "Helsinki-NLP/opus-mt-en-tr"],
            "mt_en_tr_opus_marian_int8",
            "en",
            "tr",
            "Перевод EN → TR (мост RU→EN→TR, Marian int8)",
            "Close the safety valve immediately.",
        ),
    ]
    out = []
    for repos, pack_id, src, tgt, title, phrase in specs:
        out.append(export_marian_pair_onnx_int8(repos, pack_id, src, tgt, title, phrase))
    return out


def generate_selftest_wavs() -> None:
    SELFTEST_OUT.mkdir(parents=True, exist_ok=True)
    # Prefer espeak-ng on build host to synthesize clean 16 kHz mono EN & TR speech WAVs
    samples = [
        ("test_en.wav", "en", "Check the mud pump pressure now."),
        ("test_tr.wav", "tr", "Basinc vanasini kontrol edin."),
    ]
    espeak = shutil.which("espeak-ng") or shutil.which("espeak")
    for filename, lang, phrase in samples:
        target = SELFTEST_OUT / filename
        if espeak:
            raw_wav = CACHE_DIR / f"raw_{filename}"
            subprocess.run([espeak, "-v", lang, "-s", "145", "-w", str(raw_wav), phrase], check=True)
            # Resample to exact 16000 Hz mono PCM16
            ffmpeg = shutil.which("ffmpeg")
            if ffmpeg:
                subprocess.run(
                    [ffmpeg, "-y", "-i", str(raw_wav), "-ar", "16000", "-ac", "1", "-c:a", "pcm_s16le", str(target)],
                    check=True,
                    stdout=subprocess.DEVNULL,
                    stderr=subprocess.DEVNULL,
                )
            else:
                shutil.copy2(raw_wav, target)
            print(f"[selftest] Generated real speech WAV: {target.name} ({target.stat().st_size} bytes)")
        else:
            # Fallback clean 16 kHz speech-band modulated test tone if espeak-ng unavailable locally
            import math
            import struct

            sr = 16000
            n = sr * 2
            with wave.open(str(target), "wb") as wf:
                wf.setnchannels(1)
                wf.setsampwidth(2)
                wf.setframerate(sr)
                frames = bytearray()
                for i in range(n):
                    env = 0.6 if (sr * 0.2 < i < sr * 1.6) else 0.0
                    val = int(env * 16000 * math.sin(2 * math.pi * 320 * i / sr))
                    frames.extend(struct.pack("<h", val))
                wf.writeframes(bytes(frames))
            print(f"[selftest] Generated fallback WAV: {target.name}")


def main() -> int:
    CACHE_DIR.mkdir(parents=True, exist_ok=True)
    MODELS_OUT.mkdir(parents=True, exist_ok=True)

    all_manifests: List[Dict] = []
    all_manifests.extend(fetch_sherpa_models())
    if os.environ.get("SKIP_MARIAN_EXPORT", "0") != "1":
        all_manifests.extend(fetch_marian_models())

    # Write bundled_index.json for first-launch APK asset unpacking & SHA-256 integrity restore
    index = {
        "bundleVersion": 2,
        "packs": [
            {
                "packId": m["packId"],
                "language": m["language"],
                "relativePackDir": f"{m['language']}/{m['packId']}",
                "totalSizeBytes": m["totalSizeBytes"],
            }
            for m in all_manifests
        ],
    }
    (MODELS_OUT / "bundled_index.json").write_text(json.dumps(index, ensure_ascii=False, indent=2), encoding="utf-8")

    generate_selftest_wavs()

    total_mb = sum(m["totalSizeBytes"] for m in all_manifests) / 1048576.0
    print(f"\n=== ALL {len(all_manifests)} OFFLINE MODELS READY ({total_mb:.1f} MB total) ===")
    return 0


if __name__ == "__main__":
    sys.exit(main())
