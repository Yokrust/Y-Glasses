package dev.yglasses.app.fake

import dev.yglasses.app.hud.HudText
import dev.yglasses.core.Assistant
import dev.yglasses.core.HudState
import dev.yglasses.core.Phase
import dev.yglasses.core.Speaker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlin.coroutines.CoroutineContext

/**
 * Asistente simulado para probar el HUD sin servidor: recorre el ciclo completo
 * (conectando → listo → escuchando → pensando con respuesta parcial → respuesta) y falla
 * a propósito en una de cada cuatro preguntas.
 *
 * Todas las acciones deben llamarse desde el hilo de [context] (por defecto, el principal).
 */
class FakeAssistant(
    private val speaker: Speaker,
    private val serverUrl: String,
    context: CoroutineContext = Dispatchers.Main.immediate,
) : Assistant, AutoCloseable {

    private val scope = CoroutineScope(SupervisorJob() + context)
    private val _state = MutableStateFlow(HudState(phase = Phase.OFFLINE, status = "conectando…"))
    override val state: StateFlow<HudState> = _state.asStateFlow()

    private var job: Job? = null
    private var asked = 0

    init {
        scope.launch {
            delay(CONNECT_MS)
            _state.value = HudState(phase = Phase.IDLE, status = "conectado · simulado")
        }
    }

    override fun toggleListening() {
        when (_state.value.phase) {
            Phase.OFFLINE -> Unit // Sin conexión no hay a quién preguntar.
            Phase.LISTENING -> answer(question = null)
            else -> startListening()
        }
    }

    override fun ask(text: String) {
        if (_state.value.phase == Phase.OFFLINE || text.isBlank()) return
        answer(question = text)
    }

    override fun cancel() {
        job?.cancel()
        speaker.stop()
        if (_state.value.phase != Phase.OFFLINE) {
            _state.value = HudState(phase = Phase.IDLE, status = "cancelado")
        }
    }

    override fun close() {
        speaker.stop()
        scope.cancel()
    }

    private fun startListening() {
        job?.cancel()
        speaker.stop()
        _state.value = HudState(phase = Phase.LISTENING, status = "escuchando")
        // Como el servidor real, la grabación no dura para siempre: se envía sola a los 10 s.
        job = scope.launch {
            delay(MAX_LISTEN_MS)
            answer(question = null)
        }
    }

    /** [question] null = viene de la voz (se elige una pregunta de ejemplo). */
    private fun answer(question: String?) {
        job?.cancel()
        val n = asked++
        val sample = SAMPLES[n % SAMPLES.size]
        val transcript = question ?: sample.question
        val reply = if (question != null) "Respuesta simulada a «$question»." else sample.answer
        val started = System.nanoTime()
        _state.value = HudState(phase = Phase.THINKING, status = "pensando…")
        job = scope.launch {
            delay(STT_MS)
            _state.value = _state.value.copy(transcript = transcript, status = "pensando…")
            if (sample.fails && question == null) {
                delay(FIRST_TOKEN_MS * 2)
                _state.value = HudState(
                    phase = Phase.ERROR,
                    status = "error · backend_error",
                    transcript = transcript,
                    error = "El modelo no respondió a tiempo. Toca para volver a intentarlo.",
                )
                return@launch
            }
            delay(FIRST_TOKEN_MS)
            var partial = ""
            for (word in reply.split(' ')) {
                partial = if (partial.isEmpty()) word else "$partial $word"
                _state.value = _state.value.copy(partialAnswer = partial)
                delay(WORD_MS)
            }
            _state.value = HudState(
                phase = Phase.ANSWER,
                status = "listo · simulado",
                transcript = transcript,
                partialAnswer = reply,
                answerLines = HudText.wrap(reply),
                usedImage = sample.usedImage && question == null,
                latencyMs = (System.nanoTime() - started) / 1_000_000,
            )
            speaker.speak(reply)
        }
    }

    private data class Sample(
        val question: String,
        val answer: String,
        val usedImage: Boolean = false,
        val fails: Boolean = false,
    )

    companion object {
        const val CONNECT_MS = 900L
        const val MAX_LISTEN_MS = 10_000L
        const val STT_MS = 350L
        const val FIRST_TOKEN_MS = 300L
        const val WORD_MS = 70L

        /** Preguntas de ejemplo: corta, de 3 líneas justas, transcripción larga con respuesta que no cabe, error. */
        private val SAMPLES = listOf(
            Sample(
                "¿Qué estoy viendo?",
                "Una taza de café sobre una mesa de madera, junto a un portátil abierto.",
                usedImage = true,
            ),
            Sample("¿Cuánto es el 15 % de 240?", "El 15 % de 240 es 36."),
            Sample(
                "Oye, ¿me puedes decir qué pone en el cartel que tengo delante, el de la izquierda?",
                "El cartel dice «Salida de emergencia, mantener despejado en todo momento». " +
                    "Es rojo y blanco, con una flecha hacia la derecha.",
                usedImage = true,
            ),
            Sample("¿Qué tiempo hará mañana en Madrid?", "", fails = true),
        )
    }
}
