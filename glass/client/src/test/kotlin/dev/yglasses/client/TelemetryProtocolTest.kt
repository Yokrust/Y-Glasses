package dev.yglasses.client

import dev.yglasses.core.ClientMessage
import dev.yglasses.core.ServerEvent
import dev.yglasses.core.TelemetryItem
import dev.yglasses.core.TelemetryLevel
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** Mensajes del HUD de telemetría: `telemetry`, `telemetry_snapshot`, `telemetry_acked` y `telemetry_ack`. */
class TelemetryProtocolTest {

    private fun parse(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject

    private val alert = TelemetryItem("a1", "yglass/alertas/nginx", TelemetryLevel.ALERT, "nginx caído", "web-2", 1_765_969_200_123)

    @Test
    fun `decodifica un evento tal como lo envía el servidor`() {
        val text = """{"type":"telemetry","id":"a1","topic":"yglass/alertas/nginx","level":"alert",
            "title":"nginx caído","text":"web-2","ts":1765969200123,"nuevo":"se ignora"}"""
        assertEquals(ServerEvent.Telemetry(alert), ProtocolCodec.decode(text))
    }

    @Test
    fun `evento en directo de una alerta ya vista que sigue activa`() {
        val text = """{"type":"telemetry","id":"a1","topic":"yglass/alertas/nginx","level":"alert",
            "title":"nginx caído","text":"web-2","ts":1765969200123,"acked":true}"""
        assertEquals(ServerEvent.Telemetry(alert.copy(acked = true)), ProtocolCodec.decode(text))
    }

    @Test
    fun `nivel desconocido o ausente es info`() {
        val e = ProtocolCodec.decode("""{"type":"telemetry","id":"x","level":"critico-nuevo","title":"t"}""")
        assertEquals(TelemetryLevel.INFO, (e as ServerEvent.Telemetry).item.level)
        assertEquals("", e.item.text)
    }

    @Test
    fun `snapshot con acked y un evento roto que se salta`() {
        val text = """{"type":"telemetry_snapshot","events":[
            {"id":"m1","topic":"yglass/metricas/cpu","level":"info","title":"CPU","text":"41 %","ts":1},
            {"topic":"sin id"},
            {"id":"a1","topic":"yglass/alertas/nginx","level":"alert","title":"nginx caído","text":"web-2","ts":1765969200123,"acked":true}
        ]}"""
        val snap = ProtocolCodec.decode(text) as ServerEvent.TelemetrySnapshot
        assertEquals(listOf("m1", "a1"), snap.items.map { it.id })
        assertEquals(alert.copy(acked = true), snap.items[1])
        assertEquals(false, snap.items[0].acked)
        assertEquals(ServerEvent.TelemetrySnapshot(emptyList()), ProtocolCodec.decode("""{"type":"telemetry_snapshot","events":[]}"""))
    }

    @Test
    fun `acked y ack`() {
        assertEquals(ServerEvent.TelemetryAcked("a1"), ProtocolCodec.decode("""{"type":"telemetry_acked","id":"a1"}"""))
        assertNull(ProtocolCodec.decode("""{"type":"telemetry_acked"}"""))
        assertEquals(parse("""{"type":"telemetry_ack","id":"a1"}"""), parse(ProtocolCodec.encode(ClientMessage.TelemetryAck("a1"))))
        assertEquals(ClientMessage.TelemetryAck("a1"), ProtocolCodec.decodeClient("""{"type":"telemetry_ack","id":"a1"}"""))
    }

    @Test
    fun `ida y vuelta de los eventos nuevos`() {
        val events = listOf(
            ServerEvent.Telemetry(alert),
            ServerEvent.TelemetrySnapshot(listOf(alert.copy(acked = true), alert.copy(id = "i", level = TelemetryLevel.WARN))),
            ServerEvent.TelemetryAcked("a1"),
        )
        for (e in events) assertEquals(e, ProtocolCodec.decode(ProtocolCodec.encodeServer(e)))
        // En el cable, `acked` solo aparece si es true, y los eventos del snapshot van sin `type`.
        val wire = parse(ProtocolCodec.encodeServer(ServerEvent.Telemetry(alert)))
        assertEquals(setOf("type", "id", "topic", "level", "title", "text", "ts"), wire.keys)
        val snapWire = ProtocolCodec.encodeServer(events[1])
        assertEquals(false, "\"type\":\"telemetry\"" in snapWire)
    }
}
