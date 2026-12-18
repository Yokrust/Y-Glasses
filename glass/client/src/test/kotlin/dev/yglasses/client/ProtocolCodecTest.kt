package dev.yglasses.client

import dev.yglasses.core.ClientMessage
import dev.yglasses.core.ServerEvent
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

class ProtocolCodecTest {

    private fun parse(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject

    // ---- gafas → servidor: forma exacta en el cable ----------------------------------------

    @Test
    fun `hello completo usa snake_case`() {
        val json = ProtocolCodec.encode(ClientMessage.Hello("glass-ee2", maxLines = 3, charsPerLine = 34))
        assertEquals(
            parse("""{"type":"hello","client":"glass-ee2","hud":{"max_lines":3,"chars_per_line":34}}"""),
            parse(json),
        )
    }

    @Test
    fun `hello sin hud omite el campo`() {
        val json = ProtocolCodec.encode(ClientMessage.Hello("glass-ee2"))
        assertEquals(parse("""{"type":"hello","client":"glass-ee2"}"""), parse(json))
    }

    @Test
    fun `hello con hud parcial omite los nulls`() {
        val json = ProtocolCodec.encode(ClientMessage.Hello("g", maxLines = 2))
        assertEquals(parse("""{"type":"hello","client":"g","hud":{"max_lines":2}}"""), parse(json))
        assertFalse("null" in json)
    }

    @Test
    fun `listen_start lleva sample_rate`() {
        assertEquals(
            parse("""{"type":"listen_start","sample_rate":16000}"""),
            parse(ProtocolCodec.encode(ClientMessage.ListenStart())),
        )
        assertEquals(
            parse("""{"type":"listen_start","sample_rate":8000}"""),
            parse(ProtocolCodec.encode(ClientMessage.ListenStart(8000))),
        )
    }

    @Test
    fun `mensajes sin campos solo llevan type`() {
        assertEquals(parse("""{"type":"listen_end"}"""), parse(ProtocolCodec.encode(ClientMessage.ListenEnd)))
        assertEquals(parse("""{"type":"cancel"}"""), parse(ProtocolCodec.encode(ClientMessage.Cancel)))
        assertEquals(parse("""{"type":"ping"}"""), parse(ProtocolCodec.encode(ClientMessage.Ping)))
        assertEquals(parse("""{"type":"reset"}"""), parse(ProtocolCodec.encode(ClientMessage.Reset)))
    }

    @Test
    fun `ask lleva text`() {
        assertEquals(
            parse("""{"type":"ask","text":"¿qué es esto?"}"""),
            parse(ProtocolCodec.encode(ClientMessage.Ask("¿qué es esto?"))),
        )
    }

    @Test
    fun `ida y vuelta de cada ClientMessage`() {
        val all = listOf(
            ClientMessage.Hello("glass-ee2", 3, 34),
            ClientMessage.Hello("glass-ee2"),
            ClientMessage.Hello("glass-ee2", charsPerLine = 40),
            ClientMessage.ListenStart(),
            ClientMessage.ListenStart(44_100),
            ClientMessage.ListenEnd,
            ClientMessage.Ask("hola \"mundo\"\n"),
            ClientMessage.Cancel,
            ClientMessage.Ping,
            ClientMessage.Reset,
        )
        for (message in all) {
            assertEquals(message, ProtocolCodec.decodeClient(ProtocolCodec.encode(message)), "$message")
        }
    }

    // ---- servidor → gafas ------------------------------------------------------------------

    @Test
    fun `decodifica ready tal como lo manda el servidor`() {
        val text = """{"type":"ready","session":"ab12cd34","stt":"mock","vlm":"mock","vision":true,""" +
            """"hud":{"max_lines":3,"chars_per_line":34}}"""
        assertEquals(ServerEvent.Ready("ab12cd34", "mock", "mock", true, 3, 34), ProtocolCodec.decode(text))
    }

    @Test
    fun `decodifica answer con lines, used_image y timings`() {
        val text = """{"type":"answer","text":"Es una taza.","lines":["Es una taza."],"used_image":true,""" +
            """"timings":{"stt_ms":120,"vlm_first_token_ms":300,"vlm_ms":800.7,"total_ms":950}}"""
        assertEquals(
            ServerEvent.Answer(
                text = "Es una taza.",
                lines = listOf("Es una taza."),
                usedImage = true,
                timings = mapOf("stt_ms" to 120L, "vlm_first_token_ms" to 300L, "vlm_ms" to 800L, "total_ms" to 950L),
            ),
            ProtocolCodec.decode(text),
        )
    }

    @Test
    fun `answer sin timings da mapa vacio`() {
        val event = ProtocolCodec.decode("""{"type":"answer","text":"x","lines":["x"],"used_image":false}""")
        assertEquals(ServerEvent.Answer("x", listOf("x"), false, emptyMap()), event)
    }

    @Test
    fun `ida y vuelta de cada ServerEvent`() {
        val all = listOf(
            ServerEvent.Ready("s1", "faster-whisper", "gemini", false, 4, 40),
            ServerEvent.Transcript("¿qué hora es?"),
            ServerEvent.AnswerDelta("Son las "),
            ServerEvent.Answer("Son las tres.", listOf("Son las", "tres."), false, mapOf("total_ms" to 1234L)),
            ServerEvent.Error("empty_transcript", "No se entendió el audio."),
            ServerEvent.Pong,
        )
        for (event in all) {
            assertEquals(event, ProtocolCodec.decode(ProtocolCodec.encodeServer(event)), "$event")
        }
    }

    @Test
    fun `claves desconocidas se ignoran`() {
        assertEquals(
            ServerEvent.Transcript("hola"),
            ProtocolCodec.decode("""{"type":"transcript","text":"hola","lang":"es","extra":{"a":1}}"""),
        )
    }

    @Test
    fun `mensajes no validos devuelven null sin lanzar`() {
        val bad = listOf(
            "",
            "no es json",
            "{\"type\":",
            "[1,2,3]",
            "\"ready\"",
            """{"sin":"type"}""",
            """{"type":42}""",
            """{"type":"desconocido","text":"x"}""",
            """{"type":"transcript"}""",
            """{"type":"ready","session":"s"}""",
            """{"type":"answer","text":5,"lines":"no-lista"}""",
            """{"type":"error","message":"sin code"}""",
        )
        for (text in bad) assertNull(ProtocolCodec.decode(text), text)
    }
}
