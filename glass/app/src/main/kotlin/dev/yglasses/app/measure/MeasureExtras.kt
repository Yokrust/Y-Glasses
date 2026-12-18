package dev.yglasses.app.measure

import dev.yglasses.core.SpeechEndpointer

/**
 * Extras de adb para medir en hardware sin recompilar (C2, C3, C4, C16, C17). Sin Android: se
 * prueba en la JVM. Los valores se aceptan como `--es`, `--ei`, `--ef` o `--ez` indistintamente.
 *
 * | Extra | Qué hace | Builds |
 * |---|---|---|
 * | `ep_speech_db`, `ep_silence_db` | Márgenes del detector sobre el ruido (dB) | todas |
 * | `ep_silence_ms`, `ep_min_speech_ms`, `ep_no_speech_ms`, `ep_max_ms` | Tiempos del detector | todas |
 * | `ep_floor_db` | Nivel mínimo para considerar voz (dBFS) | todas |
 * | `ep_reset=true` | Umbrales por defecto | todas |
 * | `camera_mode=on_demand\|always` | Cámara solo al preguntar o siempre abierta | todas |
 * | `reset=true` | Borra la memoria corta del servidor | todas |
 * | `dump_audio`, `dump_frame` (`true`/`false`) | Guarda el WAV / JPEG de la última pregunta | debug |
 * | `ask_audio=<WAV>` | Pregunta con un WAV como si fuera el micro | debug |
 *
 * Los ajustes (todo menos `reset` y `ask_audio`) se guardan y siguen activos al reiniciar la app.
 */
object MeasureExtras {
    const val EP_SPEECH_DB = "ep_speech_db"
    const val EP_SILENCE_DB = "ep_silence_db"
    const val EP_SILENCE_MS = "ep_silence_ms"
    const val EP_MIN_SPEECH_MS = "ep_min_speech_ms"
    const val EP_NO_SPEECH_MS = "ep_no_speech_ms"
    const val EP_MAX_MS = "ep_max_ms"
    const val EP_FLOOR_DB = "ep_floor_db"
    const val EP_RESET = "ep_reset"
    const val CAMERA_MODE = "camera_mode"
    const val RESET = "reset"
    const val DUMP_AUDIO = "dump_audio"
    const val DUMP_FRAME = "dump_frame"
    const val ASK_AUDIO = "ask_audio"

    /** Todos los extras que se leen aquí (para quitarlos del intent y que no se repitan). */
    val KEYS = listOf(
        EP_SPEECH_DB, EP_SILENCE_DB, EP_SILENCE_MS, EP_MIN_SPEECH_MS, EP_NO_SPEECH_MS, EP_MAX_MS, EP_FLOOR_DB,
        EP_RESET, CAMERA_MODE, RESET, DUMP_AUDIO, DUMP_FRAME, ASK_AUDIO,
    )

    /**
     * Lo que pide un intent. Los campos null no cambian nada.
     * @property warnings valores no válidos o extras que esta build no admite (para el log).
     */
    data class Request(
        val endpointer: SpeechEndpointer.Config? = null,
        val cameraOnDemand: Boolean? = null,
        val dumpAudio: Boolean? = null,
        val dumpFrame: Boolean? = null,
        val resetMemory: Boolean = false,
        val askAudio: String? = null,
        val warnings: List<String> = emptyList(),
    ) {
        val isEmpty: Boolean
            get() = endpointer == null && cameraOnDemand == null && dumpAudio == null && dumpFrame == null &&
                !resetMemory && askAudio == null && warnings.isEmpty()
    }

    /**
     * Lee los extras con [get] (en la app, `intent.extras?.get(clave)`).
     *
     * @param current umbrales actuales del detector (los extras cambian solo los que traen).
     * @param debug false en la release: los extras de volcado e inyección se ignoran con un aviso.
     */
    fun parse(get: (String) -> Any?, current: SpeechEndpointer.Config, debug: Boolean): Request {
        val warnings = mutableListOf<String>()

        fun number(key: String, range: ClosedFloatingPointRange<Double>): Double? {
            val raw = get(key) ?: return null
            val v = raw.toString().trim().replace(',', '.').toDoubleOrNull()
            if (v == null || v !in range) {
                warnings += "$key=$raw no válido (rango ${range.start.fmt()}…${range.endInclusive.fmt()})"
                return null
            }
            return v
        }

        fun flag(key: String): Boolean? {
            val raw = get(key) ?: return null
            return when (raw.toString().trim().lowercase()) {
                "true", "1", "si", "sí", "on", "yes" -> true
                "false", "0", "no", "off" -> false
                else -> null.also { warnings += "$key=$raw no válido (true o false)" }
            }
        }

        var ep = if (flag(EP_RESET) == true) SpeechEndpointer.Config() else current
        number(EP_SPEECH_DB, 1.0..40.0)?.let { ep = ep.copy(speechMarginDb = it) }
        number(EP_SILENCE_DB, 0.0..40.0)?.let { ep = ep.copy(silenceMarginDb = it) }
        number(EP_SILENCE_MS, 200.0..5_000.0)?.let { ep = ep.copy(silenceMs = it.toInt()) }
        number(EP_MIN_SPEECH_MS, 50.0..2_000.0)?.let { ep = ep.copy(minSpeechMs = it.toInt()) }
        number(EP_NO_SPEECH_MS, 1_000.0..30_000.0)?.let { ep = ep.copy(noSpeechTimeoutMs = it.toInt()) }
        number(EP_MAX_MS, 2_000.0..60_000.0)?.let { ep = ep.copy(maxMs = it.toInt()) }
        number(EP_FLOOR_DB, -90.0..-10.0)?.let { ep = ep.copy(absoluteSpeechDb = it) }

        val camera = get(CAMERA_MODE)?.let { raw ->
            when (raw.toString().trim().lowercase().replace('-', '_')) {
                "on_demand", "bajo_demanda", "demanda", "demand" -> true
                "always", "siempre", "abierta", "open" -> false
                else -> null.also { warnings += "$CAMERA_MODE=$raw no válido (on_demand o always)" }
            }
        }

        var dumpAudio = flag(DUMP_AUDIO)
        var dumpFrame = flag(DUMP_FRAME)
        var askAudio = get(ASK_AUDIO)?.toString()?.trim()?.takeIf { it.isNotEmpty() }
        if (!debug) {
            for ((key, value) in listOf(DUMP_AUDIO to dumpAudio, DUMP_FRAME to dumpFrame, ASK_AUDIO to askAudio)) {
                if (value != null) warnings += "$key solo funciona en la build debug"
            }
            dumpAudio = null
            dumpFrame = null
            askAudio = null
        }

        return Request(
            endpointer = ep.takeIf { it != current },
            cameraOnDemand = camera,
            dumpAudio = dumpAudio,
            dumpFrame = dumpFrame,
            resetMemory = flag(RESET) == true,
            askAudio = askAudio,
            warnings = warnings,
        )
    }

    private fun Double.fmt() = if (this == Math.floor(this)) toLong().toString() else toString()
}
