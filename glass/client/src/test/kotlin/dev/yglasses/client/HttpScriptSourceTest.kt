package dev.yglasses.client

import dev.yglasses.core.teleprompter.ScriptParagraph
import dev.yglasses.core.teleprompter.ScriptSummary
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import java.io.IOException
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class HttpScriptSourceTest {

    private lateinit var server: MockWebServer

    @BeforeTest fun setUp() { server = MockWebServer(); server.start() }
    @AfterTest fun tearDown() = server.close()

    private fun wsUrl(query: String = "") = server.url("/ws").toString().replaceFirst("http", "ws") + query

    @Test
    fun `url de guiones a partir de la del websocket`() {
        assertEquals("http://10.0.2.2:8000/api/scripts", HttpScriptSource.scriptsUrl("ws://10.0.2.2:8000/ws").toString())
        assertEquals(
            "https://glass.local/api/scripts?token=a%20b",
            HttpScriptSource.scriptsUrl("wss://glass.local/ws?token=a%20b").toString(),
        )
        assertEquals("http://h:1/proxy/api/scripts", HttpScriptSource.scriptsUrl("ws://h:1/proxy/ws").toString())
        assertEquals("http://h/api/scripts", HttpScriptSource.scriptsUrl("ws://h").toString())
        assertFailsWith<IllegalArgumentException> { HttpScriptSource.scriptsUrl("ws://") }
    }

    @Test
    fun `lista y carga un guion con el token`() = runBlocking {
        server.enqueue(
            MockResponse.Builder().body(
                """{"scripts":[{"id":"a","title":"Guion A","paragraphs":3,"words":120,"minutes":0.9,"nuevo":1}]}""",
            ).build(),
        )
        server.enqueue(
            MockResponse.Builder().body(
                """{"id":"a","title":"Guion A","words":4,"minutes":0.0,"text":"x",""" +
                    """"paragraphs":[{"text":"Inicio","heading":true},{"text":"Hola a todos."}]}""",
            ).build(),
        )
        val source = HttpScriptSource(wsUrl("?token=secreto"))
        assertEquals(listOf(ScriptSummary("a", "Guion A", 120, 0.9)), source.list())
        val script = source.load("a")
        assertEquals(listOf(ScriptParagraph("Inicio", true), ScriptParagraph("Hola a todos.")), script.paragraphs)
        assertEquals("/api/scripts?token=secreto", server.takeRequest().target)
        assertEquals("/api/scripts/a?token=secreto", server.takeRequest().target)
    }

    @Test
    fun `errores legibles`() = runBlocking {
        server.enqueue(MockResponse.Builder().code(401).build())
        server.enqueue(MockResponse.Builder().code(404).build())
        server.enqueue(MockResponse.Builder().body("no es json").build())
        val source = HttpScriptSource(wsUrl())
        assertEquals("token no válido", assertFailsWith<IOException> { source.list() }.message)
        assertEquals("no existe ese guion", assertFailsWith<IOException> { source.load("x") }.message)
        assertEquals("respuesta no válida del servidor", assertFailsWith<IOException> { source.list() }.message)
    }
}
