package dev.yglasses.scanner

import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder

/**
 * Qué significa el contenido de un código. Se obtiene con [classify] (o [ScanResult.content]).
 *
 * Orden de prioridad: configuración de Y-Glasses → Wi-Fi → URL → producto (EAN/UPC) → texto.
 */
sealed interface ScanContent {
    /** Nombre corto del tipo para el HUD y la voz ("Enlace", "Red Wi-Fi"…). */
    val kind: String

    /** Enlace http:// o https://. */
    data class Url(val url: String) : ScanContent {
        override val kind get() = "Enlace"
    }

    /** Configuración de Y-Glasses válida (ver [YGlassesConfig] para el formato). */
    data class Config(val config: YGlassesConfig) : ScanContent {
        override val kind get() = "Configuración Y-Glasses"
    }

    /** Parece una configuración de Y-Glasses (`yglasses://…`) pero no se puede usar. */
    data class InvalidConfig(val raw: String, val reason: String) : ScanContent {
        override val kind get() = "Configuración no válida"
    }

    /**
     * Red Wi-Fi en el formato `WIFI:T:WPA;S:<ssid>;P:<clave>;H:true;;` (el de los móviles).
     *
     * La clave no se guarda (solo si la hay): el HUD solo muestra la red y no hay forma de
     * aplicarla desde la app (ver `ScanCards` en :app).
     */
    data class Wifi(val ssid: String, val security: String?, val hasPassword: Boolean, val hidden: Boolean) : ScanContent {
        override val kind get() = "Red Wi-Fi"
    }

    /** Código de producto EAN-13, EAN-8 o UPC-A. [isbn] si es un EAN-13 de libro (978/979). */
    data class Product(val code: String, val format: ScanFormat) : ScanContent {
        val isbn: Boolean get() = format == ScanFormat.EAN_13 && (code.startsWith("978") || code.startsWith("979"))
        override val kind get() = if (isbn) "Libro (ISBN)" else "Producto"
    }

    /** Cualquier otra cosa. */
    data class Text(val text: String) : ScanContent {
        override val kind get() = "Texto"
    }

    companion object {
        /** Clasifica el contenido de un código leído en formato [format]. */
        fun classify(text: String, format: ScanFormat): ScanContent {
            val t = text.trim()
            if (t.startsWith(YGlassesConfig.SCHEME_PREFIX, ignoreCase = true)) {
                return YGlassesConfig.parse(t).fold(
                    onSuccess = { Config(it) },
                    onFailure = { InvalidConfig(t, it.message ?: "formato no válido") },
                )
            }
            if (t.startsWith("WIFI:", ignoreCase = true)) parseWifi(t)?.let { return it }
            if (isHttpUrl(t)) return Url(t)
            if (format.isProduct && t.all(Char::isDigit)) return Product(t, format)
            return Text(text)
        }

        private fun isHttpUrl(t: String): Boolean {
            if (!(t.startsWith("http://", ignoreCase = true) || t.startsWith("https://", ignoreCase = true))) return false
            if (t.any(Char::isWhitespace)) return false
            return runCatching { !URI(t).host.isNullOrBlank() }.getOrDefault(false)
        }

        /**
         * `WIFI:T:WPA;S:mi red;P:clave;H:false;;` en cualquier orden. `\` escapa `\ ; , : "`.
         * Devuelve null si no hay SSID.
         */
        internal fun parseWifi(t: String): Wifi? {
            val fields = HashMap<String, String>()
            val body = t.substring(5)
            var i = 0
            val cur = StringBuilder()
            var key: String? = null
            while (i < body.length) {
                val c = body[i]
                when {
                    c == '\\' && i + 1 < body.length -> { cur.append(body[i + 1]); i++ }
                    c == ':' && key == null -> { key = cur.toString().uppercase(); cur.clear() }
                    c == ';' -> {
                        key?.let { fields.putIfAbsent(it, cur.toString()) }
                        key = null
                        cur.clear()
                    }
                    else -> cur.append(c)
                }
                i++
            }
            key?.let { fields.putIfAbsent(it, cur.toString()) }
            val ssid = fields["S"]?.let(::unquote)?.takeIf { it.isNotEmpty() } ?: return null
            val security = fields["T"]?.takeIf { it.isNotBlank() && !it.equals("nopass", ignoreCase = true) }
            return Wifi(
                ssid = ssid,
                security = security,
                hasPassword = !fields["P"].isNullOrEmpty(),
                hidden = fields["H"].equals("true", ignoreCase = true),
            )
        }

        private fun unquote(s: String) = if (s.length >= 2 && s.startsWith('"') && s.endsWith('"')) s.substring(1, s.length - 1) else s
    }
}

/**
 * Configuración de Y-Glasses en un QR: el servidor al que se conectan las gafas.
 *
 * ## Formato
 *
 * ```
 * yglasses://config?server=<URL del servidor, codificada>[&token=<token, codificado>]
 * ```
 *
 * - `server` (obligatorio): URL `ws://` o `wss://` del WebSocket del servidor, codificada como
 *   componente de URL (`ws%3A%2F%2F192.168.1.50%3A8000%2Fws`). Puede llevar ya su `?token=`.
 * - `token` (opcional): token de acceso. Se añade a la URL como `?token=` (o `&token=` si ya
 *   tiene consulta), que es como lo espera el servidor. No puede ir a la vez dentro de `server`.
 * - El esquema y el host (`yglasses://config`) no distinguen mayúsculas; los parámetros
 *   desconocidos se ignoran (para poder ampliar el formato sin romper las gafas antiguas).
 *
 * Ejemplo: `yglasses://config?server=ws%3A%2F%2F192.168.1.50%3A8000%2Fws&token=abc123`
 * → las gafas usan `ws://192.168.1.50:8000/ws?token=abc123`.
 *
 * Para generar el QR: `glass/tools/config-qr.sh`. Se aplica en las gafas con el modo escaneo
 * (tap con dos dedos) y un tap de confirmación.
 */
data class YGlassesConfig(val server: String, val token: String? = null) {

    /** URL final que se guarda en las gafas: [server] con el token, si lo hay. */
    val serverUrl: String
        get() = if (token == null) server else server + (if ('?' in server) "&" else "?") + "token=" + enc(token)

    /** La URL para mostrar en el HUD, con el token tapado. */
    val displayUrl: String
        get() = TOKEN_IN_URL.replace(serverUrl) { "${it.groupValues[1]}token=••••" }

    /** Texto del QR. */
    fun toUri(): String = buildString {
        append(SCHEME_PREFIX).append("?server=").append(enc(server))
        token?.let { append("&token=").append(enc(it)) }
    }

    companion object {
        const val SCHEME_PREFIX = "yglasses://config"
        private val TOKEN_IN_URL = Regex("([?&])token=[^&#]*")

        /** Interpreta el texto de un QR; falla con un mensaje en español si no es válido. */
        fun parse(text: String): Result<YGlassesConfig> = runCatching {
            val t = text.trim()
            require(t.startsWith(SCHEME_PREFIX, ignoreCase = true)) { "no empieza por $SCHEME_PREFIX" }
            val rest = t.substring(SCHEME_PREFIX.length)
            require(rest.isEmpty() || rest.startsWith("?")) { "esperaba ?server= tras $SCHEME_PREFIX" }
            val params = rest.removePrefix("?").split('&').filter { it.isNotEmpty() }.associate { p ->
                val k = p.substringBefore('=')
                val v = if ('=' in p) p.substringAfter('=') else ""
                dec(k).lowercase() to dec(v)
            }
            val server = params["server"]?.trim().orEmpty()
            require(server.isNotEmpty()) { "falta el servidor" }
            require(isWsUrl(server)) { "el servidor debe ser ws:// o wss://" }
            val token = params["token"]?.trim()?.takeIf { it.isNotEmpty() }
            require(token == null || !TOKEN_IN_URL.containsMatchIn(server)) { "token repetido" }
            YGlassesConfig(server, token)
        }

        private fun isWsUrl(u: String): Boolean {
            val scheme = u.substringBefore("://", "").lowercase()
            if (scheme != "ws" && scheme != "wss") return false
            if (u.any(Char::isWhitespace)) return false
            return runCatching { !URI(u).host.isNullOrBlank() }.getOrDefault(false)
        }

        // Las sobrecargas con Charset son de Java 10 / API 33: en Android 8.1 solo existe la de String.
        private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8").replace("+", "%20")
        private fun dec(s: String): String = URLDecoder.decode(s, "UTF-8")
    }
}
