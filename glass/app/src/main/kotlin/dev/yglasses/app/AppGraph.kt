package dev.yglasses.app

import android.content.Context
import dev.yglasses.capture.CameraFrameSource
import dev.yglasses.capture.MicAudioSource
import dev.yglasses.client.OkHttpGlassLink
import dev.yglasses.core.Assistant
import dev.yglasses.core.AssistantController
import dev.yglasses.core.HudState
import dev.yglasses.core.Speaker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.StateFlow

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
        RealAssistant(context.applicationContext, serverUrl, speaker)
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
 * Asistente real: [AssistantController] (:core) + WebSocket (:client) + cámara y micro (:capture).
 *
 * Tiene su propio scope en el hilo principal, como exige [AssistantController]. [pause] libera
 * conexión, cámara y micro hasta [resume]; [close] los libera para siempre.
 */
private class RealAssistant(
    context: Context,
    private val serverUrl: String,
    speaker: Speaker,
) : Assistant, Pausable, AutoCloseable {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val link = OkHttpGlassLink()

    private val controller = AssistantController(
        link = link,
        frames = CameraFrameSource(context),
        audio = MicAudioSource(context),
        speaker = speaker,
        scope = scope,
    ).also { it.start(serverUrl) }

    override val state: StateFlow<HudState> get() = controller.state
    override fun toggleListening() = controller.toggleListening()
    override fun ask(text: String) = controller.ask(text)
    override fun cancel() = controller.cancel()

    /** Cierra cámara, micro y conexión; cancela lo que estuviera en curso. */
    override fun pause() = controller.stop()

    /** Vuelve a conectar y abrir la cámara. Idempotente: no hace nada si ya está en marcha. */
    override fun resume() = controller.start(serverUrl)

    override fun close() {
        controller.stop()
        scope.cancel()
    }
}
