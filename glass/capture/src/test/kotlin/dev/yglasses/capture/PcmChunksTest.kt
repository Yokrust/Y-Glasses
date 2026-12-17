package dev.yglasses.capture

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class PcmChunksTest {

    @Test fun `100 ms a 16 kHz mono son 3200 bytes`() {
        assertEquals(3200, PcmChunks.chunkBytes(16_000, 100))
        assertEquals(640, PcmChunks.chunkBytes(16_000, 20))
        assertEquals(6400, PcmChunks.chunkBytes(16_000, 100, channels = 2))
    }

    /** Lector falso: entrega [source] en lecturas de como mucho [maxRead] bytes. */
    private class FakeReader(private val source: ByteArray, private val maxRead: Int) {
        var pos = 0
        var calls = 0
        fun read(buf: ByteArray, off: Int, len: Int): Int {
            calls++
            val n = minOf(len, maxRead, source.size - pos)
            source.copyInto(buf, off, pos, pos + n)
            pos += n
            return n
        }
    }

    @Test fun `junta lecturas parciales en trozos completos y en orden`() {
        val source = ByteArray(3200 * 3) { (it % 251).toByte() }
        val reader = FakeReader(source, maxRead = 1000)
        val chunks = List(3) {
            ByteArray(3200).also { assertEquals(3200, PcmChunks.fill(it, read = reader::read)) }
        }
        assertArrayEquals(source, chunks.reduce { a, b -> a + b })
        assertEquals(12, reader.calls) // 4 lecturas (1000+1000+1000+200) por trozo
    }

    @Test fun `devuelve el codigo de error de la lectura`() {
        val chunk = ByteArray(3200)
        var first = true
        val n = PcmChunks.fill(chunk) { _, _, len -> if (first) { first = false; len / 2 } else -3 }
        assertEquals(-3, n)
    }

    @Test fun `no se queda en bucle si la lectura no devuelve nada`() {
        var calls = 0
        val n = PcmChunks.fill(ByteArray(3200), maxEmptyReads = 5) { _, _, _ -> calls++; 0 }
        assertEquals(0, n)
        assertEquals(6, calls)
    }
}
