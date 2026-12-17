package dev.yglasses.scanner

import dev.yglasses.scanner.SyntheticCode.Scene
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CodeScannerTest {
    private val scanner = CodeScanner()
    private val w = 640
    private val h = 360

    /** Un ejemplo válido por formato (EAN/UPC con su dígito de control correcto). */
    private val samples = listOf(
        ScanFormat.QR_CODE to "https://example.com/manual?id=42",
        ScanFormat.DATA_MATRIX to "LOTE-2026-0042",
        ScanFormat.EAN_13 to "8412345678905",
        ScanFormat.EAN_8 to "96385074",
        ScanFormat.UPC_A to "036000291452",
        ScanFormat.CODE_128 to "PALET-7731-B",
        ScanFormat.CODE_39 to "ABC-1234",
    )

    /** Módulo razonable para cada formato en una foto de 640×360 a ~30-50 cm. */
    private fun moduleFor(f: ScanFormat) = when (f) {
        ScanFormat.QR_CODE, ScanFormat.DATA_MATRIX -> 5f
        ScanFormat.CODE_39 -> 2.5f
        else -> 3f
    }

    private fun decode(text: String, f: ScanFormat, scene: Scene, tryHarder: Boolean = false) =
        scanner.decode(SyntheticCode.render(text, f, scene), w, h, tryHarder)

    private fun assertReads(text: String, f: ScanFormat, scene: Scene, tryHarder: Boolean = false) {
        val r = assertNotNull(decode(text, f, scene, tryHarder), "no lee $f en $scene")
        assertEquals(text, r.text, "texto de $f")
        assertEquals(f, r.format)
    }

    @Test fun `lee todos los formatos de frente`() {
        for ((f, text) in samples) assertReads(text, f, Scene(modulePx = moduleFor(f)))
    }

    @Test fun `lee todos los formatos con ruido, desenfoque y poco contraste`() {
        for ((f, text) in samples) {
            // El desenfoque es una media de 3 px: con barras de 3 px las borraría, así que +1 px de
            // módulo, sin pasarse del ancho de la foto (el Code 128 es largo).
            val fit = 600f / (SyntheticCode.encode(text, f).width + 8)
            val scene = Scene(modulePx = minOf(moduleFor(f) + 1f, fit), noiseSigma = 10f, blur = 1, contrast = 0.75f, seed = 7)
            // Lo que no saca la pasada rápida lo saca la pasada a fondo (la app alterna ambas).
            val r = decode(text, f, scene) ?: decode(text, f, scene, tryHarder = true)
            println("ruido+desenfoque $f: ${r?.let { if (it.tryHarder) "a fondo" else "rápida" } ?: "NO"}")
            assertEquals(text, assertNotNull(r, "no lee $f").text)
        }
    }

    @Test fun `QR girado en cualquier angulo con la pasada rapida`() {
        for (angle in listOf(15f, 30f, 45f, 60f, 90f, 135f, 180f, 270f, 330f)) {
            assertReads("yglasses://config?server=ws%3A%2F%2F10.0.2.2%3A8000%2Fws", ScanFormat.QR_CODE, Scene(modulePx = 4f, angleDeg = angle, noiseSigma = 12f))
        }
    }

    @Test fun `Data Matrix poco inclinado o girado en angulo recto`() {
        for (angle in listOf(-10f, -5f, 5f, 10f, 90f, 180f, 270f)) {
            assertReads("LOTE-2026-0042", ScanFormat.DATA_MATRIX, Scene(modulePx = 5f, angleDeg = angle, noiseSigma = 4f))
            // Con más ruido, la pasada a fondo (suavizada) es la que lo garantiza.
            assertReads("LOTE-2026-0042", ScanFormat.DATA_MATRIX, Scene(modulePx = 5f, angleDeg = angle, noiseSigma = 12f), tryHarder = true)
        }
    }

    @Test fun `Data Matrix a 15 grados con ruido solo tras suavizar`() {
        val scene = Scene(modulePx = 5f, angleDeg = 15f, noiseSigma = 10f, seed = 1)
        assertNull(decode("LOTE-2026-0042", ScanFormat.DATA_MATRIX, scene))
        assertReads("LOTE-2026-0042", ScanFormat.DATA_MATRIX, scene, tryHarder = true)
    }

    @Test fun `codigos de barras inclinados y del reves`() {
        for ((f, text) in samples.filter { it.first !in setOf(ScanFormat.QR_CODE, ScanFormat.DATA_MATRIX) }) {
            for (angle in listOf(-8f, 6f, 180f)) {
                assertReads(text, f, Scene(modulePx = moduleFor(f), angleDeg = angle, noiseSigma = 6f, barHeightPx = 120f))
            }
        }
    }

    @Test fun `codigo de barras vertical solo con la pasada a fondo`() {
        val scene = Scene(modulePx = 2.5f, angleDeg = 90f, barHeightPx = 140f, noiseSigma = 6f)
        assertNull(decode("8412345678905", ScanFormat.EAN_13, scene), "la pasada rápida no gira la imagen")
        assertReads("8412345678905", ScanFormat.EAN_13, scene, tryHarder = true)
        // En vertical solo caben 360 px: un Code 128 numérico corto (modo C, 2 dígitos por símbolo).
        assertReads("77310042", ScanFormat.CODE_128, scene, tryHarder = true)
        assertReads("8412345678905", ScanFormat.EAN_13, scene.copy(angleDeg = 270f), tryHarder = true)
    }

    @Test fun `QR pequeno descentrado entre el desorden`() {
        assertReads("hola", ScanFormat.QR_CODE, Scene(modulePx = 3f, centerX = 0.25f, centerY = 0.3f, angleDeg = 20f, noiseSigma = 6f))
    }

    @Test fun `texto UTF-8 en el QR`() {
        assertReads("Válvula Nº 3 · presión ≤ 6 bar", ScanFormat.QR_CODE, Scene(modulePx = 4f))
    }

    @Test fun `escena sin codigo no devuelve nada`() {
        val empty = ByteArray(w * h) { ((it % w) * 255 / w).toByte() }
        assertNull(scanner.decode(empty, w, h))
        assertNull(scanner.decode(empty, w, h, tryHarder = true))
    }

    @Test fun `se limita a los formatos pedidos`() {
        val onlyQr = CodeScanner(setOf(ScanFormat.QR_CODE))
        assertNull(onlyQr.decode(SyntheticCode.render("8412345678905", ScanFormat.EAN_13, Scene(modulePx = 3f)), w, h))
    }

    /**
     * Mide la pasada rápida y la pasada a fondo en 640×360, con y sin código. No falla por
     * tiempo (depende de la máquina): imprime las medianas para decidir cuándo usar TRY_HARDER.
     */
    @Test fun `tiempos de decodificacion en 640x360`() {
        val withQr = SyntheticCode.render("https://example.com/manual?id=42", ScanFormat.QR_CODE, Scene(modulePx = 4f, noiseSigma = 8f))
        val withEan = SyntheticCode.render("8412345678905", ScanFormat.EAN_13, Scene(modulePx = 3f, noiseSigma = 8f))
        val nothing = SyntheticCode.render("x", ScanFormat.QR_CODE, Scene(modulePx = 0.01f, noiseSigma = 8f))
        // Calentar el JIT.
        repeat(30) { scanner.decode(withQr, w, h); scanner.decode(nothing, w, h, tryHarder = true) }

        fun median(img: ByteArray, hard: Boolean): Double {
            val times = (1..40).map {
                val t0 = System.nanoTime()
                scanner.decode(img, w, h, hard)
                (System.nanoTime() - t0) / 1e6
            }.sorted()
            return times[times.size / 2]
        }
        val rows = listOf("QR" to withQr, "EAN-13" to withEan, "sin código" to nothing).map { (name, img) ->
            Triple(name, median(img, false), median(img, true))
        }
        println("── Decodificación 640×360 (mediana de 40, JVM de escritorio) ──")
        for ((name, fast, hard) in rows) println("  %-11s rápida %6.2f ms · a fondo %6.2f ms".format(name, fast, hard))
        assertTrue(rows.all { it.second > 0 })
    }
}
