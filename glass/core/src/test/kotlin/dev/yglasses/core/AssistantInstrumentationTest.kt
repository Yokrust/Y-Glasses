package dev.yglasses.core

import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Log por pregunta (C1), `hello` (C14), `reset` (C16) y cámara bajo demanda (C17). */
class AssistantInstrumentationTest {
    private var now = 1_000L
    private val link = FakeLink()
    private val speaker = FakeSpeaker()
    private val lines = mutableListOf<String>()
    private val ready = ServerEvent.Ready("s1", "mock", "mock", vision = true, maxLines = 3, charsPerLine = 34)

    private fun TestScope.controller(
        frames: FrameSource = FakeFrames(),
        audio: AudioSource = FakeAudio(),
        onDemand: Boolean = false,
        hello: (suspend () -> ClientMessage.Hello?)? = null,
        endpointer: ((Int) -> SpeechEndpointer)? = { SpeechEndpointer(it) },
    ) = AssistantController(
        link, frames, audio, speaker, backgroundScope,
        clock = { now }, endpointer = endpointer, log = { lines += it }, cameraOnDemand = onDemand, hello = hello,
    ).also {
        it.start("ws://test/ws")
        runCurrent()
    }

    private fun TestScope.connect(r: ServerEvent.Ready = ready) {
        link.connection.value = ConnectionState.Connected(r)
        runCurrent()
    }

    private fun TestScope.emit(event: ServerEvent) {
        link.events.tryEmit(event)
        runCurrent()
    }

    private fun line(prefix: String) = lines.single { it.startsWith(prefix) }

    @Test
    fun `una pregunta por voz deja inicio, detector, envio y respuesta`() = runTest {
        val c = controller()
        connect()
        lines.clear()

        c.toggleListening()
        runCurrent()
        now += 1_500
        c.toggleListening() // segundo tap
        runCurrent()
        now += 300
        emit(ServerEvent.Transcript("¿qué es?"))
        now += 200
        emit(ServerEvent.AnswerDelta("Una "))
        emit(ServerEvent.AnswerDelta("cebra."))
        now += 400
        emit(ServerEvent.Answer("Una cebra.", listOf("Una cebra."), usedImage = true, timings = emptyMap()))

        assertEquals(4, lines.size, lines.joinToString("\n")) // pocas líneas: ninguna por trozo de audio
        assertEquals("pregunta n=1 inicio modo=voz", lines[0])
        assertTrue(lines[1].startsWith("pregunta n=1 detector fin=tap ms=300 "), lines[1]) // 3 trozos de 100 ms
        assertEquals(
            "pregunta n=1 enviada modo=voz escucha_ms=1500 audio_ms=300 foto_b=5 foto_espera_ms=0 foto_ms=0 camara=abierta t_ms=1500",
            lines[2],
        )
        assertEquals(
            "pregunta n=1 respuesta transcript_ms=300 primer_delta_ms=500 respuesta_ms=900 total_ms=2400 imagen=si lineas=1 t_ms=2400",
            lines[3],
        )
        assertEquals(900L, c.state.value.latencyMs) // la misma latencia que pinta el HUD
    }

    @Test
    fun `pregunta por texto, error y cancelacion`() = runTest {
        val c = controller(frames = FakeFrames(jpeg = null))
        connect()
        lines.clear()

        c.ask("hola")
        runCurrent()
        assertEquals("pregunta n=1 inicio modo=texto", lines[0])
        assertTrue(lines[1].startsWith("pregunta n=1 enviada modo=texto foto_b=0 "), lines[1])
        now += 700
        emit(ServerEvent.Error("vlm_failed", "el modelo falló"))
        assertEquals("pregunta n=1 error codigo=vlm_failed desde_envio_ms=700 t_ms=700", lines[2])

        c.toggleListening()
        runCurrent()
        now += 100
        c.cancel()
        assertEquals("pregunta n=2 inicio modo=voz", lines[3])
        assertTrue(lines[4].startsWith("pregunta n=2 detector fin=tap "), lines[4])
        assertEquals("pregunta n=2 cancelada fase=listening t_ms=100", lines[5])
    }

    @Test
    fun `el detector explica por que se rinde`() = runTest {
        val quiet = object : AudioSource {
            override val sampleRate = 16_000
            override fun record() = kotlinx.coroutines.flow.flow {
                repeat(100) { emit(noise()) }
                kotlinx.coroutines.awaitCancellation()
            }
        }
        val c = controller(audio = quiet)
        connect()
        lines.clear()
        c.toggleListening()
        runCurrent()
        assertEquals(Phase.IDLE, c.state.value.phase)
        assertTrue(line("pregunta n=1 detector").startsWith("pregunta n=1 detector fin=sin_voz ms=6000 ruido_db="), lines.toString())
        assertTrue(lines.last().startsWith("pregunta n=1 descartada motivo=sin_voz"), lines.last())
    }

    @Test
    fun `hello una vez por sesion aunque el servidor conteste con otro ready`() = runTest {
        var asked = 0
        controller(hello = { asked++; ClientMessage.Hello("glass-ee2/0.1.0", 3, 36) })
        connect()
        // El servidor contesta a hello con un ready nuevo (mismo id de sesión, HUD actualizado).
        connect(ready.copy(charsPerLine = 36))
        assertEquals(1, asked)
        assertEquals(listOf<Any>(ClientMessage.Hello("glass-ee2/0.1.0", 3, 36)), link.sent)
        assertTrue("hello enviado client=glass-ee2/0.1.0 hud=3x36" in lines, lines.toString())
        assertTrue(lines.any { it.startsWith("conectado sesion=s1 ") && it.endsWith("hud=3x36") }, lines.toString())
        // Una sesión nueva (reconexión) vuelve a enviarlo.
        link.connection.value = ConnectionState.Connecting
        runCurrent()
        connect(ready.copy(session = "s2"))
        assertEquals(2, asked)
    }

    @Test
    fun `sin medidas del HUD no se envia hello`() = runTest {
        controller(hello = { null })
        connect()
        assertTrue(link.sent.isEmpty())
    }

    @Test
    fun `reset borra la memoria del servidor`() = runTest {
        val c = controller()
        assertFalse(c.resetMemory()) // sin conexión
        connect()
        assertTrue(c.resetMemory())
        assertEquals(listOf<Any>(ClientMessage.Reset), link.sent)
    }

    @Test
    fun `camara bajo demanda se abre al preguntar y se cierra tras la foto`() = runTest {
        val frames = FakeFrames()
        val c = controller(frames = frames, onDemand = true)
        assertFalse(frames.opened) // no se abre al arrancar
        connect()

        c.toggleListening()
        runCurrent()
        assertTrue(frames.opened) // se abre mientras el usuario habla
        c.toggleListening()
        runCurrent()
        assertFalse(frames.opened) // cerrada tras la foto
        assertTrue("frame:5" in link.sent)
        assertTrue(lines.any { "camara=bajo_demanda" in it })

        c.ask("hola")
        runCurrent()
        assertFalse(frames.opened)
        assertEquals(2, link.sent.count { it == "frame:5" })

        // Cancelar mientras escucha también la cierra.
        c.toggleListening()
        runCurrent()
        assertTrue(frames.opened)
        c.cancel()
        assertFalse(frames.opened)
    }

    @Test
    fun `camara bajo demanda - la pregunta anterior no cierra la de la siguiente`() = runTest {
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        var opens = 0
        val frames = object : FrameSource {
            var opened = false
            override suspend fun open() { opened = true; opens++ }
            override suspend fun capture(): ByteArray { gate.await(); return byteArrayOf(1, 2) }
            override fun close() { opened = false }
        }
        val c = controller(frames = frames, onDemand = true)
        connect()
        c.ask("primera")
        runCurrent() // la primera espera a la foto
        c.toggleListening() // y entretanto empieza otra pregunta
        runCurrent()
        gate.complete(Unit) // la primera termina y cierra… solo su cámara
        runCurrent()
        assertTrue(frames.opened, "la escucha en curso sigue teniendo cámara")
        c.toggleListening()
        runCurrent()
        assertFalse(frames.opened)
        assertEquals(2, opens)
    }

    @Test
    fun `por defecto la camara queda abierta`() = runTest {
        val frames = FakeFrames()
        val c = controller(frames = frames)
        connect()
        assertTrue(frames.opened)
        c.ask("hola")
        runCurrent()
        assertTrue(frames.opened)
    }
}
