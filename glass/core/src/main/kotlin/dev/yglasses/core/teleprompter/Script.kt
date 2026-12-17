package dev.yglasses.core.teleprompter

/** Guion en la lista del servidor (`GET /api/scripts`). */
data class ScriptSummary(
    val id: String,
    val title: String,
    val words: Int = 0,
    val minutes: Double = 0.0,
)

/** Párrafo del guion; [heading] = encabezado (se pinta distinto y no hace falta leerlo). */
data class ScriptParagraph(val text: String, val heading: Boolean = false)

/** Palabra del guion tal como se muestra, con su párrafo y si empieza frase. */
data class ScriptWord(
    val text: String,
    val paragraph: Int,
    val heading: Boolean,
    val sentenceStart: Boolean,
)

/**
 * Guion completo (`GET /api/scripts/{id}`).
 *
 * [words] numera las palabras en orden (separadas por espacios, como en el servidor). La posición
 * del lector se expresa como "palabras ya leídas": 0 = al principio, `words.size` = terminado.
 */
data class Script(val id: String, val title: String, val paragraphs: List<ScriptParagraph>) {

    val words: List<ScriptWord> by lazy {
        val out = ArrayList<ScriptWord>()
        paragraphs.forEachIndexed { p, para ->
            var newSentence = true
            for (w in para.text.split(WHITESPACE)) {
                if (w.isEmpty()) continue
                out += ScriptWord(w, p, para.heading, newSentence)
                newSentence = w.last() in SENTENCE_END
            }
        }
        out
    }

    /** Índices de palabra donde empieza cada frase (y cada párrafo), en orden. */
    val sentenceStarts: List<Int> by lazy { words.indices.filter { words[it].sentenceStart } }

    /** Inicio de la frase siguiente a la que contiene [position]; `words.size` si no hay más. */
    fun nextSentence(position: Int): Int = sentenceStarts.firstOrNull { it > position } ?: words.size

    /**
     * Inicio de la frase anterior: si [position] está bien dentro de una frase, vuelve a su
     * principio; si está justo al principio (≤ 2 palabras leídas), a la frase de antes.
     */
    fun previousSentence(position: Int): Int {
        val current = sentenceStarts.lastOrNull { it <= position } ?: return 0
        if (position - current > 2) return current
        return sentenceStarts.lastOrNull { it < current } ?: 0
    }

    private companion object {
        val WHITESPACE = Regex("\\s+")
        val SENTENCE_END = setOf('.', '!', '?', ':', ';', '…')
    }
}

/** Línea del HUD: palabras [start, end) de un mismo párrafo. */
data class ScriptLine(val start: Int, val end: Int, val text: String, val heading: Boolean)

/**
 * Corta el guion en líneas de como mucho [charsPerLine] caracteres. Cada párrafo empieza línea;
 * una palabra más larga que la línea va sola en la suya.
 */
class ScriptLayout(val script: Script, val charsPerLine: Int) {

    val lines: List<ScriptLine> = buildList {
        val words = script.words
        var i = 0
        while (i < words.size) {
            val start = i
            var len = words[i].text.length
            i++
            while (i < words.size && words[i].paragraph == words[start].paragraph &&
                len + 1 + words[i].text.length <= charsPerLine
            ) {
                len += 1 + words[i].text.length
                i++
            }
            add(ScriptLine(start, i, words.subList(start, i).joinToString(" ") { it.text }, words[start].heading))
        }
    }

    /** Línea que contiene la palabra [position] (la siguiente por leer); la última si ya terminó. */
    fun lineOf(position: Int): Int {
        if (lines.isEmpty()) return 0
        val p = position.coerceIn(0, script.words.size)
        val idx = lines.indexOfFirst { p < it.end }
        return if (idx < 0) lines.lastIndex else idx
    }
}

/** De dónde salen los guiones (en la app, el servidor por HTTP: `HttpScriptSource` en :client). */
interface ScriptSource {
    /** Lista de guiones disponibles. Lanza una excepción con un mensaje legible si falla. */
    suspend fun list(): List<ScriptSummary>

    /** Guion completo. Lanza una excepción con un mensaje legible si falla o no existe. */
    suspend fun load(id: String): Script
}
