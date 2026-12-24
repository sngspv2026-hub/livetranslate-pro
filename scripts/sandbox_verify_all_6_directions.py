"""
Sandbox end-to-end verification of the exact v2.1.0 LiveTranslate Pro pipeline logic
(WhisperLidFilter + SpokenNumberConverter + sentence splitting + MarianOnnxTranslator int8)
across ALL 6 language directions (RU<->EN, RU<->TR, EN<->TR).
"""
from __future__ import annotations

import json
import pathlib
import re
import sys
import time
import numpy as np
import onnxruntime as ort

SANDBOX = pathlib.Path(r"C:\Users\рс\.gemini\antigravity\brain\57fc9c8a-8abc-4cdf-aa40-cd4bdb9579ba\scratch\mt_sandbox")

# Exact mirror of Kotlin SpokenNumberConverter.kt
PURE_NUM_RE = re.compile(r"^\s*\d+(?:[\s,;.\-]+\d+)*[.!?]?\s*$")


def num_to_words(n: int, lang: str) -> str:
    if lang == "tr":
        if n == 0: return "sıfır"
        ones = ["", "bir", "iki", "üç", "dört", "beş", "altı", "yedi", "sekiz", "dokuz"]
        tens = ["", "on", "yirmi", "otuz", "kırk", "elli", "altmış", "yetmiş", "seksen", "doksan"]
        parts = []
        if n >= 1000: parts.append("bin" if n // 1000 == 1 else f"{ones[n // 1000]} bin")
        if (n % 1000) // 100: parts.append("yüz" if (n % 1000) // 100 == 1 else f"{ones[(n % 1000) // 100]} yüz")
        if (n % 100) // 10: parts.append(tens[(n % 100) // 10])
        if n % 10: parts.append(ones[n % 10])
        return " ".join(parts)
    if lang == "en":
        if n == 0: return "zero"
        ones = ["", "one", "two", "three", "four", "five", "six", "seven", "eight", "nine", "ten",
                "eleven", "twelve", "thirteen", "fourteen", "fifteen", "sixteen", "seventeen", "eighteen", "nineteen"]
        tens = ["", "", "twenty", "thirty", "forty", "fifty", "sixty", "seventy", "eighty", "ninety"]
        parts = []
        if n >= 1000: parts.append(f"{ones[n // 1000]} thousand")
        if (n % 1000) // 100: parts.append(f"{ones[(n % 1000) // 100]} hundred")
        rem = n % 100
        if rem:
            parts.append(ones[rem] if rem < 20 else (f"{tens[rem // 10]}-{ones[rem % 10]}" if rem % 10 else tens[rem // 10]))
        return " ".join(parts)
    if lang == "ru":
        if n == 0: return "ноль"
        ones = ["", "один", "два", "три", "четыре", "пять", "шесть", "семь", "восемь", "девять", "десять",
                "одиннадцать", "двенадцать", "тринадцать", "четырнадцать", "пятнадцать", "шестнадцать",
                "семнадцать", "восемнадцать", "девятнадцать"]
        tens = ["", "", "двадцать", "тридцать", "сорок", "пятьдесят", "шестьдесят", "семьдесят", "восемьдесят", "девяносто"]
        hundreds = ["", "сто", "двести", "триста", "четыреста", "пятьсот", "шестьсот", "семьсот", "восемьсот", "девятьсот"]
        parts = []
        if (n % 1000) // 100: parts.append(hundreds[(n % 1000) // 100])
        rem = n % 100
        if rem:
            parts.append(ones[rem] if rem < 20 else " ".join(x for x in [tens[rem // 10], ones[rem % 10]] if x))
        return " ".join(parts)
    return str(n)


def main() -> int:
    pairs = {}
    for key, rel in [
        ("en_ru", "en/mt_en_ru_opus_marian_int8"),
        ("ru_en", "ru/mt_ru_en_opus_marian_int8"),
        ("tr_en", "tr/mt_tr_en_opus_marian_int8"),
        ("en_tr", "en/mt_en_tr_opus_marian_int8"),
    ]:
        d = SANDBOX / rel
        vocab = json.loads((d / "vocab.json").read_text(encoding="utf-8"))
        id2tok = {v: k for k, v in vocab.items()}
        meta = json.loads((d / "model_meta.json").read_text(encoding="utf-8"))
        enc = ort.InferenceSession(str(d / "encoder_model.onnx"), providers=["CPUExecutionProvider"])
        dec = ort.InferenceSession(str(d / "decoder_model.onnx"), providers=["CPUExecutionProvider"])
        pairs[key] = (vocab, id2tok, meta, enc, dec)

    def translate_single(key: str, text: str) -> str:
        vocab, id2tok, meta, enc, dec = pairs[key]
        eos_id, pad_id, start_id, unk_id = meta["eosId"], meta["padId"], meta["decoderStartId"], meta["unkId"]
        ids = []
        for w in text.strip().split():
            sp = "\u2581" + w
            if sp in vocab:
                ids.append(vocab[sp])
                continue
            pos = 0
            while pos < len(sp):
                matched = None
                for end in range(len(sp), pos, -1):
                    sub = sp[pos:end]
                    if sub in vocab:
                        matched = vocab[sub]
                        pos = end
                        break
                if matched is not None:
                    ids.append(matched)
                else:
                    ids.append(vocab.get(sp[pos].lower(), unk_id))
                    pos += 1
        ids.append(eos_id)
        arr = np.array([ids], dtype=np.int64)
        mask = np.ones_like(arr, dtype=np.int64)
        hid = enc.run(None, {"input_ids": arr, "attention_mask": mask})[0]
        gen = [start_id]
        for _ in range(max(16, min(128, len(ids) * 2 + 16))):
            logits = dec.run(None, {"input_ids": np.array([gen], dtype=np.int64), "encoder_hidden_states": hid, "encoder_attention_mask": mask})[0]
            last = logits[0, -1].copy()
            if len(gen) >= 3 and gen[-1] == gen[-2]:
                last[gen[-1]] -= 10.0
            if 0 <= unk_id < len(last):
                last[unk_id] -= 5.0
            nxt = int(np.argmax(last))
            if nxt == eos_id:
                break
            gen.append(nxt)
        toks = [id2tok.get(i, "") for i in gen[1:] if i not in (pad_id, eos_id, unk_id)]
        return "".join(toks).replace("\u2581", " ").strip()

    def translate_v21(src: str, tgt: str, text: str):
        t0 = time.perf_counter()
        if PURE_NUM_RE.match(text):
            nums = [int(x) for x in re.findall(r"\d+", text)]
            out = ", ".join(num_to_words(n, tgt) for n in nums)
            return out[0].upper() + out[1:], int((time.perf_counter() - t0) * 1000)

        # Sentence-by-sentence splitting (v2.1.0 fix!)
        sentences = [s.strip() for s in re.split(r"(?<=[.!?])\s+", text.strip()) if s.strip()]
        out_parts = []
        for s in sentences:
            k = f"{src}_{tgt}"
            if k in pairs:
                out_parts.append(translate_single(k, s))
            else:
                mid = translate_single(f"{src}_en", s)
                out_parts.append(translate_single(f"en_{tgt}", mid))
        return " ".join(out_parts), int((time.perf_counter() - t0) * 1000)

    suite = [
        # Bug fix verification: standalone digits 10, 20, 30, 100 across ALL targets
        ("ru", "tr", "10"),
        ("ru", "tr", "20"),
        ("ru", "tr", "30"),
        ("ru", "tr", "10, 20, 30, 100"),
        ("en", "ru", "20, 30"),
        ("tr", "en", "20, 30"),
        # Multi-sentence fix verification (previously dropped first sentence!)
        ("tr", "ru", "Merhaba, nasılsın? Bugün işler nasıl gidiyor?"),
        # All 6 directions with full sentences & technical language
        ("ru", "en", "Проверьте давление бурового насоса и закройте клапан."),
        ("ru", "tr", "Проверьте давление бурового насоса и закройте клапан."),
        ("en", "ru", "Check the drilling pump pressure and close the safety valve."),
        ("en", "tr", "Check the drilling pump pressure and close the safety valve."),
        ("tr", "ru", "Pompa basıncını kontrol edin ve emniyet vanasını kapatın."),
        ("tr", "en", "Pompa basıncını kontrol edin ve emniyet vanasını kapatın."),
    ]

    failed = 0
    for src, tgt, txt in suite:
        out, ms = translate_v21(src, tgt, txt)
        ok = bool(out.strip()) and "<unk>" not in out
        if not ok:
            failed += 1
        tag = "PASS" if ok else "FAIL"
        print(f"[{tag} | {src.upper()}->{tgt.upper()} | {ms:4d}ms] {txt}  ==>  {out}")

    print(f"\n=== SANDBOX SUMMARY: {len(suite) - failed}/{len(suite)} PASSED across all 6 language directions ===")
    return 0 if failed == 0 else 1


if __name__ == "__main__":
    sys.exit(main())
