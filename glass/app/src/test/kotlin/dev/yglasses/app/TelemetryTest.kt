package dev.yglasses.app

import dev.yglasses.app.gesture.GlassGestureDetector
import dev.yglasses.app.gesture.HudAction
import dev.yglasses.app.telemetry.AlertOverlay
import dev.yglasses.app.telemetry.TelemetryController
import dev.yglasses.app.telemetry.TelemetryInput
import dev.yglasses.app.telemetry.TelemetryMode
import dev.yglasses.app.telemetry.TelemetryPanelScreen
import dev.yglasses.app.telemetry.TelemetryReducer
import dev.yglasses.app.telemetry.TelemetryState
import dev.yglasses.core.ClientMessage
import dev.yglasses.core.ConnectionState
import dev.yglasses.core.GlassLink
import dev.yglasses.core.HudState
import dev.yglasses.core.Phase
import dev.yglasses.core.ServerEvent
import dev.yglasses.core.TelemetryItem
import dev.yglasses.core.TelemetryLevel
import android.view.KeyEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneOffset

private const val T0 = 1_765_969_200_000L // 11:00:00 UTC

private fun item(id: String, topic: String, level: TelemetryLevel = TelemetryLevel.INFO, text: String = id, ts: Long = T0, acked: Boolean = false) =
    TelemetryItem(id, topic, level, title = topic.substringAfterLast('/'), text = text, ts = ts, acked = acked)

private class FakeLink : GlassLink {
    override val connection = MutableStateFlow<ConnectionState>(ConnectionState.Disconnected)
    override val events = MutableSharedFlow<ServerEvent>(extraBufferCapacity = 64)
    val sent = mutableListOf<ClientMessage>()
    var connects = 0
    var closes = 0
    override fun connect(url: String) { connects++ }
    override fun close() { closes++; connection.value = ConnectionState.Disconnected }
    override fun send(message: ClientMessage): Boolean {
        if (connection.value !is ConnectionState.Connected) return false
        sent += message
        return true
    }
    override fun sendFrame(jpeg: ByteArray) = false
    override fun sendAudio(pcm16: ByteArray) = false
    fun ready() { connection.value = ConnectionState.Connected(ServerEvent.Ready("s", "mock", "mock", false, 3, 34)) }
}

class TelemetryReducerTest {

    @Test
    fun `el panel guarda el ultimo de cada topico, ordenado por topico`() {
        var s = TelemetryState()
        s = TelemetryReducer.event(s, item("1", "m/disco"))
        s = TelemetryReducer.event(s, item("2", "m/cpu"))
        s = TelemetryReducer.event(s, item("3", "m/disco", TelemetryLevel.WARN))
        assertEquals(listOf("2", "3"), s.items.map { it.id })
        assertTrue(s.alerts.isEmpty())
    }

    @Test
    fun `las alertas se encolan una vez y salen al reconocerlas`() {
        var s = TelemetryState()
        val a = item("a", "alertas/x", TelemetryLevel.ALERT)
        s = TelemetryReducer.event(s, a)
        s = TelemetryReducer.event(s, a) // repetida (p. ej. snapshot + directo): no se duplica
        s = TelemetryReducer.event(s, item("b", "alertas/y", TelemetryLevel.ALERT))
        s = TelemetryReducer.event(s, item("c", "alertas/z", TelemetryLevel.ALERT, acked = true))
        assertEquals(listOf("a", "b"), s.alerts.map { it.id })
        s = TelemetryReducer.acked(s, "a")
        assertEquals(listOf("b"), s.alerts.map { it.id })
        assertTrue(s.items.first { it.id == "a" }.acked)
    }

    @Test
    fun `una alerta que sigue activa se actualiza en su sitio`() {
        var s = TelemetryState()
        s = TelemetryReducer.event(s, item("a", "m/cpu", TelemetryLevel.ALERT, text = "97"))
        s = TelemetryReducer.event(s, item("b", "alertas/x", TelemetryLevel.ALERT))
        s = TelemetryReducer.event(s, item("a", "m/cpu", TelemetryLevel.ALERT, text = "99"))
        assertEquals(listOf("a" to "99", "b" to "b"), s.alerts.map { it.id to it.text })
        // Reconocida en otra conexión y sigue alta: el servidor la manda con acked = true.
        s = TelemetryReducer.event(s, item("a", "m/cpu", TelemetryLevel.ALERT, text = "98", acked = true))
        assertEquals(listOf("b"), s.alerts.map { it.id })
        assertEquals("98", s.items.first { it.topic == "m/cpu" }.text)
    }

    @Test
    fun `el snapshot sustituye el estado y respeta los acks locales`() {
        var s = TelemetryReducer.event(TelemetryState(), item("viejo", "m/olvidado"))
        s = TelemetryReducer.snapshot(
            s,
            listOf(
                item("c1", "m/cpu", text = "10"),
                item("a1", "alertas/x", TelemetryLevel.ALERT),
                item("a2", "alertas/y", TelemetryLevel.ALERT, acked = true),
                item("a3", "alertas/z", TelemetryLevel.ALERT),
                item("c2", "m/cpu", text = "20"),
            ),
            ackedLocally = setOf("a3"),
        )
        assertEquals(listOf("a1", "a2", "a3", "c2"), s.items.map { it.id })
        assertEquals(listOf("a1"), s.alerts.map { it.id })
    }

    @Test
    fun `limita topicos y alertas`() {
        var s = TelemetryState()
        repeat(TelemetryReducer.MAX_TOPICS + 5) { i -> s = TelemetryReducer.event(s, item("$i", "t/$i", ts = T0 + i)) }
        assertEquals(TelemetryReducer.MAX_TOPICS, s.items.size)
        assertFalse(s.items.any { it.id == "0" }) // se olvida el más antiguo
        repeat(TelemetryReducer.MAX_ALERTS + 3) { i -> s = TelemetryReducer.event(s, item("a$i", "alertas/a$i", TelemetryLevel.ALERT)) }
        assertEquals(TelemetryReducer.MAX_ALERTS, s.alerts.size)
        assertEquals("a3", s.alerts.first().id)
    }
}

class TelemetryScreensTest {

    private val utc = ZoneOffset.UTC

    @Test
    fun `aviso con contador y voz corta`() {
        val alerts = listOf(item("a", "alertas/nginx", TelemetryLevel.ALERT, text = "web-2"), item("b", "alertas/disco", TelemetryLevel.ALERT))
        assertEquals(AlertOverlay("a", "nginx", "web-2", "1/2 · 11:00"), AlertOverlay.of(alerts, utc))
        assertEquals("11:00", AlertOverlay.of(alerts.take(1), utc)!!.meta)
        assertNull(AlertOverlay.of(emptyList(), utc))
        assertEquals("Alerta. nginx", AlertOverlay.speech(alerts[0]))
    }

    @Test
    fun `panel con ventana de 4 filas que sigue a la seleccion`() {
        val items = (1..6).map { item("$it", "t/$it") }
        val s = TelemetryState(items = items, connected = true)
        val first = TelemetryPanelScreen.render(s, null, utc)
        assertEquals(listOf("1", "2", "3", "4"), first.rows.map { it.title })
        assertTrue(first.rows[0].selected)
        assertEquals("1/6", first.meta)
        assertEquals("↓ cerrar · 11:00:00 · t/1", first.footer)
        val fifth = TelemetryPanelScreen.render(s, "t/5", utc)
        assertEquals(listOf("3", "4", "5", "6"), fifth.rows.map { it.title })
        assertEquals("5", fifth.rows.single { it.selected }.title)
        val last = TelemetryPanelScreen.render(s, "t/6", utc)
        assertEquals(listOf("3", "4", "5", "6"), last.rows.map { it.title })
    }

    @Test
    fun `panel vacio, sin conexion y alerta seleccionada`() {
        val empty = TelemetryPanelScreen.render(TelemetryState(), null, utc)
        assertEquals(TelemetryPanelScreen.EMPTY, empty.empty)
        assertEquals("sin conexión", empty.meta)
        val alert = TelemetryState(items = listOf(item("a", "alertas/x", TelemetryLevel.ALERT, text = "detalle largo")))
        val p = TelemetryPanelScreen.render(alert, null, utc)
        assertTrue(p.footerAlert && p.footer.startsWith("toca: vista"))
        assertEquals("detalle largo", p.detail)
    }

    @Test
    fun `gesto y tecla del panel`() {
        assertTrue(TelemetryInput.isPanelGesture(GlassGestureDetector.Gesture.TAP_AND_HOLD))
        assertFalse(TelemetryInput.isPanelGesture(GlassGestureDetector.Gesture.TAP))
        assertTrue(TelemetryInput.isPanelKey(KeyEvent.KEYCODE_M))
        assertFalse(TelemetryInput.isPanelKey(KeyEvent.KEYCODE_T))
    }

    @Test
    fun `tiempo de gracia tras una respuesta`() {
        assertEquals(3_000L, TelemetryMode.answerGraceMs(0))
        assertEquals(1_000L + 100 * 1_000L / 14, TelemetryMode.answerGraceMs(100))
        assertEquals(10_000L, TelemetryMode.answerGraceMs(10_000))
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class TelemetryModeTest {

    /** Con `backgroundScope`: los `stateIn` del modo viven hasta que acaba el test. */
    private class Rig(scope: CoroutineScope) {
        val link = FakeLink()
        val spoken = mutableListOf<String>()
        val controller = TelemetryController(link, scope)
        val mode = TelemetryMode(scope, controller, { spoken += it }, ZoneOffset.UTC)
        suspend fun emit(e: ServerEvent) = link.events.emit(e)
    }

    @Test
    fun `una alerta se superpone, suena una vez y el tap la reconoce`() = runTest(StandardTestDispatcher()) {
        val r = Rig(backgroundScope)
        r.mode.start("ws://x/ws")
        r.link.ready()
        runCurrent()
        r.emit(ServerEvent.TelemetrySnapshot(emptyList()))
        r.emit(ServerEvent.Telemetry(item("a", "alertas/nginx", TelemetryLevel.ALERT)))
        r.emit(ServerEvent.Telemetry(item("b", "alertas/disco", TelemetryLevel.ALERT)))
        r.emit(ServerEvent.Telemetry(item("i", "m/cpu"))) // info: solo panel, sin voz
        runCurrent()
        assertEquals("a", r.mode.overlay.value?.id)
        assertEquals(listOf("Alerta. nginx"), r.spoken)

        assertTrue(r.mode.onAction(HudAction.TAP))
        runCurrent()
        assertEquals(listOf(ClientMessage.TelemetryAck("a")), r.link.sent)
        assertEquals("b", r.mode.overlay.value?.id)
        assertEquals(listOf("Alerta. nginx", "Alerta. disco"), r.spoken)
        // El servidor confirma (a todas las conexiones): no cambia nada más.
        r.emit(ServerEvent.TelemetryAcked("a"))
        runCurrent()
        assertEquals("b", r.mode.overlay.value?.id)
        // Sin aviso a la vista ni panel, los gestos siguen al modo de debajo.
        r.emit(ServerEvent.TelemetryAcked("b"))
        runCurrent()
        assertNull(r.mode.overlay.value)
        assertFalse(r.mode.onAction(HudAction.TAP))
        assertFalse(r.mode.onAction(HudAction.DOWN))
        r.mode.close()
    }

    @Test
    fun `las alertas esperan a que acabe la pregunta y a leer la respuesta`() = runTest(StandardTestDispatcher()) {
        val r = Rig(backgroundScope)
        r.mode.start("ws://x/ws")
        r.link.ready()
        runCurrent()
        r.mode.onAssistant(HudState(phase = Phase.THINKING))
        r.emit(ServerEvent.Telemetry(item("a", "alertas/x", TelemetryLevel.ALERT)))
        runCurrent()
        assertNull(r.mode.overlay.value)
        assertTrue(r.spoken.isEmpty()) // no habla encima de la respuesta
        assertFalse(r.mode.onAction(HudAction.TAP)) // el tap sigue siendo del asistente

        r.mode.onAssistant(HudState(phase = Phase.ANSWER, answerLines = listOf("Una respuesta corta.")))
        advanceTimeBy(2_900)
        assertNull(r.mode.overlay.value)
        advanceTimeBy(200)
        assertEquals("a", r.mode.overlay.value?.id)
        assertEquals(1, r.spoken.size)

        // Nueva pregunta: el aviso se aparta otra vez sin perder la alerta.
        r.mode.onAssistant(HudState(phase = Phase.LISTENING))
        runCurrent()
        assertNull(r.mode.overlay.value)
        r.mode.onAssistant(HudState(phase = Phase.IDLE))
        runCurrent()
        assertEquals("a", r.mode.overlay.value?.id)
        assertEquals(1, r.spoken.size) // ya se anunció: no se repite
        r.mode.close()
    }

    @Test
    fun `panel - abrir, recorrer, reconocer y cerrar`() = runTest(StandardTestDispatcher()) {
        val r = Rig(backgroundScope)
        r.mode.start("ws://x/ws")
        r.link.ready()
        runCurrent()
        r.emit(
            ServerEvent.TelemetrySnapshot(
                listOf(
                    item("a", "alertas/x", TelemetryLevel.ALERT, acked = true),
                    item("c", "m/cpu"),
                    item("d", "m/disco", TelemetryLevel.WARN),
                ),
            ),
        )
        runCurrent()
        assertNull(r.mode.overlay.value) // alerta ya vista: no se superpone
        assertFalse(r.mode.onAction(HudAction.FORWARD))

        r.mode.togglePanel()
        runCurrent()
        assertEquals("x", r.mode.panel.value?.rows?.single { it.selected }?.title)
        assertTrue(r.mode.onAction(HudAction.FORWARD))
        assertTrue(r.mode.onAction(HudAction.FORWARD))
        assertTrue(r.mode.onAction(HudAction.FORWARD)) // ya en la última: se queda
        runCurrent()
        assertEquals("disco", r.mode.panel.value?.rows?.single { it.selected }?.title)
        assertTrue(r.mode.onAction(HudAction.SCAN)) // con el panel abierto no se cambia de modo
        assertTrue(r.mode.onAction(HudAction.BACKWARD))
        runCurrent()
        assertEquals("cpu", r.mode.panel.value?.rows?.single { it.selected }?.title)

        // Llega una alerta con el panel abierto: se superpone y el tap es para ella.
        r.emit(ServerEvent.Telemetry(item("z", "alertas/z", TelemetryLevel.ALERT)))
        runCurrent()
        assertEquals("z", r.mode.overlay.value?.id)
        assertTrue(r.mode.onAction(HudAction.TAP))
        runCurrent()
        assertEquals(listOf(ClientMessage.TelemetryAck("z")), r.link.sent)

        assertTrue(r.mode.onAction(HudAction.DOWN))
        runCurrent()
        assertNull(r.mode.panel.value)
        r.mode.togglePanel()
        runCurrent()
        assertEquals("cpu", r.mode.panel.value?.rows?.single { it.selected }?.title) // recuerda la selección
        r.mode.togglePanel()
        runCurrent()
        assertNull(r.mode.panel.value)
        r.mode.close()
    }

    @Test
    fun `tap en el panel reconoce la alerta seleccionada`() = runTest(StandardTestDispatcher()) {
        val r = Rig(backgroundScope)
        r.mode.start("ws://x/ws")
        r.link.ready()
        runCurrent()
        r.mode.onAssistant(HudState(phase = Phase.THINKING)) // aviso retenido: se reconoce desde el panel
        r.emit(ServerEvent.Telemetry(item("a", "alertas/x", TelemetryLevel.ALERT)))
        runCurrent()
        r.mode.togglePanel()
        runCurrent()
        assertTrue(r.mode.panel.value!!.footerAlert)
        assertTrue(r.mode.onAction(HudAction.TAP))
        runCurrent()
        assertEquals(listOf(ClientMessage.TelemetryAck("a")), r.link.sent)
        assertFalse(r.mode.panel.value!!.footerAlert)
        assertTrue(r.mode.state.value.alerts.isEmpty())
        r.mode.close()
    }

    @Test
    fun `segundo plano - suelta la conexion, guarda el ack y el snapshot pone al dia`() = runTest(StandardTestDispatcher()) {
        val r = Rig(backgroundScope)
        r.mode.start("ws://x/ws")
        r.link.ready()
        runCurrent()
        r.emit(ServerEvent.TelemetrySnapshot(listOf(item("c1", "m/cpu", text = "10"), item("a", "alertas/x", TelemetryLevel.ALERT))))
        runCurrent()
        assertEquals(1, r.spoken.size)

        r.mode.pause()
        runCurrent()
        assertEquals(1, r.link.closes)
        assertFalse(r.mode.state.value.connected)
        // Reconocida sin conexión: sale de la cola ya y el ack se envía al volver.
        assertTrue(r.mode.onAction(HudAction.TAP))
        runCurrent()
        assertTrue(r.link.sent.isEmpty())
        assertNull(r.mode.overlay.value)

        r.mode.resume()
        r.link.ready()
        runCurrent()
        assertEquals(2, r.link.connects)
        // El servidor aún no sabe del ack: la manda sin reconocer; no debe volver a salir.
        r.emit(
            ServerEvent.TelemetrySnapshot(
                listOf(
                    item("a", "alertas/x", TelemetryLevel.ALERT),
                    item("c2", "m/cpu", text = "55"),
                    item("b", "alertas/y", TelemetryLevel.ALERT),
                ),
            ),
        )
        runCurrent()
        assertEquals(listOf(ClientMessage.TelemetryAck("a")), r.link.sent)
        assertEquals("55", r.mode.state.value.items.first { it.topic == "m/cpu" }.text)
        assertEquals("b", r.mode.overlay.value?.id)
        assertEquals(listOf("Alerta. x", "Alerta. y"), r.spoken)
        r.mode.close()
        advanceUntilIdle()
    }

    @Test
    fun `cambiar de servidor reconecta y la misma url no`() = runTest(StandardTestDispatcher()) {
        val r = Rig(backgroundScope)
        r.mode.start("ws://a/ws")
        r.mode.start("ws://a/ws")
        assertEquals(1, r.link.connects)
        r.mode.start("ws://b/ws")
        assertEquals(2, r.link.connects)
        r.mode.resume() // ya en marcha: nada
        assertEquals(2, r.link.connects)
        r.mode.close()
        assertNotNull(r.mode.state.value)
    }
}
