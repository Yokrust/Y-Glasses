package dev.yglasses.app.tts

import android.content.Context
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import dev.yglasses.app.measure.YgLog
import dev.yglasses.core.Speaker
import java.util.Locale

/**
 * [Speaker] con el `TextToSpeech` del sistema.
 *
 * - Usa español si el motor lo tiene; si no, el idioma por defecto del motor.
 * - Mientras el motor arranca, guarda solo el último texto pedido y lo dice al estar listo.
 * - Si no hay motor de TTS (p. ej. el AVD sin Google APIs) se queda en silencio, sin fallar.
 * - Registra (tag `YG.Speaker`, C10) cuándo empieza y acaba cada locución, en ms desde `speak()`:
 *   `locución 3 empieza a 412 ms de speak() (58 caracteres)` / `… termina a 3105 ms (dura 2693 ms)`.
 *
 * Se puede llamar desde cualquier hilo. Hay que llamar a [close] al terminar.
 */
class AndroidSpeaker(context: Context) : Speaker, AutoCloseable {

    private val lock = Any()
    private var tts: TextToSpeech? = null
    private var ready = false
    private var failed = false
    private var pending: String? = null
    private var pendingAt = 0L
    private var utterance = 0
    /** Cuándo se pidió cada locución (id → ms de `speak()`) y cuándo empezó a sonar. */
    private val requestedAt = HashMap<String, Long>()
    private val startedAt = HashMap<String, Long>()

    init {
        tts = try {
            TextToSpeech(context.applicationContext) { status -> onInit(status) }
        } catch (e: Exception) {
            Log.w(TAG, "No se pudo crear TextToSpeech; sin voz", e)
            failed = true
            null
        }
    }

    /** True si el motor está listo para hablar. */
    val isReady: Boolean get() = synchronized(lock) { ready }

    override fun speak(text: String) {
        if (text.isBlank()) return
        synchronized(lock) {
            if (failed) return
            val engine = tts
            if (!ready || engine == null) {
                pending = text
                pendingAt = SystemClock.elapsedRealtime()
                return
            }
            say(engine, text, SystemClock.elapsedRealtime())
        }
    }

    override fun stop() {
        synchronized(lock) {
            pending = null
            if (ready) runCatching { tts?.stop() }
        }
    }

    override fun close() {
        synchronized(lock) {
            pending = null
            ready = false
            failed = true
            runCatching { tts?.stop() }
            runCatching { tts?.shutdown() }
            tts = null
        }
    }

    private fun onInit(status: Int) {
        synchronized(lock) {
            val engine = tts
            if (status != TextToSpeech.SUCCESS || engine == null || failed) {
                Log.w(TAG, "Motor de TTS no disponible (status=$status); sin voz")
                failed = true
                pending = null
                return
            }
            chooseLanguage(engine)
            engine.setOnUtteranceProgressListener(progress)
            ready = true
            pending?.let { say(engine, it, pendingAt) }
            pending = null
        }
    }

    private fun chooseLanguage(engine: TextToSpeech) {
        val candidates = listOf(Locale.forLanguageTag("es-ES"), Locale.forLanguageTag("es"))
        val spanish = candidates.firstOrNull { locale ->
            runCatching { engine.isLanguageAvailable(locale) >= TextToSpeech.LANG_AVAILABLE }.getOrDefault(false)
        }
        if (spanish != null) {
            val result = runCatching { engine.setLanguage(spanish) }.getOrDefault(TextToSpeech.LANG_NOT_SUPPORTED)
            if (result >= TextToSpeech.LANG_AVAILABLE) {
                Log.i(TAG, "TTS en ${engine.voice?.locale ?: spanish}")
                return
            }
        }
        Log.i(TAG, "TTS sin español; se usa el idioma por defecto del motor")
    }

    private fun say(engine: TextToSpeech, text: String, askedAt: Long) {
        val id = "yglasses-${utterance++}"
        requestedAt[id] = askedAt
        if (requestedAt.size > MAX_TRACKED) requestedAt.keys.firstOrNull()?.let(requestedAt::remove)
        val result = runCatching { engine.speak(text, TextToSpeech.QUEUE_FLUSH, null, id) }
            .getOrDefault(TextToSpeech.ERROR)
        if (result != TextToSpeech.SUCCESS) Log.w(TAG, "TTS no pudo decir el texto (result=$result)")
        else Log.d(TAG, "locución ${short(id)} pedida (${text.length} caracteres)")
    }

    /** Llega en un hilo del motor de TTS. */
    private val progress = object : UtteranceProgressListener() {
        override fun onStart(utteranceId: String) {
            val now = SystemClock.elapsedRealtime()
            val asked = synchronized(lock) { startedAt[utteranceId] = now; requestedAt[utteranceId] }
            Log.i(TAG, "locución ${short(utteranceId)} empieza a ${asked?.let { now - it } ?: "?"} ms de speak()")
        }

        override fun onDone(utteranceId: String) = finished(utteranceId, "termina")

        override fun onStop(utteranceId: String, interrupted: Boolean) = finished(utteranceId, "interrumpida")

        @Deprecated("Deprecated in Java")
        override fun onError(utteranceId: String) = finished(utteranceId, "error")

        override fun onError(utteranceId: String, errorCode: Int) = finished(utteranceId, "error $errorCode")

        private fun finished(id: String, what: String) {
            val now = SystemClock.elapsedRealtime()
            val (asked, started) = synchronized(lock) { requestedAt.remove(id) to startedAt.remove(id) }
            Log.i(
                TAG,
                "locución ${short(id)} $what a ${asked?.let { now - it } ?: "?"} ms de speak()" +
                    (started?.let { " (sonó ${now - it} ms)" } ?: ""),
            )
        }
    }

    private companion object {
        const val TAG = YgLog.SPEAKER
        const val MAX_TRACKED = 32

        fun short(id: String) = id.removePrefix("yglasses-")
    }
}
