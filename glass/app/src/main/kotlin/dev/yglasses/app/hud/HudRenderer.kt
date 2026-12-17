package dev.yglasses.app.hud

import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.util.TypedValue
import android.view.View
import android.view.animation.DecelerateInterpolator
import androidx.core.content.ContextCompat
import dev.yglasses.app.R
import dev.yglasses.app.databinding.ActivityMainBinding
import dev.yglasses.app.inventory.ProductCardView

/**
 * Aplica un [HudScreen] a las vistas. No decide nada: solo colores, tamaños y transiciones.
 *
 * Transición entre escenas (cambio de fase o de tarjeta): el cuerpo entra con un fundido corto
 * y un desplazamiento de 4 dp. Las actualizaciones dentro de la misma escena (la respuesta
 * parcial que crece) se pintan sin animar para que no parpadeen.
 */
class HudRenderer(private val b: ActivityMainBinding) {
    private val ctx = b.root.context
    private val density = ctx.resources.displayMetrics.density
    private var lastScene: String? = null
    private var lastBodyStyle: BodyStyle? = null
    private var pulse: ObjectAnimator? = null

    fun render(s: HudScreen) {
        // Línea superior: transcripción o aviso.
        b.top.visibility = if (s.top.isNullOrBlank()) View.INVISIBLE else View.VISIBLE
        b.top.text = s.top.orEmpty()
        b.top.setTextColor(
            color(
                when (s.topStyle) {
                    TopStyle.TRANSCRIPT -> R.color.hud_transcript
                    TopStyle.NOTICE_INFO -> R.color.hud_status
                    TopStyle.NOTICE_WARN -> R.color.hud_error
                },
            ),
        )

        // Cuerpo.
        if (s.bodyStyle != lastBodyStyle) applyBodyStyle(s.bodyStyle)
        b.body.text = s.body

        // Estado.
        val statusColor = color(
            when (s.statusStyle) {
                StatusStyle.OK -> R.color.hud_status
                StatusStyle.DIM -> R.color.hud_status_dim
                StatusStyle.ERROR -> R.color.hud_error
                StatusStyle.HISTORY -> R.color.hud_history
            },
        )
        b.status.text = s.status
        b.status.setTextColor(statusColor)
        b.meta.text = s.meta
        b.meta.setTextColor(statusColor)
        setRecording(s.recording)
        b.reticle.visibility = if (s.reticle) View.VISIBLE else View.GONE
        b.body.visibility = if (s.product == null) View.VISIBLE else View.INVISIBLE
        ProductCardView.render(b.product, s.product)

        if (s.sceneKey != lastScene) {
            if (lastScene != null) animateIn()
            lastScene = s.sceneKey
        }
    }

    /** Para animaciones al salir de primer plano. */
    fun stop() {
        pulse?.cancel()
        pulse = null
    }

    private fun applyBodyStyle(style: BodyStyle) {
        lastBodyStyle = style
        val (colorRes, maxSp, font) = when (style) {
            BodyStyle.ANSWER -> Triple(R.color.hud_answer, ANSWER_SP, "sans-serif-medium")
            BodyStyle.PARTIAL -> Triple(R.color.hud_partial, ANSWER_SP, "sans-serif-medium")
            BodyStyle.HINT -> Triple(R.color.hud_hint, HINT_SP, "sans-serif")
            BodyStyle.ERROR -> Triple(R.color.hud_error, ERROR_SP, "sans-serif")
        }
        b.body.setTextColor(color(colorRes))
        b.body.typeface = android.graphics.Typeface.create(font, android.graphics.Typeface.NORMAL)
        b.body.setAutoSizeTextTypeUniformWithConfiguration(MIN_SP, maxSp, 1, TypedValue.COMPLEX_UNIT_SP)
    }

    private fun setRecording(on: Boolean) {
        if (on) {
            b.recDot.visibility = View.VISIBLE
            if (pulse == null) {
                pulse = ObjectAnimator.ofFloat(b.recDot, View.ALPHA, 1f, 0.25f).apply {
                    duration = 650
                    repeatMode = ValueAnimator.REVERSE
                    repeatCount = ValueAnimator.INFINITE
                    start()
                }
            }
        } else {
            pulse?.cancel()
            pulse = null
            b.recDot.alpha = 1f
            b.recDot.visibility = View.GONE
        }
    }

    private fun animateIn() {
        b.body.animate().cancel()
        b.body.alpha = 0f
        b.body.translationY = 4 * density
        b.body.animate()
            .alpha(1f)
            .translationY(0f)
            .setDuration(180)
            .setInterpolator(DecelerateInterpolator())
            .start()
    }

    private fun color(res: Int) = ContextCompat.getColor(ctx, res)

    private companion object {
        const val ANSWER_SP = 21
        const val HINT_SP = 17
        const val ERROR_SP = 17
        const val MIN_SP = 14
    }
}
