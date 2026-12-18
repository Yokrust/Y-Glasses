# AGENTS.md — instrucciones para agentes de IA (y personas) que trabajen en Y-Glasses

Este archivo es la referencia rápida para trabajar en el repositorio sin romper nada. Para entender
el proyecto entero (qué es, arquitectura, decisiones, historial y qué sigue) lee primero
[`docs/GUIA-PROYECTO.md`](docs/GUIA-PROYECTO.md).

## Qué es, en tres líneas

App Android para **Google Glass EE2** (Android 8.1, API 27, HUD 640×360) que actúa como **cliente
ligero**: envía voz e imagen por WebSocket a un **servidor Python** (FastAPI) que usa Whisper +
Gemini y devuelve ≤ 3 líneas. Incluye escaneo de códigos, inventario, teleprompter y telemetría MQTT.

## Mapa

| Ruta | Qué es | Comandos |
|---|---|---|
| `server/` | Servidor (Python 3.13, uv) | `cd server && uv sync && uv run pytest` · `uv run yglass-server` |
| `glass/` | App (Kotlin, Gradle multimódulo) | `cd glass && source tools/env.sh && ./gradlew test :app:assembleDebug :app:assembleRelease` |
| `docs/protocolo.md` | Protocolo WebSocket v1 (normativo) | — |
| `docs/plan-pruebas-hardware.md` | Pruebas en teléfono y gafas reales | — |
| `.github/workflows/` | CI (server, android, server-docker, release) | — |

Estado esperado: **114 tests del servidor y 259 de la app en verde** (1 omitido a propósito:
`RealServerIT`, que solo corre con `YGLASS_IT_URL`). Si cambias algo, deja estas cifras iguales o
mayores y actualiza la documentación si cambian.

## Reglas que no se rompen

1. **Secretos.** Nunca muestres, imprimas, copies ni subas `server/.env` (clave de Gemini),
   `glass/keystore.properties`, keystores (`*.jks`) ni `local.properties`. Están en `.gitignore`.
   Antes de un push, revisa el diff (`git log origin/main..main -p`) buscando claves.
2. **Protocolo compatible hacia atrás.** Solo se añaden campos o mensajes **opcionales**. No
   renombres ni quites nada de `docs/protocolo.md`, `glass/core/.../Protocol.kt` ni de los
   mensajes que maneja `server/yglass_server/session.py`. El cliente usa `ignoreUnknownKeys = true`.
3. **Contratos de la app.** `glass/core/src/main/kotlin/dev/yglasses/core/Contracts.kt`,
   `Protocol.kt` y `HudState.kt` los usan todos los módulos: puedes **añadir**, no cambiar firmas
   existentes sin coordinarlo y actualizar todas las implementaciones y tests.
4. **Android 8.1.** `minSdk 27`, sin Google Play Services. No subas `minSdk`.
5. **HUD.** Fondo negro puro (#000000, transparente en el prisma), como mucho 3 líneas de respuesta.
6. **Acciones persistentes en la máquina del usuario** (instalar un LaunchAgent, `brew services`,
   cambiar ajustes del sistema, descargar modelos grandes, borrar datos): pide permiso antes.
7. **Idioma.** Documentación, comentarios, UI y mensajes al usuario en **español**; identificadores
   en inglés.

## Trampas conocidas (ahorran horas)

- **`uv sync` desinstala los extras que no le pasas.** Usa `uv sync --extra whisper --extra mqtt`
  (y `--extra postgres` si hace falta) o romperás un servidor que use Whisper.
- **Emulador `glass_ee2`:** se arranca con `glass/tools/emulator.sh`. Necesita ~7,4 GB libres. **No
  actives `adb emu avd hostmicon`**: con el micro del Mac el emulador se cierra. No toques su
  `config.ini`. El micro del emulador graba silencio y su cámara muestra una escena sintética:
  para voz real usa el simulador web (`http://127.0.0.1:8000/`) o un teléfono.
- **El Mac es `10.0.2.2`** dentro del emulador; la URL por defecto de la app es `ws://10.0.2.2:8000/ws`.
  Si la cambias en una prueba (`--es server_url …`), déjala así al terminar.
- **`adb shell` parte el texto por espacios:** entrecomilla todo: `adb shell "am start -n dev.yglasses/.MainActivity --es ask '¿Qué ves?'"`.
- **Extras de prueba** (solo debug): `scan_test_payload`/`scan_test_format` inyectan un código;
  `teleprompter_partial` inyecta una transcripción parcial; `ask` pregunta sin micro.
- **R8:** si añades clases que se serializan o se usan por reflexión, prueba también la APK
  **release** en el emulador, no solo la debug.
- **Acciones de GitHub:** comprueba que la etiqueta existe (`git ls-remote --tags https://github.com/<owner>/<repo> refs/tags/<tag>`);
  `astral-sh/setup-uv` no publica etiquetas mayores (`v10` no existe, `v10.4.2` sí).
- **Gemini cuesta y envía datos a Google:** para pruebas que no necesitan el modelo usa
  `YGLASS_STT=mock YGLASS_VLM=mock`.

## Cómo verificar un cambio

1. Tests del módulo que tocas y luego todos (`uv run pytest`; `./gradlew test`).
2. Si tocas la app: compila debug y release, instala en el emulador y prueba el flujo con los
   extras de adb (y captura con `adb exec-out screencap -p > captura.png`).
3. Si tocas el servidor: arráncalo en modo mock y prueba con el simulador web o con la app.
4. Si tocas scripts o workflows: `bash -n`, `shellcheck`, `actionlint`.
5. Actualiza la documentación afectada (`README.md`, el README del módulo, `docs/GUIA-PROYECTO.md`
   si cambia el estado, las decisiones o lo que sigue).

## Trabajo en paralelo

El proyecto se ha desarrollado en rondas de tareas paralelas, cada una en su rama o worktree y
dueña de unos archivos concretos. Si trabajas en paralelo con otros:

- Pon el código nuevo en **archivos nuevos** y deja enganches mínimos en los compartidos
  (`app.py`, `session.py`, `HudViewModel.kt`, `MainActivity.kt`, `libs.versions.toml`).
- Añade dependencias solo como líneas nuevas al final de cada sección del catálogo de versiones.
- Antes de fusionar, prueba la fusión con `git merge-tree --write-tree` y ejecuta todos los tests
  sobre el resultado.
- Usa puertos distintos para tus servidores de prueba (el 8000 es el del emulador).

## Qué sigue

Lo siguiente es probar en hardware real (primero un teléfono, después las gafas) con
[`docs/plan-pruebas-hardware.md`](docs/plan-pruebas-hardware.md). Las tareas pendientes y las
decisiones abiertas están en [`docs/GUIA-PROYECTO.md` §14](docs/GUIA-PROYECTO.md#14-qué-sigue).
