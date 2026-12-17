package dev.yglasses.app.hud

/** Utilidades de texto para el HUD de 3 líneas × 34 caracteres (los valores por defecto del servidor). */
object HudText {
    const val MAX_LINES = 3
    const val CHARS_PER_LINE = 34

    /**
     * Corta [text] en como mucho [maxLines] líneas de [width] caracteres, por palabras.
     * Si sobra texto, la última línea termina en "…". Equivale a `format_for_hud` del servidor.
     */
    fun wrap(text: String, maxLines: Int = MAX_LINES, width: Int = CHARS_PER_LINE): List<String> {
        val words = text.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (words.isEmpty()) return emptyList()
        val lines = mutableListOf<String>()
        val current = StringBuilder()
        for (raw in words) {
            var word = raw
            // Palabras más largas que la línea: se parten a la fuerza.
            while (word.length > width) {
                if (current.isNotEmpty()) {
                    lines += current.toString(); current.clear()
                }
                lines += word.take(width)
                word = word.drop(width)
            }
            if (current.isEmpty()) {
                current.append(word)
            } else if (current.length + 1 + word.length <= width) {
                current.append(' ').append(word)
            } else {
                lines += current.toString(); current.clear(); current.append(word)
            }
        }
        if (current.isNotEmpty()) lines += current.toString()
        if (lines.size <= maxLines) return lines
        val kept = lines.take(maxLines).toMutableList()
        kept[maxLines - 1] = kept[maxLines - 1].take(width - 1).trimEnd(' ', ',', ';', ':', '.') + "…"
        return kept
    }

    /**
     * Final de una respuesta parcial que crece por streaming: si no cabe en [maxChars], se queda
     * con las últimas palabras precedidas de "…", para que se vea siempre lo más reciente.
     */
    fun tail(text: String, maxChars: Int = MAX_LINES * CHARS_PER_LINE): String {
        val clean = text.trim().replace(Regex("\\s+"), " ")
        if (clean.length <= maxChars) return clean
        val cut = clean.takeLast(maxChars - 1)
        val firstSpace = cut.indexOf(' ')
        val fromWord = if (firstSpace in 0 until cut.length / 3) cut.substring(firstSpace + 1) else cut
        return "…" + fromWord
    }

    /** Latencia legible: "820 ms" o "1,4 s". */
    fun latency(ms: Long): String =
        if (ms < 1000) "$ms ms" else String.format(java.util.Locale.ROOT, "%.1f s", ms / 1000.0).replace('.', ',')
}
