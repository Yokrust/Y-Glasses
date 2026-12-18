# Plan de pruebas en hardware real (primer día)

Todo Y-Glasses está probado en el emulador `glass_ee2`, en el simulador web y con mocks, pero
**nunca en hardware**. Este plan convierte el primer día con hardware en una sesión de medición y
ajuste: cada prueba dice qué mide, con qué comando, cuál es el **umbral de aceptación** y qué
parámetro tocar si no se cumple.

Hay dos fases:

- **Fase A · teléfono Android (8.1 o superior)**, unos 95 min. Valida todo lo que no depende de
  la Glass: micrófono real, cámara real, Wi-Fi real, TTS y los propios scripts. Así la Fase B
  empieza con el servidor y los umbrales del detector de voz ya ajustados.
- **Fase B · Glass EE2**, **2 h con las gafas en la mano para lo esencial**, más 1 h de batería
  que corre sola.

Las pruebas se describen una vez en el [catálogo](#3-catálogo-de-pruebas) (T01–T16) y las fases
las ordenan, con los matices de cada dispositivo.

## Las 5 pruebas más críticas

Requisito previo de todo: que adb y la instalación funcionen (T01). Después, por este orden:

| # | Prueba | Por qué es crítica |
|---|---|---|
| 1 | **T05–T06 · Voz real y fin de voz** | Es la interacción principal y nunca se ha probado con un micro de verdad: umbrales en dB de `SpeechEndpointer`, NS/AGC por hardware y Whisper con la voz de la Glass. |
| 2 | **T04 · Latencia de punta a punta por Wi-Fi** | El objetivo de producto es ≤ 1,5 s. Solo hay mediciones en el Mac (1,0–1,7 s, con picos de Gemini de 4–5 s); falta la red y la subida de la foto desde la Glass. |
| 3 | **T02 · Touchpad, dos dedos y botón de cámara** | Sin gestos fiables no se puede usar nada. `GlassGestureDetector` solo se ha probado con el teclado del emulador. |
| 4 | **T07 · Foto: orientación y nitidez** | Si la foto sale girada o borrosa, el modelo de visión contesta mal y los códigos de barras no se leen. `SENSOR_ORIENTATION` de la EE2 es desconocida. |
| 5 | **T15 · Batería y temperatura** | 800 mAh y la cámara abierta a 15 fps mientras la app está delante: decide si el uso real es viable y si hay que cambiar la estrategia de cámara. |

---

## 1. Preparación (la víspera, en el Mac)

### 1.1 Carpeta de resultados y plantilla

Los scripts guardan todo en `~/Y-Glasses-mediciones/AAAA-MM-DD/` (se cambia con `-o` o con la
variable `YG_BENCH_DIR`). Copia ahí la [plantilla de resultados](#4-plantilla-de-resultados) como
`resultados.md` y rellénala durante el día.

```bash
export DIA=~/Y-Glasses-mediciones/$(date +%F)
mkdir -p "$DIA"
```

### 1.2 Servidor real con log en archivo

Los scripts de latencia leen los tiempos por etapa del log del servidor, así que hay que guardarlo.
Requiere `server/.env` con `GEMINI_API_KEY` (el `.env.example` ya trae Whisper `small` en MPS y
Gemini).

```bash
cd server && uv sync --extra whisper
export YGLASS_TOKEN=$(openssl rand -hex 16)
export IP=$(ipconfig getifaddr en0)
YGLASS_HOST=0.0.0.0 uv run yglass-server 2>&1 | tee -a "$DIA/servidor.log"
```

- Comprueba desde otra terminal: `curl http://$IP:8000/health`. Si no responde, revisa el
  cortafuegos de macOS (Ajustes → Red → Cortafuegos: permitir conexiones entrantes a `python`).
- Para que las mediciones de latencia sean comparables entre sí, puedes arrancar con
  `YGLASS_MEMORY_TURNS=0`. Sin eso, la pregunta repetida del banco lleva historial y el prompt
  crece un poco.
- Si usas el servidor como servicio (`server/deploy/`), pasa a los scripts con `-l` el archivo de
  log que configure el servicio.
- URL para el dispositivo: `ws://$IP:8000/ws?token=$YGLASS_TOKEN`.

### 1.3 Hoja de códigos impresa

Necesitas en papel: un QR de configuración, EAN-13 de inventario, un Data Matrix y un Code 128.
También, en la pantalla del Mac, el mismo QR. Para los códigos de barras, `zint`
(`brew install zint`) los genera:

```bash
cd glass
tools/config-qr.py "ws://$IP:8000/ws" --token "$YGLASS_TOKEN" -o "$DIA/qr-config.png"
zint -b 13 -d 2020000000020 --scale 4 -o "$DIA/ean-bajo-minimo.png"     # EAN-13: rodamiento, 7 uds (bajo mínimo)
zint -b 13 -d 2010000000052 --scale 4 -o "$DIA/ean-agotado.png"         # EAN-13: agotado (stock 0)
zint -b 13 -d 2990000000019 --scale 4 -o "$DIA/ean-no-existe.png"       # EAN-13: no está en el inventario
zint -b 71 -d YG-KIT-0001 --scale 8 -o "$DIA/datamatrix-kit.png"        # Data Matrix: código de texto
zint -b 20 -d YG-KIT-0001 --scale 3 -o "$DIA/code128-kit.png"           # Code 128
cd ../server && uv run python tools/inventory_seed.py                    # carga esos productos
```

Imprime los EAN-13 a su **tamaño nominal (37,3 mm de ancho)** y también uno al 150 %. El QR y el
Data Matrix, a 3 cm y a 6 cm de lado. Añade una hoja con **"ARRIBA ↑"** en letra de 72 pt y un
párrafo en letra de 24 pt, para la prueba de la foto.

### 1.4 Herramientas

| Para | Qué |
|---|---|
| Compilar e instalar | `cd glass && source tools/env.sh` (JDK 17 y SDK). APK **debug** para medir: tiene los extras de prueba y los `Log.d`. La release se prueba aparte (B14). |
| Ver la pantalla del dispositivo en el Mac | `brew install scrcpy`. Grabar con QuickTime (Archivo → Nueva grabación de pantalla, con el micro del Mac) la ventana de scrcpy: el vídeo tiene la voz y el HUD a la vez, y sirve para medir el fin de voz fotograma a fotograma. scrcpy añade unos 35–70 ms. |
| Ruido de fondo | Un vídeo de "ruido de cafetería" o "ruido de taller" en un altavoz, y un sonómetro en el móvil (cualquier app en dB(A)). |
| Luz | Un luxómetro en el móvil (opcional) para anotar los lux en la prueba de legibilidad. |
| Cronómetro | El del móvil, para lo que no tiene log. |

### 1.5 adb por Wi-Fi (para la batería)

Con el cable USB el dispositivo se carga y el consumo sale falseado. Con el cable puesto:

```bash
adb tcpip 5555
adb connect <IP-del-dispositivo>:5555      # la IP la da tools/glass-doctor.sh
adb devices                                  # quita el cable: debe seguir apareciendo <IP>:5555
```

Alternativa: `tools/glass-bench-battery.sh --desconectar` arranca el muestreo dentro del
dispositivo, y se recoge después con `--recoger`.

### 1.6 Scripts de medición

Todos admiten `-h`, `-s SERIAL` (o `ANDROID_SERIAL`) y funcionan igual con un teléfono que con la
Glass.

| Script | Qué hace |
|---|---|
| `glass/tools/glass-doctor.sh` | Diagnóstico de solo lectura: adb, build, MDM, bootloader, batería, red y estado de la app. |
| `glass/tools/glass-install.sh` | Instala, concede permisos, pone la URL del servidor y sigue el logcat. |
| `glass/tools/glass-bench-latency.sh` | N preguntas con el extra `ask` (o `--voz`: espera N preguntas hechas a mano). Recoge del log del servidor `stt_ms`, `vlm_first_token_ms`, `vlm_ms` y `total_ms`; con `--hud`, la latencia que pinta la app. Calcula mediana, p90 y máximo, y da un veredicto frente a 1,5 s / 2,5 s. |
| `glass/tools/glass-bench-battery.sh` | Muestreo en el propio dispositivo de batería, temperatura, zonas térmicas, `thermalservice`, CPU de la app y pantalla. Perfiles `reposo`, `tipico`, `streaming`, `escaneo` y `nada`. Calcula %/h, autonomía y mA. |
| `glass/tools/glass-report.sh` | Junta `resultados.md`, `glass-doctor.sh`, los resúmenes de latencia y batería y un resumen de todo el log del servidor en un informe markdown. |

Ejemplo de salida de `glass-bench-latency.sh` (emulador y servidor mock: solo prueba el script):

```
== Lanzando 6 preguntas (1 de calentamiento): "¿Qué estoy viendo?" ==
  ✔ 1/6 (calentamiento)  total 1 ms · 1er token 0 · ida 111 ms · HUD 33 ms · mock · "¿Qué estoy viendo?"
  ✔ 2/6  total 1 ms · 1er token 0 · ida 71 ms · HUD 9 ms · mock · "¿Qué estoy viendo?"
  …
  | Medida (ms) | n | mediana | p90 | máx | mín |
  | ida (am start → respuesta en el servidor) | 5 | 64 | 104 | 104 | 51 |
  | HUD (medida por la app) | 5 | 9 | 27 | 27 | 8 |
  | servidor: total_ms | 5 | 1 | 1 | 1 | 1 |
  | app: capture() YUV→JPEG (todas, con calentamiento) | 6 | 18 | 48 | 48 | 15 |
  **✔ CUMPLE** con `hud_ms`: mediana 9 ms (umbral ≤ 1500) y p90 27 ms (umbral ≤ 2500).
```

Qué significa cada medida de latencia:

- **`hud_ms`** (`--hud`): la mide la app. Va de enviar `ask`/`listen_end`, ya con la foto
  capturada, a recibir `answer`. Es lo más parecido a lo que percibe el usuario después de
  callar. No incluye ni la captura de la foto (~20–50 ms) ni el fin de voz.
- **`ida_ms`**: va de que el script lanza `am start` a que el servidor registra la respuesta.
  Incluye adb y la entrega del intent, pero no el viaje de vuelta. Solo vale si el servidor corre
  en el mismo ordenador que el script.
- **`total_ms`, `stt_ms`, `vlm_first_token_ms`, `vlm_ms`**: tiempos dentro del servidor (ver
  `docs/protocolo.md`).

---

## 2. Agenda

### Fase A · teléfono (≈ 95 min)

Objetivo: llegar a la Fase B con el servidor, Whisper y `SpeechEndpointer` ya ajustados, y con los
scripts probados en un dispositivo de verdad.

| Bloque | Min | Prueba | Notas del teléfono |
|---|---:|---|---|
| A0 | 10 | T01 Instalación y diagnóstico | `glass-doctor.sh` avisará de que no es una Glass y de que la build no es la oficial: es normal. `glass-install.sh` sí instala en teléfonos (solo se niega con emuladores). |
| A1 | 10 | T03 Conexión y reconexión | Configura el servidor escaneando el QR de configuración desde la pantalla del Mac: así pruebas también el escaneo. |
| A2 | 10 | T04 Latencia por texto + imagen | Wi-Fi de 5 GHz y de 2,4 GHz, si las hay. |
| A3 | 20 | T05 Voz en silencio + T06 Fin de voz | Ajusta aquí los umbrales de `SpeechEndpointer` y elige el modelo de Whisper (el micro del teléfono no es el de la Glass: es una primera aproximación). |
| A4 | 10 | T08 Voz con ruido | |
| A5 | 10 | T10 Escaneo + T11 Inventario | Cámara real con códigos reales: lo que el emulador no podía probar. |
| A6 | 5 | T07 Foto | **Se espera que salga girada 90°** en el teléfono: la app gira según `SENSOR_ORIENTATION` sin tener en cuenta la rotación de la pantalla (ver [cambio C5](#5-cambios-sugeridos-en-el-código-para-poder-medir)). Anótalo, pero no lo "arregles" pensando en la Glass. |
| A7 | 10 | T12 Teleprompter | |
| A8 | 5 | T09 TTS + T13 Pausa en segundo plano | |
| A9 | 5 | T02 Gestos (aproximado) | En la pantalla táctil: valida la lógica de tap, deslizar y dos dedos, no el touchpad. El botón de cámara se simula con `adb shell input keyevent KEYCODE_CAMERA`. |
| A10 | 30, solo | T15 Batería (opcional) | `reposo` 15 min y `nada` 15 min, por adb Wi-Fi: da el coste de tener la cámara abierta y prueba el script. |

### Fase B · Glass EE2 (2 h con las gafas + 1 h de batería sin estar delante)

Ordenada por criticidad: si el tiempo se acaba, lo que queda fuera es lo menos importante. Antes
de empezar, carga la Glass al 100 % y sigue `docs/glass-ee2-setup.md` secciones 2–4: primer
arranque, modo desarrollador y Wi-Fi.

| Bloque | Min | Prioridad | Prueba |
|---|---:|---|---|
| B0 | 10 | P0 | T01 Instalación y diagnóstico |
| B1 | 10 | P0 | T02 Touchpad, dos dedos y botón de cámara |
| B2 | 10 | P0 | T03 Conexión y reconexión al cambiar de Wi-Fi |
| B3 | 20 | P0 | T05 Voz en silencio + T06 Fin de voz (con `--voz --hud`: da también la latencia por voz) |
| B4 | 10 | P0 | T04 Latencia de punta a punta (texto + imagen) |
| B5 | 10 | P0 | T07 Foto: orientación, nitidez y exposición |
| B6 | 5 | P1 | T09 TTS |
| B7 | 10 | P1 | T08 Voz con ruido |
| B8 | 15 | P1 | T14 Legibilidad del HUD: interior, exterior y contraluz |
| B9 | 15 | P1 | T10 Escaneo + T11 Inventario |
| B10 | 10 | P1 | T12 Teleprompter leyendo de verdad |
| B11 | 5 | P1 | T13 Pausa en segundo plano |
| | **130** | | **Fin de lo esencial** (con ~10 min de margen sobre 2 h, quítalo de B8 o B10) |
| B12 | 30 + 30, solo | P1 | T15 Batería: `tipico` 30 min y después `streaming` 30 min, por adb Wi-Fi o con `--desconectar` |
| B13 | 15 | P2 | T16 APK release (R8): instalar la release y repetir T04 (3 preguntas), T05 (3), T10 (1) |
| B14 | — | P2 | `wss://`, launcher propio: `docs/glass-ee2-setup.md` secciones 8 y 10 |

Al terminar:

```bash
cd glass && tools/glass-report.sh -l "$DIA/servidor.log"     # → $DIA/informe-AAAA-MM-DD-HHMM.md
```

---

## 3. Catálogo de pruebas

Convenciones: `$DIA`, `$IP` y `$YGLASS_TOKEN` son los de la [preparación](#1-preparación-la-víspera-en-el-mac).
Los comandos se lanzan desde `glass/`. Para seguir el log de la app durante una prueba:

```bash
adb logcat -v time | grep --line-buffered -E ' ([VDIWEF]/YG\.|E/AndroidRuntime)'   # todos los tags de la app son YG.*
```

### T01 · Instalación y diagnóstico

**Qué y por qué.** Comprobar que el dispositivo está limpio y autorizado: sin MDM, con espacio, la
hora bien y la Wi-Fi activa. Comprobar también que la app se instala con permisos y arranca. Sin
esto no se puede probar nada más.

**Preparación.** Servidor arrancado ([1.2](#12-servidor-real-con-log-en-archivo)) y dispositivo
por USB con la depuración autorizada.

**Pasos.**

```bash
tools/glass-doctor.sh | tee "$DIA/doctor-antes.txt"
./gradlew :app:assembleDebug
tools/glass-install.sh --token "$YGLASS_TOKEN"        # debug, URL autodetectada, logcat
```

**Medir.** Los ✘ y ⚠ del diagnóstico, que la instalación termine sin error y el tiempo hasta que
el HUD dice "listo · toca para hablar".

**Aceptación.**

- `glass-doctor.sh` termina con **0 problemas (✘)**. En la Glass, sin device owner y con
  `verifiedbootstate=green`.
- `glass-install.sh` instala, concede `CAMERA` y `RECORD_AUDIO` y lanza la app sin
  `AndroidRuntime: FATAL`.
- El HUD pasa a "listo" en **≤ 5 s** desde que se abre la app.

**Si falla.**

- MDM, bootloader o flasheo: `docs/glass-ee2-setup.md` secciones 11–13.
- `INSTALL_FAILED_UPDATE_INCOMPATIBLE`: `--reinstall`.
- Se queda en "conectando…": pasa a T03.
- Anota en el informe lo que el diagnóstico no pudo leer: `dumpsys device_policy`, zonas
  térmicas o el nombre de la interfaz Wi-Fi. Son preguntas abiertas del README.

### T02 · Touchpad, tap con dos dedos y botón de cámara

**Qué y por qué.** Todos los gestos pasan por `GlassGestureDetector` → `HudInput`, y solo se han
probado con el teclado del emulador. `TouchEnabledApplication` cambia cómo entrega el sistema el
deslizamiento hacia abajo.

**Preparación.** App delante, en IDLE. Opcional, para ver los eventos crudos del touchpad:
`adb shell getevent -lt`.

**Pasos.** Haz 10 veces cada gesto y anota lo que hace el HUD:

| Gesto | Qué debe pasar |
|---|---|
| Tap | Empieza a escuchar; otro tap envía. |
| Deslizar hacia abajo | Cancela o vuelve a IDLE. Fuera de una pregunta, dos veces seguidas sale de la app (en menos de 2,5 s). |
| Deslizar adelante / atrás | Con varias respuestas, pasa a la siguiente / anterior. |
| Tap con dos dedos | Entra o sale del modo escaneo. |
| Deslizar hacia arriba (×5) | Abre el teleprompter, o lo intercepta el sistema (anota qué pasa). |
| Botón de cámara (×5) | Hace lo mismo que un tap (`KEYCODE_CAMERA` → TAP). Mira si el sistema hace además una foto. |

**Medir.** Aciertos de 10 por gesto y acciones equivocadas (por ejemplo, un tap que se toma por
un deslizamiento).

**Aceptación.**

- Tap, abajo, adelante y atrás: **≥ 9/10** cada uno.
- Dos dedos: **≥ 8/10**.
- **0** acciones equivocadas.
- El botón de cámara llega a la app 5/5 y el sistema no abre su cámara.
- Deslizar hacia arriba: documentado (si lo intercepta el sistema, hay que buscar otro gesto para
  el teleprompter).

**Si falla.**

- No se reconocen deslizamientos o se confunden con taps: sube o baja
  `SWIPE_DISTANCE_THRESHOLD_PX` y `SWIPE_VELOCITY_THRESHOLD_PX` (100 px) en
  `app/src/main/kotlin/dev/yglasses/app/gesture/GlassGestureDetector.kt`. Con `getevent`, mira el
  rango de coordenadas del touchpad.
- Adelante y atrás invertidos: cambia la correspondencia en `gesture/HudInput.kt`.
- Abajo cierra la actividad: comprueba la meta-data `com.google.android.glass.TouchEnabledApplication`
  en `AndroidManifest.xml`.
- El botón de cámara no llega: mira si `dispatchKeyEvent` lo recibe (falta un log, ver
  [C11](#5-cambios-sugeridos-en-el-código-para-poder-medir)).

### T03 · Conexión y reconexión al cambiar de Wi-Fi

**Qué y por qué.** La app debe conectarse sola y recuperarse de los cortes. La reconexión usa
`OkHttpGlassLink` con `Backoff(initialMs=500, maxMs=10 000)` y ping cada 15 s. En un taller, cambiar
de punto de acceso o perder la Wi-Fi es lo normal.

**Preparación.** Dos redes que lleguen al Mac. Por ejemplo, la Wi-Fi de 5 GHz y la de 2,4 GHz del
mismo router, o un punto de acceso del móvil con el Mac conectado al mismo. En otra terminal:

```bash
tail -f "$DIA/servidor.log" | grep --line-buffered -E 'conectado|desconectado'
```

**Pasos.**

1. Configurar por QR: tap con dos dedos, apuntar al QR de configuración en la pantalla del Mac y
   tap para aceptar.
2. Hacer una pregunta (tap, hablar) y comprobar que contesta.
3. Anotar la hora y cambiar la Wi-Fi del dispositivo a la otra red: desde Ajustes, o en la Glass
   como en `docs/glass-ee2-setup.md` sección 4 (Android 8.1 no tiene `cmd wifi` para hacerlo por
   adb).
4. Cronometrar hasta "conectado desde" con la nueva IP en el log del servidor. Hacer una pregunta.
5. Apagar el router o el punto de acceso 30 s, volver a encenderlo y repetir la medida.
6. Parar el servidor (Ctrl+C) 20 s y arrancarlo otra vez.

**Medir.** Tiempo desde que el dispositivo tiene IP en la red nueva hasta la reconexión. Lo dan la
hora del log del servidor y el cronómetro, y en logcat `YG.Link`: "Conexión perdida …;
reintento N en M ms" y "Conectado a … en N ms (intento k)".

**Aceptación.**

- Conexión inicial ≤ **3 s** tras abrir la app.
- Reconexión ≤ **10 s** desde que hay red, en los tres casos. El backoff máximo es 10 s, así que
  más de 12 s es un fallo.
- La pregunta siguiente funciona **sin reiniciar la app**, y una pregunta en curso al cortar
  muestra "se perdió la conexión" en vez de quedarse pensando.

**Si falla.**

- Reconecta lento: baja `maxMs` en `client/src/main/kotlin/dev/yglasses/client/Backoff.kt`, o
  vuelve a conectar al recibir el aviso de red de Android (cambio en `:app`).
- No detecta el corte: baja `PING_INTERVAL_MS` en `OkHttpGlassLink.kt`.
- Con la IP del Mac cambiada, vuelve a generar el QR de configuración. Es mejor reservar la IP en
  el router.

### T04 · Latencia de punta a punta (texto + imagen)

**Qué y por qué.** Medir la latencia de la Wi-Fi real y la subida de la foto, sin el ruido del
micrófono. El extra `ask` lleva la foto del momento, igual que una pregunta por voz.

**Preparación.** App conectada y la cámara mirando algo con detalle, no una pared lisa.

**Pasos.**

```bash
tools/glass-bench-latency.sh -l "$DIA/servidor.log" -n 15 --hud -e wifi5
tools/glass-bench-latency.sh -l "$DIA/servidor.log" -n 15 --hud -e wifi24     # tras cambiar a 2,4 GHz
```

En el teléfono, repítelo también con el punto de acceso del móvil (`-e hotspot`), que es lo que
habría fuera de la oficina.

**Medir.** Lo hace el script: mediana, p90 y máximo de `hud_ms`, `ida_ms`, `total_ms` y cada
etapa, el tamaño del JPEG y la captura YUV→JPEG. Anota la intensidad de la Wi-Fi
(`adb shell dumpsys wifi | grep -m1 RSSI`).

**Aceptación** (Wi-Fi de 5 GHz, Gemini Flash-Lite):

- `hud_ms`: mediana **≤ 1,3 s** y p90 **≤ 2,5 s**. Ninguna sin respuesta en 15.
- `ida_ms` − `total_ms` (adb + intent + foto + subida): mediana **≤ 300 ms**.
- `capture()` YUV→JPEG: mediana **≤ 60 ms** en la Glass. JPEG entre 15 y 60 KB.

**Si falla.**

- `total_ms` alto con `vlm_first_token_ms` alto: es el modelo, no las gafas. Prueba otro
  `YGLASS_GEMINI_MODEL`, `YGLASS_GEMINI_THINKING=minimal` o el fallback
  (`YGLASS_GEMINI_FALLBACK_MODEL`, `YGLASS_VLM_HEDGE_MS=2500`).
- `ida_ms` − `total_ms` alto: es la red o la foto. Baja `jpegQuality` (70) en
  `capture/src/main/kotlin/dev/yglasses/capture/CameraFrameSource.kt` o la salida 640×360
  (`FrameMath.OUTPUT`), o prueba 5 GHz.
- `capture()` lento: mira el tamaño YUV elegido en logcat ("tamaño elegido …"). En el emulador
  elige 1280×720 porque la rotación de 90° descarta 640×480 (ver `FrameMath.chooseSize`).

### T05 · Ciclo de voz en silencio

**Qué y por qué.** Primera vez con micro real: `MicAudioSource` usa `VOICE_RECOGNITION` con NS, AGC
y AEC si existen. Hay que comprobar que Whisper entiende la voz captada por el dispositivo y la
latencia completa por voz.

**Preparación.** Habitación tranquila (≤ 40 dB(A) en el sonómetro). Mira en logcat qué efectos se
activan ("NoiseSuppressor activado", "sin efectos de audio disponibles"). En otra terminal:

```bash
tools/glass-bench-latency.sh -l "$DIA/servidor.log" --voz --hud -n 10 -e voz-silencio
```

**Pasos.** Con la cámara mirando a la mesa, haz estas 10 preguntas con tap, habla y calla. Dilas
a ritmo normal, sin tocar más:

1. ¿Qué estoy viendo?
2. ¿De qué color es esta caja?
3. Lee el texto de la etiqueta.
4. ¿Cuántos tornillos hay en la mesa?
5. ¿Qué modelo de rodamiento es este?
6. Traduce este cartel al inglés.
7. ¿Está bien conectado este cable?
8. Describe lo que hay delante de mí.
9. ¿Qué pone en la pantalla?
10. ¿Dónde está el filtro hidráulico?

**Medir.**

- El script da `stt_ms`, `total_ms` y `hud_ms`, y el CSV guarda cada transcripción.
- **Frases exactas**: compara las transcripciones con la lista, sin mayúsculas ni puntuación.
  `glass-report.sh` las pone en una tabla.
- Cuántas terminan en "no te entendí" o "no te oí". El servidor registra las transcripciones
  vacías (`empty_transcript`, con `speech=false` si no oyó voz): `glass-report.sh` las cuenta.

**Aceptación.**

- **≥ 8/10 frases exactas** (WER ≤ 15 %) y 0 "no te oí".
- `stt_ms` mediana **≤ 700 ms** (`small` en MPS).
- `hud_ms` mediana **≤ 1,5 s** y p90 **≤ 2,5 s** (latencia de voz + imagen después de callar).

**Si falla.**

- Muchas palabras mal: `YGLASS_WHISPER_MODEL=small` si estaba en `base`, o revisa
  `YGLASS_WHISPER_PROMPT` (vocabulario) en `server/yglass_server/stt.py`.
- Audio muy bajo (transcripciones vacías, "no te oí"): el AGC no está. Habla más cerca o baja
  `absoluteSpeechDb` en `SpeechEndpointer` (T06).
- `stt_ms` alto: `YGLASS_WHISPER_DEVICE=mps`, o `base` a cambio de precisión (tabla en
  `server/README.md`).

### T06 · Fin de voz (`SpeechEndpointer`)

**Qué y por qué.** El detector por energía de `glass/core/src/main/kotlin/dev/yglasses/core/SpeechEndpointer.kt`
decide cuándo has terminado de hablar. Sus valores por defecto nunca se han probado con un micro
real:

| Parámetro | Valor | Efecto |
|---|---|---|
| `speechMarginDb` | 12 dB | Cuánto por encima del ruido cuenta como voz. |
| `silenceMarginDb` | 6 dB | Por debajo de ruido + este margen cuenta como silencio. |
| `minSpeechMs` | 150 | Voz seguida mínima para dar por empezada el habla. |
| `silenceMs` | 1000 | Silencio seguido para terminar. |
| `noSpeechTimeoutMs` | 6000 | Sin voz en este tiempo → "no te oí". |
| `maxMs` | 15 000 | Corte duro. |
| `absoluteSpeechDb` | −45 dBFS | Suelo para considerar voz en silencio digital. |
| `noiseWindowMs` | 2000 | Ventana para estimar el ruido (mínimo). |

**Preparación.** scrcpy en el Mac y grabación de QuickTime de la ventana de scrcpy con el micro del
Mac ([1.4](#14-herramientas)). Sin vídeo, usa el cronómetro (±0,2 s) y repite más veces.

**Pasos.**

1. **Retardo de fin de voz**: 10 frases cortas. Para cada una, en el vídeo, mide del último sonido
   de tu voz (en la onda de audio) al fotograma en que el HUD pasa a "pensando…".
2. **Pausas naturales**: 10 frases con una pausa de ~0,5 s en medio, como "Dime… qué pone en esta
   etiqueta". ¿Corta antes de terminar?
3. **Sin hablar**: tap y silencio. Debe salir "no te oí · toca para hablar" a los 6 s. Hazlo 3
   veces.
4. **Frase larga**: 12–14 s hablando seguido. No debe cortar antes de terminar ni pasar de 15 s.

**Medir.** Del vídeo, el retardo (mediana y máximo), los cortes prematuros y los tiempos de "no te
oí". No hay log de las decisiones del detector (ver
[C2](#5-cambios-sugeridos-en-el-código-para-poder-medir)).

**Aceptación.**

- Fin de voz detectado **≤ 1,2 s** tras callar (mediana) y **≤ 1,5 s** (máximo).
- **0/10 cortes** con pausas de 0,5 s.
- "No te oí" a los **6 ± 0,5 s**, 3/3.
- La frase larga no se corta.

**Si falla.** Cambia los valores por defecto del constructor de `SpeechEndpointer` (o pasa una
fábrica en `AssistantController(..., endpointer = { SpeechEndpointer(it, silenceMs = …) })` en
`app/src/main/kotlin/dev/yglasses/app/AppGraph.kt`). Ejecuta `./gradlew :core:test`, reinstala con
`tools/glass-install.sh --build --no-server` y repite **solo** el paso que falló.

| Síntoma | Ajuste |
|---|---|
| Corta en las pausas | `silenceMs` 1000 → 1300 |
| Tarda en cerrar (> 1,2 s) con silencio de verdad | `silenceMs` 1000 → 800 (vigila los cortes) |
| No detecta la voz ("no te oí" hablando) | `speechMarginDb` 12 → 9; `absoluteSpeechDb` −45 → −50 |
| Toma golpes o roces como voz | `minSpeechMs` 150 → 250 |
| Con ruido no termina nunca (se va a 15 s) | `silenceMarginDb` 6 → 9 (ver T08) |

Cada iteración obliga a recompilar (~1–2 min). Por eso [C2](#5-cambios-sugeridos-en-el-código-para-poder-medir)
propone poder cambiar estos valores con extras de adb.

### T07 · Foto: orientación, nitidez y exposición

**Qué y por qué.** `CameraFrameSource` gira el fotograma según `SENSOR_ORIENTATION` (90° en el
emulador; en la EE2 se espera 0°), recorta el centro a 16:9 y lo pasa a 640×360. Si la foto sale
girada, el modelo contesta mal y los EAN no se leen.

**Preparación.** La hoja "ARRIBA ↑" (72 pt) y el párrafo en 24 pt. En logcat,
`YG.CameraFrameSource`: "cámara N: orientación X°, tamaño elegido W×H de […]", "fps de AE",
"cámara abierta en N ms".

**Pasos.**

1. Anota la orientación y el tamaño elegido del log.
2. Mira la hoja "ARRIBA ↑" a 1 m y pregunta (por voz o
   `adb shell "am start -n dev.yglasses/.MainActivity --es ask 'Sin interpretar: ¿la palabra ARRIBA se ve derecha, girada a un lado o al revés?'"`).
3. Repite con la cabeza recta y ladeada 20°.
4. **Nitidez**: el párrafo de 24 pt a 50 cm y a 1 m: "Lee el texto de la hoja", 5 veces cada
   distancia.
5. **Exposición al abrir**: cierra la app, ábrela y pregunta en el primer segundo. Compara el
   tamaño del primer `capture()` con los siguientes en logcat: un JPEG oscuro o borroso pesa mucho
   menos.
6. **Encuadre**: ¿el recorte 16:9 coincide con lo que miras? Pon un objeto en el borde del campo
   de visión y pregunta si se ve.

**Medir.** Respuestas correctas, orientación del log y tamaños del JPEG.

**Aceptación.**

- La orientación es correcta **5/5** en la Glass. En el teléfono, se espera girada (ver A6).
- El texto de 24 pt se lee bien a 50 cm **≥ 4/5**.
- La primera foto tras abrir no sale oscura: su tamaño es ≥ 70 % de la mediana.
- La cámara se abre en **≤ 500 ms**.

**Si falla.**

- Girada: la rotación sale de `SENSOR_ORIENTATION` en `CameraFrameSource.kt` (líneas ~130–147) y
  se aplica en `FrameMath.yuvToNv21` / `normalizeRotation`. Para la EE2, fija la rotación o suma
  la rotación de la pantalla (ver [C5](#5-cambios-sugeridos-en-el-código-para-poder-medir)).
- Oscura al abrir: espera a que converja la AE antes de la primera captura (descartar N
  fotogramas en `CameraFrameSource`) o sube `CAMERA_WAIT_MS` en `AssistantController`.
- Borrosa: sube `jpegQuality` (70 → 85) o la salida a 1280×720 (`FrameMath.OUTPUT`), a costa de
  subida y latencia (repite T04).
- Encuadre: `FrameMath.centerCrop`.

### T08 · Voz con ruido

**Qué y por qué.** El uso real es en un taller o en un almacén. Whisper `small` tenía un WER del
32 % con ruido a 15 dB de SNR en el Mac; aquí se mide con el micro y el NS del dispositivo, y si el
detector de fin de voz aguanta.

**Preparación.** Ruido de cafetería o de taller en un altavoz a **65 dB(A)** medidos en la
posición de la cabeza (el habla normal a 30 cm ronda los 60–65 dB(A)).

```bash
tools/glass-bench-latency.sh -l "$DIA/servidor.log" --voz --hud -n 10 -e voz-ruido65
```

**Pasos.** Las mismas 10 frases de T05. Si da tiempo, repite con 75 dB(A).

**Medir.** Frases exactas, "no te entendí", si el fin de voz llega solo o se va a los 15 s
(cronómetro) y `hud_ms`.

**Aceptación** a 65 dB(A):

- **≥ 6/10 frases exactas** (WER ≤ 30 %).
- Fin de voz automático en **≥ 9/10**: ninguna se va a 15 s.
- Fin de voz **≤ 1,5 s** de mediana.

**Si falla.**

- No termina: `silenceMarginDb` 6 → 9 en `SpeechEndpointer`, o el ruido no es estacionario y
  `noiseWindowMs` (2000) tendría que ser mayor.
- Muchas palabras mal: comprueba en logcat que `NoiseSuppressor` está activado. Prueba `small` si
  estaba en `base` y amplía `YGLASS_WHISPER_PROMPT` con el vocabulario del sitio.

### T09 · TTS (voz de las respuestas)

**Qué y por qué.** La voz se sintetiza en el dispositivo con el `TextToSpeech` de Android. No se
sabe si la EE2 trae un motor, ni si habla español.

**Pasos.**

```bash
adb shell settings get secure tts_default_synth
adb shell pm list packages | grep -iE 'tts|speech|svox|pico|espeak'
adb logcat -d -s YG.Speaker          # "TTS en es_ES", "TTS sin español…" o "Motor de TTS no disponible"
```

Haz 3 preguntas y escucha: ¿habla, en español y se entiende? Cronometra cuánto pasa desde que la
respuesta sale en el HUD hasta que empieza la voz. Repite con 65 dB(A) de ruido.

**Aceptación.**

- Hay motor y habla **español**.
- Empieza **≤ 0,5 s** después de que salga la respuesta.
- Se entiende con 65 dB(A) a volumen máximo.
- Deslizar hacia abajo la corta al momento.

**Si falla.**

- Sin motor: instalar uno sin conexión (RHVoice o eSpeak NG). Es una descarga: decide antes de
  dónde se baja.
- Sin español: `AndroidSpeaker` usa el idioma por defecto. Cambia la voz en
  `app/src/main/kotlin/dev/yglasses/app/tts/AndroidSpeaker.kt`.
- Lenta o rápida: `setSpeechRate` en el mismo archivo.
- Volumen: `adb shell media volume --stream 3 --set 15` (el rango depende del dispositivo).

### T10 · Escaneo (QR en pantalla y papel, EAN-13, Data Matrix, Code 128)

**Qué y por qué.** Ya se han medido los tiempos de decodificación (1–16 ms), pero no la cámara
real: enfoque, distancia y resolución de 640×360 para un EAN pequeño. `ScanSession` analiza una
foto cada 300 ms, a fondo una de cada tres, y se rinde a los 20 s.

**Preparación.** La hoja de códigos y el QR en la pantalla del Mac. En logcat, `YG.Scan`:
"código EAN-13 (N ms) a M ms de entrar en el escaneo, K fotos: …" y, en nivel D, "foto WxH:
JPEG→luminancia … ZXing …".

**Pasos.** Para cada código, 5 intentos: tap con dos dedos, apuntar y cronometrar hasta que sale
la ficha. Mide también la distancia útil (más cerca y más lejos que lee).

| Código | Distancias |
|---|---|
| QR de configuración en la pantalla del Mac | 30–60 cm |
| QR en papel (3 y 6 cm) | 20–50 cm |
| EAN-13 a tamaño nominal y al 150 % | 10–30 cm, horizontal |
| EAN-13 en vertical | 15 cm |
| Data Matrix (3 y 6 cm) | 15–40 cm |
| Code 128 | 15–30 cm |

**Medir.** Aciertos de 5, tiempo hasta el resultado, distancias límite y lecturas falsas.

**Aceptación.**

- QR (pantalla y papel): **5/5** en ≤ **1,5 s**.
- EAN-13 nominal y Data Matrix de 3 cm: **≥ 4/5** en ≤ **3 s**.
- **0 lecturas falsas.** Un EAN con dígitos equivocados es grave: el inventario mostraría otro
  producto.
- El EAN-13 en vertical: anótalo. Indica si la rotación de la foto es correcta: ZXing lee mejor
  las barras horizontales en la imagen.

**Si falla.**

- No lee EAN pequeños: hace falta más resolución para escanear, por ejemplo un `capture()` de
  1280×720 solo en el modo escaneo (`CameraFrameSource`, `output`), o más análisis a fondo
  (`hardEvery` 3 → 1 en `app/src/main/kotlin/dev/yglasses/app/scan/ScanSession.kt`, a costa de
  CPU).
- Lento: `intervalMs` 300 → 200 en `ScanSession`.
- No enfoca de cerca: anota la distancia mínima. Puede que la EE2 tenga foco fijo.

### T11 · Inventario

**Qué y por qué.** Ficha del producto al escanear y ajuste de stock en dos pasos. Interesa la
latencia HTTP real y que los dos pasos protejan de los roces del touchpad.

**Preparación.** Inventario de ejemplo cargado ([1.3](#13-hoja-de-códigos-impresa)).

**Pasos.**

1. Escanear `2020000000020` (bajo mínimo, en ámbar), `2010000000052` (agotado, en rojo),
   `YG-KIT-0001` (Data Matrix) y `2990000000019` (no existe).
2. En el rodamiento: deslizar adelante ("Retirar 1"), tap y comprobar "Retirado 1 · quedan 6", y
   en el servidor:
   `curl -H "Authorization: Bearer $YGLASS_TOKEN" http://$IP:8000/api/inventory/2020000000020`.
3. Seleccionar y esperar 8 s: la selección debe caducar.
4. Con la Wi-Fi cortada, escanear: "Sin conexión con el servidor" y tap para reintentar.

**Medir.** Con el cronómetro, el tiempo desde la lectura hasta la ficha y desde el tap hasta
"Retirado". No hay log de tiempos HTTP (ver [C12](#5-cambios-sugeridos-en-el-código-para-poder-medir)).

**Aceptación.**

- Ficha en **≤ 1 s** tras la lectura.
- Ajuste confirmado en **≤ 1 s**.
- 4/4 casos con el color y el texto correctos.
- Ningún cambio de stock sin el tap de confirmación.
- La ubicación se lee de un vistazo (ver también T14).

**Si falla.**

- Lento: mira la red (T04) y la base de datos (`YGLASS_INVENTORY_DB`).
- Tamaños de letra: `app/src/main/res/layout/inventory_card.xml` (ubicación 30 sp, resto
  10–17 sp).
- Caducidad: `selectionTimeoutMs` en `inventory/InventoryController.kt`.

### T12 · Teleprompter leyendo de verdad

**Qué y por qué.** Mientras se lee, el micro transmite sin parar con transcripción parcial (ventana
de 4 s cada 0,8 s) y `ReadingTracker` estima por qué palabra se va. Hasta ahora solo se ha probado
con `say` y con parciales simulados.

**Preparación.**

```bash
adb shell am start -n dev.yglasses/.MainActivity --es teleprompter cambio-filtro-hidraulico
adb logcat -v time -s YG.Teleprompter:V   # "parcial «…» → posición/total (tipo, puntuación)"
```

**Pasos.**

1. Lee el guion en voz alta, a ritmo normal, durante 2 min.
2. Sáltate un párrafo entero y sigue leyendo.
3. Repite una frase dos veces.
4. Para 10 s en silencio. Tap para pausar y otro tap para reanudar.
5. Si da tiempo, repite con 65 dB(A) de ruido.

**Medir.**

- Retraso de la línea resaltada frente a lo que lees, en líneas o segundos (vídeo de scrcpy o a
  ojo).
- Saltos hacia delante equivocados.
- Tiempo en resincronizar tras el salto de párrafo.
- `stt_ms` de los parciales: línea `parciales … stt_ms_p50=… stt_ms_p90=…` del servidor al acabar
  cada escucha (y cada parcial con `YGLASS_LOG_PARTIALS=1`).

**Aceptación.**

- Retraso **≤ 1 línea** (~1,5 s) casi siempre.
- **0 saltos** hacia delante de más de una línea en los 2 min.
- Resincroniza tras saltar un párrafo en **≤ 5 s**.
- No avanza solo en silencio.

**Si falla.**

- Retraso: los parciales tardan. Usa `base` en CPU para el teleprompter (ver `server/README.md`)
  o baja `window_ms` / `partial_interval_ms` en el `listen_start` de
  `app/src/main/kotlin/dev/yglasses/app/teleprompter/TeleprompterController.kt` (`sendListenStart`).
- Saltos falsos: sube `matchThreshold` (0,7) en `ReadingTracker.Config`
  (`core/.../teleprompter/ReadingTracker.kt`).
- No resincroniza: baja `matchThreshold` o el coste de `gap`.
- Letra: `TeleprompterView.LINE_SP` (21 sp) y `TeleprompterController.CHARS_PER_LINE` (32).

### T13 · Pausa en segundo plano

**Qué y por qué.** Al salir de primer plano la app suelta la cámara, el micro y la conexión (y el
teleprompter, igual). Si no lo hace, gasta batería, calienta e impide que otras apps usen la
cámara.

**Pasos.** Con logcat de `YG.CameraFrameSource`, `YG.MicAudioSource` y `YG.Link` y el log
del servidor a la vista:

1. App en IDLE: sal con `adb shell input keyevent KEYCODE_HOME` (en la Glass, también con el gesto
   del sistema).
2. Mientras escucha (tras un tap): sal igual.
3. En el teleprompter: sal igual.
4. Vuelve a abrir la app en cada caso.

Para confirmar que la cámara está libre: `adb shell dumpsys media.camera | grep -iA3 'client'`.

**Aceptación.**

- En **≤ 2 s**: "cámara cerrada", "grabación parada y AudioRecord liberado" (si grababa) y
  "desconectado" en el servidor.
- Sin el proceso de la app en `dumpsys media.camera`.
- Al volver, "listo" en **≤ 3 s**, y el teleprompter vuelve en pausa.
- 0 cuelgues.

**Si falla.** `MainActivity.onStop` → `HudViewModel.onBackground` → `Pausable.pause()`
(`AppGraph.kt`) y `TeleprompterMode.onBackground`.

### T14 · Legibilidad del HUD

**Qué y por qué.** El prisma de la Glass no es una pantalla: el contraste depende de la luz de
fondo. Los tamaños actuales (`app/src/main/res/values/dimens.xml`) son: respuesta 21 sp (se reduce
hasta 14 sp si no cabe), transcripción 14 sp, estado 11 sp y error 17 sp; teleprompter 21 sp; en
inventario, la ubicación 30 sp y las etiquetas 10–12 sp.

**Preparación.** Una respuesta conocida de 3 líneas:
`adb shell "am start -n dev.yglasses/.MainActivity --es ask 'Repite exactamente: El filtro de retorno está en la estantería B dos, nivel tres.'"`.
Anota los lux. Comprueba el brillo: `adb shell settings get system screen_brightness`.

**Pasos.** En tres situaciones —interior (300–500 lux), exterior a la sombra y contraluz o sol
directo, mirando a una ventana o al cielo—:

1. Lee la respuesta en voz alta de un vistazo, en menos de 2 s.
2. Lee la línea de estado ("listo · toca para hablar").
3. Lee la ficha de inventario: ubicación y stock.
4. Lee el teleprompter (3 líneas).

**Medir.** Errores de lectura por elemento y situación, y si hace falta entornar los ojos o
taparse.

**Aceptación.**

- Interior: todo legible a la primera, **10/10**.
- Sombra exterior: respuesta, ubicación y teleprompter **≥ 9/10**.
- Contraluz: respuesta y ubicación **≥ 7/10**. El estado de 11 sp puede fallar, pero anótalo.

**Si falla.**

- Sube el tamaño en `dimens.xml` (`hud_text_answer` 21 → 24 sp, `hud_text_status` 11 → 13 sp).
  Si cambia lo que cabe por línea, ajusta en el servidor `YGLASS_HUD_CHARS_PER_LINE` (34) y
  `YGLASS_HUD_MAX_LINES` (3): la app no envía `hello` con su capacidad (ver
  [C14](#5-cambios-sugeridos-en-el-código-para-poder-medir)).
- Colores grises (`hud_hint` #9A9A9A, `hud_status_dim` #8A8A8A en `values/colors.xml`): más
  claros.
- Brillo: `adb shell settings put system screen_brightness 255` para probar. En la app sería
  `WindowManager.LayoutParams.screenBrightness`.

### T15 · Batería y temperatura

**Qué y por qué.** Mientras la app está delante, la cámara está abierta a ~15 fps (el asistente la
abre al arrancar para tener la foto al instante). A eso se suman la pantalla encendida
(`FLAG_KEEP_SCREEN_ON`), la Wi-Fi y, en el teleprompter, el micro transmitiendo sin parar.
800 mAh dan para poco, y el módulo está junto a la sien.

**Preparación.** Batería ≥ 90 %, adb por Wi-Fi ([1.5](#15-adb-por-wi-fi-para-la-batería)) y
la temperatura de la habitación anotada. Mejor en la cabeza o sobre la mesa (anótalo: cambia la
temperatura).

**Pasos.**

```bash
# Uso típico: una pregunta cada 90 s durante 30 min
tools/glass-bench-battery.sh -s <IP>:5555 --perfil tipico -m 30
# Streaming continuo: teleprompter abierto 30 min (pon un audio leyendo cerca, p. ej. say -f guion.txt en bucle)
tools/glass-bench-battery.sh -s <IP>:5555 --perfil streaming -m 30
# Opcionales: cámara abierta sin preguntas, y la línea base sin la app
tools/glass-bench-battery.sh -s <IP>:5555 --perfil reposo -m 15
tools/glass-bench-battery.sh -s <IP>:5555 --perfil nada -m 15
# Sin adb Wi-Fi: arranca, desconecta el cable y recoge al final
tools/glass-bench-battery.sh --perfil tipico -m 30 --desconectar
tools/glass-bench-battery.sh --recoger
```

Al final de cada perfil, toca la zona de la sien y valora el calor: frío, templado, caliente o
molesto.

**Medir.** El script da el consumo en %/h (regresión del nivel), la autonomía, los mA (con 800 mAh
en la Glass), la temperatura de la batería y de la zona térmica más caliente, `thermalservice` (si
existe; en API 27 suele no existir) y la CPU media de la app.

**Aceptación** (Glass):

- `tipico`: **≤ 45 %/h** (≥ 2 h 10 min de autonomía).
- `streaming`: **≤ 60 %/h**.
- Batería **≤ 42 °C** y zona térmica más caliente ≤ 60 °C.
- Ningún estado térmico de estrangulamiento.
- Calor en la sien: como mucho "templado".

**Si falla.**

- Si `reposo` gasta casi lo mismo que `tipico`, la culpa es la cámara siempre abierta. Ábrela
  solo al empezar a escuchar: `AssistantController.start` abre `frames.open()`; la recomendación
  está en el comentario de `CameraFrameSource`. Cuesta 0,3–0,5 s más de latencia (repite T04).
- Baja `TARGET_FPS` (15) en `CameraFrameSource.kt`.
- En el teleprompter, sube `partial_interval_ms` (menos CPU en el servidor, no en las gafas) o
  manda el audio en trozos más grandes (`MicAudioSource.CHUNK_MS`, 100).

### T16 · APK release (R8)

**Qué y por qué.** La release está reducida con R8 y solo se ha comprobado con análisis
estático. La serialización, la reflexión y JUL pueden romperse al minimizar.

**Pasos.**

```bash
tools/glass-install.sh --release --build --reinstall --token "$YGLASS_TOKEN"
tools/glass-bench-latency.sh -l "$DIA/servidor.log" -n 3 -e release
```

Además, 3 preguntas por voz, un QR, un EAN con ficha, el teleprompter 30 s y salir y volver a la
app.

**Aceptación.** Todo igual que en debug y **0** `AndroidRuntime: FATAL`. Si algo se rompe, la
traza se desofusca con el `mapping.txt` de la release (README raíz, "Releases").

---

## 4. Plantilla de resultados

Copia esta sección en `$DIA/resultados.md` y rellénala. `glass-report.sh` la incluye en el
informe.

```markdown
# Resultados · <fecha> · <dispositivo> (<serial>)

Servidor: Whisper <modelo>/<dispositivo> · VLM <modelo> · Wi-Fi <SSID, banda, RSSI> · sala <dB(A)>, <lux>

| ID | Prueba | Umbral | Medido | ✔/✘ | Ajuste hecho / notas |
|---|---|---|---|---|---|
| T01 | Diagnóstico e instalación | 0 ✘ · "listo" ≤ 5 s | | | |
| T02 | Tap / abajo / adelante / atrás | ≥ 9/10 cada uno, 0 equivocados | | | |
| T02 | Dos dedos · botón de cámara · arriba | ≥ 8/10 · 5/5 · documentado | | | |
| T03 | Conexión inicial · reconexión (Wi-Fi, router, servidor) | ≤ 3 s · ≤ 10 s | | | |
| T04 | Texto + imagen `hud_ms` (5 GHz) | mediana ≤ 1,3 s · p90 ≤ 2,5 s | | | |
| T04 | `ida_ms − total_ms` · `capture()` | ≤ 300 ms · ≤ 60 ms | | | |
| T05 | Voz en silencio: frases exactas | ≥ 8/10 | | | |
| T05 | Voz + imagen `hud_ms` · `stt_ms` | mediana ≤ 1,5 s, p90 ≤ 2,5 s · ≤ 700 ms | | | |
| T06 | Fin de voz tras callar | mediana ≤ 1,2 s · máx ≤ 1,5 s | | | |
| T06 | Cortes con pausas · "no te oí" · frase larga | 0/10 · 6 ± 0,5 s · sin corte | | | |
| T07 | Orientación · texto 24 pt a 50 cm · primera foto | 5/5 · ≥ 4/5 · ≥ 70 % del tamaño | | | |
| T08 | Ruido 65 dB(A): frases · fin de voz automático | ≥ 6/10 · ≥ 9/10 | | | |
| T09 | TTS: motor en español · retardo | sí · ≤ 0,5 s | | | |
| T10 | QR pantalla/papel · EAN-13 · Data Matrix · falsas | 5/5 ≤ 1,5 s · ≥ 4/5 ≤ 3 s · ≥ 4/5 · 0 | | | |
| T11 | Ficha · ajuste · casos | ≤ 1 s · ≤ 1 s · 4/4 | | | |
| T12 | Teleprompter: retraso · saltos · resincronización | ≤ 1 línea · 0 · ≤ 5 s | | | |
| T13 | Pausa: liberar · volver | ≤ 2 s · ≤ 3 s | | | |
| T14 | Legibilidad interior · sombra · contraluz | 10/10 · ≥ 9/10 · ≥ 7/10 | | | |
| T15 | Batería `tipico` · `streaming` | ≤ 45 %/h · ≤ 60 %/h | | | |
| T15 | Temperatura batería · zona · sien | ≤ 42 °C · ≤ 60 °C · ≤ templado | | | |
| T16 | Release (R8) | igual que debug, 0 FATAL | | | |

## Preguntas abiertas resueltas

- SENSOR_ORIENTATION de la EE2: …
- Tamaños YUV que ofrece la cámara: …
- Efectos de audio disponibles (NS/AGC/AEC): …
- Motor de TTS: …
- Deslizar hacia arriba: …
- `dumpsys device_policy` / zonas térmicas / interfaz Wi-Fi legibles sin root: …
```

---

## 5. Cambios sugeridos en el código para poder medir

Revisión del código del 17-dic-2026. Ninguno es imprescindible para el primer día: el plan
funciona sin ellos. Pero varios convierten mediciones con cronómetro o vídeo en una línea de log.
Están ordenados por cuánto ayudan. La sesión de telemetría MQTT toca `glass/core`, `glass/client`,
`glass/app` y `server/`, así que C1, C9 y C6–C8 pueden solaparse con ella.

| # | Archivo | Qué falta | Propuesta |
|---|---|---|---|
| C1 | `glass/core/src/main/kotlin/dev/yglasses/core/AssistantController.kt` | **Ningún log.** La latencia que pinta el HUD (`latencyMs`) no se registra. Tampoco se mide en el dispositivo el tiempo hasta el primer `answer_delta`, que es cuando el usuario ve algo. Nada marca cuándo empezó la escucha ni cuándo decidió el detector. | Inyectar `log: (String) -> Unit`, como hace `TeleprompterController`, y registrar por pregunta (tag `YG.Assistant`): `listen_start`, decisión del detector con ms, ms de audio enviado, bytes de la foto y ms de captura, `listen_end`, primer `answer_delta` (ms), `answer` (ms) y errores. Con eso, `glass-bench-latency.sh` podría leerlo todo del logcat. **✅ Hecho: `log` inyectado en `AssistantController`; líneas `pregunta n=… inicio|detector|enviada|respuesta|error|cancelada` en `YG.Assistant`, con `primer_delta_ms`, `respuesta_ms` (la del HUD), `total_ms`, foto y audio.** |
| C2 | `glass/core/.../SpeechEndpointer.kt` y `glass/app/.../AppGraph.kt` | No se puede ver por qué decide el detector, y cambiar un umbral obliga a recompilar. | (a) Resumen por pregunta: ruido estimado (dBFS), pico, ms de inicio de voz, ms de silencio al decidir y decisión. (b) En debug, extras `ep_speech_db`, `ep_silence_db`, `ep_silence_ms`, `ep_min_speech_ms` y `ep_no_speech_ms` guardados en preferencias y usados por la fábrica `endpointer` de `AppGraph`. Así T06 se ajusta sin compilar. **✅ Hecho: `SpeechEndpointer.summary()` (línea `detector` por pregunta) y `SpeechEndpointer.Config`; extras `ep_*` en todas las builds, guardados en preferencias.** |
| C3 | `AssistantController.kt` (flujo de audio) o `glass/capture/.../MicAudioSource.kt` | No hay forma de obtener el audio real del micro. | Extra de debug `dump_audio=true`: guarda el PCM de la última pregunta como WAV en `getExternalFilesDir()`. Sirve para escuchar el micro con NS/AGC, pasarlo por `server/tools/bench_stt.py` y ajustar `SpeechEndpointer` sin conexión con audio real de la Glass. **✅ Hecho (debug): `dump_audio=true` → `files/debug/ultima-pregunta.wav` (`DebugCaptureLink`).** |
| C4 | `AssistantController.sendFreshFrame` o `glass/capture/.../CameraFrameSource.kt` | No se puede ver la foto que se envía (orientación, nitidez, exposición): T07 depende de preguntárselo al modelo. | Extra de debug `dump_frame=true`, que guarda el último JPEG en `getExternalFilesDir()` (`adb pull`). En el servidor, la alternativa es `YGLASS_SAVE_FRAMES=<dir>` en `session.py`. **✅ Hecho (debug): `dump_frame=true` → `files/debug/ultima-foto.jpg`.** |
| C5 | `glass/capture/.../CameraFrameSource.kt` (~l. 138) | Gira solo según `SENSOR_ORIENTATION`. En un teléfono con la actividad fija en horizontal, la foto sale girada 90° (afecta a la Fase A, no a la Glass). En el emulador elige YUV 1280×720 porque, girado, 640×480 no cubre 640×360, y eso encarece la conversión (15–48 ms en el emulador). | Restar la rotación de la pantalla: `(sensor − rotaciónPantalla + 360) % 360` para la cámara trasera. Registrar también los ms hasta el primer fotograma tras `open()`, la luminancia media de cada `capture()` (para ver la AE) y los fps reales. **✅ Hecho: `FrameMath.frameRotation` (pantalla y, para giros de 180°, acelerómetro); log de ms hasta el primer frame, luminancia, fps y giro en cada foto.** |
| C6 ✅ | `server/yglass_server/session.py` (`_run`) | La línea de log de cada respuesta no lleva `used_image`, la edad ni el tamaño de la foto, ni los ms de audio. Las **transcripciones vacías no se registran**: solo se envían a las gafas. | **Hecho.** La línea de respuesta acaba en `used_image=… frame_bytes=… frame_age_ms=… audio_ms=…` (el prefijo no cambia). Nuevas líneas `empty_transcript audio_ms=… stt_ms=…` y `fallo en el pipeline: Excepción stage=… text=…`. Ver `server/README.md` → "Logs para medir". |
| C7 ✅ | `server/yglass_server/session.py` y `stt.py` | No se registran `listen_start` ni `listen_end`. No hay medida objetiva del retardo de fin de voz. | **Hecho.** Líneas `listen_start` y `listen_end audio_ms=…`. Con faster-whisper, la respuesta y el dictado llevan `speech_end_ms` (fin de la última voz según el VAD Silero, sin relleno) y `trailing_silence_ms` (el `fin_voz_ms` de esta propuesta: silencio que esperó el detector de las gafas). `glass-report.sh` hace la tabla. |
| C8 ✅ | `server/yglass_server/app.py` (`logging.basicConfig(level=INFO)`) | El nivel de log es fijo. Los parciales del teleprompter se registran en DEBUG y no se ven, así que no hay `stt_ms` de parciales en T12. | **Hecho.** `YGLASS_LOG_LEVEL` (por defecto `INFO`); resumen `parciales n=… stt_ms_p50=… stt_ms_p90=…` en INFO al acabar cada escucha con parciales, y cada parcial en INFO con `YGLASS_LOG_PARTIALS=1`. Sin log a archivo propio: en macOS ya rota `deploy/macos/run.sh`. |
| C9 | `glass/client/.../OkHttpGlassLink.kt` | Registra "Conexión perdida … reintento", pero **no la conexión conseguida** ni cuánto tardó. | `log("Conectado a $url en N ms (intento k)")`. T03 se mediría con logcat en lugar de con el log del servidor y el cronómetro. **✅ Hecho: `YG.Link` "Conectado a … en N ms (intento k)", sin el token.** |
| C10 | `glass/app/.../tts/AndroidSpeaker.kt` | Sin `UtteranceProgressListener` no se puede medir el retardo del TTS (T09). Además, el tag `AndroidSpeaker` no es `YG.*`. | `onStart` / `onDone` / `onError` con ms desde `speak()`, y tag `YG.Speaker`. **✅ Hecho: `UtteranceProgressListener`, tag `YG.Speaker`.** |
| C11 | `glass/app/.../gesture/GlassGestureDetector.kt` y `MainActivity.dispatchKeyEvent` | No se registran los gestos reconocidos ni los descartados, así que ajustar los umbrales de 100 px en T02 es a ciegas. Tampoco se registran las teclas (botón de cámara). | Log de debug por gesto: tipo, dx, dy, velocidad, duración y dedos, también para los toques que no llegan a gesto; y las teclas recibidas. **✅ Hecho: `YG.Gesture` (nivel D), gestos, descartes y teclas.** |
| C12 | `glass/app/.../inventory/InventoryClient.kt` | No registra los tiempos de las peticiones HTTP (T11). | Log por petición: método, código, ms y bytes (`YG.Inventory`). **✅ Hecho: `YG.Inventory`.** |
| C13 | `glass/app/.../HudViewModel.kt` (escaneo) | Registra los ms de decodificación de cada foto, pero no el **tiempo desde que se entra en el modo escaneo hasta la lectura**, que es lo que nota el usuario (T10). | Añadir los ms desde el inicio del escaneo y el número de fotos analizadas a la línea "código … (N ms)". **✅ Hecho: `YG.Scan` "… a M ms de entrar en el escaneo, K fotos".** |
| C14 | `glass/core/.../Protocol.kt` (`ClientMessage.Hello`, sin usar) | La app **nunca envía `hello`**: el servidor corta a 3 × 34 por su configuración, no por lo que cabe en el HUD. Si T14 obliga a subir la letra, hay que tocar la app y `YGLASS_HUD_CHARS_PER_LINE` a la vez. El servidor tampoco sabe qué cliente ni qué versión se conecta. | Enviar `Hello(client = "glass-ee2/<versionName>", maxLines, charsPerLine)` al conectar, con los valores sacados de `dimens.xml`. **✅ Hecho: `HudMetrics` mide la vista; `hello` una vez por sesión (el emulador da 3 × 39).** |
| C15 | Tags de log | Se mezclan `YG.*` con `AndroidSpeaker`, `HudViewModel`, `Teleprompter` y `OkHttpGlassLink`. `glass-install.sh` y los scripts tienen que listarlos uno a uno. | Unificar en `YG.*`. `OkHttpGlassLink` usa JUL con `-keepnames`: cambiar el nombre del logger con cuidado. **✅ Hecho: todos los tags son `YG.*`; `OkHttpGlassLink` recibe un `log` con `YG.Link`. Scripts actualizados.** |
| C16 | `MainActivity.kt` (extras) | Sin `reset` por adb, las preguntas repetidas del banco llevan historial. Sin un extra de audio, la latencia con STT no se puede medir de forma reproducible. | Extra `reset=true`, que envía `reset`. Extra de debug `ask_audio=<ruta WAV>`, que reproduce un WAV por el mismo camino que el micro (`listen_start` → PCM → detector → `listen_end`) para hacer un banco de voz sin hablar. **✅ Hecho: `reset=true` (todas las builds) y `ask_audio=<WAV>` (debug).** |
| C17 | `AssistantController.start` (`frames.open()`) | La cámara está abierta todo el tiempo que la app está delante: es el mayor consumo probable (T15). Para compararlo hay que recompilar. | Opción de debug "cámara solo al escuchar" (abrir en `startListening`/`ask` y cerrar tras `capture()`), para medir con `glass-bench-battery.sh` las dos estrategias sobre la misma APK. **✅ Hecho: `camera_mode=on_demand` (todas las builds). En el emulador, +~120 ms con `ask`, 0 con voz (`glass/README.md`).** |
