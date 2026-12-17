package dev.yglasses.app.telemetry

import dev.yglasses.core.TelemetryItem
import dev.yglasses.core.TelemetryLevel
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * Aviso superpuesto de una alerta (la primera de la cola). Funciones puras: [TelemetryOverlayView]
 * solo lo pinta.
 *
 * ```
 *  ┌──────────────────────────────────────────────┐
 *  │ ◆ ALERTA                        1/3 · 14:05  │
 *  │ nginx caído                                  │
 *  │ web-2 no responde en :443                    │
 *  │ toca para marcar como vista                  │
 *  └──────────────────────────────────────────────┘
 * ```
 */
data class AlertOverlay(
    val id: String,
    val title: String,
    val text: String,
    /** "1/3 · 14:05" (posición solo si hay más de una en cola). */
    val meta: String,
) {
    companion object {
        const val HINT = "toca para marcar como vista"

        fun of(alerts: List<TelemetryItem>, zone: ZoneId = ZoneId.systemDefault()): AlertOverlay? {
            val head = alerts.firstOrNull() ?: return null
            val time = TelemetryText.clock(head.ts, zone)
            val meta = if (alerts.size > 1) "1/${alerts.size} · $time" else time
            return AlertOverlay(head.id, head.title.ifBlank { head.topic }, head.text, meta)
        }

        /** Lo que dice el TTS: corto, solo para alertas. */
        fun speech(item: TelemetryItem): String = "Alerta. ${item.title.ifBlank { "telemetría" }}"
    }
}

/** Una fila del panel. */
data class PanelRow(
    val level: TelemetryLevel,
    val title: String,
    val text: String,
    val selected: Boolean,
    /** Alerta ya reconocida (se pinta atenuada). */
    val acked: Boolean,
)

/**
 * Panel de telemetría (mantener pulsado el touchpad o tecla M): el último evento de cada tópico.
 *
 * ```
 *  Telemetría                                   3/5
 *     ● backup nocturno   progreso 55 %
 *  ▸  ● CPU   41 %                          ← seleccionada
 *     ▲ Disco raiz   87 % usado
 *     ◆ nginx caído   web-2 no responde
 *  41 %                                     ← texto completo de la seleccionada (2 líneas)
 *  14:05:12 · yglass/metricas/cpu · ↓ cerrar
 * ```
 */
data class TelemetryPanelScreen(
    val header: String,
    val meta: String,
    val rows: List<PanelRow>,
    /** Mensaje en lugar de las filas (sin datos). */
    val empty: String?,
    /** Texto completo de la fila seleccionada. */
    val detail: String,
    val footer: String,
    /** El pie es una acción sobre una alerta (se pinta en rojo). */
    val footerAlert: Boolean,
) {
    companion object {
        const val ROWS = 4
        const val EMPTY = "Sin telemetría todavía"

        /** [cursor]: tópico seleccionado (null o desaparecido = el primero). */
        fun render(state: TelemetryState, cursor: String?, zone: ZoneId = ZoneId.systemDefault()): TelemetryPanelScreen {
            val items = state.items
            val conn = if (state.connected) "" else "sin conexión"
            if (items.isEmpty()) {
                return TelemetryPanelScreen("Telemetría", conn, emptyList(), EMPTY, "", "↓ cerrar", false)
            }
            val sel = selectedIndex(items, cursor)
            val start = (sel - 1).coerceIn(0, maxOf(0, items.size - ROWS))
            val rows = items.subList(start, minOf(items.size, start + ROWS)).mapIndexed { i, it ->
                PanelRow(it.level, it.title.ifBlank { it.topic }, it.text, start + i == sel, it.acked)
            }
            val item = items[sel]
            val pendingAlert = item.level == TelemetryLevel.ALERT && !item.acked
            val hint = if (pendingAlert) "toca: vista" else "↓ cerrar"
            return TelemetryPanelScreen(
                header = "Telemetría",
                meta = listOf(conn, "${sel + 1}/${items.size}").filter { it.isNotEmpty() }.joinToString(" · "),
                rows = rows,
                empty = null,
                detail = item.text,
                footer = "$hint · ${TelemetryText.clock(item.ts, zone, seconds = true)} · ${item.topic}",
                footerAlert = pendingAlert,
            )
        }

        fun selectedIndex(items: List<TelemetryItem>, cursor: String?): Int =
            items.indexOfFirst { it.topic == cursor }.takeIf { it >= 0 } ?: 0
    }
}

object TelemetryText {
    private val HM = DateTimeFormatter.ofPattern("HH:mm")
    private val HMS = DateTimeFormatter.ofPattern("HH:mm:ss")

    fun clock(ts: Long, zone: ZoneId, seconds: Boolean = false): String =
        if (ts <= 0) "—" else (if (seconds) HMS else HM).format(Instant.ofEpochMilli(ts).atZone(zone))

    /** Marca de nivel: forma Y color distintos (no depender solo del color). */
    fun marker(level: TelemetryLevel, acked: Boolean): String = when (level) {
        TelemetryLevel.INFO -> "●"
        TelemetryLevel.WARN -> "▲"
        TelemetryLevel.ALERT -> if (acked) "◇" else "◆"
    }
}
