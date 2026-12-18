package dev.yglasses.app

import dev.yglasses.app.inventory.InventoryClient
import dev.yglasses.app.inventory.InventoryResult
import dev.yglasses.app.inventory.RestEndpoint
import kotlinx.coroutines.test.runTest
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

class InventoryClientTest {
    private lateinit var server: MockWebServer

    private val item = """
        {"codigo":"2020000000020","nombre":"Rodamiento 6205-2RS","referencia":"6205-2RS","ubicacion":"B-02-2",
         "stock":7,"stock_minimo":10,"notas":"","actualizado":"2026-12-17T10:00:00Z","bajo_minimo":true,"nuevo":1}
    """.trimIndent()

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() = server.close()

    /** URL del WebSocket "de las gafas" que apunta al servidor de pruebas. */
    private fun wsUrl(query: String = "") =
        "ws://${server.hostName}:${server.port}/ws$query"

    private fun client(url: String = wsUrl()) = InventoryClient({ url })

    private fun respond(code: Int, body: String = "") =
        server.enqueue(MockResponse.Builder().code(code).body(body).addHeader("Content-Type", "application/json").build())

    @Test
    fun `deriva la API REST de la URL del WebSocket`() {
        val ep = RestEndpoint.from("ws://192.168.1.50:8000/ws?token=abc")!!
        assertEquals("http://192.168.1.50:8000/api/inventory", ep.base.toString())
        assertEquals("abc", ep.token)
        assertEquals("https://glass.example.com/api/inventory", RestEndpoint.from("wss://glass.example.com/ws")!!.base.toString())
        assertNull(RestEndpoint.from("wss://glass.example.com/ws")!!.token)
        // Detrás de un proxy con prefijo: se conserva.
        assertEquals("https://h:8443/yglass/api/inventory", RestEndpoint.from("wss://h:8443/yglass/ws")!!.base.toString())
        assertNull(RestEndpoint.from("http://h/ws"))
        assertNull(RestEndpoint.from("ws://"))
    }

    @Test
    fun `los codigos de texto van codificados en la ruta`() {
        val ep = RestEndpoint.from("ws://h:8000/ws")!!
        assertEquals("http://h:8000/api/inventory/YG-KIT%2F0001", ep.item("YG-KIT/0001").toString())
        assertEquals("http://h:8000/api/inventory/A%20B/adjust", ep.adjust("A B").toString())
    }

    @Test
    fun `consulta la ficha con el token como Bearer`() = runTest {
        respond(200, item)
        val r = client(wsUrl("?token=s3cret")).lookup("2020000000020")
        val found = r as InventoryResult.Found
        assertEquals("B-02-2", found.item.ubicacion)
        assertEquals(10, found.item.stockMinimo)
        val req = server.takeRequest()
        assertEquals("GET", req.method)
        assertEquals("/api/inventory/2020000000020", req.url.encodedPath)
        assertNull(req.url.queryParameter("token"))
        assertEquals("Bearer s3cret", req.headers["Authorization"])
    }

    @Test
    fun `registra metodo, codigo, ms y bytes de cada peticion`() = runTest {
        val lines = mutableListOf<String>()
        respond(200, item)
        respond(409, """{"detail":"Stock insuficiente","stock":0}""")
        val c = InventoryClient({ wsUrl() }, log = { lines += it })
        c.lookup("2020000000020")
        c.adjust("2020000000020", -1)
        assertEquals(2, lines.size)
        assertTrue(lines[0], Regex("""GET /api/inventory/2020000000020 → 200 en \d+ ms \(${item.toByteArray().size} B\)""").matches(lines[0]))
        assertTrue(lines[1], Regex("""POST /api/inventory/2020000000020/adjust → 409 en \d+ ms \(\d+ B\)""").matches(lines[1]))
    }

    @Test
    fun `404 es no esta en el inventario`() = runTest {
        respond(404, """{"detail":"No está en el inventario"}""")
        assertEquals(InventoryResult.NotFound, client().lookup("2000000000000"))
    }

    @Test
    fun `404 generico es un servidor sin inventario`() = runTest {
        respond(404, """{"detail":"Not Found"}""")
        val r = client().lookup("1") as InventoryResult.Failed
        assertEquals("El servidor no tiene inventario", r.message)
    }

    @Test
    fun `ajusta el stock con POST adjust`() = runTest {
        respond(200, item.replace("\"stock\":7", "\"stock\":6"))
        val r = client().adjust("2020000000020", -1) as InventoryResult.Found
        assertEquals(6, r.item.stock)
        val req = server.takeRequest()
        assertEquals("POST", req.method)
        assertEquals("/api/inventory/2020000000020/adjust", req.url.encodedPath)
        assertEquals("""{"delta":-1}""", req.body!!.utf8())
        assertTrue(req.headers["Content-Type"]!!.startsWith("application/json"))
    }

    @Test
    fun `409 es stock insuficiente con el stock actual`() = runTest {
        respond(409, """{"detail":"Stock insuficiente: hay 0 y se piden 1","stock":0}""")
        val r = client().adjust("X", -1) as InventoryResult.Rejected
        assertEquals("Stock insuficiente: hay 0 y se piden 1", r.message)
        assertEquals(0, r.stock)
    }

    @Test
    fun `token incorrecto y errores del servidor`() = runTest {
        respond(401, """{"detail":"Token no válido"}""")
        assertEquals(InventoryResult.Failed("Token no válido para el inventario"), client().lookup("1"))
        respond(503, """{"detail":"Inventario no disponible: sin psycopg"}""")
        assertEquals(InventoryResult.Failed("Inventario no disponible: sin psycopg"), client().lookup("1"))
        respond(500, "boom")
        assertEquals(InventoryResult.Failed("Error del servidor (HTTP 500)"), client().lookup("1"))
        respond(200, "<html>no es json</html>")
        assertEquals(InventoryResult.Failed("Respuesta no válida del servidor"), client().lookup("1"))
    }

    @Test
    fun `sin conexion es un fallo offline`() = runTest {
        val url = wsUrl()
        server.close() // nadie escucha en ese puerto
        val r = InventoryClient({ url }).lookup("1") as InventoryResult.Failed
        assertTrue(r.offline)
        assertEquals("Sin conexión con el servidor", r.message)
    }

    @Test
    fun `servidor que no responde`() = runTest {
        server.enqueue(MockResponse.Builder().body(item).headersDelay(2, TimeUnit.SECONDS).build())
        val http = OkHttpClient.Builder().readTimeout(200, TimeUnit.MILLISECONDS).build()
        val r = InventoryClient({ wsUrl() }, http).lookup("1") as InventoryResult.Failed
        assertTrue(r.offline)
        assertEquals("El servidor no responde", r.message)
    }

    @Test
    fun `URL que no es ws`() = runTest {
        assertEquals(InventoryResult.Failed("URL del servidor no válida"), InventoryClient({ "nada" }).lookup("1"))
    }
}
