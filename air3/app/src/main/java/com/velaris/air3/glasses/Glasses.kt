package com.velaris.air3.glasses

import android.content.Context
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.MotionEvent
import kotlin.math.abs

/**
 * Which pair of glasses the app is running on, and the few things that differ.
 *
 * INMO Air3   — Android 14, volume keys on the arm, each eye already shows the whole app.
 * RayNeo X    — X3 Pro / X2, Android 12. Per RayNeo's developer docs:
 *               - Android gives one logical screen and "a vanilla phone UI will tear in half":
 *                 the left half goes to the left eye, the right half to the right eye.
 *                 So the HUD has to be drawn twice, side by side (binocular mirror).
 *               - The temple touchpad arrives as 1-D MotionEvents (X moves, Y fixed).
 *               - Long press is reserved by the system (AI assistant / control centre).
 *               - The mic mode must be reset with "audio_source_record=off" when recording ends.
 */
enum class GlassesProfile(val label: String) {
    INMO_AIR3("INMO Air3"),
    RAYNEO_X("RayNeo X");

    /** RayNeo needs the HUD drawn once per eye; INMO mirrors in the display pipeline. */
    val needsBinocularMirror: Boolean get() = this == RAYNEO_X

    companion object {
        /**
         * Resolve the setting ("auto" | "inmo" | "rayneo") to a profile.
         * Auto-detection reads Build.MANUFACTURER / BRAND / MODEL. The exact strings a RayNeo
         * reports are unconfirmed (RayNeo's SDK package is com.ffalcon.*, TCL is the parent),
         * so if detection misses on your pair, set the profile explicitly.
         */
        fun resolve(setting: String): GlassesProfile = when (setting.lowercase()) {
            "rayneo" -> RAYNEO_X
            "inmo" -> INMO_AIR3
            else -> detect()
        }

        fun detect(): GlassesProfile {
            val id = "${Build.MANUFACTURER} ${Build.BRAND} ${Build.MODEL} ${Build.PRODUCT}".lowercase()
            return if (listOf("rayneo", "ffalcon", "falcon", "tcl").any { it in id }) RAYNEO_X else INMO_AIR3
        }
    }
}

/** Whether to draw the HUD twice, side by side: "auto" follows the profile, "on" / "off" force it. */
fun resolveMirror(setting: String, profile: GlassesProfile): Boolean = when (setting.lowercase()) {
    "on" -> true
    "off" -> false
    else -> profile.needsBinocularMirror
}

/**
 * Give the RayNeo microphone back. RayNeo's docs: "reset the mode to off when finishing
 * recording" / "remember to release the microphone when the APK exits".
 * Harmless no-op on other devices (unknown parameters are ignored by the audio HAL).
 */
fun releaseRayNeoMic(context: Context, profile: GlassesProfile) {
    if (profile != GlassesProfile.RAYNEO_X) return
    try {
        (context.getSystemService(Context.AUDIO_SERVICE) as AudioManager)
            .setParameters("audio_source_record=off")
    } catch (e: Exception) {
        Log.w("Glasses", "could not reset RayNeo mic mode: ${e.message}")
    }
}

/**
 * Temple touchpad gestures without the vendor SDK.
 *
 * Works on any glasses whose touchpad reaches the app as ordinary MotionEvents, which is how
 * RayNeo documents its temple pads (1-D: only X changes). Taps are counted inside a short
 * window so single / double / triple tap can be told apart; a horizontal travel past the
 * threshold is a swipe. Long press is deliberately not used: RayNeo reserves it.
 */
class TempleGestures(
    private val onTap: (count: Int) -> Unit,
    private val onSwipe: (forward: Boolean) -> Unit,
) {
    companion object {
        private const val TAP_MAX_MS = 300L          // RayNeo community samples use < 300 ms
        private const val MULTI_TAP_WINDOW_MS = 350L
        private const val SWIPE_MIN_PX = 60f
        private const val TAP_SLOP_PX = 20f
    }

    private val handler = Handler(Looper.getMainLooper())
    private var downX = 0f
    private var downAt = 0L
    private var taps = 0
    private val flushTaps = Runnable {
        val n = taps
        taps = 0
        if (n > 0) onTap(n)
    }

    /** Feed every MotionEvent. Returns true when the event completed a gesture. */
    fun onTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = ev.x
                downAt = ev.eventTime
            }
            MotionEvent.ACTION_UP -> {
                val dx = ev.x - downX
                val held = ev.eventTime - downAt
                if (abs(dx) >= SWIPE_MIN_PX) {
                    handler.removeCallbacks(flushTaps)
                    taps = 0
                    onSwipe(dx > 0)
                    return true
                }
                if (held <= TAP_MAX_MS && abs(dx) <= TAP_SLOP_PX) {
                    taps += 1
                    handler.removeCallbacks(flushTaps)
                    handler.postDelayed(flushTaps, MULTI_TAP_WINDOW_MS)
                    return true
                }
            }
            MotionEvent.ACTION_CANCEL -> {
                // A cancelled touch is neither a tap nor a swipe.
            }
        }
        return false
    }

    fun cancel() {
        handler.removeCallbacks(flushTaps)
        taps = 0
    }
}
