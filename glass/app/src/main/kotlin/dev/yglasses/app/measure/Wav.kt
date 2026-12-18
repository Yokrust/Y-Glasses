package dev.yglasses.app.measure

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * WAV PCM 16 bit mínimo, sin Android (se prueba en la JVM): escribir el audio de una pregunta
 * (volcado de depuración, C3) y leer un WAV para inyectarlo como si fuera el micro (C16).
 */
object Wav {

    /** Audio PCM16 little-endian intercalado. */
    class Pcm(val sampleRate: Int, val channels: Int, val data: ByteArray) {
        val durationMs: Long get() = data.size * 1000L / (2L * channels * sampleRate)
    }

    /** Cabecera RIFF de 44 bytes + [pcm16] (mono, little-endian). */
    fun encode(pcm16: ByteArray, sampleRate: Int, channels: Int = 1): ByteArray {
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray(Charsets.US_ASCII)); putInt(36 + pcm16.size)
            put("WAVE".toByteArray(Charsets.US_ASCII))
            put("fmt ".toByteArray(Charsets.US_ASCII)); putInt(16)
            putShort(1) // PCM
            putShort(channels.toShort())
            putInt(sampleRate)
            putInt(sampleRate * channels * 2)
            putShort((channels * 2).toShort())
            putShort(16)
            put("data".toByteArray(Charsets.US_ASCII)); putInt(pcm16.size)
        }.array()
        return ByteArrayOutputStream(44 + pcm16.size).apply { write(header); write(pcm16) }.toByteArray()
    }

    /**
     * Lee un WAV PCM 16 bit (cualquier frecuencia y número de canales). Recorre los bloques
     * RIFF, así que admite cabeceras con `LIST` u otros bloques antes de `data`.
     *
     * @throws IllegalArgumentException si no es un WAV PCM de 16 bit.
     */
    fun decode(bytes: ByteArray): Pcm {
        require(bytes.size >= 12 && ascii(bytes, 0) == "RIFF" && ascii(bytes, 8) == "WAVE") { "no es un WAV (RIFF/WAVE)" }
        val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        var pos = 12
        var rate = 0
        var channels = 0
        var bits = 0
        var format = 0
        while (pos + 8 <= bytes.size) {
            val id = ascii(bytes, pos)
            val size = b.getInt(pos + 4)
            val body = pos + 8
            require(size >= 0) { "bloque $id con tamaño inválido" }
            when (id) {
                "fmt " -> {
                    format = b.getShort(body).toInt() and 0xFFFF
                    channels = b.getShort(body + 2).toInt()
                    rate = b.getInt(body + 4)
                    bits = b.getShort(body + 14).toInt()
                }
                "data" -> {
                    require(rate > 0 && channels > 0) { "falta el bloque fmt antes de data" }
                    // WAVE_FORMAT_EXTENSIBLE (0xFFFE) con 16 bit es PCM igualmente.
                    require((format == 1 || format == 0xFFFE) && bits == 16) { "solo PCM de 16 bit (formato $format, $bits bit)" }
                    val end = minOf(bytes.size, body + size) // algunos grabadores dejan el tamaño a 0 o mal
                    val usable = (if (size == 0) bytes.size - body else end - body) / (2 * channels) * (2 * channels)
                    return Pcm(rate, channels, bytes.copyOfRange(body, body + usable))
                }
            }
            pos = body + size + (size and 1) // los bloques van alineados a 2 bytes
        }
        throw IllegalArgumentException("el WAV no tiene bloque data")
    }

    /**
     * Convierte a mono y a [targetRate] Hz (media de canales e interpolación lineal): lo que
     * enviaría el micro de las gafas. Si ya es mono a [targetRate], devuelve los mismos datos.
     */
    fun toMono(pcm: Pcm, targetRate: Int): ByteArray {
        val src = ByteBuffer.wrap(pcm.data).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        val frames = src.remaining() / pcm.channels
        if (pcm.channels == 1 && pcm.sampleRate == targetRate) return pcm.data
        val mono = DoubleArray(frames) { f ->
            var sum = 0.0
            for (c in 0 until pcm.channels) sum += src.get(f * pcm.channels + c)
            sum / pcm.channels
        }
        val outFrames = (frames.toLong() * targetRate / pcm.sampleRate).toInt()
        val out = ByteBuffer.allocate(outFrames * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until outFrames) {
            val x = i.toDouble() * pcm.sampleRate / targetRate
            val i0 = x.toInt().coerceAtMost(frames - 1)
            val i1 = (i0 + 1).coerceAtMost(frames - 1)
            val v = mono[i0] + (mono[i1] - mono[i0]) * (x - i0)
            out.putShort(Math.round(v).toInt().coerceIn(-32768, 32767).toShort())
        }
        return out.array()
    }

    private fun ascii(bytes: ByteArray, at: Int) = String(bytes, at, 4, Charsets.US_ASCII)
}
