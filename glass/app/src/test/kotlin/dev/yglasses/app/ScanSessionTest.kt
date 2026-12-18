package dev.yglasses.app

import dev.yglasses.app.scan.Decoded
import dev.yglasses.app.scan.ScanSession
import dev.yglasses.app.scan.ScanState
import dev.yglasses.scanner.ScanFormat
import dev.yglasses.scanner.ScanResult
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ScanSessionTest {
    private val jpeg = byteArrayOf(1)

    /** Sesión cuyas fotos "contienen" lo que diga [reads] (una entrada por foto; null = nada). */
    private fun TestScope.session(
        reads: List<ScanResult?>,
        hardCalls: MutableList<Boolean> = mutableListOf(),
        camera: () -> ByteArray? = { jpeg },
    ): ScanSession {
        var i = 0
        return ScanSession(
            scope = this,
            grab = { camera() },
            decode = { _, hard ->
                hardCalls += hard
                reads.getOrNull(i++)?.let { Decoded(it, 7) }
            },
            clock = { testScheduler.currentTime },
        )
    }

    private fun qr(text: String) = ScanResult(text, ScanFormat.QR_CODE, 3)
    private fun ean(text: String) = ScanResult(text, ScanFormat.EAN_13, 3)

    @Test fun `un QR se acepta a la primera y para el bucle`() = runTest {
        val hard = mutableListOf<Boolean>()
        val s = session(listOf(null, null, qr("hola")), hard)
        s.start()
        advanceUntilIdle()
        val found = s.state.value as ScanState.Found
        assertEquals("hola", found.decoded.result.text)
        assertEquals(3, hard.size) // no sigue pidiendo fotos
        assertEquals(listOf(false, false, true), hard) // la tercera, a fondo
        assertTrue(s.active)
        // C13: lo que nota el usuario, desde que entra en el modo escaneo hasta la lectura.
        assertEquals(3, found.frames)
        assertEquals(600L, found.elapsedMs) // fotos en 0, 300 y 600 ms
    }

    @Test fun `una foto cada 300 ms`() = runTest {
        val hard = mutableListOf<Boolean>()
        val s = session(List(100) { null }, hard)
        s.start()
        runCurrent()
        assertEquals(1, hard.size)
        advanceTimeBy(301)
        assertEquals(2, hard.size)
        advanceTimeBy(900)
        assertEquals(5, hard.size)
        s.stop()
    }

    @Test fun `un codigo de barras necesita dos lecturas iguales`() = runTest {
        val s = session(listOf(ean("4708116143210"), ean("8412345678905"), null, ean("8412345678905")))
        s.start()
        advanceTimeBy(800) // fotos en 0, 300 y 600 ms: tres lecturas, ninguna confirmada
        assertTrue(s.state.value is ScanState.Scanning)
        advanceUntilIdle()
        assertEquals("8412345678905", (s.state.value as ScanState.Found).decoded.result.text)
    }

    @Test fun `sin codigos se acaba a los 20 s`() = runTest {
        val s = session(List(1000) { null })
        s.start()
        advanceTimeBy(19_000)
        val scanning = s.state.value as ScanState.Scanning
        assertTrue(scanning.elapsedMs in 18_000..19_000)
        assertTrue(scanning.frames > 55)
        advanceTimeBy(1_500)
        assertEquals(ScanState.TimedOut, s.state.value)
    }

    @Test fun `sin camara sigue intentandolo y lo indica`() = runTest {
        val s = session(listOf(qr("x")), camera = { null })
        s.start()
        advanceTimeBy(700)
        val st = s.state.value as ScanState.Scanning
        assertFalse(st.cameraOk)
        assertEquals(0, st.frames)
        s.stop()
    }

    @Test fun `stop sale y start vuelve a empezar la cuenta`() = runTest {
        val s = session(List(1000) { null })
        s.start()
        advanceTimeBy(5_000)
        s.stop()
        assertEquals(ScanState.Off, s.state.value)
        assertFalse(s.active)
        advanceTimeBy(30_000)
        assertEquals(ScanState.Off, s.state.value) // el bucle parado no cambia nada
        s.start()
        advanceTimeBy(19_000)
        assertTrue(s.state.value is ScanState.Scanning)
        s.stop()
    }

    @Test fun `escanear otro ignora unos segundos el codigo que se acaba de leer`() = runTest {
        val s = session(List(100) { qr("mismo") } + listOf(qr("otro")))
        s.start()
        runCurrent()
        assertEquals("mismo", (s.state.value as ScanState.Found).decoded.result.text)
        s.start() // tap: escanear otro, con el mismo código delante
        advanceTimeBy(2_900)
        assertTrue(s.state.value is ScanState.Scanning)
        advanceTimeBy(400) // pasados 3 s, el mismo código vuelve a valer
        assertEquals("mismo", (s.state.value as ScanState.Found).decoded.result.text)
        s.stop()
    }

    @Test fun `un fallo al decodificar no rompe el bucle`() = runTest {
        var n = 0
        val s = ScanSession(
            scope = this,
            grab = { jpeg },
            decode = { _, _ -> if (n++ == 0) error("JPEG roto") else Decoded(qr("ok"), 1) },
            clock = { testScheduler.currentTime },
        )
        s.start()
        advanceUntilIdle()
        assertEquals("ok", (s.state.value as ScanState.Found).decoded.result.text)
    }
}
