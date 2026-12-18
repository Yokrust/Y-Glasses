package dev.yglasses.core

import kotlin.math.log10
import kotlin.math.max
import kotlin.math.roundToInt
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
 *
 * Para ajustar los umbrales sin compilar, [summary] resume cada pregunta (ruido estimado, pico,
 * inicio de la voz, motivo y momento del fin) y [Config] agrupa los umbrales que la app deja
 * cambiar con extras de adb (ver `glass/README.md`, "Medir en hardware").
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
    /** Umbrales del detector, agrupados para poder guardarlos y cambiarlos sin compilar. */
    data class Config(
        val speechMarginDb: Double = 12.0,
        val silenceMarginDb: Double = 6.0,
        val minSpeechMs: Int = 150,
        val silenceMs: Int = 1_000,
        val noSpeechTimeoutMs: Int = 6_000,
        val maxMs: Int = 15_000,
        val absoluteSpeechDb: Double = -45.0,
    ) {
        /** Forma compacta para el log: `voz+12 silencio+6 min_voz=150 silencio_ms=1000 …`. */
        override fun toString() =
            "voz+${fmt(speechMarginDb)} silencio+${fmt(silenceMarginDb)} min_voz_ms=$minSpeechMs " +
                "silencio_ms=$silenceMs sin_voz_ms=$noSpeechTimeoutMs max_ms=$maxMs suelo_db=${fmt(absoluteSpeechDb)}"
    }

    constructor(sampleRate: Int, config: Config) : this(
        sampleRate = sampleRate,
        speechMarginDb = config.speechMarginDb,
        silenceMarginDb = config.silenceMarginDb,
        minSpeechMs = config.minSpeechMs,
        silenceMs = config.silenceMs,
        noSpeechTimeoutMs = config.noSpeechTimeoutMs,
        maxMs = config.maxMs,
        absoluteSpeechDb = config.absoluteSpeechDb,
    )

    enum class Decision { CONTINUE, END, NO_SPEECH }

    /** Por qué terminó la escucha (o null si el detector aún no ha decidido). */
    enum class EndReason(val label: String) {
        /** Hubo voz y después [silenceMs] de silencio. */
        SILENCE("silencio"),

        /** Se llegó a [maxMs]. */
        MAX_DURATION("maximo"),

        /** No hubo voz en [noSpeechTimeoutMs]. */
        NO_SPEECH("sin_voz"),
    }

    /**
     * Resumen de una pregunta para el log, en formato `clave=valor`.
     *
     * @property reason motivo del fin, o null si la escucha la terminó otra cosa (segundo tap).
     * @property elapsedMs audio procesado (ms).
     * @property noiseDb ruido de fondo estimado en el último trozo (dBFS).
     * @property peakDb nivel del trozo más fuerte (dBFS).
     * @property speechStartMs inicio de la racha de voz que confirmó que había voz, o null si no hubo.
     * @property silenceMs silencio seguido al final (ms).
     */
    data class Summary(
        val reason: EndReason?,
        val elapsedMs: Int,
        val noiseDb: Double,
        val peakDb: Double,
        val speechStartMs: Int?,
        val silenceMs: Int,
    ) {
        override fun toString() =
            "fin=${reason?.label ?: "tap"} ms=$elapsedMs ruido_db=${fmt(noiseDb)} pico_db=${fmt(peakDb)} " +
                "voz_desde_ms=${speechStartMs ?: "-"} silencio_ms=$silenceMs"
    }

    private var elapsedMs = 0.0
    /** Niveles recientes (dBFS, duración en ms) para estimar el ruido de fondo. */
    private val recent = ArrayDeque<Pair<Double, Double>>()
    private var speechRunMs = 0.0
    private var silenceRunMs = 0.0
    private var heardSpeech = false
    private var noiseDb = -96.0
    private var peakDb = -96.0
    private var speechStartMs: Double? = null
    private var reason: EndReason? = null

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
        noiseDb = recent.minOf { it.first }
        peakDb = max(peakDb, db)

        val speechThreshold = max(noiseDb + speechMarginDb, absoluteSpeechDb)
        if (db >= speechThreshold) {
            speechRunMs += chunkMs
            silenceRunMs = 0.0
            if (speechRunMs >= minSpeechMs && !heardSpeech) {
                heardSpeech = true
                speechStartMs = elapsedMs - speechRunMs
            }
        } else {
            speechRunMs = 0.0
            if (heardSpeech && db < max(noiseDb + silenceMarginDb, absoluteSpeechDb)) silenceRunMs += chunkMs
            else if (heardSpeech) silenceRunMs = 0.0
        }

        val decision = when {
            heardSpeech && silenceRunMs >= silenceMs -> Decision.END.also { reason = EndReason.SILENCE }
            elapsedMs >= maxMs -> Decision.END.also { reason = EndReason.MAX_DURATION }
            !heardSpeech && elapsedMs >= noSpeechTimeoutMs -> Decision.NO_SPEECH.also { reason = EndReason.NO_SPEECH }
            else -> Decision.CONTINUE
        }
        return decision
    }

    /** Resumen de lo procesado hasta ahora (una línea de log por pregunta). */
    fun summary(): Summary = Summary(
        reason = reason,
        elapsedMs = elapsedMs.roundToInt(),
        noiseDb = noiseDb,
        peakDb = peakDb,
        speechStartMs = speechStartMs?.roundToInt(),
        silenceMs = silenceRunMs.roundToInt(),
    )

    companion object {
        /** Un decimal y punto decimal, sea cual sea el idioma del sistema. */
        internal fun fmt(v: Double): String = "%.1f".format(java.util.Locale.ROOT, v).removeSuffix(".0")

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
