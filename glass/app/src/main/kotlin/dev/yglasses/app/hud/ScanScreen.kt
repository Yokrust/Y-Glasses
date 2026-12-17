package dev.yglasses.app.hud

import dev.yglasses.app.scan.Decoded
import dev.yglasses.app.scan.ScanState
import dev.yglasses.scanner.ScanContent
import kotlin.math.ceil

/**
 * Pantallas del modo escaneo (funciones puras, como [HudScreen.render]).
 *
 * - Buscando: "Escaneando…" arriba, retícula en el centro y cuenta atrás abajo a la derecha.
 * - Encontrado: arriba el formato y el tipo ("QR · Enlace"), en el cuerpo el contenido y abajo
 *   lo que hace el tap ("Tap para usar este servidor" si es una configuración de Y-Glasses).
 *
 * **Wi-Fi:** solo se muestra el nombre de la red y su seguridad (la clave nunca se pinta); no
 * se configura. Unirse a una red desde una app exige permisos de sistema en el Android actual:
 * desde Android 10, `WifiManager.addNetwork`/`enableNetwork` solo funcionan en apps de sistema o
 * propietarias del dispositivo (device owner), y el resto solo puede *sugerir* redes
 * (`WifiNetworkSuggestion`). En la Glass EE2 (Android 8.1) la API antigua aún responde con el
 * permiso CHANGE_WIFI_STATE, pero está obsoleta y cambiar la Wi-Fi del sistema es cosa de la
 * administración del dispositivo (MDM o Ajustes), no del asistente.
 */
object ScanScreen {
    const val SCANNING = "Escaneando…"
    const val NO_CAMERA = "Sin imagen de la cámara"
    const val APPLY_CONFIG = "Tap para usar este servidor"

    /** Pantalla del modo escaneo, o null si está apagado (se pinta el asistente). */
    fun render(state: ScanState, notice: Notice?, timeoutMs: Long = 20_000): HudScreen? {
        val base = when (state) {
            ScanState.Off, ScanState.TimedOut -> return null
            is ScanState.Scanning -> scanning(state, timeoutMs)
            is ScanState.Found -> found(state.decoded)
        }
        return if (notice == null) base else base.copy(
            top = notice.text,
            topStyle = if (notice.kind == Notice.Kind.WARN) TopStyle.NOTICE_WARN else TopStyle.NOTICE_INFO,
        )
    }

    private fun scanning(s: ScanState.Scanning, timeoutMs: Long): HudScreen {
        val left = ceil((timeoutMs - s.elapsedMs).coerceAtLeast(0) / 1000.0).toInt()
        return HudScreen(
            top = SCANNING,
            topStyle = TopStyle.NOTICE_INFO,
            body = if (s.cameraOk) "" else NO_CAMERA,
            bodyStyle = BodyStyle.HINT,
            status = "escaneo · ↓ salir",
            statusStyle = StatusStyle.DIM,
            recording = false,
            meta = "$left s",
            sceneKey = "scan:searching",
            reticle = true,
        )
    }

    private fun found(d: Decoded): HudScreen {
        val content = d.result.content
        val isConfig = content is ScanContent.Config
        return HudScreen(
            top = "${d.result.format.label} · ${content.kind}",
            topStyle = TopStyle.TRANSCRIPT,
            body = body(content),
            bodyStyle = if (content is ScanContent.InvalidConfig) BodyStyle.ERROR else BodyStyle.ANSWER,
            status = if (isConfig) "$APPLY_CONFIG · ↓ salir" else "tap: escanear otro · ↓ salir",
            statusStyle = StatusStyle.OK,
            recording = false,
            meta = "${d.totalMs} ms",
            sceneKey = "scan:found:${d.result.format}:${d.result.text.hashCode()}",
        )
    }

    /** Lo que se lee en el cuerpo (3 líneas como mucho; el TextView corta con "…"). */
    fun body(c: ScanContent): String = when (c) {
        is ScanContent.Url -> c.url.substringAfter("://")
        is ScanContent.Config -> c.config.displayUrl
        is ScanContent.InvalidConfig -> c.reason.replaceFirstChar(Char::uppercase)
        is ScanContent.Wifi -> buildString {
            append(c.ssid)
            append('\n')
            append(c.security?.let { "Seguridad $it" } ?: "Red abierta")
            if (c.hidden) append(" · oculta")
        }
        is ScanContent.Product -> c.code
        is ScanContent.Text -> HudText.wrap(c.text).joinToString("\n")
    }

    /** Frase corta para el TTS al encontrar un código. */
    fun speech(c: ScanContent): String = when (c) {
        is ScanContent.Config -> "Configuración de servidor. Toca para usarla."
        is ScanContent.Wifi -> "Red wifi ${c.ssid}"
        else -> c.kind
    }
}
