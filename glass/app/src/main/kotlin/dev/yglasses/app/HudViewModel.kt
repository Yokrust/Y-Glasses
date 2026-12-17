package dev.yglasses.app

import android.app.Application
import android.os.SystemClock
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.yglasses.app.gesture.HudAction
import dev.yglasses.app.hud.AnswerCard
import dev.yglasses.app.hud.CardHistory
import dev.yglasses.app.hud.CardNav
import dev.yglasses.app.hud.HudScreen
import dev.yglasses.app.hud.Notice
import dev.yglasses.app.tts.AndroidSpeaker
import dev.yglasses.core.Assistant
import dev.yglasses.core.HudState
import dev.yglasses.core.Phase
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/**
 * Estado de la pantalla que sobrevive a la recreación de la actividad: el asistente, el TTS,
 * el historial de tarjetas, la tarjeta seleccionada y los avisos.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class HudViewModel(app: Application) : AndroidViewModel(app) {

    /** Qué debe hacer la actividad tras una acción. */
    enum class Effect { NONE, REQUEST_MIC_PERMISSION, EXIT }

    private val settings = ServerSettings(app)
    private val speaker = AndroidSpeaker(app)

    private val assistantFlow = MutableStateFlow(AppGraph.createAssistant(app, settings.serverUrl, speaker))
    private val assistant: Assistant get() = assistantFlow.value

    private val history = CardHistory()
    private val cards = MutableStateFlow<List<AnswerCard>>(emptyList())
    private val cursor = MutableStateFlow<Int?>(null)
    private val transientNotice = MutableStateFlow<Notice?>(null)
    private val permissionNotice = MutableStateFlow<Notice?>(null)
    private var noticeJob: Job? = null
    private var lastIdleDownAt = 0L
    private var pendingAsk: String? = null

    private val live: StateFlow<HudState> = assistantFlow
        .flatMapLatest { it.state }
        .stateIn(viewModelScope, SharingStarted.Eagerly, assistant.state.value)

    val screen: StateFlow<HudScreen> =
        combine(live, cards, cursor, transientNotice, permissionNotice) { s, c, cur, n, p ->
            HudScreen.render(s, c, cur, n ?: p)
        }.stateIn(viewModelScope, SharingStarted.Eagerly, HudScreen.render(live.value, emptyList(), null, null))

    val serverUrl: String get() = settings.serverUrl

    /** El micro está concedido; sin él, el tap vuelve a pedir el permiso. */
    var micGranted = true

    init {
        viewModelScope.launch {
            var lastPhase: Phase? = null
            live.collect { s ->
                if (history.observe(s, System.currentTimeMillis())) cards.value = history.cards
                // Si empieza algo nuevo mientras se mira el historial, se vuelve al directo.
                if (s.phase != lastPhase && s.phase in LIVE_INTERRUPTS) cursor.value = null
                lastPhase = s.phase
                // Pregunta llegada antes de conectar (extra `ask` al arrancar): se lanza al estar listo.
                if (s.phase == Phase.IDLE) pendingAsk?.let { pendingAsk = null; assistant.ask(it) }
            }
        }
    }

    /** Aplica una acción de gesto o tecla. */
    fun onAction(action: HudAction): Effect {
        val liveShowsNewest = CardNav.liveShowsNewest(live.value, cards.value)
        when (action) {
            HudAction.TAP -> {
                cursor.value = null
                if (!micGranted) return Effect.REQUEST_MIC_PERMISSION
                assistant.toggleListening()
            }

            HudAction.BACKWARD -> {
                val next = CardNav.back(cursor.value, cards.value.size, liveShowsNewest)
                if (next == cursor.value) {
                    showNotice(if (next == null) "No hay respuestas anteriores" else "Es la primera respuesta")
                }
                cursor.value = next
            }

            HudAction.FORWARD -> {
                if (cursor.value == null) showNotice("Ya estás en la respuesta actual")
                cursor.value = CardNav.forward(cursor.value, cards.value.size, liveShowsNewest)
            }

            HudAction.DOWN -> {
                if (cursor.value != null) {
                    cursor.value = null
                    return Effect.NONE
                }
                val busy = live.value.phase == Phase.LISTENING || live.value.phase == Phase.THINKING
                assistant.cancel()
                if (!busy) {
                    // Sin nada en curso, dos deslizamientos seguidos hacia abajo cierran la app.
                    val now = SystemClock.elapsedRealtime()
                    if (now - lastIdleDownAt < EXIT_WINDOW_MS) return Effect.EXIT
                    lastIdleDownAt = now
                    showNotice("Desliza otra vez hacia abajo para salir", durationMs = EXIT_WINDOW_MS)
                }
            }
        }
        return Effect.NONE
    }

    /** Pregunta por texto. Si aún no hay conexión, se guarda y se envía al conectar. */
    fun ask(text: String) {
        cursor.value = null
        if (live.value.phase == Phase.OFFLINE) pendingAsk = text else assistant.ask(text)
    }

    /**
     * Cambia la URL si [url] es válida y distinta de la actual: la guarda y crea un asistente nuevo.
     * Devuelve false si la URL no es válida.
     */
    fun setServerUrl(url: String): Boolean {
        if (!ServerSettings.isValid(url)) {
            showNotice("URL no válida: $url", Notice.Kind.WARN, durationMs = 6_000)
            return false
        }
        val clean = url.trim()
        if (clean != settings.serverUrl) {
            settings.serverUrl = clean
            val old = assistant
            cursor.value = null
            assistantFlow.value = AppGraph.createAssistant(getApplication(), clean, speaker)
            (old as? AutoCloseable)?.close()
        }
        return true
    }

    /** La app vuelve a verse: reconecta y reabre la cámara. */
    fun onForeground() {
        (assistant as? Pausable)?.resume()
    }

    /**
     * La app deja de verse (Home, pantalla apagada, gafas quitadas): suelta cámara, micro y
     * conexión para no gastar batería ni calentar el pod. Lo que estuviera en curso se cancela.
     */
    fun onBackground() {
        pendingAsk = null
        (assistant as? Pausable)?.pause()
    }

    /** Muestra la URL activa unos segundos (al arrancar o al cambiarla). */
    fun announceServer() = showNotice("servidor: ${settings.serverUrl}", durationMs = 3_500)

    /** Aviso persistente de permisos; null lo quita. */
    fun setPermissionWarning(text: String?) {
        permissionNotice.value = text?.let { Notice(it, Notice.Kind.WARN) }
    }

    private fun showNotice(text: String, kind: Notice.Kind = Notice.Kind.INFO, durationMs: Long = 2_000) {
        noticeJob?.cancel()
        transientNotice.value = Notice(text, kind)
        noticeJob = viewModelScope.launch {
            delay(durationMs)
            transientNotice.value = null
        }
    }

    override fun onCleared() {
        (assistant as? AutoCloseable)?.close()
        speaker.close()
    }

    private companion object {
        const val EXIT_WINDOW_MS = 2_500L
        val LIVE_INTERRUPTS = setOf(Phase.LISTENING, Phase.THINKING, Phase.ANSWER, Phase.ERROR)
    }
}
