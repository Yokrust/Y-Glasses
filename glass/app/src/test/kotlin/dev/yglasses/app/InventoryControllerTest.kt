package dev.yglasses.app

import dev.yglasses.app.gesture.HudAction
import dev.yglasses.app.inventory.InventoryApi
import dev.yglasses.app.inventory.InventoryController
import dev.yglasses.app.inventory.InventoryItem
import dev.yglasses.app.inventory.InventoryResult
import dev.yglasses.app.inventory.InventoryState
import dev.yglasses.app.inventory.StockAction
import dev.yglasses.scanner.ScanContent
import dev.yglasses.scanner.ScanFormat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class InventoryControllerTest {
    private val bearing = InventoryItem(
        codigo = "2020000000020", nombre = "Rodamiento rígido de bolas 6205-2RS", referencia = "6205-2RS",
        ubicacion = "B-02-2", stock = 7, stockMinimo = 10,
    )

    /** Inventario en memoria; [gate] permite dejar una respuesta "en el aire". */
    private class FakeApi(items: List<InventoryItem>) : InventoryApi {
        val stock = items.associateBy { it.codigo }.toMutableMap()
        var offline = false
        var gate: CompletableDeferred<Unit>? = null
        val adjusts = mutableListOf<Pair<String, Int>>()

        override suspend fun lookup(code: String): InventoryResult {
            gate?.await()
            if (offline) return InventoryResult.Failed("Sin conexión con el servidor", offline = true)
            return stock[code]?.let { InventoryResult.Found(it) } ?: InventoryResult.NotFound
        }

        override suspend fun adjust(code: String, delta: Int): InventoryResult {
            gate?.await()
            adjusts += code to delta
            if (offline) return InventoryResult.Failed("Sin conexión con el servidor", offline = true)
            val it = stock[code] ?: return InventoryResult.NotFound
            if (it.stock + delta < 0) return InventoryResult.Rejected("Stock insuficiente", it.stock)
            return InventoryResult.Found(it.copy(stock = it.stock + delta)).also { r -> stock[code] = r.item }
        }
    }

    private val spoken = mutableListOf<String>()
    private val notices = mutableListOf<Pair<String, Boolean>>()

    private fun TestScope.controller(api: InventoryApi) =
        InventoryController(this, api, speak = { spoken += it }, notice = { t, w -> notices += t to w })

    private fun TestScope.shown(api: FakeApi = FakeApi(listOf(bearing))): Pair<InventoryController, FakeApi> {
        val c = controller(api)
        c.open(bearing.codigo)
        runCurrent()
        return c to api
    }

    @Test
    fun `que codigos se buscan`() {
        assertEquals("2010000000014", InventoryController.codeFor(ScanContent.classify("2010000000014", ScanFormat.EAN_13)))
        assertEquals("YG-KIT-0001", InventoryController.codeFor(ScanContent.classify(" YG-KIT-0001 ", ScanFormat.DATA_MATRIX)))
        assertEquals("YG-M12-5M", InventoryController.codeFor(ScanContent.classify("YG-M12-5M", ScanFormat.QR_CODE)))
        assertNull(InventoryController.codeFor(ScanContent.classify("https://example.com", ScanFormat.QR_CODE)))
        assertNull(InventoryController.codeFor(ScanContent.classify("WIFI:S:red;T:WPA;P:x;;", ScanFormat.QR_CODE)))
        assertNull(InventoryController.codeFor(ScanContent.classify("yglasses://config?server=ws%3A%2F%2Fh%2Fws", ScanFormat.QR_CODE)))
        assertNull(InventoryController.codeFor(ScanContent.classify("línea 1\nlínea 2", ScanFormat.QR_CODE)))
        assertNull(InventoryController.codeFor(ScanContent.classify("x".repeat(65), ScanFormat.QR_CODE)))
    }

    @Test
    fun `frase del TTS con nombre corto y ubicacion sin guiones`() {
        assertEquals("Rodamiento rígido de bolas 6205-2RS. Ubicación B 02 2.", InventoryController.speechFor(bearing))
        val bolt = bearing.copy(nombre = "Tornillo hexagonal DIN 933 M8×30 inox A2", ubicacion = "A-01-1")
        assertEquals("Tornillo hexagonal DIN 933 M8 por 30 inox. Ubicación A 01 1.", InventoryController.speechFor(bolt))
        assertEquals("Kit.", InventoryController.speechFor(bearing.copy(nombre = "Kit", ubicacion = "")))
    }

    @Test
    fun `buscando y luego la ficha, que se lee en voz alta`() = runTest {
        val api = FakeApi(listOf(bearing)).apply { gate = CompletableDeferred() }
        val c = controller(api)
        c.open(bearing.codigo)
        runCurrent()
        assertEquals(InventoryState.Loading(bearing.codigo), c.state.value)
        assertTrue("el tap no hace nada mientras busca", c.onAction(HudAction.TAP))
        assertFalse("abajo sale del escaneo", c.onAction(HudAction.DOWN))
        api.gate!!.complete(Unit)
        runCurrent()
        assertEquals(InventoryState.Shown(bearing), c.state.value)
        assertEquals(listOf("Rodamiento rígido de bolas 6205-2RS. Ubicación B 02 2."), spoken)
    }

    @Test
    fun `codigo que no existe`() = runTest {
        val c = controller(FakeApi(emptyList()))
        c.open("2000000000000")
        runCurrent()
        assertEquals(InventoryState.Missing("2000000000000"), c.state.value)
        assertEquals(listOf("No está en el inventario"), spoken)
        assertFalse("tap = escanear otro (lo decide el escaneo)", c.onAction(HudAction.TAP))
    }

    @Test
    fun `sin conexion y tap para reintentar`() = runTest {
        val api = FakeApi(listOf(bearing)).apply { offline = true }
        val c = controller(api)
        c.open(bearing.codigo)
        runCurrent()
        val failed = c.state.value as InventoryState.Failed
        assertTrue(failed.offline)
        assertEquals("Sin conexión con el servidor", failed.message)
        assertEquals(listOf("Sin conexión con el inventario"), spoken)
        api.offline = false
        assertTrue(c.onAction(HudAction.TAP))
        runCurrent()
        assertEquals(InventoryState.Shown(bearing), c.state.value)
    }

    @Test
    fun `deslizar selecciona y el tap confirma`() = runTest {
        val (c, api) = shown()
        assertTrue(c.onAction(HudAction.FORWARD))
        assertEquals(StockAction.REMOVE, (c.state.value as InventoryState.Shown).selected)
        assertTrue(api.adjusts.isEmpty())
        assertTrue(c.onAction(HudAction.BACKWARD))
        assertEquals(StockAction.ADD, (c.state.value as InventoryState.Shown).selected)
        assertTrue(c.onAction(HudAction.FORWARD))
        assertTrue(c.onAction(HudAction.TAP))
        assertEquals(StockAction.REMOVE, (c.state.value as InventoryState.Shown).pending)
        runCurrent()
        assertEquals(listOf(bearing.codigo to -1), api.adjusts)
        assertEquals(InventoryState.Shown(bearing.copy(stock = 6)), c.state.value)
        assertEquals("Retirado 1 · quedan 6" to false, notices.last())
        assertEquals("Quedan 6", spoken.last())

        c.onAction(HudAction.BACKWARD)
        c.onAction(HudAction.TAP)
        runCurrent()
        assertEquals(7, (c.state.value as InventoryState.Shown).item.stock)
        assertEquals("Añadido 1 · hay 7" to false, notices.last())
    }

    @Test
    fun `tap sin seleccion no ajusta nada`() = runTest {
        val (c, api) = shown()
        assertFalse("sin selección el tap es del escaneo (escanear otro)", c.onAction(HudAction.TAP))
        runCurrent()
        assertTrue(api.adjusts.isEmpty())
    }

    @Test
    fun `abajo quita la seleccion sin salir`() = runTest {
        val (c, api) = shown()
        c.onAction(HudAction.FORWARD)
        assertTrue(c.onAction(HudAction.DOWN))
        assertNull((c.state.value as InventoryState.Shown).selected)
        assertFalse("ahora sí sale", c.onAction(HudAction.DOWN))
        c.onAction(HudAction.TAP)
        runCurrent()
        assertTrue(api.adjusts.isEmpty())
    }

    @Test
    fun `la seleccion caduca`() = runTest {
        val (c, api) = shown()
        c.onAction(HudAction.FORWARD)
        advanceTimeBy(7_900)
        assertEquals(StockAction.REMOVE, (c.state.value as InventoryState.Shown).selected)
        c.onAction(HudAction.BACKWARD) // cambiar de opción reinicia la cuenta
        advanceTimeBy(7_900)
        assertEquals(StockAction.ADD, (c.state.value as InventoryState.Shown).selected)
        advanceTimeBy(200)
        assertNull((c.state.value as InventoryState.Shown).selected)
        assertFalse(c.onAction(HudAction.TAP))
        runCurrent()
        assertTrue(api.adjusts.isEmpty())
    }

    @Test
    fun `no se puede retirar si no hay stock`() = runTest {
        val empty = bearing.copy(stock = 0)
        val c = controller(FakeApi(listOf(empty)))
        c.open(empty.codigo)
        runCurrent()
        assertTrue(c.onAction(HudAction.FORWARD))
        assertNull((c.state.value as InventoryState.Shown).selected)
        assertEquals("No hay stock que retirar" to true, notices.last())
        assertTrue(c.onAction(HudAction.BACKWARD)) // añadir sí
        assertEquals(StockAction.ADD, (c.state.value as InventoryState.Shown).selected)
    }

    @Test
    fun `stock insuficiente en el servidor`() = runTest {
        // La ficha dice 7, pero otro operario ha retirado todo mientras tanto.
        val api = FakeApi(listOf(bearing))
        val (c, _) = shown(api)
        api.stock[bearing.codigo] = bearing.copy(stock = 0)
        c.onAction(HudAction.FORWARD)
        c.onAction(HudAction.TAP)
        runCurrent()
        val s = c.state.value as InventoryState.Shown
        assertEquals(0, s.item.stock)
        assertNull(s.pending)
        assertEquals("Stock insuficiente" to true, notices.last())
    }

    @Test
    fun `ajuste sin conexion`() = runTest {
        val (c, api) = shown()
        api.offline = true
        c.onAction(HudAction.FORWARD)
        c.onAction(HudAction.TAP)
        runCurrent()
        assertEquals(InventoryState.Shown(bearing), c.state.value)
        assertEquals("No se ha ajustado: Sin conexión con el servidor" to true, notices.last())
    }

    @Test
    fun `gestos ignorados mientras se envia y el ajuste sobrevive a salir`() = runTest {
        val (c, api) = shown()
        api.gate = CompletableDeferred()
        c.onAction(HudAction.FORWARD)
        c.onAction(HudAction.TAP)
        runCurrent()
        assertTrue(c.onAction(HudAction.TAP))
        assertTrue(c.onAction(HudAction.BACKWARD))
        assertFalse(c.onAction(HudAction.DOWN))
        c.clear() // el usuario sale del escaneo
        api.gate!!.complete(Unit)
        runCurrent()
        assertEquals(listOf(bearing.codigo to -1), api.adjusts)
        assertEquals(InventoryState.Idle, c.state.value)
        assertEquals("Retirado 1 · quedan 6" to false, notices.last())
    }

    @Test
    fun `una busqueda vieja no pisa la nueva`() = runTest {
        val other = bearing.copy(codigo = "2010000000014", nombre = "Tornillo")
        val api = FakeApi(listOf(bearing, other)).apply { gate = CompletableDeferred() }
        val c = controller(api)
        c.open(bearing.codigo)
        runCurrent()
        c.clear()
        c.open(other.codigo)
        api.gate!!.complete(Unit)
        runCurrent()
        assertEquals(InventoryState.Shown(other), c.state.value)
    }
}
