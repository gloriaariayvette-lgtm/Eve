package com.vintos.eve.annotate

import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.tan

/**
 * Head pose in OpenXR convention. Under 6DoF (RayNeo spatial SDK PoseSample) position is real and
 * sessionId names the tracking session. Under 3DoF (Android rotation vector, converted by the app)
 * position stays at the origin and sessionId is null.
 */
data class HeadPose(
    val position: Vec3,
    val qx: Float, val qy: Float, val qz: Float, val qw: Float,
    val sessionId: String? = null,
    /** Seconds on the same clock as camera frame times, so a camera point can find its pose. */
    val atS: Double = 0.0,
) {
    val sixDof: Boolean get() = sessionId != null

    /** Unit vector the head looks along (-Z rotated by the orientation). */
    fun forward(): Vec3 = rotate(Vec3(0f, 0f, -1f))

    fun rotate(v: Vec3): Vec3 {
        // v' = q v q*, written out.
        val tx = 2f * (qy * v.z - qz * v.y)
        val ty = 2f * (qz * v.x - qx * v.z)
        val tz = 2f * (qx * v.y - qy * v.x)
        return Vec3(
            v.x + qw * tx + (qy * tz - qz * ty),
            v.y + qw * ty + (qz * tx - qx * tz),
            v.z + qw * tz + (qx * ty - qy * tx),
        )
    }

    companion object {
        /** A pose looking along yaw/pitch (radians, yaw 0 = -Z, positive = left), for 3DoF and tests. */
        fun looking(yawRad: Float, pitchRad: Float, position: Vec3 = Vec3(0f, 0f, 0f), sessionId: String? = null, atS: Double = 0.0): HeadPose {
            // q = yaw about +Y, then pitch about +X.
            val cy = cos(yawRad / 2); val sy = sin(yawRad / 2)
            val cp = cos(pitchRad / 2); val sp = sin(pitchRad / 2)
            return HeadPose(position, qx = cy * sp, qy = sy * cp, qz = -sy * sp, qw = cy * cp, sessionId = sessionId, atS = atS)
        }
    }
}

/** Direction for yaw/pitch, in the same convention as [Anchor.Direction]. */
fun directionVector(yawRad: Float, pitchRad: Float): Vec3 =
    Vec3(-sin(yawRad) * cos(pitchRad), sin(pitchRad), -cos(yawRad) * cos(pitchRad))

fun yawPitchOf(v: Vec3): Pair<Float, Float> {
    val len = v.length()
    return atan2(-v.x, -v.z) to asin((v.y / len).coerceIn(-1f, 1f))
}

/**
 * The display's field of view. The X3 Pro is quoted at about 30° diagonal; the split into width
 * and height on this pair is not measured, so the app passes its own numbers.
 */
data class DisplayFov(val horizontalDeg: Float, val verticalDeg: Float)

/** One eye's matrices, column-major like android.opengl.Matrix and the spatial SDK's EyeFrame. */
class EyeView(val view: FloatArray, val projection: FloatArray) {
    /** 1 / tan(half vertical fov), read from the projection matrix. */
    val focalY: Float get() = projection[5]
}

/** Normalised display position: x 0..1 left to right, y 0..1 top to bottom. */
data class ScreenPoint(val x: Float, val y: Float) {
    val onScreen: Boolean get() = x in 0f..1f && y in 0f..1f
}

object Projection {
    /** Both eyes the same, at optical infinity, as the 2D HUD is drawn today (3DoF path). */
    fun eyeFor(pose: HeadPose, fov: DisplayFov, near: Float = 0.05f, far: Float = 100f): EyeView =
        EyeView(viewMatrix(pose), perspective(fov, near, far))

    fun viewMatrix(pose: HeadPose): FloatArray {
        // Inverse of (translate * rotate) = R^T * T^-1. Columns of R are the rotated basis vectors.
        val r0 = pose.rotate(Vec3(1f, 0f, 0f)); val r1 = pose.rotate(Vec3(0f, 1f, 0f)); val r2 = pose.rotate(Vec3(0f, 0f, 1f))
        val p = pose.position
        val m = FloatArray(16)
        // Row i of R^T is r_i. Column-major: m[col*4 + row].
        m[0] = r0.x; m[4] = r0.y; m[8] = r0.z
        m[1] = r1.x; m[5] = r1.y; m[9] = r1.z
        m[2] = r2.x; m[6] = r2.y; m[10] = r2.z
        m[12] = -(r0.x * p.x + r0.y * p.y + r0.z * p.z)
        m[13] = -(r1.x * p.x + r1.y * p.y + r1.z * p.z)
        m[14] = -(r2.x * p.x + r2.y * p.y + r2.z * p.z)
        m[15] = 1f
        return m
    }

    fun perspective(fov: DisplayFov, near: Float, far: Float): FloatArray {
        val fx = 1f / tan(Math.toRadians(fov.horizontalDeg / 2.0)).toFloat()
        val fy = 1f / tan(Math.toRadians(fov.verticalDeg / 2.0)).toFloat()
        val m = FloatArray(16)
        m[0] = fx; m[5] = fy
        m[10] = (far + near) / (near - far); m[11] = -1f
        m[14] = 2f * far * near / (near - far)
        return m
    }

    /** null when the point is behind the eye. Off-screen points still come back (onScreen false). */
    fun project(world: Vec3, eye: EyeView): ScreenPoint? {
        val v = mul(eye.view, world, 1f)
        val c = mul(eye.projection, Vec3(v[0], v[1], v[2]), v[3])
        if (c[3] <= 1e-6f) return null
        return ScreenPoint((c[0] / c[3] + 1f) / 2f, (1f - c[1] / c[3]) / 2f)
    }

    /** Angular radius to a fraction of display height. */
    fun radiusToScreen(radiusDeg: Float, eye: EyeView): Float =
        tan(Math.toRadians(radiusDeg.toDouble())).toFloat() * eye.focalY / 2f

    /**
     * Where an anchor is in the world right now, or null if it cannot honestly be drawn there.
     * A Direction is relative to where her head is now (no translation lock); a RoomPoint only
     * counts inside its own live session; camera points must be resolved first; Screen is not world.
     */
    fun worldPoint(anchor: Anchor, head: HeadPose): Vec3? = when (anchor) {
        is Anchor.Direction -> head.position + directionVector(anchor.yawRad, anchor.pitchRad) * anchor.distanceM
        is Anchor.RoomPoint -> if (head.sessionId == anchor.sessionId) anchor.position else null
        is Anchor.CameraPoint, is Anchor.Screen -> null
    }

    fun screenPoint(anchor: Anchor, head: HeadPose, eye: EyeView): ScreenPoint? = when (anchor) {
        is Anchor.Screen -> ScreenPoint(anchor.x, anchor.y)
        else -> worldPoint(anchor, head)?.let { project(it, eye) }
    }

    private fun mul(m: FloatArray, v: Vec3, w: Float): FloatArray = floatArrayOf(
        m[0] * v.x + m[4] * v.y + m[8] * v.z + m[12] * w,
        m[1] * v.x + m[5] * v.y + m[9] * v.z + m[13] * w,
        m[2] * v.x + m[6] * v.y + m[10] * v.z + m[14] * w,
        m[3] * v.x + m[7] * v.y + m[11] * v.z + m[15] * w,
    )
}

/**
 * The camera's field of view and how far its centre sits from the display's centre. On the X3 Pro
 * none of this is measured yet: the app must pass numbers and they need one calibration on her glasses.
 */
data class CameraModel(val horizontalDeg: Float, val verticalDeg: Float, val yawOffsetRad: Float = 0f, val pitchOffsetRad: Float = 0f)

/** The last few seconds of head poses, so a camera point can be placed where her head was then. */
class PoseHistory(private val keepS: Double = 10.0) {
    private val poses = ArrayDeque<HeadPose>()

    fun add(p: HeadPose) {
        while (poses.isNotEmpty() && poses.last().atS > p.atS) poses.removeLast() // clock went back: start over
        poses.addLast(p)
        while (poses.isNotEmpty() && p.atS - poses.first().atS > keepS) poses.removeFirst()
    }

    /** Nearest pose to t, if one is within maxGapS. */
    fun at(t: Double, maxGapS: Double = 0.25): HeadPose? =
        poses.minByOrNull { abs(it.atS - t) }?.takeIf { abs(it.atS - t) <= maxGapS }
}

object CameraPoints {
    /**
     * Turn a spot in a camera frame into something drawable: a RoomPoint at an assumed distance
     * under 6DoF, a Direction under 3DoF. null if no pose was recorded near that frame's time.
     */
    fun resolve(p: Anchor.CameraPoint, history: PoseHistory, camera: CameraModel, distanceM: Float = Anchor.DEFAULT_DISTANCE_M): Anchor? {
        val head = history.at(p.frameAtS) ?: return null
        // Ray in camera space: image centre is straight ahead, u right, v down.
        val tx = tan(Math.toRadians(camera.horizontalDeg / 2.0)).toFloat()
        val ty = tan(Math.toRadians(camera.verticalDeg / 2.0)).toFloat()
        val ray = Vec3((p.u - 0.5f) * 2f * tx, -(p.v - 0.5f) * 2f * ty, -1f)
        val inCamera = ray * (1f / ray.length())
        val dir = head.rotate(HeadPose.looking(camera.yawOffsetRad, camera.pitchOffsetRad).rotate(inCamera))
        return if (head.sixDof) Anchor.RoomPoint(head.position + dir * distanceM, head.sessionId!!, DepthSource.ASSUMED_DISTANCE)
        else yawPitchOf(dir).let { (y, pt) -> Anchor.Direction(y, pt, distanceM) }
    }
}
