package dev.yglasses.app.teleprompter

import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Typeface
import android.text.SpannableString
import android.text.Spanned
import android.text.TextUtils
import android.text.style.ForegroundColorSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import dev.yglasses.app.R

/**
 * Capa del teleprompter sobre el HUD (fondo negro puro = transparente en el prisma).
 * Se crea por código para no tocar `activity_main.xml`; [MainActivity] la añade a la raíz.
 *
 * ```
 *  Cambio del filtro hidráulico                    35 %   ← cabecera (gris)
 *  y coloca tu candado de bloqueo.                        ← anterior (muy tenue)
 *  3. Abre la válvula de purga y                          ← actual (blanca; lo leído, gris)
 *  comprueba en el manómetro que la                       ← siguiente (atenuada)
 *  presión ha bajado a cero.                              ← después (más atenuada)
 *  ● siguiendo tu voz · toca para pausar                  ← estado
 * ```
 */
class TeleprompterView(context: Context) : LinearLayout(context) {

    private val density = resources.displayMetrics.density
    private val header = text(13f, R.color.hud_status_dim)
    private val meta = text(13f, R.color.hud_status_dim)
    private val rows = List(TeleprompterScreen.ROWS) { text(LINE_SP, R.color.hud_answer).apply { typeface = MEDIUM } }
    private val recDot = View(context).apply { setBackgroundResource(R.drawable.rec_dot) }
    private val status = text(11f, R.color.hud_status)
    private var pulse: ObjectAnimator? = null

    init {
        orientation = VERTICAL
        setBackgroundColor(color(R.color.hud_background))
        isClickable = true // que los toques no lleguen al HUD de debajo (los gestos van por la actividad)
        val h = dp(18)
        setPadding(h, dp(10), h, dp(8))
        layoutParams = FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)

        addView(LinearLayout(context).apply {
            orientation = HORIZONTAL
            addView(header, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
            addView(meta, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { marginStart = dp(12) })
        })
        val body = LinearLayout(context).apply {
            orientation = VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            rows.forEach { addView(it, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(3) }) }
        }
        addView(body, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
        addView(LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(recDot, LayoutParams(dp(7), dp(7)).apply { marginEnd = dp(6) })
            addView(status, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        })
        visibility = GONE
    }

    /** null = fuera del modo teleprompter (la capa se oculta). */
    fun render(s: TeleprompterScreen?) {
        if (s == null) {
            visibility = GONE
            setRecording(false)
            return
        }
        visibility = VISIBLE
        header.text = s.header
        meta.text = s.meta
        s.lines.forEachIndexed { i, line -> paint(rows[i], line) }
        status.text = s.status
        status.setTextColor(
            color(
                when (s.statusStyle) {
                    TeleStatus.OK -> R.color.hud_status
                    TeleStatus.PAUSED -> R.color.hud_transcript
                    TeleStatus.DIM -> R.color.hud_status_dim
                    TeleStatus.ERROR -> R.color.hud_error
                },
            ),
        )
        setRecording(s.recording)
    }

    /** Para animaciones al salir de primer plano. */
    fun stop() = setRecording(false)

    private fun paint(view: TextView, line: TeleLine) {
        val base = when {
            line.heading && line.role != LineRole.PREVIOUS -> HEADING
            else -> when (line.role) {
                LineRole.PREVIOUS -> 0xFF5A5A5A.toInt()
                LineRole.CURRENT -> 0xFFFFFFFF.toInt()
                LineRole.NEXT -> 0xFFA8A8A8.toInt()
                LineRole.LATER -> 0xFF707070.toInt()
                LineRole.ITEM -> 0xFF9A9A9A.toInt()
                LineRole.ITEM_SELECTED -> 0xFFFFFFFF.toInt()
                LineRole.MESSAGE -> 0xFF9A9A9A.toInt()
            }
        }
        view.setTextColor(base)
        val prefix = if (line.role == LineRole.ITEM_SELECTED) "▸ " else if (line.role == LineRole.ITEM) "   " else ""
        val text = prefix + line.text
        if (line.role == LineRole.CURRENT && line.readChars > 0) {
            val sp = SpannableString(text)
            sp.setSpan(ForegroundColorSpan(READ), 0, line.readChars.coerceAtMost(text.length), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            view.text = sp
        } else {
            view.text = text
        }
    }

    private fun setRecording(on: Boolean) {
        if (on) {
            recDot.visibility = VISIBLE
            if (pulse == null) {
                pulse = ObjectAnimator.ofFloat(recDot, View.ALPHA, 1f, 0.25f).apply {
                    duration = 900
                    repeatMode = ValueAnimator.REVERSE
                    repeatCount = ValueAnimator.INFINITE
                    start()
                }
            }
        } else {
            pulse?.cancel()
            pulse = null
            recDot.alpha = 1f
            recDot.visibility = GONE
        }
    }

    private fun text(sp: Float, colorRes: Int) = TextView(context).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
        setTextColor(color(colorRes))
        isSingleLine = true
        ellipsize = TextUtils.TruncateAt.END
        includeFontPadding = false
        typeface = Typeface.create("sans-serif", Typeface.NORMAL)
    }

    private fun color(res: Int) = ContextCompat.getColor(context, res)
    private fun dp(v: Int) = (v * density).toInt()

    private companion object {
        const val LINE_SP = 21f
        val MEDIUM: Typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        /** Lo ya leído de la línea actual: gris claro, para que el ojo vaya a lo que falta. */
        const val READ = 0xFF8C8C8C.toInt()
        /** Encabezados del guion: el ámbar de la transcripción. */
        const val HEADING = 0xFFFFBF3F.toInt()
    }
}
