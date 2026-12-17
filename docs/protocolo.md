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
| `0x02` | Audio PCM 16 bit little-endian, mono | Solo se acepta entre `listen_start` y `listen_end`. Trozos de ~100 ms. Máx. 30 s por pregunta. |

## JSON gafas → servidor

| `type` | Campos | Efecto |
|---|---|---|
| `hello` | `client`, `hud: {max_lines, chars_per_line}` (opcional) | Ajusta el formato del HUD para esta sesión y responde con un `ready` actualizado. |
| `listen_start` | `sample_rate` (opcional, 16000 por defecto) | Cancela la pregunta en curso y empieza a acumular audio. |
| `listen_end` | — | Cierra el audio: STT → VLM (con la última imagen) → respuesta. |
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
| `transcript` | `text` | Tras el STT. |
| `answer_delta` | `text` | Trozos de la respuesta a medida que el modelo genera (para mostrar algo cuanto antes). |
| `answer` | `text`, `lines[]`, `used_image`, `model`, `timings` | Respuesta final. `lines` ya viene cortada para el HUD; `text` completo es para TTS. `model` *(opcional, nuevo)*: el modelo que respondió (p. ej. `gemini-3.1-flash-lite`, o el de fallback si el primario tardó o falló). |
| `error` | `code`, `message` | `empty_transcript`, `bad_message`, `backend_error`, … |
| `pong` | — | Respuesta a `ping`. |

`timings` (ms): `stt_ms`, `vlm_first_token_ms`, `vlm_ms`, `total_ms`
(desde que el servidor recibe `listen_end`/`ask` hasta la respuesta final).

## Memoria corta

El servidor recuerda las últimas `YGLASS_MEMORY_TURNS` preguntas y respuestas (3 por defecto)
de **cada conexión** y se las pasa al modelo como historial de texto, para entender preguntas
de seguimiento ("¿y en inglés?", "¿de qué color es?"). La imagen que se envía es siempre solo
la actual. La memoria se borra con `reset` y se pierde al cerrar el WebSocket
(una reconexión empieza sin memoria). Una pregunta cancelada no se guarda.

## TTS

La voz se sintetiza **en las gafas** con el `TextToSpeech` de Android a partir de `answer.text`.
Así se ahorra ancho de banda y latencia; el servidor solo envía texto.
