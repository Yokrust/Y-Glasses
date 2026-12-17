package dev.yglasses.capture

import android.Manifest
import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.atomic.AtomicInteger

@RunWith(AndroidJUnit4::class)
class MicAudioSourceTest {

    @get:Rule
    val permissions: GrantPermissionRule = GrantPermissionRule.grant(Manifest.permission.RECORD_AUDIO)

    private val mic = MicAudioSource(InstrumentationRegistry.getInstrumentation().targetContext)

    @Test fun emiteTrozosDe3200Bytes() = runBlocking {
        assertEquals(16_000, mic.sampleRate)
        val t0 = SystemClock.elapsedRealtime()
        val chunks = withTimeout(5_000) { mic.record().take(5).toList() }
        val elapsed = SystemClock.elapsedRealtime() - t0
        assertEquals(5, chunks.size)
        chunks.forEach { assertEquals(3200, it.size) }
        Log.i("YG.CaptureTest", "5 trozos en $elapsed ms")
        // 5 × 100 ms de audio: debe ir a tiempo real (con algo de margen por el buffer inicial).
        assertTrue("demasiado rápido: $elapsed ms", elapsed >= 250)
    }

    @Test fun paraAlCancelarYLiberaElMicrofono() = runBlocking {
        val received = AtomicInteger()
        val threeChunks = CompletableDeferred<Unit>()
        val job = launch(Dispatchers.Default) {
            mic.record().collect {
                assertEquals(3200, it.size)
                if (received.incrementAndGet() == 3) threeChunks.complete(Unit)
            }
        }
        withTimeout(5_000) { threeChunks.await() }
        withTimeout(2_000) { job.cancel(); job.join() } // stop() + release() en el finally
        val atCancel = received.get()
        Thread.sleep(400)
        assertEquals("siguió emitiendo tras cancelar", atCancel, received.get())

        // Si no se hubiera liberado, un segundo AudioRecord no podría grabar.
        val again = withTimeout(5_000) { mic.record().take(2).toList() }
        assertEquals(2, again.size)
    }
}
