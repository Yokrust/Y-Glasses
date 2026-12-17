package dev.yglasses.core.teleprompter

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Seguimiento con transcripciones escritas a mano que imitan a Whisper: ventanas que se solapan,
 * palabras mal oídas, saltadas, repetidas, números en cifra y frases que no son del guion.
 */
class ReadingTrackerTest {

    private val script = Script(
        "filtro", "Cambio de filtro",
        listOf(
            ScriptParagraph("Preparación", heading = true),
            ScriptParagraph("1. Detén la máquina y espera a que se pare la bomba por completo."),
            ScriptParagraph("2. Pon el interruptor general en apagado y coloca tu candado de bloqueo."),
            ScriptParagraph("3. Abre la válvula de purga y comprueba en el manómetro que la presión ha bajado a cero."),
            ScriptParagraph("Desmontaje", heading = true),
            ScriptParagraph("4. Afloja la tapa de la carcasa girando hacia la izquierda, despacio, para que salga el aire."),
            ScriptParagraph("5. Saca el cartucho usado y déjalo escurrir dentro de la bandeja."),
            ScriptParagraph("6. Revisa la junta tórica de la tapa. Si está agrietada, cámbiala también."),
            ScriptParagraph("7. Aprieta la tapa con la llave dinamométrica a 25 newton metro."),
            ScriptParagraph("8. Cierra la válvula de purga, retira tu candado y conecta el interruptor general."),
        ),
    )

    private val words = script.words.map { it.text }

    /** Índice de la palabra que termina la primera aparición de [phrase] (+1 = palabras leídas). */
    private fun after(phrase: String): Int {
        val target = phrase.split(" ")
        for (i in 0..words.size - target.size) {
            if (target.indices.all { SpanishText.tokens(words[i + it]) == SpanishText.tokens(target[it]) }) {
                return i + target.size
            }
        }
        error("no está en el guion: $phrase")
    }

    /**
     * Simula los parciales del servidor: lo dicho se va revelando de [step] en [step] palabras y
     * cada parcial contiene solo las últimas [window]. Devuelve la posición tras cada parcial.
     */
    private fun feed(tracker: ReadingTracker, spoken: String, window: Int = 10, step: Int = 3): List<Int> {
        val said = spoken.split(" ").filter { it.isNotBlank() }
        val out = ArrayList<Int>()
        var end = step
        while (true) {
            val e = minOf(end, said.size)
            tracker.update(said.subList(maxOf(0, e - window), e).joinToString(" "))
            out += tracker.position
            if (e == said.size) break
            end += step
        }
        return out
    }

    private fun assertMonotonic(positions: List<Int>) =
        assertTrue(positions.zipWithNext().all { (a, b) -> b >= a }, "retrocedió: $positions")

    @Test
    fun `lectura limpia avanza hasta el final sin retroceder`() {
        val t = ReadingTracker(script)
        val spoken = script.paragraphs.filterNot { it.heading }.joinToString(" ") { it.text }
        val positions = feed(t, spoken)
        assertMonotonic(positions)
        assertTrue(t.position >= words.size - 1, "final ${t.position} de ${words.size}")
        assertTrue(positions.first() in 1..4)
    }

    @Test
    fun `errores de Whisper, numeros en cifra y palabras saltadas`() {
        val t = ReadingTracker(script)
        // "bálbula", "manometro", "0" por "cero", "tapa" partida, sin artículos, "Nm"…
        val spoken = "uno deten la maquina espera que se pare la bomba por completo " +
            "dos pon el interruptor jeneral en apagado y coloca tu cantado de bloqueo " +
            "tres abre la bálbula de purga y comprueba en el manometro que la presion a bajado a 0 " +
            "4 afloja la ta pa de la carcasa girando hacia izquierda despacio para que salga el aire"
        val positions = feed(t, spoken)
        assertMonotonic(positions)
        assertEquals(after("salga el aire."), t.position)
    }

    @Test
    fun `repetir una frase no hace retroceder`() {
        val t = ReadingTracker(script)
        feed(t, "uno detén la máquina y espera a que se pare la bomba por completo")
        val p1 = t.position
        assertEquals(after("por completo."), p1)
        // Se traba y repite el principio del paso 1, y luego sigue con el 2.
        val positions = feed(t, "detén la máquina detén la máquina y espera dos pon el interruptor general en apagado")
        assertMonotonic(listOf(p1) + positions)
        assertEquals(after("general en apagado"), t.position)
    }

    @Test
    fun `ruido y alucinaciones no mueven la posicion`() {
        val t = ReadingTracker(script)
        feed(t, "uno detén la máquina y espera a que se pare la bomba por completo dos pon el interruptor")
        val p = t.position
        for (noise in listOf(
            "Subtítulos realizados por la comunidad de Amara.org",
            "Gracias por ver el vídeo.",
            "eh vale a ver un momento",
            "la la de la que",
            "",
        )) {
            val u = t.update(noise)
            assertEquals(p, u.position, "se movió con: $noise")
        }
    }

    @Test
    fun `una frase suelta que existe mas atras no hace retroceder`() {
        val t = ReadingTracker(script)
        t.jumpTo(after("salga el aire."))
        repeat(4) { t.update("bueno") } // agota el enfriamiento del salto manual
        val p = t.position
        // "la válvula de purga" y "el interruptor general" están en el paso 3 y en el 8.
        t.update("abre la válvula de purga")
        t.update("pon el interruptor general")
        assertEquals(p, t.position)
    }

    @Test
    fun `una frase repetida en el guion elige la aparicion cercana`() {
        val t = ReadingTracker(script)
        t.jumpTo(after("25 newton metro."))
        repeat(4) { t.update("vale") }
        feed(t, "ocho cierra la válvula de purga retira tu candado y conecta el interruptor general")
        assertEquals(words.size, t.position)
    }

    @Test
    fun `se resincroniza si el lector se salta un parrafo`() {
        val t = ReadingTracker(script)
        feed(t, "uno detén la máquina y espera a que se pare la bomba por completo")
        // Se salta los pasos 2 a 5 y sigue leyendo en el 6.
        val positions = feed(t, "seis revisa la junta tórica de la tapa si está agrietada cámbiala también")
        assertEquals(after("cámbiala también."), t.position)
        // Necesita como mucho dos parciales con la frase nueva para saltar.
        val jumpAt = positions.indexOfFirst { it > after("por completo.") }
        assertTrue(jumpAt in 0..2, "saltó en el parcial $jumpAt: $positions")
    }

    @Test
    fun `vuelve atras si el lector relee un parrafo anterior`() {
        val t = ReadingTracker(script)
        t.jumpTo(after("dentro de la bandeja."))
        repeat(4) { t.update("vale") }
        feed(t, "tres abre la válvula de purga y comprueba en el manómetro que la presión ha bajado a cero")
        assertEquals(after("bajado a cero."), t.position)
    }

    @Test
    fun `un salto aislado sin confirmar no mueve`() {
        val t = ReadingTracker(script)
        feed(t, "uno detén la máquina y espera a que se pare la bomba")
        val p = t.position
        val u = t.update("revisa la junta tórica de la tapa")
        assertEquals(ReadingTracker.Kind.PENDING_JUMP, u.kind)
        assertEquals(p, t.position)
        // El siguiente parcial vuelve a casar donde estaba: el salto se descarta.
        t.update("que se pare la bomba por completo")
        t.update("la junta tórica")
        assertEquals(after("por completo."), t.position)
    }

    @Test
    fun `salto manual y enfriamiento`() {
        val t = ReadingTracker(script)
        t.jumpTo(after("salga el aire."))
        // Justo después de mover a mano, la ventana aún trae palabras de antes: no salta lejos.
        t.update("abre la válvula de purga y comprueba en el manómetro que la presión")
        assertEquals(after("salga el aire."), t.position)
        t.jumpTo(-5)
        assertEquals(0, t.position)
        t.jumpTo(10_000)
        assertTrue(t.finished)
    }

    @Test
    fun `los encabezados se pueden leer o saltar`() {
        val a = ReadingTracker(script)
        feed(a, "preparación uno detén la máquina y espera")
        val b = ReadingTracker(script)
        feed(b, "uno detén la máquina y espera")
        assertEquals(after("y espera"), a.position)
        assertEquals(after("y espera"), b.position)
    }
}
