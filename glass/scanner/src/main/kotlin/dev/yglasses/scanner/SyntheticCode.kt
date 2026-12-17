package dev.yglasses.scanner

import com.google.zxing.EncodeHintType
import com.google.zxing.MultiFormatWriter
import com.google.zxing.common.BitMatrix
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

/**
 * Genera fotos sintéticas (luminancia) con un código dentro, usando los codificadores de ZXing.
 *
 * Sirve para los tests de [CodeScanner] (sin imágenes binarias en el repo) y para el camino de
 * depuración de la app (`--es scan_test_payload "…"`), que mete estas imágenes en el
 * decodificador real porque la cámara del emulador no ve códigos.
 *
 * La escena imita una foto: fondo gris con degradado y rectángulos de "desorden", el código
 * impreso sobre papel blanco (no negro puro / blanco puro), bordes suavizados y, si se pide,
 * giro, desenfoque y ruido gaussiano.
 */
object SyntheticCode {

    /** Borde de papel blanco alrededor del código, en módulos (además de su zona de silencio). */
    private const val PAD = 4

    /**
     * Parámetros de la escena.
     *
     * @property modulePx tamaño de un módulo (cuadradito del QR o barra más fina) en píxeles.
     * @property angleDeg giro del código en grados (sentido horario en la imagen).
     * @property centerX centro del código, en fracción del ancho (0,5 = centro).
     * @property barHeightPx alto de las barras de los códigos 1D.
     * @property noiseSigma desviación típica del ruido gaussiano, en niveles de gris (0-255).
     * @property blur desenfoque: radio de la media móvil en píxeles (0 = nítido).
     * @property contrast 1 = papel blanco (225) y tinta negra (35); 0,5 = la mitad de diferencia.
     */
    data class Scene(
        val width: Int = 640,
        val height: Int = 360,
        val modulePx: Float = 4f,
        val angleDeg: Float = 0f,
        val centerX: Float = 0.5f,
        val centerY: Float = 0.5f,
        val barHeightPx: Float = 90f,
        val noiseSigma: Float = 0f,
        val blur: Int = 0,
        val contrast: Float = 1f,
        val clutter: Boolean = true,
        val seed: Int = 1,
    )

    /** Imagen de [scene] con [text] codificado en [format]. 1 byte de luminancia por píxel. */
    fun render(text: String, format: ScanFormat, scene: Scene = Scene()): ByteArray =
        draw(encode(text, format), format.is1D, scene)

    /**
     * Tamaño de módulo (≤ [maxModulePx]) para que [text] en [format] quepa con margen en una
     * foto de [width]×[height]: 75 % del ancho y, para los 2D, 75 % del alto (deja sitio al giro).
     */
    fun fitModulePx(text: String, format: ScanFormat, width: Int, height: Int, maxModulePx: Float = 5f): Float {
        val m = encode(text, format)
        val byWidth = 0.75f * width / (m.width + 2 * PAD)
        val byHeight = if (format.is1D) Float.MAX_VALUE else 0.75f * height / (m.height + 2 * PAD)
        return minOf(maxModulePx, byWidth, byHeight)
    }

    /** Matriz del código con su zona de silencio (1 fila para los 1D). */
    internal fun encode(text: String, format: ScanFormat): BitMatrix {
        val hints = buildMap<EncodeHintType, Any> {
            if (format == ScanFormat.QR_CODE) {
                put(EncodeHintType.CHARACTER_SET, "UTF-8")
                put(EncodeHintType.MARGIN, 4)
            }
            if (format == ScanFormat.DATA_MATRIX) {
                // Las etiquetas industriales suelen ser cuadradas; sin esto ZXing elige la rectangular más pequeña.
                put(EncodeHintType.DATA_MATRIX_SHAPE, com.google.zxing.datamatrix.encoder.SymbolShapeHint.FORCE_SQUARE)
            }
        }
        // Tamaño 0/1: el codificador devuelve el mínimo (1 píxel por módulo).
        return MultiFormatWriter().encode(text, format.zxing, 1, 1, hints)
    }

    private fun draw(m: BitMatrix, oneD: Boolean, s: Scene): ByteArray {
        val w = s.width
        val h = s.height
        val rnd = Random(s.seed)
        val img = FloatArray(w * h)

        // Fondo: degradado diagonal suave + rectángulos de colores "apagados" (la mesa, la pared…).
        for (y in 0 until h) for (x in 0 until w) img[y * w + x] = 95f + 60f * x / w + 30f * y / h
        if (s.clutter) {
            repeat(10) {
                val rw = rnd.nextInt(w / 10, w / 3)
                val rh = rnd.nextInt(h / 10, h / 3)
                val rx = rnd.nextInt(0, w - rw)
                val ry = rnd.nextInt(0, h - rh)
                val v = rnd.nextInt(40, 200).toFloat()
                for (y in ry until ry + rh) for (x in rx until rx + rw) img[y * w + x] = v
            }
        }

        // Código: muestreo inverso con 3×3 submuestras por píxel (bordes suavizados).
        val paper = 130f + 95f * s.contrast
        val ink = 130f - 95f * s.contrast
        // Papel: el código más [PAD] módulos de borde blanco por cada lado.
        val cols = m.width + 2 * PAD
        val codeW = cols * s.modulePx
        val codeH = (if (oneD) s.barHeightPx else m.height * s.modulePx) + 2 * PAD * s.modulePx
        val a = s.angleDeg * PI.toFloat() / 180f
        val ca = cos(a)
        val sa = sin(a)
        val cx = s.centerX * w
        val cy = s.centerY * h
        val half = sqrt(codeW * codeW + codeH * codeH) / 2 + 2
        val x0 = (cx - half).toInt().coerceAtLeast(0)
        val x1 = (cx + half).toInt().coerceAtMost(w - 1)
        val y0 = (cy - half).toInt().coerceAtLeast(0)
        val y1 = (cy + half).toInt().coerceAtMost(h - 1)
        for (y in y0..y1) for (x in x0..x1) {
            var sum = 0f
            var inside = 0
            for (sy in 0 until 3) for (sx in 0 until 3) {
                val dx = x + (sx + 0.5f) / 3f - cx
                val dy = y + (sy + 0.5f) / 3f - cy
                // Coordenadas en el sistema del papel (giro inverso), en módulos.
                val u = (ca * dx + sa * dy + codeW / 2) / s.modulePx
                val v = (-sa * dx + ca * dy + codeH / 2) / s.modulePx
                if (u < 0 || v < 0 || u >= cols || v * s.modulePx >= codeH) continue
                inside++
                val col = u.toInt() - PAD
                val row = if (oneD) 0 else v.toInt() - PAD
                val onCode = col in 0 until m.width &&
                    (if (oneD) v >= PAD && v * s.modulePx < codeH - PAD * s.modulePx else row in 0 until m.height)
                sum += if (onCode && m.get(col, row)) ink else paper
            }
            if (inside > 0) {
                val i = y * w + x
                img[i] = (sum + img[i] * (9 - inside)) / 9f
            }
        }

        val blurred = if (s.blur > 0) boxBlur(img, w, h, s.blur) else img
        val out = ByteArray(w * h)
        for (i in out.indices) {
            val n = if (s.noiseSigma > 0) gaussian(rnd) * s.noiseSigma else 0f
            out[i] = (blurred[i] + n).toInt().coerceIn(0, 255).toByte()
        }
        return out
    }

    private fun boxBlur(src: FloatArray, w: Int, h: Int, r: Int): FloatArray {
        val tmp = FloatArray(src.size)
        val out = FloatArray(src.size)
        for (y in 0 until h) for (x in 0 until w) {
            var s = 0f
            var n = 0
            for (k in -r..r) { val xx = x + k; if (xx in 0 until w) { s += src[y * w + xx]; n++ } }
            tmp[y * w + x] = s / n
        }
        for (y in 0 until h) for (x in 0 until w) {
            var s = 0f
            var n = 0
            for (k in -r..r) { val yy = y + k; if (yy in 0 until h) { s += tmp[yy * w + x]; n++ } }
            out[y * w + x] = s / n
        }
        return out
    }

    /** Box-Muller. */
    private fun gaussian(rnd: Random): Float {
        val u1 = rnd.nextDouble().coerceAtLeast(1e-12)
        val u2 = rnd.nextDouble()
        return (sqrt(-2 * kotlin.math.ln(u1)) * cos(2 * PI * u2)).toFloat()
    }
}
