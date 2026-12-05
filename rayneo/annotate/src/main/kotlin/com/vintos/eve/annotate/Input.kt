package com.vintos.eve.annotate

import kotlin.math.acos

/**
 * Eve's side. The X3 Pro has no working hand tracking (the runtime advertises XR_EXT_hand_tracking
 * but calling it crashes, per the spatial SDK's own notes), so today her pointer is where her head
 * looks. Whatever triggers a placement (a future hand tracker, the touchpad, voice) only has to
 * call these; the commands are the same ones Vintos sends.
 */
object EvePointer {
    /** Where she is looking, as the most honest anchor the current tracking allows. */
    fun gazeAnchor(head: HeadPose, distanceM: Float = Anchor.DEFAULT_DISTANCE_M): Anchor {
        val f = head.forward()
        return if (head.sixDof) Anchor.RoomPoint(head.position + f * distanceM, head.sessionId!!, DepthSource.ASSUMED_DISTANCE)
        else yawPitchOf(f).let { (y, p) -> Anchor.Direction(y, p, distanceM) }
    }

    /**
     * Where her gaze meets the floor, for path waypoints, the same way TurnaroundRenderer places
     * his figure: floor = head height minus eye height. null when she is not looking down enough.
     */
    fun floorAnchor(head: HeadPose, eyeHeightM: Float): Anchor? {
        if (!head.sixDof) return null
        val f = head.forward()
        if (f.y > -0.10f) return null
        val t = -eyeHeightM / f.y
        return Anchor.RoomPoint(head.position + f * t, head.sessionId!!, DepthSource.FLOOR_PLANE)
    }

    /** The annotation nearest the centre of her view, within maxAngleDeg; for select / move / remove. */
    fun aimedAt(state: SceneState, head: HeadPose, maxAngleDeg: Float = 6f): SceneAnnotation? {
        val f = head.forward()
        return state.items.values.mapNotNull { a ->
            val p = a.anchor?.let { Projection.worldPoint(it, head) } ?: return@mapNotNull null
            if (a.tracking == Tracking.UNANCHORED) return@mapNotNull null
            val d = p - head.position
            val len = d.length().takeIf { it > 1e-4f } ?: return@mapNotNull null
            val cos = ((d.x * f.x + d.y * f.y + d.z * f.z) / len).coerceIn(-1f, 1f)
            val deg = Math.toDegrees(acos(cos).toDouble()).toFloat()
            if (deg <= maxAngleDeg) a to deg else null
        }.minByOrNull { it.second }?.first
    }
}

/** Short text of what is in the scene, for his turn framing, so he can refer to ids when she asks. */
object SceneDigest {
    fun describe(state: SceneState, head: HeadPose?, eye: EyeView?, nowMs: Long, max: Int = 8): String {
        val live = state.items.values.filter { !AnnotationReducer.expired(it, nowMs) }.sortedByDescending { it.updatedAtMs }.take(max)
        if (live.isEmpty()) return "Annotations: none."
        return "Annotations:\n" + live.joinToString("\n") { a ->
            val anchor = a.anchor
            val where = when {
                a.tracking == Tracking.UNANCHORED || anchor == null -> "not placed"
                head != null && eye != null -> Projection.screenPoint(anchor, head, eye)?.let { p ->
                    if (p.onScreen) "in view at %.2f,%.2f".format(p.x, p.y) else "out of view"
                } ?: "behind her"
                else -> "placed"
            }
            val text = AnnotationLayout.labelText(a, nowMs)?.let { " \"$it\"" } ?: ""
            "- ${a.id} ${kindName(a.kind)} by ${a.createdBy.name.lowercase()}$text, $where"
        }
    }

    fun kindName(k: AnnotationKind) = when (k) {
        AnnotationKind.Point -> "point"; is AnnotationKind.Circle -> "circle"; is AnnotationKind.Arrow -> "arrow"
        is AnnotationKind.Marker -> "marker"; is AnnotationKind.Path -> "path"
    }
}
