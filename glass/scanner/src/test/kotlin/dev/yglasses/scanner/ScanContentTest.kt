package dev.yglasses.scanner

import dev.yglasses.scanner.ScanContent.Companion.classify
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ScanContentTest {
    private val qr = ScanFormat.QR_CODE

    @Test fun urls() {
        assertEquals(ScanContent.Url("https://example.com/a?b=1"), classify("https://example.com/a?b=1", qr))
        assertIs<ScanContent.Url>(classify("HTTP://EXAMPLE.COM", qr))
        assertIs<ScanContent.Url>(classify("  https://x.es/ruta  ", ScanFormat.CODE_128))
        assertIs<ScanContent.Text>(classify("https://", qr))
        assertIs<ScanContent.Text>(classify("https://con espacios.com", qr))
        assertIs<ScanContent.Text>(classify("ftp://example.com", qr))
    }

    @Test fun `configuracion minima`() {
        val c = assertIs<ScanContent.Config>(classify("yglasses://config?server=ws%3A%2F%2F10.0.2.2%3A8000%2Fws", qr)).config
        assertEquals("ws://10.0.2.2:8000/ws", c.server)
        assertNull(c.token)
        assertEquals("ws://10.0.2.2:8000/ws", c.serverUrl)
    }

    @Test fun `configuracion con token`() {
        val c = YGlassesConfig.parse("yglasses://config?server=wss%3A%2F%2Fglass.example.com%2Fws&token=a%2Bb%20c").getOrThrow()
        assertEquals("a+b c", c.token)
        assertEquals("wss://glass.example.com/ws?token=a%2Bb%20c", c.serverUrl)
        assertEquals("wss://glass.example.com/ws?token=••••", c.displayUrl)
        // Si el servidor ya tiene consulta, el token va con &.
        assertEquals("ws://h:1/ws?x=1&token=t", YGlassesConfig("ws://h:1/ws?x=1", "t").serverUrl)
    }

    @Test fun `ida y vuelta toUri - parse`() {
        for (c in listOf(
            YGlassesConfig("ws://192.168.1.50:8000/ws"),
            YGlassesConfig("wss://glass.example.com:443/ws", "s3cr3t+/=&?"),
            YGlassesConfig("ws://10.0.2.2:8000/ws?token=dentro"),
        )) {
            assertEquals(c, YGlassesConfig.parse(c.toUri()).getOrThrow())
        }
        assertEquals(
            "yglasses://config?server=ws%3A%2F%2F192.168.1.50%3A8000%2Fws&token=abc123",
            YGlassesConfig("ws://192.168.1.50:8000/ws", "abc123").toUri(),
        )
    }

    @Test fun `esquema sin distinguir mayusculas y parametros desconocidos ignorados`() {
        val c = YGlassesConfig.parse("YGLASSES://CONFIG?v=2&SERVER=ws%3A%2F%2Fh%3A1%2Fws&extra=1").getOrThrow()
        assertEquals("ws://h:1/ws", c.server)
    }

    @Test fun `configuraciones no validas`() {
        for (bad in listOf(
            "yglasses://config",
            "yglasses://config?token=abc",
            "yglasses://config?server=http%3A%2F%2Fh%2Fws",
            "yglasses://config?server=ws%3A%2F%2F",
            "yglasses://config?server=ws%3A%2F%2Fh%2Fws%3Ftoken%3Dx&token=y",
            "yglasses://configuracion?server=ws%3A%2F%2Fh%2Fws",
        )) {
            val r = classify(bad, qr)
            assertIs<ScanContent.InvalidConfig>(r, bad)
            assertTrue(r.reason.isNotBlank())
        }
    }

    @Test fun wifi() {
        val w = assertIs<ScanContent.Wifi>(classify("WIFI:T:WPA;S:Taller 3;P:clave;;", qr))
        assertEquals("Taller 3", w.ssid)
        assertEquals("WPA", w.security)
        assertTrue(w.hasPassword)
        assertFalse(w.hidden)

        val esc = assertIs<ScanContent.Wifi>(classify("""WIFI:S:a\;b\:c\\d;T:nopass;H:true;;""", qr))
        assertEquals("""a;b:c\d""", esc.ssid)
        assertNull(esc.security)
        assertFalse(esc.hasPassword)
        assertTrue(esc.hidden)

        assertEquals("con comillas", assertIs<ScanContent.Wifi>(classify("WIFI:S:\"con comillas\";;", qr)).ssid)
        // Sin SSID no es una red.
        assertIs<ScanContent.Text>(classify("WIFI:T:WPA;P:x;;", qr))
    }

    @Test fun productos() {
        val p = assertIs<ScanContent.Product>(classify("8412345678905", ScanFormat.EAN_13))
        assertEquals("Producto", p.kind)
        assertEquals("Libro (ISBN)", classify("9788420412146", ScanFormat.EAN_13).kind)
        assertIs<ScanContent.Product>(classify("036000291452", ScanFormat.UPC_A))
        assertIs<ScanContent.Product>(classify("96385074", ScanFormat.EAN_8))
        // Los mismos dígitos en un QR o un Code 128 son texto.
        assertIs<ScanContent.Text>(classify("8412345678905", qr))
        assertIs<ScanContent.Text>(classify("8412345678905", ScanFormat.CODE_128))
    }

    @Test fun texto() {
        assertEquals(ScanContent.Text("  LOTE 42  "), classify("  LOTE 42  ", ScanFormat.DATA_MATRIX))
        assertEquals("Texto", classify("hola", qr).kind)
    }

    @Test fun `el contenido viaja en el resultado`() {
        assertIs<ScanContent.Url>(ScanResult("https://a.es", qr, 3).content)
    }
}
