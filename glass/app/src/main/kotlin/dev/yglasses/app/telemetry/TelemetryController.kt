package dev.yglasses.app.telemetry

import dev.yglasses.core.ClientMessage
import dev.yglasses.core.ConnectionState
import dev.yglasses.core.GlassLink
import dev.yglasses.core.ServerEvent
import dev.yglasses.core.TelemetryItem
import dev.yglasses.core.TelemetryLevel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** Lo que las gafas saben de la telemetría. Inmutable; lo calcula [TelemetryReducer]. */
data class TelemetryState(
    /** Último evento de cada tópico, ordenado por tópico: las filas del panel no bailan. */
    val items: List<TelemetryItem> = emptyList(),
    /** Alertas sin reconocer, de la más antigua a la más reciente: la cola del aviso superpuesto. */
    val alerts: List<TelemetryItem> = emptyList(),
    val connected: Boolean = false,
)

/** Transiciones puras de [TelemetryState] (se prueban en la JVM). */
object TelemetryReducer {
    /** Tópicos que se recuerdan (si hay más, se olvidan los de evento más antiguo). */
    const val MAX_TOPICS = 40

    /** Alertas pendientes como mucho (se descartan las más antiguas). */
    const val MAX_ALERTS = 20

    /**
     * Un evento en directo. Con un `id` ya conocido es la misma alerta que sigue activa (p. ej.
     * la CPU sigue alta): se actualiza en su sitio de la cola, sin volver a avisar.
     */
    fun event(s: TelemetryState, item: TelemetryItem): TelemetryState {
        val queued = s.alerts.indexOfFirst { it.id == item.id }
        val alerts = when {
            item.level != TelemetryLevel.ALERT || item.acked -> s.alerts.filter { it.id != item.id }
            queued >= 0 -> s.alerts.toMutableList().also { it[queued] = item }
            else -> (s.alerts + item).takeLast(MAX_ALERTS)
        }
        return s.copy(items = latestPerTopic(s.items.filter { it.topic != item.topic } + item), alerts = alerts)
    }

    /**
     * El snapshot del servidor SUSTITUYE al estado (al conectar o al volver de segundo plano).
     * [ackedLocally]: alertas que estas gafas ya reconocieron pero cuyo ack aún no llegó al servidor.
     */
    fun snapshot(s: TelemetryState, items: List<TelemetryItem>, ackedLocally: Set<String> = emptySet()): TelemetryState {
        val fixed = items.map { if (it.id in ackedLocally) it.copy(acked = true) else it }
        return s.copy(
            // associateBy se queda con el último de cada tópico (el snapshot va del más antiguo al más nuevo).
            items = latestPerTopic(fixed.associateBy { it.topic }.values.toList()),
            alerts = fixed.filter { it.level == TelemetryLevel.ALERT && !it.acked }.distinctBy { it.id }.takeLast(MAX_ALERTS),
        )
    }

    /** La alerta [id] está vista: sale de la cola y su fila del panel lo indica. */
    fun acked(s: TelemetryState, id: String): TelemetryState = s.copy(
        items = s.items.map { if (it.id == id) it.copy(acked = true) else it },
        alerts = s.alerts.filter { it.id != id },
    )

    private fun latestPerTopic(items: List<TelemetryItem>): List<TelemetryItem> {
        val kept = if (items.size <= MAX_TOPICS) items else items.sortedByDescending { it.ts }.take(MAX_TOPICS)
        return kept.sortedBy { it.topic }
    }
}

/**
 * Conexión propia de la telemetría: un [GlassLink] que solo escucha `telemetry`,
 * `telemetry_snapshot` y `telemetry_acked`, y envía `telemetry_ack`.
 *
 * Es independiente del asistente y del teleprompter (que pausan o cambian su conexión), así que
 * las alertas llegan en cualquier modo. [pause] la cierra al salir de primer plano (batería) sin
 * olvidar el estado; al volver, [resume] reconecta y el snapshot lo pone al día.
 *
 * Un ack sin conexión no se pierde: se guarda y se reenvía tras el siguiente snapshot.
 *
 * **Hilos:** [scope] debe ser de un solo hilo (el principal), como el de AssistantController.
 */
class TelemetryController(
    private val link: GlassLink,
    private val scope: CoroutineScope,
    private val log: (String) -> Unit = {},
) : AutoCloseable {

    private val _state = MutableStateFlow(TelemetryState())
    val state: StateFlow<TelemetryState> = _state.asStateFlow()

    private var url: String? = null
    private var jobs: List<Job> = emptyList()
    private val pendingAcks = LinkedHashSet<String>()

    val running: Boolean get() = jobs.isNotEmpty()

    /** Conecta a [url] (o cambia de servidor). No hace nada si ya está conectado a esa URL. */
    fun start(url: String) {
        if (running && url == this.url) return
        if (running) stopLink()
        this.url = url
        jobs = listOf(
            scope.launch { link.connection.collect { c -> _state.update { it.copy(connected = c is ConnectionState.Connected) } } },
            scope.launch { link.events.collect(::onEvent) },
        )
        runCatching { link.connect(url) }.onFailure { log("telemetría: no se pudo conectar a $url (${it.message})") }
    }

    /** Suelta la conexión (segundo plano). El estado se conserva hasta el próximo snapshot. */
    fun pause() = stopLink()

    /** Vuelve a conectar a la última URL. */
    fun resume() {
        url?.let(::start)
    }

    /** Reconoce una alerta: sale de la cola ya y se avisa al servidor (ahora o al reconectar). */
    fun ack(id: String) {
        _state.update { TelemetryReducer.acked(it, id) }
        if (!link.send(ClientMessage.TelemetryAck(id))) pendingAcks += id
    }

    override fun close() {
        stopLink()
        url = null
    }

    private fun stopLink() {
        jobs.forEach { it.cancel() }
        jobs = emptyList()
        link.close()
        _state.update { it.copy(connected = false) }
    }

    private fun onEvent(event: ServerEvent) {
        when (event) {
            is ServerEvent.Telemetry -> {
                val item = if (event.item.id in pendingAcks) event.item.copy(acked = true) else event.item
                _state.update { TelemetryReducer.event(it, item) }
            }
            is ServerEvent.TelemetrySnapshot -> {
                _state.update { TelemetryReducer.snapshot(it, event.items, pendingAcks) }
                pendingAcks.toList().forEach { id -> if (link.send(ClientMessage.TelemetryAck(id))) pendingAcks -= id }
            }
            is ServerEvent.TelemetryAcked -> {
                pendingAcks -= event.id
                _state.update { TelemetryReducer.acked(it, event.id) }
            }
            else -> Unit
        }
    }
}
