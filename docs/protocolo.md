# Protocolo WebSocket gafas ↔ servidor (v1)

Un único WebSocket por gafa: `ws://<servidor>:8000/ws?token=<TOKEN>`
(`token` solo si el servidor tiene `YGLASS_TOKEN` configurado; si no coincide, el handshake se rechaza).
Si el servidor tiene TLS (`YGLASS_SSL_CERTFILE` + `YGLASS_SSL_KEYFILE`), la URL es
`wss://<servidor>:8000/ws?token=<TOKEN>`: mismo protocolo, cifrado (ver `server/README.md`).

**Compatibilidad:** los cambios del protocolo solo añaden campos o mensajes opcionales.
Los clientes deben ignorar los campos que no conozcan.

Hay dos tipos de mensaje:

- **Texto** → JSON con un campo `type`.
- **Binario** → `1 byte de tipo` + `payload`.

## Binarios (gafas → servidor)

| Byte 0 | Payload | Notas |
|---|---|---|
| `0x01` | Imagen JPEG completa | El servidor guarda **la última** imagen. Se usa si tiene menos de `YGLASS_FRAME_MAX_AGE_S` s (10 por defecto). Máx. 2 MB. Recomendado: 640×360, calidad ~70. |
| `0x02` | Audio PCM 16 bit little-endian, mono | Solo se acepta entre `listen_start` y `listen_end`. Trozos de ~100 ms. Máx. 30 s por pregunta (con `partial`, la transcripción parcial sigue aunque se pase de 30 s; ver más abajo). |

## JSON gafas → servidor

| `type` | Campos | Efecto |
|---|---|---|
| `hello` | `client`, `hud: {max_lines, chars_per_line}` (opcional) | Ajusta el formato del HUD para esta sesión y responde con un `ready` actualizado. |
| `listen_start` | `sample_rate` (opcional, 16000 por defecto); *(opcionales, nuevos)* `partial`, `mode`, `window_ms`, `partial_interval_ms` | Cancela la pregunta en curso y empieza a acumular audio. Con `partial: true` envía `transcript_partial` mientras llega el audio; ver [Transcripción parcial y dictado](#transcripción-parcial-y-dictado). |
| `listen_end` | — | Cierra el audio: STT → VLM (con la última imagen) → respuesta. En `mode: "dictation"`, solo STT → `transcript`. |
| `ask` | `text` | Pregunta por texto, sin STT (útil para pruebas o teclado). |
| `cancel` | — | Cancela la pregunta en curso (gesto: deslizar hacia abajo). |
| `reset` | — | *(opcional, nuevo)* Borra la memoria corta de la sesión: la siguiente pregunta empieza sin contexto. No tiene respuesta. |
| `telemetry_ack` | `id` | *(opcional, nuevo)* Alerta de telemetría vista: el servidor la marca y avisa a todas las conexiones con `telemetry_acked`. Sin telemetría, o con un `id` desconocido, se ignora (sin error). Ver [Telemetría](#telemetría-hud-pasivo). |
| `ping` | — | Responde `pong`. |

**Orden recomendado al soltar el botón:** enviar primero el JPEG (`0x01`) y después `listen_end`.
El WebSocket conserva el orden, así que la imagen llega antes de procesar.

## JSON servidor → gafas

| `type` | Campos | Cuándo |
|---|---|---|
| `ready` | `session`, `stt`, `vlm`, `vision`, `hud` | Al conectar. `vision=false` → el modelo ignora imágenes. |
| `transcript` | `text`; en modo dictado también `final: true` y `stt_ms` | Tras el STT. En modo dictado es el último mensaje de la escucha (aunque `text` esté vacío). |
| `transcript_partial` | `text`, `seq`, `audio_ms`, `window_ms`, `stt_ms` | *(opcional, nuevo)* Solo con `listen_start` + `partial: true`. Transcripción provisional de la **ventana reciente** de audio (no acumulativa). |
| `answer_delta` | `text` | Trozos de la respuesta a medida que el modelo genera (para mostrar algo cuanto antes). |
| `answer` | `text`, `lines[]`, `used_image`, `model`, `timings` | Respuesta final. `lines` ya viene cortada para el HUD; `text` completo es para TTS. `model` *(opcional, nuevo)*: el modelo que respondió (p. ej. `gemini-3.1-flash-lite`, o el de fallback si el primario tardó o falló). |
| `error` | `code`, `message` | `empty_transcript`, `bad_message`, `backend_error`, … |
| `pong` | — | Respuesta a `ping`. |
| `telemetry_snapshot` | `events[]` | *(opcional, nuevo)* Solo si el servidor tiene telemetría: justo después de `ready`, los últimos eventos guardados (del más antiguo al más reciente). |
| `telemetry` | `id`, `topic`, `level`, `title`, `text`, `ts` | *(opcional, nuevo)* Un evento de telemetría (MQTT), a **todas** las conexiones. |
| `telemetry_acked` | `id` | *(opcional, nuevo)* Una alerta se ha reconocido (desde estas gafas u otra conexión). |

`ready` lleva además `"telemetry": true` cuando el servidor tiene la telemetría activada
(`YGLASS_MQTT_URL`); si no, el campo no aparece.

`timings` (ms): `stt_ms`, `vlm_first_token_ms`, `vlm_ms`, `total_ms`
(desde que el servidor recibe `listen_end`/`ask` hasta la respuesta final).

## Transcripción parcial y dictado

Pensado para el teleprompter (el guion avanza al ritmo de la voz) y para dictar texto. Es
compatible hacia atrás: sin los campos nuevos, `listen_start` funciona como siempre.

```json
{"type": "listen_start", "sample_rate": 16000, "partial": true, "mode": "dictation"}
```

| Campo | Valores | Por defecto | Qué hace |
|---|---|---|---|
| `partial` | `true` / `false` | `false` | Transcribe mientras llega el audio y envía `transcript_partial`. |
| `mode` | `"ask"` / `"dictation"` | `"ask"` | `ask`: `listen_end` → STT → VLM → `answer` (lo de siempre). `dictation`: `listen_end` → solo `transcript` con `final: true`, sin preguntar al modelo ni guardar memoria. Otro valor → `error` `bad_message` y no se escucha. |
| `window_ms` | 1000–15000 | 4000 | Cuánto audio **reciente** entra en cada parcial. |
| `partial_interval_ms` | 200–5000 | 800 | Cada cuánto se intenta un parcial. |

**Cómo se generan los parciales.** Cada `partial_interval_ms`, si ha llegado audio nuevo y la
ventana tiene al menos 0,5 s, el servidor transcribe solo los últimos `window_ms` de audio
(ventana circular). Así el coste de cada parcial no crece con la duración de la escucha y la
escucha puede durar lo que haga falta (el teleprompter transmite sin parar; el tope de 30 s solo
afecta al audio que se guarda para `listen_end`). Nunca hay dos transcripciones parciales a la
vez: si una tarda más que el intervalo, la siguiente empieza al acabar. Si el texto es igual al
del parcial anterior, o está vacío (silencio), no se envía.

```json
{"type": "transcript_partial", "text": "afloja la tapa de la carcasa", "seq": 12,
 "audio_ms": 9600, "window_ms": 4000, "stt_ms": 410}
```

- `text`: lo que se oye en la ventana; empieza y acaba donde corta la ventana, así que la primera
  y la última palabra pueden salir partidas. El cliente debe alinearlo con lo que espera
  (`ReadingTracker` en `:core`), no concatenar parciales.
- `seq`: 1, 2, 3… desde cada `listen_start`. Tras reiniciar la escucha, un parcial con `seq > 1`
  que llegue antes del nuevo `seq = 1` es de la escucha anterior y se puede descartar.
- `audio_ms`: audio recibido desde `listen_start` (incluido el que pasa de 30 s).
- `window_ms`: audio que entró en este parcial. `stt_ms`: lo que tardó en transcribirse.

Con Whisper `base` en la CPU del Mac (int8), cada parcial de 4 s tarda ~0,4–0,5 s de mediana,
por debajo del intervalo de 0,8 s (ver `server/tools/bench_partial.py`).

`cancel` (o un nuevo `listen_start`) para los parciales al momento. En modo `ask` con `partial`,
tras `listen_end` ya no llegan más parciales: llega el `transcript` (de todo el audio) y la respuesta.

## Telemetría (HUD pasivo)

Notificaciones de alta prioridad, estado de scripts remotos y métricas de infraestructura. Las
gafas no hablan MQTT: el **servidor** se suscribe a los tópicos de `YGLASS_MQTT_TOPICS`, normaliza
cada mensaje y lo reenvía por este mismo WebSocket. Sin `YGLASS_MQTT_URL` no hay telemetría y
no se envía ninguno de estos mensajes (configuración y reglas: `server/README.md`).

```json
{"type": "telemetry", "id": "3f9c0a1b2c4d", "topic": "yglass/alertas/nginx",
 "level": "alert", "title": "nginx caído", "text": "web-2 no responde en :443", "ts": 1765969200123}
```

| Campo | Qué es |
|---|---|
| `id` | Identificador del evento (texto opaco, único). Es lo que se devuelve en `telemetry_ack`. |
| `topic` | Tópico MQTT de origen. El panel de las gafas muestra el **último** evento de cada tópico. |
| `level` | `info` · `warn` · `alert`. Solo `alert` interrumpe (aviso superpuesto y voz); `info` y `warn` van al panel. |
| `title` | Una línea (≤ 48 caracteres). Por defecto, el último nivel del tópico (`cpu`). |
| `text` | El mensaje o el valor (≤ 160 caracteres, sin saltos de línea). Puede estar vacío. |
| `ts` | Cuándo ocurrió, en **milisegundos** desde epoch (UTC): el del mensaje si traía `ts`, si no, la llegada al servidor. |
| `acked` | Solo aparece si es `true`: alerta ya reconocida (en el snapshot, o en una alerta que sigue activa). |

**Frecuencia.** Como mucho un evento cada `YGLASS_MQTT_INTERVAL_S` (5 s) **por tópico**: si
llegan más, se envía el último al cumplirse el intervalo. Al agrupar, un nivel menor no pisa a
uno mayor pendiente (una alerta aplazada no se pierde porque detrás llegue un `info`).

**Una alerta por episodio.** Mientras un tópico siga en `alert` (la CPU sigue por encima del
umbral, el mismo servicio sigue caído), cada mensaje nuevo **actualiza la misma alerta**: llega
un `telemetry` con el **mismo `id`** y los datos nuevos, y con `acked: true` si ya se reconoció.
El cliente lo trata como una actualización (no vuelve a avisar ni a hablar). Cuando el tópico
baja de nivel, el episodio termina; si vuelve a `alert`, es una alerta nueva con otro `id`.
Para alertas independientes, usa tópicos distintos (`alertas/<host>/<servicio>`).

**Snapshot.** Al conectar, tras `ready`, llega siempre un `telemetry_snapshot` (aunque esté
vacío) con hasta `YGLASS_TELEMETRY_HISTORY` (50) eventos: el último de cada tópico y todas las
alertas recientes, con `acked: true` las ya vistas. El cliente debe **sustituir** su estado por
el del snapshot, no sumarlo: así, al volver de segundo plano (la app cierra el WebSocket al
pausarse), el panel queda al día. Los eventos que lleguen después ya son en directo.

```json
{"type": "telemetry_snapshot", "events": [
  {"id": "a1", "topic": "yglass/metricas/cpu", "level": "info", "title": "CPU", "text": "41 %", "ts": 1765969100000},
  {"id": "b2", "topic": "yglass/alertas/disco", "level": "alert", "title": "Disco /var al 96 %", "text": "", "ts": 1765969000000, "acked": true}
]}
```

**Reconocer una alerta.** `{"type": "telemetry_ack", "id": "b2"}`. El servidor responde a
**todas** las conexiones con `{"type": "telemetry_acked", "id": "b2"}` (también a quien la
reconoció), y desde entonces sale con `acked: true` en los snapshots. Solo se reconocen
alertas; repetir el ack, o reconocer un `info`, no hace nada.

**Varias conexiones.** El servidor reenvía la telemetría a cada WebSocket abierto, sea cual sea
su uso. La app de las gafas abre una conexión propia para la telemetría y las demás (asistente,
teleprompter) ignoran estos mensajes.

## Guiones del teleprompter (HTTP)

No van por el WebSocket sino por HTTP, en el mismo puerto. Si el servidor tiene `YGLASS_TOKEN`,
se envía como `?token=` (igual que en el WebSocket) o como `Authorization: Bearer <TOKEN>`;
sin él, `401`.

- `GET /api/scripts` → `{"scripts": [{"id", "title", "paragraphs", "words", "minutes"}]}`
- `GET /api/scripts/{id}` → `{"id", "title", "words", "minutes", "text",
  "paragraphs": [{"text", "heading"}]}` · `404` si no existe.

Los guiones son archivos `.md` o `.txt` de `YGLASS_SCRIPTS_DIR` (por defecto `server/scripts/`);
el `id` es el nombre del archivo en minúsculas, sin tildes y con guiones. En `.md`, el primer
`# Título` es el título, los demás encabezados son párrafos con `heading: true`, cada elemento de
lista empieza párrafo y se quitan las marcas de Markdown. Las gafas numeran las palabras
separando por espacios cada `paragraphs[].text`, en orden.

## Memoria corta

El servidor recuerda las últimas `YGLASS_MEMORY_TURNS` preguntas y respuestas (3 por defecto)
de **cada conexión** y se las pasa al modelo como historial de texto, para entender preguntas
de seguimiento ("¿y en inglés?", "¿de qué color es?"). La imagen que se envía es siempre solo
la actual. La memoria se borra con `reset` y se pierde al cerrar el WebSocket
(una reconexión empieza sin memoria). Una pregunta cancelada no se guarda.

## TTS

La voz se sintetiza **en las gafas** con el `TextToSpeech` de Android a partir de `answer.text`.
Así se ahorra ancho de banda y latencia; el servidor solo envía texto.
