package dev.yglasses.app.inventory

import dev.yglasses.app.gesture.HudAction
import dev.yglasses.scanner.ScanContent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** Ajustes de stock que se pueden hacer desde las gafas, de uno en uno. */
enum class StockAction(val delta: Int, val label: String, val pendingLabel: String) {
    /** Deslizar adelante (→). */
    REMOVE(-1, "Retirar 1", "Retirando…"),

    /** Deslizar atrás (←). */
    ADD(+1, "Añadir 1", "Añadiendo…"),
}

/** Estado de la ficha del inventario en el modo escaneo. */
sealed interface InventoryState {
    /** Sin ficha: el código escaneado no es de producto, o no se ha escaneado nada. */
    data object Idle : InventoryState

    /** "Buscando…". */
    data class Loading(val code: String) : InventoryState

    /**
     * Ficha en pantalla.
     * @property selected ajuste elegido con un deslizamiento, a la espera del tap que lo confirma.
     * @property pending ajuste enviado al servidor, a la espera de respuesta.
     */
    data class Shown(
        val item: InventoryItem,
        val selected: StockAction? = null,
        val pending: StockAction? = null,
    ) : InventoryState

    /** "No está en el inventario". */
    data class Missing(val code: String) : InventoryState

    /** No se ha podido consultar (sin conexión, token…). Tap reintenta. */
    data class Failed(val code: String, val message: String, val offline: Boolean) : InventoryState
}

/**
 * Ficha del inventario del modo escaneo: consulta el código escaneado y permite ajustar el stock.
 *
 * Gestos con la ficha en pantalla (los consume [onAction]; lo que devuelve false lo decide el
 * modo escaneo de siempre):
 * - Deslizar adelante → selecciona "Retirar 1"; atrás → "Añadir 1". No cambia nada todavía.
 * - Tap con algo seleccionado → lo confirma (`POST /adjust`). Sin selección, el tap es del
 *   modo escaneo (escanear otro).
 * - Deslizar abajo con algo seleccionado → quita la selección. Sin selección, sale del escaneo.
 * - La selección caduca a los [selectionTimeoutMs] sin confirmar: un tap mucho después (al
 *   quitarse las gafas, al rozar el touchpad) no ajusta nada.
 *
 * Un ajuste ya enviado no se cancela al salir del escaneo: se avisa del resultado igualmente,
 * para que nadie se quede sin saber si se descontó o no.
 *
 * Sin Android: [speak] y [notice] los da la app (TTS y aviso en la línea superior).
 */
class InventoryController(
    private val scope: CoroutineScope,
    private val api: InventoryApi,
    private val speak: (String) -> Unit,
    private val notice: (text: String, warn: Boolean) -> Unit,
    private val selectionTimeoutMs: Long = 8_000,
) {
    private val _state = MutableStateFlow<InventoryState>(InventoryState.Idle)
    val state: StateFlow<InventoryState> = _state.asStateFlow()

    private var lookupJob: Job? = null
    private var expiryJob: Job? = null

    /** Busca [code] en el inventario (y lo lee en voz alta al encontrarlo). */
    fun open(code: String) {
        lookupJob?.cancel()
        expiryJob?.cancel()
        _state.value = InventoryState.Loading(code)
        lookupJob = scope.launch {
            val next = when (val r = api.lookup(code)) {
                is InventoryResult.Found -> InventoryState.Shown(r.item).also { speak(speechFor(r.item)) }
                InventoryResult.NotFound -> InventoryState.Missing(code).also { speak(NOT_FOUND) }
                is InventoryResult.Rejected -> InventoryState.Failed(code, r.message, offline = false)
                is InventoryResult.Failed -> InventoryState.Failed(code, r.message, r.offline).also {
                    speak(if (r.offline) "Sin conexión con el inventario" else "Error del inventario")
                }
            }
            if ((_state.value as? InventoryState.Loading)?.code == code) _state.value = next
        }
    }

    /** Quita la ficha (al salir del escaneo o al escanear otro). No cancela un ajuste ya enviado. */
    fun clear() {
        lookupJob?.cancel()
        expiryJob?.cancel()
        _state.value = InventoryState.Idle
    }

    /** Aplica un gesto a la ficha. Devuelve true si lo ha consumido. */
    fun onAction(action: HudAction): Boolean = when (val s = _state.value) {
        InventoryState.Idle -> false
        is InventoryState.Loading -> action != HudAction.DOWN && action != HudAction.SCAN
        is InventoryState.Missing -> false
        is InventoryState.Failed -> if (action == HudAction.TAP) { open(s.code); true } else false
        is InventoryState.Shown -> onShown(s, action)
    }

    private fun onShown(s: InventoryState.Shown, action: HudAction): Boolean {
        if (s.pending != null) return action != HudAction.DOWN && action != HudAction.SCAN
        return when (action) {
            HudAction.FORWARD -> { select(s, StockAction.REMOVE); true }
            HudAction.BACKWARD -> { select(s, StockAction.ADD); true }
            HudAction.TAP -> if (s.selected != null) { confirm(s, s.selected); true } else false
            HudAction.DOWN -> if (s.selected != null) { deselect(); true } else false
            else -> false // SCAN y cualquier gesto nuevo: los decide el modo escaneo
        }
    }

    private fun select(s: InventoryState.Shown, a: StockAction) {
        if (a == StockAction.REMOVE && s.item.stock <= 0) {
            notice("No hay stock que retirar", true)
            return
        }
        _state.value = s.copy(selected = a)
        expiryJob?.cancel()
        expiryJob = scope.launch {
            delay(selectionTimeoutMs)
            deselect()
        }
    }

    private fun deselect() {
        expiryJob?.cancel()
        val s = _state.value as? InventoryState.Shown ?: return
        if (s.selected != null) _state.value = s.copy(selected = null)
    }

    private fun confirm(s: InventoryState.Shown, a: StockAction) {
        expiryJob?.cancel()
        val code = s.item.codigo
        _state.value = s.copy(selected = null, pending = a)
        // Fuera de lookupJob: salir del escaneo no cancela un ajuste ya enviado.
        scope.launch {
            val r = api.adjust(code, a.delta)
            val current = _state.value as? InventoryState.Shown
            val stillHere = current?.item?.codigo == code
            when (r) {
                is InventoryResult.Found -> {
                    val n = r.item.stock
                    notice(if (a == StockAction.REMOVE) "Retirado 1 · quedan $n" else "Añadido 1 · hay $n", false)
                    speak(if (a == StockAction.REMOVE) "Quedan $n" else "Hay $n")
                    if (stillHere) _state.value = InventoryState.Shown(r.item)
                }
                is InventoryResult.Rejected -> {
                    notice(r.message, true)
                    speak("Stock insuficiente")
                    if (stillHere) _state.value = current!!.copy(
                        item = r.stock?.let { current.item.copy(stock = it) } ?: current.item,
                        pending = null,
                    )
                }
                InventoryResult.NotFound -> {
                    notice("Ya no está en el inventario", true)
                    if (stillHere) _state.value = InventoryState.Missing(code)
                }
                is InventoryResult.Failed -> {
                    notice("No se ha ajustado: ${r.message}", true)
                    speak("No se ha podido ajustar el stock")
                    if (stillHere) _state.value = current!!.copy(pending = null)
                }
            }
        }
    }

    companion object {
        const val NOT_FOUND = "No está en el inventario"
        private const val MAX_TEXT_CODE = 64

        /**
         * Código que se busca en el inventario, o null si el contenido no es de producto:
         * EAN/UPC, y textos cortos de una línea (QR, Data Matrix, Code 128/39 de etiquetas
         * internas). Las URL, las configuraciones y las redes Wi-Fi no.
         */
        fun codeFor(content: ScanContent): String? = when (content) {
            is ScanContent.Product -> content.code
            is ScanContent.Text -> content.text.trim().takeIf { t ->
                t.isNotEmpty() && t.length <= MAX_TEXT_CODE && t.none { it.isISOControl() }
            }
            else -> null
        }

        /** Frase corta para el TTS: nombre (como mucho ~6 palabras) y ubicación. */
        fun speechFor(item: InventoryItem): String {
            val words = item.nombre.split(' ').filter { it.isNotBlank() }
            val name = words.take(6).joinToString(" ").replace("×", " por ")
            val place = spokenLocation(item.ubicacion)
            return if (place.isEmpty()) "$name." else "$name. Ubicación $place."
        }

        /** "A-01-3" → "A 01 3": que el TTS no lea los guiones como "menos". */
        fun spokenLocation(loc: String): String =
            loc.replace(Regex("[-_/.·]+"), " ").replace(Regex("\\s+"), " ").trim()
    }
}
