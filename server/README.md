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

**Fallback (opcional).** Con `YGLASS_GEMINI_FALLBACK_MODEL=gemini-3.5-flash-lite`, si el modelo
principal no empieza a responder en `YGLASS_VLM_HEDGE_MS` (1200 ms) se lanza el fallback en
paralelo y gana el primero que emita; con un 429 (cuota), 5xx o timeout se pasa al fallback al
momento. `answer.model` dice cuál respondió. Ojo: cada fallback lanzado es una petición más a la
API. En las pruebas (dic. 2026) el fallback se lanzó en 8 de 15 preguntas con 1200 ms y casi
nunca ganó (`3.5-flash-lite` tiene una mediana de ~1,8 s frente a ~1,2 s); su valor real es
cubrir los 429/503. Subir `YGLASS_VLM_HEDGE_MS` a ~2500 lo reserva para la cola lenta.

### Elegir Whisper (medido con `tools/bench_stt.py`)

15 frases cortas reales × 4 voces de `say` (es_ES y es_MX), Mac M4, con el `initial_prompt` de
vocabulario (por defecto). WER = tasa de error por palabras; latencia = mediana por frase.

| Modelo | Dispositivo | WER voz limpia | WER con ruido (15 dB) | Frases exactas | Latencia mediana |
|---|---|---:|---:|---:|---:|
| `base` | CPU int8 (por defecto) | 18,1 % | 48,2 % | 32/60 | ~370 ms |
| `base` | MPS float16 | 16,7 % | 48,9 % | 34/60 | **~180 ms** |
| `small` | CPU int8 | 11,6 % | 31,5 % | 45/60 | ~1360 ms |
| `small` | MPS float16 | **10,9 %** | **32,2 %** | **45/60** | ~590 ms |

Sin prompt el WER sube 1–2 puntos en todos los casos (p. ej. `small` MPS: 12,3 %).
**Recomendado en un Mac con Apple Silicon:** `small` en MPS: un tercio menos de errores que
`base` y aguanta mucho mejor el ruido, por ~220 ms más que el `base` en CPU de antes.
Si hace falta apurar la latencia, `base` en MPS es más rápido y algo más preciso que `base` en CPU.
`small` en CPU es demasiado lento para el objetivo de 1,5 s. `small` se descarga solo la primera
vez (~460 MB).

```bash
YGLASS_WHISPER_MODEL=small
YGLASS_WHISPER_DEVICE=mps     # backend MPS de CTranslate2 (experimental); quitar si da problemas
```

### Para que las gafas (u otro dispositivo) se conecten

Por defecto solo escucha en `127.0.0.1`. Para la red local, abre el puerto **con token**:

```bash
YGLASS_HOST=0.0.0.0 YGLASS_TOKEN=$(openssl rand -hex 16) uv run yglass-server
```

Las gafas se conectan a `ws://<IP-del-servidor>:8000/ws?token=<TOKEN>`.

### HTTPS y `wss://` (TLS opcional)

Con `YGLASS_SSL_CERTFILE` y `YGLASS_SSL_KEYFILE` el servidor sirve por HTTPS y el WebSocket pasa
a ser `wss://` (el token deja de viajar en claro por la wifi). Si solo se define una de las dos,
o un archivo no existe, el servidor no arranca.

**1. Crear un certificado autofirmado para la red local** (válido para la IP del Mac):

```bash
cd server
mkdir -p certs                        # certs/ y *.pem están en .gitignore
IP=$(ipconfig getifaddr en0)          # IP del Mac en la wifi (en Linux: hostname -I)
openssl req -x509 -newkey rsa:2048 -nodes -days 825 \
  -keyout certs/yglass-key.pem -out certs/yglass-cert.pem \
  -subj "/CN=Y-Glasses servidor" \
  -addext "subjectAltName=IP:$IP,IP:127.0.0.1,DNS:localhost" \
  -addext "extendedKeyUsage=serverAuth"
```

- La IP **tiene que estar en `subjectAltName`**: Android (OkHttp) comprueba el SAN y no el CN.
  Si la IP del Mac cambia, el certificado deja de valer: reserva la IP en el router (DHCP
  estático) o añade varias `IP:` separadas por comas. Android 8.1 no resuelve nombres `.local`.
- `yglass-key.pem` es secreto y se queda en el Mac. A las gafas solo va `yglass-cert.pem`.

**2. Arrancar con TLS:**

```bash
YGLASS_HOST=0.0.0.0 YGLASS_TOKEN=$(openssl rand -hex 16) \
YGLASS_SSL_CERTFILE=certs/yglass-cert.pem YGLASS_SSL_KEYFILE=certs/yglass-key.pem \
uv run yglass-server
```

Comprobar desde otra terminal: `curl --cacert certs/yglass-cert.pem https://$IP:8000/health`.
El simulador en `https://…:8000/` funciona (usa `wss://` solo); el navegador avisará del
certificado autofirmado la primera vez.

**3. Qué tiene que hacer la app Android para confiar en él** (Glass EE2, Android 8.1):

Desde Android 7 las apps no confían en certificados instalados por el usuario, así que hay que
declararlo en la app con una *Network Security Config* (OkHttp la respeta sin cambiar código):

1. Copiar **solo el certificado** a `glass/app/src/main/res/raw/yglass_server.pem`.
2. Crear `glass/app/src/main/res/xml/network_security_config.xml`:
   ```xml
   <network-security-config>
       <base-config>
           <trust-anchors>
               <certificates src="system" />
               <certificates src="@raw/yglass_server" />
           </trust-anchors>
       </base-config>
   </network-security-config>
   ```
3. En el `AndroidManifest.xml`, dentro de `<application>`:
   `android:networkSecurityConfig="@xml/network_security_config"`.
4. Configurar la URL `wss://<IP>:8000/ws?token=<TOKEN>` (la app ya acepta `wss://`).
5. La fecha de las gafas tiene que ser correcta: con el reloj atrasado el certificado aún "no
   es válido" y el handshake falla.

Al regenerar el certificado hay que volver a compilar la app con el nuevo `.pem`. Alternativa
sin recompilar la configuración: un `X509TrustManager` en OkHttp construido a partir del `.pem`
(o `CertificatePinner` con el hash de la clave pública) solo para este servidor.

## Variables de entorno

| Variable | Por defecto | Valores |
|---|---|---|
| `YGLASS_STT` | `mock` | `mock`, `faster-whisper` |
| `YGLASS_WHISPER_MODEL` | `base` | `tiny`, `base`, `small`, `medium`, `large-v3`… (en Mac: `small` + `mps`, ver arriba) |
| `YGLASS_STT_LANGUAGE` | `es` | código ISO o `auto` |
| `YGLASS_VLM` | `mock` | `mock`, `ollama`, `gemini` |
| `YGLASS_OLLAMA_URL` | `http://localhost:11434` | |
| `YGLASS_OLLAMA_MODEL` | `gemma3:4b` | cualquier modelo de Ollama (si no tiene visión, se ignoran las imágenes) |
| `YGLASS_GEMINI_MODEL` | `gemini-3.1-flash-lite` | el más rápido y estable en las pruebas (~0,9 s con imagen) |
| `YGLASS_GEMINI_THINKING` | `minimal` | `minimal`, `low`, `medium`, `high`, `none` (más razonamiento = más latencia) |
| `YGLASS_GEMINI_API_KEY` | — | también vale `GEMINI_API_KEY` |
| `YGLASS_GEMINI_FALLBACK_MODEL` | — | p. ej. `gemini-3.5-flash-lite`. Sin definir: sin fallback (como antes) |
| `YGLASS_VLM_HEDGE_MS` | `1200` | si el primario no da el primer token en este tiempo, se lanza el fallback en paralelo (`0` = los dos a la vez) |
| `YGLASS_MEMORY_TURNS` | `3` | preguntas/respuestas anteriores que se pasan al modelo como contexto (`0` = sin memoria) |
| `YGLASS_WHISPER_PROMPT` | vocabulario del dominio | `initial_prompt` de Whisper (ver `DEFAULT_WHISPER_PROMPT` en `stt.py`); `none` = sin prompt |
| `YGLASS_WHISPER_DEVICE` | `auto` | `auto` (CPU en Mac), `cpu`, `mps` (GPU de Apple Silicon: ~2× más rápido), `cuda` |
| `YGLASS_WHISPER_COMPUTE` | — | tipo de cómputo de CTranslate2; por defecto `int8` en CPU y `float16` en `mps`/`cuda` |
| `YGLASS_SSL_CERTFILE` / `YGLASS_SSL_KEYFILE` | — | las dos → HTTPS y `wss://` |
| `YGLASS_HUD_MAX_LINES` | `3` | |
| `YGLASS_HUD_CHARS_PER_LINE` | `34` | |
| `YGLASS_FRAME_MAX_AGE_S` | `10` | imágenes más viejas no se usan |
| `YGLASS_TOKEN` | — | si se define, `/ws` exige `?token=` (y `/api/scripts`, `?token=` o `Authorization: Bearer`) |
| `YGLASS_SCRIPTS_DIR` | `server/scripts/` | guiones `.md` / `.txt` del teleprompter |
| `YGLASS_HOST` / `YGLASS_PORT` | `127.0.0.1` / `8000` | |

## Simulador

`http://127.0.0.1:8000/` simula las gafas con la webcam y el micro del ordenador:
HUD real de 640×360 con fondo negro, mantener **Espacio** para hablar, **Esc** para cancelar,
voz con la síntesis del navegador y medición de latencia extremo a extremo (objetivo < 1,5 s).

**Teleprompter** (tarjeta "Teleprompter" o tecla **T**): elige un guion de `/api/scripts` y el
HUD lo va avanzando según la voz, con el micro transmitiendo sin parar y transcripción parcial
(ver `docs/protocolo.md`). **Espacio** pausa, **← / →** mueven una frase, **↑** vuelve a la
lista y **Esc** sale. Para probarlo sin hablar: "Audio como micro" reproduce un archivo de audio
en tiempo real como si fuera el micrófono (por ejemplo, un guion leído con
`say -v Mónica -r 160 -f guion.txt -o guion.wav --file-format=WAVE --data-format=LEI16@16000`),
y "simular parcial" aplica un texto como si lo hubiera transcrito el servidor. El seguimiento
del simulador es un port a JS de `ReadingTracker` de `:core`, con los mismos parámetros.

## Teleprompter

Guiones de ejemplo en `scripts/` (un procedimiento técnico y una presentación corta). Para
añadir uno, copia un `.md` o `.txt` a `YGLASS_SCRIPTS_DIR`: se lee en cada petición. Con
Whisper conviene `YGLASS_STT=faster-whisper` y `base` en CPU: cada parcial de 4 s tarda
~0,4–0,5 s con la máquina tranquila (`tools/bench_partial.py`).

## Tests

```bash
uv run pytest
```

## Herramientas de medida

| Script | Qué mide |
|---|---|
| `tools/bench_stt.py` | WER y latencia de Whisper con frases cortas generadas con `say` (voces es_ES y es_MX), por modelo y con/sin `initial_prompt`. No descarga modelos salvo con `--allow-download`. |
| `tools/bench_partial.py` | Latencia de los parciales del teleprompter (guiones leídos con `say`, ventana e intervalo como el servidor) y, con `--fixtures`, los datos de prueba de `ReadingTracker` en `glass/core`. |
| `tools/bench_vlm.py` | Latencia extremo a extremo de un servidor arrancado (`ask` + imagen): mediana, p90 y qué modelo respondió. Cada pregunta es una petición al VLM. |

## Estructura

| Archivo | Qué hace |
|---|---|
| `yglass_server/app.py` | FastAPI: `/ws`, `/health`, simulador en `/` |
| `yglass_server/session.py` | Estado por gafa y pipeline audio → STT → VLM → HUD |
| `yglass_server/stt.py` | Backends de voz a texto |
| `yglass_server/vlm.py` | Backends de visión/lenguaje + prompt del sistema |
| `yglass_server/teleprompter.py` | Guiones del teleprompter: `/api/scripts` |
| `yglass_server/hud.py` | Limpieza de markdown y corte a N líneas |
| `yglass_server/static/sim.html` | Simulador web de las gafas |
