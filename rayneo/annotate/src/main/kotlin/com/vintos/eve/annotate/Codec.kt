package com.vintos.eve.annotate

import org.json.JSONArray
import org.json.JSONObject

/**
 * The wire form of the commands, the same both ways. From the house it rides the existing
 * /ws/events socket as {"event_type": "annotation.command", "data": {...}}, which air3 already
 * parses into VelarisEvent(type, data). Uses org.json, which Android already has.
 *
 * Tick and SessionChanged are local to the glasses and never sent.
 */
object AnnotationCodec {
    const val EVENT_TYPE = "annotation.command"

    fun envelope(cmd: AnnotationCommand): JSONObject = JSONObject().put("event_type", EVENT_TYPE).put("data", encode(cmd))

    fun encode(cmd: AnnotationCommand): JSONObject {
        val o = JSONObject().put("at_ms", cmd.atMs)
        when (cmd) {
            is AnnotationCommand.Create -> {
                o.put("op", "create").put("id", cmd.id).put("actor", actor(cmd.actor))
                    .put("kind", kind(cmd.kind)).put("lifetime", lifetime(cmd.lifetime)).put("scale", cmd.scale.toDouble())
                cmd.anchor?.let { o.put("anchor", anchor(it)) }
                cmd.label?.let { o.put("label", it) }; cmd.note?.let { o.put("note", it) }
                cmd.colorHex?.let { o.put("color", it) }; cmd.objectId?.let { o.put("object_id", it) }
            }
            is AnnotationCommand.Patch -> {
                o.put("op", "patch").put("id", cmd.id).put("actor", actor(cmd.actor))
                cmd.label?.let { o.put("label", it) }; cmd.note?.let { o.put("note", it) }
                cmd.status?.let { o.put("status", it.name.lowercase()) }; cmd.colorHex?.let { o.put("color", it) }
                cmd.timerEndsAtMs?.let { o.put("timer_ends_at_ms", it) }; cmd.expectedRevision?.let { o.put("expected_revision", it) }
            }
            is AnnotationCommand.Move -> o.put("op", "move").put("id", cmd.id).put("actor", actor(cmd.actor)).put("anchor", anchor(cmd.anchor))
            is AnnotationCommand.Resize -> o.put("op", "resize").put("id", cmd.id).put("actor", actor(cmd.actor)).put("scale", cmd.scale.toDouble())
            is AnnotationCommand.Reanchor -> {
                o.put("op", "reanchor").put("id", cmd.id).put("anchor", anchor(cmd.anchor))
                cmd.objectId?.let { o.put("object_id", it) }
            }
            is AnnotationCommand.Remove -> o.put("op", "remove").put("id", cmd.id).put("actor", actor(cmd.actor))
            is AnnotationCommand.Clear -> o.put("op", "clear").put("actor", actor(cmd.actor)).put("scope", cmd.scope.name.lowercase())
            is AnnotationCommand.SessionChanged, is AnnotationCommand.Tick -> throw IllegalArgumentException("local command, not sent")
        }
        return o
    }

    /** The command in an event, or null if this event is not one or is malformed (never thrown). */
    fun decodeEvent(eventType: String, data: JSONObject?): AnnotationCommand? =
        if (eventType != EVENT_TYPE || data == null) null else decodeOrNull(data)

    fun decodeOrNull(o: JSONObject): AnnotationCommand? = try { decode(o) } catch (_: Exception) { null }

    fun decode(o: JSONObject): AnnotationCommand {
        val at = o.getLong("at_ms")
        return when (val op = o.getString("op")) {
            "create" -> AnnotationCommand.Create(
                id = o.getString("id"), actor = actor(o.getString("actor")), kind = kind(o.getJSONObject("kind")),
                anchor = o.optJSONObject("anchor")?.let { anchor(it) }, lifetime = lifetime(o.getJSONObject("lifetime")), atMs = at,
                label = str(o, "label"), note = str(o, "note"), scale = o.optDouble("scale", 1.0).toFloat(),
                colorHex = str(o, "color"), objectId = str(o, "object_id"),
            )
            "patch" -> AnnotationCommand.Patch(
                id = o.getString("id"), actor = actor(o.getString("actor")), atMs = at,
                label = str(o, "label"), note = str(o, "note"),
                status = str(o, "status")?.let { MarkerStatus.valueOf(it.uppercase()) }, colorHex = str(o, "color"),
                timerEndsAtMs = if (o.has("timer_ends_at_ms")) o.getLong("timer_ends_at_ms") else null,
                expectedRevision = if (o.has("expected_revision")) o.getLong("expected_revision") else null,
            )
            "move" -> AnnotationCommand.Move(o.getString("id"), actor(o.getString("actor")), anchor(o.getJSONObject("anchor")), at)
            "resize" -> AnnotationCommand.Resize(o.getString("id"), actor(o.getString("actor")), o.getDouble("scale").toFloat(), at)
            "reanchor" -> AnnotationCommand.Reanchor(o.getString("id"), anchor(o.getJSONObject("anchor")), at, str(o, "object_id"))
            "remove" -> AnnotationCommand.Remove(o.getString("id"), actor(o.getString("actor")), at)
            "clear" -> AnnotationCommand.Clear(actor(o.getString("actor")), ClearScope.valueOf(o.getString("scope").uppercase()), at)
            else -> throw IllegalArgumentException("unknown op $op")
        }
    }

    private fun str(o: JSONObject, k: String): String? = if (o.has(k) && !o.isNull(k)) o.getString(k) else null

    private fun actor(a: Actor) = a.name.lowercase()
    private fun actor(s: String) = Actor.valueOf(s.uppercase())

    fun anchor(a: Anchor): JSONObject = when (a) {
        is Anchor.Direction -> JSONObject().put("type", "direction").put("yaw", a.yawRad.toDouble()).put("pitch", a.pitchRad.toDouble()).put("distance_m", a.distanceM.toDouble())
        is Anchor.RoomPoint -> JSONObject().put("type", "room").put("x", a.position.x.toDouble()).put("y", a.position.y.toDouble()).put("z", a.position.z.toDouble())
            .put("session_id", a.sessionId).put("depth", if (a.depth == DepthSource.FLOOR_PLANE) "floor" else "assumed")
        is Anchor.CameraPoint -> JSONObject().put("type", "camera").put("frame_at", a.frameAtS).put("u", a.u.toDouble()).put("v", a.v.toDouble())
        is Anchor.Screen -> JSONObject().put("type", "screen").put("x", a.x.toDouble()).put("y", a.y.toDouble())
    }

    fun anchor(o: JSONObject): Anchor = when (val t = o.getString("type")) {
        "direction" -> Anchor.Direction(f(o, "yaw"), f(o, "pitch"), o.optDouble("distance_m", Anchor.DEFAULT_DISTANCE_M.toDouble()).toFloat())
        "room" -> Anchor.RoomPoint(Vec3(f(o, "x"), f(o, "y"), f(o, "z")), o.getString("session_id"),
            if (o.optString("depth") == "floor") DepthSource.FLOOR_PLANE else DepthSource.ASSUMED_DISTANCE)
        "camera" -> Anchor.CameraPoint(o.getDouble("frame_at"), unit(o, "u"), unit(o, "v"))
        "screen" -> Anchor.Screen(unit(o, "x"), unit(o, "y"))
        else -> throw IllegalArgumentException("unknown anchor $t")
    }

    private fun f(o: JSONObject, k: String) = o.getDouble(k).toFloat().also { require(it.isFinite()) { "$k not finite" } }
    private fun unit(o: JSONObject, k: String) = f(o, k).also { require(it in 0f..1f) { "$k outside 0..1" } }

    fun kind(k: AnnotationKind): JSONObject = when (k) {
        AnnotationKind.Point -> JSONObject().put("type", "point")
        is AnnotationKind.Circle -> JSONObject().put("type", "circle").put("radius_deg", k.radiusDeg.toDouble())
        is AnnotationKind.Arrow -> JSONObject().put("type", "arrow").also { o -> k.from?.let { o.put("from", anchor(it)) } }
        is AnnotationKind.Marker -> JSONObject().put("type", "marker").put("status", k.status.name.lowercase())
        is AnnotationKind.Path -> JSONObject().put("type", "path").put("directional", k.directional)
            .put("waypoints", JSONArray().also { arr -> k.waypoints.forEach { arr.put(anchor(it)) } })
    }

    fun kind(o: JSONObject): AnnotationKind = when (val t = o.getString("type")) {
        "point" -> AnnotationKind.Point
        "circle" -> AnnotationKind.Circle(o.optDouble("radius_deg", 4.0).toFloat())
        "arrow" -> AnnotationKind.Arrow(o.optJSONObject("from")?.let { anchor(it) })
        "marker" -> AnnotationKind.Marker(MarkerStatus.valueOf(o.optString("status", "info").uppercase()))
        "path" -> o.getJSONArray("waypoints").let { arr ->
            AnnotationKind.Path((0 until arr.length()).map { anchor(arr.getJSONObject(it)) }, o.optBoolean("directional", true))
        }
        else -> throw IllegalArgumentException("unknown kind $t")
    }

    fun lifetime(l: Lifetime): JSONObject = when (l) {
        is Lifetime.Ephemeral -> JSONObject().put("type", "ephemeral").put("ttl_ms", l.ttlMs)
        Lifetime.UntilDismissed -> JSONObject().put("type", "until_dismissed")
        is Lifetime.TimerBound -> JSONObject().put("type", "timer").put("ends_at_ms", l.endsAtMs).put("linger_ms", l.lingerMs)
        is Lifetime.Persistent -> JSONObject().put("type", "persistent").put("key", l.key)
    }

    fun lifetime(o: JSONObject): Lifetime = when (val t = o.getString("type")) {
        "ephemeral" -> Lifetime.Ephemeral(o.optLong("ttl_ms", Lifetime.DEFAULT_EPHEMERAL_MS))
        "until_dismissed" -> Lifetime.UntilDismissed
        "timer" -> Lifetime.TimerBound(o.getLong("ends_at_ms"), o.optLong("linger_ms", 30_000L))
        "persistent" -> Lifetime.Persistent(o.getString("key"))
        else -> throw IllegalArgumentException("unknown lifetime $t")
    }
}
