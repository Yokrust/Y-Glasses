package dev.yglasses.app

import android.app.Application
import android.os.SystemClock
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.yglasses.app.gesture.HudAction
import dev.yglasses.app.hud.AnswerCard
import dev.yglasses.app.hud.CardHistory
import dev.yglasses.app.hud.CardNav
import dev.yglasses.app.hud.HudScreen
import dev.yglasses.app.hud.Notice
import dev.yglasses.app.hud.ScanScreen
import dev.yglasses.app.inventory.InventoryClient
import dev.yglasses.app.inventory.InventoryController
import dev.yglasses.app.inventory.InventoryScreen
import dev.yglasses.app.measure.MeasureExtras
import dev.yglasses.app.measure.MeasureSettings
import dev.yglasses.app.measure.Wav
import dev.yglasses.app.measure.YgLog
import dev.yglasses.app.scan.Decoded
import dev.yglasses.app.scan.JpegLuminance
import dev.yglasses.app.scan.ScanSession
import dev.yglasses.app.scan.ScanState
import dev.yglasses.app.scan.TestPatternFrames
import dev.yglasses.app.telemetry.TelemetryMode
import dev.yglasses.app.teleprompter.TeleprompterMode
import dev.yglasses.app.tts.AndroidSpeaker
import dev.yglasses.core.Assistant
import dev.yglasses.core.HudState
import dev.yglasses.core.Phase
import dev.yglasses.scanner.CodeScanner
import dev.yglasses.scanner.ScanContent
import dev.yglasses.scanner.ScanFormat
import kotlinx.coroutines.Dispatchers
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
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Estado de la pantalla que sobrevive a la recreación de la actividad: el asistente, el TTS,
 * el historial de tarjetas, la tarjeta seleccionada, los avisos y el modo escaneo.
 *
 * **Modo escaneo** (tap con dos dedos, tecla S o extra `scan`): busca QR / códigos de barras en
 * las fotos de la cámara que ya tiene abierta el asistente ([CameraShare]), una cada ~300 ms,
 * y para al encontrar uno ([ScanSession]). Mientras dura, los gestos van al escáner: tap aplica
 * una configuración de Y-Glasses (o vuelve a escanear), deslizar hacia abajo sale. Sin
 * resultados, sale solo a los 20 s; al salir de primer plano también.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class HudViewModel(app: Application) : AndroidViewModel(app) {

    /** Qué debe hacer la actividad tras una acción. */
    enum class Effect { NONE, REQUEST_MIC_PERMISSION, EXIT }

    private val settings = ServerSettings(app)
    private val measure = MeasureSettings.get(app)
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
    /** Extras de medida que necesitan conexión y llegaron antes de conectar (`reset`, `ask_audio`). */
    private var pendingReset = false
    private var pendingAudio: ByteArray? = null

    /** Modo teleprompter (deslizar hacia arriba, tecla T o extra `teleprompter`). */
    val teleprompter = TeleprompterMode.real(app, viewModelScope)

    /** HUD de telemetría (alertas superpuestas y panel): conexión propia, en cualquier modo. */
    val telemetry = TelemetryMode.real(viewModelScope) { speaker.speak(it) }

    private val codeScanner by lazy { CodeScanner() }
    /** Fuente de fotos de depuración (`scan_test_payload`); null = la cámara del asistente. */
    private var testFrames: TestPatternFrames? = null
    private val scan = ScanSession(
        scope = viewModelScope,
        grab = { testFrames.let { if (it != null) it.next() else cameraFrame() } },
        decode = ::decodeJpeg,
        clock = SystemClock::elapsedRealtime,
        timeoutMs = SCAN_TIMEOUT_MS,
    )

    /** Ficha del inventario para los códigos de producto (EAN/UPC o texto corto). */
    private val inventory = InventoryController(
        scope = viewModelScope,
        api = InventoryClient({ settings.serverUrl }, log = { Log.i(YgLog.INVENTORY, it) }),
        speak = { speaker.speak(it) },
        notice = { text, warn -> showNotice(text, if (warn) Notice.Kind.WARN else Notice.Kind.INFO, 3_500) },
    )
    private val scanView = combine(scan.state, inventory.state) { sc, inv -> sc to inv }

    private val live: StateFlow<HudState> = assistantFlow
        .flatMapLatest { it.state }
        .stateIn(viewModelScope, SharingStarted.Eagerly, assistant.state.value)

    private val notice = combine(transientNotice, permissionNotice) { n, p -> n ?: p }

    val screen: StateFlow<HudScreen> =
        combine(live, cards, cursor, notice, scanView) { s, c, cur, n, (sc, inv) ->
            InventoryScreen.render(sc, inv, n) ?: ScanScreen.render(sc, n, SCAN_TIMEOUT_MS)
                ?: HudScreen.render(s, c, cur, n)
        }.stateIn(viewModelScope, SharingStarted.Eagerly, HudScreen.render(live.value, emptyList(), null, null))

    val serverUrl: String get() = settings.serverUrl

    /** El micro está concedido; sin él, el tap vuelve a pedir el permiso. */
    var micGranted = true

    init {
        telemetry.start(settings.serverUrl)
        viewModelScope.launch {
            var lastPhase: Phase? = null
            live.collect { s ->
                telemetry.onAssistant(s) // las alertas esperan a que acabe la pregunta en curso
                if (history.observe(s, System.currentTimeMillis())) cards.value = history.cards
                // Si empieza algo nuevo mientras se mira el historial, se vuelve al directo.
                if (s.phase != lastPhase && s.phase in LIVE_INTERRUPTS) cursor.value = null
                lastPhase = s.phase
                // Pregunta llegada antes de conectar (extra `ask` al arrancar): se lanza al estar listo.
                if (s.phase == Phase.IDLE) {
                    if (pendingReset) { pendingReset = false; resetMemory() }
                    pendingAsk?.let { pendingAsk = null; assistant.ask(it) }
                    pendingAudio?.let { pendingAudio = null; listenTo(it) }
                }
            }
        }
        viewModelScope.launch {
            scan.state.collect { st ->
                when (st) {
                    is ScanState.Found -> {
                        val r = st.decoded.result
                        // C13: lo que nota el usuario es el tiempo desde que entra en el modo escaneo.
                        Log.i(
                            TAG,
                            "código ${r.format.label} (${st.decoded.totalMs} ms) a ${st.elapsedMs} ms de entrar " +
                                "en el escaneo, ${st.frames} fotos: ${r.content.kind}",
                        )
                        // Código de producto → ficha del inventario (que habla al encontrarla).
                        val code = InventoryController.codeFor(r.content)
                        if (code != null) inventory.open(code) else speaker.speak(ScanScreen.speech(r.content))
                    }
                    ScanState.TimedOut -> {
                        stopScan()
                        showNotice("No he encontrado ningún código", durationMs = 3_000)
                    }
                    else -> Unit
                }
                if (st !is ScanState.Found) inventory.clear()
            }
        }
    }

    /** Aplica una acción de gesto o tecla. */
    fun onAction(action: HudAction): Effect {
        if (telemetry.onAction(action)) return Effect.NONE // aviso a la vista (tap) o panel abierto
        if (teleprompter.active) {
            if (teleprompter.onAction(action)) (assistant as? Pausable)?.resume() // salió del modo
            return Effect.NONE
        }
        if (action == HudAction.TELEPROMPTER) {
            startTeleprompter(null)
            return Effect.NONE
        }
        if (action == HudAction.SCAN) {
            if (scan.active) stopScan() else startScan()
            return Effect.NONE
        }
        if (scan.active) return onScanAction(action)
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

            HudAction.SCAN, HudAction.TELEPROMPTER -> Unit // ya tratados arriba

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

    // ── Modo teleprompter ─────────────────────────────────────────────────────

    /**
     * Entra en el teleprompter con el guion [scriptId] (null = elegir de la lista). El asistente
     * se pausa (suelta cámara, micro y conexión) hasta salir del modo.
     */
    fun startTeleprompter(scriptId: String?) {
        if (scan.active) stopScan()
        cursor.value = null
        pendingAsk = null
        assistant.cancel()
        speaker.stop()
        (assistant as? Pausable)?.pause()
        teleprompter.start(settings.serverUrl, scriptId)
    }

    // ── Modo escaneo ──────────────────────────────────────────────────────────

    /**
     * Entra en el modo escaneo (o lo reinicia). Cancela lo que hiciera el asistente.
     *
     * @param testPayload solo depuración: a los 1,5 s, en vez de la cámara, se analiza un JPEG
     *   generado con este texto codificado en [testFormat] ([TestPatternFrames]). La actividad
     *   solo lo pasa en compilaciones debug.
     */
    fun startScan(testPayload: String? = null, testFormat: ScanFormat = ScanFormat.QR_CODE) {
        cursor.value = null
        pendingAsk = null
        Log.i(TAG, "modo escaneo${if (testPayload != null) " (código de prueba)" else ""}")
        assistant.cancel()
        testFrames = testPayload?.let {
            TestPatternFrames(it, testFormat, camera = ::cameraFrame, clock = SystemClock::elapsedRealtime)
        }
        scan.start()
    }

    /** Sale del modo escaneo y vuelve al asistente. */
    fun stopScan() {
        scan.stop()
        testFrames = null
        speaker.stop()
    }

    private fun onScanAction(action: HudAction): Effect {
        if (inventory.onAction(action)) return Effect.NONE
        when (action) {
            HudAction.DOWN -> stopScan()
            HudAction.TAP -> when (val st = scan.state.value) {
                is ScanState.Found -> when (val c = st.decoded.result.content) {
                    is ScanContent.Config -> applyConfig(c)
                    else -> { speaker.stop(); scan.start() } // escanear otro
                }
                else -> showNotice("Apunta al código con la retícula")
            }
            else -> Unit // adelante / atrás no hacen nada mientras se escanea
        }
        return Effect.NONE
    }

    /** "Tap para usar este servidor": guarda la URL del QR con la lógica de siempre. */
    private fun applyConfig(c: ScanContent.Config) {
        stopScan()
        if (setServerUrl(c.config.serverUrl)) {
            showNotice("servidor: ${c.config.displayUrl}", durationMs = 4_000)
            speaker.speak("Servidor cambiado")
        }
    }

    private suspend fun cameraFrame(): ByteArray? = (assistant as? CameraShare)?.snapshot()

    /** JPEG → luminancia → ZXing, fuera del hilo principal. Registra cuánto cuesta cada parte. */
    private suspend fun decodeJpeg(jpeg: ByteArray, tryHarder: Boolean): Decoded? = withContext(Dispatchers.Default) {
        val t0 = SystemClock.elapsedRealtime()
        val gray = JpegLuminance.decode(jpeg) ?: return@withContext null
        val t1 = SystemClock.elapsedRealtime()
        val r = codeScanner.decode(gray.pixels, gray.width, gray.height, tryHarder)
        val t2 = SystemClock.elapsedRealtime()
        Log.d(TAG, "foto ${gray.width}x${gray.height}${if (tryHarder) " a fondo" else ""}: JPEG→luminancia ${t1 - t0} ms + ZXing ${t2 - t1} ms → ${r?.format?.label ?: "nada"}")
        r?.let { Decoded(it, t2 - t0) }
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
            recreateAssistant()
            telemetry.start(clean)
        }
        return true
    }

    /** Sustituye el asistente por uno nuevo con la URL y los ajustes actuales. */
    private fun recreateAssistant() {
        val old = assistant
        cursor.value = null
        assistantFlow.value = AppGraph.createAssistant(getApplication(), settings.serverUrl, speaker)
        (old as? AutoCloseable)?.close()
    }

    // ── Medir en hardware (extras de adb, ver MeasureExtras) ──────────────────

    /** Aplica los extras de medida de un intent: ajustes guardados, `reset` y `ask_audio`. */
    fun applyMeasure(request: MeasureExtras.Request) {
        if (request.isEmpty) return
        request.warnings.forEach { Log.w(YgLog.MEASURE, it) }
        request.endpointer?.let { measure.endpointer = it }
        request.dumpAudio?.let { measure.dumpAudio = it }
        request.dumpFrame?.let { measure.dumpFrame = it }
        val cameraChanged = request.cameraOnDemand != null && request.cameraOnDemand != measure.cameraOnDemand
        request.cameraOnDemand?.let { measure.cameraOnDemand = it }
        if (request.endpointer != null || request.dumpAudio != null || request.dumpFrame != null || request.cameraOnDemand != null) {
            Log.i(YgLog.MEASURE, "ajustes: ${measure.describe()}")
        }
        if (cameraChanged && !teleprompter.active) recreateAssistant() // el modo de cámara es fijo por asistente
        if (request.resetMemory) {
            if (live.value.phase == Phase.OFFLINE) pendingReset = true else resetMemory()
        }
        request.askAudio?.let(::askAudio)
    }

    private fun resetMemory() {
        val hooks = assistant as? MeasureHooks
        if (hooks?.resetMemory() == true) showNotice("Memoria borrada") else Log.w(YgLog.MEASURE, "reset no enviado")
    }

    /**
     * Solo debug (C16): pregunta con un WAV como si fuera el micro. [path] absoluto o relativo a
     * `getExternalFilesDir(null)` (`/sdcard/Android/data/dev.yglasses/files/`).
     */
    private fun askAudio(path: String) {
        val hooks = assistant as? MeasureHooks ?: return
        val base = getApplication<Application>().getExternalFilesDir(null)
        val file = File(path).let { if (it.isAbsolute || base == null) it else File(base, path) }
        viewModelScope.launch {
            val pcm = withContext(Dispatchers.IO) {
                runCatching { Wav.decode(file.readBytes()) }
                    .map { wav -> wav to Wav.toMono(wav, hooks.sampleRate) }
                    .onFailure { Log.w(YgLog.DEBUG, "ask_audio: no se pudo leer $file: ${it.message}") }
                    .getOrNull()
            }
            if (pcm == null) {
                showNotice("No se pudo leer el WAV", Notice.Kind.WARN, 4_000)
                return@launch
            }
            val (wav, mono) = pcm
            Log.i(
                YgLog.DEBUG,
                "ask_audio: ${file.name}, ${wav.durationMs} ms (${wav.sampleRate} Hz, ${wav.channels} canales) → mono ${hooks.sampleRate} Hz",
            )
            if (live.value.phase == Phase.OFFLINE) pendingAudio = mono else listenTo(mono)
        }
    }

    /** Empieza una escucha con [pcm] en lugar del micro (como un tap). */
    private fun listenTo(pcm: ByteArray) {
        val hooks = assistant as? MeasureHooks ?: return
        if (scan.active) stopScan()
        if (!hooks.injectAudio(pcm)) {
            Log.w(YgLog.DEBUG, "ask_audio solo funciona en la build debug")
            return
        }
        cursor.value = null
        if (live.value.phase == Phase.LISTENING || live.value.phase == Phase.THINKING) assistant.cancel()
        assistant.toggleListening()
    }

    /** La app vuelve a verse: reconecta y reabre la cámara. */
    fun onForeground() {
        telemetry.resume() // el snapshot al reconectar pone el panel al día
        if (teleprompter.active) teleprompter.onForeground() else (assistant as? Pausable)?.resume()
    }

    /**
     * La app deja de verse (Home, pantalla apagada, gafas quitadas): suelta cámara, micro y
     * conexión para no gastar batería ni calentar el pod. Lo que estuviera en curso se cancela.
     */
    fun onBackground() {
        pendingAsk = null
        pendingAudio = null
        // Sin cámara no hay nada que buscar; un código ya encontrado se queda en pantalla.
        if (scan.state.value is ScanState.Scanning) stopScan()
        teleprompter.onBackground()
        (assistant as? Pausable)?.pause()
        telemetry.pause()
    }

    /** Mantener pulsado el touchpad o tecla M: abre / cierra el panel de telemetría. */
    fun toggleTelemetryPanel() = telemetry.togglePanel()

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
        scan.stop()
        teleprompter.stop()
        telemetry.close()
        (assistant as? AutoCloseable)?.close()
        speaker.close()
    }

    private companion object {
        const val TAG = YgLog.SCAN
        const val EXIT_WINDOW_MS = 2_500L
        const val SCAN_TIMEOUT_MS = 20_000L
        val LIVE_INTERRUPTS = setOf(Phase.LISTENING, Phase.THINKING, Phase.ANSWER, Phase.ERROR)
    }
}
