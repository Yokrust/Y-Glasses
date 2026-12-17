package dev.yglasses.client

import dev.yglasses.core.teleprompter.Script
import dev.yglasses.core.teleprompter.ScriptParagraph
import dev.yglasses.core.teleprompter.ScriptSource
import dev.yglasses.core.teleprompter.ScriptSummary
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Guiones del teleprompter por HTTP (`GET /api/scripts` y `/api/scripts/{id}`, ver
 * `server/yglass_server/teleprompter.py`).
 *
 * La URL se deduce de la del WebSocket: `ws://host:8000/ws?token=X` →
 * `http://host:8000/api/scripts?token=X` (`wss://` → `https://`). El token viaja igual que en
 * el WebSocket.
 */
class HttpScriptSource(
    serverUrl: String,
    private val http: OkHttpClient = defaultClient(),
) : ScriptSource {

    val baseUrl: HttpUrl = scriptsUrl(serverUrl)

    override suspend fun list(): List<ScriptSummary> =
        get(baseUrl, ListWire.serializer()).scripts.map { ScriptSummary(it.id, it.title, it.words, it.minutes) }

    override suspend fun load(id: String): Script {
        val url = baseUrl.newBuilder().addPathSegment(id).build()
        val w = get(url, ScriptWire.serializer())
        return Script(w.id, w.title, w.paragraphs.map { ScriptParagraph(it.text, it.heading) })
    }

    private suspend fun <T> get(url: HttpUrl, serializer: kotlinx.serialization.KSerializer<T>): T =
        withContext(Dispatchers.IO) {
            val request = Request.Builder().url(url).header("Accept", "application/json").build()
            try {
                http.newCall(request).execute().use { response ->
                    when (response.code) {
                        200 -> ProtocolCodec.json.decodeFromString(serializer, response.body.string())
                        401 -> throw IOException("token no válido")
                        404 -> throw IOException(
                            if (url.pathSegments.size > baseUrl.pathSegments.size) "no existe ese guion"
                            else "el servidor no tiene guiones (¿versión antigua?)",
                        )
                        else -> throw IOException("error del servidor (${response.code})")
                    }
                }
            } catch (e: SerializationException) {
                throw IOException("respuesta no válida del servidor", e)
            }
        }

    companion object {
        /** `ws(s)://host[:puerto]/ruta/ws?query` → `http(s)://host[:puerto]/ruta/api/scripts?query`. */
        fun scriptsUrl(serverUrl: String): HttpUrl {
            val u = serverUrl.trim()
            val http = when {
                u.startsWith("ws://", ignoreCase = true) -> "http://" + u.substring(5)
                u.startsWith("wss://", ignoreCase = true) -> "https://" + u.substring(6)
                else -> u
            }
            val parsed = http.toHttpUrlOrNull() ?: throw IllegalArgumentException("URL no válida: $serverUrl")
            val segments = parsed.pathSegments.filter { it.isNotEmpty() }.toMutableList()
            if (segments.lastOrNull() == "ws") segments.removeAt(segments.lastIndex)
            val b = parsed.newBuilder().encodedPath("/")
            for (s in segments + listOf("api", "scripts")) b.addPathSegment(s)
            return b.build()
        }

        fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .build()
    }
}

@Serializable
private data class SummaryWire(val id: String, val title: String, val words: Int = 0, val minutes: Double = 0.0)

@Serializable
private data class ListWire(val scripts: List<SummaryWire> = emptyList())

@Serializable
private data class ParagraphWire(val text: String, val heading: Boolean = false)

@Serializable
private data class ScriptWire(val id: String, val title: String, val paragraphs: List<ParagraphWire> = emptyList())
