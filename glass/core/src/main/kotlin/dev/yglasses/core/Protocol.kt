package dev.yglasses.core

/**
 * Modelos del protocolo v1 gafas ↔ servidor (ver docs/protocolo.md).
 *
 * Aquí solo están los tipos. La codificación a JSON / binario vive en el módulo :client.
 */

/** Mensajes JSON que las gafas envían al servidor. */
sealed interface ClientMessage {
    data class Hello(val client: String, val maxLines: Int? = null, val charsPerLine: Int? = null) : ClientMessage
    data class ListenStart(val sampleRate: Int = 16_000) : ClientMessage
    data object ListenEnd : ClientMessage
    data class Ask(val text: String) : ClientMessage
    data object Cancel : ClientMessage
    data object Ping : ClientMessage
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
}

/** Prefijos de los mensajes binarios (byte 0). */
object BinaryKind {
    const val JPEG: Byte = 0x01
    const val PCM16: Byte = 0x02
}
