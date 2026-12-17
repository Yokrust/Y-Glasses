package dev.yglasses.app

import dev.yglasses.app.hud.CardHistory
import dev.yglasses.app.hud.CardNav
import dev.yglasses.core.HudState
import dev.yglasses.core.Phase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CardsTest {
    private fun answer(vararg lines: String) = HudState(phase = Phase.ANSWER, answerLines = lines.toList())

    @Test fun `guarda una tarjeta por respuesta nueva`() {
        val h = CardHistory()
        assertFalse(h.observe(HudState(phase = Phase.THINKING, partialAnswer = "ho"), 0))
        assertTrue(h.observe(answer("hola"), 1))
        assertFalse(h.observe(answer("hola"), 2)) // mismo estado repetido
        assertFalse(h.observe(HudState(phase = Phase.LISTENING), 3))
        assertTrue(h.observe(answer("hola"), 4)) // misma respuesta, pregunta nueva
        assertEquals(2, h.cards.size)
    }

    @Test fun `limita el historial`() {
        val h = CardHistory(maxCards = 2)
        repeat(3) { i -> h.observe(answer("r$i"), i.toLong()) }
        assertEquals(listOf("r1", "r2"), h.cards.map { it.lines.first() })
    }

    @Test fun `atras salta la tarjeta que ya se ve en directo`() {
        assertEquals(1, CardNav.back(null, 3, liveShowsNewest = true))
        assertEquals(2, CardNav.back(null, 3, liveShowsNewest = false))
        assertNull(CardNav.back(null, 1, liveShowsNewest = true)) // no hay anteriores
        assertEquals(0, CardNav.back(0, 3, liveShowsNewest = true)) // tope
    }

    @Test fun `adelante vuelve al directo al final`() {
        assertEquals(1, CardNav.forward(0, 3, liveShowsNewest = true))
        assertNull(CardNav.forward(1, 3, liveShowsNewest = true))
        assertEquals(2, CardNav.forward(1, 3, liveShowsNewest = false))
        assertNull(CardNav.forward(2, 3, liveShowsNewest = false))
        assertNull(CardNav.forward(null, 3, liveShowsNewest = false))
    }
}
