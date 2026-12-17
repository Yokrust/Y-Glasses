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
