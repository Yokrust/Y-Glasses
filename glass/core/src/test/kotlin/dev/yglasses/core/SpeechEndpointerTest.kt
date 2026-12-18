package dev.yglasses.core

import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.math.PI
import kotlin.math.sin
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private const val RATE = 16_000
private const val CHUNK = 1_600 // 100 ms

/** Ruido de fondo suave (~ -60 dBFS), como una sala tranquila. */
internal fun noise(rnd: Random = Random(1)): ByteArray = pcm { rnd.nextInt(-40, 41).toDouble() }

/** "Voz": seno de 220 Hz a ~ -16 dBFS (un trozo de 100 ms en plena sílaba). */
internal fun speech(): ByteArray = tone(7_000.0)

/** Trozo de voz con amplitud dada: el habla real sube y baja ±20 dB entre sílabas. */
internal fun tone(amplitude: Double): ByteArray = pcm { i -> amplitude * sin(2 * PI * 220 * i / RATE) }

/** Habla continua realista: sílabas fuertes, débiles y huecos cortos entre palabras. */
internal fun talking(chunks: Int): List<ByteArray> =
    List(chunks) { i -> tone(listOf(7_000.0, 3_000.0, 9_000.0, 400.0, 6_000.0)[i % 5]) }

private fun pcm(sample: (Int) -> Double): ByteArray {
    val out = ByteArray(CHUNK * 2)
    for (i in 0 until CHUNK) {
        val s = sample(i).toInt().coerceIn(-32768, 32767)
        out[2 * i] = (s and 0xFF).toByte()
        out[2 * i + 1] = (s shr 8).toByte()
    }
    return out
}

class SpeechEndpointerTest {
    private fun run(e: SpeechEndpointer, chunks: List<ByteArray>): Pair<SpeechEndpointer.Decision, Int> {
        chunks.forEachIndexed { i, c ->
            val d = e.accept(c)
            if (d != SpeechEndpointer.Decision.CONTINUE) return d to i
        }
        return SpeechEndpointer.Decision.CONTINUE to chunks.size
    }

    @Test
    fun `termina tras 1 s de silencio después de hablar`() {
        val e = SpeechEndpointer(RATE)
        val chunks = List(5) { noise() } + List(10) { speech() } + List(20) { noise() }
        val (decision, at) = run(e, chunks)
        assertEquals(SpeechEndpointer.Decision.END, decision)
        assertEquals(15 + 9, at) // el 10º trozo de silencio completa 1000 ms
        assertTrue(e.speechDetected)
    }

    @Test
    fun `una pausa corta no corta la frase`() {
        val e = SpeechEndpointer(RATE)
        val chunks = List(3) { noise() } + List(8) { speech() } + List(5) { noise() } + List(8) { speech() }
        assertEquals(SpeechEndpointer.Decision.CONTINUE, run(e, chunks).first)
    }

    @Test
    fun `un golpe de 100 ms no cuenta como voz`() {
        val e = SpeechEndpointer(RATE)
        val chunks = List(5) { noise() } + listOf(speech()) + List(20) { noise() }
        assertEquals(SpeechEndpointer.Decision.CONTINUE, run(e, chunks).first)
        assertTrue(!e.speechDetected)
    }

    @Test
    fun `resumen de una pregunta que termina por silencio`() {
        val e = SpeechEndpointer(RATE)
        val chunks = List(5) { noise() } + List(10) { speech() } + List(20) { noise() }
        run(e, chunks)
        val s = e.summary()
        assertEquals(SpeechEndpointer.EndReason.SILENCE, s.reason)
        assertEquals(2_500, s.elapsedMs) // 25 trozos de 100 ms
        assertEquals(500, s.speechStartMs) // la voz empieza tras 5 trozos de ruido
        assertEquals(1_000, s.silenceMs)
        assertEquals(SpeechEndpointer.levelDb(speech()), s.peakDb, 0.01)
        assertTrue(s.noiseDb < -50, "ruido ${s.noiseDb}")
        assertTrue(s.toString().startsWith("fin=silencio ms=2500 ruido_db=-"), s.toString())
        assertTrue("voz_desde_ms=500 silencio_ms=1000" in s.toString(), s.toString())
    }

    @Test
    fun `resumen sin voz y sin decidir`() {
        val e = SpeechEndpointer(RATE)
        run(e, List(80) { noise() })
        assertEquals(SpeechEndpointer.EndReason.NO_SPEECH, e.summary().reason)
        assertEquals(null, e.summary().speechStartMs)
        assertTrue("voz_desde_ms=-" in e.summary().toString())

        val tap = SpeechEndpointer(RATE)
        run(tap, List(3) { noise() } + List(4) { speech() })
        assertEquals(null, tap.summary().reason) // la escucha la terminará un tap
        assertTrue(tap.summary().toString().startsWith("fin=tap ms=700 "))
    }

    @Test
    fun `resumen por duracion maxima`() {
        val e = SpeechEndpointer(RATE, SpeechEndpointer.Config(maxMs = 2_000))
        run(e, talking(40))
        assertEquals(SpeechEndpointer.EndReason.MAX_DURATION, e.summary().reason)
        assertEquals(2_000, e.summary().elapsedMs)
    }

    @Test
    fun `la configuracion cambia los umbrales`() {
        // Con 500 ms de silencio basta la mitad de silencio para terminar.
        val e = SpeechEndpointer(RATE, SpeechEndpointer.Config(silenceMs = 500))
        val chunks = List(5) { noise() } + List(10) { speech() } + List(20) { noise() }
        assertEquals(SpeechEndpointer.Decision.END to 15 + 4, run(e, chunks))
        // Margen de voz enorme: la "voz" no llega y se rinde.
        val sordo = SpeechEndpointer(RATE, SpeechEndpointer.Config(speechMarginDb = 80.0, noSpeechTimeoutMs = 2_000))
        assertEquals(SpeechEndpointer.Decision.NO_SPEECH, run(sordo, List(5) { noise() } + List(30) { speech() }).first)
        assertEquals(
            "voz+12 silencio+6 min_voz_ms=150 silencio_ms=1000 sin_voz_ms=6000 max_ms=15000 suelo_db=-45",
            SpeechEndpointer.Config().toString(),
        )
    }

    @Test
    fun `sin voz en 6 s se rinde`() {
        val (decision, at) = run(SpeechEndpointer(RATE), List(80) { noise() })
        assertEquals(SpeechEndpointer.Decision.NO_SPEECH, decision)
        assertEquals(59, at)
    }

    @Test
    fun `nunca escucha más de 15 s`() {
        val (decision, at) = run(SpeechEndpointer(RATE), talking(200))
        assertEquals(SpeechEndpointer.Decision.END, decision)
        assertEquals(149, at)
    }

    @Test
    fun `detecta la voz aunque se hable desde el primer momento`() {
        val e = SpeechEndpointer(RATE)
        val (decision, at) = run(e, talking(20) + List(15) { noise() })
        assertEquals(SpeechEndpointer.Decision.END, decision)
        assertTrue(e.speechDetected)
        assertTrue(at in 20..31, "terminó en el trozo $at")
    }

    @Test
    fun `se adapta a un ambiente ruidoso`() {
        // Ruido fuerte (~ -30 dBFS): la voz debe destacar sobre él, no sobre un umbral fijo.
        val loud = Random(7)
        val loudNoise = { pcm { loud.nextInt(-1_100, 1_101).toDouble() } }
        val e = SpeechEndpointer(RATE)
        val chunks = List(10) { loudNoise() } + List(10) { speech() } + List(15) { loudNoise() }
        assertEquals(SpeechEndpointer.Decision.END, run(e, chunks).first)
        val e2 = SpeechEndpointer(RATE)
        assertEquals(SpeechEndpointer.Decision.CONTINUE, run(e2, List(40) { loudNoise() }).first)
    }

    @Test
    fun `nivel en dBFS`() {
        assertEquals(-96.0, SpeechEndpointer.levelDb(ByteArray(3200)))
        val db = SpeechEndpointer.levelDb(speech())
        assertTrue(db in -17.0..-15.0, "nivel de la voz sintética: $db")
    }
}

class AssistantControllerEndpointTest {
    private class ScriptedAudio(private val chunks: List<ByteArray>) : AudioSource {
        override val sampleRate = RATE
        override fun record(): Flow<ByteArray> = flow { chunks.forEach { emit(it) }; awaitCancellation() }
    }

    private val ready = ServerEvent.Ready("s", "mock", "mock", vision = true, maxLines = 3, charsPerLine = 34)

    @Test
    fun `deja de escuchar sola al callar y envía la pregunta`() = runTest {
        val link = FakeLink()
        val audio = ScriptedAudio(List(3) { noise() } + List(6) { speech() } + List(12) { noise() })
        val c = AssistantController(link, FakeFrames(), audio, FakeSpeaker(), backgroundScope)
        c.start("ws://t"); runCurrent()
        link.connection.value = ConnectionState.Connected(ready); runCurrent()

        c.toggleListening()
        runCurrent()
        assertEquals(Phase.THINKING, c.state.value.phase)
        assertEquals(ClientMessage.ListenEnd, link.sent.last())
        assertEquals("frame:5", link.sent[link.sent.size - 2]) // la foto va justo antes
        // Se enviaron los trozos hasta el fin de voz (3+6+10), no los sobrantes.
        assertEquals(19, link.sent.count { it is String && it.startsWith("audio:") })
    }

    @Test
    fun `si nadie habla vuelve a reposo sin error`() = runTest {
        val link = FakeLink()
        val c = AssistantController(link, FakeFrames(), ScriptedAudio(List(70) { noise() }), FakeSpeaker(), backgroundScope)
        c.start("ws://t"); runCurrent()
        link.connection.value = ConnectionState.Connected(ready); runCurrent()

        c.toggleListening()
        runCurrent()
        assertEquals(Phase.IDLE, c.state.value.phase)
        assertEquals("no te oí · toca para hablar", c.state.value.status)
        assertEquals(ClientMessage.Cancel, link.sent.last())
    }

    @Test
    fun `sin detector solo termina con tap`() = runTest {
        val link = FakeLink()
        val audio = ScriptedAudio(List(3) { noise() } + List(6) { speech() } + List(30) { noise() })
        val c = AssistantController(link, FakeFrames(), audio, FakeSpeaker(), backgroundScope, endpointer = null)
        c.start("ws://t"); runCurrent()
        link.connection.value = ConnectionState.Connected(ready); runCurrent()
        c.toggleListening(); runCurrent()
        assertEquals(Phase.LISTENING, c.state.value.phase)
    }
}
