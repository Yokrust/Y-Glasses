package dev.yglasses.scanner

import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.LuminanceSource
import com.google.zxing.MultiFormatReader
import com.google.zxing.ReaderException
import com.google.zxing.Result
import com.google.zxing.common.HybridBinarizer

/** Formatos que lee el escáner. */
enum class ScanFormat(internal val zxing: BarcodeFormat, val label: String) {
    QR_CODE(BarcodeFormat.QR_CODE, "QR"),
    DATA_MATRIX(BarcodeFormat.DATA_MATRIX, "Data Matrix"),
    EAN_13(BarcodeFormat.EAN_13, "EAN-13"),
    EAN_8(BarcodeFormat.EAN_8, "EAN-8"),
    UPC_A(BarcodeFormat.UPC_A, "UPC-A"),
    CODE_128(BarcodeFormat.CODE_128, "Code 128"),
    CODE_39(BarcodeFormat.CODE_39, "Code 39"),
    ;

    /** Códigos de barras lineales (todo menos QR y Data Matrix). */
    val is1D: Boolean get() = this != QR_CODE && this != DATA_MATRIX

    /** Códigos de producto de comercio (GTIN). */
    val isProduct: Boolean get() = this == EAN_13 || this == EAN_8 || this == UPC_A

    internal companion object {
        fun of(f: BarcodeFormat): ScanFormat? = entries.firstOrNull { it.zxing == f }
    }
}

/**
 * Un código leído.
 *
 * @property text contenido tal cual (para EAN/UPC, los dígitos con el de control).
 * @property decodeMs lo que ha tardado ZXing en esta imagen (binarizar + buscar + decodificar).
 * @property tryHarder si hizo falta la pasada lenta ([CodeScanner.decode] con `tryHarder`).
 */
data class ScanResult(
    val text: String,
    val format: ScanFormat,
    val decodeMs: Long,
    val tryHarder: Boolean = false,
) {
    /** Qué es el contenido: URL, configuración de Y-Glasses, Wi-Fi, producto o texto. */
    val content: ScanContent get() = ScanContent.classify(text, format)
}

/**
 * Lector de QR, Data Matrix, EAN-13, EAN-8, UPC-A, Code 128 y Code 39 sobre una imagen en
 * escala de grises (luminancia, 1 byte por píxel, fila a fila), pensado para las fotos de
 * 640×360 de la cámara de la Glass.
 *
 * Dos pasadas:
 * - **Rápida** (por defecto): ZXing sin `TRY_HARDER`. Recorre una de cada pocas filas buscando
 *   patrones. Encuentra los QR y los códigos de barras horizontales que ocupan una parte
 *   razonable de la foto en ~3 ms en un portátil y ~1-2 ms en el emulador (ver `CodeScannerTest`,
 *   que imprime los tiempos medidos).
 * - **A fondo** (`tryHarder = true`): ZXing con `TRY_HARDER` (recorre todas las filas y, para
 *   los códigos de barras, prueba también la imagen girada 90°) y, si no encuentra nada, otra
 *   pasada solo de QR y Data Matrix sobre la imagen suavizada (media 3×3, ~2 ms): con ruido, el
 *   binarizador local de ZXing convierte el papel blanco en "sal y pimienta" y el detector de
 *   Data Matrix se pierde. El suavizado NO se usa con los códigos de barras: estrecha las barras
 *   finas y llega a producir lecturas EAN equivocadas con dígito de control válido.
 *   Lee códigos de barras verticales y Data Matrix con ruido, pero cuesta ~5 veces más cuando NO
 *   hay código (el caso normal mientras se apunta), así que no compensa en cada foto: el modo
 *   escaneo de la app la usa en una de cada tres. Tiempos medidos: ver `CodeScannerTest`.
 *
 * Límites conocidos de ZXing: el Data Matrix solo se lee hasta unos ±10-15° de giro (y a 90°,
 * 180° y 270°); el QR, en cualquier ángulo; los códigos de barras, hasta unos ±10° de la
 * horizontal (o de la vertical, en la pasada a fondo).
 *
 * No es seguro usar la misma instancia desde dos hilos a la vez: [decode] está sincronizado.
 */
class CodeScanner(formats: Set<ScanFormat> = ScanFormat.entries.toSet()) {

    private val fastHints: Map<DecodeHintType, Any> = mapOf(
        DecodeHintType.POSSIBLE_FORMATS to formats.map { it.zxing },
    )
    private val hardHints: Map<DecodeHintType, Any> = fastHints + (DecodeHintType.TRY_HARDER to true)

    private val smoothFormats = formats.filter { !it.is1D }
    private val smoothHints: Map<DecodeHintType, Any> = mapOf(
        DecodeHintType.POSSIBLE_FORMATS to smoothFormats.map { it.zxing },
        DecodeHintType.TRY_HARDER to true,
    )

    private val fast = MultiFormatReader().apply { setHints(fastHints) }
    private val hard = MultiFormatReader().apply { setHints(hardHints) }
    private val smoothed = MultiFormatReader().apply { setHints(smoothHints) }

    /**
     * Busca un código en la imagen. Devuelve el primero que encuentre, o null.
     *
     * @param luminance `width × height` bytes de luminancia (0 = negro, 255 = blanco).
     * @param tryHarder pasada lenta y exhaustiva (incluye 1D girados 90°) en vez de la rápida.
     */
    @Synchronized
    fun decode(luminance: ByteArray, width: Int, height: Int, tryHarder: Boolean = false): ScanResult? {
        require(width > 0 && height > 0) { "tamaño no válido: ${width}x$height" }
        require(luminance.size >= width * height) { "faltan bytes: ${luminance.size} < ${width * height}" }
        val t0 = System.nanoTime()
        val result = if (!tryHarder) {
            read(fast, luminance, width, height)
        } else {
            read(hard, luminance, width, height)
                ?: if (smoothFormats.isEmpty()) null else read(smoothed, smooth3x3(luminance, width, height), width, height)
        }
        val ms = (System.nanoTime() - t0) / 1_000_000
        val format = result?.barcodeFormat?.let(ScanFormat::of) ?: return null
        return ScanResult(result.text, format, ms, tryHarder)
    }

    private fun read(reader: MultiFormatReader, pixels: ByteArray, width: Int, height: Int): Result? {
        val bitmap = BinaryBitmap(HybridBinarizer(GrayLuminanceSource(pixels, width, height)))
        return try {
            reader.decodeWithState(bitmap)
        } catch (_: ReaderException) {
            null
        } finally {
            reader.reset()
        }
    }
}

/**
 * Media 3×3 (separable, con el borde replicado), para la pasada de QR / Data Matrix con ruido.
 */
internal fun smooth3x3(src: ByteArray, w: Int, h: Int): ByteArray {
    val tmp = IntArray(w * h)
    for (y in 0 until h) {
        val r = y * w
        for (x in 0 until w) {
            val l = src[r + maxOf(x - 1, 0)].toInt() and 0xff
            val c = src[r + x].toInt() and 0xff
            val d = src[r + minOf(x + 1, w - 1)].toInt() and 0xff
            tmp[r + x] = l + c + d
        }
    }
    val out = ByteArray(w * h)
    for (y in 0 until h) {
        val up = maxOf(y - 1, 0) * w
        val r = y * w
        val dn = minOf(y + 1, h - 1) * w
        for (x in 0 until w) out[r + x] = ((tmp[up + x] + tmp[r + x] + tmp[dn + x]) / 9).toByte()
    }
    return out
}

/**
 * Imagen en grises para ZXing. A diferencia de `PlanarYUVLuminanceSource`, admite girarse 90°,
 * que es lo que necesita la pasada `TRY_HARDER` para leer códigos de barras verticales.
 */
internal class GrayLuminanceSource(
    private val data: ByteArray,
    width: Int,
    height: Int,
) : LuminanceSource(width, height) {

    override fun getRow(y: Int, row: ByteArray?): ByteArray {
        require(y in 0 until height) { "fila fuera de rango: $y" }
        val out = if (row == null || row.size < width) ByteArray(width) else row
        System.arraycopy(data, y * width, out, 0, width)
        return out
    }

    override fun getMatrix(): ByteArray =
        if (data.size == width * height) data else data.copyOf(width * height)

    override fun isRotateSupported(): Boolean = true

    /** Gira 90° en sentido antihorario: el píxel (x, y) pasa a (y, width - 1 - x). */
    override fun rotateCounterClockwise(): LuminanceSource {
        val w = width
        val h = height
        val out = ByteArray(w * h)
        for (y in 0 until h) {
            val src = y * w
            for (x in 0 until w) out[(w - 1 - x) * h + y] = data[src + x]
        }
        return GrayLuminanceSource(out, h, w)
    }
}
