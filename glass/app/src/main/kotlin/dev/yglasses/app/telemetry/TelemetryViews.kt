package dev.yglasses.app.telemetry

import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextUtils
import android.text.style.ForegroundColorSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import dev.yglasses.app.R
import dev.yglasses.core.TelemetryLevel

/*
 * Capas de la telemetría sobre el HUD (y sobre el teleprompter). Se crean por código, como
 * TeleprompterView, para no tocar activity_main.xml; MainActivity las añade a la raíz.
 * Fondo negro puro = transparente en el prisma. Nada de animaciones en bucle: el texto solo se
 * toca cuando cambia (setText relanza el layout aunque sea igual) y el aviso entra con un
 * fundido corto solo cuando cambia de alerta.
 */

/** Aviso superpuesto de una alerta, arriba del todo, con borde rojo. */
class TelemetryOverlayView(context: Context) : LinearLayout(context) {

    private val density = resources.displayMetrics.density
    private val label = text(11f, R.color.hud_error).apply { text = "◆ ALERTA"; typeface = MEDIUM }
    private val meta = text(11f, R.color.hud_status_dim)
    private val title = text(19f, R.color.hud_answer).apply { typeface = MEDIUM }
    private val body = text(15f, R.color.hud_partial).apply {
        isSingleLine = false
        maxLines = 2
    }
    private val hint = text(11f, R.color.hud_status_dim).apply { text = AlertOverlay.HINT }
    private var shownId: String? = null

    init {
        orientation = VERTICAL
        background = GradientDrawable().apply {
            setColor(ContextCompat.getColor(context, R.color.hud_background))
            setStroke(dp(2), ContextCompat.getColor(context, R.color.hud_error))
            cornerRadius = dp(6).toFloat()
        }
        setPadding(dp(12), dp(7), dp(12), dp(7))
        isClickable = true
        layoutParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.TOP,
        ).apply { setMargins(dp(10), dp(8), dp(10), 0) }
        addView(LinearLayout(context).apply {
            orientation = HORIZONTAL
            addView(label, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
            addView(meta, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        })
        addView(title, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(4) })
        addView(body, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(3) })
        addView(hint, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(5) })
        visibility = GONE
    }

    fun render(a: AlertOverlay?) {
        if (a == null) {
            shownId = null
            animate().cancel()
            visibility = GONE
            return
        }
        meta.set(a.meta)
        title.set(a.title)
        body.set(a.text)
        body.visibility = if (a.text.isBlank()) GONE else VISIBLE
        visibility = VISIBLE
        if (a.id != shownId) {
            shownId = a.id
            animate().cancel()
            alpha = 0f
            animate().alpha(1f).setDuration(160).setInterpolator(DecelerateInterpolator()).start()
        }
    }

    private fun dp(v: Int) = (v * density).toInt()
}

/** Panel de telemetría a pantalla completa. */
class TelemetryPanelView(context: Context) : LinearLayout(context) {

    private val density = resources.displayMetrics.density
    private val header = text(13f, R.color.hud_status)
    private val meta = text(13f, R.color.hud_status_dim)
    private val rows = List(TelemetryPanelScreen.ROWS) { text(17f, R.color.hud_answer) }
    private val empty = text(17f, R.color.hud_hint)
    private val detail = text(14f, R.color.hud_partial).apply {
        isSingleLine = false
        maxLines = 2
    }
    private val footer = text(11f, R.color.hud_status_dim)

    init {
        orientation = VERTICAL
        setBackgroundColor(ContextCompat.getColor(context, R.color.hud_background))
        isClickable = true // los toques no llegan a lo de debajo (los gestos van por la actividad)
        setPadding(dp(18), dp(10), dp(18), dp(8))
        layoutParams = FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
        addView(LinearLayout(context).apply {
            orientation = HORIZONTAL
            addView(header, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
            addView(meta, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { marginStart = dp(12) })
        })
        val list = LinearLayout(context).apply {
            orientation = VERTICAL
            rows.forEach { addView(it, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(5) }) }
            addView(empty, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) })
        }
        addView(list, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f).apply { topMargin = dp(2) })
        addView(detail, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(4) })
        addView(footer, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        visibility = GONE
    }

    fun render(s: TelemetryPanelScreen?) {
        if (s == null) {
            visibility = GONE
            return
        }
        header.set(s.header)
        meta.set(s.meta)
        rows.forEachIndexed { i, view ->
            val row = s.rows.getOrNull(i)
            view.visibility = if (row == null) GONE else VISIBLE
            if (row != null) view.set(rowText(row))
        }
        empty.visibility = if (s.empty == null) GONE else VISIBLE
        empty.set(s.empty.orEmpty())
        detail.set(s.detail)
        detail.visibility = if (s.detail.isBlank()) INVISIBLE else VISIBLE
        footer.set(s.footer)
        footer.setTextColor(ContextCompat.getColor(context, if (s.footerAlert) R.color.hud_error else R.color.hud_status_dim))
        visibility = VISIBLE
    }

    private fun rowText(r: PanelRow): CharSequence {
        val sb = SpannableStringBuilder()
        sb.append(if (r.selected) "▸ " else "   ")
        val markerStart = sb.length
        sb.append(TelemetryText.marker(r.level, r.acked))
        sb.setSpan(ForegroundColorSpan(levelColor(r.level, r.acked)), markerStart, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        sb.append(' ')
        val titleStart = sb.length
        sb.append(r.title)
        val main = if (r.selected) 0xFFFFFFFF.toInt() else 0xFFA8A8A8.toInt()
        sb.setSpan(ForegroundColorSpan(main), titleStart, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        if (r.text.isNotBlank()) {
            val textStart = sb.length
            sb.append("   ").append(r.text)
            val dim = if (r.selected) 0xFFBDBDBD.toInt() else 0xFF7A7A7A.toInt()
            sb.setSpan(ForegroundColorSpan(dim), textStart, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        return sb
    }

    private fun levelColor(level: TelemetryLevel, acked: Boolean): Int = when (level) {
        TelemetryLevel.INFO -> ContextCompat.getColor(context, R.color.hud_status)
        TelemetryLevel.WARN -> ContextCompat.getColor(context, R.color.hud_transcript)
        TelemetryLevel.ALERT -> if (acked) 0xFF8A4A4A.toInt() else ContextCompat.getColor(context, R.color.hud_error)
    }

    private fun dp(v: Int) = (v * density).toInt()
}

private val MEDIUM: Typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)

private fun LinearLayout.text(sp: Float, colorRes: Int) = TextView(context).apply {
    setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
    setTextColor(ContextCompat.getColor(context, colorRes))
    isSingleLine = true
    ellipsize = TextUtils.TruncateAt.END
    includeFontPadding = false
    typeface = Typeface.create("sans-serif", Typeface.NORMAL)
}

/** setText solo si cambia: un setText igual también relanza el layout. */
private fun TextView.set(value: CharSequence) {
    if (!TextUtils.equals(text, value)) text = value
}
