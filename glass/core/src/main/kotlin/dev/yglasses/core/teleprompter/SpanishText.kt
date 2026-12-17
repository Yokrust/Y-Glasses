package dev.yglasses.core.teleprompter

import java.text.Normalizer

/**
 * Normalización de texto en español para comparar el guion con lo que transcribe Whisper.
 *
 * - [tokens]: minúsculas, sin tildes ni signos, números en letra ("25" → "veinticinco") y
 *   "un/una/uno" unificados. Así "Válvula," y "valvula" son la misma palabra, y "25" y
 *   "veinticinco" también.
 * - [phonetic]: clave aproximada de pronunciación (b/v, ll/y, h muda, c/z/s, qu/k, g/j…), para
 *   que los errores típicos de Whisper ("baba" por "vava", "aser" por "hacer") sigan casando.
 * - [similarity]: parecido entre 0 y 1 de dos claves (distancia de edición normalizada).
 */
object SpanishText {

    /** Palabras normalizadas de [text]. Un número puede dar varias ("125" → "ciento veinticinco"). */
    fun tokens(text: String): List<String> {
        val plain = stripAccents(text.lowercase())
        val out = ArrayList<String>()
        for (raw in SPLIT.split(plain)) {
            if (raw.isEmpty()) continue
            // "25nm" → "25 nm"; "y-glasses" ya viene partido por el guion.
            for (part in DIGIT_EDGE.split(raw)) {
                if (part.isEmpty()) continue
                if (part[0].isDigit()) {
                    val n = part.trimStart('0').ifEmpty { "0" }
                    if (n.length <= 9) out += numberWords(n.toLong()) else out += part
                } else {
                    out += UNIFY[part] ?: part
                }
            }
        }
        return out
    }

    /** Clave fonética de una palabra ya normalizada con [tokens]. */
    fun phonetic(word: String): String {
        var w = word
        for ((from, to) in PHONETIC_RULES) w = w.replace(from, to)
        // Letras dobles ("rr", "cc", "ee") → una.
        val sb = StringBuilder(w.length)
        for (c in w) if (sb.isEmpty() || sb.last() != c) sb.append(c)
        return sb.toString()
    }

    /** 1 = iguales; 0 = nada en común. Distancia de Levenshtein normalizada por la longitud mayor. */
    fun similarity(a: String, b: String): Double {
        if (a == b) return 1.0
        if (a.isEmpty() || b.isEmpty()) return 0.0
        val max = maxOf(a.length, b.length)
        return 1.0 - levenshtein(a, b).toDouble() / max
    }

    /** Palabras muy frecuentes: casar con ellas aporta poca evidencia de posición. */
    fun isStopWord(token: String): Boolean = token in STOP_WORDS

    /** Número entero (0 ≤ n < 10⁹) en palabras, tal como se leería en voz alta. */
    fun numberWords(n: Long): List<String> {
        require(n in 0 until 1_000_000_000) { "fuera de rango: $n" }
        if (n == 0L) return listOf("cero")
        val out = ArrayList<String>()
        val millions = n / 1_000_000
        val thousands = (n / 1000) % 1000
        val rest = n % 1000
        if (millions > 0) {
            if (millions == 1L) out += listOf("uno", "millon") else { out += below1000(millions); out += "millones" }
        }
        if (thousands > 0) {
            if (thousands != 1L) out += below1000(thousands)
            out += "mil"
        }
        if (rest > 0) out += below1000(rest)
        return out
    }

    private fun below1000(n: Long): List<String> {
        val out = ArrayList<String>()
        val h = (n / 100).toInt()
        val r = (n % 100).toInt()
        if (h > 0) out += if (h == 1 && r == 0) "cien" else HUNDREDS[h]
        if (r > 0) {
            when {
                r < 30 -> out += UNITS[r]
                else -> {
                    out += TENS[r / 10]
                    if (r % 10 != 0) { out += "y"; out += UNITS[r % 10] }
                }
            }
        }
        return out
    }

    private fun stripAccents(s: String): String =
        COMBINING.replace(Normalizer.normalize(s, Normalizer.Form.NFD), "")

    private fun levenshtein(a: String, b: String): Int {
        var prev = IntArray(b.length + 1) { it }
        var cur = IntArray(b.length + 1)
        for (i in 1..a.length) {
            cur[0] = i
            for (j in 1..b.length) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                cur[j] = minOf(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + cost)
            }
            val t = prev; prev = cur; cur = t
        }
        return prev[b.length]
    }

    private val COMBINING = Regex("\\p{Mn}+")
    private val SPLIT = Regex("[^a-z0-9]+")
    private val DIGIT_EDGE = Regex("(?<=\\d)(?=[a-z])|(?<=[a-z])(?=\\d)")

    private val UNIFY = mapOf("un" to "uno", "una" to "uno")

    private val UNITS = listOf(
        "cero", "uno", "dos", "tres", "cuatro", "cinco", "seis", "siete", "ocho", "nueve",
        "diez", "once", "doce", "trece", "catorce", "quince", "dieciseis", "diecisiete", "dieciocho", "diecinueve",
        "veinte", "veintiuno", "veintidos", "veintitres", "veinticuatro", "veinticinco", "veintiseis",
        "veintisiete", "veintiocho", "veintinueve",
    )
    private val TENS = listOf("", "", "", "treinta", "cuarenta", "cincuenta", "sesenta", "setenta", "ochenta", "noventa")
    private val HUNDREDS = listOf(
        "", "ciento", "doscientos", "trescientos", "cuatrocientos", "quinientos",
        "seiscientos", "setecientos", "ochocientos", "novecientos",
    )

    /** Reglas en orden: primero los dígrafos, luego las letras sueltas. */
    private val PHONETIC_RULES = listOf(
        // Marcadores en mayúscula para que una regla no deshaga otra: "guerra" ≠ "jerra".
        "ch" to "X", "ll" to "y", "qu" to "k", "gue" to "Ge", "gui" to "Gi",
        "ce" to "se", "ci" to "si", "ge" to "je", "gi" to "ji",
        "h" to "", "v" to "b", "z" to "s", "c" to "k", "w" to "u", "x" to "ks", "X" to "ch", "G" to "g",
    )

    private val STOP_WORDS = setOf(
        "a", "al", "con", "de", "del", "e", "el", "en", "es", "la", "las", "le", "lo", "los", "mi", "me",
        "no", "o", "para", "por", "que", "se", "si", "su", "sus", "te", "tu", "uno", "unos", "unas", "y", "ya",
    )
}
