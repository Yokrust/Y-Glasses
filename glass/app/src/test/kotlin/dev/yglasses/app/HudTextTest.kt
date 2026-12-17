package dev.yglasses.app

import dev.yglasses.app.hud.HudText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HudTextTest {
    @Test fun `corta en lineas de 34 por palabras`() {
        val lines = HudText.wrap("Una taza de café sobre una mesa de madera, junto a un portátil abierto.")
        assertEquals(listOf("Una taza de café sobre una mesa de", "madera, junto a un portátil", "abierto."), lines)
        assertTrue(lines.all { it.length <= 34 })
    }

    @Test fun `si sobra termina en elipsis`() {
        val lines = HudText.wrap("palabra ".repeat(40))
        assertEquals(3, lines.size)
        assertTrue(lines.last().endsWith("…"))
        assertTrue(lines.all { it.length <= 34 })
    }

    @Test fun `texto vacio no da lineas`() = assertEquals(emptyList<String>(), HudText.wrap("   "))

    @Test fun `palabras larguisimas se parten`() {
        val lines = HudText.wrap("x".repeat(80))
        assertTrue(lines.all { it.length <= 34 })
    }

    @Test fun `tail deja lo mas reciente`() {
        val long = (1..60).joinToString(" ") { "p$it" }
        val tail = HudText.tail(long, maxChars = 30)
        assertTrue(tail.startsWith("…"))
        assertTrue(tail.endsWith("p60"))
        assertTrue(tail.length <= 30)
        assertEquals("corto", HudText.tail("  corto "))
    }

    @Test fun latencia() {
        assertEquals("820 ms", HudText.latency(820))
        assertEquals("1,4 s", HudText.latency(1420))
    }
}
