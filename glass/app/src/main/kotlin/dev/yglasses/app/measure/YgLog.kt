package dev.yglasses.app.measure

/**
 * Tags de logcat de la app. Todos empiezan por `YG.` (C15 del plan de pruebas en hardware), así
 * que basta un filtro para verlo todo:
 * ```
 * adb logcat -v time | grep -E ' [VDIWEF]/YG\.'
 * ```
 * Los de `:capture` (`YG.CameraFrameSource`, `YG.MicAudioSource`) se definen en su módulo, que no
 * depende de `:app`. Lista y formato de cada línea: `glass/README.md`, "Medir en hardware".
 */
object YgLog {
    /** Una línea por evento de cada pregunta (`pregunta n=… inicio|detector|enviada|respuesta…`). */
    const val ASSISTANT = "YG.Assistant"

    /** WebSocket: conexión conseguida (ms, intento) y perdida. */
    const val LINK = "YG.Link"

    /** TTS: inicio y fin de cada locución con ms desde `speak()`. */
    const val SPEAKER = "YG.Speaker"

    /** Gestos del touchpad (reconocidos y descartados) y teclas. */
    const val GESTURE = "YG.Gesture"

    /** Modo escaneo: ms de cada decodificación y del escaneo completo. */
    const val SCAN = "YG.Scan"

    /** Peticiones HTTP del inventario: método, código, ms y bytes. */
    const val INVENTORY = "YG.Inventory"

    /** Ajustes de medida (detector, cámara, volcados) y extras de adb. */
    const val MEASURE = "YG.Measure"

    /** Volcados de depuración (WAV y JPEG) y audio inyectado. Solo en debug. */
    const val DEBUG = "YG.Debug"

    /** Métricas del HUD que se envían en `hello`. */
    const val HUD = "YG.Hud"

    const val TELEPROMPTER = "YG.Teleprompter"
    const val TELEMETRY = "YG.Telemetry"
}
