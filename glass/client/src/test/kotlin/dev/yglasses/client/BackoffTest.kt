package dev.yglasses.client

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class BackoffTest {

    @Test
    fun `sin jitter crece exponencialmente hasta el maximo`() {
        val b = Backoff(initialMs = 500, maxMs = 10_000, jitter = 0.0)
        assertEquals(listOf(500L, 1000, 2000, 4000, 8000, 10_000, 10_000), (1..7).map(b::delayFor))
    }

    @Test
    fun `con jitter se queda dentro del margen y nunca pasa del maximo`() {
        val b = Backoff(initialMs = 500, maxMs = 10_000, jitter = 0.2, random = Random(42))
        repeat(1000) {
            val first = b.delayFor(1)
            assertTrue(first in 400..600, "primer intento: $first")
            val late = b.delayFor(20)
            assertTrue(late in 8_000..10_000, "intento tardío: $late")
        }
    }
}
