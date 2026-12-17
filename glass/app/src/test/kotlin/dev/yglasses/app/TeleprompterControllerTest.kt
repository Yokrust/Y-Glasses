package dev.yglasses.app

import dev.yglasses.app.teleprompter.LineRole
import dev.yglasses.app.teleprompter.TeleAction
import dev.yglasses.app.teleprompter.TeleStatus
import dev.yglasses.app.teleprompter.TeleprompterController
import dev.yglasses.app.teleprompter.TeleprompterScreen
import dev.yglasses.app.teleprompter.TeleprompterState
import dev.yglasses.core.AudioSource
import dev.yglasses.core.ClientMessage
import dev.yglasses.core.ConnectionState
import dev.yglasses.core.GlassLink
import dev.yglasses.core.ListenMode
import dev.yglasses.core.ServerEvent
import dev.yglasses.core.teleprompter.Script
import dev.yglasses.core.teleprompter.ScriptParagraph
import dev.yglasses.core.teleprompter.ScriptSource
import dev.yglasses.core.teleprompter.ScriptSummary
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class TeleprompterControllerTest {

    private class FakeLink : GlassLink {
        override val connection = MutableStateFlow<ConnectionState>(ConnectionState.Disconnected)
        override val events = MutableSharedFlow<ServerEvent>(extraBufferCapacity = 64)
        val sent = mutableListOf<ClientMessage>()
        var audioChunks = 0
        var connects = 0
        var closes = 0
        override fun connect(url: String) { connects++ }
        override fun close() { closes++; connection.value = ConnectionState.Disconnected }
        override fun send(message: ClientMessage): Boolean {
            if (connection.value !is ConnectionState.Connected) return false
            sent += message
            return true
        }
        override fun sendFrame(jpeg: ByteArray) = false
        override fun sendAudio(pcm16: ByteArray): Boolean { audioChunks++; return true }
        fun ready() { connection.value = ConnectionState.Connected(ServerEvent.Ready("s", "mock", "mock", false, 3, 34)) }
    }

    /** Micro que entrega un trozo y luego se queda grabando hasta que lo cancelan. */
    private class FakeAudio(var fail: Exception? = null) : AudioSource {
        override val sampleRate = 16_000
        var active = 0
        override fun record(): Flow<ByteArray> = flow {
            fail?.let { throw it }
            active++
            try {
                emit(ByteArray(3200))
                awaitCancellation()
            } finally {
                active--
            }
        }
    }

    private class FakeScripts(val script: Script) : ScriptSource {
        var failList = false
        override suspend fun list(): List<ScriptSummary> {
            if (failList) throw IOException("token no válido")
            return listOf(ScriptSummary("otro", "Otro guion", 50, 0.4), ScriptSummary(script.id, script.title, 30, 0.2))
        }
        override suspend fun load(id: String): Script =
            if (id == script.id) script else throw IOException("no existe ese guion")
    }

    private val script = Script(
        "filtro", "Cambio de filtro",
        listOf(
            ScriptParagraph("Detén la máquina y espera a que se pare la bomba por completo."),
            ScriptParagraph("Pon el interruptor general en apagado y coloca tu candado de bloqueo."),
            ScriptParagraph("Abre la válvula de purga y comprueba en el manómetro que la presión ha bajado a cero."),
        ),
    )

    private class Env(scope: TestScope, script: Script, val audio: FakeAudio = FakeAudio()) {
        val link = FakeLink()
        val scripts = FakeScripts(script)
        val controller = TeleprompterController(
            CoroutineScope(StandardTestDispatcher(scope.testScheduler)), scripts, link, audio, "ws://x/ws",
        )
        val reading get() = controller.state.value as TeleprompterState.Reading
    }

    private fun TestScope.env(audio: FakeAudio = FakeAudio()) = Env(this, script, audio)

    @Test fun `elige de la lista y lee siguiendo los parciales`() = runTest {
        val e = env()
        e.controller.start(null)
        advanceUntilIdle()
        assertEquals(1, e.link.connects)
        val choosing = e.controller.state.value as TeleprompterState.Choosing
        assertEquals(2, choosing.scripts.size)
        e.controller.onAction(TeleAction.BACKWARD) // no baja de 0
        e.controller.onAction(TeleAction.FORWARD)
        e.controller.onAction(TeleAction.FORWARD) // no pasa del último
        assertEquals(1, (e.controller.state.value as TeleprompterState.Choosing).selected)
        e.controller.onAction(TeleAction.TAP)
        advanceUntilIdle()
        // Sin conexión aún: no graba.
        assertFalse(e.reading.listening)
        assertEquals("conectando…", e.reading.connection)

        e.link.ready()
        advanceUntilIdle()
        assertTrue(e.reading.listening)
        assertEquals(1, e.audio.active)
        assertEquals(
            ClientMessage.ListenStart(16_000, partial = true, mode = ListenMode.DICTATION),
            e.link.sent.single(),
        )
        assertTrue(e.link.audioChunks > 0)

        e.link.events.emit(ServerEvent.TranscriptPartial("detén la máquina y espera a que se pare", seq = 1))
        advanceUntilIdle()
        assertEquals(9, e.reading.position) // "…se pare" = 9 palabras leídas
        // Un parcial repetido o viejo (seq ya visto) no cuenta.
        e.link.events.emit(ServerEvent.TranscriptPartial("abre la válvula de purga y comprueba en el manómetro", seq = 1))
        advanceUntilIdle()
        assertEquals(9, e.reading.position)
        e.link.events.emit(ServerEvent.TranscriptPartial("se pare la bomba por completo pon el interruptor", seq = 2))
        advanceUntilIdle()
        assertEquals(16, e.reading.position)
    }

    @Test fun `tap pausa y reanuda la escucha`() = runTest {
        val e = env()
        e.link.ready()
        e.controller.start("filtro")
        advanceUntilIdle()
        assertTrue(e.reading.listening)
        e.controller.onAction(TeleAction.TAP)
        advanceUntilIdle()
        assertTrue(e.reading.paused)
        assertFalse(e.reading.listening)
        assertEquals(0, e.audio.active)
        assertEquals(ClientMessage.Cancel, e.link.sent.last())
        // En pausa, los parciales que lleguen tarde se ignoran.
        e.link.events.emit(ServerEvent.TranscriptPartial("detén la máquina y espera", seq = 3))
        advanceUntilIdle()
        assertEquals(0, e.reading.position)
        e.controller.onAction(TeleAction.TAP)
        advanceUntilIdle()
        assertTrue(e.reading.listening)
        assertTrue(e.link.sent.last() is ClientMessage.ListenStart)
    }

    @Test fun `adelante y atras mueven una frase y reinician la escucha`() = runTest {
        val e = env()
        e.link.ready()
        e.controller.start("filtro")
        advanceUntilIdle()
        e.controller.onAction(TeleAction.FORWARD)
        advanceUntilIdle()
        assertEquals(13, e.reading.position) // "Pon el interruptor…"
        assertEquals(2, e.link.sent.count { it is ClientMessage.ListenStart })
        // Parciales de la escucha anterior (seq > 1) se descartan hasta el seq 1 de la nueva.
        e.link.events.emit(ServerEvent.TranscriptPartial("abre la válvula de purga y comprueba", seq = 7))
        advanceUntilIdle()
        assertEquals(13, e.reading.position)
        e.link.events.emit(ServerEvent.TranscriptPartial("pon el interruptor general en apagado", seq = 1))
        advanceUntilIdle()
        assertEquals(19, e.reading.position)
        e.controller.onAction(TeleAction.BACKWARD) // bien dentro de la frase → a su principio
        advanceUntilIdle()
        assertEquals(13, e.reading.position)
        e.controller.onAction(TeleAction.BACKWARD)
        advanceUntilIdle()
        assertEquals(0, e.reading.position)
    }

    @Test fun `al terminar apaga el micro y tap vuelve a empezar`() = runTest {
        val e = env()
        e.link.ready()
        e.controller.start("filtro")
        advanceUntilIdle()
        e.controller.injectPartial("ha bajado a cero") // pocas palabras: no es suficiente para saltar
        advanceUntilIdle()
        assertEquals(0, e.reading.position)
        repeat(3) { e.controller.onAction(TeleAction.FORWARD) }
        advanceUntilIdle()
        assertTrue(e.reading.finished)
        assertFalse(e.reading.listening)
        assertEquals(0, e.audio.active)
        assertTrue(TeleprompterScreen.render(e.reading).status.startsWith("fin del guion"))
        e.controller.onAction(TeleAction.TAP)
        advanceUntilIdle()
        assertEquals(0, e.reading.position)
        assertTrue(e.reading.listening)
    }

    @Test fun `segundo plano pausa y cierra, primer plano reconecta en pausa`() = runTest {
        val e = env()
        e.link.ready()
        e.controller.start("filtro")
        advanceUntilIdle()
        e.controller.onBackground()
        advanceUntilIdle()
        assertTrue(e.reading.paused)
        assertEquals(0, e.audio.active)
        assertEquals(1, e.link.closes)
        e.controller.onForeground()
        e.link.ready()
        advanceUntilIdle()
        assertEquals(2, e.link.connects)
        assertTrue(e.reading.paused)
        assertFalse(e.reading.listening)
    }

    @Test fun `se corta la conexion y al volver reanuda la escucha`() = runTest {
        val e = env()
        e.link.ready()
        e.controller.start("filtro")
        advanceUntilIdle()
        e.link.connection.value = ConnectionState.Reconnecting(1, 2000, "caída")
        advanceUntilIdle()
        assertFalse(e.reading.listening)
        assertEquals("reconectando en 2 s", e.reading.connection)
        e.link.ready()
        advanceUntilIdle()
        assertTrue(e.reading.listening)
        assertEquals(2, e.link.sent.count { it is ClientMessage.ListenStart })
    }

    @Test fun `errores de carga y de micro`() = runTest {
        val e = env(FakeAudio(fail = SecurityException("sin permiso")))
        e.scripts.failList = true
        e.link.ready()
        e.controller.start(null)
        advanceUntilIdle()
        val failed = e.controller.state.value as TeleprompterState.Failed
        assertTrue(failed.message.contains("token no válido"))
        assertEquals(TeleStatus.ERROR, TeleprompterScreen.render(failed).statusStyle)
        e.scripts.failList = false
        e.controller.onAction(TeleAction.TAP) // reintenta
        advanceUntilIdle()
        assertTrue(e.controller.state.value is TeleprompterState.Choosing)

        e.controller.start("no-existe")
        advanceUntilIdle()
        assertTrue((e.controller.state.value as TeleprompterState.Failed).message.contains("no existe"))

        e.controller.start("filtro")
        advanceUntilIdle()
        assertTrue(e.reading.paused)
        assertEquals("sin permiso de micrófono", e.reading.notice)
        assertTrue(e.controller.onAction(TeleAction.EXIT))
    }

    @Test fun `pantalla de lectura`() = runTest {
        val e = env()
        e.link.ready()
        e.controller.start("filtro")
        advanceUntilIdle()
        e.controller.injectPartial("detén la máquina y espera a que se pare la bomba por completo pon el interruptor")
        advanceUntilIdle()
        val screen = TeleprompterScreen.render(e.reading)
        assertEquals("Cambio de filtro", screen.header)
        assertEquals(TeleprompterScreen.ROWS, screen.lines.size)
        assertEquals(listOf(LineRole.PREVIOUS, LineRole.CURRENT, LineRole.NEXT, LineRole.LATER), screen.lines.map { it.role })
        val current = screen.lines[1]
        assertTrue(current.text, current.text.startsWith("Pon el interruptor"))
        assertEquals("Pon el interruptor".length, current.readChars)
        assertTrue(screen.recording)
        assertEquals(TeleStatus.OK, screen.statusStyle)
        assertTrue(screen.meta.endsWith("%"))
    }
}
