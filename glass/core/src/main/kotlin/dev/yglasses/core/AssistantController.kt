package dev.yglasses.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Máquina de estados del asistente: une conexión, cámara, micrófono y voz, y publica un [HudState].
 *
 * Ciclo normal: IDLE --tap--> LISTENING --tap--> THINKING --answer--> ANSWER --tap--> LISTENING…
 * Con [endpointer], LISTENING también termina sola cuando el usuario deja de hablar.
 * Deslizar hacia abajo ([cancel]) vuelve a IDLE desde cualquier fase.
 *
 * **Hilos:** [scope] debe ser de un solo hilo (en Android, `lifecycleScope` / `Dispatchers.Main`).
 * Todas las mutaciones de estado ocurren en ese hilo, así que no hace falta sincronizar nada más.
 *
 * **Log para medir** ([log], en la app con el tag `YG.Assistant`): unas pocas líneas `clave=valor`
 * por pregunta, numeradas con `n=`, nunca una por trozo de audio:
 * ```
 * pregunta n=4 inicio modo=voz
 * pregunta n=4 detector fin=silencio ms=2600 ruido_db=-58.2 pico_db=-17.9 voz_desde_ms=300 silencio_ms=1000
 * pregunta n=4 enviada modo=voz escucha_ms=2610 audio_ms=2600 foto_b=38211 foto_espera_ms=0 foto_ms=24 t_ms=2650
 * pregunta n=4 respuesta transcript_ms=412 primer_delta_ms=903 respuesta_ms=1288 total_ms=3938 imagen=si lineas=3
 * ```
 * `respuesta_ms` es la latencia que pinta el HUD (desde que se envía `listen_end`/`ask` hasta la
 * respuesta completa); `primer_delta_ms`, cuándo empieza a verse texto; `total_ms`, desde el tap.
 */
class AssistantController(
    private val link: GlassLink,
    private val frames: FrameSource,
    private val audio: AudioSource,
    private val speaker: Speaker,
    private val scope: CoroutineScope,
    private val clock: () -> Long = System::currentTimeMillis,
    /** Detector de fin de voz por pregunta; null = solo se envía con un segundo tap. */
    private val endpointer: ((sampleRate: Int) -> SpeechEndpointer)? = { SpeechEndpointer(it) },
    /** Destino de las líneas de medida (una por evento). En la app, logcat con el tag `YG.Assistant`. */
    private val log: (String) -> Unit = {},
    /**
     * false (por defecto) = la cámara se abre en [start] y queda abierta; true = se abre al empezar
     * cada pregunta y se cierra tras la foto (C17: gasta menos, pero la foto tarda más).
     */
    private val cameraOnDemand: Boolean = false,
    /**
     * `hello` que se envía una vez por sesión al conectar (lo que cabe en el HUD), o null para no
     * enviarlo. Puede suspender (p. ej. hasta que la vista esté medida).
     */
    private val hello: (suspend () -> ClientMessage.Hello?)? = null,
) : Assistant {

    private val _state = MutableStateFlow(HudState(phase = Phase.OFFLINE, status = "sin conexión"))
    override val state: StateFlow<HudState> = _state.asStateFlow()

    private var recording: Job? = null
    private var observers: List<Job> = emptyList()
    private var queryStartedAt: Long? = null
    /** Se completa cuando la cámara termina de abrirse (true) o falla (false). */
    private var cameraReady: Deferred<Boolean>? = null
    /** Sesión del servidor a la que ya se envió `hello` (el servidor contesta con otro `ready`). */
    private var helloSession: String? = null
    private var queries = 0
    private var query: Query? = null

    /** Medidas de la pregunta en curso, para el log. Solo se toca en el hilo de [scope]. */
    private class Query(val n: Int, val voice: Boolean, val startedAt: Long) {
        var detector: SpeechEndpointer? = null
        var audioBytes = 0L
        var sentAt: Long? = null
        var transcriptAt: Long? = null
        var firstDeltaAt: Long? = null
    }

    /** Lo que costó la foto de una pregunta. */
    private class FrameInfo(val bytes: Int?, val waitMs: Long, val captureMs: Long)

    /** Conecta con el servidor y empieza a observar conexión y eventos. Idempotente. */
    fun start(serverUrl: String) {
        if (observers.isNotEmpty()) return
        observers = listOf(
            scope.launch { link.connection.collect(::onConnection) },
            scope.launch { link.events.collect(::onEvent) },
        )
        if (!cameraOnDemand) openCamera()
        link.connect(serverUrl)
    }

    /** Libera todo (al salir de primer plano). Se puede volver a llamar a [start]. */
    fun stop() {
        recording?.cancel()
        recording = null
        observers.forEach { it.cancel() }
        observers = emptyList()
        speaker.stop()
        link.close()
        cameraReady?.cancel()
        cameraReady = null
        frames.close()
        helloSession = null
        endQuery("cancelada motivo=stop")
        _state.value = HudState(phase = Phase.OFFLINE, status = "sin conexión")
    }

    /**
     * Borra la memoria corta del servidor (`reset`): la siguiente pregunta empieza sin contexto.
     * Devuelve false si no hay conexión.
     */
    fun resetMemory(): Boolean {
        val ok = link.send(ClientMessage.Reset)
        log(if (ok) "memoria borrada (reset)" else "reset no enviado: sin conexión")
        return ok
    }

    // ---- acciones (gestos) ----------------------------------------------------------------

    override fun toggleListening() {
        when (_state.value.phase) {
            Phase.OFFLINE -> setStatus("sin conexión con el servidor")
            Phase.LISTENING -> finishListening()
            Phase.IDLE, Phase.THINKING, Phase.ANSWER, Phase.ERROR -> startListening()
        }
    }

    override fun ask(text: String) {
        val question = text.trim()
        if (question.isEmpty() || _state.value.phase == Phase.OFFLINE) return
        speaker.stop()
        stopRecording()
        _state.value = thinking(transcript = question)
        val q = beginQuery(voice = false)
        if (cameraOnDemand) openCamera()
        val camera = cameraReady
        scope.launch {
            val frame = sendFreshFrame()
            queryStartedAt = clock()
            q.sentAt = queryStartedAt
            logSent(q, frame, listenMs = null)
            if (!link.send(ClientMessage.Ask(question))) fail("sin conexión con el servidor")
            // Después de enviar: cerrar la cámara tarda (~0,1 s) y bloquea. Solo la de esta pregunta.
            if (cameraOnDemand) closeCamera(camera)
        }
    }

    override fun cancel() {
        val phase = _state.value.phase
        speaker.stop()
        if (phase == Phase.OFFLINE) return
        if (phase == Phase.LISTENING || phase == Phase.THINKING) {
            logDetector(query)
            stopRecording()
            link.send(ClientMessage.Cancel)
            closeCameraIfOnDemand()
        }
        endQuery("cancelada fase=${phase.name.lowercase()}")
        queryStartedAt = null
        _state.value = idle()
    }

    // ---- escuchar --------------------------------------------------------------------------

    private fun startListening() {
        speaker.stop()
        if (!link.send(ClientMessage.ListenStart(audio.sampleRate))) {
            fail("sin conexión con el servidor")
            return
        }
        _state.value = HudState(phase = Phase.LISTENING, status = "escuchando · toca para enviar")
        val q = beginQuery(voice = true)
        if (cameraOnDemand) openCamera() // se abre mientras el usuario habla
        recording = scope.launch {
            val detector = endpointer?.invoke(audio.sampleRate)
            q.detector = detector
            val self = currentCoroutineContext()[Job]
            try {
                audio.record().collect { chunk ->
                    link.sendAudio(chunk)
                    q.audioBytes += chunk.size
                    when (detector?.accept(chunk)) {
                        SpeechEndpointer.Decision.END -> {
                            scope.launch { if (recording === self) finishListening() }
                            awaitCancellation() // finishListening cancela esta grabación
                        }
                        SpeechEndpointer.Decision.NO_SPEECH -> {
                            scope.launch { if (recording === self) giveUpListening() }
                            awaitCancellation()
                        }
                        else -> Unit
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                link.send(ClientMessage.Cancel)
                fail("micrófono no disponible: ${e.message ?: e::class.simpleName}")
            }
        }
    }

    private fun finishListening() {
        val job = recording
        recording = null
        _state.value = thinking(transcript = null)
        val q = query
        val listenMs = q?.let { clock() - it.startedAt }
        logDetector(q)
        val camera = cameraReady
        scope.launch {
            job?.cancelAndJoin() // todo el audio grabado sale antes que listen_end
            val frame = sendFreshFrame() // y la foto también (ver docs/protocolo.md)
            queryStartedAt = clock()
            if (q != null && q === query) {
                q.sentAt = queryStartedAt
                logSent(q, frame, listenMs)
            }
            if (!link.send(ClientMessage.ListenEnd)) fail("sin conexión con el servidor")
            if (cameraOnDemand) closeCamera(camera) // después de enviar, como en ask()
        }
    }

    /** Nadie habló: se descarta la pregunta sin molestar con un error. */
    private fun giveUpListening() {
        logDetector(query)
        stopRecording()
        link.send(ClientMessage.Cancel)
        closeCameraIfOnDemand()
        endQuery("descartada motivo=sin_voz")
        _state.value = idle().copy(status = "no te oí · toca para hablar")
    }

    private fun stopRecording() {
        recording?.cancel()
        recording = null
    }

    /**
     * Envía la foto actual. Devuelve lo que costó (para el log). Con la cámara bajo demanda no la
     * cierra: lo hace quien llama, después de enviar la pregunta, para no retrasarla.
     */
    private suspend fun sendFreshFrame(): FrameInfo {
        val t0 = clock()
        // Si la pregunta llega justo al arrancar, la cámara puede seguir abriéndose: se espera un poco.
        val wait = if (cameraOnDemand) CAMERA_OPEN_WAIT_MS else CAMERA_WAIT_MS
        val ready = withTimeoutOrNull(wait) { cameraReady?.await() } ?: false
        val t1 = clock()
        if (!ready) return FrameInfo(null, t1 - t0, 0)
        val jpeg = runCatching { frames.capture() }.getOrNull()
        val t2 = clock()
        if (jpeg != null) link.sendFrame(jpeg)
        return FrameInfo(jpeg?.size, t1 - t0, t2 - t1)
    }

    /**
     * Empieza a abrir la cámara. `open()` es idempotente (si ya está abierta no hace nada), así
     * que se crea un [Deferred] nuevo por pregunta: con la cámara bajo demanda, cada pregunta
     * cierra solo la suya ([closeCamera] compara identidades) y no la de una pregunta posterior.
     */
    private fun openCamera() {
        cameraReady = scope.async { runCatching { frames.open() }.isSuccess }
    }

    /** En modo bajo demanda, cierra la cámara si sigue siendo la de [opened] (no la de otra pregunta). */
    private fun closeCamera(opened: Deferred<Boolean>?) {
        if (opened == null || cameraReady !== opened) return
        cameraReady = null
        opened.cancel()
        frames.close()
    }

    private fun closeCameraIfOnDemand() {
        if (cameraOnDemand) closeCamera(cameraReady)
    }

    // ---- log de medidas (C1) ---------------------------------------------------------------

    private fun beginQuery(voice: Boolean): Query {
        endQuery("sin_respuesta motivo=nueva_pregunta")
        val q = Query(++queries, voice, clock())
        query = q
        log("pregunta n=${q.n} inicio modo=${if (voice) "voz" else "texto"}")
        return q
    }

    /** Cierra la pregunta en curso (si la hay) con una línea `pregunta n=… <resultado>`. */
    private fun endQuery(result: String) {
        val q = query ?: return
        query = null
        log("pregunta n=${q.n} $result t_ms=${clock() - q.startedAt}")
    }

    private fun logDetector(q: Query?) {
        val d = q?.detector ?: return
        q.detector = null // una sola línea por pregunta
        log("pregunta n=${q.n} detector ${d.summary()}")
    }

    private fun logSent(q: Query, frame: FrameInfo, listenMs: Long?) {
        val audioMs = if (q.voice) " audio_ms=${q.audioBytes * 1000 / (2L * audio.sampleRate)}" else ""
        log(
            "pregunta n=${q.n} enviada modo=${if (q.voice) "voz" else "texto"}" +
                (listenMs?.let { " escucha_ms=$it" } ?: "") + audioMs +
                " foto_b=${frame.bytes ?: 0} foto_espera_ms=${frame.waitMs} foto_ms=${frame.captureMs}" +
                " camara=${if (cameraOnDemand) "bajo_demanda" else "abierta"} t_ms=${clock() - q.startedAt}",
        )
    }

    private fun since(q: Query, at: Long?): String {
        val sent = q.sentAt
        return if (at == null || sent == null) "-" else (at - sent).toString()
    }

    // ---- servidor --------------------------------------------------------------------------

    private fun onConnection(connection: ConnectionState) {
        when (connection) {
            is ConnectionState.Connected -> {
                val r = connection.ready
                log("conectado sesion=${r.session} stt=${r.stt} vlm=${r.vlm} vision=${r.vision} hud=${r.maxLines}x${r.charsPerLine}")
                if (hello != null && r.session != helloSession) {
                    helloSession = r.session
                    scope.launch {
                        val h = runCatching { hello.invoke() }.getOrNull() ?: return@launch
                        val sent = link.send(h)
                        log("hello ${if (sent) "enviado" else "no enviado"} client=${h.client} hud=${h.maxLines}x${h.charsPerLine}")
                    }
                }
                if (_state.value.phase == Phase.OFFLINE) _state.value = idle()
            }
            ConnectionState.Connecting -> goOffline("conectando…")
            is ConnectionState.Reconnecting ->
                goOffline("reconectando en ${(connection.delayMs + 999) / 1000} s")
            ConnectionState.Disconnected -> goOffline("sin conexión")
        }
    }

    private fun goOffline(status: String) {
        val wasBusy = _state.value.phase.let { it == Phase.LISTENING || it == Phase.THINKING }
        stopRecording()
        if (wasBusy) {
            closeCameraIfOnDemand()
            endQuery("perdida motivo=sin_conexion")
        }
        queryStartedAt = null
        _state.value = HudState(
            phase = Phase.OFFLINE,
            status = status,
            error = if (wasBusy) "se perdió la conexión" else null,
        )
    }

    private fun onEvent(event: ServerEvent) {
        val current = _state.value
        // Tras cancelar pueden llegar restos de la pregunta anterior: solo se aceptan pensando.
        if (current.phase != Phase.THINKING) return
        when (event) {
            is ServerEvent.Transcript -> {
                query?.let { if (it.transcriptAt == null) it.transcriptAt = clock() }
                _state.value = current.copy(transcript = event.text)
            }
            is ServerEvent.AnswerDelta -> {
                query?.let { if (it.firstDeltaAt == null) it.firstDeltaAt = clock() }
                _state.value = current.copy(partialAnswer = current.partialAnswer + event.text)
            }
            is ServerEvent.Answer -> {
                val latency = queryStartedAt?.let { clock() - it }
                queryStartedAt = null
                query?.let { q ->
                    endQuery(
                        "respuesta transcript_ms=${since(q, q.transcriptAt)} primer_delta_ms=${since(q, q.firstDeltaAt)}" +
                            " respuesta_ms=${latency ?: "-"} total_ms=${clock() - q.startedAt}" +
                            " imagen=${if (event.usedImage) "si" else "no"} lineas=${event.lines.size}",
                    )
                }
                _state.value = current.copy(
                    phase = Phase.ANSWER,
                    status = "toca para preguntar",
                    partialAnswer = "",
                    answerLines = event.lines,
                    usedImage = event.usedImage,
                    latencyMs = latency,
                    error = null,
                )
                if (event.text.isNotBlank()) speaker.speak(event.text)
            }
            is ServerEvent.Error -> failQuery(
                event.code,
                when (event.code) {
                    "empty_transcript" -> "no te entendí, prueba otra vez"
                    else -> event.message
                },
            )
            is ServerEvent.Ready, is ServerEvent.TranscriptPartial, ServerEvent.Pong -> Unit
            // La telemetría la atiende su propia conexión (:app, telemetry/).
            is ServerEvent.Telemetry, is ServerEvent.TelemetrySnapshot, is ServerEvent.TelemetryAcked -> Unit
        }
    }

    // ---- utilidades ------------------------------------------------------------------------

    private fun idle() = HudState(phase = Phase.IDLE, status = "listo · toca para hablar")

    private fun thinking(transcript: String?) =
        HudState(phase = Phase.THINKING, status = "pensando…", transcript = transcript)

    private fun failQuery(code: String, message: String) {
        query?.let { q -> endQuery("error codigo=$code desde_envio_ms=${since(q, clock())}") }
        fail(message)
    }

    private fun fail(message: String) {
        stopRecording()
        closeCameraIfOnDemand()
        endQuery("error mensaje=\"$message\"")
        queryStartedAt = null
        _state.update {
            // Sin conexión no se pasa a ERROR: al reconectar debe volver solo a IDLE.
            if (it.phase == Phase.OFFLINE) it.copy(error = message)
            else it.copy(phase = Phase.ERROR, status = "toca para reintentar", partialAnswer = "", error = message)
        }
    }

    private fun setStatus(status: String) = _state.update { it.copy(status = status) }

    private companion object {
        const val CAMERA_WAIT_MS = 1_000L
        /** Con la cámara bajo demanda la apertura cuesta ~0,3–0,5 s (más en la Glass): margen amplio. */
        const val CAMERA_OPEN_WAIT_MS = 3_000L
    }
}
