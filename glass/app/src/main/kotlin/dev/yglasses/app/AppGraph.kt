package dev.yglasses.app

import android.content.Context
import dev.yglasses.app.fake.FakeAssistant
import dev.yglasses.core.Assistant
import dev.yglasses.core.Speaker

/**
 * Costura de integración: el ÚNICO sitio donde :app decide qué [Assistant] usa.
 *
 * El resto de la app solo ve la interfaz [Assistant]. Ciclo de vida: [HudViewModel] llama a
 * [createAssistant] al arrancar y cada vez que cambia la URL, y si el asistente implementa
 * [AutoCloseable] lo cierra al cambiar de URL o al destruirse la actividad. El [Speaker] lo crea
 * y lo cierra [HudViewModel]; el asistente no debe cerrarlo.
 *
 * Se llama en el hilo principal.
 */
object AppGraph {

    /**
     * Crea el asistente para [serverUrl] (ws:// o wss://, ya validada).
     *
     * @param context contexto de aplicación (sirve para Camera2 / AudioRecord en :capture).
     * @param speaker voz de salida; ya creada, puede que el motor aún no esté listo.
     */
    fun createAssistant(context: Context, serverUrl: String, speaker: Speaker): Assistant =
        // INTEGRACIÓN: cambiar esta línea por `createRealAssistant(context, serverUrl, speaker)`.
        FakeAssistant(speaker, serverUrl)

    // INTEGRACIÓN: plantilla del asistente real (descomentar y ajustar a la firma de AssistantController).
    // private fun createRealAssistant(context: Context, serverUrl: String, speaker: Speaker): Assistant =
    //     AssistantController(
    //         link = OkHttpGlassLink(),                 // :client
    //         frames = Camera2FrameSource(context),     // :capture
    //         audio = MicAudioSource(context),          // :capture
    //         speaker = speaker,
    //     ).also { it.start(serverUrl) }
}
