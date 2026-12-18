package dev.yglasses.app.scan

import dev.yglasses.scanner.ScanResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** Un código leído y lo que costó (JPEG → luminancia + ZXing). */
data class Decoded(val result: ScanResult, val totalMs: Long)

/** Estado del modo escaneo. */
sealed interface ScanState {
    /** Modo escaneo apagado: el HUD muestra el asistente. */
    data object Off : ScanState

    /**
     * Buscando códigos.
     * @property elapsedMs desde que empezó (para la cuenta atrás).
     * @property frames fotos analizadas.
     * @property cameraOk false si la última petición de foto no devolvió nada.
     */
    data class Scanning(val elapsedMs: Long, val frames: Int, val cameraOk: Boolean) : ScanState

    /**
     * Código encontrado; el escaneo está parado hasta [ScanSession.start] o [ScanSession.stop].
     * @property elapsedMs desde que empezó el escaneo hasta la lectura (lo que nota el usuario).
     * @property frames fotos analizadas, incluida la del código.
     */
    data class Found(val decoded: Decoded, val elapsedMs: Long = 0, val frames: Int = 0) : ScanState

    /** Se acabó el tiempo sin encontrar nada. Quien observa decide qué hacer (aviso y [ScanSession.stop]). */
    data object TimedOut : ScanState
}

/**
 * Bucle del modo escaneo: pide una foto cada [intervalMs], la decodifica y para al encontrar un
 * código o al pasar [timeoutMs] sin encontrar nada.
 *
 * - Cada [hardEvery] fotos, la decodificación usa la pasada a fondo de `CodeScanner` (más lenta;
 *   lee códigos de barras verticales y Data Matrix con ruido).
 * - Los códigos de barras (1D) no traen corrección de errores y ZXing a veces lee un EAN
 *   equivocado con dígito de control válido (~1 % con ruido en los tests de :scanner), así que
 *   se aceptan solo cuando dos fotos distintas dan el mismo texto. QR y Data Matrix llevan
 *   Reed-Solomon: se aceptan a la primera.
 * - El intervalo cuenta desde el inicio de cada foto: si decodificar tarda más, no se acumula.
 * - "Escanear otro" ([start] con un código en pantalla) ignora ese mismo código durante
 *   [ignoreRepeatMs]: si no, se volvería a leer al instante porque sigue delante.
 *
 * Sin Android: [grab] da la foto (JPEG) y [decode] la convierte y busca el código (en la app,
 * en `Dispatchers.Default`). Todo el estado cambia en el hilo de [scope].
 */
class ScanSession(
    private val scope: CoroutineScope,
    private val grab: suspend () -> ByteArray?,
    private val decode: suspend (jpeg: ByteArray, tryHarder: Boolean) -> Decoded?,
    private val clock: () -> Long,
    private val intervalMs: Long = 300,
    private val timeoutMs: Long = 20_000,
    private val hardEvery: Int = 3,
    private val ignoreRepeatMs: Long = 3_000,
) {
    private val _state = MutableStateFlow<ScanState>(ScanState.Off)
    val state: StateFlow<ScanState> = _state.asStateFlow()

    private var job: Job? = null

    /** true mientras busca o muestra un código encontrado. */
    val active: Boolean get() = _state.value !is ScanState.Off

    /**
     * Empieza a buscar (o vuelve a empezar, con la cuenta atrás desde cero). Si había un código
     * en pantalla, ese no se acepta durante los primeros [ignoreRepeatMs].
     */
    fun start() {
        job?.cancel()
        val previous = (_state.value as? ScanState.Found)?.decoded?.result?.text
        _state.value = ScanState.Scanning(0, 0, cameraOk = true)
        job = scope.launch { loop(previous) }
    }

    /** Sale del modo escaneo. */
    fun stop() {
        job?.cancel()
        job = null
        _state.value = ScanState.Off
    }

    private suspend fun loop(ignore: String?) {
        val start = clock()
        var frames = 0
        var pending: ScanResult? = null // código 1D a la espera de confirmación
        while (true) {
            val t0 = clock()
            if (t0 - start >= timeoutMs) {
                _state.value = ScanState.TimedOut
                return
            }
            val jpeg = try {
                grab()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            val found = jpeg?.let {
                try {
                    decode(it, frames % hardEvery == hardEvery - 1)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                }
            }
            if (jpeg != null) frames++
            val repeated = found != null && found.result.text == ignore && t0 - start < ignoreRepeatMs
            if (found != null && !repeated) {
                val r = found.result
                if (!r.format.is1D || (pending?.text == r.text && pending.format == r.format)) {
                    _state.value = ScanState.Found(found, clock() - start, frames)
                    return
                }
                pending = r
            }
            _state.value = ScanState.Scanning(clock() - start, frames, cameraOk = jpeg != null)
            delay((intervalMs - (clock() - t0)).coerceAtLeast(0))
        }
    }
}
