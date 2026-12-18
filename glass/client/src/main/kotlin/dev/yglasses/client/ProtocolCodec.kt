package dev.yglasses.client

import dev.yglasses.core.ClientMessage
import dev.yglasses.core.ListenMode
import dev.yglasses.core.ServerEvent
import dev.yglasses.core.TelemetryItem
import dev.yglasses.core.TelemetryLevel
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull

/**
 * Codificación JSON del protocolo v1 (ver `docs/protocolo.md`).
 *
 * - [encode]: [ClientMessage] → texto JSON, tal como lo espera el servidor (claves en snake_case,
 *   los campos opcionales a `null` se omiten).
 * - [decode]: texto JSON → [ServerEvent], o `null` si el mensaje no se entiende (JSON roto, tipo
 *   desconocido o faltan campos). Nunca lanza excepciones.
 *
 * [decodeClient] y [encodeServer] hacen el camino inverso; el cliente no los necesita, pero sirven
 * para tests y para servidores falsos.
 */
object ProtocolCodec {

    /** Instancia de Json usada para el protocolo: tolerante con claves nuevas, omite nulls. */
    val json: Json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
        encodeDefaults = true
        isLenient = false
    }

    // ---- gafas → servidor ----------------------------------------------------------------

    /** Codifica un mensaje de las gafas como texto JSON. */
    fun encode(message: ClientMessage): String = when (message) {
        is ClientMessage.Hello -> json.encodeToString(
            HelloWire.serializer(),
            HelloWire(
                client = message.client,
                hud = if (message.maxLines == null && message.charsPerLine == null) {
                    null
                } else {
                    HudWire(message.maxLines, message.charsPerLine)
                },
            ),
        )
        is ClientMessage.ListenStart -> json.encodeToString(
            ListenStartWire.serializer(),
            ListenStartWire(
                sampleRate = message.sampleRate,
                partial = message.partial.takeIf { it },
                mode = message.mode?.wire,
                windowMs = message.windowMs,
                partialIntervalMs = message.partialIntervalMs,
            ),
        )
        is ClientMessage.Ask -> json.encodeToString(AskWire.serializer(), AskWire(text = message.text))
        ClientMessage.ListenEnd -> bare("listen_end")
        ClientMessage.Cancel -> bare("cancel")
        ClientMessage.Ping -> bare("ping")
        ClientMessage.Reset -> bare("reset")
        is ClientMessage.TelemetryAck -> json.encodeToString(IdWire.serializer(), IdWire("telemetry_ack", message.id))
    }

    /**
     * Decodifica un mensaje de las gafas (lo que haría el servidor). Devuelve `null` si no se
     * entiende. Útil para tests y servidores falsos.
     */
    fun decodeClient(text: String): ClientMessage? = runCatchingDecode {
        val obj = parseObject(text) ?: return@runCatchingDecode null
        when (obj.type()) {
            "hello" -> json.decodeFromJsonElement<HelloWire>(obj).let {
                ClientMessage.Hello(it.client, it.hud?.maxLines, it.hud?.charsPerLine)
            }
            "listen_start" -> json.decodeFromJsonElement<ListenStartWire>(obj).let { w ->
                ClientMessage.ListenStart(
                    sampleRate = w.sampleRate ?: DEFAULT_SAMPLE_RATE,
                    partial = w.partial == true,
                    mode = w.mode?.let { m -> ListenMode.entries.firstOrNull { it.wire == m } },
                    windowMs = w.windowMs,
                    partialIntervalMs = w.partialIntervalMs,
                )
            }
            "listen_end" -> ClientMessage.ListenEnd
            "ask" -> ClientMessage.Ask(json.decodeFromJsonElement<AskWire>(obj).text)
            "cancel" -> ClientMessage.Cancel
            "ping" -> ClientMessage.Ping
            "reset" -> ClientMessage.Reset
            "telemetry_ack" -> ClientMessage.TelemetryAck(json.decodeFromJsonElement<IdWire>(obj).id)
            else -> null
        }
    }

    // ---- servidor → gafas ----------------------------------------------------------------

    /**
     * Decodifica un mensaje JSON del servidor.
     *
     * Devuelve `null` (sin lanzar) si el JSON está roto, el `type` es desconocido o faltan campos
     * obligatorios: quien llama decide si lo registra. Las claves que no conoce se ignoran, así
     * que el servidor puede añadir campos sin romper a las gafas.
     */
    fun decode(text: String): ServerEvent? = runCatchingDecode {
        val obj = parseObject(text) ?: return@runCatchingDecode null
        when (obj.type()) {
            "ready" -> json.decodeFromJsonElement<ReadyWire>(obj).let {
                ServerEvent.Ready(
                    session = it.session,
                    stt = it.stt,
                    vlm = it.vlm,
                    vision = it.vision,
                    maxLines = it.hud.maxLines ?: DEFAULT_MAX_LINES,
                    charsPerLine = it.hud.charsPerLine ?: DEFAULT_CHARS_PER_LINE,
                )
            }
            "transcript" -> ServerEvent.Transcript(json.decodeFromJsonElement<TextWire>(obj).text)
            "transcript_partial" -> json.decodeFromJsonElement<PartialWire>(obj).let {
                ServerEvent.TranscriptPartial(it.text, it.seq, it.audioMs, it.windowMs, it.sttMs)
            }
            "answer_delta" -> ServerEvent.AnswerDelta(json.decodeFromJsonElement<TextWire>(obj).text)
            "answer" -> json.decodeFromJsonElement<AnswerWire>(obj).let {
                ServerEvent.Answer(
                    text = it.text,
                    lines = it.lines,
                    usedImage = it.usedImage,
                    timings = it.timings.toMillisMap(),
                )
            }
            "error" -> json.decodeFromJsonElement<ErrorWire>(obj).let { ServerEvent.Error(it.code, it.message) }
            "pong" -> ServerEvent.Pong
            "telemetry" -> ServerEvent.Telemetry(json.decodeFromJsonElement<TelemetryWire>(obj).toItem())
            "telemetry_snapshot" -> ServerEvent.TelemetrySnapshot(
                // Un evento roto no tira el snapshot entero: se salta.
                json.decodeFromJsonElement<SnapshotWire>(obj).events.mapNotNull { element ->
                    runCatchingDecode { json.decodeFromJsonElement<TelemetryWire>(element).toItem() }
                },
            )
            "telemetry_acked" -> ServerEvent.TelemetryAcked(json.decodeFromJsonElement<IdWire>(obj).id)
            else -> null
        }
    }

    /** Codifica un evento del servidor como JSON (camino inverso de [decode]; para tests). */
    fun encodeServer(event: ServerEvent): String = when (event) {
        is ServerEvent.Ready -> json.encodeToString(
            ReadyWire.serializer(),
            ReadyWire(
                session = event.session,
                stt = event.stt,
                vlm = event.vlm,
                vision = event.vision,
                hud = HudWire(event.maxLines, event.charsPerLine),
            ),
        )
        is ServerEvent.Transcript -> json.encodeToString(TextWire.serializer(), TextWire("transcript", event.text))
        is ServerEvent.TranscriptPartial -> json.encodeToString(
            PartialWire.serializer(),
            PartialWire(
                text = event.text,
                seq = event.seq,
                audioMs = event.audioMs,
                windowMs = event.windowMs,
                sttMs = event.sttMs,
            ),
        )
        is ServerEvent.AnswerDelta -> json.encodeToString(TextWire.serializer(), TextWire("answer_delta", event.text))
        is ServerEvent.Answer -> json.encodeToString(
            AnswerWire.serializer(),
            AnswerWire(
                text = event.text,
                lines = event.lines,
                usedImage = event.usedImage,
                timings = JsonObject(event.timings.mapValues { JsonPrimitive(it.value) }),
            ),
        )
        is ServerEvent.Error -> json.encodeToString(ErrorWire.serializer(), ErrorWire(code = event.code, message = event.message))
        ServerEvent.Pong -> bare("pong")
        is ServerEvent.Telemetry -> json.encodeToString(TelemetryWire.serializer(), TelemetryWire.of(event.item))
        is ServerEvent.TelemetrySnapshot -> json.encodeToString(
            SnapshotWire.serializer(),
            SnapshotWire(events = event.items.map { json.encodeToJsonElement(TelemetryWire.serializer(), TelemetryWire.of(it, type = null)) }),
        )
        is ServerEvent.TelemetryAcked -> json.encodeToString(IdWire.serializer(), IdWire("telemetry_acked", event.id))
    }

    // ---- utilidades ----------------------------------------------------------------------

    private const val DEFAULT_SAMPLE_RATE = 16_000
    private const val DEFAULT_MAX_LINES = 3
    private const val DEFAULT_CHARS_PER_LINE = 34

    private fun bare(type: String): String = json.encodeToString(BareWire.serializer(), BareWire(type))

    private fun parseObject(text: String): JsonObject? = json.parseToJsonElement(text) as? JsonObject

    private fun JsonObject.type(): String? = (this["type"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

    /** `timings` es nombre → ms. Acepta enteros y decimales; ignora lo que no sea un número. */
    private fun JsonObject.toMillisMap(): Map<String, Long> = buildMap {
        for ((key, value) in this@toMillisMap) {
            val primitive = value as? JsonPrimitive ?: continue
            if (primitive.isString) continue
            val ms = primitive.longOrNull ?: primitive.doubleOrNull?.toLong() ?: continue
            put(key, ms)
        }
    }

    private inline fun <T> runCatchingDecode(block: () -> T?): T? = try {
        block()
    } catch (_: SerializationException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }
}

// ---- formas exactas del JSON en el cable (snake_case) -----------------------------------------

@Serializable
private data class BareWire(val type: String)

@Serializable
private data class HudWire(
    @SerialName("max_lines") val maxLines: Int? = null,
    @SerialName("chars_per_line") val charsPerLine: Int? = null,
)

@Serializable
private data class HelloWire(
    val type: String = "hello",
    val client: String,
    val hud: HudWire? = null,
)

@Serializable
private data class ListenStartWire(
    val type: String = "listen_start",
    @SerialName("sample_rate") val sampleRate: Int? = null,
    val partial: Boolean? = null,
    val mode: String? = null,
    @SerialName("window_ms") val windowMs: Int? = null,
    @SerialName("partial_interval_ms") val partialIntervalMs: Int? = null,
)

@Serializable
private data class AskWire(val type: String = "ask", val text: String)

@Serializable
private data class ReadyWire(
    val type: String = "ready",
    val session: String,
    val stt: String,
    val vlm: String,
    val vision: Boolean,
    val hud: HudWire = HudWire(),
)

@Serializable
private data class TextWire(val type: String, val text: String)

@Serializable
private data class PartialWire(
    val type: String = "transcript_partial",
    val text: String,
    val seq: Int = 0,
    @SerialName("audio_ms") val audioMs: Long = 0,
    @SerialName("window_ms") val windowMs: Long = 0,
    @SerialName("stt_ms") val sttMs: Long = 0,
)

@Serializable
private data class AnswerWire(
    val type: String = "answer",
    val text: String,
    val lines: List<String> = emptyList(),
    @SerialName("used_image") val usedImage: Boolean = false,
    val timings: JsonObject = JsonObject(emptyMap()),
)

@Serializable
private data class ErrorWire(val type: String = "error", val code: String, val message: String = "")

@Serializable
private data class IdWire(val type: String, val id: String)

/** Un evento de telemetría; en el snapshot va sin `type`. `acked` solo aparece si es true. */
@Serializable
private data class TelemetryWire(
    val type: String? = "telemetry",
    val id: String,
    val topic: String = "",
    val level: String? = null,
    val title: String = "",
    val text: String = "",
    val ts: Long = 0,
    val acked: Boolean? = null,
) {
    fun toItem() = TelemetryItem(id, topic, TelemetryLevel.fromWire(level), title, text, ts, acked == true)

    companion object {
        fun of(item: TelemetryItem, type: String? = "telemetry") = TelemetryWire(
            type = type,
            id = item.id,
            topic = item.topic,
            level = item.level.wire,
            title = item.title,
            text = item.text,
            ts = item.ts,
            acked = item.acked.takeIf { it },
        )
    }
}

@Serializable
private data class SnapshotWire(val type: String = "telemetry_snapshot", val events: List<JsonElement> = emptyList())
