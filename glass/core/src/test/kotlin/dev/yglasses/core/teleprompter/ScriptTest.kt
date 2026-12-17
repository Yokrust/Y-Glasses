package dev.yglasses.core.teleprompter

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ScriptTest {

    private val script = Script(
        "s", "Prueba",
        listOf(
            ScriptParagraph("Inicio", heading = true),
            ScriptParagraph("Hola a todos. Hoy hablamos de gafas: son ligeras."),
            ScriptParagraph("Segundo párrafo   con espacios."),
        ),
    )

    @Test
    fun `palabras numeradas como en el servidor`() {
        assertEquals(
            listOf("Inicio", "Hola", "a", "todos.", "Hoy", "hablamos", "de", "gafas:", "son", "ligeras.",
                "Segundo", "párrafo", "con", "espacios."),
            script.words.map { it.text },
        )
        assertTrue(script.words[0].heading)
        assertEquals(2, script.words.last().paragraph)
    }

    @Test
    fun `frases`() {
        // Inicio | Hola a todos. | Hoy hablamos de gafas: | son ligeras. | Segundo…
        assertEquals(listOf(0, 1, 4, 8, 10), script.sentenceStarts)
        assertEquals(4, script.nextSentence(1))
        assertEquals(4, script.nextSentence(2))
        assertEquals(14, script.nextSentence(12))
        assertEquals(4, script.previousSentence(7))  // bien dentro de la frase → a su principio
        assertEquals(1, script.previousSentence(5))  // recién empezada → a la anterior
        assertEquals(0, script.previousSentence(0))
    }

    @Test
    fun `lineas por parrafo y por anchura`() {
        val layout = ScriptLayout(script, charsPerLine = 16)
        assertEquals(
            listOf("Inicio", "Hola a todos.", "Hoy hablamos de", "gafas: son", "ligeras.", "Segundo párrafo", "con espacios."),
            layout.lines.map { it.text },
        )
        assertTrue(layout.lines[0].heading)
        assertEquals(1, layout.lineOf(1))
        assertEquals(2, layout.lineOf(4))
        assertEquals(3, layout.lineOf(7))
        assertEquals(layout.lines.lastIndex, layout.lineOf(script.words.size))
        // Palabra más larga que la línea: va sola.
        val long = ScriptLayout(Script("l", "L", listOf(ScriptParagraph("a supercalifragilístico b"))), 8)
        assertEquals(listOf("a", "supercalifragilístico", "b"), long.lines.map { it.text })
    }
}
