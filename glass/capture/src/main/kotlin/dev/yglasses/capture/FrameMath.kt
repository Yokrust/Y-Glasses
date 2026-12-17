package dev.yglasses.capture

import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.floor

/*
 * Funciones puras (sin Android) para preparar la foto: elección del tamaño del ImageReader,
 * recorte 16:9 y conversión YUV_420_888 → NV21 con giro, recorte y escalado en una sola pasada.
 * Se prueban con tests JVM (src/test).
 */

/** Tamaño en píxeles. Se usa en lugar de `android.util.Size` para poder probarlo en la JVM. */
data class Dim(val width: Int, val height: Int) {
    val area: Long get() = width.toLong() * height
    override fun toString() = "${width}x$height"
}

/** Rectángulo de recorte: esquina superior izquierda y tamaño. */
data class Crop(val left: Int, val top: Int, val width: Int, val height: Int)

/** Un plano de una imagen YUV_420_888 tal como lo da `Image.Plane`. */
class PlaneData(val buffer: ByteBuffer, val rowStride: Int, val pixelStride: Int)

internal object FrameMath {

    /** Salida que pide el protocolo (docs/protocolo.md): 640×360. */
    val OUTPUT = Dim(640, 360)

    /**
     * Elige el tamaño del ImageReader: el más pequeño que, una vez girado [rotation] grados,
     * cubra [target] (para no tener que ampliar). A igual área gana el más cercano a 16:9.
     * Si ninguno cubre el objetivo, el más grande disponible.
     *
     * Con rotación 0 esto da 640×360 o 640×480 si el sensor los ofrece. Con rotación 90/270
     * (el emulador) hace falta un alto de sensor ≥ 640, p. ej. 1280×720.
     */
    fun chooseSize(available: List<Dim>, rotation: Int = 0, target: Dim = OUTPUT): Dim? {
        if (available.isEmpty()) return null
        val swapped = rotation % 180 != 0
        fun rotated(d: Dim) = if (swapped) Dim(d.height, d.width) else d
        val covering = available.filter {
            val r = rotated(it)
            r.width >= target.width && r.height >= target.height
        }
        if (covering.isEmpty()) return available.maxBy { it.area }
        return covering.minWith(
            compareBy<Dim> { it.area }.thenBy { abs(aspect(rotated(it)) - 16.0 / 9.0) },
        )
    }

    private fun aspect(d: Dim) = d.width.toDouble() / d.height

    /**
     * Elige el rango de FPS de autoexposición (`CONTROL_AE_TARGET_FPS_RANGE`): el de techo más
     * bajo que llegue a [targetMax] fps y, a igual techo, el de suelo más bajo (deja que la AE
     * alargue la exposición con poca luz). Menos fps = menos consumo y calor con la cámara abierta.
     * Si ninguno llega a [targetMax], el de techo más alto. Algunos HAL antiguos dan los rangos
     * multiplicados por 1000: se detecta y se escala el objetivo.
     */
    fun chooseFpsRange(ranges: List<Pair<Int, Int>>, targetMax: Int = 15): Pair<Int, Int>? {
        if (ranges.isEmpty()) return null
        val scale = if (ranges.any { it.second >= 1000 }) 1000 else 1
        val target = targetMax * scale
        val reaching = ranges.filter { it.second >= target }
        if (reaching.isEmpty()) return ranges.maxWith(compareBy({ it.second }, { it.first }))
        return reaching.minWith(compareBy({ it.second }, { it.first }))
    }

    /**
     * Recorte centrado de [width]×[height] a la proporción [aspectW]:[aspectH], lo más grande
     * posible. Coordenadas y tamaños pares, para no partir los bloques 2×2 de croma.
     */
    fun centerCrop(width: Int, height: Int, aspectW: Int = 16, aspectH: Int = 9): Crop {
        require(width > 0 && height > 0) { "tamaño inválido ${width}x$height" }
        var w = width
        var h = height
        if (w.toLong() * aspectH > h.toLong() * aspectW) {
            w = (h.toLong() * aspectW / aspectH).toInt() // sobra ancho
        } else {
            h = (w.toLong() * aspectH / aspectW).toInt() // sobra alto
        }
        w = maxOf(2, w and 1.inv())
        h = maxOf(2, h and 1.inv())
        val left = ((width - w) / 2) and 1.inv()
        val top = ((height - h) / 2) and 1.inv()
        return Crop(left, top, minOf(w, width), minOf(h, height))
    }

    /** Normaliza una rotación cualquiera a 0, 90, 180 o 270. */
    fun normalizeRotation(degrees: Int): Int {
        val r = ((degrees % 360) + 360) % 360
        require(r % 90 == 0) { "rotación no múltiplo de 90: $degrees" }
        return r
    }

    /**
     * Convierte un frame YUV_420_888 de [srcW]×[srcH] en NV21 de [out]: primero lo gira
     * [rotation] grados en sentido horario (como `SENSOR_ORIENTATION`), después recorta el
     * centro a la proporción de [out] y finalmente escala (bilineal en luma, vecino más cercano
     * en croma). Con rotación 0 y [out] igual al tamaño de origen es una conversión YUV→NV21 exacta.
     *
     * Lee directamente de los planos respetando rowStride y pixelStride, así que sirve tanto
     * para buffers planares (pixelStride 1) como semiplanares (pixelStride 2).
     */
    fun yuvToNv21(
        y: PlaneData,
        u: PlaneData,
        v: PlaneData,
        srcW: Int,
        srcH: Int,
        rotation: Int,
        out: Dim = OUTPUT,
    ): ByteArray {
        require(out.width % 2 == 0 && out.height % 2 == 0) { "la salida NV21 debe ser par: $out" }
        val rot = normalizeRotation(rotation)
        val rw = if (rot % 180 == 0) srcW else srcH // tamaño ya girado
        val rh = if (rot % 180 == 0) srcH else srcW
        val crop = centerCrop(rw, rh, out.width, out.height)
        val sx = crop.width.toDouble() / out.width
        val sy = crop.height.toDouble() / out.height

        val nv21 = ByteArray(out.width * out.height * 3 / 2)
        val yBuf = y.buffer
        val yRow = y.rowStride
        val yPix = y.pixelStride

        fun luma(px: Int, py: Int): Int = yBuf.get(py * yRow + px * yPix).toInt() and 0xFF

        // Coordenada (en el espacio girado) → coordenada de origen.
        fun srcX(rx: Double, ry: Double) = when (rot) {
            0 -> rx; 90 -> ry; 180 -> srcW - 1 - rx; else -> srcW - 1 - ry
        }
        fun srcY(rx: Double, ry: Double) = when (rot) {
            0 -> ry; 90 -> srcH - 1 - rx; 180 -> srcH - 1 - ry; else -> rx
        }

        // Luma, bilineal.
        val rxs = DoubleArray(out.width) { crop.left + (it + 0.5) * sx - 0.5 }
        var o = 0
        for (oy in 0 until out.height) {
            val ry = crop.top + (oy + 0.5) * sy - 0.5
            for (ox in 0 until out.width) {
                val fx = srcX(rxs[ox], ry).coerceIn(0.0, (srcW - 1).toDouble())
                val fy = srcY(rxs[ox], ry).coerceIn(0.0, (srcH - 1).toDouble())
                val x0 = floor(fx).toInt()
                val y0 = floor(fy).toInt()
                val x1 = minOf(x0 + 1, srcW - 1)
                val y1 = minOf(y0 + 1, srcH - 1)
                val ax = fx - x0
                val ay = fy - y0
                val top = luma(x0, y0) * (1 - ax) + luma(x1, y0) * ax
                val bottom = luma(x0, y1) * (1 - ax) + luma(x1, y1) * ax
                nv21[o++] = (top * (1 - ay) + bottom * ay + 0.5).toInt().toByte()
            }
        }

        // Croma, vecino más cercano: NV21 = V,U intercalados, un par por bloque 2×2.
        val maxCx = (srcW - 1) / 2
        val maxCy = (srcH - 1) / 2
        for (cy in 0 until out.height / 2) {
            val ry = crop.top + (2 * cy + 1) * sy - 0.5
            for (cx in 0 until out.width / 2) {
                val rx = crop.left + (2 * cx + 1) * sx - 0.5
                val px = (floor(srcX(rx, ry)).toInt() / 2).coerceIn(0, maxCx)
                val py = (floor(srcY(rx, ry)).toInt() / 2).coerceIn(0, maxCy)
                nv21[o++] = v.buffer.get(py * v.rowStride + px * v.pixelStride)
                nv21[o++] = u.buffer.get(py * u.rowStride + px * u.pixelStride)
            }
        }
        return nv21
    }
}
