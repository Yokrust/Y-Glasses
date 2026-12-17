package dev.yglasses.core

/** Fase del asistente; decide qué pinta el HUD. */
enum class Phase {
    /** Sin conexión con el servidor. */
    OFFLINE,

    /** Conectado y esperando un gesto. */
    IDLE,

    /** Grabando la pregunta. */
    LISTENING,

    /** Pregunta enviada; esperando respuesta (puede ir llegando [HudState.partialAnswer]). */
    THINKING,

    /** Respuesta final en pantalla. */
    ANSWER,

    /** Algo falló; [HudState.error] explica qué. */
    ERROR,
}

/**
 * Todo lo que el HUD de 640×360 necesita para pintarse. Inmutable: la UI solo lo observa.
 *
 * Regla del prisma: el fondo es negro puro (#000000), que en las gafas se ve transparente.
 */
data class HudState(
    val phase: Phase = Phase.OFFLINE,
    /** Línea de estado corta (p. ej. "conectado", "reconectando en 4 s"). */
    val status: String = "",
    /** Lo que el servidor entendió de la pregunta. */
    val transcript: String? = null,
    /** Respuesta en curso, tal como llega por streaming. */
    val partialAnswer: String = "",
    /** Respuesta final ya cortada para el HUD. */
    val answerLines: List<String> = emptyList(),
    val usedImage: Boolean = false,
    /** Latencia total de la última respuesta, medida en las gafas. */
    val latencyMs: Long? = null,
    val error: String? = null,
)
