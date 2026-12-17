package dev.yglasses.capture

/*
 * Troceado del audio en piezas fijas (sin Android, se prueba en la JVM).
 */

internal object PcmChunks {

    /** Bytes de [ms] milisegundos de PCM 16 bit mono a [sampleRate] Hz (16 kHz, 100 ms → 3200). */
    fun chunkBytes(sampleRate: Int, ms: Int, channels: Int = 1): Int {
        require(sampleRate > 0 && ms > 0 && channels > 0)
        val samples = sampleRate.toLong() * ms / 1000
        return (samples * 2 * channels).toInt()
    }

    /**
     * Llena [chunk] entero llamando a [read] (con la firma de `AudioRecord.read(byte[], off, len)`)
     * tantas veces como haga falta, porque una lectura puede devolver menos bytes de los pedidos.
     *
     * @return el tamaño de [chunk] si se llenó, o el código de error (< 0) de [read].
     *   Una lectura de 0 bytes se reintenta hasta [maxEmptyReads] veces; después se devuelve
     *   lo leído hasta ese momento (≥ 0) para no quedarse en bucle infinito.
     */
    inline fun fill(chunk: ByteArray, maxEmptyReads: Int = 50, read: (ByteArray, Int, Int) -> Int): Int {
        var off = 0
        var empty = 0
        while (off < chunk.size) {
            val n = read(chunk, off, chunk.size - off)
            when {
                n < 0 -> return n
                n == 0 -> if (++empty > maxEmptyReads) return off
                else -> off += n
            }
        }
        return off
    }
}
