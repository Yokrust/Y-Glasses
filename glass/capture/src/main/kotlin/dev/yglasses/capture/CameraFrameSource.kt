package dev.yglasses.capture

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.display.DisplayManager
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.util.Range
import android.view.Display
import android.view.OrientationEventListener
import android.view.Surface
import dev.yglasses.core.FrameSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Cámara trasera con Camera2 que entrega la foto actual en JPEG 640×360 al instante.
 *
 * Uso:
 * ```
 * val camera = CameraFrameSource(context)
 * camera.open()                       // en onStart(): empieza el flujo de frames
 * val jpeg = camera.capture()         // cuando haga falta: JPEG 640×360 o null
 * camera.close()                      // en onStop(): libera cámara, sesión, reader e hilo
 * ```
 *
 * Funcionamiento: [open] mantiene una petición repetida hacia un `ImageReader` YUV_420_888 de
 * baja resolución (el tamaño más pequeño que cubra 640×360 tras girar, ver
 * [FrameMath.chooseSize]) y se queda siempre con el último frame. [capture] no abre ninguna
 * captura nueva: gira ese frame según `SENSOR_ORIENTATION` y la rotación de la pantalla (ver
 * [FrameMath.frameRotation]: en un teléfono con la actividad fija en horizontal la foto sale
 * derecha), recorta el centro a 16:9, lo escala a 640×360 y lo comprime a JPEG con calidad
 * [jpegQuality].
 *
 * Log (tag `YG.CameraFrameSource`): tamaño y giro elegidos al abrir, ms de apertura y hasta el
 * primer frame, y en cada [capture] los ms de conversión y JPEG, la luminancia media (para ver la
 * autoexposición), los fps reales desde la apertura y el giro aplicado.
 *
 * Robustez: [open] y [close] se pueden llamar varias veces (si ya está abierta / cerrada no hace
 * nada) y se puede volver a abrir tras cerrar. Los errores de cámara (no hay cámara, la usa otra
 * app, se desconecta…) se registran en el log y hacen que [capture] devuelva null; para
 * recuperarse basta con volver a llamar a [open]. Lo único que lanza excepción es la falta del
 * permiso CAMERA ([SecurityException]): los permisos los pide la UI con [CapturePermissions].
 *
 * **Revisar en la Glass EE2 real** (no se puede probar en el emulador):
 * - Sensor de 8 MP: comprobar qué tamaños YUV ofrece (`Log` "tamaño elegido") y que se elige uno
 *   pequeño (640×480 o 1280×720), no el completo, y que `SENSOR_ORIENTATION` es la que
 *   esperamos (probablemente 0, al ser un dispositivo horizontal; en el emulador es 90). Mirar
 *   que la foto sale derecha y que el campo de visión del recorte 16:9 coincide con lo que mira
 *   el usuario.
 * - Consumo y calor: la cámara abierta en streaming continuo es de lo que más gasta y calienta
 *   la EE2 (la batería es pequeña y el módulo está junto a la sien). Por eso se pide la AE a ~15
 *   fps ([FrameMath.chooseFpsRange]). **Recomendación: abrir la cámara solo mientras la app está
 *   en primer plano** (`onStart`/`onStop`) y medir temperatura y batería en una sesión larga; si
 *   aun así calienta, abrirla solo al empezar a escuchar (cuesta ~0,3-0,5 s de apertura más la
 *   convergencia de la autoexposición).
 * - Autoexposición/enfoque: los primeros frames tras [open] pueden salir oscuros o desenfocados;
 *   medir cuánto tarda en converger en la Glass.
 */
class CameraFrameSource(
    context: Context,
    private val jpegQuality: Int = 70,
    private val output: Dim = FrameMath.OUTPUT,
) : FrameSource {

    private val appContext = context.applicationContext
    private val manager = appContext.getSystemService(Context.CAMERA_SERVICE) as CameraManager

    /** Serializa open() (close() puede llegar en cualquier momento y desde cualquier hilo). */
    private val openMutex = Mutex()

    /** Protege [current] y [latest]. */
    private val lock = Any()
    private var current: Opened? = null
    private var latest: Image? = null
    private var latestAtMs = 0L

    /** Recursos de una apertura. Se liberan juntos. */
    private class Opened(
        val thread: HandlerThread,
        val handler: Handler,
        val reader: ImageReader,
        val sensorOrientation: Int,
        val frontFacing: Boolean,
        val openedAtMs: Long,
    ) {
        @Volatile var device: CameraDevice? = null
        @Volatile var session: CameraCaptureSession? = null
        /** Frames recibidos y hora del primero (para los fps reales). Solo en el hilo de [handler]. */
        @Volatile var frames = 0
        @Volatile var firstFrameAtMs = 0L
        /** Último giro aplicado, para registrarlo solo cuando cambia. */
        @Volatile var lastRotation = -1

        /** Mientras open() espera callbacks en [thread], el hilo no se puede parar. */
        @Volatile var opening = true
        val firstFrame = CompletableDeferred<Unit>()

        fun release() {
            runCatching { session?.close() }
            runCatching { device?.close() }
            runCatching { reader.close() }
            if (!opening) thread.quitSafely() // si no, lo para open() al terminar
        }
    }

    /** Orientación física del dispositivo (redondeada a 90°), o null si no se sabe o está plano. */
    @Volatile private var deviceOrientation: Int? = null
    private val orientationListener: OrientationEventListener? = runCatching {
        object : OrientationEventListener(appContext) {
            override fun onOrientationChanged(orientation: Int) {
                deviceOrientation = FrameMath.snapOrientation(orientation, deviceOrientation)
            }
        }
    }.getOrNull()

    /** true si la cámara está abierta y entregando (o a punto de entregar) frames. */
    val isOpen: Boolean get() = synchronized(lock) { current?.session != null }

    /**
     * Abre la cámara y arranca el flujo de frames. No hace nada si ya está abierta.
     * Los errores de cámara se registran en el log (y [capture] devolverá null), no se lanzan.
     *
     * @throws SecurityException si falta el permiso CAMERA.
     */
    override suspend fun open() {
        openMutex.withLock {
            if (synchronized(lock) { current } == null) doOpen()
        }
    }

    private suspend fun doOpen() {
        CapturePermissions.requireGranted(appContext, Manifest.permission.CAMERA, "CameraFrameSource.open()")
        val t0 = SystemClock.elapsedRealtime()
        val cameraId: String
        val chars: CameraCharacteristics
        val sensorOrientation: Int
        val frontFacing: Boolean
        val rotation: Int
        val size: Dim
        try {
            cameraId = findBackCamera() ?: run {
                Log.e(TAG, "no hay ninguna cámara")
                return
            }
            chars = manager.getCameraCharacteristics(cameraId)
            sensorOrientation = FrameMath.normalizeRotation(chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0)
            frontFacing = chars.get(CameraCharacteristics.LENS_FACING) == CameraMetadata.LENS_FACING_FRONT
            orientationListener?.takeIf { it.canDetectOrientation() }?.enable()
            rotation = currentRotation(sensorOrientation, frontFacing)
            val sizes = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                ?.getOutputSizes(ImageFormat.YUV_420_888)
                ?.map { Dim(it.width, it.height) }
                .orEmpty()
            size = FrameMath.chooseSize(sizes, rotation, output) ?: run {
                Log.e(TAG, "la cámara $cameraId no ofrece YUV_420_888")
                return
            }
            Log.i(
                TAG,
                "cámara $cameraId: sensor $sensorOrientation°, pantalla ${displayRotation()}°, " +
                    "dispositivo ${deviceOrientation?.let { "$it°" } ?: "?"} → giro $rotation°, tamaño elegido $size de $sizes",
            )
        } catch (e: Exception) {
            Log.e(TAG, "no se pudo consultar la cámara: ${e.message}", e)
            return
        }

        val thread = HandlerThread("yglasses-camera").apply { start() }
        val handler = Handler(thread.looper)
        val reader = ImageReader.newInstance(size.width, size.height, ImageFormat.YUV_420_888, MAX_IMAGES)
        val o = Opened(thread, handler, reader, sensorOrientation, frontFacing, t0)
        reader.setOnImageAvailableListener({ onImage(o, it) }, handler)
        synchronized(lock) { current = o }
        try {
            val device = openDevice(cameraId, o)
            o.device = device
            if (!isCurrent(o)) return // close() mientras abría: lo libera el finally
            val session = createSession(device, reader.surface, handler)
            o.session = session
            if (!isCurrent(o)) return

            val request = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(reader.surface)
                set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
                val afModes = chars.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES) ?: IntArray(0)
                if (CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE in afModes) {
                    set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                }
                val fps = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
                    ?.map { it.lower to it.upper }
                    ?.let { FrameMath.chooseFpsRange(it, TARGET_FPS) }
                if (fps != null) set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, Range(fps.first, fps.second))
                Log.i(TAG, "fps de AE: $fps")
            }.build()
            session.setRepeatingRequest(request, null, handler)
            Log.i(TAG, "cámara abierta en ${SystemClock.elapsedRealtime() - t0} ms")
        } catch (e: CancellationException) {
            invalidate(o)
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "no se pudo abrir la cámara: ${e.message}", e)
            invalidate(o)
        } finally {
            o.opening = false
            if (!isCurrent(o)) o.release() // ahora sí para también el hilo
        }
    }

    /**
     * Última imagen en JPEG [output] (640×360), o null si la cámara no está abierta o ha fallado.
     * Justo después de [open] espera hasta [FIRST_FRAME_TIMEOUT_MS] al primer frame.
     */
    override suspend fun capture(): ByteArray? {
        val o = synchronized(lock) { current } ?: run {
            Log.w(TAG, "capture() con la cámara cerrada: llama antes a open()")
            return null
        }
        if (withTimeoutOrNull(FIRST_FRAME_TIMEOUT_MS) { o.firstFrame.await() } == null) {
            Log.e(TAG, "la cámara no ha entregado ningún frame en $FIRST_FRAME_TIMEOUT_MS ms")
            return null
        }
        return withContext(Dispatchers.Default) {
            try {
                val t0 = SystemClock.elapsedRealtime()
                val nv21 = synchronized(lock) {
                    val image = latest
                    if (image == null || current !== o) {
                        Log.w(TAG, "capture(): la cámara se cerró o falló")
                        return@withContext null
                    }
                    val age = SystemClock.elapsedRealtime() - latestAtMs
                    if (age > STALE_FRAME_MS) Log.w(TAG, "el último frame tiene $age ms: ¿se ha parado la cámara?")
                    val rotation = currentRotation(o.sensorOrientation, o.frontFacing)
                    if (rotation != o.lastRotation) {
                        if (o.lastRotation >= 0) Log.i(TAG, "giro de la foto: ${o.lastRotation}° → $rotation°")
                        o.lastRotation = rotation
                    }
                    toNv21(image, rotation)
                }
                val t1 = SystemClock.elapsedRealtime()
                val luma = FrameMath.meanLuma(nv21, output.width, output.height)
                val jpeg = ByteArrayOutputStream(64 * 1024).use { out ->
                    val ok = YuvImage(nv21, ImageFormat.NV21, output.width, output.height, null)
                        .compressToJpeg(Rect(0, 0, output.width, output.height), jpegQuality, out)
                    if (!ok) throw IOException("compressToJpeg falló")
                    out.toByteArray()
                }
                // Formato leído por tools/glass-bench-latency.sh: no cambiar el principio de la línea.
                Log.d(
                    TAG,
                    "capture(): ${jpeg.size} B, conversión ${t1 - t0} ms + JPEG ${SystemClock.elapsedRealtime() - t1} ms" +
                        " · luma $luma · ${fps(o)} fps · giro ${o.lastRotation}°",
                )
                jpeg
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "capture() falló: ${e.message}", e)
                null
            }
        }
    }

    /**
     * Libera cámara, sesión, reader e hilo. Se puede llamar varias veces y desde cualquier hilo.
     * No bloquea: deja de entregar frames al momento y lo lento (cerrar sesión y dispositivo,
     * ~0,1–0,15 s en el emulador) se hace en el hilo de la cámara. Importa con la cámara bajo
     * demanda (C17), que cierra tras cada pregunta justo cuando llega la respuesta.
     */
    override fun close() {
        val o = synchronized(lock) { current } ?: return
        invalidate(o, inBackground = true)
        orientationListener?.disable()
        Log.i(TAG, "cámara cerrada (${o.frames} frames, ${fps(o)} fps)")
    }

    // --- interno ---

    private fun isCurrent(o: Opened) = synchronized(lock) { current === o }

    /**
     * Quita [o] si sigue siendo la apertura actual, cierra el último frame y libera todo; con
     * [inBackground], la liberación se hace en el hilo de la cámara (si sigue vivo).
     */
    private fun invalidate(o: Opened, inBackground: Boolean = false) {
        synchronized(lock) {
            if (current === o) {
                current = null
                latest?.close()
                latest = null
            }
        }
        o.firstFrame.complete(Unit) // que capture() no espere a un frame que no llegará
        if (!inBackground || !o.handler.post { o.release() }) o.release()
    }

    private fun onImage(o: Opened, reader: ImageReader) {
        val image = try {
            reader.acquireLatestImage()
        } catch (e: IllegalStateException) {
            Log.w(TAG, "acquireLatestImage: ${e.message}")
            null
        } ?: return
        synchronized(lock) {
            if (current !== o) {
                image.close()
                return
            }
            latest?.close()
            latest = image
            latestAtMs = SystemClock.elapsedRealtime()
        }
        if (o.frames++ == 0) {
            o.firstFrameAtMs = latestAtMs
            Log.i(TAG, "primer frame a ${latestAtMs - o.openedAtMs} ms de open()")
        }
        o.firstFrame.complete(Unit)
    }

    private fun toNv21(image: Image, rotation: Int): ByteArray {
        val p = image.planes
        fun plane(i: Int) = PlaneData(p[i].buffer, p[i].rowStride, p[i].pixelStride)
        return FrameMath.yuvToNv21(plane(0), plane(1), plane(2), image.width, image.height, rotation, output)
    }

    /** Rotación actual de la pantalla en grados (0, 90, 180 o 270). */
    private fun displayRotation(): Int = runCatching {
        val dm = appContext.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        (dm.getDisplay(Display.DEFAULT_DISPLAY)?.rotation ?: Surface.ROTATION_0) * 90
    }.getOrDefault(0)

    private fun currentRotation(sensorOrientation: Int, frontFacing: Boolean): Int =
        FrameMath.frameRotation(sensorOrientation, displayRotation(), frontFacing, deviceOrientation)

    /** fps reales desde el primer frame, con un decimal (0 si aún no hay dos frames). */
    private fun fps(o: Opened): String {
        val ms = SystemClock.elapsedRealtime() - o.firstFrameAtMs
        val f = if (o.frames < 2 || ms <= 0) 0.0 else (o.frames - 1) * 1000.0 / ms
        return "%.1f".format(java.util.Locale.ROOT, f)
    }

    private fun findBackCamera(): String? {
        val ids = manager.cameraIdList
        return ids.firstOrNull {
            manager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == CameraMetadata.LENS_FACING_BACK
        } ?: ids.firstOrNull() // la Glass tiene una sola cámara: si no se declara "trasera", la primera
    }

    @SuppressLint("MissingPermission") // comprobado en open() con requireGranted
    private suspend fun openDevice(id: String, o: Opened): CameraDevice =
        suspendCancellableCoroutine { cont ->
            manager.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    if (cont.isActive) cont.resume(camera) else camera.close()
                }

                override fun onDisconnected(camera: CameraDevice) {
                    Log.w(TAG, "cámara desconectada (¿otra app la ha cogido?)")
                    fail(camera, IOException("cámara desconectada"))
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    Log.e(TAG, "error de cámara $error")
                    fail(camera, IOException("error de cámara $error"))
                }

                private fun fail(camera: CameraDevice, e: Exception) {
                    if (cont.isActive) cont.resumeWithException(e)
                    camera.close()
                    invalidate(o) // capture() devolverá null hasta un nuevo open()
                }
            }, o.handler)
        }

    @Suppress("DEPRECATION") // createCaptureSession(SessionConfiguration) es API 28; la Glass es API 27
    private suspend fun createSession(device: CameraDevice, surface: Surface, handler: Handler): CameraCaptureSession =
        suspendCancellableCoroutine { cont ->
            device.createCaptureSession(listOf(surface), object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    if (cont.isActive) cont.resume(session) else session.close()
                }

                override fun onConfigureFailed(session: CameraCaptureSession) {
                    if (cont.isActive) cont.resumeWithException(IOException("no se pudo configurar la sesión de cámara"))
                }
            }, handler)
        }

    companion object {
        private const val TAG = "YG.CameraFrameSource"
        /** Uno lo retenemos como "último frame" y acquireLatestImage necesita otros dos. */
        private const val MAX_IMAGES = 3
        private const val TARGET_FPS = 15
        const val FIRST_FRAME_TIMEOUT_MS = 2_000L
        private const val STALE_FRAME_MS = 2_000L
    }
}
