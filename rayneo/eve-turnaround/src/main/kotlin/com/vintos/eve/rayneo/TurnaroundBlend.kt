package com.vintos.eve.rayneo

import kotlin.math.abs

/**
 * One cut-out still of him from the 24-angle turnaround.
 *
 * angle: where the camera stood when the still was made, in degrees clockwise seen from above,
 * 0 = facing him, 90 = his right side, 180 = his back (the turnaround README convention).
 * The pixel fields say where his head and feet are, so every still is scaled to the same
 * 1.8 m height and stood on the same floor point before two of them are blended.
 */
data class TurnView(
    val file: String,
    val angle: Float,
    val frameWidth: Int,
    val frameHeight: Int,
    val headTop: Int,
    val footBottom: Int,
    val footCenterX: Float,
) {
    private val metresPerPixel = HEIGHT_M / (footBottom - headTop)
    val width = frameWidth * metresPerPixel
    val height = frameHeight * metresPerPixel
    /** Quad centre relative to the floor point under his feet, in metres. */
    val centerX = (frameWidth * .5f - footCenterX) * metresPerPixel
    val centerY = (footBottom - frameHeight * .5f) * metresPerPixel

    companion object { const val HEIGHT_M = 1.8f }
}

/** The two stills to show and how much of the second one: weightB 0 = only a, 1 = only b. */
data class Blend(val a: Int, val b: Int, val weightB: Float)

object TurnaroundBlend {
    /**
     * Share of each gap between two stills where both are shown. 0.3 means the nearest still is
     * shown alone for the 35% of the gap next to it and the two cross-fade across the middle 30%,
     * so he is a clean single image most of the time and never pops from one still to the next.
     */
    const val FADE_SHARE = .3f

    /** App bearing (viewer around the anchor, + = toward his left) to turnaround angle. */
    fun angleFromBearing(bearing: Float): Float = norm(-bearing)

    fun norm(deg: Float): Float = ((deg % 360f) + 360f) % 360f

    /** views must be sorted by angle and cover the circle (any gaps are bridged by the fade). */
    fun pick(views: List<TurnView>, bearing: Float): Blend {
        require(views.size >= 2)
        val th = angleFromBearing(bearing)
        var a = views.lastIndex
        for (i in views.indices) if (views[i].angle <= th) a = i
        val b = (a + 1) % views.size
        val span = norm(views[b].angle - views[a].angle).let { if (it == 0f) 360f else it }
        val t = (norm(th - views[a].angle) / span).coerceIn(0f, 1f)
        val edge = (1f - FADE_SHARE) / 2f
        return Blend(a, b, smoothstep(edge, 1f - edge, t))
    }

    fun smoothstep(e0: Float, e1: Float, x: Float): Float {
        val t = ((x - e0) / (e1 - e0)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    fun angularGap(a: Float, b: Float): Float = abs(((a - b + 540f) % 360f) - 180f)
}
