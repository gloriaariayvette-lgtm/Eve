package com.vintos.eve.annotate

/**
 * The shared spatial annotation layer: one set of scene objects that Eve and Vintos both create
 * and change, through the same commands and the same rules. There is no separate "AI overlay";
 * an annotation records who made it and who touched it last, and that is all that differs.
 *
 * Coordinates follow OpenXR, as the RayNeo spatial SDK and TurnaroundRenderer do: metres,
 * Y up, -Z forward, right-handed.
 */
enum class Actor { EVE, VINTOS, SYSTEM }

data class Vec3(val x: Float, val y: Float, val z: Float) {
    operator fun plus(o: Vec3) = Vec3(x + o.x, y + o.y, z + o.z)
    operator fun minus(o: Vec3) = Vec3(x - o.x, y - o.y, z - o.z)
    operator fun times(s: Float) = Vec3(x * s, y * s, z * s)
    fun length(): Float = kotlin.math.sqrt(x * x + y * y + z * z)
}

/** Where a room point's distance came from. The X3 Pro has no depth sensor, so never "measured". */
enum class DepthSource { FLOOR_PLANE, ASSUMED_DISTANCE }

/**
 * Where an annotation sits. Each kind says honestly what it can hold still.
 */
sealed interface Anchor {
    /**
     * A direction in the room (3DoF). Holds still while she turns her head; cannot hold a room
     * position while she walks, and yaw can drift slowly. yaw 0 looks along -Z, positive turns left.
     */
    data class Direction(val yawRad: Float, val pitchRad: Float, val distanceM: Float = DEFAULT_DISTANCE_M) : Anchor

    /** A point in the room (6DoF), only valid inside the tracking session that made it. */
    data class RoomPoint(val position: Vec3, val sessionId: String, val depth: DepthSource) : Anchor

    /**
     * A spot in one of the camera frames sent to his eyes (u, v in 0..1, frameAtS = that frame's
     * session time). Not drawable as is: the glasses turn it into a Direction or RoomPoint using
     * the head pose recorded when that frame was taken.
     */
    data class CameraPoint(val frameAtS: Double, val u: Float, val v: Float) : Anchor

    /** Pinned to the display (0..1, y down). Explicitly not in the world. */
    data class Screen(val x: Float, val y: Float) : Anchor

    companion object { const val DEFAULT_DISTANCE_M = 1.8f }
}

enum class MarkerStatus { INFO, OK, WARN, ALERT }

/** The primitives. Labels and notes live on [SceneAnnotation], so anyone can attach info to anything. */
sealed interface AnnotationKind {
    data object Point : AnnotationKind
    /** Angular radius, so a circle reads the same size whatever distance was assumed. */
    data class Circle(val radiusDeg: Float = 4f) : AnnotationKind
    /** Tip at the annotation's anchor; tail at [from], or a short default tail above the tip. */
    data class Arrow(val from: Anchor? = null) : AnnotationKind
    /** Status or time marker; a countdown is a Marker with a [Lifetime.TimerBound]. */
    data class Marker(val status: MarkerStatus = MarkerStatus.INFO) : AnnotationKind
    data class Path(val waypoints: List<Anchor>, val directional: Boolean = true) : AnnotationKind
}

/** Nothing persists unless it says so. */
sealed interface Lifetime {
    /** Gone after ttlMs. The default for a quick point, circle or arrow. */
    data class Ephemeral(val ttlMs: Long = DEFAULT_EPHEMERAL_MS) : Lifetime
    /** Until someone removes it or the session ends. Never written anywhere. */
    data object UntilDismissed : Lifetime
    /** A countdown; stays lingerMs after it reaches zero, then goes. */
    data class TimerBound(val endsAtMs: Long, val lingerMs: Long = 30_000L) : Lifetime
    /**
     * Kept across sessions, by explicit choice only. Only what it says and who made it survive:
     * the X3 Pro has no persistent spatial anchors, so it comes back unplaced until re-placed.
     */
    data class Persistent(val key: String) : Lifetime

    companion object { const val DEFAULT_EPHEMERAL_MS = 15_000L }
}

enum class Tracking {
    /** Room point in the current 6DoF session. */
    LOCKED_6DOF,
    /** Direction only (3DoF), or a room point shown without translation lock. */
    ORIENTATION_3DOF,
    /** Explicitly head-locked. */
    SCREEN,
    /** Kept, but not drawn in the world: its anchor is from an old session, unresolved, or missing. */
    UNANCHORED,
}

data class SceneAnnotation(
    val id: String,
    val kind: AnnotationKind,
    /** null = not placed (e.g. a persistent annotation restored after a restart). */
    val anchor: Anchor?,
    val lifetime: Lifetime,
    val createdBy: Actor,
    val lastEditedBy: Actor,
    val createdAtMs: Long,
    val updatedAtMs: Long,
    val label: String? = null,
    val note: String? = null,
    val scale: Float = 1f,
    /** #rrggbb; null = the author's default colour. Never #000000, which is invisible on the glasses. */
    val colorHex: String? = null,
    /** Which real thing it is on, when perception knows (e.g. "mug-1"). Lets a re-sighting move it. */
    val objectId: String? = null,
    val tracking: Tracking = trackingFor(anchor, null),
    val revision: Long = 1L,
)

/** The tracking state an anchor earns given the live 6DoF session (null = no 6DoF). */
fun trackingFor(anchor: Anchor?, liveSessionId: String?): Tracking = when (anchor) {
    null -> Tracking.UNANCHORED
    is Anchor.Direction -> Tracking.ORIENTATION_3DOF
    is Anchor.Screen -> Tracking.SCREEN
    is Anchor.CameraPoint -> Tracking.UNANCHORED
    is Anchor.RoomPoint -> when (liveSessionId) {
        null -> Tracking.LOCKED_6DOF // created before any session is known; checked when drawn
        anchor.sessionId -> Tracking.LOCKED_6DOF
        else -> Tracking.UNANCHORED
    }
}
