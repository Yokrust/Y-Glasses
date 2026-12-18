package dev.yglasses.app.measure

import dev.yglasses.core.ClientMessage
import dev.yglasses.core.GlassLink
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.Executor
import java.util.concurrent.Executors

/**
 * [GlassLink] que, además de enviar, guarda en disco lo que se envió en la última pregunta
 * (C3 y C4, solo en compilaciones debug):
 * - con [dumpAudio], el PCM entre `listen_start` y `listen_end`/`cancel` como [AUDIO_FILE] (WAV);
 * - con [dumpFrame], la última foto enviada como [FRAME_FILE] (JPEG).
 *
 * Así se oye el micro real (con NS/AGC), se pasa por `server/tools/bench_stt.py` o se ajusta el
 * detector sin conexión, y se mira la orientación, nitidez y exposición de la foto. Los archivos
 * se sobrescriben en cada pregunta y se escriben en [writer] (un hilo aparte), nunca en el hilo
 * principal. [dir] es `getExternalFilesDir("debug")`:
 * ```
 * adb pull /sdcard/Android/data/dev.yglasses/files/debug/ultima-pregunta.wav
 * ```
 */
class DebugCaptureLink(
    private val delegate: GlassLink,
    private val dir: File,
    private val dumpAudio: () -> Boolean,
    private val dumpFrame: () -> Boolean,
    private val log: (String) -> Unit,
    private val writer: Executor = Executors.newSingleThreadExecutor { r -> Thread(r, "yglasses-debug-dump") },
) : GlassLink by delegate {

    private val lock = Any()
    private var audio: ByteArrayOutputStream? = null
    private var sampleRate = 16_000

    override fun send(message: ClientMessage): Boolean {
        val ok = delegate.send(message)
        when (message) {
            is ClientMessage.ListenStart -> synchronized(lock) {
                audio = if (ok && dumpAudio()) ByteArrayOutputStream(64 * 1024) else null
                sampleRate = message.sampleRate
            }
            ClientMessage.ListenEnd -> flushAudio("listen_end")
            ClientMessage.Cancel -> flushAudio("cancel")
            else -> Unit
        }
        return ok
    }

    override fun sendAudio(pcm16: ByteArray): Boolean {
        val ok = delegate.sendAudio(pcm16)
        if (ok) synchronized(lock) {
            val buf = audio ?: return@synchronized
            if (buf.size() + pcm16.size <= MAX_AUDIO_BYTES) buf.write(pcm16)
        }
        return ok
    }

    override fun sendFrame(jpeg: ByteArray): Boolean {
        val ok = delegate.sendFrame(jpeg)
        if (ok && dumpFrame()) {
            val copy = jpeg.copyOf()
            write(FRAME_FILE, copy, "foto ${copy.size} B")
        }
        return ok
    }

    private fun flushAudio(reason: String) {
        val (pcm, rate) = synchronized(lock) {
            val buf = audio ?: return
            audio = null
            buf.toByteArray() to sampleRate
        }
        if (pcm.isEmpty()) return
        val ms = pcm.size * 1000L / (2L * rate)
        write(AUDIO_FILE, Wav.encode(pcm, rate), "audio $ms ms a $rate Hz ($reason)")
    }

    private fun write(name: String, bytes: ByteArray, what: String) {
        writer.execute {
            runCatching {
                dir.mkdirs()
                val tmp = File(dir, "$name.tmp")
                tmp.writeBytes(bytes)
                val target = File(dir, name)
                if (!tmp.renameTo(target)) { target.delete(); tmp.renameTo(target) }
                target
            }.onSuccess { log("volcado: $what → ${it.absolutePath}") }
                .onFailure { log("no se pudo guardar $name: ${it.message}") }
        }
    }

    companion object {
        const val AUDIO_FILE = "ultima-pregunta.wav"
        const val FRAME_FILE = "ultima-foto.jpg"

        /** 60 s a 16 kHz: más que la escucha máxima del detector. */
        const val MAX_AUDIO_BYTES = 60 * 16_000 * 2
    }
}
