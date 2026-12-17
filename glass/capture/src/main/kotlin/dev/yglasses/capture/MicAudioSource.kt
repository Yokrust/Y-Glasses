package dev.yglasses.capture

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AudioEffect
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.util.Log
import dev.yglasses.core.AudioSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import java.io.IOException

/**
 * Micrófono con `AudioRecord`: PCM 16 bit LE, mono, 16 kHz, fuente `VOICE_RECOGNITION`.
 *
 * Uso:
 * ```
 * val mic = MicAudioSource(context)
 * val job = scope.launch { mic.record().collect { pcm -> link.sendAudio(pcm) } } // graba
 * job.cancel()                                                                // para
 * ```
 *
 * Cada colección de [record] crea su propio `AudioRecord`, emite trozos de exactamente
 * [chunkBytes] bytes (3200 = 100 ms) desde `Dispatchers.IO` y, al cancelarse (o al fallar),
 * hace `stop()` y `release()`. Solo debe haber una colección activa a la vez: Android no deja
 * a dos `AudioRecord` usar el micrófono simultáneamente.
 *
 * Si el dispositivo los tiene, activa `NoiseSuppressor`, `AutomaticGainControl` y
 * `AcousticEchoCanceler` sobre la sesión de audio (en el emulador no suele haber ninguno).
 *
 * Errores: sin el permiso RECORD_AUDIO el flow lanza [SecurityException]; si el micrófono no
 * se puede abrir o falla la lectura, lanza [IOException]/[IllegalStateException] con el motivo.
 *
 * **Revisar en la Glass real:** la EE2 tiene 3 micrófonos; `VOICE_RECOGNITION` debería usar
 * el beamforming del fabricante hacia la boca del usuario. Comprobar si los efectos están
 * disponibles y si mejoran o empeoran el STT (el AGC a veces satura; se puede quitar con
 * [enableEffects] = false) y que el AEC no recorte la voz mientras suena el TTS.
 */
class MicAudioSource(
    context: Context,
    private val enableEffects: Boolean = true,
) : AudioSource {

    private val appContext = context.applicationContext

    override val sampleRate: Int = SAMPLE_RATE

    /** Tamaño de cada trozo emitido: 100 ms → 3200 bytes. */
    val chunkBytes: Int = PcmChunks.chunkBytes(SAMPLE_RATE, CHUNK_MS)

    override fun record(): Flow<ByteArray> = flow {
        CapturePermissions.requireGranted(appContext, Manifest.permission.RECORD_AUDIO, "MicAudioSource.record()")
        val record = createRecord()
        val effects = if (enableEffects) attachEffects(record.audioSessionId) else emptyList()
        try {
            record.startRecording()
            if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                throw IOException("AudioRecord no empezó a grabar (¿micrófono ocupado por otra app?)")
            }
            Log.i(TAG, "grabando: $SAMPLE_RATE Hz mono PCM16, trozos de $chunkBytes B")
            while (true) {
                currentCoroutineContext().ensureActive()
                val chunk = ByteArray(chunkBytes)
                val n = PcmChunks.fill(chunk) { buf, off, len -> record.read(buf, off, len) }
                if (n < 0) throw IOException("AudioRecord.read devolvió el error $n")
                if (n < chunk.size) throw IOException("el micrófono dejó de entregar audio ($n/${chunk.size} B)")
                emit(chunk)
            }
        } finally {
            runCatching { record.stop() }.onFailure { Log.w(TAG, "stop()", it) }
            effects.forEach { runCatching { it.release() } }
            record.release()
            Log.i(TAG, "grabación parada y AudioRecord liberado")
        }
    }.flowOn(Dispatchers.IO)

    @SuppressLint("MissingPermission") // comprobado en record() con requireGranted
    private fun createRecord(): AudioRecord {
        val minBuffer = AudioRecord.getMinBufferSize(SAMPLE_RATE, CHANNEL, ENCODING)
        if (minBuffer <= 0) throw IOException("formato de audio no soportado (getMinBufferSize=$minBuffer)")
        val record = AudioRecord(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            SAMPLE_RATE,
            CHANNEL,
            ENCODING,
            maxOf(minBuffer, chunkBytes * 4), // margen de ~400 ms por si el consumidor se retrasa
        )
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            throw IOException("no se pudo inicializar AudioRecord (¿micrófono no disponible?)")
        }
        return record
    }

    private fun attachEffects(sessionId: Int): List<AudioEffect> {
        val effects = mutableListOf<AudioEffect>()
        fun add(name: String, available: Boolean, create: () -> AudioEffect?) {
            if (!available) return
            runCatching { create() }
                .onSuccess { fx -> fx?.let { it.enabled = true; effects += it; Log.i(TAG, "$name activado") } }
                .onFailure { Log.w(TAG, "$name no se pudo activar", it) }
        }
        add("NoiseSuppressor", NoiseSuppressor.isAvailable()) { NoiseSuppressor.create(sessionId) }
        add("AutomaticGainControl", AutomaticGainControl.isAvailable()) { AutomaticGainControl.create(sessionId) }
        add("AcousticEchoCanceler", AcousticEchoCanceler.isAvailable()) { AcousticEchoCanceler.create(sessionId) }
        if (effects.isEmpty()) Log.i(TAG, "sin efectos de audio disponibles")
        return effects
    }

    companion object {
        const val SAMPLE_RATE = 16_000
        const val CHUNK_MS = 100
        private const val CHANNEL = AudioFormat.CHANNEL_IN_MONO
        private const val ENCODING = AudioFormat.ENCODING_PCM_16BIT
        private const val TAG = "YG.MicAudioSource"
    }
}
