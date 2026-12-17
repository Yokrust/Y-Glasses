package dev.yglasses.app.hud

import dev.yglasses.core.HudState
import dev.yglasses.core.Phase

/** Una respuesta anterior guardada en el historial local (solo en memoria). */
data class AnswerCard(
    val transcript: String?,
    val lines: List<String>,
    val usedImage: Boolean,
    val latencyMs: Long?,
    val timeMillis: Long,
)

/**
 * Historial de respuestas. Se alimenta con cada [HudState] y guarda una tarjeta cada vez que
 * aparece una respuesta final nueva (al entrar en [Phase.ANSWER] o si cambian sus líneas).
 */
class CardHistory(private val maxCards: Int = 20) {
    private val _cards = ArrayList<AnswerCard>()
    val cards: List<AnswerCard> get() = _cards.toList()

    private var lastPhase: Phase? = null
    private var lastLines: List<String> = emptyList()

    /** Devuelve true si se ha añadido una tarjeta. */
    fun observe(state: HudState, nowMillis: Long): Boolean {
        val isNew = state.phase == Phase.ANSWER && state.answerLines.isNotEmpty() &&
            (lastPhase != Phase.ANSWER || state.answerLines != lastLines)
        lastPhase = state.phase
        lastLines = state.answerLines
        if (!isNew) return false
        _cards += AnswerCard(state.transcript, state.answerLines, state.usedImage, state.latencyMs, nowMillis)
        if (_cards.size > maxCards) _cards.removeAt(0)
        return true
    }
}

/**
 * Navegación entre tarjetas. El cursor es el índice en el historial (0 = la más antigua) o
 * null para la vista en directo. Si el directo ya muestra la tarjeta más reciente
 * ([liveShowsNewest]), esa tarjeta se salta para que deslizar siempre cambie lo que se ve.
 */
object CardNav {
    /** Deslizar atrás: hacia respuestas más antiguas. Devuelve el mismo cursor si no hay más. */
    fun back(cursor: Int?, size: Int, liveShowsNewest: Boolean): Int? {
        if (cursor == null) {
            val target = size - 1 - if (liveShowsNewest) 1 else 0
            return if (target >= 0) target else null
        }
        return if (cursor > 0) cursor - 1 else cursor
    }

    /** Deslizar adelante: hacia respuestas más recientes y, al final, al directo (null). */
    fun forward(cursor: Int?, size: Int, liveShowsNewest: Boolean): Int? {
        if (cursor == null) return null
        val next = cursor + 1
        val lastBrowsable = size - 1 - if (liveShowsNewest) 1 else 0
        return if (next > lastBrowsable) null else next
    }

    /** True si el directo está mostrando la misma respuesta que la última tarjeta. */
    fun liveShowsNewest(state: HudState, cards: List<AnswerCard>): Boolean {
        val newest = cards.lastOrNull() ?: return false
        return state.answerLines.isNotEmpty() && state.answerLines == newest.lines &&
            (state.phase == Phase.ANSWER || state.phase == Phase.IDLE)
    }
}
