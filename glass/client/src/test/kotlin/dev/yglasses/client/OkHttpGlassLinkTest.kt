package dev.yglasses.client

import dev.yglasses.core.BinaryKind
import dev.yglasses.core.ClientMessage
import dev.yglasses.core.ConnectionState
import dev.yglasses.core.ServerEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import java.util.Collections
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class OkHttpGlassLinkTest {

    private val ready = ServerEvent.Ready("s1", "mock", "mock", vision = true, maxLines = 3, charsPerLine = 34)

    private lateinit var server: MockWebServer
    private lateinit var scope: CoroutineScope
    private lateinit var link: OkHttpGlassLink

    /** Sockets del lado servidor, en el orden en que se abren. */
    private val serverSockets = LinkedBlockingQueue<WebSocket>()
    private val serverTexts = LinkedBlockingQueue<String>()
    private val serverBinaries = LinkedBlockingQueue<ByteString>()

    /** Lado servidor de un WebSocket: guarda lo que recibe y, si [sendReady], saluda con `ready`. */
    private inner class ServerSide(private val sendReady: Boolean) : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            if (sendReady) webSocket.send(ProtocolCodec.encodeServer(ready))
            serverSockets.add(webSocket)
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            serverTexts.add(text)
        }

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
            serverBinaries.add(bytes)
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(1000, null)
        }
    }

    private fun enqueueUpgrade(sendReady: Boolean = true) {
        server.enqueue(MockResponse.Builder().webSocketUpgrade(ServerSide(sendReady)).build())
    }

    private fun url(): String = server.url("/ws").toString().replaceFirst("http", "ws")

    @BeforeTest
    fun setUp() {
        server = MockWebServer()
        server.start()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        link = OkHttpGlassLink(
            httpClient = OkHttpClient.Builder().pingInterval(1, TimeUnit.SECONDS).build(),
            scope = scope,
            backoff = Backoff(initialMs = 200, maxMs = 800, jitter = 0.0),
        )
    }

    @AfterTest
    fun tearDown() {
        link.close()
        scope.cancel()
        server.close()
    }

    private fun <T> await(block: suspend CoroutineScope.() -> T): T = runBlocking { withTimeout(5_000) { block() } }

    private fun awaitConnected(): ConnectionState.Connected = await {
        link.connection.first { it is ConnectionState.Connected } as ConnectionState.Connected
    }

    private fun nextServerSocket(): WebSocket =
        assertNotNull(serverSockets.poll(5, TimeUnit.SECONDS), "el servidor no recibió conexión")

    // ---- tests -----------------------------------------------------------------------------

    @Test
    fun `empieza desconectado y send devuelve false`() {
        assertEquals(ConnectionState.Disconnected, link.connection.value)
        assertFalse(link.send(ClientMessage.Ping))
        assertFalse(link.sendFrame(byteArrayOf(1, 2, 3)))
        assertFalse(link.sendAudio(byteArrayOf(1, 2, 3)))
    }

    @Test
    fun `pasa por Connecting y solo llega a Connected al recibir ready`() {
        enqueueUpgrade(sendReady = false)
        link.connect(url())
        assertEquals(ConnectionState.Connecting, link.connection.value)

        val serverWs = nextServerSocket()
        // El socket está abierto pero todavía no hay ready: sigue en Connecting y no se puede enviar.
        Thread.sleep(200)
        assertEquals(ConnectionState.Connecting, link.connection.value)
        assertFalse(link.send(ClientMessage.Ping))

        serverWs.send(ProtocolCodec.encodeServer(ready))
        assertEquals(ready, awaitConnected().ready)
        assertTrue(link.send(ClientMessage.Ping))
        assertEquals("""{"type":"ping"}""", serverTexts.poll(5, TimeUnit.SECONDS))
    }

    @Test
    fun `registra la conexion conseguida con los ms y el intento, sin el token`() {
        val logs = java.util.concurrent.LinkedBlockingQueue<String>()
        val logged = OkHttpGlassLink(
            httpClient = OkHttpClient.Builder().build(),
            scope = scope,
            backoff = Backoff(initialMs = 100, maxMs = 100, jitter = 0.0),
            log = { logs += it },
        )
        try {
            server.enqueue(MockResponse.Builder().code(503).build()) // primer intento falla
            enqueueUpgrade()
            logged.connect(url() + "?token=secreto")
            await { logged.connection.first { it is ConnectionState.Connected } }
            val lines = generateSequence { logs.poll() }.toList()
            assertTrue(lines.any { it.startsWith("Conexión perdida (HTTP 503); reintento 1") }, lines.toString())
            val ok = lines.single { it.startsWith("Conectado a ") }
            assertTrue(Regex("""Conectado a ws://[^ ?]+/ws en \d+ ms \(intento 2\)""").matches(ok), ok)
            assertFalse("secreto" in lines.joinToString())
        } finally {
            logged.close()
        }
    }

    @Test
    fun `transcript, answer_delta y answer llegan a events en orden`() {
        enqueueUpgrade()
        val sent = listOf(
            ServerEvent.Transcript("¿qué es esto?"),
            ServerEvent.AnswerDelta("Es una "),
            ServerEvent.AnswerDelta("taza."),
            ServerEvent.Answer("Es una taza.", listOf("Es una taza."), true, mapOf("total_ms" to 900L)),
        )
        val received = runBlocking {
            withTimeout(5_000) {
                val collected = async(Dispatchers.Default) { link.events.take(1 + sent.size).toList() }
                delay(50) // deja que el colector se suscriba antes de conectar
                link.connect(url())
                val serverWs = nextServerSocket()
                link.connection.first { it is ConnectionState.Connected }
                sent.forEach { serverWs.send(ProtocolCodec.encodeServer(it)) }
                collected.await()
            }
        }
        assertEquals(listOf<ServerEvent>(ready) + sent, received)
    }

    @Test
    fun `colector lento no pierde eventos`() {
        enqueueUpgrade()
        val n = 300
        val received = runBlocking {
            withTimeout(10_000) {
                val collected = async(Dispatchers.Default) {
                    link.events.take(1 + n).map { delay(1); it }.toList()
                }
                delay(50)
                link.connect(url())
                val serverWs = nextServerSocket()
                link.connection.first { it is ConnectionState.Connected }
                repeat(n) { serverWs.send(ProtocolCodec.encodeServer(ServerEvent.AnswerDelta("$it"))) }
                collected.await()
            }
        }
        assertEquals((0 until n).map { ServerEvent.AnswerDelta("$it") }, received.drop(1))
    }

    @Test
    fun `mensajes rotos o desconocidos se ignoran sin cortar la conexion`() {
        enqueueUpgrade()
        link.connect(url())
        val serverWs = nextServerSocket()
        awaitConnected()
        val received = runBlocking {
            withTimeout(5_000) {
                val collected = async(Dispatchers.Default) { link.events.first() }
                delay(50)
                serverWs.send("esto no es json")
                serverWs.send("""{"type":"futuro","x":1}""")
                serverWs.send("""{"type":"answer"}""")
                serverWs.send(ProtocolCodec.encodeServer(ServerEvent.Pong))
                collected.await()
            }
        }
        assertEquals(ServerEvent.Pong, received)
        assertIs<ConnectionState.Connected>(link.connection.value)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `los binarios llevan el prefijo de tipo`() {
        enqueueUpgrade()
        link.connect(url())
        awaitConnected()

        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0x10, 0x20)
        val pcm = byteArrayOf(0x00, 0x7F, 0x80.toByte(), 0x01)
        assertTrue(link.sendFrame(jpeg))
        assertTrue(link.sendAudio(pcm))
        assertTrue(link.sendFrame(ByteArray(0)))

        val frame = assertNotNull(serverBinaries.poll(5, TimeUnit.SECONDS)).toByteArray()
        assertEquals(BinaryKind.JPEG, frame[0])
        assertContentEquals(jpeg, frame.copyOfRange(1, frame.size))

        val audio = assertNotNull(serverBinaries.poll(5, TimeUnit.SECONDS)).toByteArray()
        assertEquals(BinaryKind.PCM16, audio[0])
        assertContentEquals(pcm, audio.copyOfRange(1, audio.size))

        assertContentEquals(byteArrayOf(BinaryKind.JPEG), assertNotNull(serverBinaries.poll(5, TimeUnit.SECONDS)).toByteArray())
    }

    @Test
    fun `send codifica el JSON del protocolo`() {
        enqueueUpgrade()
        link.connect(url())
        awaitConnected()
        assertTrue(link.send(ClientMessage.Hello("glass-ee2", 3, 34)))
        assertTrue(link.send(ClientMessage.ListenStart()))
        assertEquals(ClientMessage.Hello("glass-ee2", 3, 34), ProtocolCodec.decodeClient(serverTexts.poll(5, TimeUnit.SECONDS)!!))
        assertEquals(ClientMessage.ListenStart(16_000), ProtocolCodec.decodeClient(serverTexts.poll(5, TimeUnit.SECONDS)!!))
    }

    @Test
    fun `reconecta sola cuando el servidor corta`() {
        enqueueUpgrade()
        enqueueUpgrade()
        link.connect(url())
        val first = nextServerSocket()
        awaitConnected()

        first.close(1001, "reinicio")
        val reconnecting = await {
            link.connection.first { it is ConnectionState.Reconnecting } as ConnectionState.Reconnecting
        }
        assertEquals(1, reconnecting.attempt)
        assertEquals(200, reconnecting.delayMs)
        assertTrue(reconnecting.reason!!.contains("1001"), reconnecting.reason)
        assertFalse(link.send(ClientMessage.Ping))

        nextServerSocket()
        awaitConnected()
        assertEquals(2, server.requestCount)
        assertTrue(link.send(ClientMessage.Ping))
    }

    @Test
    fun `el backoff crece con cada fallo y se reinicia al recibir ready`() {
        server.enqueue(MockResponse.Builder().code(503).build())
        server.enqueue(MockResponse.Builder().code(503).build())
        enqueueUpgrade()
        enqueueUpgrade()

        val seen = Collections.synchronizedList(mutableListOf<ConnectionState.Reconnecting>())
        val watcher = scope.async {
            link.connection.collect { if (it is ConnectionState.Reconnecting) seen.add(it) }
        }
        link.connect(url())
        // Dos fallos (HTTP 503): intentos 1 y 2, con 200 y 400 ms.
        val firstServer = nextServerSocket()
        awaitConnected()
        await { while (seen.size < 2) delay(10) }
        assertEquals(listOf(1 to 200L, 2 to 400L), seen.map { it.attempt to it.delayMs })
        assertEquals("HTTP 503", seen[0].reason)

        // Tras recibir ready, el siguiente corte vuelve a empezar desde el intento 1.
        firstServer.close(1001, "reinicio")
        await { while (seen.size < 3) delay(10) }
        assertEquals(1 to 200L, seen[2].attempt to seen[2].delayMs)
        nextServerSocket()
        awaitConnected()
        watcher.cancel()
    }

    @Test
    fun `close detiene la reconexion`() {
        enqueueUpgrade()
        enqueueUpgrade()
        link.connect(url())
        val first = nextServerSocket()
        awaitConnected()

        first.close(1001, "reinicio")
        await { link.connection.first { it is ConnectionState.Reconnecting } }
        link.close()
        assertEquals(ConnectionState.Disconnected, link.connection.value)

        // Espera más que el backoff: no debe haber un segundo intento.
        Thread.sleep(800)
        assertEquals(ConnectionState.Disconnected, link.connection.value)
        assertEquals(1, server.requestCount)
        assertFalse(link.send(ClientMessage.Ping))
    }

    @Test
    fun `close con la conexion abierta cierra el socket y no reconecta`() {
        enqueueUpgrade()
        enqueueUpgrade()
        link.connect(url())
        nextServerSocket()
        awaitConnected()

        link.close()
        assertEquals(ConnectionState.Disconnected, link.connection.value)
        assertFalse(link.send(ClientMessage.Ping))
        Thread.sleep(800)
        assertEquals(ConnectionState.Disconnected, link.connection.value)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `se puede volver a conectar despues de close`() {
        enqueueUpgrade()
        enqueueUpgrade()
        link.connect(url())
        awaitConnected()
        link.close()

        link.connect(url())
        awaitConnected()
        assertEquals(2, server.requestCount)
        assertTrue(link.send(ClientMessage.Ping))
    }

    @Test
    fun `envios concurrentes desde varios hilos`() {
        enqueueUpgrade()
        link.connect(url())
        awaitConnected()
        val threads = (0 until 8).map { t ->
            Thread { repeat(50) { i -> assertTrue(link.sendAudio(byteArrayOf(t.toByte(), i.toByte()))) } }
        }
        threads.forEach(Thread::start)
        threads.forEach(Thread::join)
        val got = (0 until 400).map { assertNotNull(serverBinaries.poll(5, TimeUnit.SECONDS)).toByteArray() }
        assertTrue(got.all { it.size == 3 && it[0] == BinaryKind.PCM16 })
        assertEquals(400, got.map { it[1] to it[2] }.toSet().size)
    }
}
