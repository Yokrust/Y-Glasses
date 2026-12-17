package dev.yglasses.core

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/*
 * Contratos entre módulos. Cada interfaz tiene UNA implementación real en otro módulo:
 *
 *   GlassLink    → :client  (WebSocket OkHttp)
 *   FrameSource  → :capture (Camera2)
 *   AudioSource  → :capture (AudioRecord)
 *   Speaker      → :app     (TextToSpeech de Android)
 *   Assistant    → :core    (AssistantController, une todo lo anterior)
 *
 * Cambiar estas firmas afecta a todos los módulos: hacerlo solo de forma coordinada.
 */

/** Estado de la conexión con el servidor. */
sealed interface ConnectionState {
    data object Disconnected : ConnectionState
    data object Connecting : ConnectionState
    data class Connected(val ready: ServerEvent.Ready) : ConnectionState
    /** Conexión perdida; se reintenta en [delayMs] (intento número [attempt]). */
    data class Reconnecting(val attempt: Int, val delayMs: Long, val reason: String?) : ConnectionState
}

/** Conexión con el servidor "cerebro". Debe reconectarse sola tras cortes de Wi-Fi. */
interface GlassLink {
    val connection: StateFlow<ConnectionState>

    /** Eventos del servidor (hot flow): todo lo que llegue mientras haya conexión. */
    val events: Flow<ServerEvent>

    /** Conecta a [url] (ws:// o wss://, con ?token= si hace falta) y mantiene la conexión viva. */
    fun connect(url: String)

    /** Cierra la conexión y deja de reconectar. */
    fun close()

    /** Devuelven false si no hay conexión (el mensaje se descarta, no se encola). */
    fun send(message: ClientMessage): Boolean
    fun sendFrame(jpeg: ByteArray): Boolean
    fun sendAudio(pcm16: ByteArray): Boolean
}

/** Cámara: entrega una foto JPEG bajo demanda (~640×360, calidad ~70). */
interface FrameSource {
    suspend fun open()

    /** Foto actual, o null si la cámara no está disponible. */
    suspend fun capture(): ByteArray?

    fun close()
}

/** Micrófono: PCM 16 bit LE mono. Coleccionar el flow graba; cancelar la colección para. */
interface AudioSource {
    val sampleRate: Int

    /** Trozos de ~100 ms mientras se colecciona. */
    fun record(): Flow<ByteArray>
}

/** Voz de salida (TTS en el dispositivo). */
interface Speaker {
    fun speak(text: String)
    fun stop()
}

/** Lo que la interfaz necesita del asistente: estado observable + acciones de los gestos. */
interface Assistant {
    val state: StateFlow<HudState>

    /** Tap: empieza a escuchar o, si ya escucha, envía la pregunta. */
    fun toggleListening()

    /** Pregunta por texto (sin voz). */
    fun ask(text: String)

    /** Deslizar hacia abajo: cancela lo que esté en curso. */
    fun cancel()
}
