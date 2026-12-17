package dev.yglasses.client

import dev.yglasses.core.ClientMessage
import dev.yglasses.core.ListenMode
import dev.yglasses.core.ServerEvent
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/** Campos y mensajes añadidos para el teleprompter: `partial`, `mode` y `transcript_partial`. */
class PartialProtocolTest {

    private fun parse(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject

    @Test
    fun `listen_start parcial en modo dictado`() {
        val json = ProtocolCodec.encode(
            ClientMessage.ListenStart(16_000, partial = true, mode = ListenMode.DICTATION, windowMs = 4000),
        )
        assertEquals(
            parse("""{"type":"listen_start","sample_rate":16000,"partial":true,"mode":"dictation","window_ms":4000}"""),
            parse(json),
        )
    }

    @Test
    fun `listen_start de siempre no cambia en el cable`() {
        val json = ProtocolCodec.encode(ClientMessage.ListenStart(16_000))
        assertEquals(parse("""{"type":"listen_start","sample_rate":16000}"""), parse(json))
        assertFalse("partial" in json || "mode" in json)
    }

    @Test
    fun `ida y vuelta de listen_start con opciones`() {
        val all = listOf(
            ClientMessage.ListenStart(16_000, partial = true),
            ClientMessage.ListenStart(16_000, mode = ListenMode.ASK),
            ClientMessage.ListenStart(48_000, true, ListenMode.DICTATION, 3000, 600),
        )
        for (m in all) assertEquals(m, ProtocolCodec.decodeClient(ProtocolCodec.encode(m)))
    }

    @Test
    fun `modo desconocido se decodifica como null`() {
        assertEquals(
            ClientMessage.ListenStart(16_000, mode = null),
            ProtocolCodec.decodeClient("""{"type":"listen_start","sample_rate":16000,"mode":"karaoke"}"""),
        )
    }

    @Test
    fun `decodifica transcript_partial tal como lo manda el servidor`() {
        val text = """{"type":"transcript_partial","text":"afloja la tapa","seq":3,"audio_ms":2400,""" +
            """"window_ms":2400,"stt_ms":410,"futuro":1}"""
        assertEquals(ServerEvent.TranscriptPartial("afloja la tapa", 3, 2400, 2400, 410), ProtocolCodec.decode(text))
        // Solo text es obligatorio.
        assertEquals(
            ServerEvent.TranscriptPartial("hola"),
            ProtocolCodec.decode("""{"type":"transcript_partial","text":"hola"}"""),
        )
        val event = ServerEvent.TranscriptPartial("x", 1, 2, 3, 4)
        assertEquals(event, ProtocolCodec.decode(ProtocolCodec.encodeServer(event)))
    }

    @Test
    fun `transcript de dictado con campos extra sigue siendo Transcript`() {
        assertEquals(
            ServerEvent.Transcript("dictado"),
            ProtocolCodec.decode("""{"type":"transcript","text":"dictado","final":true,"stt_ms":350}"""),
        )
    }
}
