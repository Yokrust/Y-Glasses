# Y-Glasses

[![server](https://github.com/Yokrust/Y-Glasses/actions/workflows/server.yml/badge.svg?branch=main)](https://github.com/Yokrust/Y-Glasses/actions/workflows/server.yml)
[![android](https://github.com/Yokrust/Y-Glasses/actions/workflows/android.yml/badge.svg?branch=main)](https://github.com/Yokrust/Y-Glasses/actions/workflows/android.yml)
[![release](https://github.com/Yokrust/Y-Glasses/actions/workflows/release.yml/badge.svg)](https://github.com/Yokrust/Y-Glasses/releases)

Y-Glasses convierte unas **Google Glass Enterprise Edition 2** (Android 8.1, API 27) en un cliente
ligero de IA. Las gafas capturan voz e imagen y las mandan por WebSocket a un servidor "cerebro"
que transcribe con Whisper, pregunta a un modelo de visión (Gemini u Ollama) y devuelve una
respuesta corta. Las gafas la pintan en el HUD de 640×360 y la leen en voz alta. Además escanea
códigos conectados a un inventario, tiene un teleprompter que sigue tu voz y un HUD de telemetría MQTT.

> **¿Primera vez aquí?** La [guía completa del proyecto](docs/GUIA-PROYECTO.md) explica cómo
> funciona todo, qué está hecho, las decisiones tomadas y qué sigue. Si eres un agente de IA, lee
> también [`AGENTS.md`](AGENTS.md).

## Arquitectura

```mermaid
flowchart LR
    subgraph G["Glass EE2 · glass/"]
        IN["Micrófono 16 kHz<br/>Cámara JPEG 640×360<br/>Touchpad"]
        OUT["HUD 640×360<br/>TTS de Android"]
    end
    SIM["Simulador web<br/>(webcam + micro del ordenador)"]
    subgraph S["Servidor · server/ (FastAPI)"]
        WS["WebSocket /ws"]
        STT["STT<br/>Whisper (faster-whisper) · mock"]
        VLM["VLM<br/>Gemini · Ollama · mock<br/>+ última imagen + memoria corta"]
        HUD["Corte a ≤ 3 líneas"]
    end
    IN -- "WebSocket ws:// o wss://<br/>JSON + audio/JPEG binarios" --> WS
    SIM -. "mismo protocolo" .-> WS
    WS --> STT --> VLM --> HUD
    HUD -- "transcript · answer_delta · answer" --> OUT
```

- **Un WebSocket por gafa**: mensajes JSON (`hello`, `listen_start`, `listen_end`, `ask`, `cancel`,
  `reset`…) y binarios (`0x01` JPEG, `0x02` audio PCM16). Detalle en [`docs/protocolo.md`](docs/protocolo.md).
- **La voz se sintetiza en las gafas** a partir de `answer.text`: el servidor solo envía texto.
- **Sin configuración, el servidor usa backends mock**, así que el flujo se puede probar sin modelos
  ni claves.

## Estado actual (diciembre de 2026)

Todo funciona **en el emulador `glass_ee2` y en el simulador web**. Las gafas todavía no han
llegado: lo que solo se puede comprobar con ellas está en la [tabla del final](#lo-que-falta-probar-en-hardware-real).

**Servidor** ([`server/`](server/README.md)): Python 3.13, FastAPI y uv; 114 tests.

- Protocolo v1 con token opcional (`YGLASS_TOKEN`) y TLS opcional (`wss://`).
- STT con faster-whisper (extra opcional `whisper`). Hay una comparativa de modelos y dispositivos
  medida en un Mac M4: en Apple Silicon se recomienda `small` en MPS.
- VLM con Gemini, Ollama o mock. Con Gemini se puede definir un modelo de *fallback* que se lanza
  en paralelo si el principal tarda o falla (429, 5xx, timeout).
- Memoria corta: las últimas 3 preguntas y respuestas de cada conexión.
- Simulador web de las gafas en `http://127.0.0.1:8000/`.
- Transcripción parcial para el teleprompter y guiones por REST (`/api/scripts`).
- Inventario REST (`/api/inventory`) con SQLite o PostgreSQL y datos de ejemplo.
- Telemetría: puente MQTT que reenvía alertas y métricas a las gafas (extra opcional `mqtt`).
- Despliegue como servicio: launchd (macOS), systemd y Docker (`server/deploy/`, `Dockerfile`).
- Herramientas de medida: `tools/bench_stt.py` (WER y latencia de Whisper) y `tools/bench_vlm.py`
  (latencia extremo a extremo).

**App de las gafas** ([`glass/`](glass/README.md)): Kotlin, módulos `:core`, `:client`,
`:capture`, `:scanner` y `:app`; 259 tests JVM.

- HUD con tarjetas, gestos del touchpad (teclado en el emulador), TTS y configuración del servidor.
- Asistente real: `AssistantController` + WebSocket OkHttp con reconexión + Camera2 + AudioRecord.
- Fin de voz automático por energía (`SpeechEndpointer`): deja de escuchar tras 1 s de silencio.
- Modo escaneo (tap con dos dedos): QR, Data Matrix, EAN-13/8, UPC-A, Code 128 y Code 39. Un QR
  `yglasses://config?…` configura el servidor de las gafas.
- Ficha de inventario al escanear un producto (ubicación, stock y ajuste ±1).
- Teleprompter que avanza siguiendo la voz (deslizar arriba o tecla `T`).
- HUD de telemetría: alertas superpuestas con voz y panel (mantener pulsado o tecla `M`).
- Suelta cámara, micrófono y conexión al salir de primer plano.
- APK release reducida con R8 (~1 MB frente a ~5 MB la debug), *Network Security Config*, launcher
  propio opcional y scripts `glass-doctor.sh` y `glass-install.sh` para las gafas reales.

## Estructura del repositorio

| Ruta | Contenido |
|---|---|
| [`server/`](server/README.md) | Servidor "cerebro": WebSocket, STT, VLM, simulador web, tests y bancos de pruebas |
| [`glass/`](glass/README.md) | App Android de las gafas (Gradle multimódulo) y scripts en `glass/tools/` |
| [`glass/client/`](glass/client/README.md) | Cliente WebSocket del protocolo v1 |
| [`docs/GUIA-PROYECTO.md`](docs/GUIA-PROYECTO.md) | **Guía completa**: funcionamiento, estado, decisiones, historial y qué sigue |
| [`AGENTS.md`](AGENTS.md) | Reglas de trabajo para agentes de IA y personas |
| [`docs/protocolo.md`](docs/protocolo.md) | Protocolo WebSocket gafas ↔ servidor (v1) |
| [`docs/plan-pruebas-hardware.md`](docs/plan-pruebas-hardware.md) | Plan del primer día con teléfono y con gafas (16 pruebas con umbrales) y scripts de medida |
| [`docs/glass-ee2-setup.md`](docs/glass-ee2-setup.md) | Guía para cuando lleguen las gafas: compra, adb, Wi-Fi, firma, instalación, `wss://`, launcher, flasheo |
| [`docs/recursos-comunidad.md`](docs/recursos-comunidad.md) | Repos públicos útiles para la EE2 y sus licencias |
| `Proyecto Google Glass Enterprise Edition 2 - Plan y Arquitectura.pdf` | Plan original del proyecto |
| [`.github/workflows/`](.github/workflows) | Integración continua y releases |

## Empezar

### 1. Servidor

Requiere [uv](https://docs.astral.sh/uv/).

```bash
cd server
uv sync
uv run yglass-server         # http://127.0.0.1:8000, backends mock
```

Con modelos reales: Whisper con `uv sync --extra whisper` y Gemini copiando `.env.example` como
`.env` (está en `.gitignore`) con la clave en `GEMINI_API_KEY`; u Ollama con `YGLASS_VLM=ollama`.
Para que las gafas se conecten por la red local, abre el puerto con token:
`YGLASS_HOST=0.0.0.0 YGLASS_TOKEN=$(openssl rand -hex 16) uv run yglass-server`.
Todas las variables están en [`server/README.md`](server/README.md#variables-de-entorno).

### 2. Simulador web

Con el servidor arrancado, abre `http://127.0.0.1:8000/`. Simula las gafas con la webcam y el
micrófono del ordenador: HUD real de 640×360, mantener **Espacio** para hablar, **Esc** para
cancelar, voz con la síntesis del navegador y la latencia extremo a extremo medida (objetivo < 1,5 s).

### 3. Emulador `glass_ee2`

Requiere JDK 17 y el Android SDK (en el Mac, Homebrew `android-commandlinetools`).

```bash
cd glass
source tools/env.sh          # JAVA_HOME y ANDROID_HOME
tools/emulator.sh            # crea el AVD si falta, arranca y espera
./gradlew installDebug
adb shell am start -n dev.yglasses/.MainActivity
adb shell "am start -n dev.yglasses/.MainActivity --es ask '¿Qué estoy viendo?'"   # preguntar por texto
```

Dentro del emulador, el Mac es `10.0.2.2`: la URL por defecto es `ws://10.0.2.2:8000/ws`. Los
gestos se simulan con el teclado (Espacio, Esc, flechas, `S`). En el emulador la cámara muestra una
escena sintética y el micrófono graba silencio, así que el ciclo de voz completo hay que probarlo
en un teléfono o en las gafas. Más en [`glass/README.md`](glass/README.md).

### 4. Gafas reales

Sigue [`docs/glass-ee2-setup.md`](docs/glass-ee2-setup.md). La APK release de cada versión
etiquetada se puede descargar ya compilada desde
[Releases](https://github.com/Yokrust/Y-Glasses/releases) (ver [Releases](#releases)), o
compilarla e instalarla con `glass/tools/glass-install.sh --release --build`.

## Tests

Son los mismos comandos que ejecuta la integración continua (desde la raíz del repositorio):

```bash
(cd server && uv sync && uv run pytest)        # 114 tests
```

```bash
(cd glass && source tools/env.sh && ./gradlew test :app:assembleDebug :app:assembleRelease)   # 259 tests JVM + APK
```

`RealServerIT` (`:client`) se salta salvo que se defina `YGLASS_IT_URL` con un servidor arrancado;
ver [`glass/client/README.md`](glass/client/README.md#tests).

## Integración continua

| Workflow | Se ejecuta con | Qué hace |
|---|---|---|
| [`server.yml`](.github/workflows/server.yml) | push a cualquier rama y pull request que cambien `server/**` o el propio workflow; también a mano | Python 3.13 con uv (con caché), `uv sync --locked` y `uv run pytest`. No usa `.env` ni llama a Gemini. |
| [`android.yml`](.github/workflows/android.yml) | push a cualquier rama y pull request que cambien `glass/**` o el propio workflow; también a mano | JDK 17, Android SDK (`platforms;android-37.2`, `build-tools;36.1.0`), caché de Gradle y `./gradlew test :app:assembleDebug :app:assembleRelease`. Artefactos: `apk-release`, `apk-debug`, `r8-mapping` y, si algo falla, `informes-gradle` (tests y lint). |
| [`server-docker.yml`](.github/workflows/server-docker.yml) | push y pull request que cambien `server/**` | Construye las imágenes Docker (básica y con Whisper), pasa hadolint, prueba `docker compose up` y valida la unidad systemd. No publica la imagen. |
| [`release.yml`](.github/workflows/release.yml) | push de una etiqueta `v*` | Ejecuta `android.yml` y crea una GitHub Release con la APK release. |

### Releases

```bash
git tag -a v0.1.0 -m "Y-Glasses 0.1.0"
git push origin v0.1.0
```

La release incluye `yglasses-v0.1.0.apk`, su `.sha256` y `yglasses-v0.1.0-mapping.txt`, que sirve
para desofuscar con `retrace` las trazas de error de esa versión. Las etiquetas con guion
(`v0.2.0-rc1`) se publican como *pre-release*. La versión que ve Android sale de `versionName` y
`versionCode` en `glass/app/build.gradle.kts`, no de la etiqueta: si no coinciden, el workflow lo
avisa.

### Firma de la APK release (secrets opcionales)

Sin secrets, la APK release se firma con la **clave debug** del runner, que puede cambiar de una
ejecución a otra. Sirve para probar, pero si cambia, instalar una versión nueva obliga a desinstalar
la anterior (y se borran los ajustes de la app). Para firmar siempre con la misma clave, crea estos *repository secrets*
(Settings → Secrets and variables → Actions):

| Secret | Valor |
|---|---|
| `YG_KEYSTORE_BASE64` | El keystore `.jks` en base64 |
| `YG_KEYSTORE_PASSWORD` | Contraseña del keystore |
| `YG_KEY_ALIAS` | Alias de la clave (en la guía, `yglasses`) |
| `YG_KEY_PASSWORD` | Opcional: solo si la clave tiene otra contraseña (con PKCS12 es la misma) |

1. Crea el keystore **fuera del repositorio**, como explica
   [`docs/glass-ee2-setup.md`, "Firma de release"](docs/glass-ee2-setup.md#firma-de-release).
   Usa el mismo keystore en local y en CI: si no, las APK de uno y otro no se podrán actualizar
   entre sí.
2. Súbelo con [GitHub CLI](https://cli.github.com/) (o pega los valores en la web):

   ```bash
   base64 -i ~/claves/yglasses-release.jks | gh secret set YG_KEYSTORE_BASE64 --repo Yokrust/Y-Glasses
   gh secret set YG_KEYSTORE_PASSWORD --repo Yokrust/Y-Glasses     # pide el valor sin mostrarlo
   gh secret set YG_KEY_ALIAS --repo Yokrust/Y-Glasses --body yglasses
   ```

El workflow decodifica el keystore en una carpeta temporal del runner, se lo pasa a Gradle con
`YG_KEYSTORE_FILE` y las demás variables `YG_*` que ya lee `glass/app/build.gradle.kts`, y lo borra
al terminar. En los **pull request** nunca se usa la clave de release. El resumen de cada ejecución
muestra con qué clave se firmó y el SHA-256 del certificado.

## Lo que falta probar en hardware real

Todo se ha preparado con el emulador, el simulador y la documentación oficial. Esto queda pendiente
de comprobar con las gafas en la mano (lista completa en
[`docs/glass-ee2-setup.md`, sección 14](docs/glass-ee2-setup.md#14-qué-solo-se-podrá-comprobar-con-las-gafas)):

| Área | Qué hay que comprobar |
|---|---|
| Primer arranque | El flujo real y cómo se activan las *Developer options* en la build que traiga |
| Diagnóstico | `glass-doctor.sh`: `verifiedbootstate`, si `dumpsys device_policy` y las zonas térmicas se leen sin root, y el nombre de la interfaz Wi-Fi (`wlan0`) |
| Instalación | `glass-install.sh` de principio a fin: instalación, `pm grant`, `set-home-activity` y logcat |
| Touchpad | Con `TouchEnabledApplication`, que tap, deslizar adelante/atrás y deslizar abajo lleguen a `GlassGestureDetector` como en el emulador, y qué pasa al deslizar arriba |
| Botón de cámara | `KEYCODE_CAMERA` dentro de la app |
| Cámara y micrófono | Camera2 real (resolución, orientación, latencia) y AudioRecord con NS, AGC y AEC por hardware. El ciclo de voz completo no se puede probar en el emulador |
| Voz | Si hay motor de TTS y si habla español |
| APK release | Que la versión reducida con R8 funcione de verdad: conexión, serialización y cámara (el análisis estático no basta) |
| `wss://` | Con la CA empaquetada en la app y con una CA de usuario (y si la Glass permite instalarla) |
| Launcher | Activar el launcher propio, reiniciar y revertirlo |
| Uso prolongado | Temperatura y consumo de batería en sesiones largas |
| Sistema | Si Android Flash Tool y las OTA siguen funcionando (las descargas oficiales daban HTTP 403 el 17-dic-2026) |
