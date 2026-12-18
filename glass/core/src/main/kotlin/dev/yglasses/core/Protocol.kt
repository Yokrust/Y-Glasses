package dev.yglasses.core

/**
 * Modelos del protocolo v1 gafas ↔ servidor (ver docs/protocolo.md).
 *
 * Aquí solo están los tipos. La codificación a JSON / binario vive en el módulo :client.
 */

/** Mensajes JSON que las gafas envían al servidor. */
sealed interface ClientMessage {
    data class Hello(val client: String, val maxLines: Int? = null, val charsPerLine: Int? = null) : ClientMessage
    /**
     * Empieza a enviar audio. Los campos nuevos son opcionales (por defecto, el ciclo de siempre):
     * - [partial]: el servidor envía [ServerEvent.TranscriptPartial] mientras llega el audio,
     *   transcribiendo cada [partialIntervalMs] solo los últimos [windowMs] (null = valor del servidor).
     * - [mode]: [ListenMode.DICTATION] → `listen_end` devuelve solo el `transcript`, sin respuesta.
     */
    data class ListenStart(
        val sampleRate: Int = 16_000,
        val partial: Boolean = false,
        val mode: ListenMode? = null,
        val windowMs: Int? = null,
        val partialIntervalMs: Int? = null,
    ) : ClientMessage
    data object ListenEnd : ClientMessage
    data class Ask(val text: String) : ClientMessage
    data object Cancel : ClientMessage
    data object Ping : ClientMessage

    /** Borra la memoria corta de la sesión (opcional en el protocolo v1; sin respuesta). */
    data object Reset : ClientMessage

    /** Alerta de telemetría vista (tap sobre el aviso). El servidor responde con [ServerEvent.TelemetryAcked]. */
    data class TelemetryAck(val id: String) : ClientMessage
}

/** Qué hace el servidor al recibir `listen_end` (campo `mode` de `listen_start`). */
enum class ListenMode(val wire: String) {
    /** Pregunta al modelo (por defecto). */
    ASK("ask"),

    /** Solo transcribe: el `transcript` final es la respuesta. */
    DICTATION("dictation"),
}

/** Mensajes JSON que el servidor envía a las gafas. */
sealed interface ServerEvent {
    data class Ready(
        val session: String,
        val stt: String,
        val vlm: String,
        val vision: Boolean,
        val maxLines: Int,
        val charsPerLine: Int,
    ) : ServerEvent

    data class Transcript(val text: String) : ServerEvent

    /**
     * Transcripción provisional de los últimos [windowMs] de audio (solo con
     * `ListenStart(partial = true)`). No es acumulativa: cada una cubre solo la ventana reciente.
     * [seq] empieza en 1 en cada `listen_start`; [audioMs] es el audio recibido desde entonces y
     * [sttMs] lo que tardó el servidor en transcribirla.
     */
    data class TranscriptPartial(
        val text: String,
        val seq: Int = 0,
        val audioMs: Long = 0,
        val windowMs: Long = 0,
        val sttMs: Long = 0,
    ) : ServerEvent
    data class AnswerDelta(val text: String) : ServerEvent

    /** [text] completo es para TTS; [lines] ya viene cortado para el HUD. */
    data class Answer(
        val text: String,
        val lines: List<String>,
        val usedImage: Boolean,
        val timings: Map<String, Long>,
    ) : ServerEvent

    data class Error(val code: String, val message: String) : ServerEvent
    data object Pong : ServerEvent

    /** Un evento de telemetría (MQTT, reenviado por el servidor a todas las conexiones). */
    data class Telemetry(val item: TelemetryItem) : ServerEvent

    /**
     * Estado de la telemetría al conectar (justo después de `ready`): sustituye al que tuviera
     * el cliente. [items] van del más antiguo al más reciente.
     */
    data class TelemetrySnapshot(val items: List<TelemetryItem>) : ServerEvent

    /** La alerta [id] se ha reconocido (desde estas gafas u otra conexión). */
    data class TelemetryAcked(val id: String) : ServerEvent
}

/** Nivel de un evento de telemetría: solo [ALERT] interrumpe; [INFO] y [WARN] van al panel. */
enum class TelemetryLevel(val wire: String) {
    INFO("info"),
    WARN("warn"),
    ALERT("alert"),
    ;

    companion object {
        /** Nivel del cable; uno desconocido (de un servidor más nuevo) se trata como [INFO]. */
        fun fromWire(value: String?): TelemetryLevel = entries.firstOrNull { it.wire == value } ?: INFO
    }
}

/**
 * Un evento de telemetría ya normalizado por el servidor (ver docs/protocolo.md, «Telemetría»).
 *
 * @property topic tópico MQTT de origen; el panel muestra el último evento de cada uno.
 * @property ts cuándo ocurrió, en ms desde epoch.
 * @property acked solo en el snapshot: alerta ya reconocida.
 */
data class TelemetryItem(
    val id: String,
    val topic: String,
    val level: TelemetryLevel,
    val title: String,
    val text: String,
    val ts: Long,
    val acked: Boolean = false,
)

/** Prefijos de los mensajes binarios (byte 0). */
object BinaryKind {
    const val JPEG: Byte = 0x01
    const val PCM16: Byte = 0x02
}
