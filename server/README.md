# Y-Glasses · servidor "cerebro" (Fase 2)

Recibe audio e imágenes de las Google Glass EE2 por WebSocket, transcribe con Whisper,
pregunta a un modelo de visión (Ollama local o Gemini) y devuelve una respuesta corta para el HUD.
Protocolo: [`../docs/protocolo.md`](../docs/protocolo.md).

```
Glass EE2 ──WS──▶ /ws ──▶ STT (Whisper) ──▶ VLM (+ última imagen) ──▶ answer (≤3 líneas) ──▶ HUD + TTS
```

## Arrancar

Requiere [uv](https://docs.astral.sh/uv/).

```bash
cd server
uv sync                      # dependencias básicas
uv run yglass-server         # http://127.0.0.1:8000  → abre el simulador en el navegador
```

Sin configuración usa backends **mock** (sin modelos), útil para probar el flujo.

### Con modelos reales

```bash
uv sync --extra whisper                       # instala faster-whisper
ollama pull gemma3:4b                         # modelo con visión (~3.3 GB)

YGLASS_STT=faster-whisper YGLASS_VLM=ollama uv run yglass-server
```

Con Gemini en lugar de Ollama, copia `.env.example` como `.env` (está en `.gitignore`), pon tu
clave en `GEMINI_API_KEY` y arranca normalmente. El servidor lee `.env` de la carpeta actual al
arrancar; las variables ya exportadas en la terminal tienen prioridad.

```bash
cp .env.example .env   # y edita GEMINI_API_KEY
uv run yglass-server
```

### Para que las gafas (u otro dispositivo) se conecten

Por defecto solo escucha en `127.0.0.1`. Para la red local, abre el puerto **con token**:

```bash
YGLASS_HOST=0.0.0.0 YGLASS_TOKEN=$(openssl rand -hex 16) uv run yglass-server
```

Las gafas se conectan a `ws://<IP-del-servidor>:8000/ws?token=<TOKEN>`.

## Variables de entorno

| Variable | Por defecto | Valores |
|---|---|---|
| `YGLASS_STT` | `mock` | `mock`, `faster-whisper` |
| `YGLASS_WHISPER_MODEL` | `base` | `tiny`, `base`, `small`, `medium`, `large-v3`… |
| `YGLASS_STT_LANGUAGE` | `es` | código ISO o `auto` |
| `YGLASS_VLM` | `mock` | `mock`, `ollama`, `gemini` |
| `YGLASS_OLLAMA_URL` | `http://localhost:11434` | |
| `YGLASS_OLLAMA_MODEL` | `gemma3:4b` | cualquier modelo de Ollama (si no tiene visión, se ignoran las imágenes) |
| `YGLASS_GEMINI_MODEL` | `gemini-3.1-flash-lite` | el más rápido y estable en las pruebas (~0,9 s con imagen) |
| `YGLASS_GEMINI_THINKING` | `minimal` | `minimal`, `low`, `medium`, `high`, `none` (más razonamiento = más latencia) |
| `YGLASS_GEMINI_API_KEY` | — | también vale `GEMINI_API_KEY` |
| `YGLASS_HUD_MAX_LINES` | `3` | |
| `YGLASS_HUD_CHARS_PER_LINE` | `34` | |
| `YGLASS_FRAME_MAX_AGE_S` | `10` | imágenes más viejas no se usan |
| `YGLASS_TOKEN` | — | si se define, `/ws` exige `?token=` |
| `YGLASS_HOST` / `YGLASS_PORT` | `127.0.0.1` / `8000` | |

## Simulador

`http://127.0.0.1:8000/` simula las gafas con la webcam y el micro del ordenador:
HUD real de 640×360 con fondo negro, mantener **Espacio** para hablar, **Esc** para cancelar,
voz con la síntesis del navegador y medición de latencia extremo a extremo (objetivo < 1,5 s).

## Tests

```bash
uv run pytest
```

## Estructura

| Archivo | Qué hace |
|---|---|
| `yglass_server/app.py` | FastAPI: `/ws`, `/health`, simulador en `/` |
| `yglass_server/session.py` | Estado por gafa y pipeline audio → STT → VLM → HUD |
| `yglass_server/stt.py` | Backends de voz a texto |
| `yglass_server/vlm.py` | Backends de visión/lenguaje + prompt del sistema |
| `yglass_server/hud.py` | Limpieza de markdown y corte a N líneas |
| `yglass_server/static/sim.html` | Simulador web de las gafas |
