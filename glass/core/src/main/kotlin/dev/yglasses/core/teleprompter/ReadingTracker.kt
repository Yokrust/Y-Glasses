package dev.yglasses.core.teleprompter

import kotlin.math.max

/**
 * Sigue por qué palabra del guion va el lector a partir de transcripciones parciales.
 *
 * Cada parcial del servidor es la transcripción de los últimos segundos de audio (no se
 * acumula), con los errores típicos de Whisper. Para cada una:
 *
 * 1. Se normaliza ([SpanishText]: sin tildes ni signos, números en letra, clave fonética).
 * 2. Se alinea con TODO el guion por alineamiento local (Smith-Waterman) con coincidencia
 *    difusa: una palabra casa si su clave fonética se parece lo bastante; las palabras saltadas
 *    o inventadas cuestan poco (huecos) y las muy frecuentes ("de", "la") apenas puntúan.
 * 3. Cada final de alineamiento posible es un candidato: "el lector acaba de decir esta palabra".
 *    Se puntúa por las palabras que casan y se penalizan las palabras de la transcripción que
 *    quedan detrás (el final de la ventana es lo más reciente).
 * 4. Decisión:
 *    - Candidato **cercano** (de un poco antes a ~25 palabras después de la posición): se avanza
 *      hasta él, pero nunca se retrocede. Repeticiones y ruido no mueven la posición hacia atrás.
 *    - Candidato **lejano** (el lector se ha saltado o ha vuelto a un párrafo): solo con mucha
 *      evidencia (varias palabras con contenido) y claramente mejor que el cercano, y además
 *      confirmado por dos parciales seguidos (o una evidencia muy fuerte). Hacia atrás solo si
 *      el salto es de más de una frase.
 *
 * Clase pura, sin hilos: quien la usa la llama desde un solo hilo.
 */
class ReadingTracker(val script: Script, private val config: Config = Config()) {

    /** Parámetros del alineamiento. Las puntuaciones están en "palabras con contenido" ≈ 2 puntos. */
    data class Config(
        /** Parecido fonético mínimo para que dos palabras casen. */
        val matchThreshold: Double = 0.7,
        /** Puntos de una palabra con contenido que casa exacta (las difusas, entre la mitad y esto). */
        val contentMatch: Double = 2.0,
        /** Puntos de una palabra frecuente que casa ("de", "la"…). */
        val stopMatch: Double = 0.5,
        val mismatch: Double = -1.0,
        val gap: Double = -0.7,
        /** Penalización por cada palabra transcrita después del final del alineamiento. */
        val tailPenalty: Double = 0.6,
        /** Solo se miran las últimas palabras de cada parcial. */
        val maxTranscriptTokens: Int = 24,
        /** Ventana "cercana" en palabras normalizadas, alrededor de la posición actual. */
        val nearBack: Int = 4,
        val nearAhead: Int = 30,
        /** Mínimo para avanzar con un candidato cercano (≈ dos palabras con contenido). */
        val nearMinScore: Double = 3.0,
        val nearMinContent: Int = 1,
        /** Mínimo para considerar un salto lejano (≈ cuatro o cinco palabras con contenido). */
        val farMinScore: Double = 8.0,
        val farMinContent: Int = 4,
        /** Ventaja sobre el mejor candidato cercano para preferir el lejano. */
        val farMargin: Double = 3.0,
        /** Con esta puntuación se salta sin esperar confirmación. */
        val farImmediateScore: Double = 16.0,
        /** Un salto atrás de menos de esto (palabras normalizadas) se ignora: es ruido o repetición. */
        val minBackJump: Int = 15,
        /** Tolerancia para que dos parciales seguidos "confirmen" el mismo salto. */
        val confirmTolerance: Int = 14,
        /** Parciales tras un salto manual en los que no se permiten saltos lejanos. */
        val cooldownUpdates: Int = 3,
    )

    /** Qué hizo [update]. */
    enum class Kind {
        /** Avanzó dentro de la zona cercana. */
        ADVANCE,

        /** Casó cerca de la posición, pero sin ir más allá (repetición, pausa). */
        STAY,

        /** Saltó a otra parte del guion. */
        JUMP,

        /** Hay un posible salto; se espera a que el siguiente parcial lo confirme. */
        PENDING_JUMP,

        /** No casó con nada. */
        NO_MATCH,
    }

    data class Update(
        val position: Int,
        val kind: Kind,
        /** Puntuación del candidato usado (0 si ninguno). */
        val score: Double,
    )

    private val keys: Array<String>
    private val stop: BooleanArray
    private val tokenWord: IntArray
    /** Para cada palabra (y una más al final), su primer token normalizado. */
    private val wordToken: IntArray

    init {
        val k = ArrayList<String>()
        val s = ArrayList<Boolean>()
        val tw = ArrayList<Int>()
        val words = script.words
        val wt = IntArray(words.size + 1)
        words.forEachIndexed { w, word ->
            wt[w] = k.size
            for (t in SpanishText.tokens(word.text)) {
                k += SpanishText.phonetic(t)
                s += SpanishText.isStopWord(t)
                tw += w
            }
        }
        wt[words.size] = k.size
        keys = k.toTypedArray()
        stop = s.toBooleanArray()
        tokenWord = tw.toIntArray()
        wordToken = wt
    }

    /** Palabras del guion ya leídas: 0 = al principio, `script.words.size` = terminado. */
    var position: Int = 0
        private set

    val finished: Boolean get() = position >= script.words.size

    private var pendingJump: Int? = null
    private var cooldown = 0

    /** Mueve la posición a mano (gestos adelante / atrás, o volver a empezar). */
    fun jumpTo(position: Int) {
        this.position = position.coerceIn(0, script.words.size)
        pendingJump = null
        cooldown = config.cooldownUpdates
    }

    /** Procesa una transcripción parcial y devuelve la nueva posición. */
    fun update(partial: String): Update {
        if (cooldown > 0) cooldown--
        val tokens = SpanishText.tokens(partial).takeLast(config.maxTranscriptTokens)
        if (tokens.isEmpty() || keys.isEmpty()) return Update(position, Kind.NO_MATCH, 0.0)
        val candidates = align(tokens.map(SpanishText::phonetic), tokens.map(SpanishText::isStopWord))

        val here = wordToken[position]
        val nearLo = here - config.nearBack - 1
        val nearHi = here + config.nearAhead
        var near: Candidate? = null
        var far: Candidate? = null
        for (c in candidates) {
            if (c.end in nearLo..nearHi) {
                if (c.score >= config.nearMinScore && c.content >= config.nearMinContent && c.better(near)) near = c
            } else if (c.score >= config.farMinScore && c.content >= config.farMinContent && c.better(far)) {
                // Hacia atrás, solo saltos de más de una frase.
                if (c.end >= here || here - c.end >= config.minBackJump) far = c
            }
        }

        if (far != null && cooldown == 0 && (near == null || far.score >= near.score + config.farMargin)) {
            val previous = pendingJump
            val confirmed = previous != null && far.end in (previous - 3)..(previous + config.confirmTolerance)
            if (confirmed || far.score >= config.farImmediateScore) {
                pendingJump = null
                position = tokenWord[far.end] + 1
                return Update(position, Kind.JUMP, far.score)
            }
            pendingJump = far.end
            return Update(position, Kind.PENDING_JUMP, far.score)
        }
        pendingJump = null
        if (near == null) return Update(position, Kind.NO_MATCH, 0.0)
        val target = tokenWord[near.end] + 1
        if (target > position) {
            position = target
            return Update(position, Kind.ADVANCE, near.score)
        }
        return Update(position, Kind.STAY, near.score)
    }

    /** Final de un alineamiento: token [end] del guion, con su puntuación y palabras con contenido. */
    private data class Candidate(val end: Int, val score: Double, val content: Int) {
        fun better(other: Candidate?) = other == null || score > other.score || (score == other.score && end > other.end)
    }

    /**
     * Smith-Waterman de la transcripción (filas) contra el guion (columnas). Devuelve, para cada
     * token del guion donde puede acabar un alineamiento (en una palabra que casa), el mejor.
     */
    private fun align(t: List<String>, tStop: List<Boolean>): List<Candidate> {
        val m = t.size
        val n = keys.size
        var prevH = DoubleArray(n + 1)
        var prevC = IntArray(n + 1)
        var curH = DoubleArray(n + 1)
        var curC = IntArray(n + 1)
        val bestScore = DoubleArray(n) { Double.NEGATIVE_INFINITY }
        val bestContent = IntArray(n)
        for (i in 1..m) {
            curH[0] = 0.0
            curC[0] = 0
            val ti = t[i - 1]
            val tail = (m - i) * config.tailPenalty
            for (j in 1..n) {
                val sim = SpanishText.similarity(ti, keys[j - 1])
                val isMatch = sim >= config.matchThreshold
                val isStop = stop[j - 1] || tStop[i - 1]
                val s = when {
                    !isMatch -> if (isStop) config.mismatch / 2 else config.mismatch
                    isStop -> config.stopMatch
                    else -> config.contentMatch * (0.5 + 0.5 * (sim - config.matchThreshold) / (1 - config.matchThreshold))
                }
                val diag = prevH[j - 1] + s
                val up = prevH[j] + config.gap      // palabra transcrita de más
                val left = curH[j - 1] + config.gap // palabra del guion saltada
                var h = 0.0
                var c = 0
                if (diag > h) { h = diag; c = prevC[j - 1] + if (isMatch && !isStop) 1 else 0 }
                if (up > h) { h = up; c = prevC[j] }
                if (left > h) { h = left; c = curC[j - 1] }
                curH[j] = h
                curC[j] = c
                if (isMatch && h == diag && h > 0) {
                    val score = h - tail
                    if (score > bestScore[j - 1]) {
                        bestScore[j - 1] = score
                        bestContent[j - 1] = c
                    }
                }
            }
            val th = prevH; prevH = curH; curH = th
            val tc = prevC; prevC = curC; curC = tc
        }
        val out = ArrayList<Candidate>()
        for (j in 0 until n) if (bestScore[j] > 0) out += Candidate(j, bestScore[j], bestContent[j])
        return out
    }

    /** Progreso de 0 a 1. */
    val progress: Double get() = if (script.words.isEmpty()) 1.0 else position.toDouble() / max(1, script.words.size)
}
