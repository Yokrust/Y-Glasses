package dev.yglasses.core

import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

private val READY = ServerEvent.Ready("s1", "mock", "mock", vision = true, maxLines = 3, charsPerLine = 34)
private val JPEG = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 1, 2, 3)

class FakeLink : GlassLink {
    override val connection = MutableStateFlow<ConnectionState>(ConnectionState.Disconnected)
    override val events = MutableSharedFlow<ServerEvent>(extraBufferCapacity = 64)
    val sent = mutableListOf<Any>() // ClientMessage, "frame:N" o "audio:N"
    var url: String? = null

    override fun connect(url: String) { this.url = url }
    override fun close() { connection.value = ConnectionState.Disconnected }
    private fun online() = connection.value is ConnectionState.Connected
    override fun send(message: ClientMessage) = online().also { if (it) sent += message }
    override fun sendFrame(jpeg: ByteArray) = online().also { if (it) sent += "frame:${jpeg.size}" }
    override fun sendAudio(pcm16: ByteArray) = online().also { if (it) sent += "audio:${pcm16.size}" }
}

class FakeFrames(private val jpeg: ByteArray? = JPEG) : FrameSource {
    var opened = false
    override suspend fun open() { opened = true }
    override suspend fun capture() = jpeg
    override fun close() { opened = false }
}

class FakeAudio(private val chunks: Int = 3, private val fail: Boolean = false) : AudioSource {
    override val sampleRate = 16_000
    override fun record(): Flow<ByteArray> = flow {
        if (fail) error("sin permiso")
        repeat(chunks) { emit(ByteArray(3200)) }
        awaitCancellation()
    }
}

class FakeSpeaker : Speaker {
    val spoken = mutableListOf<String>()
    var stops = 0
    override fun speak(text: String) { spoken += text }
    override fun stop() { stops++ }
}

class AssistantControllerTest {
    private var now = 1_000L
    private val link = FakeLink()
    private val speaker = FakeSpeaker()

    private fun TestScope.controller(audio: AudioSource = FakeAudio(), frames: FrameSource = FakeFrames()) =
        AssistantController(link, frames, audio, speaker, backgroundScope, clock = { now }).also {
            it.start("ws://test/ws")
            runCurrent()
        }

    private fun TestScope.connect() {
        link.connection.value = ConnectionState.Connected(READY)
        runCurrent()
    }

    private fun TestScope.emit(event: ServerEvent) {
        link.events.tryEmit(event)
        runCurrent()
    }

    @Test
    fun `arranca sin conexión y pasa a IDLE al conectar`() = runTest {
        val c = controller()
        assertEquals("ws://test/ws", link.url)
        assertEquals(Phase.OFFLINE, c.state.value.phase)
        connect()
        assertEquals(Phase.IDLE, c.state.value.phase)
    }

    @Test
    fun `ciclo completo de voz con imagen`() = runTest {
        val c = controller()
        connect()

        c.toggleListening()
        runCurrent()
        assertEquals(Phase.LISTENING, c.state.value.phase)

        c.toggleListening()
        now += 1200
        runCurrent()
        assertEquals(Phase.THINKING, c.state.value.phase)
        // Orden del protocolo: listen_start, audio…, foto, listen_end
        assertEquals(
            listOf(ClientMessage.ListenStart(16_000), "audio:3200", "audio:3200", "audio:3200", "frame:5", ClientMessage.ListenEnd),
            link.sent,
        )

        emit(ServerEvent.Transcript("¿qué es esto?"))
        emit(ServerEvent.AnswerDelta("Es una "))
        emit(ServerEvent.AnswerDelta("cebra."))
        assertEquals("¿qué es esto?", c.state.value.transcript)
        assertEquals("Es una cebra.", c.state.value.partialAnswer)

        now += 900
        emit(ServerEvent.Answer("Es una cebra.", listOf("Es una cebra."), usedImage = true, timings = mapOf("total_ms" to 900L)))
        val s = c.state.value
        assertEquals(Phase.ANSWER, s.phase)
        assertEquals(listOf("Es una cebra."), s.answerLines)
        assertEquals("", s.partialAnswer)
        assertTrue(s.usedImage)
        assertEquals(900L, s.latencyMs)
        assertEquals(listOf("Es una cebra."), speaker.spoken)
    }

    @Test
    fun `pregunta por texto envía foto antes que ask`() = runTest {
        val c = controller()
        connect()
        c.ask("  hola  ")
        runCurrent()
        assertEquals(listOf("frame:5", ClientMessage.Ask("hola")), link.sent)
        assertEquals("hola", c.state.value.transcript)
    }

    @Test
    fun `sin cámara no se envía foto`() = runTest {
        val c = controller(frames = FakeFrames(jpeg = null))
        connect()
        c.ask("hola")
        runCurrent()
        assertEquals(listOf<Any>(ClientMessage.Ask("hola")), link.sent)
    }

    @Test
    fun `cancelar mientras piensa ignora la respuesta tardía`() = runTest {
        val c = controller()
        connect()
        c.ask("hola")
        runCurrent()
        c.cancel()
        assertEquals(Phase.IDLE, c.state.value.phase)
        assertEquals(ClientMessage.Cancel, link.sent.last())

        emit(ServerEvent.Answer("tarde", listOf("tarde"), usedImage = false, timings = emptyMap()))
        assertEquals(Phase.IDLE, c.state.value.phase)
        assertTrue(speaker.spoken.isEmpty())
    }

    @Test
    fun `tap durante una respuesta corta la voz y vuelve a escuchar`() = runTest {
        val c = controller()
        connect()
        c.ask("hola")
        runCurrent()
        emit(ServerEvent.Answer("respuesta", listOf("respuesta"), usedImage = false, timings = emptyMap()))
        val stopsBefore = speaker.stops
        c.toggleListening()
        runCurrent()
        assertEquals(Phase.LISTENING, c.state.value.phase)
        assertTrue(speaker.stops > stopsBefore)
    }

    @Test
    fun `error del servidor se muestra y permite reintentar`() = runTest {
        val c = controller()
        connect()
        c.toggleListening(); runCurrent()
        c.toggleListening(); runCurrent()
        emit(ServerEvent.Error("empty_transcript", "No se entendió el audio."))
        assertEquals(Phase.ERROR, c.state.value.phase)
        assertEquals("no te entendí, prueba otra vez", c.state.value.error)
        c.toggleListening(); runCurrent()
        assertEquals(Phase.LISTENING, c.state.value.phase)
        assertNull(c.state.value.error)
    }

    @Test
    fun `micrófono que falla cancela y muestra error`() = runTest {
        val c = controller(audio = FakeAudio(fail = true))
        connect()
        c.toggleListening()
        runCurrent()
        assertEquals(Phase.ERROR, c.state.value.phase)
        assertTrue(c.state.value.error!!.startsWith("micrófono no disponible"))
        assertEquals(ClientMessage.Cancel, link.sent.last())
    }

    @Test
    fun `perder la conexión en mitad de una pregunta`() = runTest {
        val c = controller()
        connect()
        c.toggleListening(); runCurrent()
        link.connection.value = ConnectionState.Reconnecting(attempt = 1, delayMs = 2_000, reason = "eof")
        runCurrent()
        assertEquals(Phase.OFFLINE, c.state.value.phase)
        assertEquals("reconectando en 2 s", c.state.value.status)
        assertEquals("se perdió la conexión", c.state.value.error)

        connect()
        assertEquals(Phase.IDLE, c.state.value.phase)
    }

    @Test
    fun `sin conexión el tap no hace nada`() = runTest {
        val c = controller()
        c.toggleListening(); runCurrent()
        assertEquals(Phase.OFFLINE, c.state.value.phase)
        assertTrue(link.sent.isEmpty())
    }

    @Test
    fun `stop libera recursos`() = runTest {
        val frames = FakeFrames()
        val c = controller(frames = frames)
        connect()
        assertTrue(frames.opened)
        c.stop()
        runCurrent()
        assertEquals(Phase.OFFLINE, c.state.value.phase)
        assertTrue(!frames.opened)
    }
}

class AssistantControllerCameraTest {
    /** Cámara que tarda en abrirse, como la real al arrancar la app. */
    private class SlowFrames : FrameSource {
        override suspend fun open() { kotlinx.coroutines.delay(300) }
        override suspend fun capture() = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 9)
        override fun close() = Unit
    }

    @Test
    fun `pregunta justo al conectar espera a la cámara y envía la foto`() = runTest {
        val link = FakeLink()
        val c = AssistantController(link, SlowFrames(), FakeAudio(), FakeSpeaker(), backgroundScope)
        c.start("ws://test/ws")
        link.connection.value = ConnectionState.Connected(
            ServerEvent.Ready("s", "mock", "mock", vision = true, maxLines = 3, charsPerLine = 34),
        )
        runCurrent()
        c.ask("hola") // la cámara todavía se está abriendo
        testScheduler.advanceTimeBy(500) // el trabajo de backgroundScope no cuenta para advanceUntilIdle
        runCurrent()
        assertEquals(listOf("frame:3", ClientMessage.Ask("hola")), link.sent)
    }
}

class AssistantControllerLifecycleTest {
    @Test
    fun `pausar suelta todo y reanudar vuelve a conectar y abrir la cámara`() = runTest {
        val link = FakeLink()
        val frames = FakeFrames()
        val speaker = FakeSpeaker()
        val c = AssistantController(link, frames, FakeAudio(), speaker, backgroundScope)
        val ready = ServerEvent.Ready("s", "mock", "mock", vision = true, maxLines = 3, charsPerLine = 34)

        c.start("ws://test/ws"); runCurrent()
        link.connection.value = ConnectionState.Connected(ready); runCurrent()
        c.toggleListening(); runCurrent()
        assertEquals(Phase.LISTENING, c.state.value.phase)

        // Sale de primer plano a mitad de una pregunta
        c.stop(); runCurrent()
        assertEquals(Phase.OFFLINE, c.state.value.phase)
        assertEquals(ConnectionState.Disconnected, link.connection.value)
        assertTrue(!frames.opened)

        // Vuelve
        link.url = null
        c.start("ws://test/ws"); runCurrent()
        assertEquals("ws://test/ws", link.url)
        assertTrue(frames.opened)
        link.connection.value = ConnectionState.Connected(ready); runCurrent()
        assertEquals(Phase.IDLE, c.state.value.phase)

        // Y funciona igual que antes
        c.ask("hola"); runCurrent()
        assertEquals(ClientMessage.Ask("hola"), link.sent.last())
    }
}
