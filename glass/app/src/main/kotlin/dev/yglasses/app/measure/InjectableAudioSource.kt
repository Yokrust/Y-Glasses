package dev.yglasses.app.measure

import dev.yglasses.core.AudioSource
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow

/**
 * Micro que, para UNA grabación, puede sustituirse por un audio fijo (C16, extra de debug
 * `ask_audio`): así se mide la latencia con STT de forma reproducible, sin hablar.
 *
 * El audio inyectado sale por el mismo camino que el del micro (`listen_start` → trozos PCM →
 * detector de fin de voz → `listen_end`): [leadInMs] de silencio (lo que tarda alguien en empezar
 * a hablar tras el tap; además da al detector un suelo de ruido aunque el WAV empiece con voz),
 * el audio en trozos de [chunkMs] al ritmo real y, al acabarse, silencio digital hasta que el
 * detector cierra la escucha (≈ 1 s, como con voz real).
 *
 * Solo se usa en compilaciones debug ([dev.yglasses.app.AppGraph]).
 */
class InjectableAudioSource(
    private val mic: AudioSource,
    private val chunkMs: Int = 100,
    private val leadInMs: Int = 300,
    /** false en los tests: no espera entre trozos. */
    private val realTime: Boolean = true,
) : AudioSource {

    override val sampleRate: Int get() = mic.sampleRate

    @Volatile private var pending: ByteArray? = null

    /** La próxima grabación devolverá [pcm16] (mono, a [sampleRate]) en lugar del micro. */
    fun inject(pcm16: ByteArray) {
        pending = pcm16
    }

    override fun record(): Flow<ByteArray> = flow {
        val pcm = pending.also { pending = null }
        if (pcm == null) {
            emitAll(mic.record())
            return@flow
        }
        val chunkBytes = (sampleRate * chunkMs / 1000) * 2
        val silence = ByteArray(chunkBytes)
        repeat(leadInMs / chunkMs) {
            if (realTime) delay(chunkMs.toLong())
            emit(silence)
        }
        var i = 0
        while (i < pcm.size) {
            if (realTime) delay(chunkMs.toLong()) // un micro entrega el trozo cuando ya lo ha grabado
            emit(pcm.copyOfRange(i, minOf(pcm.size, i + chunkBytes)))
            i += chunkBytes
        }
        while (true) { // hasta que el detector (o un tap) cancele la grabación
            if (realTime) delay(chunkMs.toLong()) else delay(1)
            emit(silence)
        }
    }
}
