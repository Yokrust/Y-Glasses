package dev.yglasses.app

import dev.yglasses.app.measure.DebugCaptureLink
import dev.yglasses.app.measure.HudMetrics
import dev.yglasses.app.measure.InjectableAudioSource
import dev.yglasses.app.measure.MeasureExtras
import dev.yglasses.app.measure.Wav
import dev.yglasses.core.AudioSource
import dev.yglasses.core.ClientMessage
import dev.yglasses.core.ConnectionState
import dev.yglasses.core.GlassLink
import dev.yglasses.core.ServerEvent
import dev.yglasses.core.SpeechEndpointer
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Instrumentación para medir en hardware (plan de pruebas, sección 5): lo que se prueba en la JVM. */
@OptIn(ExperimentalCoroutinesApi::class)
class MeasureTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun pcm(vararg samples: Int): ByteArray =
        ByteBuffer.allocate(samples.size * 2).order(ByteOrder.LITTLE_ENDIAN)
            .apply { samples.forEach { putShort(it.toShort()) } }.array()

    // ---- WAV (C3, C16) -----------------------------------------------------------------------

    @Test fun `wav ida y vuelta`() {
        val data = pcm(0, 1000, -1000, 32767, -32768, 5)
        val wav = Wav.encode(data, 16_000)
        assertEquals(44 + data.size, wav.size)
        assertEquals("RIFF", String(wav, 0, 4))
        val back = Wav.decode(wav)
        assertEquals(16_000, back.sampleRate)
        assertEquals(1, back.channels)
        assertArrayEquals(data, back.data)
    }

    @Test fun `wav con bloques extra antes de data`() {
        val data = pcm(1, 2, 3, 4)
        val plain = Wav.encode(data, 16_000)
        // Inserta un bloque LIST de 3 bytes (+1 de relleno) entre fmt y data.
        val list = byteArrayOf('L'.code.toByte(), 'I'.code.toByte(), 'S'.code.toByte(), 'T'.code.toByte(), 3, 0, 0, 0, 9, 9, 9, 0)
        val withList = plain.copyOfRange(0, 36) + list + plain.copyOfRange(36, plain.size)
        assertArrayEquals(data, Wav.decode(withList).data)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `wav que no es PCM16 se rechaza`() {
        val wav = Wav.encode(pcm(1, 2), 16_000)
        wav[34] = 8 // bits por muestra = 8
        Wav.decode(wav)
    }

    @Test fun `estereo a 48 kHz pasa a mono a 16 kHz`() {
        // 6 tramas estéreo (L, R) a 48 kHz → 2 muestras mono a 16 kHz.
        val stereo = Wav.Pcm(48_000, 2, pcm(100, 300, 100, 300, 100, 300, 500, 700, 500, 700, 500, 700))
        val mono = Wav.toMono(stereo, 16_000)
        val s = ByteBuffer.wrap(mono).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        assertEquals(2, s.remaining())
        assertEquals(200, s.get(0).toInt())
        assertEquals(600, s.get(1).toInt())
        // Mono a la frecuencia pedida: sin tocar.
        val same = pcm(1, 2, 3)
        assertTrue(Wav.toMono(Wav.Pcm(16_000, 1, same), 16_000) === same)
        assertEquals(375L, Wav.Pcm(16_000, 1, ByteArray(12_000)).durationMs)
    }

    // ---- extras de adb (C2, C3, C4, C16, C17) -------------------------------------------------

    private fun parse(extras: Map<String, Any>, debug: Boolean = true, current: SpeechEndpointer.Config = SpeechEndpointer.Config()) =
        MeasureExtras.parse({ extras[it] }, current, debug)

    @Test fun `umbrales del detector desde extras de cualquier tipo`() {
        val r = parse(mapOf("ep_speech_db" to "9", "ep_silence_ms" to 700, "ep_silence_db" to 4.5f, "ep_floor_db" to "-50,5"))
        assertEquals(
            SpeechEndpointer.Config(speechMarginDb = 9.0, silenceMs = 700, silenceMarginDb = 4.5, absoluteSpeechDb = -50.5),
            r.endpointer,
        )
        assertTrue(r.warnings.isEmpty())
        // Solo cambian los que vienen; el resto se conserva.
        val base = SpeechEndpointer.Config(silenceMs = 800)
        assertEquals(base.copy(minSpeechMs = 200), parse(mapOf("ep_min_speech_ms" to "200"), current = base).endpointer)
        // ep_reset vuelve a los valores por defecto.
        assertEquals(SpeechEndpointer.Config(), parse(mapOf("ep_reset" to true), current = base).endpointer)
        // Sin cambios reales: null.
        assertNull(parse(mapOf("ep_silence_ms" to 800), current = base).endpointer)
    }

    @Test fun `valores fuera de rango se ignoran con aviso`() {
        val r = parse(mapOf("ep_silence_ms" to "50", "ep_speech_db" to "mucho", "camera_mode" to "a veces", "dump_audio" to "quizá"))
        assertNull(r.endpointer)
        assertNull(r.cameraOnDemand)
        assertNull(r.dumpAudio)
        assertEquals(4, r.warnings.size)
        assertTrue(r.warnings[0], r.warnings[0].startsWith("ep_speech_db=mucho no válido"))
    }

    @Test fun `camara, reset y volcados`() {
        val r = parse(mapOf("camera_mode" to "on_demand", "reset" to "true", "dump_audio" to true, "dump_frame" to "0", "ask_audio" to "q.wav"))
        assertEquals(true, r.cameraOnDemand)
        assertTrue(r.resetMemory)
        assertEquals(true, r.dumpAudio)
        assertEquals(false, r.dumpFrame)
        assertEquals("q.wav", r.askAudio)
        assertEquals(false, parse(mapOf("camera_mode" to "always")).cameraOnDemand)
        assertTrue(parse(emptyMap()).isEmpty)
    }

    @Test fun `en la release los extras de depuracion no hacen nada`() {
        val r = parse(mapOf("dump_audio" to true, "dump_frame" to true, "ask_audio" to "q.wav", "reset" to true), debug = false)
        assertNull(r.dumpAudio)
        assertNull(r.dumpFrame)
        assertNull(r.askAudio)
        assertTrue(r.resetMemory) // reset sí: no es de depuración
        assertEquals(3, r.warnings.size)
    }

    // ---- audio inyectado (C16) ----------------------------------------------------------------

    private class FakeMic : AudioSource {
        override val sampleRate = 16_000
        override fun record(): Flow<ByteArray> = flowOf(byteArrayOf(9, 9))
    }

    @Test fun `el audio inyectado sale en trozos de 100 ms y luego silencio, una sola vez`() = runTest {
        val source = InjectableAudioSource(FakeMic(), leadInMs = 0, realTime = false)
        source.inject(ByteArray(3200 * 2 + 1000) { 7 })
        val chunks = source.record().take(5).toList()
        assertEquals(listOf(3200, 3200, 1000, 3200, 3200), chunks.map { it.size })
        assertTrue(chunks[0].all { it == 7.toByte() })
        assertTrue(chunks[3].all { it == 0.toByte() }) // silencio para que el detector cierre
        // La siguiente grabación vuelve a ser el micro.
        assertArrayEquals(byteArrayOf(9, 9), source.record().toList().single())
    }

    @Test fun `el detector cierra la escucha tras el audio inyectado`() = runTest {
        val source = InjectableAudioSource(FakeMic(), realTime = false)
        source.inject(List(10) { speechChunk() }.reduce(ByteArray::plus))
        val detector = SpeechEndpointer(16_000)
        var n = 0
        for (chunk in source.record().take(40).toList()) {
            n++
            if (detector.accept(chunk) != SpeechEndpointer.Decision.CONTINUE) break
        }
        assertEquals(SpeechEndpointer.EndReason.SILENCE, detector.summary().reason)
        assertEquals(23, n) // 300 ms de silencio inicial + 10 de voz + 10 de silencio (1 s)
    }

    private fun speechChunk(): ByteArray {
        val out = ByteBuffer.allocate(3200).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until 1600) out.putShort((7000 * Math.sin(2 * Math.PI * 220 * i / 16_000)).toInt().toShort())
        return out.array()
    }

    // ---- volcados (C3, C4) ------------------------------------------------------------------

    private class RecordingLink(var online: Boolean = true) : GlassLink {
        override val connection = MutableStateFlow<ConnectionState>(ConnectionState.Disconnected)
        override val events = MutableSharedFlow<ServerEvent>()
        val sent = mutableListOf<Any>()
        override fun connect(url: String) = Unit
        override fun close() = Unit
        override fun send(message: ClientMessage) = online.also { if (it) sent += message }
        override fun sendFrame(jpeg: ByteArray) = online.also { if (it) sent += "frame" }
        override fun sendAudio(pcm16: ByteArray) = online.also { if (it) sent += "audio" }
    }

    @Test fun `guarda el WAV de la pregunta y la ultima foto`() {
        val dir = tmp.newFolder("debug")
        val logs = mutableListOf<String>()
        val inner = RecordingLink()
        val link = DebugCaptureLink(inner, dir, { true }, { true }, { logs += it }, writer = { it.run() })

        link.send(ClientMessage.ListenStart(16_000))
        link.sendAudio(pcm(1, 2, 3))
        link.sendAudio(pcm(4, 5))
        link.sendFrame(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 42))
        link.send(ClientMessage.ListenEnd)

        assertEquals(listOf<Any>(ClientMessage.ListenStart(16_000), "audio", "audio", "frame", ClientMessage.ListenEnd), inner.sent)
        val wav = Wav.decode(dir.resolve(DebugCaptureLink.AUDIO_FILE).readBytes())
        assertArrayEquals(pcm(1, 2, 3, 4, 5), wav.data)
        assertArrayEquals(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 42), dir.resolve(DebugCaptureLink.FRAME_FILE).readBytes())
        assertEquals(2, logs.size)
        assertTrue(logs.toString(), logs.any { it.startsWith("volcado: audio 0 ms a 16000 Hz (listen_end)") })

        // Una pregunta cancelada también se guarda (para ver por qué no se oyó voz).
        link.send(ClientMessage.ListenStart(16_000))
        link.sendAudio(pcm(7))
        link.send(ClientMessage.Cancel)
        assertArrayEquals(pcm(7), Wav.decode(dir.resolve(DebugCaptureLink.AUDIO_FILE).readBytes()).data)
    }

    @Test fun `sin activar no guarda nada`() {
        val dir = tmp.newFolder("debug")
        val link = DebugCaptureLink(RecordingLink(), dir, { false }, { false }, {}, writer = { it.run() })
        link.send(ClientMessage.ListenStart(16_000))
        link.sendAudio(pcm(1))
        link.sendFrame(byteArrayOf(1))
        link.send(ClientMessage.ListenEnd)
        assertFalse(dir.resolve(DebugCaptureLink.AUDIO_FILE).exists())
        assertFalse(dir.resolve(DebugCaptureLink.FRAME_FILE).exists())
    }

    // ---- HUD (C14) --------------------------------------------------------------------------

    @Test fun `caracteres por linea segun la anchura media`() {
        // Emulador: 586 px y 84 caracteres de muestra en 1172 px (13,95 px de media) → 42 de media,
        // 38 con el margen para letras anchas.
        assertEquals(38, HudMetrics.charsPerLine(586, 1172f, 84))
        // Letra un 25 % más grande → menos caracteres.
        assertEquals(31, HudMetrics.charsPerLine(586, 1172f * 1.25f, 84))
        assertEquals(84, HudMetrics.SAMPLE.length)
    }
}
