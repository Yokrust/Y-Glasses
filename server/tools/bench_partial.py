"""Banco de pruebas de la transcripción parcial del teleprompter (latencia y datos de prueba).

Lee los guiones de ejemplo en voz alta con `say` de macOS (párrafo a párrafo, para saber en qué
momento empieza y acaba cada uno), simula el streaming tal como lo hace el servidor con
`partial: true` (cada `--interval-ms`, transcribe los últimos `--window-ms` de audio) y:

  1. mide la latencia de cada parcial (mediana, p90 y máximo) con Whisper en CPU;
  2. guarda, si se pide con --fixtures, las transcripciones parciales reales junto con la palabra
     por la que iba el lector en ese instante (verdad de referencia, interpolada por caracteres
     dentro de cada párrafo). Los tests de `ReadingTracker` en :core las usan para medir la
     precisión del seguimiento con errores reales de Whisper.

Escenarios por guion:
  lectura     todo seguido (voz es_ES).
  mexicana    todo seguido con voz es_MX.
  salto       el lector se salta un párrafo entero de la mitad.
  repeticion  el lector se traba: dice el principio de un párrafo, para y lo vuelve a empezar.
  ruido       todo seguido con ruido blanco a 15 dB de SNR.

Uso (desde server/):
    uv sync --extra whisper
    uv run python tools/bench_partial.py                         # latencia con base
    uv run python tools/bench_partial.py --models base small --windows 3000 4000 6000 --limit 40
    uv run python tools/bench_partial.py --fixtures ../glass/core/src/test/resources/teleprompter
"""

from __future__ import annotations

import argparse
import json
import statistics
import subprocess
import sys
import tempfile
import time
import wave
from dataclasses import dataclass, field
from pathlib import Path

import numpy as np

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from yglass_server.paths import BUNDLED_SCRIPTS_DIR  # noqa: E402
from yglass_server.stt import DEFAULT_WHISPER_PROMPT, partial_token_limit, whisper_options  # noqa: E402
from yglass_server.teleprompter import find_scripts, load_script  # noqa: E402

SAMPLE_RATE = 16_000
GAP_S = 0.35  # pausa entre párrafos
RATE_WPM = 165  # ritmo de `say`: el de alguien que lee en voz alta con calma
VOICE_ES = "Mónica"
VOICE_MX = "Paulina"
SCENARIOS = ("lectura", "mexicana", "salto", "repeticion", "ruido")


@dataclass
class Spoken:
    """Audio de un escenario y, para cada tramo, qué palabras del guion se dicen."""

    audio: np.ndarray
    # (inicio_s, fin_s, palabra_inicial, palabra_final, caracteres acumulados por palabra)
    spans: list[tuple[float, float, int, int, list[int]]] = field(default_factory=list)

    def truth_at(self, t: float) -> int:
        """Palabras del guion ya dichas en el instante t (máximo alcanzado: nunca retrocede)."""
        best = 0
        for start, end, w0, w1, cum in self.spans:
            if t <= start:
                continue
            if t >= end:
                best = max(best, w1)
                continue
            frac = (t - start) / (end - start)
            chars = frac * cum[-1]
            done = sum(1 for c in cum if c <= chars)
            best = max(best, w0 + done)
        return best


def say(text: str, voice: str, cache: Path) -> np.ndarray:
    import hashlib

    key = hashlib.sha1(f"{voice}|{RATE_WPM}|{text}".encode()).hexdigest()[:16]
    path = cache / f"{key}.wav"
    if not path.exists():
        subprocess.run(["say", "-v", voice, "-r", str(RATE_WPM), "-o", str(path), "--file-format=WAVE",
                        f"--data-format=LEI16@{SAMPLE_RATE}", text], check=True)
    with wave.open(str(path)) as w:
        pcm = np.frombuffer(w.readframes(w.getnframes()), dtype="<i2")
    return pcm.astype(np.float32) / 32768.0


def trim(audio: np.ndarray, threshold: float = 0.01) -> np.ndarray:
    idx = np.flatnonzero(np.abs(audio) > threshold)
    return audio[idx[0]:idx[-1] + 1] if idx.size else audio


def build(paragraphs: list[str], scenario: str, cache: Path) -> Spoken:
    voice = VOICE_MX if scenario == "mexicana" else VOICE_ES
    starts = np.cumsum([0] + [len(p.split()) for p in paragraphs])
    order: list[tuple[int, str]] = [(i, p) for i, p in enumerate(paragraphs)]
    if scenario == "salto":
        skip = len(paragraphs) // 2
        order = [x for x in order if x[0] != skip]
    if scenario == "repeticion":
        k = len(paragraphs) // 3
        stumble = " ".join(paragraphs[k].split()[:4])
        order.insert(order.index((k, paragraphs[k])), (k, stumble))

    gap = np.zeros(int(GAP_S * SAMPLE_RATE), dtype=np.float32)
    pieces = [gap]
    spoken = Spoken(np.zeros(0, dtype=np.float32))
    t = GAP_S
    for i, text in order:
        clip = trim(say(text, voice, cache))
        words = text.split()
        cum = list(np.cumsum([len(w) + 1 for w in words]))
        dur = clip.size / SAMPLE_RATE
        spoken.spans.append((t, t + dur, int(starts[i]), int(starts[i]) + len(words), cum))
        pieces += [clip, gap]
        t += dur + GAP_S
    pieces.append(np.zeros(SAMPLE_RATE, dtype=np.float32))  # 1 s de silencio al final
    audio = np.concatenate(pieces)
    if scenario == "ruido":
        rng = np.random.default_rng(7)
        speech = audio[np.abs(audio) > 1e-3]
        power = float(np.mean(speech ** 2))
        audio = np.clip(audio + rng.normal(0, np.sqrt(power / 10 ** 1.5), audio.size).astype(np.float32), -1, 1)
    spoken.audio = audio
    return spoken


def load_model(name: str):
    from faster_whisper import WhisperModel

    model = WhisperModel(name, device="cpu", compute_type="int8", local_files_only=True)
    list(model.transcribe(np.zeros(SAMPLE_RATE, dtype=np.float32), vad_filter=False)[0])
    return model


def transcribe(model, audio: np.ndarray) -> tuple[str, float]:
    """Mismos parámetros que FasterWhisperSTT.transcribe_partial en el servidor."""
    t0 = time.perf_counter()
    segments, _ = model.transcribe(audio, **whisper_options("es", DEFAULT_WHISPER_PROMPT),
                                   max_new_tokens=partial_token_limit(audio.size / SAMPLE_RATE))
    text = " ".join(s.text.strip() for s in segments).strip()
    return text, (time.perf_counter() - t0) * 1000


def simulate(model, spoken: Spoken, window_ms: int, interval_ms: int, limit: int | None) -> list[dict]:
    """Como `Session._partial_loop`: cada intervalo, la ventana reciente; sin repetir textos."""
    out, last = [], None
    win = window_ms * SAMPLE_RATE // 1000
    step = interval_ms * SAMPLE_RATE // 1000
    for end in range(step, spoken.audio.size + 1, step):
        window = spoken.audio[max(0, end - win):end]
        if window.size < SAMPLE_RATE // 2:
            continue
        text, ms = transcribe(model, window)
        row = {"t_ms": end * 1000 // SAMPLE_RATE, "text": text, "truth": spoken.truth_at(end / SAMPLE_RATE),
               "stt_ms": round(ms)}
        if text and text != last:
            out.append(row)
            last = text
        else:
            out.append({**row, "skipped": True})  # el servidor no lo enviaría, pero cuenta en la latencia
        if limit and len(out) >= limit:
            break
    return out


def main() -> None:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--models", nargs="+", default=["base"])
    ap.add_argument("--windows", nargs="+", type=int, default=[4000], help="ventanas en ms")
    ap.add_argument("--interval-ms", type=int, default=800)
    ap.add_argument("--scenarios", nargs="+", default=list(SCENARIOS), choices=SCENARIOS)
    ap.add_argument("--limit", type=int, default=None, help="máximo de parciales por escenario")
    ap.add_argument("--fixtures", type=Path, default=None, help="carpeta donde guardar los JSON")
    args = ap.parse_args()

    cache = Path(tempfile.gettempdir()) / "yglass-bench-partial"
    cache.mkdir(exist_ok=True)
    scripts = {sid: load_script(p, sid) for sid, p in find_scripts(BUNDLED_SCRIPTS_DIR).items()}

    print(f"{'modelo':<7} {'ventana':>7} {'escenario':<22} {'parciales':>9} "
          f"{'mediana':>8} {'p90':>6} {'máx':>6}  (ms de STT por parcial, CPU int8)")
    for model_name in args.models:
        model = load_model(model_name)
        for window_ms in args.windows:
            all_ms: list[float] = []
            for sid, script in scripts.items():
                paragraphs = [p.text for p in script.paragraphs]
                for scenario in args.scenarios:
                    spoken = build(paragraphs, scenario, cache)
                    rows = simulate(model, spoken, window_ms, args.interval_ms, args.limit)
                    lat = sorted(r["stt_ms"] for r in rows)
                    all_ms += lat
                    print(f"{model_name:<7} {window_ms:>7} {sid[:14] + '/' + scenario:<22} {len(rows):>9} "
                          f"{statistics.median(lat):>8.0f} {lat[int(0.9 * (len(lat) - 1))]:>6.0f} {lat[-1]:>6.0f}",
                          flush=True)
                    if args.fixtures:
                        args.fixtures.mkdir(parents=True, exist_ok=True)
                        fixture = {
                            "script": {"id": sid, "title": script.title,
                                       "paragraphs": [p.as_dict() for p in script.paragraphs]},
                            "scenario": scenario,
                            "voice": VOICE_MX if scenario == "mexicana" else VOICE_ES,
                            "model": model_name, "window_ms": window_ms, "interval_ms": args.interval_ms,
                            "audio_ms": round(spoken.audio.size * 1000 / SAMPLE_RATE),
                            "partials": [r for r in rows if not r.get("skipped")],
                        }
                        path = args.fixtures / f"{sid}__{scenario}.json"
                        path.write_text(json.dumps(fixture, ensure_ascii=False, indent=1) + "\n")
            all_ms.sort()
            print(f"{model_name:<7} {window_ms:>7} {'TOTAL':<22} {len(all_ms):>9} "
                  f"{statistics.median(all_ms):>8.0f} {all_ms[int(0.9 * (len(all_ms) - 1))]:>6.0f} "
                  f"{all_ms[-1]:>6.0f}  (intervalo {args.interval_ms} ms)", flush=True)


if __name__ == "__main__":
    main()
