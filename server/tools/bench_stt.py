"""Banco de pruebas de Whisper para frases cortas en español (WER y latencia).

Genera el audio con `say` de macOS (voces es_ES y es_MX), lo transcribe con faster-whisper
con los mismos parámetros que el servidor y mide:
  - WER (tasa de error por palabras) tras normalizar mayúsculas, tildes, signos y números;
  - latencia por frase (mediana y p90), ya con el modelo cargado y precalentado.

Uso (desde server/):
    uv sync --extra whisper
    uv run python tools/bench_stt.py                       # base, con y sin initial_prompt
    uv run python tools/bench_stt.py --models base small   # compara modelos ya descargados
    uv run python tools/bench_stt.py --allow-download --models small   # descarga si hace falta
    uv run python tools/bench_stt.py --snr-db 20 -v        # con ruido y transcripciones fallidas

Por defecto NO descarga modelos (local_files_only): small pesa ~460 MB, medium ~1,5 GB.
"""

from __future__ import annotations

import argparse
import json
import re
import statistics
import subprocess
import sys
import tempfile
import time
import unicodedata
import wave
from dataclasses import dataclass
from pathlib import Path

import numpy as np

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from yglass_server.stt import DEFAULT_WHISPER_PROMPT  # noqa: E402

# Frases cortas de uso real con las gafas: qué es, traducir, leer carteles, números y piezas.
PHRASES = [
    "¿Qué es esto?",
    "¿Qué animal es este?",
    "¿De qué color es?",
    "¿Cuánto cuesta esto?",
    "Lee el cartel.",
    "¿Qué pone en ese letrero?",
    "Traduce esto al inglés.",
    "¿Cómo se dice tornillo en inglés?",
    "¿Qué planta es esta?",
    "¿Cuántas personas hay?",
    "Léeme el número de la puerta.",
    "¿Es una tuerca de ocho milímetros?",
    "Pásame la llave del diez.",
    "¿Esta pieza es de acero o de aluminio?",
    "¿Qué marca es este coche?",
]

# Dos voces de España y dos de México.
VOICES = {
    "Mónica": "es_ES",
    "Eddy (Spanish (Spain))": "es_ES",
    "Paulina": "es_MX",
    "Flo (Spanish (Mexico))": "es_MX",
}

# Variantes de initial_prompt. Ninguna contiene las frases de prueba (para no hacer trampa).
PROMPTS = {
    "sin prompt": None,
    "dominio": ("Preguntas cortas en español a unas gafas inteligentes sobre lo que se ve: "
                "objetos, animales, carteles, precios, piezas y herramientas."),
    "vocabulario": DEFAULT_WHISPER_PROMPT,  # el que usa el servidor por defecto
}

NUMBERS = {
    "cero": "0", "dos": "2", "tres": "3", "cuatro": "4", "cinco": "5",
    "seis": "6", "siete": "7", "ocho": "8", "nueve": "9", "diez": "10", "once": "11", "doce": "12",
    "veinte": "20", "cien": "100",
    "mm": "milimetros",  # "8 mm" es tan válido como "ocho milímetros"
}

SAMPLE_RATE = 16_000


def normalize(text: str) -> list[str]:
    """Minúsculas, sin tildes ni signos, números en cifras ("ocho" → "8")."""
    text = unicodedata.normalize("NFD", text.lower())
    text = "".join(c for c in text if unicodedata.category(c) != "Mn")
    text = re.sub(r"[^a-z0-9ñ ]+", " ", text)
    text = re.sub(r"(?<=[a-z])(?=\d)|(?<=\d)(?=[a-z])", " ", text)
    return [NUMBERS.get(w, w) for w in text.split()]  # "uno/una" no: también son artículos


def word_errors(ref: list[str], hyp: list[str]) -> int:
    """Distancia de edición por palabras (sustituciones + inserciones + borrados)."""
    prev = list(range(len(hyp) + 1))
    for i, r in enumerate(ref, 1):
        cur = [i] + [0] * len(hyp)
        for j, h in enumerate(hyp, 1):
            cur[j] = min(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + (r != h))
        prev = cur
    return prev[-1]


@dataclass
class Clip:
    text: str
    voice: str
    locale: str
    audio: np.ndarray


def synthesize(audio_dir: Path, snr_db: float | None) -> list[Clip]:
    audio_dir.mkdir(parents=True, exist_ok=True)
    rng = np.random.default_rng(1234)
    clips = []
    for voice, locale in VOICES.items():
        for i, text in enumerate(PHRASES):
            slug = re.sub(r"\W+", "_", voice).strip("_")
            path = audio_dir / f"{slug}_{i:02d}.wav"
            if not path.exists():
                subprocess.run(["say", "-v", voice, "-o", str(path), "--file-format=WAVE",
                                f"--data-format=LEI16@{SAMPLE_RATE}", text], check=True)
            with wave.open(str(path)) as w:
                assert w.getframerate() == SAMPLE_RATE and w.getnchannels() == 1
                pcm = np.frombuffer(w.readframes(w.getnframes()), dtype="<i2")
            audio = pcm.astype(np.float32) / 32768.0
            # 300 ms de silencio a cada lado, como al soltar el botón en las gafas.
            pad = np.zeros(int(0.3 * SAMPLE_RATE), dtype=np.float32)
            audio = np.concatenate([pad, audio, pad])
            if snr_db is not None:
                speech = audio[np.abs(audio) > 1e-4]
                power = float(np.mean(speech ** 2)) if speech.size else 1e-4
                noise = rng.normal(0, np.sqrt(power / 10 ** (snr_db / 10)), audio.size)
                audio = np.clip(audio + noise.astype(np.float32), -1, 1)
            clips.append(Clip(text, voice, locale, audio))
    return clips


def run_model(model_name: str, clips: list[Clip], prompts: dict[str, str | None],
              allow_download: bool, verbose: bool, device: str = "auto",
              compute_type: str = "int8") -> list[dict]:
    from faster_whisper import WhisperModel

    t0 = time.perf_counter()
    try:
        model = WhisperModel(model_name, device=device, compute_type=compute_type,
                             local_files_only=not allow_download)
    except Exception as exc:
        print(f"\n[{model_name}] no está descargado ({exc.__class__.__name__}). "
              f"Usa --allow-download si quieres bajarlo.", file=sys.stderr)
        return []
    load_s = time.perf_counter() - t0
    list(model.transcribe(np.zeros(SAMPLE_RATE, dtype=np.float32), vad_filter=False)[0])  # precalentar

    # Las variantes se intercalan clip a clip: así la carga de la máquina afecta a todas por igual.
    stats = {label: {"errors": {"es_ES": [0, 0], "es_MX": [0, 0]}, "lat": [], "exact": 0, "failures": []}
             for label in prompts}
    for clip in clips:
        ref_w = normalize(clip.text)
        for label, prompt in prompts.items():
            st = stats[label]
            t = time.perf_counter()
            segments, _ = model.transcribe(
                clip.audio, language="es", beam_size=1, temperature=0.0, vad_filter=True,
                condition_on_previous_text=False, initial_prompt=prompt,
            )
            hyp = " ".join(s.text.strip() for s in segments).strip()
            st["lat"].append(time.perf_counter() - t)
            e = word_errors(ref_w, normalize(hyp))
            st["errors"][clip.locale][0] += e
            st["errors"][clip.locale][1] += len(ref_w)
            st["exact"] += e == 0
            if e:
                st["failures"].append((clip.voice, clip.text, hyp))

    rows = []
    for label, st in stats.items():
        errors = st["errors"]
        total_e = sum(v[0] for v in errors.values())
        total_n = sum(v[1] for v in errors.values())
        lat = sorted(st["lat"])
        row = {
            "model": model_name + ("" if device == "auto" else f" ({device}/{compute_type})"),
            "prompt": label,
            "wer": total_e / total_n,
            "wer_es_ES": errors["es_ES"][0] / errors["es_ES"][1],
            "wer_es_MX": errors["es_MX"][0] / errors["es_MX"][1],
            "exact": st["exact"], "clips": len(clips),
            "lat_median_ms": statistics.median(lat) * 1000,
            "lat_p90_ms": lat[int(0.9 * (len(lat) - 1))] * 1000,
            "load_s": load_s,
            "failures": st["failures"],
        }
        rows.append(row)
        print(f"  {model_name:<10} {label:<12} WER {row['wer']:6.1%}  "
              f"mediana {row['lat_median_ms']:4.0f} ms", file=sys.stderr)
        if verbose:
            for voice, ref, hyp in st["failures"]:
                print(f"      [{voice}] {ref!r} → {hyp!r}", file=sys.stderr)
    return rows


def print_table(rows: list[dict]) -> None:
    print("\n| Modelo | initial_prompt | WER | WER es_ES | WER es_MX | Frases exactas | "
          "Latencia mediana | p90 | Carga |")
    print("|---|---|---:|---:|---:|---:|---:|---:|---:|")
    for r in rows:
        print(f"| {r['model']} | {r['prompt']} | {r['wer']:.1%} | {r['wer_es_ES']:.1%} | "
              f"{r['wer_es_MX']:.1%} | {r['exact']}/{r['clips']} | {r['lat_median_ms']:.0f} ms | "
              f"{r['lat_p90_ms']:.0f} ms | {r['load_s']:.1f} s |")


def main() -> None:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--models", nargs="+", default=["base"])
    ap.add_argument("--prompts", nargs="+", choices=list(PROMPTS), default=list(PROMPTS))
    ap.add_argument("--allow-download", action="store_true", help="permite descargar modelos que falten")
    ap.add_argument("--snr-db", type=float, default=None, help="añade ruido blanco con esta SNR")
    ap.add_argument("--audio-dir", type=Path, default=Path(tempfile.gettempdir()) / "yglass-bench-stt")
    ap.add_argument("--device", default="auto", help="auto (CPU en Mac) | cpu | mps | cuda")
    ap.add_argument("--compute-type", default="int8")
    ap.add_argument("--json", type=Path, help="guarda los resultados en JSON")
    ap.add_argument("-v", "--verbose", action="store_true", help="muestra las transcripciones con errores")
    args = ap.parse_args()

    if sys.platform != "darwin":
        sys.exit("Este banco usa `say` de macOS para generar el audio.")
    clips = synthesize(args.audio_dir, args.snr_db)
    secs = [c.audio.size / SAMPLE_RATE for c in clips]
    print(f"{len(clips)} clips ({len(PHRASES)} frases × {len(VOICES)} voces), "
          f"{statistics.mean(secs):.1f} s de media"
          + (f", ruido SNR {args.snr_db:g} dB" if args.snr_db is not None else ""), file=sys.stderr)

    prompts = {k: PROMPTS[k] for k in args.prompts}
    rows = []
    for model_name in args.models:
        rows += run_model(model_name, clips, prompts, args.allow_download, args.verbose,
                          args.device, args.compute_type)
    print_table(rows)
    if args.json:
        args.json.write_text(json.dumps(rows, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
