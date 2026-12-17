# :client — WebSocket del protocolo v1

`OkHttpGlassLink` implementa `dev.yglasses.core.GlassLink` sobre OkHttp siguiendo
[`docs/protocolo.md`](../../docs/protocolo.md).

```kotlin
val link = OkHttpGlassLink()                    // ping cada 15 s, backoff 0,5 s → 10 s
scope.launch { link.events.collect { /* Ready, Transcript, AnswerDelta, Answer, Error, Pong */ } }
scope.launch { link.connection.collect { /* Disconnected / Connecting / Connected / Reconnecting */ } }
link.connect("ws://10.0.2.2:8000/ws")           // con ?token=… si el servidor lo pide
// … cuando connection sea Connected:
link.send(ClientMessage.Hello("glass-ee2", maxLines = 3, charsPerLine = 34))
link.send(ClientMessage.ListenStart()); link.sendAudio(pcm); link.sendFrame(jpeg); link.send(ClientMessage.ListenEnd)
link.close()
```

- Solo pasa a `Connected` al recibir `ready`; los `send*` devuelven false en cualquier otro estado.
- Reconecta sola con backoff exponencial + jitter (`Backoff`), que se reinicia al recibir `ready`.
- Los mensajes del servidor que no se entienden se registran y se ignoran.
- `ProtocolCodec` tiene la codificación JSON (también el camino inverso, útil para servidores falsos).

## Tests

```bash
./gradlew :client:test
```

Prueba contra el servidor real (se salta si no hay `YGLASS_IT_URL`):

```bash
cd server && YGLASS_PORT=8799 YGLASS_VLM=mock YGLASS_STT=mock uv run yglass-server
cd glass && YGLASS_IT_URL=ws://127.0.0.1:8799/ws ./gradlew :client:test --tests '*RealServerIT*' --rerun
```
