# Y-Glasses · app de las gafas (Google Glass EE2)

Cliente ligero para Glass EE2 (Android 8.1, API 27). Captura voz e imagen, las envía al
servidor "cerebro" ([`../server`](../server/README.md)) y pinta la respuesta en el HUD de 640×360.
Protocolo: [`../docs/protocolo.md`](../docs/protocolo.md).

## Módulos

```
:app ─────► :core ◄──── :client   (Kotlin/JVM: WebSocket OkHttp)
  │  │        ▲
  │  └──► :capture (Android: Camera2 + AudioRecord)
  └─────► :scanner (Kotlin/JVM: ZXing, QR y códigos de barras)
```

| Módulo | Tipo | Contenido |
|---|---|---|
| `:core` | Kotlin/JVM | **Contratos** ([`Contracts.kt`](core/src/main/kotlin/dev/yglasses/core/Contracts.kt)), modelos del protocolo, `HudState` y `AssistantController` (la máquina de estados). Sin Android: se prueba con tests JVM. |
| `:client` | Kotlin/JVM | `GlassLink` sobre OkHttp WebSocket: codificación JSON/binaria, reconexión con backoff, ping. |
| `:capture` | Android lib | `FrameSource` (Camera2 → JPEG 640×360) y `AudioSource` (AudioRecord 16 kHz PCM16 + NS/AGC/AEC). |
| `:scanner` | Kotlin/JVM | `CodeScanner` (ZXing: QR, Data Matrix, EAN-13/8, UPC-A, Code 128/39), clasificador del contenido (`ScanContent`) y escenas sintéticas para los tests. |
| `:app` | Android app | HUD con tarjetas, gestos del touchpad, TTS, configuración del servidor y el cableado final. |

**Regla:** los módulos solo se hablan a través de las interfaces de `:core`. Cambiar una firma de
`Contracts.kt`, `Protocol.kt` o `HudState.kt` afecta a todos: hacerlo solo de forma coordinada.

## Toolchain

JDK 17 + Android SDK (Homebrew `android-commandlinetools`), Gradle 9.9.4 (wrapper), AGP 9.5.3,
Kotlin 2.5.0, compileSdk 37.2, minSdk 27.

```bash
source tools/env.sh          # JAVA_HOME y ANDROID_HOME
./gradlew assembleDebug      # APK en app/build/outputs/apk/debug/
./gradlew test               # tests JVM de todos los módulos
```

## Emulador "glass_ee2"

Android 8.1 sin Google APIs, 640×360 a 240 dpi, con teclado (simula los gestos).

```bash
tools/emulator.sh            # crea el AVD si falta, arranca y espera
./gradlew installDebug
```

Dentro del emulador, el Mac es `10.0.2.2`, así que el servidor por defecto es `ws://10.0.2.2:8000/ws`.
`tools/emulator.sh` también hace `adb reverse tcp:8000`, con lo que `ws://localhost:8000/ws` funciona igual.

## Probar contra el servidor

```bash
cd ../server && uv run yglass-server          # en otra terminal (Gemini/Whisper según server/.env)
tools/emulator.sh && ./gradlew installDebug
adb shell am start -n dev.yglasses/.MainActivity                       # abrir la app
adb shell "am start -n dev.yglasses/.MainActivity --es ask '¿Qué estoy viendo?'"   # preguntar por texto
adb shell "am start -n dev.yglasses/.MainActivity --es server_url ws://192.168.1.50:8000/ws?token=XXX"
```

El extra `ask` sirve también en las Glass reales para probar sin micrófono. En el emulador la
cámara muestra una escena sintética (rectángulos de colores) y el micrófono suele grabar silencio,
así que una pregunta por voz termina en "no te entendí": el ciclo de voz completo hay que probarlo
en un teléfono o en las gafas.

![HUD con respuesta real del servidor](docs/screenshots/hud-servidor-real.png)

## Gestos (Glass EE2 → teclado en el emulador)

| Gesto en el touchpad | Tecla | Acción |
|---|---|---|
| Tap | Espacio / Enter | Empezar a escuchar / enviar pregunta |
| Deslizar hacia abajo | Esc / Atrás | Cancelar / volver |
| Deslizar adelante / atrás | → / ← | Respuesta siguiente / anterior |
| Tap con dos dedos | S | Modo escaneo de códigos (entrar / salir) |
| Deslizar hacia arriba | T | Teleprompter (dentro: elegir otro guion) |
| Mantener pulsado | M | Panel de telemetría (abrir / cerrar) |

## HUD de telemetría

Si el servidor tiene la telemetría MQTT activada (`YGLASS_MQTT_URL`, ver `server/README.md`),
la app abre una **conexión propia** solo para ella (`app/.../telemetry/`), que sigue viva en
cualquier modo y se cierra en segundo plano como las demás. Al volver, el `telemetry_snapshot`
del servidor pone el estado al día.

- **Alertas** (`alert`): aviso superpuesto con borde rojo arriba del HUD, encima de cualquier
  modo (asistente, escaneo, teleprompter, panel), con un TTS corto ("Alerta. nginx caído")
  una sola vez. No tapan una pregunta en curso: mientras el asistente escucha o piensa, y
  unos segundos tras la respuesta (lo que se tarda en leerla, 3–10 s), esperan en cola.
  **Tap** reconoce la alerta (`telemetry_ack`) y se muestra la siguiente (`1/3`). Una alerta
  que sigue activa (la CPU sigue alta) se actualiza en el aviso sin volver a sonar.
- **Panel** (mantener pulsado el touchpad o tecla **M**): el último evento de cada tópico,
  ordenado por tópico (las filas no bailan al llegar datos), 4 filas a la vista y el texto
  completo de la seleccionada abajo. **Adelante / atrás** recorren, **abajo** (o mantener
  pulsado otra vez) cierra y **tap** reconoce una alerta seleccionada. Marcas: ● `info`
  (verde), ▲ `warn` (ámbar), ◆ alerta pendiente (rojo), ◇ alerta vista.

| Alerta superpuesta | Panel |
|---|---|
| ![Alerta](docs/screenshots/telemetria-alerta.png) | ![Panel](docs/screenshots/telemetria-panel.png) |

En el emulador: servidor con `YGLASS_MQTT_URL`, `mosquitto` en primer plano y
`server/tools/mqtt_demo.py` (o `mosquitto_pub`); `adb shell input keyevent KEYCODE_M` abre el
panel y `adb shell input swipe 320 180 320 180 1200` es el gesto de mantener pulsado.

## Teleprompter

Deslizar hacia arriba (o `T`, o `--es teleprompter <id>`, o `--ez teleprompter true` para la
lista) abre el teleprompter: elige un guion del servidor (`GET /api/scripts`) y lo muestra en
4 líneas, la actual en blanco (lo ya leído en gris) y la siguiente atenuada. Mientras lee, el
micro transmite sin parar con transcripción parcial (`listen_start` con `partial: true`, modo
dictado) y `ReadingTracker` (`:core`) estima por qué palabra va el lector, tolerando errores de
Whisper, palabras saltadas y repeticiones, sin retroceder por ruido y resincronizando si se
salta un párrafo.

| Gesto | Tecla | En el teleprompter |
|---|---|---|
| Tap | Espacio / Enter | Pausa / reanuda (al final, vuelve a empezar). En la lista, abre el guion. |
| Deslizar adelante / atrás | → / ← | Una frase adelante / atrás. En la lista, elegir. |
| Deslizar hacia arriba | T | Volver a la lista de guiones |
| Deslizar hacia abajo | Esc / Atrás | Salir del teleprompter |

Usa su propia conexión y el micro; el asistente se pausa hasta salir. Al salir de primer plano
suelta micro y conexión y vuelve en pausa. El micro del emulador no capta voz: en debug,
`teleprompter_partial` aplica un texto como si fuera un parcial del servidor:

```bash
adb shell am start -n dev.yglasses/.MainActivity --es teleprompter cambio-filtro-hidraulico
adb shell "am start -n dev.yglasses/.MainActivity --es teleprompter_partial 'cómo cambiar el filtro de retorno'"
```

El flujo de voz real se prueba en el simulador web (`http://127.0.0.1:8000/`, tecla T).

| Elegir guion | Leyendo (lo leído en gris) |
|---|---|
| ![Lista de guiones](docs/screenshots/teleprompter-guiones.png) | ![Teleprompter leyendo](docs/screenshots/teleprompter-lectura.png) |

## Escanear códigos

Tap con dos dedos (o `S` en el emulador, o `--ez scan true`) abre el modo escaneo: el HUD
muestra "Escaneando…" con una retícula y analiza una foto cada ~300 ms de la cámara que ya
tiene abierta el asistente. Lee QR, Data Matrix, EAN-13, EAN-8, UPC-A, Code 128 y Code 39.
Al encontrar uno, enseña el tipo y el contenido (URL, configuración de Y-Glasses, red Wi-Fi,
producto o texto) y lo dice en voz alta. Tap: escanear otro; deslizar hacia abajo: salir. Sin
resultados, sale solo a los 20 s, y también al salir de primer plano.

| Buscando | Configuración encontrada |
|---|---|
| ![Escaneando](docs/screenshots/escaneo-buscando.png) | ![QR de configuración](docs/screenshots/escaneo-configuracion.png) |

### QR de configuración del servidor

```
yglasses://config?server=<URL ws:// o wss://, codificada>[&token=<token, codificado>]
```

Ejemplo: `yglasses://config?server=ws%3A%2F%2F192.168.1.50%3A8000%2Fws&token=abc123` → las gafas
usan `ws://192.168.1.50:8000/ws?token=abc123`. Al leerlo, el HUD pide "Tap para usar este
servidor" (el token se muestra tapado). Detalles en
[`YGlassesConfig`](scanner/src/main/kotlin/dev/yglasses/scanner/ScanContent.kt).

```bash
tools/config-qr.py ws://192.168.1.50:8000/ws --token abc123 -o servidor.png   # PNG + QR en la terminal
```

Las redes Wi-Fi solo se muestran (nombre y seguridad, nunca la clave): unirse a una red desde
una app exige permisos de sistema (ver `ScanScreen`).

### Probar en el emulador

La cámara del emulador no ve códigos reales. En las compilaciones debug, `scan_test_payload`
genera el código en memoria y lo pasa, como JPEG, por el decodificador real a los 1,5 s
(`scan_test_format` admite `QR_CODE`, `DATA_MATRIX`, `EAN_13`, `EAN_8`, `UPC_A`, `CODE_128`, `CODE_39`):

```bash
adb shell "am start -n dev.yglasses/.MainActivity --es scan_test_payload 'yglasses://config?server=ws%3A%2F%2F10.0.2.2%3A8000%2Fws'"
adb shell "am start -n dev.yglasses/.MainActivity --es scan_test_payload 8412345678905 --es scan_test_format EAN_13"
```

Tiempos (640×360): en el emulador, JPEG→luminancia ~1 ms y ZXing ~1 ms (pasada rápida) u
~8-16 ms (pasada a fondo, una de cada tres fotos); en un portátil, 3 ms frente a ~22 ms sin
código. Los códigos de barras se aceptan cuando dos fotos dan el mismo texto, porque ZXing a
veces lee un EAN equivocado con dígito de control válido.

## Medir en hardware

Instrumentación para el primer día con teléfono y gafas ([`docs/plan-pruebas-hardware.md`](../docs/plan-pruebas-hardware.md),
sección 5): todo se mide con logcat y extras de adb, **sin recompilar**. Una línea por evento,
nunca una por trozo de audio o por fotograma.

```bash
# Todo lo de la app (todos los tags empiezan por YG.):
adb logcat -v time | grep --line-buffered -E ' [VDIWEF]/YG\.'
# Solo las preguntas:
adb logcat -v time -s YG.Assistant:V
```

### Tags

| Tag | Qué registra |
|---|---|
| `YG.Assistant` | Cada pregunta (`n=`): inicio, resumen del detector de fin de voz, envío (audio, foto, tiempos) y respuesta o error. También la conexión (`conectado sesion=… hud=3x34`), el `hello` y el `reset`. |
| `YG.Link` | WebSocket: `Conectado a ws://… en N ms (intento k)` (sin el token) y `Conexión perdida (…); reintento k en N ms`. |
| `YG.CameraFrameSource` | Al abrir: sensor, pantalla, dispositivo y giro aplicado, tamaño, ms de apertura y hasta el primer frame. En cada foto: ms de conversión y JPEG, luminancia media (autoexposición), fps reales y giro. |
| `YG.MicAudioSource` | Inicio y fin de cada grabación, efectos de audio (NS/AGC) disponibles. |
| `YG.Speaker` | TTS: `locución 3 empieza a 412 ms de speak()` y `… termina a 3105 ms de speak() (sonó 2693 ms)`. |
| `YG.Gesture` | Cada toque del touchpad, reconocido o descartado, con `dx`, `dy`, velocidades, ms y si quedó en la zona de tap; y cada tecla (botón de cámara) con su acción. Nivel D. |
| `YG.Scan` | Modo escaneo: ms de cada foto analizada (D) y `código QR (2 ms) a 1576 ms de entrar en el escaneo, 6 fotos`. |
| `YG.Inventory` | `GET /api/inventory/8412345678905 → 200 en 48 ms (231 B)`. |
| `YG.Hud` | Lo que cabe en la respuesta del HUD (se envía en `hello`). |
| `YG.Measure` | Ajustes de medida activos y avisos de extras no válidos. |
| `YG.Debug` | Solo debug: volcados y audio inyectado. |
| `YG.Teleprompter`, `YG.Telemetry` | Sus modos (antes `Teleprompter` y `Telemetry`). |

### Una pregunta en el log

Pregunta por voz en el emulador con `ask_audio` y el servidor en modo mock:

```text
I/YG.Assistant: pregunta n=2 inicio modo=voz
I/YG.Assistant: pregunta n=2 detector fin=silencio ms=2689 ruido_db=-96 pico_db=-13.6 voz_desde_ms=300 silencio_ms=1089
D/YG.CameraFrameSource: capture(): 9701 B, conversión 13 ms + JPEG 0 ms · luma 182 · 27.5 fps · giro 90°
I/YG.Assistant: pregunta n=2 enviada modo=voz escucha_ms=2757 audio_ms=2688 foto_b=9701 foto_espera_ms=0 foto_ms=13 camara=abierta t_ms=2773
I/YG.Assistant: pregunta n=2 respuesta transcript_ms=4 primer_delta_ms=5 respuesta_ms=8 total_ms=2781 imagen=si lineas=3 t_ms=2781
```

- `detector`: motivo del fin (`silencio`, `maximo`, `sin_voz` o `tap`), audio procesado, ruido de fondo
  estimado y pico (dBFS), cuándo empezó la voz y cuánto silencio esperó. Con esto se ajustan los
  umbrales (T06) sin vídeo.
- `enviada`: cuánto duró la escucha, ms de audio enviados y la foto (bytes, espera a la cámara y
  captura). `t_ms` es siempre el tiempo desde el tap (o desde el extra `ask`).
- `respuesta`: `transcript_ms`, `primer_delta_ms` (cuándo empieza a verse texto) y `respuesta_ms`
  (la latencia que pinta el HUD) se miden desde el envío de `listen_end`/`ask`; `total_ms`, desde el tap.
- Otros finales: `cancelada fase=…`, `descartada motivo=sin_voz`, `error codigo=…`,
  `perdida motivo=sin_conexion`, `sin_respuesta motivo=nueva_pregunta`.

### Extras de adb (todas las builds)

Se guardan en `SharedPreferences` (`yglasses_medidas`) y siguen activos al reiniciar la app.
Admiten `--es`, `--ei`, `--ef` o `--ez` indistintamente. Entrecomilla todo el `adb shell`.

| Extra | Qué hace | Por defecto |
|---|---|---|
| `ep_speech_db` | Margen sobre el ruido para considerar voz (dB, 1–40) | 12 |
| `ep_silence_db` | Margen sobre el ruido para considerar silencio (dB, 0–40) | 6 |
| `ep_silence_ms` | Silencio tras la voz para terminar (200–5000) | 1000 |
| `ep_min_speech_ms` | Voz seguida necesaria para darla por buena (50–2000) | 150 |
| `ep_no_speech_ms` | Sin voz en este tiempo, se descarta la pregunta (1000–30000) | 6000 |
| `ep_max_ms` | Escucha máxima (2000–60000) | 15000 |
| `ep_floor_db` | Nivel mínimo de la voz aunque no haya ruido (dBFS, -90 a -10) | -45 |
| `ep_reset=true` | Vuelve a los umbrales por defecto | — |
| `camera_mode` | `always` (cámara abierta mientras la app se ve) u `on_demand` (C17, ver abajo) | `always` |
| `reset=true` | Envía `reset`: borra la memoria corta del servidor. No se guarda. | — |

```bash
adb shell "am start -n dev.yglasses/.MainActivity --ei ep_silence_ms 700 --ei ep_speech_db 9"
adb shell "am start -n dev.yglasses/.MainActivity --ez ep_reset true"
# Pregunta sin historial (los extras de medida se aplican antes que ask):
adb shell "am start -n dev.yglasses/.MainActivity --ez reset true --es ask '¿Qué estoy viendo?'"
```

### Extras de depuración (solo la build debug)

En la release se ignoran con un aviso en `YG.Measure` y su código no está en la APK (R8 lo quita).

| Extra | Qué hace |
|---|---|
| `dump_audio=true\|false` | Guarda el audio de la última pregunta (también si se cancela) en `ultima-pregunta.wav`. Se guarda. |
| `dump_frame=true\|false` | Guarda la última foto enviada en `ultima-foto.jpg`. Se guarda. |
| `ask_audio=<WAV>` | Pregunta con un WAV como si fuera el micro: 300 ms de silencio, el audio a ritmo real en trozos de 100 ms y silencio hasta que el detector cierra. Ruta absoluta o relativa a `/sdcard/Android/data/dev.yglasses/files/`. |

```bash
adb shell "am start -n dev.yglasses/.MainActivity --ez dump_audio true --ez dump_frame true"
# … haz una pregunta …
adb pull /sdcard/Android/data/dev.yglasses/files/debug/ultima-pregunta.wav
adb pull /sdcard/Android/data/dev.yglasses/files/debug/ultima-foto.jpg

# Banco de voz reproducible (cualquier WAV PCM 16 bit; se pasa a mono 16 kHz):
say -v Flo "¿Qué estoy viendo?" -o pregunta.aiff && afconvert -f WAVE -d LEI16@16000 -c 1 pregunta.aiff pregunta.wav
adb push pregunta.wav /sdcard/Android/data/dev.yglasses/files/
adb shell "am start -n dev.yglasses/.MainActivity --es ask_audio pregunta.wav"
```

El WAV volcado se puede pasar por `server/tools/bench_stt.py` o volver a inyectar con `ask_audio`.

### Cámara solo al preguntar (C17)

Con `camera_mode=on_demand` la cámara se abre al empezar cada pregunta (tap o `ask`) y se cierra en
cuanto se ha enviado. Con voz se abre mientras el usuario habla, así que no añade espera; con `ask`
sí. Medido en el emulador (`glass_ee2`, servidor mock; 10 preguntas con la cámara siempre abierta, 14
por texto y 3 por voz bajo demanda), desde el `ask` hasta el envío:

| Modo | Foto (`foto_espera_ms` + `foto_ms`) | `t_ms` hasta el envío |
|---|---|---|
| `always` | 9–16 ms | 9–17 ms |
| `on_demand`, por texto | 119–128 ms (apertura ~10 ms + primer frame ~115 ms) | 122–135 ms (mediana ~129) |
| `on_demand`, por voz | 11–14 ms | — (la cámara se abre durante la escucha) |

En la Glass la apertura será más lenta (se estima 0,3–0,5 s) y los primeros frames pueden salir
oscuros mientras converge la autoexposición: mira `luma` en `YG.CameraFrameSource`. El consumo de
cada modo se compara con `tools/glass-bench-battery.sh` sobre la misma APK. El escáner de códigos
también funciona en este modo: abre la cámara al pedir fotos y la cierra 2 s después de la última.

### Orientación de la foto (C5)

La foto se gira `(sensor − rotación de la pantalla + 360) % 360` (cámara trasera; la delantera, en
espejo). En la Glass (horizontal natural) y en el emulador da lo mismo que antes; en un teléfono
con la actividad fija en horizontal, la foto ya sale derecha. Si el acelerómetro dice que el
dispositivo está girado 180° respecto a la pantalla (teléfono "al revés"), también se corrige. La
primera línea de `YG.CameraFrameSource` al abrir dice qué ha calculado. Para comprobarlo en un
dispositivo nuevo: `dump_frame=true` y `adb pull` de la foto.

### `hello` con el tamaño del HUD (C14)

Al conectar, la app envía `hello` con `client` (`glass-ee2/<versión>` en las gafas,
`android/<versión> (<modelo>)` en otro dispositivo) y las líneas y caracteres por línea que caben en
la respuesta con la letra de `dimens.xml` (anchura media de un texto en español más un 8 % de
margen para las letras anchas). En el emulador: `3 líneas × 39 caracteres (586 px de ancho, letra de
31.5 px)`. El servidor contesta con otro `ready`; la línea `conectado … hud=3x39` confirma que lo ha
aplicado. Si se cambia la letra para T14, el servidor corta solo a la nueva medida.
