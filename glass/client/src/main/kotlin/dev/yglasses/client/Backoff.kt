package dev.yglasses.client

import kotlin.math.pow
import kotlin.random.Random

/**
 * Política de reintentos: backoff exponencial con jitter.
 *
 * El intento `n` (desde 1) espera `initialMs · multiplier^(n-1)`, limitado a [maxMs], y luego se
 * desplaza al azar ±[jitter] (fracción) para que varias gafas no reconecten a la vez.
 * El resultado nunca supera [maxMs].
 *
 * Con los valores por defecto: ~0,5 s, ~1 s, ~2 s, ~4 s, ~8 s, ~10 s, ~10 s…
 */
data class Backoff(
    val initialMs: Long = 500,
    val maxMs: Long = 10_000,
    val multiplier: Double = 2.0,
    /** Fracción de variación aleatoria, entre 0 (sin jitter) y 1. */
    val jitter: Double = 0.2,
    val random: Random = Random.Default,
) {
    init {
        require(initialMs >= 0) { "initialMs debe ser >= 0" }
        require(maxMs >= initialMs) { "maxMs debe ser >= initialMs" }
        require(multiplier >= 1.0) { "multiplier debe ser >= 1" }
        require(jitter in 0.0..1.0) { "jitter debe estar entre 0 y 1" }
    }

    /** Espera, en ms, antes del intento [attempt] (1 = primer reintento). */
    fun delayFor(attempt: Int): Long {
        val n = attempt.coerceAtLeast(1) - 1
        val base = (initialMs * multiplier.pow(n)).coerceAtMost(maxMs.toDouble())
        val factor = if (jitter == 0.0) 1.0 else 1.0 + jitter * (random.nextDouble() * 2 - 1)
        return (base * factor).toLong().coerceIn(0, maxMs)
    }
}
