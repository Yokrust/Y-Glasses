package dev.yglasses.app.teleprompter

import android.content.Context
import android.util.Log
import dev.yglasses.app.measure.YgLog
import dev.yglasses.app.gesture.HudAction
import dev.yglasses.capture.MicAudioSource
import dev.yglasses.client.HttpScriptSource
import dev.yglasses.client.OkHttpGlassLink
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

/**
 * Enganche del teleprompter con [dev.yglasses.app.HudViewModel]: crea un
 * [TeleprompterController] al entrar y lo cierra al salir, traduce los gestos del HUD y expone
 * lo que hay que pintar ([screen], null = fuera del modo).
 *
 * Cada sesión del teleprompter usa su propia conexión con el servidor y su micro; el asistente
 * se pausa mientras tanto (lo hace el ViewModel), así que no hay dos grabaciones a la vez.
 *
 * Gestos dentro del modo: tap = pausa / reanuda · adelante / atrás = una frase ·
 * arriba = otro guion · abajo = salir.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TeleprompterMode(
    scope: CoroutineScope,
    private val factory: (serverUrl: String) -> TeleprompterController,
) {
    private val current = MutableStateFlow<TeleprompterController?>(null)

    val active: Boolean get() = current.value != null

    val screen: StateFlow<TeleprompterScreen?> = current
        .flatMapLatest { c -> c?.state?.map(TeleprompterScreen::render) ?: flowOf(null) }
        .stateIn(scope, SharingStarted.Eagerly, null)

    /** Entra en el modo (o cambia de guion si ya estaba). [scriptId] null = elegir de la lista. */
    fun start(serverUrl: String, scriptId: String?) {
        val c = current.value ?: factory(serverUrl).also { current.value = it }
        c.start(scriptId)
    }

    /** Aplica un gesto. Devuelve true si el modo se ha cerrado. */
    fun onAction(action: HudAction): Boolean {
        val c = current.value ?: return true
        val tele = when (action) {
            HudAction.TAP -> TeleAction.TAP
            HudAction.FORWARD -> TeleAction.FORWARD
            HudAction.BACKWARD -> TeleAction.BACKWARD
            HudAction.TELEPROMPTER -> TeleAction.UP
            HudAction.DOWN -> TeleAction.EXIT
            HudAction.SCAN -> return false // no se escanea mientras se lee
        }
        if (c.onAction(tele)) {
            stop()
            return true
        }
        return false
    }

    /** Solo depuración (extra `teleprompter_partial`): simula un parcial del servidor. */
    fun injectPartial(text: String) = current.value?.injectPartial(text)

    fun onForeground() = current.value?.onForeground()

    fun onBackground() = current.value?.onBackground()

    fun stop() {
        current.value?.close()
        current.value = null
    }

    companion object {
        private const val TAG = YgLog.TELEPROMPTER

        /** Dependencias reales: guiones por HTTP, WebSocket propio y el micro de :capture. */
        fun real(context: Context, scope: CoroutineScope) = TeleprompterMode(scope) { url ->
            TeleprompterController(
                scope = scope,
                scripts = HttpScriptSource(url),
                link = OkHttpGlassLink(log = { Log.i(YgLog.LINK, "teleprompter: $it") }),
                audio = MicAudioSource(context.applicationContext),
                serverUrl = url,
                log = { Log.d(TAG, it) },
            )
        }
    }
}
