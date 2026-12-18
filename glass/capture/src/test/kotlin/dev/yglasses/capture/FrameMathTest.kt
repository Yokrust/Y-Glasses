package dev.yglasses.capture

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.nio.ByteBuffer

class FrameMathTest {

    // --- elección de tamaño ---

    private val phoneSizes = listOf(Dim(1920, 1080), Dim(1280, 720), Dim(640, 480), Dim(640, 360), Dim(320, 240))

    @Test fun `elige 640x360 si existe`() {
        assertEquals(Dim(640, 360), FrameMath.chooseSize(phoneSizes, rotation = 0))
    }

    @Test fun `sin 640x360 elige 640x480`() {
        assertEquals(Dim(640, 480), FrameMath.chooseSize(phoneSizes - Dim(640, 360), rotation = 0))
    }

    @Test fun `con el sensor girado 90 pide un alto de al menos 640`() {
        assertEquals(Dim(1280, 720), FrameMath.chooseSize(phoneSizes, rotation = 90))
        assertEquals(Dim(1280, 720), FrameMath.chooseSize(phoneSizes, rotation = 270))
    }

    @Test fun `si ninguno cubre 640x360 elige el mayor`() {
        assertEquals(Dim(320, 240), FrameMath.chooseSize(listOf(Dim(176, 144), Dim(320, 240)), rotation = 0))
    }

    @Test fun `a igual area gana el mas cercano a 16x9`() {
        assertEquals(Dim(960, 480), FrameMath.chooseSize(listOf(Dim(1024, 450), Dim(960, 480)), rotation = 0))
    }

    @Test fun `sin tamaños devuelve null`() {
        assertNull(FrameMath.chooseSize(emptyList(), rotation = 0))
    }

    // --- recorte 16:9 ---

    @Test fun `recorte 16x9 centrado`() {
        assertEquals(Crop(0, 60, 640, 360), FrameMath.centerCrop(640, 480))
        assertEquals(Crop(0, 0, 1280, 720), FrameMath.centerCrop(1280, 720))
        assertEquals(Crop(0, 184, 480, 270), FrameMath.centerCrop(480, 640)) // vertical (emulador)
        assertEquals(Crop(112, 0, 1776, 1000), FrameMath.centerCrop(2000, 1000)) // sobra ancho
    }

    @Test fun `recorte con coordenadas y tamaños pares`() {
        for (w in 30..60) for (h in 30..60) {
            val c = FrameMath.centerCrop(w, h)
            assertEquals(0, c.left % 2); assertEquals(0, c.top % 2)
            assertEquals(0, c.width % 2); assertEquals(0, c.height % 2)
            assert(c.left + c.width <= w && c.top + c.height <= h) { "$c fuera de ${w}x$h" }
        }
    }

    @Test fun `normaliza rotaciones`() {
        assertEquals(270, FrameMath.normalizeRotation(-90))
        assertEquals(90, FrameMath.normalizeRotation(450))
        assertEquals(0, FrameMath.normalizeRotation(360))
    }

    // --- giro de la foto (C5) ---

    @Test fun `glass EE2 horizontal natural usa el giro del sensor`() {
        assertEquals(0, FrameMath.frameRotation(sensorOrientation = 0, displayRotation = 0))
        assertEquals(90, FrameMath.frameRotation(sensorOrientation = 90, displayRotation = 0)) // emulador glass_ee2
    }

    @Test fun `telefono con la actividad fija en horizontal no gira la foto`() {
        // Sensor trasero típico de teléfono (90°) y pantalla girada 90° (ROTATION_90): antes salía girada.
        assertEquals(0, FrameMath.frameRotation(sensorOrientation = 90, displayRotation = 90))
        // Algunos teléfonos montan el sensor a 270°.
        assertEquals(180, FrameMath.frameRotation(sensorOrientation = 270, displayRotation = 90))
        // Horizontal invertido (ROTATION_270).
        assertEquals(180, FrameMath.frameRotation(sensorOrientation = 90, displayRotation = 270))
    }

    @Test fun `telefono en vertical`() {
        assertEquals(90, FrameMath.frameRotation(sensorOrientation = 90, displayRotation = 0))
    }

    @Test fun `camara delantera en espejo`() {
        assertEquals(0, FrameMath.frameRotation(sensorOrientation = 270, displayRotation = 90, frontFacing = true))
        assertEquals(270, FrameMath.frameRotation(sensorOrientation = 270, displayRotation = 0, frontFacing = true))
    }

    @Test fun `la orientacion del dispositivo solo corrige giros de 180`() {
        // Teléfono en horizontal "al revés" con la actividad fija en landscape: la pantalla sigue
        // en ROTATION_90 (dispositivo a 270°), pero el acelerómetro dice 90° → la foto se da la vuelta.
        assertEquals(180, FrameMath.frameRotation(90, displayRotation = 90, deviceOrientation = 90))
        // Coincide con la pantalla: nada cambia.
        assertEquals(0, FrameMath.frameRotation(90, displayRotation = 90, deviceOrientation = 270))
        // Otro eje (teléfono en vertical con la actividad horizontal): se ignora.
        assertEquals(0, FrameMath.frameRotation(90, displayRotation = 90, deviceOrientation = 0))
        assertEquals(0, FrameMath.frameRotation(90, displayRotation = 90, deviceOrientation = 180))
        // Glass con la cabeza inclinada más de 45°: se ignora; boca abajo, se corrige.
        assertEquals(0, FrameMath.frameRotation(0, displayRotation = 0, deviceOrientation = 90))
        assertEquals(180, FrameMath.frameRotation(0, displayRotation = 0, deviceOrientation = 180))
    }

    @Test fun `redondeo de la orientacion con histeresis`() {
        assertEquals(0, FrameMath.snapOrientation(10))
        assertEquals(90, FrameMath.snapOrientation(80))
        assertEquals(0, FrameMath.snapOrientation(350))
        assertEquals(270, FrameMath.snapOrientation(260))
        assertNull(FrameMath.snapOrientation(-1)) // plano: sin dato
        assertEquals(90, FrameMath.snapOrientation(-1, previous = 90))
        // Cerca de la bisectriz no cambia hasta pasar la histéresis.
        assertEquals(0, FrameMath.snapOrientation(55, previous = 0))
        assertEquals(90, FrameMath.snapOrientation(65, previous = 0))
        assertEquals(0, FrameMath.snapOrientation(305, previous = 0))
        assertEquals(270, FrameMath.snapOrientation(290, previous = 0))
    }

    @Test fun `luminancia media del plano Y`() {
        val w = 64; val h = 32
        val uniform = ByteArray(w * h * 3 / 2) { if (it < w * h) 200.toByte() else 0 }
        assertEquals(200, FrameMath.meanLuma(uniform, w, h))
        // Mitad izquierda negra y derecha blanca → ~128 (la croma no cuenta).
        val split = ByteArray(w * h * 3 / 2) { i -> if (i < w * h && i % w >= w / 2) 255.toByte() else 0 }
        assertEquals(128.0, FrameMath.meanLuma(split, w, h, step = 1).toDouble(), 1.0)
    }

    @Test fun `la rotacion calculada da una foto derecha`() {
        // De punta a punta: un frame "vertical" del sensor de un teléfono (sensor 90°) en una
        // actividad horizontal (pantalla 90°) no se gira: sale tal cual, solo recortado y escalado.
        val img = sample(16, 8)
        val rot = FrameMath.frameRotation(sensorOrientation = 90, displayRotation = 90)
        assertArrayEquals(img.nv21(), convert(img, 2, rot, Dim(16, 8)))
    }

    // --- rango de fps ---

    @Test fun `rango de fps`() {
        assertEquals(15 to 15, FrameMath.chooseFpsRange(listOf(15 to 15, 7 to 30, 30 to 30, 15 to 30)))
        assertEquals(15 to 30, FrameMath.chooseFpsRange(listOf(30 to 30, 15 to 30)))
        assertEquals(5 to 10, FrameMath.chooseFpsRange(listOf(5 to 10)))
        assertEquals(15000 to 30000, FrameMath.chooseFpsRange(listOf(15000 to 30000, 30000 to 30000)))
        assertNull(FrameMath.chooseFpsRange(emptyList()))
    }

    // --- YUV_420_888 → NV21 ---

    /** Imagen YUV 4:2:0 de referencia, sin strides. */
    private class Yuv(val w: Int, val h: Int, val y: ByteArray, val u: ByteArray, val v: ByteArray) {
        fun nv21(): ByteArray {
            val out = ByteArray(w * h * 3 / 2)
            y.copyInto(out)
            for (i in u.indices) { out[w * h + 2 * i] = v[i]; out[w * h + 2 * i + 1] = u[i] }
            return out
        }

        /** Gira 90° en sentido horario: R(x, y) = S(y, h-1-x). */
        fun rotate90(): Yuv {
            fun rot(src: ByteArray, sw: Int, sh: Int) = ByteArray(src.size) { i ->
                val x = i % sh; val yy = i / sh // destino de ancho sh
                src[(sh - 1 - x) * sw + yy]
            }
            return Yuv(h, w, rot(y, w, h), rot(u, w / 2, h / 2), rot(v, w / 2, h / 2))
        }

        fun rotate(deg: Int): Yuv = (0 until deg / 90).fold(this) { img, _ -> img.rotate90() }

        /** Planos con relleno al final de cada fila y U/V intercalados (pixelStride 2) o separados. */
        fun planes(pixelStride: Int, pad: Int = 3): Triple<PlaneData, PlaneData, PlaneData> {
            val yRow = w + pad
            val yBuf = ByteArray(yRow * h) { 0x55 }
            for (r in 0 until h) y.copyInto(yBuf, r * yRow, r * w, r * w + w)
            val cw = w / 2; val ch = h / 2
            return if (pixelStride == 2) {
                val row = w + pad // como en los móviles: U y V comparten un buffer VU/UV intercalado
                val shared = ByteArray(row * ch + 1) { 0x55 }
                for (r in 0 until ch) for (c in 0 until cw) {
                    shared[r * row + 2 * c] = u[r * cw + c]
                    shared[r * row + 2 * c + 1] = v[r * cw + c]
                }
                val uBuf = ByteBuffer.wrap(shared)
                val vBuf = ByteBuffer.wrap(shared, 1, shared.size - 1).slice()
                Triple(PlaneData(ByteBuffer.wrap(yBuf), yRow, 1), PlaneData(uBuf, row, 2), PlaneData(vBuf, row, 2))
            } else {
                val row = cw + pad
                fun plane(src: ByteArray) = ByteArray(row * ch).also { b ->
                    for (r in 0 until ch) src.copyInto(b, r * row, r * cw, r * cw + cw)
                }
                Triple(PlaneData(ByteBuffer.wrap(yBuf), yRow, 1), PlaneData(ByteBuffer.wrap(plane(u)), row, 1), PlaneData(ByteBuffer.wrap(plane(v)), row, 1))
            }
        }
    }

    private fun sample(w: Int, h: Int) = Yuv(
        w, h,
        ByteArray(w * h) { (it * 7 + 3).toByte() },
        ByteArray(w * h / 4) { (it * 5 + 100).toByte() },
        ByteArray(w * h / 4) { (it * 11 + 200).toByte() },
    )

    private fun convert(img: Yuv, pixelStride: Int, rotation: Int, out: Dim): ByteArray {
        val (y, u, v) = img.planes(pixelStride)
        return FrameMath.yuvToNv21(y, u, v, img.w, img.h, rotation, out)
    }

    @Test fun `conversion exacta con pixelStride 2 y filas con relleno`() {
        val img = sample(16, 8)
        assertArrayEquals(img.nv21(), convert(img, pixelStride = 2, rotation = 0, out = Dim(16, 8)))
    }

    @Test fun `conversion exacta con planos separados`() {
        val img = sample(16, 8)
        assertArrayEquals(img.nv21(), convert(img, pixelStride = 1, rotation = 0, out = Dim(16, 8)))
    }

    @Test fun `gira segun la orientacion del sensor`() {
        val img = sample(8, 16) // vertical: girado 90/270 queda 16×8
        for (rot in listOf(90, 270)) {
            assertArrayEquals("rotación $rot", img.rotate(rot).nv21(), convert(img, 2, rot, Dim(16, 8)))
        }
        val wide = sample(16, 8)
        assertArrayEquals("rotación 180", wide.rotate(180).nv21(), convert(wide, 2, 180, Dim(16, 8)))
    }

    @Test fun `recorta el centro antes de escalar`() {
        // 16×12 → recorte 16×9 → par: 16×8 desde la fila 2. Con salida 16×8 no hay escalado.
        val img = sample(16, 12)
        val got = convert(img, 2, 0, Dim(16, 8))
        val expectedY = img.y.copyOfRange(2 * 16, 10 * 16)
        assertArrayEquals(expectedY, got.copyOfRange(0, 16 * 8))
        // Croma: filas 1..4 de la croma de origen (8×6).
        val expectedV0 = img.v[1 * 8]
        assertEquals(expectedV0, got[16 * 8])
    }

    @Test fun `escala a 640x360 una imagen uniforme`() {
        val w = 1280; val h = 720
        val img = Yuv(w, h, ByteArray(w * h) { 100 }, ByteArray(w * h / 4) { 50 }, ByteArray(w * h / 4) { -56 })
        val out = convert(img, 2, 0, FrameMath.OUTPUT)
        assertEquals(640 * 360 * 3 / 2, out.size)
        for (i in 0 until 640 * 360) assertEquals(100.toByte(), out[i])
        for (i in 640 * 360 until out.size step 2) {
            assertEquals((-56).toByte(), out[i]); assertEquals(50.toByte(), out[i + 1])
        }
    }

    @Test fun `escalado bilineal conserva un degradado horizontal`() {
        val w = 1280; val h = 720
        val img = Yuv(w, h, ByteArray(w * h) { (it % w / 5).toByte() }, ByteArray(w * h / 4), ByteArray(w * h / 4))
        val out = convert(img, 1, 0, FrameMath.OUTPUT)
        // La columna ox de la salida corresponde a x = 2·ox + 0,5 → luma ≈ (2·ox + 0,5) / 5.
        for (ox in listOf(0, 100, 320, 639)) {
            val expected = ((2 * ox + 0.5) / 5).toInt()
            val got = out[ox].toInt() and 0xFF
            assert(kotlin.math.abs(got - expected) <= 1) { "columna $ox: $got vs $expected" }
        }
    }
}
