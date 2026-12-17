package dev.yglasses.app.gesture

import android.view.KeyEvent

/** Acciones del HUD, vengan del touchpad, del botón de cámara o del teclado del emulador. */
enum class HudAction {
    /** Tap: escuchar / enviar la pregunta. */
    TAP,

    /** Deslizar hacia abajo: volver a la tarjeta actual o cancelar. */
    DOWN,

    /** Deslizar atrás: tarjeta anterior (más antigua). */
    BACKWARD,

    /** Deslizar adelante: tarjeta siguiente (más reciente). */
    FORWARD,

    /** Tap con dos dedos: entrar en el modo escaneo de códigos (o salir de él). */
    SCAN,

    /** Deslizar hacia arriba: modo teleprompter (dentro de él, elegir otro guion). */
    TELEPROMPTER,
}

/** Traducción de gestos y teclas a [HudAction]. Funciones puras para poder probarlas en la JVM. */
object HudInput {

    /** Gesto del touchpad → acción; null si el HUD no usa ese gesto. */
    fun fromGesture(gesture: GlassGestureDetector.Gesture): HudAction? = when (gesture) {
        GlassGestureDetector.Gesture.TAP -> HudAction.TAP
        GlassGestureDetector.Gesture.SWIPE_DOWN -> HudAction.DOWN
        GlassGestureDetector.Gesture.SWIPE_BACKWARD -> HudAction.BACKWARD
        GlassGestureDetector.Gesture.SWIPE_FORWARD -> HudAction.FORWARD
        GlassGestureDetector.Gesture.TWO_FINGER_TAP -> HudAction.SCAN
        GlassGestureDetector.Gesture.SWIPE_UP -> HudAction.TELEPROMPTER
        else -> null
    }

    /**
     * Tecla → acción; null si no está mapeada.
     *
     * - Espacio, Enter, DPAD_CENTER y CAMERA (botón de la Glass) = tap.
     * - Esc y Atrás = deslizar hacia abajo.
     * - ← / → = deslizar atrás / adelante.
     * - S = tap con dos dedos (modo escaneo).
     * - T = deslizar hacia arriba (teleprompter).
     */
    fun fromKeyCode(keyCode: Int): HudAction? = when (keyCode) {
        KeyEvent.KEYCODE_SPACE,
        KeyEvent.KEYCODE_ENTER,
        KeyEvent.KEYCODE_NUMPAD_ENTER,
        KeyEvent.KEYCODE_DPAD_CENTER,
        KeyEvent.KEYCODE_CAMERA,
        -> HudAction.TAP

        KeyEvent.KEYCODE_ESCAPE,
        KeyEvent.KEYCODE_BACK,
        -> HudAction.DOWN

        KeyEvent.KEYCODE_DPAD_LEFT -> HudAction.BACKWARD
        KeyEvent.KEYCODE_DPAD_RIGHT -> HudAction.FORWARD
        KeyEvent.KEYCODE_S -> HudAction.SCAN
        KeyEvent.KEYCODE_T -> HudAction.TELEPROMPTER
        else -> null
    }
}
