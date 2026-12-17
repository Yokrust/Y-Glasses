package dev.yglasses.core

import kotlin.math.log10
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Detector de fin de voz por energía, para dejar de escuchar sin un segundo tap.
 *
 * Funciona por trozos de PCM16 (los que entrega [AudioSource]):
 * 1. Ruido de fondo = mínimo de energía de los últimos [noiseWindowMs]. El habla real tiene huecos
 *    entre sílabas y palabras, así que funciona aunque el usuario hable desde el primer momento,
 *    y se adapta solo a una sala tranquila o a un taller ruidoso.
 * 2. Hay **voz** cuando la energía supera el ruido en [speechMarginDb] durante [minSpeechMs].
 * 3. Tras haber voz, si hay [silenceMs] seguidos por debajo de ruido + [silenceMarginDb] → [Decision.END].
 * 4. Si en [noSpeechTimeoutMs] no se detecta voz → [Decision.NO_SPEECH]; a los [maxMs] → [Decision.END].
 *
 * Es deliberadamente simple (sin modelos): el XR1 de la Glass va justo de batería y el servidor
 * vuelve a filtrar con el VAD de Whisper. Un objeto por pregunta: no es reutilizable.
 */
class SpeechEndpointer(
    private val sampleRate: Int,
    private val speechMarginDb: Double = 12.0,
    private val silenceMarginDb: Double = 6.0,
    private val minSpeechMs: Int = 150,
    private val silenceMs: Int = 1_000,
    private val noSpeechTimeoutMs: Int = 6_000,
    private val maxMs: Int = 15_000,
    /** Nivel mínimo para considerar voz aunque el ruido de fondo sea casi cero (dBFS). */
    private val absoluteSpeechDb: Double = -45.0,
    private val noiseWindowMs: Int = 2_000,
) {
    enum class Decision { CONTINUE, END, NO_SPEECH }

    private var elapsedMs = 0.0
    /** Niveles recientes (dBFS, duración en ms) para estimar el ruido de fondo. */
    private val recent = ArrayDeque<Pair<Double, Double>>()
    private var speechRunMs = 0.0
    private var silenceRunMs = 0.0
    private var heardSpeech = false

    /** ¿Se detectó voz en algún momento? */
    val speechDetected: Boolean get() = heardSpeech

    /** Procesa un trozo de PCM16 little-endian mono y dice si hay que seguir escuchando. */
    fun accept(pcm16: ByteArray): Decision {
        val samples = pcm16.size / 2
        if (samples == 0) return Decision.CONTINUE
        val chunkMs = samples * 1000.0 / sampleRate
        elapsedMs += chunkMs
        val db = levelDb(pcm16)

        recent.addLast(db to chunkMs)
        var windowMs = recent.sumOf { it.second }
        while (windowMs - recent.first().second >= noiseWindowMs) windowMs -= recent.removeFirst().second
        val noiseDb = recent.minOf { it.first }

        val speechThreshold = max(noiseDb + speechMarginDb, absoluteSpeechDb)
        if (db >= speechThreshold) {
            speechRunMs += chunkMs
            silenceRunMs = 0.0
            if (speechRunMs >= minSpeechMs) heardSpeech = true
        } else {
            speechRunMs = 0.0
            if (heardSpeech && db < max(noiseDb + silenceMarginDb, absoluteSpeechDb)) silenceRunMs += chunkMs
            else if (heardSpeech) silenceRunMs = 0.0
        }

        return when {
            heardSpeech && silenceRunMs >= silenceMs -> Decision.END
            elapsedMs >= maxMs -> Decision.END
            !heardSpeech && elapsedMs >= noSpeechTimeoutMs -> Decision.NO_SPEECH
            else -> Decision.CONTINUE
        }
    }

    companion object {
        /** Nivel RMS del trozo en dBFS (0 = escala completa; silencio digital ≈ -96). */
        fun levelDb(pcm16: ByteArray): Double {
            val n = pcm16.size / 2
            if (n == 0) return -96.0
            var sum = 0.0
            for (i in 0 until n) {
                val lo = pcm16[2 * i].toInt() and 0xFF
                val hi = pcm16[2 * i + 1].toInt()
                val s = ((hi shl 8) or lo).toShort().toDouble()
                sum += s * s
            }
            val rms = sqrt(sum / n) / 32768.0
            return if (rms <= 1e-5) -96.0 else 20 * log10(rms)
        }
    }
}
