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
