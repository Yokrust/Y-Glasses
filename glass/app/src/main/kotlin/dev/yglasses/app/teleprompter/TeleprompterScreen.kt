package dev.yglasses.app.teleprompter

import kotlin.math.roundToInt

/** Papel de cada línea; decide su color en [TeleprompterView]. */
enum class LineRole {
    /** Línea ya leída, por encima de la actual (muy tenue). */
    PREVIOUS,

    /** La que se está leyendo: blanca, con lo ya leído en gris. */
    CURRENT,

    /** La siguiente: atenuada. */
    NEXT,

    /** Las de después: más atenuadas. */
    LATER,

    /** Guion en la lista (sin elegir / elegido). */
    ITEM,
    ITEM_SELECTED,

    /** Mensaje (cargando, error, fin). */
    MESSAGE,
}

/**
 * Una línea del teleprompter. [readChars] = cuántos caracteres del principio ya se han leído
 * (solo en [LineRole.CURRENT]). [heading] = encabezado del guion (ámbar).
 */
data class TeleLine(val text: String, val role: LineRole, val readChars: Int = 0, val heading: Boolean = false)

enum class TeleStatus { OK, PAUSED, DIM, ERROR }

/** Lo que pinta [TeleprompterView], ya decidido (función pura, se prueba en la JVM). */
data class TeleprompterScreen(
    val header: String,
    /** Derecha de la cabecera: progreso o posición en la lista. */
    val meta: String,
    /** Siempre [ROWS] líneas (vacías si no hay nada), para que la actual no se mueva. */
    val lines: List<TeleLine>,
    val status: String,
    val statusStyle: TeleStatus,
    /** Punto rojo: el micro está transmitiendo. */
    val recording: Boolean,
) {
    companion object {
        const val ROWS = 4

        fun render(s: TeleprompterState): TeleprompterScreen = when (s) {
            is TeleprompterState.Loading -> message("Teleprompter", s.message, "↓ salir", TeleStatus.DIM)
            is TeleprompterState.Failed -> message("Teleprompter", s.message, "toca para reintentar · ↓ salir", TeleStatus.ERROR)
            is TeleprompterState.Choosing -> choosing(s)
            is TeleprompterState.Reading -> reading(s)
        }

        private fun message(header: String, text: String, status: String, style: TeleStatus) = TeleprompterScreen(
            header, "", pad(wrap(text).map { TeleLine(it, LineRole.MESSAGE) }), status, style, false,
        )

        /** Corta un mensaje en líneas de [TeleprompterController.CHARS_PER_LINE] (como mucho [ROWS]). */
        fun wrap(text: String): List<String> {
            val out = ArrayList<String>()
            var line = StringBuilder()
            for (w in text.split(' ').filter { it.isNotEmpty() }) {
                if (line.isNotEmpty() && line.length + 1 + w.length > TeleprompterController.CHARS_PER_LINE) {
                    out += line.toString()
                    line = StringBuilder()
                }
                if (line.isNotEmpty()) line.append(' ')
                line.append(w)
            }
            if (line.isNotEmpty()) out += line.toString()
            return out.take(ROWS)
        }

        private fun choosing(s: TeleprompterState.Choosing): TeleprompterScreen {
            // Ventana de ROWS guiones que sigue al elegido.
            val first = (s.selected - 1).coerceIn(0, maxOf(0, s.scripts.size - ROWS))
            val lines = s.scripts.drop(first).take(ROWS).mapIndexed { i, sc ->
                val minutes = if (sc.minutes > 0) " · ${formatMinutes(sc.minutes)}" else ""
                TeleLine(
                    sc.title + minutes,
                    if (first + i == s.selected) LineRole.ITEM_SELECTED else LineRole.ITEM,
                )
            }
            return TeleprompterScreen(
                "Elige un guion", "${s.selected + 1}/${s.scripts.size}", pad(lines),
                "toca para leer · ←/→ elegir · ↓ salir", TeleStatus.OK, false,
            )
        }

        private fun reading(s: TeleprompterState.Reading): TeleprompterScreen {
            val layout = s.layout
            val current = layout.lineOf(s.position)
            val lines = (current - 1..current + 2).map { i ->
                val line = layout.lines.getOrNull(i) ?: return@map TeleLine("", LineRole.LATER)
                val role = when {
                    i < current -> LineRole.PREVIOUS
                    i == current -> if (s.finished) LineRole.PREVIOUS else LineRole.CURRENT
                    i == current + 1 -> LineRole.NEXT
                    else -> LineRole.LATER
                }
                val read = if (role == LineRole.CURRENT && s.position > line.start) {
                    s.script.words.subList(line.start, minOf(s.position, line.end)).joinToString(" ") { it.text }.length
                } else 0
                TeleLine(line.text, role, read, line.heading)
            }
            val total = s.script.words.size
            val percent = if (total == 0) 100 else (100.0 * s.position / total).roundToInt()
            val (status, style) = when {
                s.notice != null -> s.notice to TeleStatus.ERROR
                s.finished -> "fin del guion · toca para empezar de nuevo · ↓ salir" to TeleStatus.OK
                s.connection != null -> s.connection to TeleStatus.DIM
                s.paused -> "en pausa · toca para seguir" to TeleStatus.PAUSED
                else -> "siguiendo tu voz · toca para pausar" to TeleStatus.OK
            }
            return TeleprompterScreen(s.script.title, "$percent %", lines, status, style, s.listening)
        }

        private fun pad(lines: List<TeleLine>) = lines + List(ROWS - lines.size) { TeleLine("", LineRole.LATER) }

        private fun formatMinutes(m: Double): String =
            if (m < 1) "<1 min" else "${m.roundToInt()} min"
    }
}
