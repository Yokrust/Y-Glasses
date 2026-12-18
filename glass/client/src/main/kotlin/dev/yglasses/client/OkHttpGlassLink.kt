package dev.yglasses.client

import dev.yglasses.core.BinaryKind
import dev.yglasses.core.ClientMessage
import dev.yglasses.core.ConnectionState
import dev.yglasses.core.GlassLink
import dev.yglasses.core.ServerEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import java.util.concurrent.TimeUnit
import java.util.logging.Level
import java.util.logging.Logger

/**
 * [GlassLink] sobre un WebSocket de OkHttp, según el protocolo v1 (`docs/protocolo.md`).
 *
 * Ciclo de vida de [connection]:
 * ```
 * Disconnected ─connect()→ Connecting ─(llega "ready")→ Connected(ready)
 *                              ▲                              │ corte / fallo
 *                              └──(espera backoff)── Reconnecting(attempt, delayMs, reason)
 * close() desde cualquier estado → Disconnected (y no se reintenta más)
 * ```
 * Solo se pasa a `Connected` al recibir `ready`, no al abrir el socket. El contador de intentos
 * vuelve a 0 cada vez que se recibe `ready`. Las conexiones muertas (Wi-Fi caído sin cierre limpio)
 * las detecta el ping de OkHttp: el cliente por defecto ([defaultHttpClient]) hace ping cada 15 s.
 *
 * Todos los métodos son thread-safe: se pueden llamar desde corrutinas o desde el hilo de UI. Ninguno
 * bloquea ni lanza excepciones por falta de conexión.
 *
 * Uso típico:
 * ```
 * val link = OkHttpGlassLink()
 * scope.launch { link.events.collect { event -> … } }
 * link.connect("ws://10.0.2.2:8000/ws")
 * link.send(ClientMessage.Hello(client = "glass-ee2", maxLines = 3, charsPerLine = 34))
 * link.sendFrame(jpeg); link.send(ClientMessage.ListenEnd)
 * link.close()
 * ```
 *
 * @param httpClient cliente OkHttp. Conviene que tenga `pingInterval` (ver [defaultHttpClient]):
 *   sin él, un corte de Wi-Fi puede tardar mucho en notarse.
 * @param scope ámbito donde se programan los reintentos. No se cancela en [close]: es de quien lo inyecta.
 * @param backoff política de esperas entre reintentos.
 * @param eventBufferCapacity eventos que [events] guarda si un colector va lento. Solo se pierden
 *   (los más antiguos) si se acumulan más que esto sin consumir.
 * @param log destino de los mensajes de diagnóstico (por defecto, `java.util.logging`, que en
 *   Android acaba en logcat). La app pasa uno que escribe en logcat con el tag `YG.Link`. Registra
 *   cada conexión conseguida (`Conectado a <url sin token> en N ms (intento k)`, medido desde que
 *   se abre el socket hasta el `ready`) y cada conexión perdida.
 */
class OkHttpGlassLink(
    private val httpClient: OkHttpClient = defaultHttpClient(),
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    private val backoff: Backoff = Backoff(),
    eventBufferCapacity: Int = DEFAULT_EVENT_BUFFER,
    private val log: (String) -> Unit = ::defaultLog,
) : GlassLink {

    private val lock = Any()

    private val _connection = MutableStateFlow<ConnectionState>(ConnectionState.Disconnected)
    override val connection: StateFlow<ConnectionState> = _connection.asStateFlow()

    private val _events = MutableSharedFlow<ServerEvent>(
        extraBufferCapacity = eventBufferCapacity,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    /**
     * Eventos del servidor en el orden en que llegan, incluido cada `ready`. Es un flujo caliente
     * sin repetición: un colector solo ve lo que llegue después de suscribirse. Tiene buffer de
     * `eventBufferCapacity`, así que un colector algo lento no pierde eventos.
     */
    override val events: SharedFlow<ServerEvent> = _events.asSharedFlow()

    // ---- estado protegido por [lock] -------------------------------------------------------

    /** URL actual, o null si no hay que estar conectado. */
    private var url: String? = null

    /** Identifica el socket vigente. Cualquier callback de un socket anterior se ignora. */
    private var generation = 0L
    private var socket: WebSocket? = null
    private var attempt = 0
    private var retryJob: Job? = null
    /** Cuándo se abrió el socket vigente (ms, reloj monótono), para medir lo que tarda el `ready`. */
    private var openedAtNanos = 0L

    // ---- API pública -----------------------------------------------------------------------

    /**
     * Conecta a [url] (`ws://` o `wss://`, con `?token=` si el servidor lo pide) y mantiene la
     * conexión viva, reconectando sola. Si ya había una conexión (a esta u otra URL), la cierra y
     * empieza de cero.
     */
    override fun connect(url: String) {
        val request = try {
            Request.Builder().url(url).build()
        } catch (e: IllegalArgumentException) {
            log("URL no válida: $url (${e.message})")
            throw e
        }
        synchronized(lock) {
            dropSocketLocked(code = NORMAL_CLOSURE, reason = "reconnect")
            this.url = url
            attempt = 0
            openLocked(request)
        }
    }

    /** Cierra la conexión, cancela cualquier reintento pendiente y deja el estado en `Disconnected`. */
    override fun close() {
        synchronized(lock) {
            dropSocketLocked(code = NORMAL_CLOSURE, reason = "bye")
            url = null
            attempt = 0
            _connection.value = ConnectionState.Disconnected
        }
    }

    /**
     * Envía un mensaje JSON. Devuelve false (y descarta el mensaje) si no hay conexión lista
     * (estado distinto de `Connected`) o si OkHttp no lo acepta porque el socket se está cerrando.
     */
    override fun send(message: ClientMessage): Boolean {
        val ws = connectedSocket() ?: return false
        return ws.send(ProtocolCodec.encode(message))
    }

    /** Envía una imagen JPEG con el prefijo [BinaryKind.JPEG]. Igual que [send] si no hay conexión. */
    override fun sendFrame(jpeg: ByteArray): Boolean = sendBinary(BinaryKind.JPEG, jpeg)

    /** Envía un trozo de audio PCM16 LE mono con el prefijo [BinaryKind.PCM16]. Igual que [send] si no hay conexión. */
    override fun sendAudio(pcm16: ByteArray): Boolean = sendBinary(BinaryKind.PCM16, pcm16)

    // ---- internos --------------------------------------------------------------------------

    private fun sendBinary(kind: Byte, payload: ByteArray): Boolean {
        val ws = connectedSocket() ?: return false
        val frame = ByteArray(payload.size + 1)
        frame[0] = kind
        payload.copyInto(frame, destinationOffset = 1)
        return ws.send(frame.toByteString())
    }

    private fun connectedSocket(): WebSocket? = synchronized(lock) {
        if (_connection.value is ConnectionState.Connected) socket else null
    }

    /** Cierra el socket vigente (si hay), invalida sus callbacks y cancela el reintento pendiente. */
    private fun dropSocketLocked(code: Int, reason: String) {
        generation++
        retryJob?.cancel()
        retryJob = null
        socket?.let { ws ->
            if (!ws.close(code, reason)) ws.cancel()
        }
        socket = null
    }

    private fun openLocked(request: Request) {
        val gen = ++generation
        openedAtNanos = System.nanoTime()
        _connection.value = ConnectionState.Connecting
        socket = httpClient.newWebSocket(request, Listener(gen))
    }

    private fun onReady(gen: Long, ready: ServerEvent.Ready) {
        synchronized(lock) {
            if (gen != generation) return
            if (_connection.value !is ConnectionState.Connected) {
                // Solo el primer ready del socket: el servidor contesta a `hello` con otro.
                val ms = (System.nanoTime() - openedAtNanos) / 1_000_000
                log("Conectado a ${url?.let(::withoutQuery)} en $ms ms (intento ${attempt + 1})")
            }
            attempt = 0
            _connection.value = ConnectionState.Connected(ready)
        }
    }

    /** El socket [gen] se ha perdido: programa un reintento si sigue siendo el vigente. */
    private fun onLost(gen: Long, reason: String?) {
        synchronized(lock) {
            if (gen != generation) return
            val target = url ?: return
            dropSocketLocked(code = GOING_AWAY, reason = "lost")
            attempt++
            val waitMs = backoff.delayFor(attempt)
            val retryGen = generation
            log("Conexión perdida ($reason); reintento $attempt en $waitMs ms")
            _connection.value = ConnectionState.Reconnecting(attempt, waitMs, reason)
            retryJob = scope.launch {
                delay(waitMs)
                synchronized(lock) {
                    if (retryGen != generation || url != target) return@launch
                    retryJob = null
                    openLocked(Request.Builder().url(target).build())
                }
            }
        }
    }

    private fun isCurrent(gen: Long): Boolean = synchronized(lock) { gen == generation }

    private inner class Listener(private val gen: Long) : WebSocketListener() {

        override fun onMessage(webSocket: WebSocket, text: String) {
            if (!isCurrent(gen)) return
            val event = ProtocolCodec.decode(text)
            if (event == null) {
                log("Mensaje del servidor ignorado (no se entiende): ${text.take(LOG_PREVIEW)}")
                return
            }
            if (event is ServerEvent.Ready) onReady(gen, event)
            _events.tryEmit(event)
        }

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
            log("Mensaje binario del servidor ignorado (${bytes.size} bytes)")
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(NORMAL_CLOSURE, null)
            onLost(gen, closeReason(code, reason))
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            onLost(gen, closeReason(code, reason))
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            val reason = when {
                response != null -> "HTTP ${response.code}"
                else -> t.message ?: t.javaClass.simpleName
            }
            onLost(gen, reason)
        }
    }

    companion object {
        /** Intervalo de ping recomendado para detectar cortes de Wi-Fi. */
        const val PING_INTERVAL_MS: Long = 15_000

        /** Capacidad por defecto del buffer de [events]. */
        const val DEFAULT_EVENT_BUFFER: Int = 1024

        private const val NORMAL_CLOSURE = 1000
        private const val GOING_AWAY = 1001
        private const val LOG_PREVIEW = 200

        private val logger: Logger = Logger.getLogger(OkHttpGlassLink::class.java.name)

        /**
         * Cliente OkHttp por defecto: ping cada [PING_INTERVAL_MS] (si no llega el pong, OkHttp da
         * el socket por muerto y se reconecta), conexión en 10 s y sin timeout de lectura (el
         * WebSocket puede estar callado mucho tiempo).
         */
        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .pingInterval(PING_INTERVAL_MS, TimeUnit.MILLISECONDS)
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .build()

        private fun defaultLog(message: String) = logger.log(Level.INFO, message)

        /** La URL sin `?token=…` ni otros parámetros, para no dejar el token en el log. */
        internal fun withoutQuery(url: String): String = url.substringBefore('?')

        private fun closeReason(code: Int, reason: String): String =
            if (reason.isBlank()) "cerrado ($code)" else "cerrado ($code: $reason)"
    }
}
