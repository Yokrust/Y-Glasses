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
) : Assistant {

    private val _state = MutableStateFlow(HudState(phase = Phase.OFFLINE, status = "sin conexión"))
    override val state: StateFlow<HudState> = _state.asStateFlow()

    private var recording: Job? = null
    private var observers: List<Job> = emptyList()
    private var queryStartedAt: Long? = null
    /** Se completa cuando la cámara termina de abrirse (true) o falla (false). */
    private var cameraReady: Deferred<Boolean>? = null

    /** Conecta con el servidor y empieza a observar conexión y eventos. Idempotente. */
    fun start(serverUrl: String) {
        if (observers.isNotEmpty()) return
        observers = listOf(
            scope.launch { link.connection.collect(::onConnection) },
            scope.launch { link.events.collect(::onEvent) },
        )
        cameraReady = scope.async { runCatching { frames.open() }.isSuccess }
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
        _state.value = HudState(phase = Phase.OFFLINE, status = "sin conexión")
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
        scope.launch {
            sendFreshFrame()
            queryStartedAt = clock()
            if (!link.send(ClientMessage.Ask(question))) fail("sin conexión con el servidor")
        }
    }

    override fun cancel() {
        val phase = _state.value.phase
        speaker.stop()
        if (phase == Phase.OFFLINE) return
        if (phase == Phase.LISTENING || phase == Phase.THINKING) {
            stopRecording()
            link.send(ClientMessage.Cancel)
        }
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
        recording = scope.launch {
            val detector = endpointer?.invoke(audio.sampleRate)
            val self = currentCoroutineContext()[Job]
            try {
                audio.record().collect { chunk ->
                    link.sendAudio(chunk)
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
        scope.launch {
            job?.cancelAndJoin() // todo el audio grabado sale antes que listen_end
            sendFreshFrame()     // y la foto también (ver docs/protocolo.md)
            queryStartedAt = clock()
            if (!link.send(ClientMessage.ListenEnd)) fail("sin conexión con el servidor")
        }
    }

    /** Nadie habló: se descarta la pregunta sin molestar con un error. */
    private fun giveUpListening() {
        stopRecording()
        link.send(ClientMessage.Cancel)
        _state.value = idle().copy(status = "no te oí · toca para hablar")
    }

    private fun stopRecording() {
        recording?.cancel()
        recording = null
    }

    private suspend fun sendFreshFrame() {
        // Si la pregunta llega justo al arrancar, la cámara puede seguir abriéndose: se espera un poco.
        val ready = withTimeoutOrNull(CAMERA_WAIT_MS) { cameraReady?.await() } ?: false
        if (!ready) return
        val jpeg = runCatching { frames.capture() }.getOrNull() ?: return
        link.sendFrame(jpeg)
    }

    // ---- servidor --------------------------------------------------------------------------

    private fun onConnection(connection: ConnectionState) {
        when (connection) {
            is ConnectionState.Connected -> {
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
            is ServerEvent.Transcript -> _state.value = current.copy(transcript = event.text)
            is ServerEvent.AnswerDelta -> _state.value = current.copy(partialAnswer = current.partialAnswer + event.text)
            is ServerEvent.Answer -> {
                val latency = queryStartedAt?.let { clock() - it }
                queryStartedAt = null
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
            is ServerEvent.Error -> fail(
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

    private fun fail(message: String) {
        stopRecording()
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
    }
}
