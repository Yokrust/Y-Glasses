package dev.yglasses.app.measure

import android.graphics.Typeface
import android.os.Build
import android.text.TextPaint
import android.util.Log
import android.widget.TextView
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.floor

/** Lo que cabe en la respuesta del HUD con la letra actual (lo que se envía en `hello`). */
data class HudSize(val maxLines: Int, val charsPerLine: Int, val widthPx: Int, val textPx: Float)

/**
 * Mide cuántas líneas y caracteres por línea caben en la respuesta del HUD (C14), con la fuente
 * y el tamaño reales de la vista, para enviarlo en `hello`: así el servidor corta bien las
 * respuestas aunque se cambie la letra en `dimens.xml` (prueba T14) o la app corra en un
 * teléfono con otra pantalla.
 *
 * La actividad llama a [update] cuando la vista tiene tamaño; el asistente espera a [await] al
 * conectar. Es estado del proceso: la vista se mide una vez y vale para todas las conexiones.
 */
object HudMetrics {

    /**
     * Texto de muestra para la anchura media de un carácter: español corriente, con tildes,
     * espacios y puntuación, como las respuestas del modelo.
     */
    const val SAMPLE = "Una taza de café sobre una mesa de madera, junto a un portátil abierto y dos libros."

    private val _size = MutableStateFlow<HudSize?>(null)
    val size: StateFlow<HudSize?> = _size.asStateFlow()

    /**
     * Margen sobre la anchura media de un carácter: una línea con más letras anchas (m, w,
     * mayúsculas, cifras) que la muestra no debe obligar a reducir la letra. Con la letra de
     * `dimens.xml` en el emulador (586 px, 31,5 px) da 38 caracteres en vez de 42.
     */
    const val WIDE_TEXT_MARGIN = 1.08f

    /**
     * Caracteres que caben en [availablePx] si [sampleChars] caracteres de texto normal ocupan
     * [sampleWidthPx], con el margen [WIDE_TEXT_MARGIN]. Se redondea hacia abajo: mejor una
     * línea algo corta que una cortada.
     */
    fun charsPerLine(availablePx: Int, sampleWidthPx: Float, sampleChars: Int): Int {
        require(availablePx > 0 && sampleWidthPx > 0 && sampleChars > 0) { "medidas inválidas" }
        return floor(availablePx / (sampleWidthPx / sampleChars * WIDE_TEXT_MARGIN)).toInt()
    }

    /**
     * Mide [body] (la vista de la respuesta) con la letra de las respuestas: [typeface] y su
     * tamaño máximo [maxTextPx] (el que usa si no tiene que reducirlo). La vista cambia de letra
     * según lo que muestre (avisos, errores), así que no se usa la que tenga en ese momento.
     * Devuelve null si la vista aún no tiene tamaño.
     */
    fun measure(body: TextView, maxTextPx: Float, typeface: Typeface): HudSize? {
        val width = body.width - body.totalPaddingLeft - body.totalPaddingRight
        if (width <= 0) return null
        val paint = TextPaint(body.paint).apply {
            textSize = maxTextPx
            this.typeface = typeface
        }
        val chars = charsPerLine(width, paint.measureText(SAMPLE), SAMPLE.length)
        return HudSize(maxLines = body.maxLines.coerceIn(1, 8), charsPerLine = chars, widthPx = width, textPx = maxTextPx)
    }

    /** Publica una medida nueva (y la registra si cambia). */
    fun update(size: HudSize?) {
        if (size == null || size == _size.value) return
        _size.value = size
        Log.i(
            YgLog.HUD,
            "respuesta del HUD: ${size.maxLines} líneas × ${size.charsPerLine} caracteres " +
                "(${size.widthPx} px de ancho, letra de ${"%.1f".format(java.util.Locale.ROOT, size.textPx)} px)",
        )
    }

    /** Espera a que la vista esté medida, hasta [timeoutMs]; null si no llega a tiempo. */
    suspend fun await(timeoutMs: Long): HudSize? = withTimeoutOrNull(timeoutMs) { size.filterNotNull().first() }

    /** Nombre del cliente para `hello`: `glass-ee2/0.1.0` en las gafas, `android/0.1.0 (modelo)` en otro sitio. */
    fun clientName(versionName: String): String =
        if (Build.MODEL.orEmpty().contains("Glass", ignoreCase = true)) "glass-ee2/$versionName"
        else "android/$versionName (${Build.MODEL})"
}
