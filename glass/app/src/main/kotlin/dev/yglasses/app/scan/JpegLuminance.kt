package dev.yglasses.app.scan

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.ByteArrayOutputStream

/** Imagen en escala de grises: 1 byte de luminancia por píxel, fila a fila. */
class GrayImage(val pixels: ByteArray, val width: Int, val height: Int)

/**
 * Conversión entre JPEG y luminancia para el escáner.
 *
 * Se decodifica el mismo JPEG que se manda al servidor (`CameraFrameSource.capture()`), así el
 * escáner no necesita otro `ImageReader`. Cuesta unos milisegundos más que leer el plano Y del
 * frame YUV directamente; si en la Glass pesara, ese sería el siguiente paso (exige tocar :capture).
 */
object JpegLuminance {

    /** JPEG → luminancia, o null si el JPEG no es válido. Llamar fuera del hilo principal. */
    fun decode(jpeg: ByteArray): GrayImage? {
        val bmp = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, BitmapFactory.Options().apply {
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }) ?: return null
        try {
            val w = bmp.width
            val h = bmp.height
            val argb = IntArray(w * h)
            bmp.getPixels(argb, 0, w, 0, 0, w, h)
            return GrayImage(luminance(argb), w, h)
        } finally {
            bmp.recycle()
        }
    }

    /** ARGB → luminancia (BT.601 en enteros: 0,299 R + 0,587 G + 0,114 B). */
    fun luminance(argb: IntArray): ByteArray {
        val out = ByteArray(argb.size)
        for (i in argb.indices) {
            val c = argb[i]
            out[i] = (((c shr 16 and 0xff) * 77 + (c shr 8 and 0xff) * 150 + (c and 0xff) * 29) shr 8).toByte()
        }
        return out
    }

    /** Luminancia → JPEG (para las imágenes de prueba de depuración). */
    fun encode(img: GrayImage, quality: Int = 70): ByteArray {
        val argb = IntArray(img.width * img.height) {
            val v = img.pixels[it].toInt() and 0xff
            (0xff shl 24) or (v shl 16) or (v shl 8) or v
        }
        val bmp = Bitmap.createBitmap(argb, img.width, img.height, Bitmap.Config.ARGB_8888)
        try {
            return ByteArrayOutputStream(64 * 1024).use { out ->
                bmp.compress(Bitmap.CompressFormat.JPEG, quality, out)
                out.toByteArray()
            }
        } finally {
            bmp.recycle()
        }
    }
}
