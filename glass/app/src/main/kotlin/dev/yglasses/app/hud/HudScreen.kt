package dev.yglasses.app.hud

import dev.yglasses.app.inventory.ProductCard
import dev.yglasses.core.HudState
import dev.yglasses.core.Phase
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** Aviso temporal o persistente que ocupa la línea superior (URL del servidor, permisos…). */
data class Notice(val text: String, val kind: Kind) {
    enum class Kind { INFO, WARN }
}

enum class TopStyle { TRANSCRIPT, NOTICE_INFO, NOTICE_WARN }
enum class BodyStyle { ANSWER, PARTIAL, HINT, ERROR }
enum class StatusStyle { OK, DIM, ERROR, HISTORY }

/**
 * Lo que se pinta en el HUD, ya decidido. Se calcula con [HudScreen.render] (función pura) y
 * [HudRenderer] solo lo aplica a las vistas.
 */
data class HudScreen(
    val top: String?,
    val topStyle: TopStyle,
    val body: String,
    val bodyStyle: BodyStyle,
    val status: String,
    val statusStyle: StatusStyle,
    /** Punto rojo de grabación (parpadea). */
    val recording: Boolean,
    /** Columna derecha de la línea de estado: imagen, latencia, posición de la tarjeta. */
    val meta: String,
    /** Cuando cambia, el cuerpo entra con una transición; las actualizaciones parciales no la cambian. */
    val sceneKey: String,
    /** Retícula del modo escaneo ([ScanScreen]). */
    val reticle: Boolean = false,
    /** Ficha del inventario en lugar del cuerpo ([dev.yglasses.app.inventory.InventoryScreen]). */
    val product: ProductCard? = null,
) {
    companion object {
        const val HINT_IDLE = "Toca para preguntar"
        const val HINT_OFFLINE = "Sin conexión con el servidor"
        const val HINT_LISTENING = "Te escucho… toca para enviar"
        const val HINT_THINKING = "Pensando…"

        private val CLOCK = DateTimeFormatter.ofPattern("HH:mm")

        /**
         * Decide el contenido del HUD a partir del estado del asistente, el historial, la tarjeta
         * seleccionada ([cursor], null = directo) y el aviso activo.
         */
        fun render(
            state: HudState,
            cards: List<AnswerCard>,
            cursor: Int?,
            notice: Notice?,
            zone: ZoneId = ZoneId.systemDefault(),
        ): HudScreen {
            val card = cursor?.let { cards.getOrNull(it) }
            val base = if (card != null) renderCard(card, cursor, cards.size, zone) else renderLive(state)
            return if (notice == null) {
                base
            } else {
                base.copy(
                    top = notice.text,
                    topStyle = if (notice.kind == Notice.Kind.WARN) TopStyle.NOTICE_WARN else TopStyle.NOTICE_INFO,
                )
            }
        }

        private fun renderCard(card: AnswerCard, index: Int, total: Int, zone: ZoneId): HudScreen {
            val time = CLOCK.format(Instant.ofEpochMilli(card.timeMillis).atZone(zone))
            return HudScreen(
                top = card.transcript?.takeIf { it.isNotBlank() },
                topStyle = TopStyle.TRANSCRIPT,
                body = card.lines.joinToString("\n"),
                bodyStyle = BodyStyle.ANSWER,
                status = "historial · $time · ↓ volver",
                statusStyle = StatusStyle.HISTORY,
                recording = false,
                meta = listOfNotNull(meta(card.usedImage, card.latencyMs).ifEmpty { null }, "${index + 1}/$total")
                    .joinToString(" · "),
                sceneKey = "card:$index:${card.timeMillis}",
            )
        }

        private fun renderLive(s: HudState): HudScreen {
            val top = s.transcript?.takeIf { it.isNotBlank() }
            val answer = s.answerLines.joinToString("\n")
            return when (s.phase) {
                Phase.OFFLINE -> HudScreen(
                    top, TopStyle.TRANSCRIPT, HINT_OFFLINE, BodyStyle.HINT,
                    s.status.ifBlank { "sin conexión" }, StatusStyle.DIM, false, "", "live:OFFLINE",
                )

                Phase.IDLE -> if (answer.isNotEmpty()) {
                    HudScreen(
                        top, TopStyle.TRANSCRIPT, answer, BodyStyle.ANSWER,
                        s.status.ifBlank { "listo" }, StatusStyle.OK, false,
                        meta(s.usedImage, s.latencyMs), "live:ANSWER:${answer.hashCode()}",
                    )
                } else {
                    HudScreen(
                        top, TopStyle.TRANSCRIPT, HINT_IDLE, BodyStyle.HINT,
                        s.status.ifBlank { "listo" }, StatusStyle.OK, false, "", "live:IDLE",
                    )
                }

                Phase.LISTENING -> HudScreen(
                    top, TopStyle.TRANSCRIPT, HINT_LISTENING, BodyStyle.HINT,
                    s.status.ifBlank { "escuchando" }, StatusStyle.OK, true, "", "live:LISTENING",
                )

                Phase.THINKING -> HudScreen(
                    top, TopStyle.TRANSCRIPT,
                    if (s.partialAnswer.isBlank()) HINT_THINKING else HudText.tail(s.partialAnswer),
                    if (s.partialAnswer.isBlank()) BodyStyle.HINT else BodyStyle.PARTIAL,
                    s.status.ifBlank { "pensando…" }, StatusStyle.OK, false, "",
                    // Misma escena con o sin parcial: el texto gris crece sin parpadear.
                    "live:THINKING",
                )

                Phase.ANSWER -> {
                    val body = answer.ifEmpty { HudText.wrap(s.partialAnswer).joinToString("\n") }
                    HudScreen(
                        top, TopStyle.TRANSCRIPT, body, BodyStyle.ANSWER,
                        s.status.ifBlank { "listo" }, StatusStyle.OK, false,
                        meta(s.usedImage, s.latencyMs), "live:ANSWER:${body.hashCode()}",
                    )
                }

                Phase.ERROR -> HudScreen(
                    top, TopStyle.TRANSCRIPT, s.error?.takeIf { it.isNotBlank() } ?: "Algo ha fallado",
                    BodyStyle.ERROR, s.status.ifBlank { "error" }, StatusStyle.ERROR, false, "",
                    "live:ERROR:${s.error.hashCode()}",
                )
            }
        }

        /** "imagen · 820 ms", "820 ms", "imagen" o "". */
        fun meta(usedImage: Boolean, latencyMs: Long?): String =
            listOfNotNull(if (usedImage) "imagen" else null, latencyMs?.let { HudText.latency(it) })
                .joinToString(" · ")
    }
}
