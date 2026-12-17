package dev.yglasses.app.scan

import dev.yglasses.scanner.ScanFormat
import dev.yglasses.scanner.SyntheticCode

/**
 * **Solo para depuración** (`--es scan_test_payload "…"`): la cámara del emulador no ve códigos
 * reales, así que esta fuente de fotos devuelve la cámara de verdad durante [delayMs] (para ver
 * el estado "Escaneando…") y después un JPEG generado en memoria con [payload] codificado en
 * [format], ligeramente girado y con ruido. Ese JPEG recorre el camino real: JPEG →
 * luminancia (`BitmapFactory`) → `CodeScanner`.
 *
 * MainActivity solo la crea si `BuildConfig.DEBUG`.
 */
class TestPatternFrames(
    private val payload: String,
    private val format: ScanFormat,
    private val camera: suspend () -> ByteArray?,
    private val clock: () -> Long,
    private val delayMs: Long = 1_500,
) {
    private var startedAt: Long? = null
    private val jpeg: ByteArray by lazy {
        val w = 640
        val h = 360
        val scene = SyntheticCode.Scene(
            width = w,
            height = h,
            modulePx = SyntheticCode.fitModulePx(payload, format, w, h, maxModulePx = 5f),
            angleDeg = if (format.is1D) 3f else 8f,
            noiseSigma = 5f,
            seed = payload.hashCode(),
        )
        JpegLuminance.encode(GrayImage(SyntheticCode.render(payload, format, scene), w, h))
    }

    /** Siguiente foto. La cuenta de [delayMs] empieza en la primera llamada. */
    suspend fun next(): ByteArray? {
        val start = startedAt ?: clock().also { startedAt = it }
        return if (clock() - start < delayMs) camera() else jpeg
    }
}
