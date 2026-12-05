package com.vintos.eve.annotate

/**
 * What to draw for one eye, in normalised display coordinates. The app's renderer (a Compose
 * Canvas in air3, or GL in eve-turnaround) only strokes these; all placement decisions are here,
 * so Eve's and Vintos's annotations are drawn by exactly the same code.
 *
 * Draw order, back to front: his figure (its own renderer, untouched by this layer), then these
 * shapes, then the head-locked HUD (status, telemetry, his words) on top.
 */
sealed interface Shape {
    val id: String
    val colorHex: String
    /** 1 = full; lower where it crosses the caption area so his words stay readable. */
    val alpha: Float
    /** Drawn dashed when it is only a direction (no room lock), so she can tell. */
    val dashed: Boolean

    data class Ring(override val id: String, val center: ScreenPoint, val radius: Float, override val colorHex: String, override val alpha: Float, override val dashed: Boolean) : Shape
    data class Dot(override val id: String, val at: ScreenPoint, override val colorHex: String, override val alpha: Float, override val dashed: Boolean) : Shape
    data class Line(override val id: String, val points: List<ScreenPoint>, val arrowHead: Boolean, override val colorHex: String, override val alpha: Float, override val dashed: Boolean) : Shape
    data class Badge(override val id: String, val at: ScreenPoint, val status: MarkerStatus, override val colorHex: String, override val alpha: Float, override val dashed: Boolean) : Shape
    data class Label(override val id: String, val at: ScreenPoint, val text: String, override val colorHex: String, override val alpha: Float, override val dashed: Boolean) : Shape
}

/** A screen rectangle in normalised coordinates. */
data class Box(val left: Float, val top: Float, val right: Float, val bottom: Float) {
    fun contains(p: ScreenPoint) = p.x in left..right && p.y in top..bottom
}

data class LayoutStyle(
    val eveColor: String = "#7fe7ff",
    /** The app passes his current emotional colour here, as the HUD orb uses. */
    val vintosColor: String = "#ffd27f",
    /** Where his words are drawn, so annotations dim under them. null = no dimming. */
    val captionBox: Box? = null,
    val dimUnderCaptions: Float = 0.35f,
    /** Length of the default arrow tail, as a fraction of display height. */
    val arrowTail: Float = 0.12f,
)

object AnnotationLayout {
    fun shapes(state: SceneState, head: HeadPose, eye: EyeView, nowMs: Long, style: LayoutStyle = LayoutStyle()): List<Shape> {
        val out = ArrayList<Shape>()
        for (a in state.items.values.sortedBy { it.createdAtMs }) {
            if (AnnotationReducer.expired(a, nowMs)) continue
            val anchor = a.anchor ?: continue
            if (a.tracking == Tracking.UNANCHORED) continue
            val at = Projection.screenPoint(anchor, head, eye) ?: continue
            val color = a.colorHex ?: if (a.createdBy == Actor.VINTOS) style.vintosColor else style.eveColor
            val dashed = anchor is Anchor.Direction
            fun alphaAt(p: ScreenPoint) = if (style.captionBox?.contains(p) == true) style.dimUnderCaptions else 1f
            val kind = a.kind
            val labelAnchor: ScreenPoint
            when (kind) {
                AnnotationKind.Point -> {
                    if (!at.onScreen) continue
                    out += Shape.Dot(a.id, at, color, alphaAt(at), dashed); labelAnchor = at
                }
                is AnnotationKind.Circle -> {
                    if (!at.onScreen) continue
                    val r = Projection.radiusToScreen(kind.radiusDeg * a.scale, eye)
                    out += Shape.Ring(a.id, at, r, color, alphaAt(at), dashed)
                    labelAnchor = ScreenPoint(at.x, at.y - r)
                }
                is AnnotationKind.Arrow -> {
                    if (!at.onScreen) continue
                    val tail = kind.from?.let { Projection.screenPoint(it, head, eye) }
                        ?: ScreenPoint(at.x, at.y - style.arrowTail * a.scale)
                    out += Shape.Line(a.id, listOf(tail, at), arrowHead = true, color, alphaAt(at), dashed)
                    labelAnchor = tail
                }
                is AnnotationKind.Marker -> {
                    if (!at.onScreen) continue
                    out += Shape.Badge(a.id, at, kind.status, color, alphaAt(at), dashed); labelAnchor = at
                }
                is AnnotationKind.Path -> {
                    val pts = kind.waypoints.mapNotNull { Projection.screenPoint(it, head, eye) }
                    if (pts.size < 2 || pts.none { it.onScreen }) continue
                    out += Shape.Line(a.id, pts, arrowHead = kind.directional, color, alphaAt(pts.last()), kind.waypoints.any { it is Anchor.Direction })
                    labelAnchor = pts.first()
                }
            }
            labelText(a, nowMs)?.let { out += Shape.Label(a.id, labelAnchor, it, color, alphaAt(labelAnchor), false) }
        }
        return out
    }

    fun labelText(a: SceneAnnotation, nowMs: Long): String? {
        val parts = listOfNotNull(a.label, a.note, (a.lifetime as? Lifetime.TimerBound)?.let { countdown(it.endsAtMs - nowMs) })
        return parts.joinToString(" · ").ifBlank { null }
    }

    fun countdown(leftMs: Long): String {
        if (leftMs <= 0) return "done"
        val s = (leftMs + 999) / 1000
        return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%d:%02d".format(s / 60, s % 60)
    }
}
