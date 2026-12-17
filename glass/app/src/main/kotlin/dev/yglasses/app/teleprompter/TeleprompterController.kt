package dev.yglasses.app.teleprompter

import dev.yglasses.core.AudioSource
import dev.yglasses.core.ClientMessage
import dev.yglasses.core.ConnectionState
import dev.yglasses.core.GlassLink
import dev.yglasses.core.ListenMode
import dev.yglasses.core.ServerEvent
import dev.yglasses.core.teleprompter.ReadingTracker
import dev.yglasses.core.teleprompter.Script
import dev.yglasses.core.teleprompter.ScriptLayout
import dev.yglasses.core.teleprompter.ScriptSource
import dev.yglasses.core.teleprompter.ScriptSummary
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** Lo que ve el usuario del teleprompter. */
sealed interface TeleprompterState {
    data class Loading(val message: String) : TeleprompterState

    /** Lista de guiones del servidor; [selected] es el resaltado. */
    data class Choosing(val scripts: List<ScriptSummary>, val selected: Int) : TeleprompterState

    /** Algo falló al cargar; tap reintenta. */
    data class Failed(val message: String) : TeleprompterState

    data class Reading(
        val script: Script,
        val layout: ScriptLayout,
        /** Palabras ya leídas (ver [ReadingTracker.position]). */
        val position: Int,
        /** En pausa por el usuario (tap) o por salir de primer plano. */
        val paused: Boolean,
        /** El micro está transmitiendo al servidor. */
        val listening: Boolean,
        /** Estado de la conexión si no está lista ("conectando…"); null = conectado. */
        val connection: String?,
        /** Aviso corto (micro sin permiso, error del servidor…). */
        val notice: String? = null,
    ) : TeleprompterState {
        val finished: Boolean get() = position >= script.words.size
    }
}

/** Acciones del teleprompter (vienen de los gestos del HUD). */
enum class TeleAction { TAP, FORWARD, BACKWARD, UP, EXIT }

/**
 * Modo teleprompter: elige un guion del servidor, transmite el micro sin parar con
 * transcripción parcial (`listen_start` con `partial: true`, modo dictado) y avanza el guion con
 * [ReadingTracker] según lo que va diciendo el lector.
 *
 * - Tap: pausa / reanuda (al final del guion, vuelve a empezar).
 * - Adelante / atrás: una frase a mano. Reinicia la escucha en el servidor (otro `listen_start`)
 *   para que la ventana de audio no traiga palabras de antes del salto, y descarta los parciales
 *   viejos hasta que llega el `seq = 1` del nuevo.
 * - Arriba: vuelve a la lista de guiones.
 * - El micro solo transmite leyendo, sin pausa, sin terminar y con conexión.
 *
 * **Hilos:** como [dev.yglasses.core.AssistantController], [scope] debe ser de un solo hilo.
 */
class TeleprompterController(
    private val scope: CoroutineScope,
    private val scripts: ScriptSource,
    private val link: GlassLink,
    private val audio: AudioSource,
    private val serverUrl: String,
    private val charsPerLine: Int = CHARS_PER_LINE,
    private val log: (String) -> Unit = {},
) {
    private val _state = MutableStateFlow<TeleprompterState>(TeleprompterState.Loading("cargando guiones…"))
    val state: StateFlow<TeleprompterState> = _state.asStateFlow()

    private var tracker: ReadingTracker? = null
    private var observers: List<Job> = emptyList()
    private var loadJob: Job? = null
    private var recording: Job? = null
    private var connected = false
    private var linkOpen = false
    /** Tras un `listen_start`, los parciales con seq ≠ 1 son de la escucha anterior. */
    private var awaitingFresh = false
    private var lastSeq = 0
    private var lastAction: (() -> Unit)? = null

    /** Abre el modo: con [scriptId] carga ese guion; sin él, la lista. */
    fun start(scriptId: String?) {
        if (observers.isEmpty()) {
            observers = listOf(
                scope.launch { link.connection.collect(::onConnection) },
                scope.launch { link.events.collect(::onEvent) },
            )
        }
        openLink()
        if (scriptId.isNullOrBlank()) loadList() else loadScript(scriptId)
    }

    /** Devuelve true si el modo debe cerrarse. */
    fun onAction(action: TeleAction): Boolean {
        if (action == TeleAction.EXIT) return true
        when (val s = _state.value) {
            is TeleprompterState.Loading -> Unit
            is TeleprompterState.Failed -> if (action == TeleAction.TAP) lastAction?.invoke()
            is TeleprompterState.Choosing -> when (action) {
                TeleAction.FORWARD -> _state.value = s.copy(selected = (s.selected + 1).coerceAtMost(s.scripts.lastIndex))
                TeleAction.BACKWARD -> _state.value = s.copy(selected = (s.selected - 1).coerceAtLeast(0))
                TeleAction.TAP -> s.scripts.getOrNull(s.selected)?.let { loadScript(it.id) }
                else -> Unit
            }
            is TeleprompterState.Reading -> when (action) {
                TeleAction.TAP -> if (s.finished) moveTo(0, resume = true) else setPaused(!s.paused)
                TeleAction.FORWARD -> moveTo(s.script.nextSentence(s.position))
                TeleAction.BACKWARD -> moveTo(s.script.previousSentence(s.position))
                TeleAction.UP -> { stopStreaming(); tracker = null; loadList() }
                TeleAction.EXIT -> Unit
            }
        }
        return false
    }

    /** Solo depuración: aplica [text] como si fuera un parcial del servidor. */
    fun injectPartial(text: String) = applyPartial(text)

    /** La app deja de verse: pausa, suelta el micro y cierra la conexión. */
    fun onBackground() {
        (_state.value as? TeleprompterState.Reading)?.let { _state.value = it.copy(paused = true) }
        stopStreaming()
        closeLink()
    }

    /** La app vuelve a verse: reconecta. Sigue en pausa hasta que el usuario toque. */
    fun onForeground() = openLink()

    fun close() {
        loadJob?.cancel()
        stopStreaming()
        observers.forEach { it.cancel() }
        observers = emptyList()
        closeLink()
    }

    // ---- guiones -----------------------------------------------------------------------------

    private fun loadList() {
        lastAction = ::loadList
        _state.value = TeleprompterState.Loading("cargando guiones…")
        loadJob?.cancel()
        loadJob = scope.launch {
            val list = try {
                scripts.list()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.value = TeleprompterState.Failed("no pude cargar los guiones: ${e.message ?: e::class.simpleName}")
                return@launch
            }
            _state.value = if (list.isEmpty()) {
                TeleprompterState.Failed("el servidor no tiene guiones")
            } else {
                TeleprompterState.Choosing(list, 0)
            }
        }
    }

    private fun loadScript(id: String) {
        lastAction = { loadScript(id) }
        _state.value = TeleprompterState.Loading("abriendo guion…")
        loadJob?.cancel()
        loadJob = scope.launch {
            val script = try {
                scripts.load(id)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.value = TeleprompterState.Failed("no pude abrir «$id»: ${e.message ?: e::class.simpleName}")
                return@launch
            }
            tracker = ReadingTracker(script)
            _state.value = TeleprompterState.Reading(
                script = script,
                layout = ScriptLayout(script, charsPerLine),
                position = 0,
                paused = false,
                listening = false,
                connection = if (connected) null else "conectando…",
            )
            log("guion «${script.title}»: ${script.words.size} palabras")
            syncStreaming()
        }
    }

    // ---- lectura -----------------------------------------------------------------------------

    private fun setPaused(paused: Boolean) {
        val s = _state.value as? TeleprompterState.Reading ?: return
        _state.value = s.copy(paused = paused, notice = null)
        syncStreaming()
    }

    private fun moveTo(position: Int, resume: Boolean = false) {
        val s = _state.value as? TeleprompterState.Reading ?: return
        val t = tracker ?: return
        t.jumpTo(position)
        _state.value = s.copy(position = t.position, paused = if (resume) false else s.paused)
        // La ventana de audio del servidor aún tiene lo dicho antes del salto: se empieza otra.
        if (recording != null) sendListenStart()
        syncStreaming()
    }

    private fun applyPartial(text: String) {
        val s = _state.value as? TeleprompterState.Reading ?: return
        val t = tracker ?: return
        val u = t.update(text)
        log("parcial «$text» → ${u.position}/${s.script.words.size} (${u.kind}, ${"%.1f".format(u.score)})")
        if (u.position != s.position) _state.value = s.copy(position = u.position, notice = null)
        if (t.finished) syncStreaming()
    }

    /** Enciende o apaga el micro según el estado. */
    private fun syncStreaming() {
        val s = _state.value as? TeleprompterState.Reading
        val should = s != null && !s.paused && !s.finished && connected
        if (should && recording == null) startStreaming()
        if (!should && recording != null) stopStreaming()
        (_state.value as? TeleprompterState.Reading)?.let {
            val listening = recording != null
            if (it.listening != listening) _state.value = it.copy(listening = listening)
        }
    }

    private fun startStreaming() {
        if (!sendListenStart()) return
        recording = scope.launch {
            try {
                audio.record().collect { link.sendAudio(it) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                recording = null
                link.send(ClientMessage.Cancel)
                val msg = if (e is SecurityException) "sin permiso de micrófono" else "micrófono no disponible"
                (_state.value as? TeleprompterState.Reading)?.let {
                    _state.value = it.copy(paused = true, listening = false, notice = msg)
                }
            }
        }
    }

    private fun sendListenStart(): Boolean {
        val ok = link.send(
            ClientMessage.ListenStart(audio.sampleRate, partial = true, mode = ListenMode.DICTATION),
        )
        if (ok) {
            awaitingFresh = true
            lastSeq = 0
        }
        return ok
    }

    private fun stopStreaming() {
        val job = recording ?: return
        recording = null
        job.cancel()
        if (connected) link.send(ClientMessage.Cancel)
        (_state.value as? TeleprompterState.Reading)?.let {
            if (it.listening) _state.value = it.copy(listening = false)
        }
    }

    // ---- servidor ----------------------------------------------------------------------------

    private fun openLink() {
        if (linkOpen) return
        linkOpen = true
        link.connect(serverUrl)
    }

    private fun closeLink() {
        if (!linkOpen) return
        linkOpen = false
        link.close()
    }

    private fun onConnection(c: ConnectionState) {
        connected = c is ConnectionState.Connected
        if (!connected) recording?.let { it.cancel(); recording = null } // el servidor perdió la escucha
        val label = when (c) {
            is ConnectionState.Connected -> null
            ConnectionState.Connecting -> "conectando…"
            is ConnectionState.Reconnecting -> "reconectando en ${(c.delayMs + 999) / 1000} s"
            ConnectionState.Disconnected -> "sin conexión"
        }
        (_state.value as? TeleprompterState.Reading)?.let { _state.value = it.copy(connection = label) }
        syncStreaming()
    }

    private fun onEvent(e: ServerEvent) {
        when (e) {
            is ServerEvent.TranscriptPartial -> {
                if (recording == null) return
                if (awaitingFresh) {
                    // seq = 0: servidor que no numera; se acepta.
                    if (e.seq > 1) return
                    awaitingFresh = false
                } else if (e.seq in 1..lastSeq) {
                    return
                }
                lastSeq = e.seq
                applyPartial(e.text)
            }
            is ServerEvent.Error -> (_state.value as? TeleprompterState.Reading)?.let {
                if (recording != null) _state.value = it.copy(notice = e.message)
            }
            else -> Unit
        }
    }

    companion object {
        /** Caracteres por línea del teleprompter a 21 sp en el HUD de 640 px (como las respuestas). */
        const val CHARS_PER_LINE = 32
    }
}
