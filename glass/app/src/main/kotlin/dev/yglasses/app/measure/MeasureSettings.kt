package dev.yglasses.app.measure

import android.content.Context
import android.content.SharedPreferences
import dev.yglasses.core.SpeechEndpointer

/**
 * Ajustes de medida guardados en SharedPreferences (`yglasses_medidas`): sobreviven a reiniciar
 * la app, así que se ponen una vez con adb ([MeasureExtras]) y valen para toda la sesión de pruebas.
 *
 * Los valores se leen de memoria (no del disco) en cada pregunta: son baratos de consultar.
 * Un único objeto por proceso: [MeasureSettings.get].
 */
class MeasureSettings private constructor(private val prefs: SharedPreferences) {

    /** Umbrales del detector de fin de voz que usa cada pregunta nueva. */
    @Volatile var endpointer: SpeechEndpointer.Config = loadEndpointer()
        set(value) {
            field = value
            val editor = prefs.edit()
            if (value == SpeechEndpointer.Config()) {
                ENDPOINTER_KEYS.forEach { editor.remove(it) } // por defecto: sin nada guardado
            } else {
                editor.putFloat(K_SPEECH, value.speechMarginDb.toFloat())
                    .putFloat(K_SILENCE, value.silenceMarginDb.toFloat())
                    .putInt(K_SILENCE_MS, value.silenceMs)
                    .putInt(K_MIN_SPEECH, value.minSpeechMs)
                    .putInt(K_NO_SPEECH, value.noSpeechTimeoutMs)
                    .putInt(K_MAX, value.maxMs)
                    .putFloat(K_FLOOR, value.absoluteSpeechDb.toFloat())
            }
            editor.apply()
        }

    /** C17: true = la cámara se abre solo al preguntar. Cambiarlo recrea el asistente. */
    @Volatile var cameraOnDemand: Boolean = prefs.getBoolean(K_CAMERA_ON_DEMAND, false)
        set(value) {
            field = value
            prefs.edit().putBoolean(K_CAMERA_ON_DEMAND, value).apply()
        }

    /** C3 (solo debug): guarda el audio de la última pregunta como WAV. */
    @Volatile var dumpAudio: Boolean = prefs.getBoolean(K_DUMP_AUDIO, false)
        set(value) {
            field = value
            prefs.edit().putBoolean(K_DUMP_AUDIO, value).apply()
        }

    /** C4 (solo debug): guarda la última foto enviada como JPEG. */
    @Volatile var dumpFrame: Boolean = prefs.getBoolean(K_DUMP_FRAME, false)
        set(value) {
            field = value
            prefs.edit().putBoolean(K_DUMP_FRAME, value).apply()
        }

    /** Resumen de una línea para el log. */
    fun describe(): String =
        "detector: $endpointer · cámara ${if (cameraOnDemand) "bajo_demanda" else "siempre_abierta"}" +
            " · volcados audio=$dumpAudio foto=$dumpFrame"

    private fun loadEndpointer(): SpeechEndpointer.Config {
        val d = SpeechEndpointer.Config()
        return SpeechEndpointer.Config(
            speechMarginDb = prefs.getFloat(K_SPEECH, d.speechMarginDb.toFloat()).toDouble(),
            silenceMarginDb = prefs.getFloat(K_SILENCE, d.silenceMarginDb.toFloat()).toDouble(),
            minSpeechMs = prefs.getInt(K_MIN_SPEECH, d.minSpeechMs),
            silenceMs = prefs.getInt(K_SILENCE_MS, d.silenceMs),
            noSpeechTimeoutMs = prefs.getInt(K_NO_SPEECH, d.noSpeechTimeoutMs),
            maxMs = prefs.getInt(K_MAX, d.maxMs),
            absoluteSpeechDb = prefs.getFloat(K_FLOOR, d.absoluteSpeechDb.toFloat()).toDouble(),
        )
    }

    companion object {
        private const val PREFS = "yglasses_medidas"
        private const val K_SPEECH = "ep_speech_db"
        private const val K_SILENCE = "ep_silence_db"
        private const val K_SILENCE_MS = "ep_silence_ms"
        private const val K_MIN_SPEECH = "ep_min_speech_ms"
        private const val K_NO_SPEECH = "ep_no_speech_ms"
        private const val K_MAX = "ep_max_ms"
        private const val K_FLOOR = "ep_floor_db"
        private val ENDPOINTER_KEYS = listOf(K_SPEECH, K_SILENCE, K_SILENCE_MS, K_MIN_SPEECH, K_NO_SPEECH, K_MAX, K_FLOOR)
        private const val K_CAMERA_ON_DEMAND = "camera_on_demand"
        private const val K_DUMP_AUDIO = "dump_audio"
        private const val K_DUMP_FRAME = "dump_frame"

        @Volatile private var instance: MeasureSettings? = null

        fun get(context: Context): MeasureSettings = instance ?: synchronized(this) {
            instance ?: MeasureSettings(
                context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE),
            ).also { instance = it }
        }
    }
}
