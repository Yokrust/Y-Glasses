package dev.yglasses.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.os.Bundle
import android.util.Log
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.WindowManager
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import dev.yglasses.app.databinding.ActivityMainBinding
import dev.yglasses.app.gesture.GlassGestureDetector
import dev.yglasses.app.gesture.HudAction
import dev.yglasses.app.gesture.HudInput
import dev.yglasses.app.hud.HudRenderer
import dev.yglasses.app.measure.HudMetrics
import dev.yglasses.app.measure.MeasureExtras
import dev.yglasses.app.measure.MeasureSettings
import dev.yglasses.app.measure.YgLog
import dev.yglasses.app.telemetry.TelemetryInput
import dev.yglasses.app.telemetry.TelemetryOverlayView
import dev.yglasses.app.telemetry.TelemetryPanelView
import dev.yglasses.app.teleprompter.TeleprompterView
import dev.yglasses.scanner.ScanFormat
import kotlinx.coroutines.launch

/**
 * Pantalla única de las gafas: el HUD de 640×360.
 *
 * - Pinta [HudViewModel.screen], que se deriva de `Assistant.state`.
 * - Touchpad ([GlassGestureDetector]), botón de cámara y teclado del emulador → [HudAction].
 * - Pantalla completa inmersiva y pantalla encendida mientras está en primer plano.
 * - Fuera de primer plano suelta cámara, micro y conexión ([HudViewModel.onBackground]).
 * - Pide CAMERA y RECORD_AUDIO al arrancar y avisa en el HUD si se deniegan.
 * - Extra `server_url` para cambiar el servidor (ver [ServerSettings]).
 * - Extra `ask` para preguntar por texto, sin micrófono (pruebas por adb):
 *   `adb shell am start -n dev.yglasses/.MainActivity --es ask "¿qué estoy viendo?"`
 * - Extra `scan` para abrir el modo escaneo de códigos (como el tap con dos dedos):
 *   `adb shell am start -n dev.yglasses/.MainActivity --ez scan true`
 * - Solo en debug, `scan_test_payload` (y opcional `scan_test_format`, p. ej. `EAN_13`) escanea
 *   un código generado en memoria, porque la cámara del emulador no ve códigos reales:
 *   `adb shell "am start -n dev.yglasses/.MainActivity --es scan_test_payload 'https://example.com'"`
 * - Extra `teleprompter` para abrir el teleprompter con un guion (`--es teleprompter <id>`) o con
 *   la lista (`--ez teleprompter true`), como deslizar hacia arriba o la tecla T.
 * - Solo en debug, `teleprompter_partial` simula una transcripción parcial del servidor, porque
 *   el micro del emulador no capta voz:
 *   `adb shell "am start -n dev.yglasses/.MainActivity --es teleprompter_partial 'afloja la tapa'"`
 * - Telemetría: mantener pulsado el touchpad (o tecla M) abre / cierra el panel; las alertas se
 *   superponen a todo (también al teleprompter) y un tap las reconoce ([HudViewModel.telemetry]).
 * - Extras para medir en hardware ([MeasureExtras]): umbrales del detector (`ep_*`), `camera_mode`,
 *   `reset` y, solo en debug, `dump_audio`, `dump_frame` y `ask_audio`. Se aplican antes que `ask`,
 *   así que `--ez reset true --es ask '…'` pregunta sin historial. Ver `glass/README.md`.
 * - Registra los gestos (reconocidos y descartados) y las teclas con el tag `YG.Gesture`.
 * - Mide lo que cabe en la respuesta del HUD ([HudMetrics]) para el `hello` al servidor.
 */
class MainActivity : AppCompatActivity(), GlassGestureDetector.OnGestureListener {

    private val vm: HudViewModel by viewModels()
    private lateinit var binding: ActivityMainBinding
    private lateinit var renderer: HudRenderer
    private lateinit var gestures: GlassGestureDetector
    private lateinit var teleprompterView: TeleprompterView
    private lateinit var telemetryPanel: TelemetryPanelView
    private lateinit var telemetryOverlay: TelemetryOverlayView

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { updatePermissionWarning() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        renderer = HudRenderer(binding)
        gestures = GlassGestureDetector(this, this, trace = { Log.d(YgLog.GESTURE, it) })
        binding.body.addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ -> measureHud(v as TextView) }
        teleprompterView = TeleprompterView(this).also(binding.root::addView)
        // Por encima de todo: el panel tapa el modo actual y el aviso de alerta, también el panel.
        telemetryPanel = TelemetryPanelView(this).also(binding.root::addView)
        telemetryOverlay = TelemetryOverlayView(this).also(binding.root::addView)

        // FLAG_KEEP_SCREEN_ON solo actúa mientras la ventana es visible: en segundo plano no gasta.
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        enterImmersive()

        if (savedInstanceState == null) {
            applyServerExtra(intent)
            vm.announceServer()
            requestMissingPermissions()
            applyMeasureExtras(intent)
            applyAskExtra(intent)
            applyScanExtras(intent)
            applyTeleprompterExtras(intent)
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                vm.screen.collect { renderer.render(it) }
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                vm.teleprompter.screen.collect { teleprompterView.render(it) }
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { vm.telemetry.panel.collect { telemetryPanel.render(it) } }
                vm.telemetry.overlay.collect { telemetryOverlay.render(it) }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (applyServerExtra(intent)) vm.announceServer()
        applyMeasureExtras(intent)
        applyAskExtra(intent)
        applyScanExtras(intent)
        applyTeleprompterExtras(intent)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) enterImmersive()
    }

    override fun onStart() {
        super.onStart()
        // Al volver de Ajustes el usuario puede haber concedido los permisos.
        updatePermissionWarning()
        vm.onForeground()
    }

    override fun onStop() {
        renderer.stop()
        teleprompterView.stop()
        // Una recreación por cambio de configuración no es "salir": no se suelta nada.
        if (!isChangingConfigurations) vm.onBackground()
        super.onStop()
    }

    // ── Entrada ────────────────────────────────────────────────────────────────

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean =
        gestures.onTouchEvent(ev) || super.dispatchTouchEvent(ev)

    override fun onGesture(gesture: GlassGestureDetector.Gesture): Boolean {
        if (TelemetryInput.isPanelGesture(gesture)) {
            vm.toggleTelemetryPanel()
            return true
        }
        val action = HudInput.fromGesture(gesture) ?: return false
        perform(action)
        return true
    }

    /**
     * Teclas mapeadas: se consumen tanto al pulsar como al soltar (para que Atrás no cierre la
     * actividad por su cuenta) y se ignoran las repeticiones de tecla mantenida.
     */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
            val action = if (TelemetryInput.isPanelKey(event.keyCode)) "panel de telemetría"
            else HudInput.fromKeyCode(event.keyCode)?.name ?: "sin acción"
            Log.d(YgLog.GESTURE, "tecla ${KeyEvent.keyCodeToString(event.keyCode)} → $action")
        }
        if (TelemetryInput.isPanelKey(event.keyCode)) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) vm.toggleTelemetryPanel()
            return true
        }
        val action = HudInput.fromKeyCode(event.keyCode) ?: return super.dispatchKeyEvent(event)
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) perform(action)
        return true
    }

    private fun perform(action: HudAction) {
        when (vm.onAction(action)) {
            HudViewModel.Effect.NONE -> Unit
            HudViewModel.Effect.REQUEST_MIC_PERMISSION -> requestMissingPermissions()
            HudViewModel.Effect.EXIT -> finish()
        }
    }

    // ── Configuración y permisos ──────────────────────────────────────────────

    /** Devuelve true si el intent traía una URL válida. */
    private fun applyServerExtra(intent: Intent?): Boolean {
        val url = intent?.getStringExtra(ServerSettings.EXTRA_SERVER_URL) ?: return false
        return vm.setServerUrl(url)
    }

    /** Extras de medida (ver [MeasureExtras]). Se quitan del intent para que no se repitan. */
    private fun applyMeasureExtras(intent: Intent?) {
        val extras = intent?.extras ?: return
        if (MeasureExtras.KEYS.none(extras::containsKey)) return
        @Suppress("DEPRECATION") // Bundle.get: el extra puede venir como --es, --ei, --ef o --ez
        val request = MeasureExtras.parse(
            get = { key -> extras.get(key) },
            current = MeasureSettings.get(this).endpointer,
            debug = BuildConfig.DEBUG,
        )
        MeasureExtras.KEYS.forEach(intent::removeExtra)
        vm.applyMeasure(request)
    }

    /** Lo que cabe en la respuesta con la letra de las respuestas (C14, `hello`). */
    private fun measureHud(body: TextView) {
        val size = HudMetrics.measure(
            body,
            maxTextPx = resources.getDimension(R.dimen.hud_text_answer),
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL),
        )
        HudMetrics.update(size)
    }

    private fun applyAskExtra(intent: Intent?) {
        intent?.getStringExtra(EXTRA_ASK)?.takeIf { it.isNotBlank() }?.let(vm::ask)
        intent?.removeExtra(EXTRA_ASK) // que no se repita al recrear la actividad
    }

    private fun applyScanExtras(intent: Intent?) {
        intent ?: return
        val payload = if (BuildConfig.DEBUG) intent.getStringExtra(EXTRA_SCAN_TEST_PAYLOAD) else null
        if (payload != null) {
            val format = intent.getStringExtra(EXTRA_SCAN_TEST_FORMAT)
                ?.let { name -> ScanFormat.entries.firstOrNull { it.name.equals(name, ignoreCase = true) } }
                ?: ScanFormat.QR_CODE
            vm.startScan(testPayload = payload, testFormat = format)
        } else if (intent.getBooleanExtra(EXTRA_SCAN, false)) {
            vm.startScan()
        }
        // Que no se repitan al recrear la actividad.
        intent.removeExtra(EXTRA_SCAN)
        intent.removeExtra(EXTRA_SCAN_TEST_PAYLOAD)
        intent.removeExtra(EXTRA_SCAN_TEST_FORMAT)
    }

    private fun applyTeleprompterExtras(intent: Intent?) {
        intent ?: return
        val id = intent.getStringExtra(EXTRA_TELEPROMPTER)
        if (id != null) {
            vm.startTeleprompter(id.takeUnless { it.isBlank() || it == "lista" })
        } else if (intent.getBooleanExtra(EXTRA_TELEPROMPTER, false)) {
            vm.startTeleprompter(null)
        }
        if (BuildConfig.DEBUG) intent.getStringExtra(EXTRA_TELEPROMPTER_PARTIAL)?.let { vm.teleprompter.injectPartial(it) }
        // Que no se repitan al recrear la actividad.
        intent.removeExtra(EXTRA_TELEPROMPTER)
        intent.removeExtra(EXTRA_TELEPROMPTER_PARTIAL)
    }

    private fun requestMissingPermissions() {
        val missing = PERMISSIONS.filterNot { granted(it) }
        if (missing.isNotEmpty()) permissionLauncher.launch(missing.toTypedArray())
    }

    private fun updatePermissionWarning() {
        val mic = granted(Manifest.permission.RECORD_AUDIO)
        val camera = granted(Manifest.permission.CAMERA)
        vm.micGranted = mic
        vm.setPermissionWarning(
            when {
                !mic && !camera -> getString(R.string.perm_both_denied)
                !mic -> getString(R.string.perm_mic_denied)
                !camera -> getString(R.string.perm_camera_denied)
                else -> null
            },
        )
    }

    private fun granted(permission: String) =
        ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

    private fun enterImmersive() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    private companion object {
        val PERMISSIONS = listOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
        const val EXTRA_ASK = "ask"
        const val EXTRA_SCAN = "scan"
        const val EXTRA_SCAN_TEST_PAYLOAD = "scan_test_payload"
        const val EXTRA_SCAN_TEST_FORMAT = "scan_test_format"
        const val EXTRA_TELEPROMPTER = "teleprompter"
        const val EXTRA_TELEPROMPTER_PARTIAL = "teleprompter_partial"
    }
}
