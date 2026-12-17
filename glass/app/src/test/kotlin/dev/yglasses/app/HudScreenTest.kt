package dev.yglasses.app

import dev.yglasses.app.hud.AnswerCard
import dev.yglasses.app.hud.BodyStyle
import dev.yglasses.app.hud.HudScreen
import dev.yglasses.app.hud.Notice
import dev.yglasses.app.hud.StatusStyle
import dev.yglasses.app.hud.TopStyle
import dev.yglasses.core.HudState
import dev.yglasses.core.Phase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneOffset

class HudScreenTest {
    private fun render(s: HudState, cards: List<AnswerCard> = emptyList(), cursor: Int? = null, notice: Notice? = null) =
        HudScreen.render(s, cards, cursor, notice, ZoneOffset.UTC)

    @Test fun `escuchando enciende el indicador de grabacion`() {
        val r = render(HudState(phase = Phase.LISTENING))
        assertTrue(r.recording)
        assertEquals(BodyStyle.HINT, r.bodyStyle)
    }

    @Test fun `la parcial va en gris y no cambia de escena al crecer`() {
        val a = render(HudState(phase = Phase.THINKING, partialAnswer = "Una"))
        val b = render(HudState(phase = Phase.THINKING, partialAnswer = "Una taza"))
        assertEquals(BodyStyle.PARTIAL, b.bodyStyle)
        assertEquals(a.sceneKey, b.sceneKey)
        assertEquals(BodyStyle.HINT, render(HudState(phase = Phase.THINKING)).bodyStyle)
    }

    @Test fun `respuesta con imagen y latencia`() {
        val r = render(
            HudState(
                phase = Phase.ANSWER, transcript = "¿qué es?", answerLines = listOf("a", "b"),
                usedImage = true, latencyMs = 820,
            ),
        )
        assertEquals("a\nb", r.body)
        assertEquals(BodyStyle.ANSWER, r.bodyStyle)
        assertEquals("¿qué es?", r.top)
        assertEquals("imagen · 820 ms", r.meta)
    }

    @Test fun `error en rojo`() {
        val r = render(HudState(phase = Phase.ERROR, error = "fallo"))
        assertEquals(BodyStyle.ERROR, r.bodyStyle)
        assertEquals(StatusStyle.ERROR, r.statusStyle)
        assertEquals("fallo", r.body)
    }

    @Test fun `sin conexion en gris`() {
        val r = render(HudState(phase = Phase.OFFLINE, status = "reconectando en 4 s"))
        assertEquals(StatusStyle.DIM, r.statusStyle)
        assertEquals("reconectando en 4 s", r.status)
        assertNull(r.top)
    }

    @Test fun `tarjeta del historial`() {
        val card = AnswerCard("antes", listOf("vieja"), usedImage = false, latencyMs = 1500, timeMillis = 0)
        val r = render(HudState(phase = Phase.IDLE), listOf(card), cursor = 0)
        assertEquals("vieja", r.body)
        assertEquals(StatusStyle.HISTORY, r.statusStyle)
        assertEquals("1,5 s · 1/1", r.meta)
        assertTrue(r.status.contains("00:00"))
    }

    @Test fun `el aviso ocupa la linea superior`() {
        val r = render(HudState(phase = Phase.IDLE, transcript = "t"), notice = Notice("servidor: ws://x", Notice.Kind.INFO))
        assertEquals("servidor: ws://x", r.top)
        assertEquals(TopStyle.NOTICE_INFO, r.topStyle)
    }
}
