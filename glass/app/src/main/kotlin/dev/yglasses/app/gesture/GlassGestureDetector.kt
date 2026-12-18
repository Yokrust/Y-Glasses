/*
 * Copyright 2019 Google LLC
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

/*
 * AVISO DE MODIFICACIÓN (Apache-2.0, §4.b): este archivo es una versión modificada de
 * GestureLibrarySample/main/src/main/java/com/example/glass/ui/GlassGestureDetector.java
 * de https://github.com/googlesamples/glass-enterprise-samples (Google LLC).
 *
 * Cambios de Y-Glasses (2026): portado de Java a Kotlin, paquete dev.yglasses.app.gesture,
 * KDoc traducido al español, comprobación de nulos de currentDownEvent y un registro opcional
 * ([trace]) de cada toque, reconocido o descartado, con sus medidas. Los umbrales y la lógica de
 * detección (ángulos, distancias, velocidades) son los del original.
 */

package dev.yglasses.app.gesture

import android.content.Context
import android.os.CountDownTimer
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.ViewConfiguration
import kotlin.math.abs
import kotlin.math.tan

/**
 * Detector de gestos del touchpad de Google Glass.
 *
 * Detecta gestos de uno y dos dedos: TAP, TAP_AND_HOLD, TWO_FINGER_TAP, SWIPE_FORWARD,
 * SWIPE_BACKWARD, SWIPE_UP, SWIPE_DOWN y sus variantes de dos dedos.
 *
 * Un deslizamiento se decide por la tangente del movimiento, la distancia y la velocidad.
 * Para evitar SWIPE_UP/SWIPE_DOWN accidentales, solo se detectan si el ángulo con el eje
 * horizontal del touchpad está entre 60° y 120°; cualquier otro deslizamiento cuenta como
 * SWIPE_FORWARD o SWIPE_BACKWARD según el signo del movimiento en X.
 *
 * Con [trace], cada toque deja una línea (C11 del plan de pruebas en hardware) para ajustar los
 * umbrales de [SWIPE_DISTANCE_THRESHOLD_PX] y [SWIPE_VELOCITY_THRESHOLD_PX] en la Glass:
 * `gesto SWIPE_FORWARD dedos=1 dx=-212 dy=8 vx=-1630 vy=40 ms=140 tap=no` o
 * `descartado dedos=1 dx=-62 dy=3 vx=-480 vy=0 ms=210 tap=no` (ni tap ni deslizamiento).
 *
 * ```
 *           ______________________________________________________________
 *          |                     \        UP         /                    |
 *          |                       \               /                      |
 *          |                         60         120                       |
 *          |                           \       /                          |
 *          |                             \   /                            |
 *          |  BACKWARD  <-------  0  ------------  180  ------>  FORWARD  |
 *          |                             /   \                            |
 *          |                           /       \                          |
 *          |                         60         120                       |
 *          |                       /               \                      |
 *          |                     /       DOWN        \                    |
 *           --------------------------------------------------------------
 * ```
 */
class GlassGestureDetector(
    context: Context,
    private val onGestureListener: OnGestureListener,
    /** Recibe una línea por toque (reconocido o no); null = sin registro. */
    private val trace: ((String) -> Unit)? = null,
) {

    /** Gestos que se reconocen. */
    enum class Gesture {
        TAP,
        TAP_AND_HOLD,
        TWO_FINGER_TAP,
        SWIPE_FORWARD,
        TWO_FINGER_SWIPE_FORWARD,
        SWIPE_BACKWARD,
        TWO_FINGER_SWIPE_BACKWARD,
        SWIPE_UP,
        TWO_FINGER_SWIPE_UP,
        SWIPE_DOWN,
        TWO_FINGER_SWIPE_DOWN,
    }

    /** Recibe los gestos detectados. */
    interface OnGestureListener {
        /** Notifica un gesto; devuelve true si lo ha gestionado. */
        fun onGesture(gesture: Gesture): Boolean

        /**
         * Desplazamiento entre el [MotionEvent] inicial [e1] y el actual [e2]. [distanceX] y
         * [distanceY] son la distancia desde la última llamada, no entre [e1] y [e2].
         */
        fun onScroll(e1: MotionEvent, e2: MotionEvent, distanceX: Float, distanceY: Float): Boolean = false

        /** El dedo se ha levantado del touchpad. */
        fun onTouchEnded() {}
    }

    private val touchSlopSquare: Int = ViewConfiguration.get(context).scaledTouchSlop.let { it * it }

    internal val tapAndHoldCountDownTimer =
        object : CountDownTimer(TAP_AND_HOLD_THRESHOLD_MS, TAP_AND_HOLD_THRESHOLD_MS) {
            override fun onTick(millisUntilFinished: Long) {}

            override fun onFinish() {
                isTapAndHoldPerformed = true
                trace?.invoke("gesto TAP_AND_HOLD dedos=1 ms=$TAP_AND_HOLD_THRESHOLD_MS")
                onGestureListener.onGesture(Gesture.TAP_AND_HOLD)
            }
        }

    /**
     * Se pone a true en cada [MotionEvent.ACTION_DOWN] y sigue así hasta que el dedo sale de la
     * región de tap (calculada con [ViewConfiguration.getScaledTouchSlop]). Si es false, no se
     * notifican TAP ni TWO_FINGER_TAP: evita taps falsos al desplazarse por el touchpad.
     */
    private var isInTapRegion = false
    private var isTwoFingerGesture = false
    private var isActionDownPerformed = false
    private var isTapAndHoldPerformed = false
    private var firstFingerDownX = 0f
    private var firstFingerDownY = 0f
    private var firstFingerLastFocusX = 0f
    private var firstFingerLastFocusY = 0f
    private var firstFingerVelocityX = 0f
    private var firstFingerVelocityY = 0f
    private var firstFingerDistanceX = 0f
    private var firstFingerDistanceY = 0f
    private var secondFingerDownX = 0f
    private var secondFingerDownY = 0f
    private var secondFingerDistanceX = 0f
    private var secondFingerDistanceY = 0f
    private var velocityTracker: VelocityTracker? = null
    private var currentDownEvent: MotionEvent? = null
    /** Gesto notificado en el último ACTION_UP (para [trace]). */
    private var recognized: Gesture? = null

    /**
     * Procesa un [MotionEvent] que llega a la actividad.
     *
     * @return true si el evento ha producido un gesto gestionado.
     */
    fun onTouchEvent(motionEvent: MotionEvent): Boolean {
        val tracker = velocityTracker ?: VelocityTracker.obtain().also { velocityTracker = it }
        tracker.addMovement(motionEvent)
        var handled = false

        when (motionEvent.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                tapAndHoldCountDownTimer.start()
                firstFingerDownX = motionEvent.x
                firstFingerLastFocusX = firstFingerDownX
                firstFingerDownY = motionEvent.y
                firstFingerLastFocusY = firstFingerDownY
                isActionDownPerformed = true
                isInTapRegion = true
                currentDownEvent?.recycle()
                currentDownEvent = MotionEvent.obtain(motionEvent)
            }

            MotionEvent.ACTION_POINTER_DOWN -> {
                tapAndHoldCountDownTimer.cancel()
                isTwoFingerGesture = true
                secondFingerDownX = motionEvent.getX(motionEvent.actionIndex)
                secondFingerDownY = motionEvent.getY(motionEvent.actionIndex)
            }

            MotionEvent.ACTION_MOVE -> {
                val firstFingerFocusX = motionEvent.getX(FIRST_FINGER_POINTER_INDEX)
                val firstFingerFocusY = motionEvent.getY(FIRST_FINGER_POINTER_INDEX)
                val scrollX = firstFingerLastFocusX - firstFingerFocusX
                val scrollY = firstFingerLastFocusY - firstFingerFocusY
                firstFingerDistanceX = firstFingerFocusX - firstFingerDownX
                firstFingerDistanceY = firstFingerFocusY - firstFingerDownY
                if (motionEvent.pointerCount > 1) {
                    secondFingerDistanceX = motionEvent.getX(SECOND_FINGER_POINTER_INDEX) - secondFingerDownX
                    secondFingerDistanceY = motionEvent.getY(SECOND_FINGER_POINTER_INDEX) - secondFingerDownY
                }
                if (isInTapRegion) {
                    val distance = firstFingerDistanceX * firstFingerDistanceX +
                        firstFingerDistanceY * firstFingerDistanceY
                    var distanceSecondFinger = 0f
                    if (motionEvent.pointerCount > 1) {
                        distanceSecondFinger = secondFingerDistanceX * secondFingerDistanceX +
                            secondFingerDistanceY * secondFingerDistanceY
                    }
                    if (distance > touchSlopSquare || distanceSecondFinger > touchSlopSquare) {
                        tapAndHoldCountDownTimer.cancel()
                        isInTapRegion = false
                    }
                }
                if (abs(scrollX) >= 1 || abs(scrollY) >= 1) {
                    val down = currentDownEvent
                    if (down != null) {
                        handled = onGestureListener.onScroll(down, motionEvent, scrollX, scrollY)
                    }
                    firstFingerLastFocusX = firstFingerFocusX
                    firstFingerLastFocusY = firstFingerFocusY
                }
            }

            MotionEvent.ACTION_UP -> {
                tapAndHoldCountDownTimer.cancel()
                tracker.computeCurrentVelocity(VELOCITY_UNIT)
                val pointerId = motionEvent.getPointerId(motionEvent.actionIndex)
                firstFingerVelocityX = tracker.getXVelocity(pointerId)
                firstFingerVelocityY = tracker.getYVelocity(pointerId)
                val twoFingers = isTwoFingerGesture
                val held = isTapAndHoldPerformed
                recognized = null
                handled = detectGesture()
                if (!held) trace?.invoke(describe(recognized, twoFingers, handled, motionEvent))
                onTouchEnded()
            }

            MotionEvent.ACTION_CANCEL -> {
                tapAndHoldCountDownTimer.cancel()
                tracker.recycle()
                velocityTracker = null
                isInTapRegion = false
                isTapAndHoldPerformed = false
            }
        }
        return handled
    }

    private fun detectGesture(): Boolean {
        if (!isActionDownPerformed) return false
        if (isTapAndHoldPerformed) return false
        val tan = if (firstFingerDistanceX != 0f) {
            abs(firstFingerDistanceY / firstFingerDistanceX).toDouble()
        } else {
            Double.MAX_VALUE
        }
        return if (isTwoFingerGesture) {
            val tanSecondFinger = if (secondFingerDistanceX != 0f) {
                abs(secondFingerDistanceY / secondFingerDistanceX).toDouble()
            } else {
                Double.MAX_VALUE
            }
            detectTwoFingerGesture(tan, tanSecondFinger)
        } else {
            detectOneFingerGesture(tan)
        }
    }

    private fun detectOneFingerGesture(tan: Double): Boolean {
        if (tan > TAN_ANGLE_DEGREES) {
            if (abs(firstFingerDistanceY) < SWIPE_DISTANCE_THRESHOLD_PX ||
                abs(firstFingerVelocityY) < SWIPE_VELOCITY_THRESHOLD_PX
            ) {
                if (isInTapRegion) return notify(Gesture.TAP)
            } else if (firstFingerDistanceY < 0) {
                return notify(Gesture.SWIPE_UP)
            } else if (firstFingerDistanceY > 0) {
                return notify(Gesture.SWIPE_DOWN)
            }
        } else {
            if (abs(firstFingerDistanceX) < SWIPE_DISTANCE_THRESHOLD_PX ||
                abs(firstFingerVelocityX) < SWIPE_VELOCITY_THRESHOLD_PX
            ) {
                if (isInTapRegion) return notify(Gesture.TAP)
            } else if (firstFingerDistanceX < 0) {
                return notify(Gesture.SWIPE_FORWARD)
            } else if (firstFingerDistanceX > 0) {
                return notify(Gesture.SWIPE_BACKWARD)
            }
        }
        return false
    }

    private fun detectTwoFingerGesture(tan: Double, tanSecondFinger: Double): Boolean {
        if (tan > TAN_ANGLE_DEGREES && tanSecondFinger > TAN_ANGLE_DEGREES) {
            if (abs(firstFingerDistanceY) < SWIPE_DISTANCE_THRESHOLD_PX ||
                abs(firstFingerVelocityY) < SWIPE_VELOCITY_THRESHOLD_PX
            ) {
                if (isInTapRegion) return notify(Gesture.TWO_FINGER_TAP)
            } else if (firstFingerDistanceY < 0 && secondFingerDistanceY < 0) {
                return notify(Gesture.TWO_FINGER_SWIPE_UP)
            } else if (firstFingerDistanceY > 0 && secondFingerDistanceY > 0) {
                return notify(Gesture.TWO_FINGER_SWIPE_DOWN)
            }
        } else {
            if (abs(firstFingerDistanceX) < SWIPE_DISTANCE_THRESHOLD_PX ||
                abs(firstFingerVelocityX) < SWIPE_VELOCITY_THRESHOLD_PX
            ) {
                if (isInTapRegion) return notify(Gesture.TWO_FINGER_TAP)
            } else if (firstFingerDistanceX < 0 && secondFingerDistanceX < 0) {
                return notify(Gesture.TWO_FINGER_SWIPE_FORWARD)
            } else if (firstFingerDistanceX > 0 && secondFingerDistanceX > 0) {
                return notify(Gesture.TWO_FINGER_SWIPE_BACKWARD)
            }
        }
        return false
    }

    private fun notify(gesture: Gesture): Boolean {
        recognized = gesture
        return onGestureListener.onGesture(gesture)
    }

    private fun describe(gesture: Gesture?, twoFingers: Boolean, handled: Boolean, up: MotionEvent): String {
        val head = if (gesture != null) "gesto ${gesture.name}" else "descartado"
        return "$head dedos=${if (twoFingers) 2 else 1} dx=${firstFingerDistanceX.toInt()} dy=${firstFingerDistanceY.toInt()}" +
            " vx=${firstFingerVelocityX.toInt()} vy=${firstFingerVelocityY.toInt()} ms=${up.eventTime - up.downTime}" +
            " tap=${if (isInTapRegion) "si" else "no"}" + if (gesture != null && !handled) " sin_accion" else ""
    }

    private fun onTouchEnded() {
        isTwoFingerGesture = false
        velocityTracker?.recycle()
        velocityTracker = null
        isActionDownPerformed = false
        isTapAndHoldPerformed = false
        onGestureListener.onTouchEnded()
    }

    companion object {
        private const val VELOCITY_UNIT = 1000
        private const val FIRST_FINGER_POINTER_INDEX = 0
        private const val SECOND_FINGER_POINTER_INDEX = 1
        private val TAP_AND_HOLD_THRESHOLD_MS = ViewConfiguration.getLongPressTimeout().toLong()
        private val TAN_ANGLE_DEGREES = tan(Math.toRadians(60.0))
        internal const val SWIPE_DISTANCE_THRESHOLD_PX = 100
        internal const val SWIPE_VELOCITY_THRESHOLD_PX = 100
    }
}
