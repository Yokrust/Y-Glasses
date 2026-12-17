# Recursos de la comunidad — Google Glass EE2

Relevamiento de repos públicos útiles para el proyecto (ver PDF *Plan y Arquitectura*).
Revisado: 2026-12-17. Estrellas/fechas tomadas de GitHub ese día.

> **Ojo con las licencias.** Repos sin licencia = solo se pueden usar como referencia
> (leer, aprender el patrón), no copiar código. AGPL-3.0 obliga a publicar el código
> de cualquier derivado, incluso si se usa por red.

## Nivel 1 — Base directa para el cliente

| Repo | Lenguaje / Licencia | Para qué nos sirve |
|---|---|---|
| [googlesamples/glass-enterprise-samples](https://github.com/googlesamples/glass-enterprise-samples) | Java · Apache-2.0 · archivado | Fuente oficial. `GestureLibrarySample` (touchpad), `CardSample` (layout de tarjetas), `Camera2Sample`, `VoiceRecognitionSample`, `QRCodeScannerSample`, `WebRTCSample`. Incluye `HardwareProfile/glass_ee2_hardware_profile.xml` para el AVD de la Fase 1. |
| [shanonim/glass-enterprise-samples-kotlin](https://github.com/shanonim/glass-enterprise-samples-kotlin) | Kotlin · Apache-2.0 | Los mismos samples oficiales portados a Kotlin (nuestro lenguaje objetivo). |
| [tujson/GlassAssistant](https://github.com/tujson/GlassAssistant) | Kotlin · MIT | Lo más cercano al *Live Vision Agent*: cámara + voz → visión/transcripción → respuesta en HUD. Habla directo con OpenAI; habría que redirigirlo a nuestro backend. Buena idea a copiar: **configurar la clave/URL escaneando un QR**. |
| [Srikanth1511/google-glass-EE2-phone-link](https://github.com/Srikanth1511/google-glass-EE2-phone-link) | Kotlin · **sin licencia** · 2025 | Exactamente nuestro patrón de transporte: la Glass captura audio (con AGC/NS/AEC por hardware) → WebSocket → STT (Vosk en teléfono) → subtítulos de vuelta al HUD. Solo como referencia. |

## Nivel 2 — Referencias de funcionalidad

| Repo | Lenguaje / Licencia | Notas |
|---|---|---|
| [ProjectGlassV3/GlassGPT](https://github.com/ProjectGlassV3/GlassGPT) | Kotlin · **AGPL-3.0** | Asistente + "Intelligent Camera" + traducción con TTS. Atado a Azure OpenAI / Computer Vision. Tiene `GlassGestureDetector.kt` y su propio hardware profile. |
| [zrn-ns/GGLauncher](https://github.com/zrn-ns/GGLauncher) | Kotlin · MIT · 2020 | Launcher kiosk para EE2 (reloj, feed, **despertar por ángulo de cabeza**, ahorro de energía). Base para el launcher minimalista propio. Depende de Google Assistant SDK (obsoleto). |
| [dalkofjac/augmented-reality-video-chat](https://github.com/dalkofjac/augmented-reality-video-chat) | Java · sin licencia | Videochat WebRTC adaptado a EE2/Vuzix. Referencia si se elige WebRTC en vez de WebSockets. |
| [ShiveStar/Google-Glass-Enterprise-Edition-2-Chat-GPT-](https://github.com/ShiveStar/Google-Glass-Enterprise-Edition-2-Chat-GPT-) | Java · sin licencia | Chat por voz con GPT, simple. |
| [7people/AR-Shopping](https://github.com/7people/AR-Shopping) | Java · GPL-3.0 | QR + reconocimiento de objetos + backend Flask. Referencia para el módulo de escaneo/inventario. |
| [reileehk/GGEPresenter](https://github.com/reileehk/GGEPresenter) | 2018 | Teleprompter para Glass Enterprise (probablemente EE1). Referencia para el teleprompter. |
| [giuliofurlan/GlassEnterpriseLevel](https://github.com/giuliofurlan/GlassEnterpriseLevel), [GlassEnterpriseCompass](https://github.com/giuliofurlan/GlassEnterpriseCompass) | | Ejemplos mínimos de uso de la IMU en EE2. |

## Nivel 3 — Bajo nivel (kernel / ROM / recovery) — experimental

| Repo | Notas |
|---|---|
| [deadman96385/android_kernel_google_glassv3](https://github.com/deadman96385/android_kernel_google_glassv3) | Fuente del kernel EE2 (codename `glass_v3`). |
| [deadman96385/twrp_device_google_glassv3](https://github.com/deadman96385/twrp_device_google_glassv3) | Device tree de TWRP. Sin README; estado de funcionamiento desconocido. |
| [ProjectGlassV3/android_device_google_glass_v3](https://github.com/ProjectGlassV3/android_device_google_glass_v3) | Device tree de LineageOS (2024). No hay build pública confirmada; no contar con ello. |
| [AndroidBlobs/vendor_android_glass_v3](https://github.com/AndroidBlobs/vendor_android_glass_v3) | Blobs propietarios de vendor. |

## Root / bootloader — estado real

- **Imagen oficial más reciente:** `OPM1.221111.001` (18-nov-2022), en la
  [página de system images](https://developers.google.com/glass-enterprise/guides/system-images).
  Se flashea con Android Flash Tool (preferido) o fastboot manual
  (`adb reboot-bootloader`, o apagada: cámara + power 3 s; en bootloader el botón de cámara = volumen abajo).
  Esa página **no documenta** cómo desbloquear el bootloader; solo menciona que Flash Tool usa "OEM Unlocking".
- **Método comunitario (no verificado):** un
  [hilo de r/googleglass (nov-2024)](https://redlib.hbubli.cc/r/googleglass/comments/1gwl9aa/how_to_get_root_in_ee2_and_install_gapps)
  describe `fastboot oem unlock` (borra el dispositivo), parchear el `boot.img` de la misma build con Magisk
  y flashearlo, lanzando Magisk desde un launcher alternativo instalado por adb. El autor advierte que
  algunos pasos pueden romper el sistema. No pude leer el hilo completo (403); hay que revisarlo a mano.

**Consecuencia para el diseño:** tratar el root como *opcional*. El cliente debe funcionar sin root:
- Certificados TLS: en nuestra propia app basta un `network_security_config` con la CA empaquetada
  en `res/raw` (no requiere tocar el almacén del sistema). Con backend en LAN, también vale un cert propio.
- Launcher: una app con `HOME` intent filter se puede fijar como launcher sin root.

## Montaje en lentes graduados

No encontré STL específicos para EE2. Los que aparecen (p. ej. el
[adaptador de Adafruit](https://learn.adafruit.com/3d-printed-google-glass-adapter)) son para la
Explorer Edition, que tiene otro sistema de montaje. Hará falta medir el pod EE2 y diseñar el clip propio.

## Hueco que cubre este proyecto

Ningún repo encontrado hace el *thin client* completo con backend **local** (Whisper + VLM vía Ollama/Gemini)
por WebSocket. Los existentes llaman a APIs en la nube directamente desde la Glass.
Plan: tomar patrones de GlassAssistant (UX cámara+voz) y phone-link (streaming de audio por WS),
con los samples oficiales como base de gestos/tarjetas.
