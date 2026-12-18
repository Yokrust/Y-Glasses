# Guía completa del proyecto Y-Glasses

> **Para quién es este documento:** para cualquier persona o agente de IA que llegue al proyecto
> sin contexto. Explica qué es Y-Glasses, cómo funciona por dentro, cómo ponerlo en marcha, qué
> está hecho y verificado, qué decisiones se tomaron (y con qué datos), qué problemas conocidos hay
> y qué sigue.
>
> **Estado a 17-dic-2026:** el software está completo para una primera versión y probado en
> emulador, simulador web y CI, pero **nunca se ha ejecutado en hardware real** (ni teléfono ni
> gafas). Ese es el siguiente paso.
>
> Si eres un agente de IA, lee también [`AGENTS.md`](../AGENTS.md): reglas de trabajo en este repo.

## Índice

1. [Resumen en un minuto](#1-resumen-en-un-minuto)
2. [Contexto: el dispositivo y el objetivo](#2-contexto-el-dispositivo-y-el-objetivo)
3. [Estado actual](#3-estado-actual)
4. [Arquitectura y funcionamiento](#4-arquitectura-y-funcionamiento)
5. [Estructura del repositorio](#5-estructura-del-repositorio)
6. [El servidor en detalle](#6-el-servidor-en-detalle)
7. [La app de las gafas en detalle](#7-la-app-de-las-gafas-en-detalle)
8. [El protocolo](#8-el-protocolo)
9. [Ponerlo en marcha desde cero](#9-ponerlo-en-marcha-desde-cero)
10. [Pruebas e integración continua](#10-pruebas-e-integración-continua)
11. [Decisiones técnicas y datos medidos](#11-decisiones-técnicas-y-datos-medidos)
12. [Problemas conocidos y trampas](#12-problemas-conocidos-y-trampas)
13. [Historial del desarrollo](#13-historial-del-desarrollo)
14. [Qué sigue](#14-qué-sigue)
15. [Cómo trabajar en el proyecto](#15-cómo-trabajar-en-el-proyecto)
16. [Glosario](#16-glosario)
17. [Mapa de documentos](#17-mapa-de-documentos)

---

## 1. Resumen en un minuto

**Y-Glasses** convierte unas **Google Glass Enterprise Edition 2** (descatalogadas en 2023) en un
**cliente ligero de IA**. Las gafas no piensan: capturan voz e imagen, las envían por WebSocket a un
**servidor "cerebro"** en un ordenador de la red local y muestran la respuesta en su pantalla
(HUD) de 640×360, además de leerla en voz alta.

El servidor transcribe la voz con **Whisper**, pregunta a un modelo de visión (**Gemini**, u
**Ollama** en local) con la última foto y devuelve una respuesta de como mucho 3 líneas. Objetivo de
latencia: **< 1,5 s** de punta a punta.

Además del asistente por voz, la app tiene **escaneo de códigos** (QR, códigos de barras, Data
Matrix) conectado a un **inventario**, un **teleprompter** que avanza siguiendo tu voz y un **HUD de
telemetría** que muestra alertas de un broker MQTT.

| Pieza | Tecnología | Carpeta |
|---|---|---|
| App de las gafas | Kotlin, Android 8.1 (API 27), Gradle multimódulo | [`glass/`](../glass/README.md) |
| Servidor | Python 3.13, FastAPI, uv | [`server/`](../server/README.md) |
| Protocolo | WebSocket: JSON + binarios (JPEG, PCM16) | [`docs/protocolo.md`](protocolo.md) |
| Plan original | PDF con la visión, specs y hoja de ruta | `Proyecto Google Glass Enterprise Edition 2 - Plan y Arquitectura.pdf` |

---

## 2. Contexto: el dispositivo y el objetivo

### 2.1 Google Glass EE2

| Característica | Valor | Consecuencia para el diseño |
|---|---|---|
| Sistema | Android 8.1 AOSP (API 27), **sin Google Play Services** | `minSdk 27`; nada de librerías que dependan de Play Services |
| Actualizable | **No.** Los drivers del prisma, touchpad y térmico solo existen para 8.1; una GSI moderna deja la pantalla en negro | La app se adapta a 8.1; no se intenta subir de versión |
| SoC / memoria | Snapdragon XR1, 3 GB RAM, 32 GB | Todo lo pesado (STT, visión) se hace **en el servidor** |
| Pantalla | Prisma de **640×360**; el **negro puro (#000000) se ve transparente** | HUD con fondo negro, texto blanco/ámbar/verde, ≤ 3 líneas |
| Entrada | Touchpad lateral (tap, deslizar), botón de cámara, 3 micrófonos | Gestos mapeados en `GlassGestureDetector` |
| Cámara | 8 MP | Se envía una foto JPEG de 640×360 con cada pregunta |
| Batería | 800 mAh, **45–60 min** en streaming continuo | Se sueltan cámara/micro/conexión en segundo plano |
| Soporte oficial | Terminó el 15-sep-2023 | Las imágenes oficiales daban HTTP 403 el 17-dic-2026 (ver §12) |

### 2.2 Objetivo (del plan original)

Una **terminal periférica** de cómputo espacial: las gafas capturan y muestran; un ordenador de la red
local hace la inferencia. Módulos que pide el plan y su estado:

| Módulo del plan | Estado |
|---|---|
| Agente multimodal (voz + visión, respuestas de 2–3 líneas, TTS) | ✅ Hecho |
| Teleprompter reactivo que sigue la voz | ✅ Hecho |
| HUD pasivo de telemetría (MQTT, scripts remotos) | ✅ Hecho |
| Escaneo de QR / códigos de barras / Data Matrix | ✅ Hecho (ZXing en las gafas) |
| Integración con inventario (PostgreSQL / REST) | ✅ Hecho (SQLite por defecto, PostgreSQL opcional) |
| Búsqueda visual inversa (indexación vectorial de piezas) | ⏳ Pendiente |
| Batería externa y clip impreso en 3D | ⏳ Pendiente (necesita medir el pod real) |
| Mando / anillo Bluetooth | ⏳ Casi gratis: la app ya responde a teclado; falta documentarlo |
| Launcher propio, root, CAs actualizadas | ✅ Launcher opcional y Network Security Config; root **no** se necesita |
| Fases 1–4 de la hoja de ruta (entorno, servidor IA, HUD, pruebas en teléfono) | ✅ 1–3; ⏳ 4 (falta el teléfono) |

---

## 3. Estado actual

### 3.1 Qué funciona y dónde se ha verificado

| Funcionalidad | Emulador | Simulador web | CI | Hardware real |
|---|---|---|---|---|
| Pregunta por texto (`ask`) con foto → respuesta en el HUD | ✅ | ✅ | ✅ (tests) | ⏳ |
| Pregunta por voz con fin de voz automático | ⚠️ solo el caso "nadie habla" (el micro del emulador graba silencio) | ✅ con el micro del Mac | ✅ (tests) | ⏳ |
| Reconexión automática y pausa en segundo plano | ✅ | — | ✅ | ⏳ |
| Escaneo de códigos (QR de configuración, EAN-13) | ✅ (con imágenes inyectadas) | — | ✅ | ⏳ |
| Ficha de inventario con ajuste de stock | ✅ | ✅ (consulta) | ✅ | ⏳ |
| Teleprompter | ✅ (con parciales inyectados) | ✅ con voz real | ✅ | ⏳ |
| Telemetría MQTT (alerta, panel, reconocer) | ✅ con Mosquitto | — | ✅ | ⏳ |
| APK release con R8 | ✅ (pregunta, guiones, telemetría) | — | ✅ | ⏳ |
| Servidor en Docker | — | — | ✅ (imágenes construidas y `compose up`) | — |

### 3.2 Números

- **Tests:** servidor **136**; app **259** (`:core` 57, `:client` 45, `:capture` 28, `:scanner` 22,
  `:app` 107). Un test se omite a propósito: `RealServerIT`, que solo corre con `YGLASS_IT_URL`.
- **CI:** `server`, `android` y `server-docker` en verde en GitHub Actions. `release` aún no se ha
  ejecutado nunca: solo corre al crear una etiqueta `v*`.
- **APK:** debug ~5,7 MB; release (R8) ~1,1 MB.
- **Latencia medida en un Mac M4** (voz + imagen, Whisper `base` en CPU + Gemini 3.1 Flash-Lite):
  1,0–1,7 s, mediana ~1,4 s; Gemini tiene picos ocasionales de 4–5 s.

### 3.3 Lo que solo se puede comprobar con hardware

Voz real con micrófono (ruido, umbrales del fin de voz), orientación y nitidez de la cámara, lectura
de códigos impresos, touchpad y tap con dos dedos, si la EE2 trae motor TTS en español, batería y
temperatura, latencia por Wi-Fi real y legibilidad del prisma. Todo esto está organizado en
[`docs/plan-pruebas-hardware.md`](plan-pruebas-hardware.md) (16 pruebas con umbrales).

---

## 4. Arquitectura y funcionamiento

### 4.1 Vista general

```mermaid
flowchart LR
    subgraph G["Glass EE2 · app Android (glass/)"]
        MIC["Micrófono<br/>PCM16 16 kHz"]
        CAM["Cámara<br/>JPEG 640×360"]
        PAD["Touchpad / teclas"]
        HUD["HUD 640×360"]
        TTS["TTS de Android"]
        ZX["ZXing<br/>(escaneo local)"]
    end

    subgraph S["Servidor · FastAPI (server/)"]
        WS["WebSocket /ws"]
        STT["Whisper<br/>(faster-whisper)"]
        VLM["VLM<br/>Gemini · Ollama"]
        MEM["Memoria corta<br/>(3 turnos)"]
        API["REST<br/>/api/inventory · /api/scripts"]
        TEL["Puente MQTT"]
        DB[("SQLite /<br/>PostgreSQL")]
        SIM["Simulador web /"]
    end

    GEM["Gemini API<br/>(Google)"]
    BRK["Broker MQTT"]

    MIC & CAM --> WS
    WS --> STT --> VLM --> WS
    VLM <--> MEM
    VLM -. "HTTPS" .-> GEM
    WS --> HUD & TTS
    ZX --> API --> DB
    BRK --> TEL --> WS
    SIM -. "mismo protocolo" .-> WS
```

Principios:

- **Cliente ligero.** Las gafas solo capturan, muestran y deciden gestos. Todo modelo (STT, visión)
  corre en el servidor. La única "inteligencia" local es el escaneo de códigos (ZXing, 1–16 ms) y
  el detector de fin de voz por energía, porque ambos son baratos y ahorran latencia.
- **Un WebSocket por gafa** con mensajes JSON de control y mensajes binarios de audio e imagen.
- **El servidor solo envía texto.** La voz la sintetiza Android en las gafas (ahorra ancho de banda).
- **Todo es opcional en el servidor**: sin configuración usa backends *mock*, así que se puede probar
  todo el flujo sin modelos ni claves.

### 4.2 Qué pasa en una pregunta por voz

```mermaid
sequenceDiagram
    actor U as Usuario
    participant A as App (AssistantController)
    participant S as Servidor (Session)
    participant W as Whisper
    participant G as Gemini
    U->>A: tap (touchpad)
    A->>S: listen_start {sample_rate: 16000}
    loop cada 100 ms mientras habla
        A->>S: 0x02 + PCM16
    end
    Note over A: SpeechEndpointer: 1 s de silencio tras hablar → fin
    A->>S: 0x01 + JPEG (foto actual)
    A->>S: listen_end
    S->>W: audio completo
    W-->>S: texto (~0,3–0,4 s)
    S->>A: transcript {text}
    S->>G: texto + foto + memoria
    G-->>S: respuesta en streaming
    S->>A: answer_delta… (se va pintando)
    S->>A: answer {lines ≤ 3, text, timings, model}
    A->>U: HUD + TTS
```

Detalles importantes:

- **Orden:** el audio y la foto se envían **antes** que `listen_end`; el WebSocket conserva el orden.
- **La foto** se toma en el momento de enviar (cámara ya abierta, ~25 ms). Si es más vieja de 10 s,
  el servidor no la usa.
- **El servidor corta** la respuesta a 3 líneas de 34 caracteres (`hud.py`) y quita markdown.
- **Cancelar** (deslizar hacia abajo) envía `cancel`; las respuestas que lleguen tarde se ignoran.

### 4.3 Fases del asistente (`AssistantController`)

```mermaid
stateDiagram-v2
    [*] --> OFFLINE
    OFFLINE --> IDLE: conectado (ready)
    IDLE --> LISTENING: tap
    LISTENING --> THINKING: tap o fin de voz
    LISTENING --> IDLE: nadie habla en 6 s ("no te oí")
    THINKING --> ANSWER: answer
    THINKING --> ERROR: error / sin transcripción
    ANSWER --> LISTENING: tap
    ERROR --> LISTENING: tap
    LISTENING --> IDLE: cancelar
    THINKING --> IDLE: cancelar
    IDLE --> OFFLINE: conexión perdida
    LISTENING --> OFFLINE: conexión perdida
    THINKING --> OFFLINE: conexión perdida
```

### 4.4 Modos de la app

| Modo | Cómo se entra | Qué hace |
|---|---|---|
| Asistente | (por defecto) | Pregunta por voz o texto con foto; historial de respuestas como tarjetas |
| Escaneo | Tap con dos dedos / tecla `S` / `--ez scan true` | ZXing sobre fotos cada ~300 ms; clasifica URL, configuración de Y-Glasses, Wi-Fi, producto o texto |
| Inventario | Al escanear un código de producto | Consulta `GET /api/inventory/{código}`; muestra ubicación y stock; ajuste ±1 con selección + confirmación |
| Teleprompter | Deslizar arriba / tecla `T` / `--es teleprompter <id>` | Micro continuo con transcripción parcial; `ReadingTracker` estima la palabra leída y avanza el guion |
| Telemetría | Siempre activa si el servidor tiene MQTT; panel con pulsación larga / `M` | Alertas superpuestas (con voz) y panel de avisos; tap reconoce la alerta |

---

## 5. Estructura del repositorio

```
Y-Glasses/
├── README.md                    Portada: qué es, arranque rápido, CI
├── AGENTS.md                    Reglas para agentes de IA (y personas) que trabajen en el repo
├── Proyecto Google Glass … .pdf Plan original (visión, specs, hoja de ruta)
├── .github/workflows/           CI: server.yml, android.yml, server-docker.yml, release.yml
├── docs/
│   ├── GUIA-PROYECTO.md         ← este documento
│   ├── protocolo.md             Protocolo WebSocket v1 (referencia normativa)
│   ├── plan-pruebas-hardware.md Plan del primer día con teléfono y con gafas (T01–T16)
│   ├── glass-ee2-setup.md       Comprar, configurar, instalar y diagnosticar una EE2
│   └── recursos-comunidad.md    Repos públicos sobre la EE2 y sus licencias
├── server/                      Servidor "cerebro" (Python)
│   ├── yglass_server/
│   │   ├── app.py               FastAPI: /ws, /health, simulador, routers; main()
│   │   ├── session.py           Estado y pipeline de cada conexión (STT → VLM → HUD)
│   │   ├── stt.py               Whisper (faster-whisper) y mock
│   │   ├── vlm.py               Gemini, Ollama, mock y HedgedVLM (fallback)
│   │   ├── hud.py               Limpieza de markdown y corte a N líneas
│   │   ├── config.py            Settings desde variables YGLASS_* y .env
│   │   ├── inventory.py         API /api/inventory (SQLite / PostgreSQL)
│   │   ├── teleprompter.py      API /api/scripts (guiones)
│   │   ├── telemetry.py         Puente MQTT → eventos telemetry
│   │   ├── logfmt.py            YGLASS_LOG_LEVEL y líneas clave=valor para medir
│   │   ├── paths.py             Rutas por defecto de data/ y scripts/ (YGLASS_HOME o cwd)
│   │   └── static/sim.html      Simulador web de las gafas
│   ├── tests/                   pytest (136)
│   ├── tools/                   bench_stt, bench_vlm, bench_partial, inventory_seed, mqtt_demo
│   ├── scripts/                 Guiones de ejemplo del teleprompter
│   ├── deploy/                  launchd (macOS) y systemd (Linux)
│   ├── Dockerfile, docker-compose.yml
│   └── .env.example             Plantilla de configuración (el .env real está en .gitignore)
└── glass/                       App Android
    ├── core/                    Kotlin/JVM: contratos, protocolo, AssistantController,
    │                            SpeechEndpointer, ReadingTracker (teleprompter)
    ├── client/                  Kotlin/JVM: OkHttpGlassLink, ProtocolCodec, HttpScriptSource
    ├── capture/                 Android: CameraFrameSource (Camera2), MicAudioSource
    ├── scanner/                 Kotlin/JVM: CodeScanner (ZXing) y clasificación del contenido
    ├── app/                     Android: HUD, gestos, TTS, modos (scan, inventory,
    │                            teleprompter, telemetry), AppGraph, MainActivity
    ├── tools/                   env.sh, emulator.sh, glass-doctor/install/bench/report, config-qr.py
    └── docs/screenshots/        Capturas del HUD
```

---

## 6. El servidor en detalle

Documentación de referencia: [`server/README.md`](../server/README.md) (todas las variables,
herramientas y despliegue).

### 6.1 Endpoints

| Ruta | Tipo | Para qué |
|---|---|---|
| `/ws` | WebSocket | El protocolo de las gafas (ver §8). Con `YGLASS_TOKEN`, exige `?token=` |
| `/health` | GET | Estado: versión, STT, VLM, visión, telemetría. **No pide token** |
| `/` | GET | Simulador web de las gafas |
| `/api/scripts`, `/api/scripts/{id}` | GET | Guiones del teleprompter (`YGLASS_SCRIPTS_DIR`) |
| `/api/inventory/{código}` | GET | Ficha de producto (404 si no existe) |
| `/api/inventory/{código}/adjust` | POST | `{"delta": ±n}`; 409 si el stock quedaría negativo; atómico |
| `/api/inventory?q=` | GET | Búsqueda |

Las rutas `/api/*` usan el mismo token (`?token=` o `Authorization: Bearer`).

### 6.2 Backends

| Función | Opciones | Por defecto | Recomendado |
|---|---|---|---|
| STT | `mock`, `faster-whisper` | `mock` | `faster-whisper` con `base` en CPU (o `small` en `mps` si importa la precisión; ver §11) |
| VLM | `mock`, `ollama`, `gemini` | `mock` | `gemini` con `gemini-3.1-flash-lite` y `thinkingLevel=minimal` |
| Fallback VLM | `YGLASS_GEMINI_FALLBACK_MODEL` | desactivado | p. ej. `gemini-3.5-flash-lite`, con `YGLASS_VLM_HEDGE_MS=1200` |
| Inventario | SQLite, PostgreSQL | SQLite en `server/data/` | — |
| Telemetría | MQTT (extra `mqtt`) | desactivada | — |

### 6.3 Configuración mínima de producción (`server/.env`)

```dotenv
YGLASS_STT=faster-whisper
YGLASS_VLM=gemini
GEMINI_API_KEY=…            # nunca se sube al repo
YGLASS_TOKEN=…              # obligatorio si escucha en la LAN
YGLASS_HOST=0.0.0.0         # solo si las gafas se conectan por red
```

Extras de Python: `uv sync --extra whisper` (y `--extra mqtt`, `--extra postgres` si se usan).
**Ojo:** `uv sync` deja instalados *solo* los extras que se le pasan (ver §12).

### 6.4 Despliegue

- **macOS:** `server/deploy/macos/install.sh` crea un LaunchAgent (arranque al iniciar sesión,
  reinicio si se cae). `--dry-run` muestra lo que haría; `--lan` exige token. Se revierte con
  `uninstall.sh`. **Aún no se ha instalado en el Mac del proyecto** (pendiente de decisión).
- **Linux:** `server/deploy/linux/yglasses.service` (systemd) o Docker (`docker compose up -d`),
  verificado en CI.

---

## 7. La app de las gafas en detalle

Documentación de referencia: [`glass/README.md`](../glass/README.md).

### 7.1 Módulos y contratos

Los módulos solo se comunican a través de las interfaces de
[`glass/core/.../Contracts.kt`](../glass/core/src/main/kotlin/dev/yglasses/core/Contracts.kt). Eso
permitió desarrollarlos en paralelo y probarlos con *fakes*.

| Interfaz (en `:core`) | Implementación real | Módulo |
|---|---|---|
| `GlassLink` (conexión) | `OkHttpGlassLink`: WebSocket, reconexión con backoff exponencial + jitter (0,5 s → 10 s), ping 15 s | `:client` |
| `FrameSource` (cámara) | `CameraFrameSource`: Camera2 con `ImageReader` YUV continuo; `capture()` → JPEG 640×360 en ~25 ms | `:capture` |
| `AudioSource` (micro) | `MicAudioSource`: `AudioRecord` 16 kHz mono, trozos de 100 ms, NS/AGC/AEC si existen | `:capture` |
| `Speaker` (voz) | `AndroidSpeaker`: `TextToSpeech`, español si existe; no falla si no hay motor | `:app` |
| `Assistant` (lo que ve la UI) | `AssistantController` envuelto en `RealAssistant` (`AppGraph.kt`) | `:core` / `:app` |

La costura de integración es **`AppGraph.createAssistant()`**: el único sitio donde se decide qué
implementación se usa (hay un `FakeAssistant` para probar la UI sin servidor).

### 7.2 Piezas clave de lógica

- **`AssistantController`** (`:core`): máquina de estados de §4.3. Hilo único (Main). Espera hasta
  1 s a que la cámara se abra para que la primera pregunta también lleve foto.
- **`SpeechEndpointer`** (`:core`): fin de voz por energía. Ruido de fondo = mínimo de energía de los
  últimos 2 s; voz = ruido + 12 dB durante ≥ 150 ms; fin = 1 s de silencio; sin voz en 6 s → reposo;
  tope 15 s. Funciona aunque se hable desde el primer instante.
- **`ReadingTracker`** (`:core/teleprompter`): alineamiento difuso de transcripciones parciales con
  el guion (tolera acentos, errores de Whisper, saltos y repeticiones; nunca retrocede por ruido).
  97,9 % de los parciales a ±3 palabras de la posición real en 905 parciales de prueba.
- **`CodeScanner`** (`:scanner`): ZXing; pasada rápida siempre y pasada a fondo (`TRY_HARDER`) una de
  cada tres fotos. Los códigos de barras solo se aceptan si dos fotos dan el mismo texto (ZXing a
  veces lee un EAN erróneo con dígito de control válido).

### 7.3 Gestos

| Gesto en el touchpad | Tecla (emulador) | Acción |
|---|---|---|
| Tap | Espacio / Enter | Empezar a escuchar / enviar; en una alerta, marcarla como vista |
| Deslizar hacia abajo | Esc / Atrás | Cancelar / salir del modo; dos veces seguidas en reposo cierra la app |
| Deslizar adelante / atrás | → / ← | Historial de respuestas; en inventario, elegir retirar/añadir; en teleprompter, frase siguiente/anterior |
| Tap con dos dedos | `S` | Modo escaneo |
| Deslizar hacia arriba | `T` | Teleprompter |
| Mantener pulsado | `M` | Panel de telemetría |
| Botón de cámara | — | Igual que tap |

### 7.4 Extras de adb (pruebas y configuración)

| Extra | Ejemplo | Efecto |
|---|---|---|
| `server_url` | `--es server_url ws://192.168.1.50:8000/ws?token=XXX` | Cambia y guarda la URL del servidor |
| `ask` | `--es ask '¿Qué estoy viendo?'` | Pregunta por texto (sin micro). Si aún no hay conexión, se envía al conectar |
| `scan` | `--ez scan true` | Entra en modo escaneo |
| `teleprompter` | `--es teleprompter cambio-filtro-hidraulico` | Abre un guion (`lista` o `--ez teleprompter true` para elegir) |
| `scan_test_payload` / `scan_test_format` | `--es scan_test_payload 2010000000045 --es scan_test_format EAN_13` | **Solo debug:** inyecta un código en el decodificador real |
| `teleprompter_partial` | `--es teleprompter_partial 'texto leído'` | **Solo debug:** inyecta una transcripción parcial |

Todos se lanzan con `adb shell "am start -n dev.yglasses/.MainActivity <extra>"` (entre comillas,
o `adb shell` partirá el texto por los espacios).

### 7.5 Ciclo de vida y energía

`MainActivity.onStop` → `HudViewModel.onBackground()` → `Pausable.pause()`: cierra cámara, micro y
WebSocket. Al volver (`onStart`) se reconecta y reabre la cámara (~7 ms). Verificado en el emulador.
En las gafas, apagar la pantalla o quitárselas cuenta como "salir de primer plano".

### 7.6 Build release

R8 con reglas para kotlinx.serialization y OkHttp; firma desde `glass/keystore.properties` o
variables `YG_KEYSTORE_*` (si no hay, usa la clave debug y avisa). `network_security_config.xml`
permite `ws://` en la LAN y confía en CAs de usuario (para `wss://` autofirmado). Hay un launcher
propio (`HomeLauncher`) **desactivado** por defecto.

---

## 8. El protocolo

Referencia normativa: [`docs/protocolo.md`](protocolo.md). Resumen:

| Dirección | Mensajes |
|---|---|
| Gafas → servidor (binario) | `0x01` + JPEG · `0x02` + PCM16 LE mono |
| Gafas → servidor (JSON) | `hello`, `listen_start` (opcional `partial`, `mode`, `window_ms`, `partial_interval_ms`), `listen_end`, `ask`, `cancel`, `reset`, `ping`, `telemetry_ack` |
| Servidor → gafas (JSON) | `ready`, `transcript`, `transcript_partial`, `answer_delta`, `answer` (con `model` y `timings`), `error`, `pong`, `telemetry`, `telemetry_snapshot`, `telemetry_acked` |

**Regla de oro:** el protocolo solo crece con **campos o mensajes opcionales**; los clientes
ignoran lo que no conocen (`ignoreUnknownKeys = true` en `ProtocolCodec`). Así una app vieja sigue
funcionando con un servidor nuevo y viceversa.

---

## 9. Ponerlo en marcha desde cero

### 9.1 Requisitos (probado en macOS, Apple Silicon)

| Herramienta | Versión usada | Para qué |
|---|---|---|
| uv | 0.11 | Python 3.13 y dependencias del servidor |
| JDK | 17 | Gradle / AGP |
| Android SDK (Homebrew `android-commandlinetools`) | `platforms;android-37.2`, `build-tools;36.1.0`, `emulator`, `system-images;android-27;default;arm64-v8a` | Compilar y emular |
| Gradle | wrapper 9.9.4 (incluido) | — |
| Espacio libre | ≥ 8 GB | El emulador exige ~7,4 GB libres para su partición de datos |
| Opcional | Ollama, Mosquitto, Docker | VLM local, pruebas de telemetría, despliegue |

### 9.2 Servidor

```bash
cd server
uv sync                                   # dependencias básicas
uv run yglass-server                      # http://127.0.0.1:8000 con backends mock
# con modelos reales:
cp .env.example .env                      # y rellena GEMINI_API_KEY
uv sync --extra whisper                   # + --extra mqtt / --extra postgres si los usas
uv run yglass-server
uv run python tools/inventory_seed.py     # 20 productos de ejemplo para el inventario
```

Abre `http://127.0.0.1:8000/` para el **simulador web** (webcam + micro del ordenador, HUD real).

### 9.3 App en el emulador

```bash
cd glass
source tools/env.sh                       # JAVA_HOME y ANDROID_HOME
tools/emulator.sh                         # crea el AVD glass_ee2 (640×360, API 27) y arranca
./gradlew installDebug
adb shell am start -n dev.yglasses/.MainActivity
adb shell "am start -n dev.yglasses/.MainActivity --es ask '¿Qué estoy viendo?'"
```

Dentro del emulador el Mac es `10.0.2.2` (URL por defecto `ws://10.0.2.2:8000/ws`).

### 9.4 Teléfono o gafas reales

Sigue [`docs/glass-ee2-setup.md`](glass-ee2-setup.md) (compra, adb, Wi-Fi, instalación con
`glass/tools/glass-install.sh`) y después [`docs/plan-pruebas-hardware.md`](plan-pruebas-hardware.md).
Para un teléfono basta con activar la depuración USB y usar `glass-install.sh`.

---

## 10. Pruebas e integración continua

| Qué | Comando | Resultado actual |
|---|---|---|
| Servidor | `cd server && uv run pytest` | 136 ✅ |
| App (JVM) + APKs | `cd glass && source tools/env.sh && ./gradlew test :app:assembleDebug :app:assembleRelease` | 259 ✅ (1 omitido a propósito) |
| Cámara y micro en emulador | `./gradlew :capture:connectedDebugAndroidTest` | 5 ✅ (al integrar `:capture`) |
| Scripts | `bash -n`, `shellcheck`, `actionlint` | ✅ |

Workflows (`.github/workflows/`):

| Workflow | Disparador | Qué hace |
|---|---|---|
| `server.yml` | cambios en `server/**` | `uv sync --locked` + pytest (sin `.env`, sin Gemini) |
| `android.yml` | cambios en `glass/**` | tests + APK debug y release; artefactos `apk-release`, `apk-debug`, `r8-mapping` |
| `server-docker.yml` | cambios en `server/**` | construye las imágenes (básica y con Whisper), hadolint, `compose up`, systemd |
| `release.yml` | etiqueta `v*` | GitHub Release con la APK, su `.sha256` y el mapping de R8 |

Herramientas de medida: `server/tools/bench_stt.py` (WER y latencia de Whisper),
`bench_vlm.py` (latencia de punta a punta), `bench_partial.py` (parciales del teleprompter),
`glass/tools/glass-bench-latency.sh` y `glass-bench-battery.sh` (en dispositivo).

---

## 11. Decisiones técnicas y datos medidos

| Decisión | Por qué | Datos |
|---|---|---|
| **Cliente ligero** (todo el cómputo en el servidor) | Android 8.1 congelado, XR1 y 800 mAh no dan para modelos locales | — |
| **WebSocket con JSON + binarios** en vez de WebRTC | Más simple de implementar y depurar en Android 8.1 y en Python; suficiente para fotos sueltas y audio | — |
| **Gemini 3.1 Flash-Lite con `thinkingLevel=minimal`** | El más rápido y estable de los Flash disponibles | Mediana ~0,9 s con imagen; los Flash completos daban 503/timeouts; Flash-Lite con *thinking* por defecto ~6 s |
| No **Ollama `gemma3:4b`** por defecto | Procesar la imagen tarda demasiado en un M4 | ~4,5 s solo de *prefill* de la imagen; no se reaprovecha entre peticiones |
| **Fallback con *hedging*** (opcional) | Absorber los picos de 4–5 s de Gemini | Si no hay primer token en 1,2 s, lanza otro modelo en paralelo |
| **Whisper `base` en CPU por defecto** | Latencia baja y no depende de la GPU | WER 18,1 % limpio / 48 % con ruido; ~370 ms |
| `small` en **MPS** como opción | Un tercio menos de errores | WER 10,9 % / 32 % con ruido; ~590 ms (total ~1,7 s, por encima del objetivo) |
| **`temperature=0`** en Whisper | Los reintentos con más temperatura costaban ~1 s y no mejoraban | 1264 ms → 287 ms en una frase corta |
| **`initial_prompt` con vocabulario** del dominio | Mejora 1–2 puntos de WER sin coste | — |
| **Prompt estricto + 60 tokens** de tope | Que la respuesta quepa en 3 líneas sin "…" | Generación ~1,3 s → ~0,3–0,5 s |
| **TTS en las gafas** | Ahorra ancho de banda y latencia | — |
| **Fin de voz por energía** en las gafas (no en el servidor) | Ahorra un viaje de red y no necesita modelos | Ver §7.2 |
| **Views + ViewBinding**, no Compose | Más ligero para un HUD de texto en un XR1 | — |
| **Gradle multimódulo con contratos** | Desarrollo en paralelo sin pisarse y tests JVM con *fakes* | 4 rondas de sesiones paralelas integradas sin conflictos serios |
| **Telemetría: una alerta por episodio** | Una CPU alta generaba una alerta con voz cada 5 s | La alerta se actualiza mientras el tópico siga en `alert` |
| **Teleprompter con ventana deslizante** (4 s cada 800 ms) | El coste no crece con la duración de la lectura | ~400 ms por parcial con el Mac libre; ~850 ms con el Mac cargado |
| **Sin root** | No es necesario y el desbloqueo en la EE2 no está garantizado | Las CAs se resuelven con Network Security Config en la propia app |

---

## 12. Problemas conocidos y trampas

| Problema | Detalle | Qué hacer |
|---|---|---|
| **`uv sync` borra extras** | `uv sync --extra mqtt` desinstala `whisper` si no se pasa también | Pasar siempre todos: `uv sync --extra whisper --extra mqtt` |
| **El emulador se cierra** con el micro del Mac activo | `adb emu avd hostmicon` sin permiso de micrófono de macOS → el emulador se cierra al grabar en continuo | Dejarlo en `hostmicoff`. Para probar voz real, usar el simulador web o un teléfono |
| **Espacio en disco del emulador** | Exige 1,2 × la partición de datos (6 GiB → ~7,4 GB libres) y reescribe `disk.dataPartition.size` si se baja | Liberar espacio; no tocar `config.ini` |
| **Una pulsación perdida** tras `am start` | Visto dos veces en el emulador, no reproducible | Repetir la tecla; no afecta al uso normal |
| **`adb shell` parte el texto** | `--es ask texto con espacios` llega truncado | Entrecomillar todo el comando: `adb shell "am start … --es ask '…'"` |
| **Acciones de GitHub sin etiqueta mayor** | `astral-sh/setup-uv@v10` no existe (solo `v10.4.2`) | Comprobar etiquetas con `git ls-remote --tags` antes de usarlas |
| **Imágenes oficiales de la EE2** | Las descargas de Google daban HTTP 403 el 17-dic-2026 | Comprar unidades con la build original y sin MDM (ver `glass-ee2-setup.md`) |
| **Whisper en frases cortas** | `base` confunde frases breves ("¿Qué animal es este?" → "que hay animal y ciste") | La imagen suele compensarlo; `small` en MPS si molesta |
| **Picos de Gemini** | 4–5 s ocasionales | Activar el fallback (`YGLASS_GEMINI_FALLBACK_MODEL`) |
| **Privacidad** | Con Gemini, cada pregunta e imagen va a Google | Usar Ollama si no es aceptable (más lento) |
| **Python en checkouts nuevos** | uv podía elegir 3.12 | Resuelto: `server/.python-version` fija `3.13` |
| **Rutas por defecto de `data/` y `scripts/`** | Dependían de dónde se instalara el paquete | Resuelto: cuelgan de `YGLASS_HOME` o del directorio de trabajo (`server/` en local, launchd y systemd; `/app` en Docker). Arrancar desde otra carpeta usa la `data/` y `scripts/` de esa carpeta |

---

## 13. Historial del desarrollo

Todo el desarrollo se hizo el **17-dic-2026**, en una sesión principal que coordinó varias rondas de
sesiones paralelas (cada una dueña de unos archivos concretos, en su propia rama, integradas después
en `main`).

| Etapa | Qué se hizo | Commits clave |
|---|---|---|
| 0. Análisis | Lectura del PDF, relevamiento de repos de la comunidad | `4becd4f` |
| 1. Servidor (Fase 2) | FastAPI + WebSocket, Whisper, Gemini/Ollama, simulador web | `d106e5a` |
| 2. Latencia | Pruebas con modelos reales; Gemini Flash-Lite, prompt estricto, Whisper `temperature=0` | `55f7e66` |
| 3. Esqueleto Android | Proyecto multimódulo, contratos, AVD 640×360 | `f66ac60` |
| 4. Ronda 1 (paralela) | `:client` (WebSocket), `:capture` (cámara y micro), `:app` (HUD); `AssistantController` | `9e7cc69` … `b1da1b0` |
| 5. Energía | Soltar recursos en segundo plano | `9cb51a0` |
| 6. Ronda 2 | Fin de voz automático; servidor v2 (fallback, memoria, TLS, comparativa Whisper); escáner; release y guía EE2 | `41b49c3` … `68cd352` |
| 7. Ronda 3 | CI en GitHub Actions; teleprompter; inventario | `418e6fb` … `32829da` |
| 8. Ronda 4 | Plan de pruebas en hardware; servidor como servicio (launchd, systemd, Docker); telemetría MQTT | `9b2091b` … `4f32c7b` |

---

## 14. Qué sigue

### 14.1 Lo inmediato: hardware

1. **Fase A — teléfono Android (8.1+), ~95 min.** Ajustar con hardware real lo que el emulador no
   permite: voz y umbrales del fin de voz, cámara real con códigos impresos, Wi-Fi real, TTS y los
   propios scripts de medida.
2. **Fase B — Glass EE2, ~2 h + 1 h de batería.** Touchpad, tap con dos dedos, botón de cámara,
   orientación de la foto, legibilidad del prisma, batería y temperatura.

Todo está detallado, con comandos y umbrales, en [`docs/plan-pruebas-hardware.md`](plan-pruebas-hardware.md).
Las 5 pruebas más críticas: voz real y fin de voz (≤ 1,2 s tras callar), latencia de punta a punta
(mediana ≤ 1,5 s), gestos (≥ 9/10), orientación y nitidez de la foto, batería (≤ 45 %/h) y
temperatura (≤ 42 °C).

**Antes de comprar las gafas:** revisar la checklist de compra en
[`docs/glass-ee2-setup.md`](glass-ee2-setup.md#1-checklist-de-compra-fase-5-del-plan-ampliada):
build oficial `OPM1.221111.001`, **sin MDM** (Proceedix, TeamViewer Frontline, Augmentir bloquean
adb) y con la bisagra y el tornillo Torx T4.

### 14.2 Decisiones pendientes del responsable del proyecto

| Decisión | Opciones |
|---|---|
| Arranque automático del servidor en el Mac | Ejecutar `server/deploy/macos/install.sh` (reversible con `uninstall.sh`) |
| Whisper | Seguir con `base` en CPU o pasar a `small`/`base` en MPS (`YGLASS_WHISPER_DEVICE=mps`) |
| Fallback de Gemini | Definir `YGLASS_GEMINI_FALLBACK_MODEL` |
| Firma de releases | Crear un keystore y los *secrets* `YG_KEYSTORE_*`; subir `versionName` antes de la primera etiqueta |

### 14.3 Instrumentación para medir en hardware (hecha)

Las 17 mejoras que pedía el plan de pruebas (sección 5, C1–C17) están **hechas**, así que el primer
día con hardware se puede medir sin recompilar:

- **App (C1–C5, C9–C17):** log por pregunta en `YG.Assistant` (latencia del HUD, primer
  `answer_delta`, foto, audio y resumen del detector de fin de voz), umbrales del detector con
  extras `ep_*`, volcados de WAV y JPEG en debug, foto derecha en teléfonos (C5), `hello` con lo que
  cabe en el HUD (3 × 39 en el emulador), tags unificados en `YG.*`, `reset` y `ask_audio` por adb y
  `camera_mode=on_demand`. Cómo usarlo:
  [`glass/README.md`, "Medir en hardware"](../glass/README.md#medir-en-hardware).
- **Servidor (C6–C8):** registra `listen_start`/`listen_end`, la foto usada (tamaño y edad), las
  transcripciones vacías, el silencio que esperó el detector de las gafas medido con el VAD
  (`trailing_silence_ms`) y un resumen de los parciales del teleprompter; nivel con
  `YGLASS_LOG_LEVEL`. Ver `server/README.md`, "Logs para medir".

Lo que queda es usarlo con el teléfono y las gafas (§14.1) y ajustar con los datos.

### 14.4 Funcionalidades pendientes del plan original

- **Búsqueda visual inversa:** fotografiar una pieza no catalogada y buscar piezas parecidas en el
  inventario (embeddings + índice vectorial en el servidor).
- **Mando o anillo Bluetooth:** documentar el emparejamiento (la app ya responde a teclas) y añadir
  teclas multimedia.
- **Diseño del HUD en Figma** (Fase 3 del plan), si se quiere iterar el diseño visual.
- **Batería externa y clip 3D:** requiere medir el pod real.

---

## 15. Cómo trabajar en el proyecto

- **Idioma:** documentación, comentarios, textos de UI y mensajes en **español**; identificadores de
  código en inglés.
- **Ramas:** se trabaja en ramas o worktrees por tarea y se integra en `main` tras pasar todos los
  tests. Antes de fusionar varias ramas se prueba la fusión con `git merge-tree`.
- **Propiedad de archivos:** cuando varias tareas van en paralelo, cada una es dueña de unos
  archivos concretos; los compartidos (`Contracts.kt`, `Protocol.kt`, `HudState.kt`, `app.py`,
  `docs/protocolo.md`) solo se tocan de forma coordinada y aditiva.
- **Compatibilidad del protocolo:** solo cambios aditivos y opcionales (§8).
- **Secretos:** `server/.env`, `glass/keystore.properties` y `local.properties` están en
  `.gitignore`. Nunca se imprimen ni se suben claves. Antes de cada push se comprueba el diff.
- **Verificación:** todo cambio se prueba con tests y, si toca la app, en el emulador (debug y, si
  afecta a serialización o reflexión, también la release con R8).
- **Commits:** título breve y descriptivo (en el historial hay títulos en inglés y en español) y
  detalle en español en el cuerpo: qué cambia y por qué, con datos si los hay.

---

## 16. Glosario

| Término | Significado |
|---|---|
| **EE2** | Google Glass Enterprise Edition 2 |
| **HUD** | *Heads-up display*: la pantalla de prisma de las gafas (640×360) |
| **Pod** | La varilla derecha de la EE2 con toda la electrónica; se separa con un tornillo Torx T4 |
| **Cliente ligero** | Dispositivo que solo captura y muestra; el cómputo se hace en otro equipo |
| **STT** | *Speech to text*: voz a texto (Whisper) |
| **VLM** | *Vision-language model*: modelo que entiende texto e imagen (Gemini, Gemma) |
| **TTS** | *Text to speech*: voz sintetizada en las gafas |
| **WER** | *Word error rate*: porcentaje de palabras mal transcritas |
| **Parcial** | Transcripción provisional mientras el usuario sigue hablando (teleprompter) |
| **Hedging** | Lanzar una petición de respaldo en paralelo si la principal tarda |
| **MPS** | *Metal Performance Shaders*: la GPU de los Mac con Apple Silicon |
| **R8** | Optimizador y reductor de código de Android para la build release |
| **MDM** | *Mobile device management*: gestión empresarial que puede bloquear adb |
| **AVD** | *Android Virtual Device*: el emulador (`glass_ee2`) |
| **Mock** | Backend simulado para probar sin modelos ni claves |

---

## 17. Mapa de documentos

| Documento | Cuándo leerlo |
|---|---|
| [`README.md`](../README.md) | Primera visita: qué es y arranque rápido |
| **`docs/GUIA-PROYECTO.md`** | Para entenderlo todo (este documento) |
| [`AGENTS.md`](../AGENTS.md) | Antes de cambiar código, sobre todo si eres un agente de IA |
| [`docs/protocolo.md`](protocolo.md) | Al tocar la comunicación gafas ↔ servidor |
| [`server/README.md`](../server/README.md) | Configurar, ejecutar o desplegar el servidor |
| [`glass/README.md`](../glass/README.md) | Compilar, emular o cambiar la app |
| [`glass/client/README.md`](../glass/client/README.md) | Detalles del cliente WebSocket |
| [`docs/plan-pruebas-hardware.md`](plan-pruebas-hardware.md) | El día que haya teléfono o gafas |
| [`docs/glass-ee2-setup.md`](glass-ee2-setup.md) | Comprar, configurar e instalar una EE2 |
| [`docs/recursos-comunidad.md`](recursos-comunidad.md) | Proyectos públicos de referencia y sus licencias |
| PDF del plan (raíz) | La visión y los requisitos originales |
