package dev.yglasses.app.hud

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View
import androidx.core.content.ContextCompat
import dev.yglasses.app.R

/**
 * Retícula discreta del modo escaneo: cuatro esquinas finas, verde apagado, centradas en el HUD
 * (el centro de la foto de la cámara). Sin relleno: en el prisma el negro es transparente y lo
 * que se ve detrás es el código.
 */
class ScanReticleView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    private val density = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.hud_reticle)
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * density
        strokeCap = Paint.Cap.ROUND
    }

    override fun onDraw(canvas: Canvas) {
        // Caja de ~40 % × 55 % del HUD: lo que cabe en la foto a un brazo de distancia.
        val w = width * 0.40f
        val h = height * 0.55f
        val l = (width - w) / 2
        val t = (height - h) / 2
        val r = l + w
        val b = t + h
        val c = 16 * density // largo de cada brazo de la esquina
        canvas.drawLine(l, t, l + c, t, paint); canvas.drawLine(l, t, l, t + c, paint)
        canvas.drawLine(r, t, r - c, t, paint); canvas.drawLine(r, t, r, t + c, paint)
        canvas.drawLine(l, b, l + c, b, paint); canvas.drawLine(l, b, l, b - c, paint)
        canvas.drawLine(r, b, r - c, b, paint); canvas.drawLine(r, b, r, b - c, paint)
    }
}
