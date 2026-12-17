package dev.yglasses.app

import dev.yglasses.app.hud.BodyStyle
import dev.yglasses.app.hud.Notice
import dev.yglasses.app.hud.StatusStyle
import dev.yglasses.app.hud.TopStyle
import dev.yglasses.app.inventory.InventoryItem
import dev.yglasses.app.inventory.InventoryScreen
import dev.yglasses.app.inventory.InventoryState
import dev.yglasses.app.inventory.StockAction
import dev.yglasses.app.inventory.StockLevel
import dev.yglasses.app.scan.Decoded
import dev.yglasses.app.scan.ScanState
import dev.yglasses.scanner.ScanFormat
import dev.yglasses.scanner.ScanResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class InventoryScreenTest {
    private val code = "2020000000020"
    private val found = ScanState.Found(Decoded(ScanResult(code, ScanFormat.EAN_13, 3), 12))
    private val item = InventoryItem(code, "Rodamiento 6205-2RS", "6205-2RS", "B-02-2", stock = 18, stockMinimo = 10)

    @Test
    fun `sin ficha no hay pantalla de inventario`() {
        assertNull(InventoryScreen.render(found, InventoryState.Idle, null))
        assertNull(InventoryScreen.render(ScanState.Off, InventoryState.Loading(code), null))
    }

    @Test
    fun `buscando, no esta y error`() {
        val loading = InventoryScreen.render(found, InventoryState.Loading(code), null)!!
        assertEquals("EAN-13 · $code", loading.top)
        assertEquals("Buscando…", loading.body)
        assertEquals(BodyStyle.HINT, loading.bodyStyle)
        assertNull(loading.product)

        val missing = InventoryScreen.render(found, InventoryState.Missing(code), null)!!
        assertEquals("No está en el inventario", missing.body)
        assertEquals("tap: escanear otro · ↓ salir", missing.status)

        val failed = InventoryScreen.render(found, InventoryState.Failed(code, "Sin conexión con el servidor", true), null)!!
        assertEquals("Sin conexión con el servidor", failed.body)
        assertEquals(BodyStyle.ERROR, failed.bodyStyle)
        assertEquals(StatusStyle.ERROR, failed.statusStyle)
        assertEquals("tap: reintentar · ↓ salir", failed.status)
    }

    @Test
    fun `ficha con stock normal`() {
        val s = InventoryScreen.render(found, InventoryState.Shown(item), null)!!
        val card = s.product!!
        assertEquals("", s.body)
        assertEquals("Rodamiento 6205-2RS", card.name)
        assertEquals("Ref. 6205-2RS", card.reference)
        assertEquals("B-02-2", card.location)
        assertEquals("18", card.stock)
        assertEquals("mín. 10", card.stockNote)
        assertEquals(StockLevel.OK, card.level)
        assertEquals("← añadir · → retirar · tap: otro", s.status)
    }

    @Test
    fun `stock bajo el minimo y agotado`() {
        val low = InventoryScreen.card(InventoryState.Shown(item.copy(stock = 7)))
        assertEquals(StockLevel.LOW, low.level)
        assertEquals("bajo mínimo (10)", low.stockNote)
        // Justo en el mínimo no es "bajo".
        assertEquals(StockLevel.OK, InventoryScreen.card(InventoryState.Shown(item.copy(stock = 10))).level)
        val out = InventoryScreen.card(InventoryState.Shown(item.copy(stock = 0)))
        assertEquals(StockLevel.OUT, out.level)
        assertEquals("agotado", out.stockNote)
        val noMin = InventoryScreen.card(InventoryState.Shown(item.copy(stockMinimo = 0, referencia = "", ubicacion = "")))
        assertEquals("en stock", noMin.stockNote)
        assertEquals("", noMin.reference)
        assertEquals("Sin ubicación", noMin.location)
    }

    @Test
    fun `seleccion y envio en la linea de estado`() {
        val sel = InventoryScreen.render(found, InventoryState.Shown(item, selected = StockAction.REMOVE), null)!!
        assertEquals("tap: retirar 1 · ↓ cancelar", sel.status)
        assertEquals(StockAction.REMOVE, sel.product!!.selected)
        val pending = InventoryScreen.render(found, InventoryState.Shown(item, pending = StockAction.ADD), null)!!
        assertEquals("Añadiendo…", pending.status)
        assertEquals(StockAction.ADD, pending.product!!.pending)
    }

    @Test
    fun `los avisos ocupan la linea superior`() {
        val s = InventoryScreen.render(found, InventoryState.Shown(item), Notice("Retirado 1 · quedan 17", Notice.Kind.INFO))!!
        assertEquals("Retirado 1 · quedan 17", s.top)
        assertEquals(TopStyle.NOTICE_INFO, s.topStyle)
    }
}
