package dev.yglasses.app.inventory

import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Ficha de un producto tal como la da `GET /api/inventory/{código}` (ver server/yglass_server/inventory.py). */
@Serializable
data class InventoryItem(
    val codigo: String,
    val nombre: String,
    val referencia: String = "",
    val ubicacion: String = "",
    val stock: Int = 0,
    @SerialName("stock_minimo") val stockMinimo: Int = 0,
    val notas: String = "",
    val actualizado: String = "",
)

/** Resultado de una petición al inventario. Nunca lanza: los fallos de red son [Failed]. */
sealed interface InventoryResult {
    data class Found(val item: InventoryItem) : InventoryResult

    /** 404: el código no está en el inventario. */
    data object NotFound : InventoryResult

    /** 409: el servidor rechaza el ajuste (el stock quedaría negativo). [stock] es el actual, si lo dice. */
    data class Rejected(val message: String, val stock: Int?) : InventoryResult

    /**
     * No se ha podido preguntar o la respuesta no sirve.
     * @property offline true si no se llega al servidor (sin red, apagado, tiempo agotado).
     */
    data class Failed(val message: String, val offline: Boolean = false) : InventoryResult
}

/** Lo que necesita la ficha del inventario. En la app es [InventoryClient]; en los tests, un doble. */
interface InventoryApi {
    suspend fun lookup(code: String): InventoryResult
    suspend fun adjust(code: String, delta: Int): InventoryResult
}

/**
 * Dirección de la API REST derivada de la URL del WebSocket que ya usan las gafas:
 * `ws` → `http`, `wss` → `https`, mismo host y puerto, el mismo `?token=` (que aquí se envía
 * como `Authorization: Bearer`, para que no quede en los registros de acceso) y, si la URL
 * termina en `/ws`, el mismo prefijo de ruta (por si el servidor va detrás de un proxy).
 *
 * `ws://192.168.1.50:8000/ws?token=abc` → `http://192.168.1.50:8000/api/inventory` + token `abc`.
 */
data class RestEndpoint(val base: HttpUrl, val token: String?) {
    fun item(code: String): HttpUrl = base.newBuilder().addPathSegment(code).build()
    fun adjust(code: String): HttpUrl = base.newBuilder().addPathSegment(code).addPathSegment("adjust").build()

    companion object {
        fun from(wsUrl: String): RestEndpoint? {
            val u = wsUrl.trim()
            val http = when {
                u.startsWith("ws://", ignoreCase = true) -> "http://" + u.substring(5)
                u.startsWith("wss://", ignoreCase = true) -> "https://" + u.substring(6)
                else -> return null
            }.toHttpUrlOrNull() ?: return null
            val segments = http.pathSegments.filter { it.isNotEmpty() }
            val prefix = if (segments.lastOrNull() == "ws") segments.dropLast(1) else emptyList()
            val base = HttpUrl.Builder()
                .scheme(http.scheme)
                .host(http.host)
                .port(http.port)
                .apply { (prefix + listOf("api", "inventory")).forEach(::addPathSegment) }
                .build()
            return RestEndpoint(base, http.queryParameter("token")?.takeIf { it.isNotEmpty() })
        }
    }
}

/**
 * Cliente REST del inventario con OkHttp. [serverUrl] da la URL actual del WebSocket (cambia si
 * el usuario escanea otra configuración), así que se lee en cada petición.
 *
 * Tiempos cortos: en planta es mejor un "sin conexión" a los pocos segundos que esperar.
 *
 * [log] recibe una línea por petición (C12; en la app, tag `YG.Inventory`):
 * `GET /api/inventory/8412345678905 → 200 en 48 ms (231 B)` o `… → fallo (SocketTimeoutException) en 5003 ms`.
 */
class InventoryClient(
    private val serverUrl: () -> String,
    private val http: OkHttpClient = defaultHttp(),
    private val log: (String) -> Unit = {},
) : InventoryApi {

    override suspend fun lookup(code: String): InventoryResult {
        val ep = RestEndpoint.from(serverUrl()) ?: return badUrl()
        return call(request(ep, ep.item(code)).get().build())
    }

    override suspend fun adjust(code: String, delta: Int): InventoryResult {
        val ep = RestEndpoint.from(serverUrl()) ?: return badUrl()
        val body = """{"delta":$delta}""".toRequestBody(JSON_TYPE)
        return call(request(ep, ep.adjust(code)).post(body).build())
    }

    private fun request(ep: RestEndpoint, url: HttpUrl): Request.Builder =
        Request.Builder().url(url).header("Accept", "application/json").apply {
            ep.token?.let { header("Authorization", "Bearer $it") }
        }

    private fun badUrl() = InventoryResult.Failed("URL del servidor no válida")

    private suspend fun call(request: Request): InventoryResult {
        val t0 = System.nanoTime()
        val what = "${request.method} ${request.url.encodedPath}"
        fun ms() = (System.nanoTime() - t0) / 1_000_000
        return try {
            http.newCall(request).await().use { r ->
                val text = r.body.string()
                log("$what → ${r.code} en ${ms()} ms (${text.toByteArray().size} B)")
                parse(r.code, text)
            }
        } catch (e: IOException) {
            log("$what → fallo (${e.javaClass.simpleName}) en ${ms()} ms")
            failed(e)
        }
    }

    private fun failed(e: IOException): InventoryResult =
        InventoryResult.Failed(
            when (e) {
                is SocketTimeoutException -> "El servidor no responde"
                is ConnectException, is UnknownHostException, is NoRouteToHostException -> "Sin conexión con el servidor"
                else -> "Error de red: ${e.message ?: e.javaClass.simpleName}"
            },
            offline = true,
        )

    private fun parse(code: Int, text: String): InventoryResult {
        return when (code) {
            in 200..299 -> try {
                InventoryResult.Found(JSON.decodeFromString(InventoryItem.serializer(), text))
            } catch (_: SerializationException) {
                InventoryResult.Failed("Respuesta no válida del servidor")
            } catch (_: IllegalArgumentException) {
                InventoryResult.Failed("Respuesta no válida del servidor")
            }
            // "Not Found" es el 404 genérico de FastAPI: un servidor sin /api/inventory (versión antigua).
            404 -> if (detail(text) == "Not Found") {
                InventoryResult.Failed("El servidor no tiene inventario")
            } else {
                InventoryResult.NotFound
            }
            409 -> InventoryResult.Rejected(detail(text) ?: "Stock insuficiente", field(text, "stock"))
            401, 403 -> InventoryResult.Failed("Token no válido para el inventario")
            503 -> InventoryResult.Failed(detail(text) ?: "Inventario no disponible")
            else -> InventoryResult.Failed("Error del servidor (HTTP $code)")
        }
    }

    companion object {
        private val JSON = Json { ignoreUnknownKeys = true; coerceInputValues = true }
        private val JSON_TYPE = "application/json; charset=utf-8".toMediaType()

        fun defaultHttp(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(3, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .writeTimeout(5, TimeUnit.SECONDS)
            .callTimeout(8, TimeUnit.SECONDS)
            .build()

        /** `detail` de un error de FastAPI, si es texto. */
        private fun detail(text: String): String? = runCatching {
            JSON.parseToJsonElement(text).jsonObject["detail"]?.jsonPrimitive?.contentOrNull
        }.getOrNull()?.takeIf { it.isNotBlank() }

        private fun field(text: String, name: String): Int? = runCatching {
            JSON.parseToJsonElement(text).jsonObject[name]?.jsonPrimitive?.intOrNull
        }.getOrNull()
    }
}

/** Ejecuta la llamada sin bloquear; cancelar la corrutina cancela la petición HTTP. */
private suspend fun Call.await(): Response = suspendCancellableCoroutine { cont ->
    enqueue(object : Callback {
        override fun onResponse(call: Call, response: Response) {
            cont.resume(response) { _, r, _ -> r.close() }
        }

        override fun onFailure(call: Call, e: IOException) {
            if (!cont.isCancelled) cont.resumeWithException(e)
        }
    })
    cont.invokeOnCancellation { cancel() }
}
