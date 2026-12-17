package dev.yglasses.capture

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat

/**
 * Permisos que necesita `:capture`. Este módulo **no** los pide: lo hace la UI (`:app`), p. ej.
 * `ActivityCompat.requestPermissions(activity, CapturePermissions.required, code)` antes de
 * llamar a `CameraFrameSource.open()` o de coleccionar `MicAudioSource.record()`.
 * Si faltan, esas llamadas lanzan [SecurityException] con un mensaje que dice cuál falta.
 */
object CapturePermissions {
    val required: Array<String> = arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)

    /** true si están concedidos todos los de [required]. */
    fun granted(context: Context): Boolean = missing(context).isEmpty()

    /** Los permisos de [required] que aún no están concedidos. */
    fun missing(context: Context): List<String> = required.filterNot { isGranted(context, it) }

    internal fun isGranted(context: Context, permission: String): Boolean =
        ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

    internal fun requireGranted(context: Context, permission: String, user: String) {
        if (!isGranted(context, permission)) {
            throw SecurityException(
                "$user necesita el permiso $permission y no está concedido. " +
                    "Pídelo desde la UI con CapturePermissions.required antes de usarlo.",
            )
        }
    }
}
