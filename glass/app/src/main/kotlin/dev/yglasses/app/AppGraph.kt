package dev.yglasses.app

import android.content.Context
import android.util.Log
import dev.yglasses.app.measure.DebugCaptureLink
import dev.yglasses.app.measure.HudMetrics
import dev.yglasses.app.measure.InjectableAudioSource
import dev.yglasses.app.measure.MeasureSettings
import dev.yglasses.app.measure.YgLog
import dev.yglasses.capture.CameraFrameSource
import dev.yglasses.capture.MicAudioSource
import dev.yglasses.client.OkHttpGlassLink
import dev.yglasses.core.Assistant
import dev.yglasses.core.AssistantController
import dev.yglasses.core.ClientMessage
import dev.yglasses.core.GlassLink
import dev.yglasses.core.HudState
import dev.yglasses.core.Speaker
import dev.yglasses.core.SpeechEndpointer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.io.File

/**
 * Costura de integración: el ÚNICO sitio donde :app decide qué [Assistant] usa.
 *
 * El resto de la app solo ve la interfaz [Assistant]. Ciclo de vida: [HudViewModel] llama a
 * [createAssistant] al arrancar y cada vez que cambia la URL, y si el asistente implementa
 * [AutoCloseable] lo cierra al cambiar de URL o al destruirse la actividad. El [Speaker] lo crea
 * y lo cierra [HudViewModel]; el asistente no debe cerrarlo.
 *
 * Para probar la UI sin servidor, sustituye el cuerpo por `FakeAssistant(speaker, serverUrl)`.
 *
 * Se llama en el hilo principal.
 */
object AppGraph {

    /**
     * Crea el asistente para [serverUrl] (ws:// o wss://, ya validada por [ServerSettings]).
     *
     * @param context contexto de aplicación (Camera2 / AudioRecord en :capture).
     * @param speaker voz de salida; ya creada, puede que el motor aún no esté listo.
     */
    fun createAssistant(context: Context, serverUrl: String, speaker: Speaker): Assistant =
        RealAssistant(context.applicationContext, serverUrl, speaker, MeasureSettings.get(context))
}

/**
 * Acciones para medir en hardware (extras de adb, ver [dev.yglasses.app.measure.MeasureExtras]).
 */
interface MeasureHooks {
    /** Frecuencia del audio que espera [injectAudio]. */
    val sampleRate: Int

    /** Envía `reset` (borra la memoria corta del servidor). false si no hay conexión. */
    fun resetMemory(): Boolean

    /**
     * La próxima escucha usará [pcm16] (mono, [sampleRate]) en lugar del micro. false si esta
     * build no lo permite (release).
     */
    fun injectAudio(pcm16: ByteArray): Boolean
}

/**
 * Asistente que puede soltar sus recursos (cámara, micro, conexión) mientras la app no se ve.
 * [HudViewModel] llama a [pause] al salir de primer plano y a [resume] al volver.
 */
interface Pausable {
    fun pause()
    fun resume()
}

/**
 * Asistente que presta su cámara al escáner de códigos, para que el modo escaneo no abra una
 * segunda cámara (Camera2 solo deja abrir una vez la misma cámara, y cada apertura cuesta
 * ~0,3 s y batería).
 */
interface CameraShare {
    /**
     * Foto actual (JPEG 640×360) de la cámara que el asistente ya tiene abierta, o null si no
     * está disponible (pausado, sin permiso, cámara aún abriéndose…). No abre nada.
     */
    suspend fun snapshot(): ByteArray?
}

/**
 * Asistente real: [AssistantController] (:core) + WebSocket (:client) + cámara y micro (:capture).
 *
 * Tiene su propio scope en el hilo principal, como exige [AssistantController]. [pause] libera
 * conexión, cámara y micro hasta [resume]; [close] los libera para siempre. Comparte su cámara
 * con el escáner ([CameraShare]).
 *
 * Instrumentación (plan de pruebas en hardware, sección 5): log por pregunta (`YG.Assistant`),
 * umbrales del detector de [MeasureSettings], `hello` con lo que cabe en el HUD ([HudMetrics]),
 * cámara bajo demanda (C17) y, solo en debug, volcados ([DebugCaptureLink]) y audio inyectado
 * ([InjectableAudioSource]).
 */
private class RealAssistant(
    context: Context,
    private val serverUrl: String,
    speaker: Speaker,
    private val measure: MeasureSettings,
) : Assistant, Pausable, CameraShare, MeasureHooks, AutoCloseable {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val link: GlassLink = OkHttpGlassLink(log = { Log.i(YgLog.LINK, it) }).let { base ->
        if (!BuildConfig.DEBUG) base
        else DebugCaptureLink(
            delegate = base,
            dir = context.getExternalFilesDir("debug") ?: File(context.filesDir, "debug"),
            dumpAudio = { measure.dumpAudio },
            dumpFrame = { measure.dumpFrame },
            log = { Log.i(YgLog.DEBUG, it) },
        )
    }
    private val camera = CameraFrameSource(context)
    private val mic = MicAudioSource(context)
    private val injectable = if (BuildConfig.DEBUG) InjectableAudioSource(mic) else null

    /** Fijo durante la vida del asistente: cambiarlo ([MeasureSettings.cameraOnDemand]) lo recrea. */
    private val cameraOnDemand = measure.cameraOnDemand
    private var scanCloseJob: Job? = null

    private val controller = AssistantController(
        link = link,
        frames = camera,
        audio = injectable ?: mic,
        speaker = speaker,
        scope = scope,
        endpointer = { rate -> SpeechEndpointer(rate, measure.endpointer) },
        log = { Log.i(YgLog.ASSISTANT, it) },
        cameraOnDemand = cameraOnDemand,
        hello = {
            HudMetrics.await(HELLO_WAIT_MS)?.let {
                ClientMessage.Hello(HudMetrics.clientName(BuildConfig.VERSION_NAME), it.maxLines, it.charsPerLine)
            }
        },
    ).also {
        Log.i(YgLog.MEASURE, "asistente para ${serverUrl.substringBefore('?')} · ${measure.describe()}")
        it.start(serverUrl)
    }

    override val state: StateFlow<HudState> get() = controller.state

    override fun toggleListening() {
        scanCloseJob?.cancel() // la cámara del escáner la cierra ya el controlador tras la foto
        controller.toggleListening()
    }

    override fun ask(text: String) {
        scanCloseJob?.cancel()
        controller.ask(text)
    }

    override fun cancel() = controller.cancel()

    /**
     * `capture()` es seguro entre hilos. Con la cámara siempre abierta no abre nada: la abre y
     * cierra el controlador. Con la cámara bajo demanda (C17) el escáner la abre al pedir fotos
     * y se cierra sola [SCAN_IDLE_CLOSE_MS] después de la última.
     */
    override suspend fun snapshot(): ByteArray? {
        if (cameraOnDemand) {
            scanCloseJob?.cancel()
            if (!camera.isOpen) runCatching { camera.open() }.onFailure { Log.w(YgLog.SCAN, "no se pudo abrir la cámara: ${it.message}") }
            scanCloseJob = scope.launch {
                delay(SCAN_IDLE_CLOSE_MS)
                camera.close()
            }
        }
        return camera.capture()
    }

    override val sampleRate: Int get() = mic.sampleRate

    override fun resetMemory(): Boolean = controller.resetMemory()

    override fun injectAudio(pcm16: ByteArray): Boolean {
        val target = injectable ?: return false
        target.inject(pcm16)
        return true
    }

    /** Cierra cámara, micro y conexión; cancela lo que estuviera en curso. */
    override fun pause() = controller.stop()

    /** Vuelve a conectar y abrir la cámara. Idempotente: no hace nada si ya está en marcha. */
    override fun resume() = controller.start(serverUrl)

    override fun close() {
        controller.stop()
        scope.cancel()
    }

    private companion object {
        /** Lo que se espera a que la vista del HUD esté medida antes de enviar `hello`. */
        const val HELLO_WAIT_MS = 3_000L
        const val SCAN_IDLE_CLOSE_MS = 2_000L
    }
}
