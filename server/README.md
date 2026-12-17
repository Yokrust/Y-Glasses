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
| `YGLASS_INVENTORY_DB` | `server/data/inventory.db` | Archivo SQLite (se crea con la tabla al primer uso; `data/` está en `.gitignore`) |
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
