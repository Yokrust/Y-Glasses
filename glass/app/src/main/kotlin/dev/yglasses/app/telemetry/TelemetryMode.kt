package dev.yglasses.app.telemetry

import android.util.Log
import dev.yglasses.app.measure.YgLog
import android.view.KeyEvent
import dev.yglasses.app.gesture.GlassGestureDetector
import dev.yglasses.app.gesture.HudAction
import dev.yglasses.client.OkHttpGlassLink
import dev.yglasses.core.HudState
import dev.yglasses.core.Phase
import dev.yglasses.core.TelemetryLevel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import java.time.ZoneId
import java.util.concurrent.TimeUnit

/**
 * Enganche del HUD de telemetría con [dev.yglasses.app.HudViewModel]: decide cuándo se ve el
 * aviso de una alerta, cuándo suena, y qué hacen los gestos con el panel abierto.
 *
 * - **Alertas** (`alert`): aviso superpuesto en cualquier modo (asistente, escaneo,
 *   teleprompter). No tapa una pregunta en curso: mientras el asistente escucha o piensa, y unos
 *   segundos tras llegar la respuesta (lo que tarda en leerse), esperan en cola. Al mostrarse
 *   cada una suena un TTS corto ("Alerta. nginx caído"), una sola vez por alerta. **Tap** con el
 *   aviso a la vista la reconoce (`telemetry_ack`) y aparece la siguiente.
 * - **Panel** (`info` / `warn` y las alertas): mantener pulsado el touchpad o tecla M lo abre y
 *   lo cierra. Adelante / atrás recorren los tópicos, abajo cierra y tap reconoce una alerta
 *   seleccionada. Mientras está abierto se queda con todos los gestos.
 *
 * Sin temporizadores ni animaciones continuas: solo se repinta cuando cambia algo.
 */
class TelemetryMode(
    private val scope: CoroutineScope,
    private val controller: TelemetryController,
    private val speak: (String) -> Unit,
    private val zone: ZoneId = ZoneId.systemDefault(),
) {
    private val panelOpen = MutableStateFlow(false)
    private val cursor = MutableStateFlow<String?>(null)
    private val held = MutableStateFlow(false)
    private var holdJob: Job? = null
    private var lastPhase: Phase? = null
    private val spoken = LinkedHashSet<String>()

    val state: StateFlow<TelemetryState> get() = controller.state

    /** Aviso de la primera alerta pendiente, o null (sin alertas o retenidas por una respuesta). */
    val overlay: StateFlow<AlertOverlay?> = combine(controller.state, held) { s, hold ->
        if (hold) null else AlertOverlay.of(s.alerts, zone)
    }
        .distinctUntilChanged()
        .onEach { it?.let(::announce) }
        .stateIn(scope, SharingStarted.Eagerly, null)

    /** Panel abierto, o null. */
    val panel: StateFlow<TelemetryPanelScreen?> = combine(controller.state, panelOpen, cursor) { s, open, cur ->
        if (open) TelemetryPanelScreen.render(s, cur, zone) else null
    }
        .distinctUntilChanged()
        .stateIn(scope, SharingStarted.Eagerly, null)

    val panelVisible: Boolean get() = panelOpen.value

    fun start(serverUrl: String) = controller.start(serverUrl)
    fun pause() = controller.pause()
    fun resume() = controller.resume()

    fun close() {
        holdJob?.cancel()
        controller.close()
    }

    /** Mantener pulsado / tecla M: abre o cierra el panel. */
    fun togglePanel() {
        if (panelOpen.value) {
            panelOpen.value = false
            return
        }
        val items = controller.state.value.items
        if (items.none { it.topic == cursor.value }) cursor.value = items.firstOrNull()?.topic
        panelOpen.value = true
    }

    /**
     * Gesto o tecla del HUD. Devuelve true si la telemetría lo ha consumido (aviso a la vista y
     * tap, o panel abierto); false si debe seguir al modo de debajo.
     */
    fun onAction(action: HudAction): Boolean {
        val alert = overlay.value
        if (alert != null && action == HudAction.TAP) {
            controller.ack(alert.id)
            return true
        }
        if (!panelOpen.value) return false
        val items = controller.state.value.items
        val sel = TelemetryPanelScreen.selectedIndex(items, cursor.value)
        when (action) {
            HudAction.FORWARD -> items.getOrNull(sel + 1)?.let { cursor.value = it.topic }
            HudAction.BACKWARD -> items.getOrNull(sel - 1)?.let { cursor.value = it.topic }
            HudAction.DOWN -> panelOpen.value = false
            HudAction.TAP -> items.getOrNull(sel)
                ?.takeIf { it.level == TelemetryLevel.ALERT && !it.acked }
                ?.let { controller.ack(it.id) }
            HudAction.SCAN, HudAction.TELEPROMPTER -> Unit // no se cambia de modo con el panel abierto
        }
        return true
    }

    /**
     * Estado del asistente: las alertas esperan mientras escucha o piensa, y tras una respuesta
     * el tiempo aproximado de leerla / oírla ([answerGraceMs]).
     */
    fun onAssistant(state: HudState) {
        if (state.phase == lastPhase) return
        lastPhase = state.phase
        holdJob?.cancel()
        holdJob = null
        when (state.phase) {
            Phase.LISTENING, Phase.THINKING -> held.value = true
            Phase.ANSWER -> {
                held.value = true
                val grace = answerGraceMs(state.answerLines.sumOf { it.length })
                holdJob = scope.launch {
                    delay(grace)
                    held.value = false
                }
            }
            else -> held.value = false
        }
    }

    private fun announce(alert: AlertOverlay) {
        if (!spoken.add(alert.id)) return
        if (spoken.size > MAX_SPOKEN) spoken.remove(spoken.first())
        controller.state.value.alerts.firstOrNull { it.id == alert.id }?.let { speak(AlertOverlay.speech(it)) }
    }

    companion object {
        private const val TAG = YgLog.TELEMETRY
        private const val MAX_SPOKEN = 200

        /** Lectura en voz alta a ~14 caracteres/s más 1 s, entre 3 y 10 s. */
        fun answerGraceMs(chars: Int): Long = (1_000L + chars * 1_000L / 14).coerceIn(3_000L, 10_000L)

        /** Ping cada 30 s (el asistente usa 15 s): esta conexión solo escucha y gasta menos. */
        private fun httpClient(): OkHttpClient = OkHttpClient.Builder()
            .pingInterval(30, TimeUnit.SECONDS)
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .build()

        /** Dependencias reales: WebSocket propio (OkHttp) y el TTS del ViewModel. */
        fun real(scope: CoroutineScope, speak: (String) -> Unit) = TelemetryMode(
            scope = scope,
            controller = TelemetryController(
                link = OkHttpGlassLink(httpClient = httpClient(), log = { Log.d(TAG, it) }),
                scope = scope,
                log = { Log.w(TAG, it) },
            ),
            speak = speak,
        )
    }
}

/** Gesto y tecla que abren / cierran el panel (no son [HudAction]: no cambian de modo). */
object TelemetryInput {
    fun isPanelGesture(gesture: GlassGestureDetector.Gesture): Boolean =
        gesture == GlassGestureDetector.Gesture.TAP_AND_HOLD

    fun isPanelKey(keyCode: Int): Boolean = keyCode == KeyEvent.KEYCODE_M
}
