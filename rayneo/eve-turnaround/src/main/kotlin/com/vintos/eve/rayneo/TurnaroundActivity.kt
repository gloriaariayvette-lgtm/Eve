package com.vintos.eve.rayneo

import android.app.Activity
import android.os.Bundle
import android.util.Log
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.WindowManager
import io.github.alexskuznetsov.xrspatial.PoseListener
import io.github.alexskuznetsov.xrspatial.PoseSample
import io.github.alexskuznetsov.xrspatial.SampleQuality
import io.github.alexskuznetsov.xrspatial.SpatialError
import io.github.alexskuznetsov.xrspatial.TrackingState
import io.github.alexskuznetsov.xrspatial.XrSpatialSession

/** Look at the floor and tap: he stands there, and you can walk all the way round him. */
class TurnaroundActivity : Activity() {
    private lateinit var session: XrSpatialSession
    private lateinit var renderer: TurnaroundRenderer
    private var resumed = false
    private var ready = false
    private var running = false
    private var downX = 0f
    private var eyeHeight = 1.60f

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val view = SurfaceView(this)
        val manifest = assets.open("turnaround/turnaround.json").bufferedReader().use { it.readText() }
        session = XrSpatialSession(this, view, XrSpatialSession.Config(appName = "Eve Turnaround"))
        renderer = TurnaroundRenderer(assets, TurnaroundManifest.parse(manifest)) { session.setHud(top = it) }
        view.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) { ready = true; startIfReady() }
            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit
            override fun surfaceDestroyed(holder: SurfaceHolder) { ready = false; session.stop() }
        })
        view.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> downX = event.x
                MotionEvent.ACTION_UP -> {
                    val dx = event.x - downX
                    if (kotlin.math.abs(dx) > 20f) {
                        eyeHeight = (eyeHeight + if (dx > 0) .05f else -.05f).coerceIn(.9f, 2.1f)
                        session.setHud(top = "EYE HEIGHT ${(eyeHeight * 100).toInt()} CM")
                    } else {
                        renderer.place(eyeHeight)
                    }
                }
            }
            true
        }
        setContentView(view)
    }

    override fun onResume() { super.onResume(); resumed = true; startIfReady() }
    override fun onPause() { resumed = false; session.stop(); super.onPause() }
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!::session.isInitialized) return
        session.onWindowFocusChanged(hasFocus)
        startIfReady()
    }

    private fun startIfReady() {
        if (running || !resumed || !ready || !hasWindowFocus()) return
        running = true
        session.setHud(top = "LOOK AT FLOOR AND TAP", bottom = "SWIPE TO ADJUST EYE HEIGHT")
        session.start(renderer, listener).onFailure {
            running = false
            Log.e("EveTurnaround", "Could not start RayNeo tracking", it)
        }
    }

    private val listener = object : PoseListener {
        override fun onSample(sample: PoseSample, quality: SampleQuality) = Unit
        override fun onStateChanged(state: TrackingState) { Log.i("EveTurnaround", "Tracking: $state") }
        override fun onError(error: SpatialError) {
            Log.e("EveTurnaround", error.message ?: "RayNeo OpenXR session error")
        }
        override fun onStopped(reason: String) { runOnUiThread { running = false } }
    }
}
