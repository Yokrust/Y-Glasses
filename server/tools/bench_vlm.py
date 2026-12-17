"""Mide la latencia extremo a extremo del servidor con preguntas de texto + imagen.

Se conecta a un servidor ya arrancado, envía una imagen y N preguntas `ask`, y resume
`timings.total_ms`, `vlm_first_token_ms` y qué modelo respondió (`answer.model`).
Cada pregunta es una petición al VLM (dos si el fallback llega a lanzarse): úsalo con mesura.

    uv run python tools/bench_vlm.py --url ws://127.0.0.1:8790/ws --image foto.jpg -n 15
"""

from __future__ import annotations

import argparse
import json
import statistics
import ssl
import time
from collections import Counter
from pathlib import Path

from websockets.sync.client import connect

QUESTIONS = [
    "¿Qué es esto?",
    "¿Qué se ve en la imagen?",
    "¿De qué color es el agua?",
    "¿Es de día o de noche?",
    "¿Hay alguna persona?",
    "¿Dónde puede ser esto?",
    "¿Qué tiempo hace?",
    "¿Cómo se dice playa en inglés?",
    "¿Hay barcos?",
    "¿Qué hora del día parece?",
    "Describe el paisaje en pocas palabras.",
    "¿Es un lugar turístico?",
    "¿Se puede nadar aquí?",
    "¿Qué hay en primer plano?",
    "¿Hace frío o calor?",
]


def pct(values: list[float], q: float) -> float:
    v = sorted(values)
    return v[min(len(v) - 1, int(round(q * (len(v) - 1))))]


def main() -> None:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--url", default="ws://127.0.0.1:8790/ws")
    ap.add_argument("--image", type=Path, required=True)
    ap.add_argument("-n", type=int, default=len(QUESTIONS))
    ap.add_argument("--insecure", action="store_true", help="no verificar el certificado (wss autofirmado)")
    ap.add_argument("--label", default="")
    ap.add_argument("--pause", type=float, default=0.0,
                    help="segundos entre preguntas (la capa gratuita de Gemini limita las peticiones/minuto)")
    args = ap.parse_args()

    ctx = None
    if args.url.startswith("wss://") and args.insecure:
        ctx = ssl.create_default_context()
        ctx.check_hostname = False
        ctx.verify_mode = ssl.CERT_NONE
    jpeg = args.image.read_bytes()
    totals, firsts, models, errors = [], [], Counter(), []
    with connect(args.url, ssl=ctx, max_size=None) as ws:
        ready = json.loads(ws.recv())
        print(f"VLM: {ready['vlm']}")
        for i in range(args.n):
            if i and args.pause:
                time.sleep(args.pause)
            q = QUESTIONS[i % len(QUESTIONS)]
            ws.send(b"\x01" + jpeg)
            ws.send(json.dumps({"type": "reset"}))  # cada pregunta, independiente
            ws.send(json.dumps({"type": "ask", "text": q}))
            while (msg := json.loads(ws.recv()))["type"] not in ("answer", "error"):
                pass
            if msg["type"] == "error":
                errors.append(msg["message"][:120])
                print(f"{i + 1:2d}. ERROR {msg['message'][:120]}")
                continue
            t = msg["timings"]
            totals.append(t["total_ms"])
            firsts.append(t.get("vlm_first_token_ms", t["total_ms"]))
            models[msg.get("model", "?")] += 1
            print(f"{i + 1:2d}. {t['total_ms']:5d} ms (1.er token {firsts[-1]:5d}) "
                  f"[{msg.get('model')}] {q} → {msg['text'][:60]}")
    if totals:
        print(f"\n{args.label or args.url}: n={len(totals)} errores={len(errors)} "
              f"mediana={statistics.median(totals):.0f} ms p90={pct(totals, 0.9):.0f} ms "
              f"máx={max(totals):.0f} ms 1.er token mediana={statistics.median(firsts):.0f} ms "
              f"modelos={dict(models)}")


if __name__ == "__main__":
    main()
