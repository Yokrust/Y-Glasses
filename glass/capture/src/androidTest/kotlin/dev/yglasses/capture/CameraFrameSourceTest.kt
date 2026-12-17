package dev.yglasses.capture

import android.Manifest
import android.graphics.BitmapFactory
import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class CameraFrameSourceTest {

    @get:Rule
    val permissions: GrantPermissionRule = GrantPermissionRule.grant(Manifest.permission.CAMERA)

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val camera = CameraFrameSource(context)

    @After fun tearDown() = camera.close()

    @Test fun captureDevuelveUnJpeg640x360() = runBlocking {
        val t0 = SystemClock.elapsedRealtime()
        camera.open()
        val tOpen = SystemClock.elapsedRealtime()
        val first = camera.capture()
        val tFirst = SystemClock.elapsedRealtime()
        assertNotNull("capture() devolvió null", first)
        assertJpeg640x360(first!!)

        // Latencia en régimen: la cámara ya está abierta y hay frames.
        val times = LongArray(10) {
            val s = SystemClock.elapsedRealtime()
            assertJpeg640x360(camera.capture()!!)
            SystemClock.elapsedRealtime() - s
        }
        times.sort()
        Log.i(TAG, "LATENCIA open=${tOpen - t0} ms, primer capture=${tFirst - tOpen} ms, " +
            "capture en régimen: mediana=${times[5]} ms min=${times[0]} max=${times[9]} ms, ${first.size} B")

        // Copia para mirar a mano que la foto sale derecha (adb pull).
        File(context.getExternalFilesDir(null), "capture-test.jpg").writeBytes(first)
    }

    @Test fun captureSinOpenDevuelveNull() = runBlocking {
        assertNull(camera.capture())
    }

    @Test fun toleraLlamadasRepetidasYReabrir() = runBlocking {
        camera.open()
        camera.open() // no-op
        assertTrue(camera.isOpen)
        assertNotNull(camera.capture())
        camera.close()
        camera.close() // no-op
        assertNull(camera.capture())
        camera.open() // se puede volver a abrir
        assertJpeg640x360(camera.capture()!!)
    }

    private fun assertJpeg640x360(jpeg: ByteArray) {
        assertEquals("SOI", 0xFF, jpeg[0].toInt() and 0xFF)
        assertEquals("SOI", 0xD8, jpeg[1].toInt() and 0xFF)
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, opts)
        assertEquals(640, opts.outWidth)
        assertEquals(360, opts.outHeight)
    }

    private companion object { const val TAG = "YG.CaptureTest" }
}
