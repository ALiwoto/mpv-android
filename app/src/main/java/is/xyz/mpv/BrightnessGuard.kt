// mpv-android-changes::file
package `is`.xyz.mpv

import android.content.Context
import android.preference.PreferenceManager
import java.io.File

internal object BrightnessGuard {
    fun isEnabled(context: Context): Boolean {
        return PreferenceManager.getDefaultSharedPreferences(context)
            .getBoolean("brightness_guard", true)
    }

    fun install(context: Context) {
        val shader = File(context.filesDir, "brightness-guard.glsl")
        context.assets.open("brightness-guard.glsl").use { input ->
            shader.outputStream().use { output -> input.copyTo(output) }
        }
        if (isEnabled(context)) {
            MPVLib.command(arrayOf("change-list", "glsl-shaders", "append", shader.path))
        }
    }

    fun setEnabled(context: Context, enabled: Boolean) {
        applyToPlayer(context, enabled)
        PreferenceManager.getDefaultSharedPreferences(context).edit()
            .putBoolean("brightness_guard", enabled).apply()
    }

    // The capture dialog shields the video while this temporary change is active.
    // Keep GPU capture: MediaCodec surface frames cannot be downloaded by screenshot-sw.
    fun captureOriginal(context: Context, capture: () -> Int): Int {
        if (!isEnabled(context)) {
            return capture()
        }
        applyToPlayer(context, false)
        return try {
            capture()
        } finally {
            applyToPlayer(context, true)
        }
    }

    private fun applyToPlayer(context: Context, enabled: Boolean) {
        val shader = File(context.filesDir, "brightness-guard.glsl")
        val operation = if (enabled) "append" else "remove"
        val status = MPVLib.commandWithResult(arrayOf("change-list", "glsl-shaders", operation, shader.path))
        check(status >= 0) { "Could not change brightness protection (mpv $status)." }
    }
}
