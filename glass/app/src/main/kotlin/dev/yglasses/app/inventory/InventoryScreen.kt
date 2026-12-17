package dev.yglasses.app.inventory

import dev.yglasses.app.hud.BodyStyle
import dev.yglasses.app.hud.HudScreen
import dev.yglasses.app.hud.Notice
import dev.yglasses.app.hud.StatusStyle
import dev.yglasses.app.hud.TopStyle
import dev.yglasses.app.scan.ScanState

/** Nivel de stock, para el color de la cifra. */
enum class StockLevel { OK, LOW, OUT }

/**
 * Ficha de producto ya decidida, para [ProductCardView] (que solo la pinta).
 *
 * @property stockNote debajo de la cifra: "mín. 10", "bajo mínimo (10)" o "agotado".
 * @property selected ajuste elegido y pendiente de confirmar con un tap (se resalta).
 * @property pending ajuste enviado, esperando al servidor.
 */
data class ProductCard(
    val name: String,
    val reference: String,
    val location: String,
    val stock: String,
    val stockNote: String,
    val level: StockLevel,
    val selected: StockAction?,
    val pending: StockAction?,
)

/**
 * Pantallas de la ficha del inventario (funciones puras, como `ScanScreen`).
 *
 * - Arriba, como siempre en el modo escaneo, el formato y el código ("EAN-13 · 2010000000014").
 * - Buscando / no está / error: en el cuerpo de texto normal.
 * - Encontrado: la ficha ([ProductCard]) en lugar del cuerpo: nombre, referencia, la ubicación
 *   en grande (lo que se busca en planta) y el stock a la derecha, en ámbar si está bajo el
 *   mínimo y en rojo si está agotado.
 */
object InventoryScreen {
    const val SEARCHING = "Buscando…"

    /** Pantalla de la ficha, o null si no hay ficha (se pinta el modo escaneo normal). */
    fun render(scan: ScanState, inv: InventoryState, notice: Notice?): HudScreen? {
        val found = scan as? ScanState.Found ?: return null
        val top = "${found.decoded.result.format.label} · ${codeOf(inv) ?: return null}"
        val base = when (inv) {
            InventoryState.Idle -> return null
            is InventoryState.Loading -> HudScreen(
                top, TopStyle.TRANSCRIPT, SEARCHING, BodyStyle.HINT,
                "inventario · ↓ salir", StatusStyle.DIM, false, "", "inv:loading:${inv.code}",
            )
            is InventoryState.Missing -> HudScreen(
                top, TopStyle.TRANSCRIPT, InventoryController.NOT_FOUND, BodyStyle.ANSWER,
                "tap: escanear otro · ↓ salir", StatusStyle.OK, false, "", "inv:missing:${inv.code}",
            )
            is InventoryState.Failed -> HudScreen(
                top, TopStyle.TRANSCRIPT, inv.message, BodyStyle.ERROR,
                "tap: reintentar · ↓ salir", StatusStyle.ERROR, false, "", "inv:failed:${inv.code}",
            )
            is InventoryState.Shown -> shown(top, inv)
        }
        return if (notice == null) base else base.copy(
            top = notice.text,
            topStyle = if (notice.kind == Notice.Kind.WARN) TopStyle.NOTICE_WARN else TopStyle.NOTICE_INFO,
        )
    }

    private fun shown(top: String, s: InventoryState.Shown): HudScreen {
        val (status, style) = when {
            s.pending != null -> s.pending.pendingLabel to StatusStyle.DIM
            s.selected != null -> "tap: ${s.selected.label.lowercase()} · ↓ cancelar" to StatusStyle.HISTORY
            else -> "← añadir · → retirar · tap: otro" to StatusStyle.OK
        }
        return HudScreen(
            top = top,
            topStyle = TopStyle.TRANSCRIPT,
            body = "",
            bodyStyle = BodyStyle.ANSWER,
            status = status,
            statusStyle = style,
            recording = false,
            meta = "",
            sceneKey = "inv:shown:${s.item.codigo}",
            product = card(s),
        )
    }

    fun card(s: InventoryState.Shown): ProductCard {
        val it = s.item
        val level = when {
            it.stock <= 0 -> StockLevel.OUT
            it.stock < it.stockMinimo -> StockLevel.LOW
            else -> StockLevel.OK
        }
        return ProductCard(
            name = it.nombre,
            reference = it.referencia.takeIf(String::isNotBlank)?.let { r -> "Ref. $r" } ?: "",
            location = it.ubicacion.ifBlank { "Sin ubicación" },
            stock = it.stock.toString(),
            stockNote = when (level) {
                StockLevel.OUT -> "agotado"
                StockLevel.LOW -> "bajo mínimo (${it.stockMinimo})"
                StockLevel.OK -> if (it.stockMinimo > 0) "mín. ${it.stockMinimo}" else "en stock"
            },
            level = level,
            selected = s.selected,
            pending = s.pending,
        )
    }

    private fun codeOf(inv: InventoryState): String? = when (inv) {
        InventoryState.Idle -> null
        is InventoryState.Loading -> inv.code
        is InventoryState.Missing -> inv.code
        is InventoryState.Failed -> inv.code
        is InventoryState.Shown -> inv.item.codigo
    }
}
