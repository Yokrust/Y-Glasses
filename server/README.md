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

Sin configuración usa backends **mock** (sin modelos), útil para probar el flujo. `.python-version`
fija Python 3.13 (sin él, en un checkout nuevo uv podía elegir 3.12). Ojo: `uv sync` desinstala
los extras que no se le pasan; con Whisper y MQTT, `uv sync --extra whisper --extra mqtt`.

`data/` (inventario SQLite) y `scripts/` (guiones) cuelgan de `YGLASS_HOME` o, sin ella, del
directorio de trabajo: arrancado desde `server/` son `server/data` y `server/scripts`, como siempre.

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
| `YGLASS_HOME` | directorio de trabajo | carpeta de la que cuelgan `data/` y `scripts/` (en Docker, `/app`) |
| `YGLASS_SCRIPTS_DIR` | `$YGLASS_HOME/scripts` | guiones `.md` / `.txt` del teleprompter (desde `server/`: `server/scripts/`) |
| `YGLASS_HOST` / `YGLASS_PORT` | `127.0.0.1` / `8000` | |
| `YGLASS_LOG_LEVEL` | `INFO` | `DEBUG`, `INFO`, `WARNING`, `ERROR`. `DEBUG` solo afecta a los mensajes del servidor: las bibliotecas (httpx, uvicorn…) se quedan en `INFO` |
| `YGLASS_LOG_PARTIALS` | — | `1` = cada parcial del teleprompter en `INFO` con su `stt_ms` (si no, en `DEBUG`). El resumen por escucha sale siempre |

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

## HUD de telemetría (MQTT)

Un "HUD pasivo": alertas de alta prioridad, estado de scripts remotos y métricas que llegan por
MQTT y se ven en las gafas sin preguntar nada. Las gafas no hablan MQTT: el servidor se suscribe
y reenvía cada mensaje, ya normalizado, por el WebSocket de siempre (`telemetry`,
`telemetry_snapshot`, `telemetry_ack`; ver `docs/protocolo.md`). Código:
`yglass_server/telemetry.py`. **Sin `YGLASS_MQTT_URL` todo queda desactivado** y el servidor
funciona igual que siempre.

```bash
uv sync --extra mqtt                     # aiomqtt + PyYAML
YGLASS_MQTT_URL=mqtt://localhost:1883 \
YGLASS_MQTT_RULES=telemetry_rules.example.yaml uv run yglass-server
```

| Variable | Por defecto | Qué hace |
|---|---|---|
| `YGLASS_MQTT_URL` | — | `mqtt://[usuario[:contraseña]@]host[:1883]` o `mqtts://…[:8883]` (TLS). Sin ella, no hay telemetría. |
| `YGLASS_MQTT_TOPICS` | `yglass/#` | Tópicos separados por comas (comodines `+` y `#`). |
| `YGLASS_MQTT_RULES` | — | Reglas por tópico, en YAML o JSON (ver abajo). Un archivo con errores impide arrancar (con el motivo). |
| `YGLASS_MQTT_INTERVAL_S` | `5` | Como mucho un evento por tópico cada tanto; se envía el último. |
| `YGLASS_MQTT_USERNAME` / `YGLASS_MQTT_PASSWORD` | — | Pisan los de la URL (para no escribir la contraseña en ella). |
| `YGLASS_MQTT_CA_FILE` | — | CA propia (`.pem`) para un broker con certificado autofirmado; implica TLS. |
| `YGLASS_TELEMETRY_HISTORY` | `50` | Eventos guardados para el snapshot de cada conexión nueva. |

Si el broker no está o se cae, el servidor reintenta con backoff exponencial (1 s, 2 s, 4 s…
hasta 60 s) sin afectar al resto. `GET /health` incluye entonces `telemetry` con el broker,
si está conectado, el último error y contadores (recibidos, enviados, agrupados, clientes).

**Qué se acepta en cada mensaje MQTT:**

- JSON con `level` (`info` · `warn` · `alert`; también `warning`, `error`, `critical`…),
  `title`, `text` (o `message` / `msg` / `status`), `value`, `unit` y `ts` (s o ms);
- un número (`42.5`) → `value`; el texto será `42,5` (o lo que diga la regla);
- texto plano → `text`, nivel `info`. Un mensaje vacío (borrar un retained) se ignora.

**Reglas** (`telemetry_rules.example.yaml`; gana la primera cuyo `topic` case):

```yaml
rules:
  - topic: "yglass/alertas/#"          # todo lo de alertas/ es alerta
    level: alert
  - topic: "yglass/metricas/cpu"       # umbrales sobre el valor numérico
    title: "CPU"
    text: "{value:.0f} %"
    warn_above: 80
    alert_above: 95
  - topic: "yglass/scripts/+"
    min_interval_s: 2                  # límite propio de este tópico
  - topic: "yglass/debug/#"
    drop: true                         # no llega a las gafas
```

`level` fija el nivel (pisa el del mensaje); los umbrales (`warn_above`, `alert_above`,
`warn_below`, `alert_below`), si el mensaje trae un valor numérico, deciden el nivel por encima
de todo. `title` y `text` son plantillas con `{topic}`, `{last}` (último nivel del tópico),
`{value}`, `{unit}` y `{text}`.

**Demo.** Con Mosquitto (`brew install mosquitto`; mejor en primer plano que como servicio):

```bash
mosquitto -p 1883                                   # otra terminal
uv run python tools/mqtt_demo.py                    # CPU, disco, backup y alertas
uv run python tools/mqtt_demo.py --alert "nginx caído" --text "web-2 no responde"
```

En las gafas, una **alerta** aparece como aviso superpuesto en cualquier modo (sin tapar una
pregunta o respuesta en curso: espera) y se anuncia por voz; **tap** la reconoce. `info` y
`warn` van al **panel de telemetría**: mantener pulsado el touchpad (o tecla **M**) lo abre,
adelante / atrás lo recorren y abajo lo cierra (ver `glass/README.md`).

![Alerta superpuesta en el HUD](../glass/docs/screenshots/telemetria-alerta.png)

## Tests

```bash
uv run pytest
```

## Herramientas de medida

| Script | Qué mide |
|---|---|
| `tools/bench_stt.py` | WER y latencia de Whisper con frases cortas generadas con `say` (voces es_ES y es_MX), por modelo y con/sin `initial_prompt`. No descarga modelos salvo con `--allow-download`. |
| `tools/bench_partial.py` | Latencia de los parciales del teleprompter (guiones leídos con `say`, ventana e intervalo como el servidor) y, con `--fixtures`, los datos de prueba de `ReadingTracker` en `glass/core`. |
| `tools/mqtt_demo.py` | No mide: publica métricas, estado de un script y alertas de ejemplo por MQTT (demo del HUD de telemetría). |
| `tools/bench_vlm.py` | Latencia extremo a extremo de un servidor arrancado (`ask` + imagen): mediana, p90 y qué modelo respondió. Cada pregunta es una petición al VLM. |

## Logs para medir

Para las pruebas en hardware ([`docs/plan-pruebas-hardware.md`](../docs/plan-pruebas-hardware.md))
el servidor registra en `INFO` una línea por evento de cada conexión `[sesión]`. Los datos van al
final como `clave=valor` separados por espacios (los textos, entre comillas con `repr`), y **los
campos que no aplican no se escriben**. Líneas reales, sin la hora del principio
(`2026-12-17 17:12:17,776 `): Whisper `base` en CPU, VLM mock, `YGLASS_LOG_PARTIALS=1`, voz
sintetizada con `say` más 700 ms de silencio; la pregunta por voz con foto, una por texto, una
sin audio, una solo con silencio y un dictado con parciales:

```
INFO yglass_server.session: [5c29aa6d] listen_start mode='ask' partial=false sample_rate=16000
INFO yglass_server.session: [5c29aa6d] listen_end mode='ask' audio_ms=2983
INFO yglass_server.session: [5c29aa6d] 'Oye. ¿Cuántas tuercas quedan?' → 301 ms · mock · memoria=0 {'stt_ms': 300, 'vlm_first_token_ms': 0, 'vlm_ms': 1, 'total_ms': 301} used_image=true frame_bytes=48004 frame_age_ms=303 audio_ms=2983 speech_end_ms=2304 trailing_silence_ms=679
INFO yglass_server.session: [5c29aa6d] '¿Qué ves?' → 0 ms · mock · memoria=1 {'vlm_first_token_ms': 0, 'vlm_ms': 0, 'total_ms': 0} used_image=true frame_bytes=48004 frame_age_ms=303
INFO yglass_server.session: [5c29aa6d] listen_start mode='ask' partial=false sample_rate=16000
INFO yglass_server.session: [5c29aa6d] listen_end mode='ask' audio_ms=0
INFO yglass_server.session: [5c29aa6d] empty_transcript audio_ms=0 stt_ms=0
INFO yglass_server.session: [5c29aa6d] listen_start mode='ask' partial=false sample_rate=16000
INFO yglass_server.session: [5c29aa6d] listen_end mode='ask' audio_ms=1400
INFO yglass_server.session: [5c29aa6d] empty_transcript audio_ms=1400 stt_ms=3 speech=false
INFO yglass_server.session: [5c29aa6d] listen_start mode='dictation' partial=true sample_rate=16000
INFO yglass_server.session: [5c29aa6d] parcial seq=1 stt_ms=264 audio_ms=800 window_ms=800 text='Oh yeah.'
INFO yglass_server.session: [5c29aa6d] parcial seq=2 stt_ms=286 audio_ms=1600 window_ms=1600 text='Oye. Cuentas de...'
INFO yglass_server.session: [5c29aa6d] parcial seq=3 stt_ms=301 audio_ms=2400 window_ms=2400 text='Oye. ¿Cuántas tuercas quedan?'
(… 6 parciales más …)
INFO yglass_server.session: [5c29aa6d] listen_end mode='dictation' audio_ms=8951
INFO yglass_server.session: [5c29aa6d] parciales n=10 sent=9 stt_ms_p50=315 stt_ms_p90=338 stt_ms_max=344 audio_ms=8951 interval_ms=800 window_ms=4000 end='listen_end'
INFO yglass_server.session: [5c29aa6d] dictado (409 ms): 'Oye. ¿Cuántas tuercas quedan? Oye. ¿Cuántas tuercas quedan? Oye. ¿Cuántas tuercas quedan?' audio_ms=8951 speech_end_ms=8256 trailing_silence_ms=695
```

| Línea | Campos |
|---|---|
| respuesta (`'texto' → N ms · modelo · memoria=N {timings}`) | La parte hasta `{timings}` no cambia: la leen `glass/tools/glass-bench-latency.sh` y `glass-report.sh`. Después: `used_image`; `frame_bytes` y `frame_age_ms` de la última foto si hay alguna (también si era demasiado vieja y no se usó); `audio_ms` en las preguntas por voz; `speech_end_ms` y `trailing_silence_ms` con faster-whisper. |
| `listen_start` | `mode`, `partial`, `sample_rate`. |
| `listen_end` | `mode`, `audio_ms` (audio recibido desde `listen_start`) y `truncated=true` si pasó de 30 s. |
| `empty_transcript` | Whisper no entendió nada: `audio_ms`, `stt_ms` y `speech=false` si el VAD no oyó voz (las gafas enviaron silencio). |
| `dictado (N ms): 'texto'` | Modo dictado; mismos campos de audio y VAD que la respuesta. |
| `parcial` | Cada `transcript_partial` enviado: `seq`, `stt_ms`, `audio_ms`, `window_ms`, `text`. En `DEBUG`, o en `INFO` con `YGLASS_LOG_PARTIALS=1`. |
| `parciales` | Resumen al acabar cada escucha con parciales: `n` (transcripciones), `sent` (enviadas: cambió el texto), `stt_ms_p50`/`p90`/`max`, `audio_ms`, `interval_ms`, `window_ms` y `end` (`listen_end` o `cancel`). |
| `fallo en el pipeline: Excepción` | `ERROR` con la traza; `stage` (`stt` o `vlm`), `text`, `audio_ms`, datos de la foto, `elapsed_ms` y los tiempos que hubiera. El dictado: `fallo en el dictado`. |

**Fin de voz (T06).** `speech_end_ms` es el final de la última voz según el VAD Silero de
faster-whisper (sin el relleno de 400 ms que usa al transcribir; resolución 32 ms) y
`trailing_silence_ms = audio − speech_end_ms` es el silencio que esperó el detector de las gafas
antes de mandar `listen_end`. Con voz sintetizada y 700 ms de silencio añadido mide 679–705 ms;
con ruido de −40 dBFS, ~60 ms menos. No incluye la red ni lo que tarda el servidor en contestar.
El VAD corre en paralelo con Whisper (~5 ms) y no retrasa la respuesta. Con `YGLASS_STT=mock` no
hay VAD y estos campos no salen.

**Leerlos.** `glass/tools/glass-report.sh -l LOG` resume todo (incluida una tabla con
`trailing_silence_ms`, `audio_ms`, la foto y los parciales). A mano: `grep -oE
'trailing_silence_ms=[0-9]+' LOG`.

**Dónde está el log.** El servidor escribe en stderr y no tiene log a archivo propio:

- a mano, `uv run yglass-server 2>&1 | tee ~/yglass-server.log` (es el que piden los scripts);
- como servicio en macOS, `~/Library/Logs/yglasses/server.log`, que ya rota `deploy/macos/run.sh`
  (ver [Logs](#logs)). Úsalo directamente con `glass-report.sh -l`; no hace falta otra rotación;
- con systemd, `journalctl -u yglasses --since today -o cat > server.log`: con `-o cat` las
  líneas quedan como en la terminal (la hora la escribe el propio servidor);
- con Docker, `docker compose logs --no-color --no-log-prefix server > server.log`.

`YGLASS_LOG_FILE` no es del servidor: es la variable con la que el LaunchAgent le dice a `run.sh`
qué archivo rotar (launchd escribe en él la salida del proceso).

## Estructura

| Archivo | Qué hace |
|---|---|
| `yglass_server/app.py` | FastAPI: `/ws`, `/health`, simulador en `/` |
| `yglass_server/session.py` | Estado por gafa y pipeline audio → STT → VLM → HUD |
| `yglass_server/stt.py` | Backends de voz a texto |
| `yglass_server/vlm.py` | Backends de visión/lenguaje + prompt del sistema |
| `yglass_server/teleprompter.py` | Guiones del teleprompter: `/api/scripts` |
| `yglass_server/telemetry.py` | HUD de telemetría: puente MQTT, reglas, límite por tópico, snapshot y acks |
| `yglass_server/hud.py` | Limpieza de markdown y corte a N líneas |
| `yglass_server/logfmt.py` | `YGLASS_LOG_LEVEL` y formato `clave=valor` de las líneas para medir |
| `yglass_server/paths.py` | Rutas por defecto de `data/` y `scripts/` (`YGLASS_HOME` o directorio de trabajo) |
| `yglass_server/static/sim.html` | Simulador web de las gafas |

## Inventario (escaneo de productos)

Las gafas, en el modo escaneo (tap con dos dedos), consultan el inventario al leer un código de
producto: EAN/UPC, o un QR / Data Matrix / Code 128 con un texto corto que no sea una URL ni
una configuración de Y-Glasses. Muestran una ficha con el nombre, la referencia, la
**ubicación en grande** y el stock (ámbar si está bajo el mínimo, rojo si está agotado) y
permiten ajustar el stock de uno en uno. Código: `yglass_server/inventory.py`.

![Ficha del inventario en el HUD](../glass/docs/screenshots/inventario-retirar.png)

### API REST

La URL se deriva de la del WebSocket: `ws://host:8000/ws` → `http://host:8000/api/inventory`
(`wss` → `https`). Mismo token que el WebSocket: `?token=` o `Authorization: Bearer <token>`
(las gafas usan la cabecera); sin `YGLASS_TOKEN`, abierta.

| Método y ruta | Respuesta |
|---|---|
| `GET /api/inventory/{código}` | Ficha, o 404 `{"detail": "No está en el inventario"}` |
| `POST /api/inventory/{código}/adjust` con `{"delta": -1}` | Ficha actualizada. 404 si no existe; 409 `{"detail": "Stock insuficiente: hay 0 y se piden 1", "stock": 0}` si quedaría negativo; 422 si `delta` es 0, no es entero o pasa de ±100000 |
| `GET /api/inventory?q=texto&limit=20` | `{"items": [ficha, …]}`: busca en código, nombre, referencia y ubicación (sin `q`, los primeros por código) |

Ficha: `codigo`, `nombre`, `referencia`, `ubicacion`, `stock`, `stock_minimo`, `notas`,
`actualizado` (ISO 8601 UTC) y `bajo_minimo` (`stock < stock_minimo`). Los códigos de texto
pueden llevar `/` (codificado como `%2F`). Un UPC-A de 12 dígitos encuentra también el EAN-13
equivalente (`0` + UPC) y al revés. El ajuste es atómico: dos gafas retirando a la vez nunca
dejan el stock en negativo.

```bash
curl http://127.0.0.1:8000/api/inventory/2020000000020
curl -X POST http://127.0.0.1:8000/api/inventory/2020000000020/adjust \
     -H 'Content-Type: application/json' -d '{"delta": -1}'
curl 'http://127.0.0.1:8000/api/inventory?q=rodamiento'
```

### Base de datos

| Variable | Por defecto | Qué hace |
|---|---|---|
| `YGLASS_INVENTORY_DB` | `$YGLASS_HOME/data/inventory.db` (desde `server/`: `server/data/inventory.db`) | Archivo SQLite (se crea con la tabla al primer uso; `data/` está en `.gitignore`) |
| `YGLASS_DATABASE_URL` | — | Si se define, PostgreSQL en lugar de SQLite: `postgresql://usuario:clave@host:5432/planta`. Necesita `uv sync --extra postgres` (psycopg 3) |

La base de datos se abre en la primera petición; si no se puede (PostgreSQL caído, sin
psycopg), la API responde 503 con el motivo y el resto del servidor sigue funcionando.
La tabla `inventory` se crea si no existe:

```sql
CREATE TABLE inventory (
    codigo TEXT PRIMARY KEY, nombre TEXT NOT NULL, referencia TEXT NOT NULL DEFAULT '',
    ubicacion TEXT NOT NULL DEFAULT '', stock INTEGER NOT NULL DEFAULT 0 CHECK (stock >= 0),
    stock_minimo INTEGER NOT NULL DEFAULT 0 CHECK (stock_minimo >= 0),
    notas TEXT NOT NULL DEFAULT '', actualizado TEXT NOT NULL
);
```

Para leer un inventario que ya existe en PostgreSQL con otras columnas, lo más sencillo es una
base propia de Y-Glasses con una vista llamada `inventory` que renombre las columnas (las
lecturas funcionan con cualquier vista; para ajustar el stock la vista tiene que ser
actualizable o llevar un `INSTEAD OF UPDATE`). `actualizado` puede ser `timestamptz`.

### Cargar datos

```bash
uv run python tools/inventory_seed.py                    # 20 productos de ejemplo → data/inventory.db
uv run python tools/inventory_seed.py mis_productos.csv  # tu CSV (añade o actualiza por código)
uv run python tools/inventory_seed.py mis.csv --replace  # borra antes todo el inventario
uv run python tools/inventory_seed.py --db /ruta/otra.db
YGLASS_DATABASE_URL=postgresql://yglass:clave@localhost/planta \
    uv run --extra postgres python tools/inventory_seed.py mis.csv
```

CSV en UTF-8 con cabecera, separado por `,` o `;` (el de Excel en español): `codigo` y
`nombre` obligatorias; `referencia`, `ubicacion`, `stock`, `stock_minimo` y `notas`
opcionales. Avisa (sin pararse) de los EAN/UPC con el dígito de control mal. Ojo: volver a
cargar un CSV pisa el stock con el del CSV.

Los datos de ejemplo (`tools/inventory_sample.csv`: tornillería, rodamientos, filtros y cables)
usan EAN-13 con prefijo **20–29**, el rango GS1 reservado para uso interno, así que no
coinciden con productos reales. Casos útiles para probar:

| Código | Producto | Caso |
|---|---|---|
| `2010000000014` | Tornillo DIN 933 M8×30 | stock normal (240, mín. 100) |
| `2020000000020` | Rodamiento 6205-2RS | bajo el mínimo (7, mín. 10) |
| `2010000000052` | Tornillo autorroscante 4,2×19 | agotado (0) |
| `YG-KIT-0001` | Kit bomba P-101 | código de texto (QR / Data Matrix) |
| `2990000000019` | — | no está en el inventario |

### En las gafas

Al leer un código de producto: "Buscando…" y después la ficha; el TTS dice el nombre y la
ubicación ("Rodamiento rígido de bolas 6205-2RS. Ubicación B 02 2."). Si no existe, "No está
en el inventario"; sin conexión, "Sin conexión con el servidor" y **tap para reintentar**.

Ajustar el stock pide dos pasos, para que un roce del touchpad no cambie nada:

1. **Deslizar adelante** (→ en el emulador) selecciona **Retirar 1**; **deslizar atrás** (←),
   **Añadir 1**. La opción elegida se resalta en ámbar. No se envía nada todavía.
2. **Tap** confirma (`POST adjust`): aviso "Retirado 1 · quedan 6" y la voz dice "Quedan 6".
   **Deslizar abajo** quita la selección; la selección caduca sola a los 8 s.

Sin selección, el tap escanea otro código y deslizar abajo sale del modo escaneo, como siempre.
Con stock 0 no se puede seleccionar "Retirar 1". Si otro operario ha vaciado el stock mientras
tanto, el servidor responde 409 y la ficha se actualiza con el stock real.

Prueba en el emulador sin códigos reales (solo en compilaciones debug):

```bash
adb shell "am start -n dev.yglasses/.MainActivity --es scan_test_payload 2020000000020 --es scan_test_format EAN_13"
adb shell "am start -n dev.yglasses/.MainActivity --es scan_test_payload YG-KIT-0001 --es scan_test_format DATA_MATRIX"
```

En el simulador web (`/`), la tarjeta **Inventario** consulta un código, busca por texto y
ajusta el stock, con el token del campo de la tarjeta Servidor.

## Ejecutar como servicio

Para que el servidor arranque solo y se reinicie si se cae, sin dejar una terminal abierta.
Hay tres variantes: **macOS** (LaunchAgent de launchd), **Linux con systemd** y **Docker**. En
todas, por defecto solo escucha en `127.0.0.1`; abrirlo a la red local es un paso explícito (ver
[Exponerlo a la red local](#exponerlo-a-la-red-local-con-seguridad)).

| Archivo | Para qué |
|---|---|
| `deploy/macos/dev.yglasses.server.plist` | Plantilla del LaunchAgent (la rellena `install.sh`) |
| `deploy/macos/install.sh` · `uninstall.sh` · `status.sh` | Instalar, quitar y ver el estado en macOS |
| `deploy/macos/run.sh` | Envoltorio que lanza launchd: rota el log y ejecuta `uv run yglass-server` |
| `deploy/linux/yglasses.service` | Unidad systemd de ejemplo (sin Docker) |
| `Dockerfile` · `.dockerignore` · `docker-compose.yml` | Imagen y despliegue con Docker |

### macOS (launchd)

Instálalo desde el checkout principal (no desde un worktree que se vaya a borrar) y con
`.env` ya configurado:

```bash
cd server
deploy/macos/install.sh --dry-run     # muestra el plist y los comandos, sin cambiar nada
deploy/macos/install.sh               # instala y arranca (solo 127.0.0.1)
deploy/macos/status.sh                # estado, últimas líneas del log y /health
```

`install.sh`:

- Genera `~/Library/LaunchAgents/dev.yglasses.server.plist` con las rutas reales de `uv` y de
  `server/` y lo valida con `plutil -lint`.
- Ejecuta `uv sync` con los extras que hagan falta: añade `whisper` si `.env` tiene
  `YGLASS_STT=faster-whisper` y `postgres` si tiene `YGLASS_DATABASE_URL`. Se pueden forzar
  con `--extra whisper`.
- Lo carga con `launchctl bootstrap` + `kickstart` y espera a que `/health` responda (con
  Whisper, el primer arranque puede tardar porque descarga el modelo).

Volver a ejecutarlo reinstala el servicio con las opciones nuevas. Otras opciones: `--port N`
(por defecto `YGLASS_PORT` de `.env`, o 8000), `--uv RUTA`, `--no-wait`, `--output ARCHIVO`
(solo genera el plist) y `--help`.

Cómo se comporta el servicio:

- **Arranca al iniciar sesión** (`RunAtLoad`). Es un agente de usuario: sin sesión iniciada en
  el Mac no corre.
- **Se reinicia si se cae** (`KeepAlive`), como mucho una vez cada 15 s (`ThrottleInterval`).
  Si falla en bucle (por ejemplo, el puerto está ocupado), el motivo está en el log.
- Su **directorio de trabajo es `server/`**, así que lee `server/.env` como al arrancarlo a mano.
- `YGLASS_HOST` y `YGLASS_PORT` van en el plist y **pisan lo que diga `.env`**: sin `--lan`
  escucha en `127.0.0.1` aunque `.env` diga `0.0.0.0`.
- Al arrancar ejecuta `uv run`, que instala las dependencias nuevas si `uv.lock` ha cambiado.

Para parar o arrancar el servicio sin desinstalarlo (volverá a arrancar en el próximo inicio
de sesión):

```bash
launchctl bootout gui/$(id -u)/dev.yglasses.server                                    # parar
launchctl bootstrap gui/$(id -u) ~/Library/LaunchAgents/dev.yglasses.server.plist     # arrancar
launchctl kickstart -k gui/$(id -u)/dev.yglasses.server                               # reiniciar
```

Con `KeepAlive`, matar el proceso (`kill`, Monitor de Actividad) no basta: launchd lo vuelve a
lanzar. Para pararlo hay que usar `bootout`.

### Linux con systemd

`deploy/linux/yglasses.service` es un ejemplo para un servidor Linux sin Docker. Supone:

- el repo en `/opt/y-glasses`;
- un usuario de sistema `yglasses`;
- el entorno creado de antemano con `uv sync`.

El servicio arranca directamente `.venv/bin/yglass-server`, sin uv, así que no necesita red ni
escribir en el venv. Los pasos completos están en la cabecera del archivo; en resumen:

```bash
sudo useradd --system --home-dir /opt/y-glasses --shell /usr/sbin/nologin yglasses
sudo git clone <repo> /opt/y-glasses && sudo chown -R yglasses: /opt/y-glasses
sudo -u yglasses -H sh -c 'cd /opt/y-glasses/server && uv sync --locked --no-dev --extra whisper'
sudo -u yglasses cp /opt/y-glasses/server/.env.example /opt/y-glasses/server/.env   # edítalo
sudo chmod 600 /opt/y-glasses/server/.env
sudo -u yglasses mkdir -p /opt/y-glasses/server/data
sudo cp /opt/y-glasses/server/deploy/linux/yglasses.service /etc/systemd/system/
sudo systemctl daemon-reload && sudo systemctl enable --now yglasses
systemctl status yglasses
```

Detalles de la unidad:

- `Restart=on-failure`, con un máximo de 5 reinicios en 2 minutos.
- Endurecimiento con `ProtectSystem=strict`: solo puede escribir en `server/data/` y en
  `/var/cache/yglasses` (modelos de Whisper, `HF_HOME`).
- `YGLASS_HOST=127.0.0.1` en la unidad pisa lo que diga `.env`.
- En Linux no existe `YGLASS_WHISPER_DEVICE=mps`: usa `auto`, `cpu` o `cuda`. Con `cuda`, quita
  `PrivateDevices=yes`.

### Docker

```bash
cd server
cp -n .env.example .env && chmod 600 .env    # y edítalo
mkdir -p data
docker compose up -d --build                 # imagen básica, publicada solo en 127.0.0.1:8000
docker compose ps                            # el estado incluye el HEALTHCHECK (healthy)
```

- **Imagen** (`Dockerfile`):
  - multietapa, con uv y Python 3.13 slim;
  - el paquete se instala desde `uv.lock` (`--locked`);
  - la imagen final no lleva uv ni el código fuente, solo el venv, y corre como el usuario
    sin privilegios `app` (UID 10001);
  - el `HEALTHCHECK` pide `/health`;
  - `YGLASS_HOME=/app`: el inventario va en `/app/data` (el volumen) y los guiones en
    `/app/scripts`, sin fijar cada ruta a mano.
- **Extras**: `YGLASS_EXTRAS=whisper docker compose up -d --build` (o
  `docker build --build-arg EXTRAS=whisper .`). Varios extras van separados por espacios:
  `"whisper postgres"`.
- **Variables de Compose**: `docker-compose.yml` usa `env_file: .env`. Además fija
  `YGLASS_HOST=0.0.0.0` y `YGLASS_PORT=8000` dentro del contenedor y cambia
  `YGLASS_WHISPER_DEVICE` a `auto`, porque el `mps` de `.env` del Mac no existe en Linux.
- **Volúmenes**:
  - `./data` → `/app/data` (inventario SQLite);
  - `./scripts` → `/app/scripts` (guiones, solo lectura);
  - el volumen `models` → `/cache/huggingface` (modelos de Whisper; se descargan la primera
    vez y sobreviven a las reconstrucciones).
- **Permisos en Linux**: el contenedor escribe en `./data` como UID 10001. En Linux hay que
  darle la carpeta con `sudo chown 10001:10001 data`. Si no, la API del inventario responde
  503. Docker Desktop en Mac no lo necesita.
- **TLS**: si `.env` tiene `YGLASS_SSL_CERTFILE`/`KEYFILE` con rutas relativas
  (`certs/yglass-cert.pem`), descomenta el volumen `./certs:/app/certs:ro`. Sin él, el servidor
  no arranca.
- **PostgreSQL**: `docker compose --profile postgres up -d --build` levanta además un
  `postgres:17`, sin publicar el puerto 5432. Hay que poner en `.env`:

  ```bash
  POSTGRES_PASSWORD=<contraseña>
  YGLASS_DATABASE_URL=postgresql://yglasses:<contraseña>@postgres:5432/planta
  YGLASS_EXTRAS=postgres   # o "whisper postgres"
  ```

- `restart: unless-stopped`: Docker lo vuelve a arrancar si se cae y al reiniciar la máquina,
  salvo que lo hayas parado con `docker compose stop`.

**Tamaño de la imagen.** Es una estimación hecha con las ruedas Linux de `uv.lock` (dic. 2026):

| Variante | Dependencias | Imagen aprox. |
|---|---|---|
| básica (`EXTRAS=""`) | ~110 MB | ~230 MB |
| `whisper`, amd64 | ~430 MB | ~550 MB |
| `whisper`, arm64 | ~290 MB | ~410 MB |

- Las cifras de la imagen suman a las dependencias unos 120 MB de `python:3.13-slim`.
- Lo que más pesa de `whisper`: PyAV con FFmpeg (~110 MB), CTranslate2 (~85 MB) y ONNX
  Runtime (~80 MB).
- Los modelos van aparte, en el volumen: `tiny` ~75 MB, `small` ~480 MB, `large-v3` ~3 GB.
- El workflow `server-docker` construye las dos variantes y apunta el tamaño exacto en el
  resumen de la ejecución.

Sin Compose:

```bash
docker run -d --name yglasses --restart unless-stopped --env-file .env \
  -p 127.0.0.1:8000:8000 -v "$PWD/data:/app/data" -v yglasses-models:/cache/huggingface \
  yglass-server:local
```

Sin Compose nadie pisa `.env`, así que no debe tener `YGLASS_HOST`, `YGLASS_PORT` ni
`YGLASS_WHISPER_DEVICE=mps`: dentro del contenedor tiene que escuchar en `0.0.0.0:8000`.

### Logs

| Variante | Dónde | Cómo verlos |
|---|---|---|
| macOS | `~/Library/Logs/yglasses/server.log` (y `.1`–`.3`) | `deploy/macos/status.sh -f`, `tail -f ~/Library/Logs/yglasses/server.log` o la app Consola |
| systemd | journal | `journalctl -u yglasses -f` (`-b` desde el último arranque) |
| Docker | json-file, 3 × 10 MB | `docker compose logs -f server` |

En macOS, `run.sh` rota el log:

- cuando pasa de 10 MiB, lo copia a `server.log.1` y vacía el original;
- guarda 3 copias;
- lo comprueba al arrancar y cada minuto.

La carpeta tiene permisos 700 porque el log puede incluir lo que se pregunta y se responde.

### Actualizar tras un `git pull`

| Variante | Comandos |
|---|---|
| macOS | `git pull && launchctl kickstart -k gui/$(id -u)/dev.yglasses.server` (`uv run` instala las dependencias nuevas al arrancar). Si cambian `deploy/macos/` o las opciones (puerto, `--lan`, extras), vuelve a ejecutar `deploy/macos/install.sh` con las mismas opciones. |
| systemd | `sudo -u yglasses git -C /opt/y-glasses pull`, después `sudo -u yglasses -H sh -c 'cd /opt/y-glasses/server && uv sync --locked --no-dev --extra whisper'` y `sudo systemctl restart yglasses`. Si cambió la unidad: cópiala otra vez y `sudo systemctl daemon-reload`. |
| Docker | `git pull && docker compose up -d --build` (y `docker image prune` de vez en cuando) |

### Revertir todo

**macOS:**

```bash
deploy/macos/uninstall.sh --purge-logs
```

Para el servicio, borra el plist y los logs. No toca `.env`, `data/` ni `.venv`. Si añadiste
una regla al firewall, quítala con `sudo /usr/libexec/ApplicationFirewall/socketfilterfw --remove <python>`.

**systemd:**

```bash
sudo systemctl disable --now yglasses
sudo rm /etc/systemd/system/yglasses.service && sudo systemctl daemon-reload
sudo rm -rf /var/cache/yglasses      # opcional: modelos descargados
sudo userdel yglasses                # opcional
```

**Docker:**

```bash
docker compose down                  # para y borra los contenedores
docker compose down -v               # además borra los volúmenes: modelos y PostgreSQL (./data se queda)
docker image rm yglass-server:local
```

### Exponerlo a la red local con seguridad

Las gafas necesitan llegar al servidor por la wifi. Antes de abrirlo:

1. **Token obligatorio.**

   ```bash
   echo "YGLASS_TOKEN=$(openssl rand -hex 16)" >> .env
   chmod 600 .env
   ```

   Con token, `/ws`, `/api/scripts` y `/api/inventory` lo exigen. `/health` y el simulador
   (`/`) no lo piden; `/health` dice la versión y los backends.
2. **TLS** ([HTTPS y `wss://`](#https-y-wss-tls-opcional)): sin él, el token y el audio viajan
   en claro por la wifi.
3. **Abrir el puerto de forma explícita**, según la variante:
   - **macOS**: `deploy/macos/install.sh --lan`. Se niega si `.env` no tiene `YGLASS_TOKEN` y
     avisa si no hay TLS.
   - **systemd**: `Environment=YGLASS_HOST=0.0.0.0` en la unidad.
   - **Docker**: `YGLASS_PUBLISH_ADDR=<IP-del-servidor-en-la-LAN>` (o `0.0.0.0`) en `.env` y
     `docker compose up -d`.
4. **Firewall.**
   - **macOS**: activa el firewall en Ajustes del Sistema → Red → Cortafuegos. Un LaunchAgent no
     puede mostrar el aviso de "¿Permitir conexiones entrantes?", así que hay que autorizar a
     mano el Python del entorno:

     ```bash
     PY=$(readlink -f .venv/bin/python)
     sudo /usr/libexec/ApplicationFirewall/socketfilterfw --add "$PY"
     sudo /usr/libexec/ApplicationFirewall/socketfilterfw --unblockapp "$PY"
     /usr/libexec/ApplicationFirewall/socketfilterfw --getglobalstate
     ```

     Si `uv` cambia de versión de Python, la ruta cambia y hay que repetirlo. No actives
     "Bloquear todas las conexiones entrantes". El modo invisible (*stealth*) es compatible.
   - **Linux**: limita el puerto a tu subred, por ejemplo con
     `sudo ufw allow from 192.168.1.0/24 to any port 8000 proto tcp`. **Ojo con Docker**: los
     puertos publicados se saltan las reglas de `ufw`/`firewalld`, así que para restringir usa
     `YGLASS_PUBLISH_ADDR` con la IP de la interfaz de la LAN.
5. **Solo en redes de confianza.** Nada de redirigir el puerto en el router ni de abrirlo en
   redes de invitados. Si el token se filtra, cámbialo en `.env`, reinicia el servicio y
   actualiza la URL en las gafas.
6. Si el servidor tiene que **conectarse** a otra máquina de la LAN (Ollama o PostgreSQL
   remotos) y macOS lo bloquea, revisa Ajustes del Sistema → Privacidad y seguridad → Red local.
