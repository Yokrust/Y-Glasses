package dev.yglasses.app

import dev.yglasses.app.hud.BodyStyle
import dev.yglasses.app.hud.Notice
import dev.yglasses.app.hud.ScanScreen
import dev.yglasses.app.hud.TopStyle
import dev.yglasses.app.scan.Decoded
import dev.yglasses.app.scan.ScanState
import dev.yglasses.scanner.ScanContent
import dev.yglasses.scanner.ScanFormat
import dev.yglasses.scanner.ScanResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScanScreenTest {
    private fun found(text: String, format: ScanFormat = ScanFormat.QR_CODE) =
        ScanScreen.render(ScanState.Found(Decoded(ScanResult(text, format, 4), 19)), null)!!

    @Test fun `apagado deja pintar al asistente`() {
        assertNull(ScanScreen.render(ScanState.Off, null))
        assertNull(ScanScreen.render(ScanState.TimedOut, null))
    }

    @Test fun `buscando muestra la reticula y la cuenta atras`() {
        val r = ScanScreen.render(ScanState.Scanning(elapsedMs = 2_100, frames = 7, cameraOk = true), null)!!
        assertEquals(ScanScreen.SCANNING, r.top)
        assertTrue(r.reticle)
        assertEquals("", r.body)
        assertEquals("18 s", r.meta)
        // La escena no cambia con cada foto: el cuerpo no parpadea.
        assertEquals(r.sceneKey, ScanScreen.render(ScanState.Scanning(2_400, 8, true), null)!!.sceneKey)
        assertEquals("20 s", ScanScreen.render(ScanState.Scanning(0, 0, true), null)!!.meta)
    }

    @Test fun `sin camara lo dice`() {
        assertEquals(ScanScreen.NO_CAMERA, ScanScreen.render(ScanState.Scanning(1_000, 0, cameraOk = false), null)!!.body)
    }

    @Test fun `un aviso ocupa la linea superior`() {
        val r = ScanScreen.render(ScanState.Scanning(0, 0, true), Notice("Sin permiso de cámara", Notice.Kind.WARN))!!
        assertEquals("Sin permiso de cámara", r.top)
        assertEquals(TopStyle.NOTICE_WARN, r.topStyle)
    }

    @Test fun `configuracion pide tap para usar el servidor y tapa el token`() {
        val r = found("yglasses://config?server=ws%3A%2F%2F10.0.2.2%3A8000%2Fws&token=secreto")
        assertEquals("QR · Configuración Y-Glasses", r.top)
        assertEquals("ws://10.0.2.2:8000/ws?token=••••", r.body)
        assertTrue(r.status.startsWith(ScanScreen.APPLY_CONFIG))
        assertEquals("19 ms", r.meta)
        assertFalse(r.reticle)
    }

    @Test fun `configuracion no valida en rojo`() {
        val r = found("yglasses://config?server=http%3A%2F%2Fx")
        assertEquals(BodyStyle.ERROR, r.bodyStyle)
        assertFalse(r.status.startsWith(ScanScreen.APPLY_CONFIG))
    }

    @Test fun `wifi solo muestra la red`() {
        val r = found("WIFI:T:WPA;S:Taller 3;P:clave-secreta;;")
        assertEquals("QR · Red Wi-Fi", r.top)
        assertEquals("Taller 3\nSeguridad WPA", r.body)
        assertFalse(r.body.contains("clave"))
        assertEquals("Red wifi Taller 3", ScanScreen.speech(ScanContent.classify("WIFI:S:Taller 3;;", ScanFormat.QR_CODE)))
    }

    @Test fun `producto, enlace y texto`() {
        assertEquals("EAN-13 · Producto", found("8412345678905", ScanFormat.EAN_13).top)
        assertEquals("8412345678905", found("8412345678905", ScanFormat.EAN_13).body)
        assertEquals("example.com/manual", found("https://example.com/manual").body)
        assertEquals("Code 128 · Texto", found("PALET-7731-B", ScanFormat.CODE_128).top)
        assertEquals("tap: escanear otro · ↓ salir", found("hola").status)
    }
}
