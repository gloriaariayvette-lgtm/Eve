package com.vintos.eve.annotate

data class SceneState(
    val items: Map<String, SceneAnnotation> = emptyMap(),
    /** The live 6DoF tracking session, if any. Room points from other sessions are not drawn. */
    val liveSessionId: String? = null,
    /** The waveguide is ~30° wide; past this the view stops being readable. */
    val maxItems: Int = 16,
)

sealed interface Outcome {
    val state: SceneState
    data class Applied(override val state: SceneState, val changed: Set<String> = emptySet(), val removed: Set<String> = emptySet()) : Outcome
    data class Rejected(override val state: SceneState, val reason: String) : Outcome
}

/**
 * The rules, in one place, pure and deterministic. Ownership is shared: Eve and Vintos may each
 * label, move, resize or remove what the other made. Authorship is recorded, never enforced.
 */
object AnnotationReducer {
    const val MIN_SCALE = 0.25f
    const val MAX_SCALE = 4f
    private val HEX = Regex("^#[0-9a-f]{6}$")

    fun reduce(state: SceneState, cmd: AnnotationCommand): Outcome = when (cmd) {
        is AnnotationCommand.Create -> create(state, cmd)
        is AnnotationCommand.Patch -> edit(state, cmd.id, cmd.atMs, cmd.actor, cmd.expectedRevision, cmd.colorHex) { a ->
            val kind = a.kind
            val lifetime = a.lifetime
            a.copy(
                label = cmd.label ?: a.label,
                note = cmd.note ?: a.note,
                colorHex = cmd.colorHex?.lowercase() ?: a.colorHex,
                kind = if (cmd.status != null && kind is AnnotationKind.Marker) kind.copy(status = cmd.status) else kind,
                lifetime = if (cmd.timerEndsAtMs != null && lifetime is Lifetime.TimerBound) lifetime.copy(endsAtMs = cmd.timerEndsAtMs) else lifetime,
            )
        }
        is AnnotationCommand.Move -> edit(state, cmd.id, cmd.atMs, cmd.actor) { a ->
            a.copy(anchor = cmd.anchor, tracking = trackingFor(cmd.anchor, state.liveSessionId))
        }
        is AnnotationCommand.Resize -> edit(state, cmd.id, cmd.atMs, cmd.actor) { a ->
            a.copy(scale = cmd.scale.coerceIn(MIN_SCALE, MAX_SCALE))
        }
        is AnnotationCommand.Reanchor -> edit(state, cmd.id, cmd.atMs, actor = null) { a ->
            a.copy(anchor = cmd.anchor, tracking = trackingFor(cmd.anchor, state.liveSessionId), objectId = cmd.objectId ?: a.objectId)
        }
        is AnnotationCommand.Remove ->
            if (cmd.id !in state.items) Outcome.Rejected(state, "no annotation ${cmd.id}")
            else Outcome.Applied(state.copy(items = state.items - cmd.id), removed = setOf(cmd.id))
        is AnnotationCommand.Clear -> {
            val gone = state.items.values.filter {
                when (cmd.scope) {
                    ClearScope.ALL -> true
                    ClearScope.MINE -> it.createdBy == cmd.actor
                    ClearScope.EPHEMERAL -> it.lifetime is Lifetime.Ephemeral
                }
            }.map { it.id }.toSet()
            Outcome.Applied(state.copy(items = state.items - gone), removed = gone)
        }
        is AnnotationCommand.SessionChanged -> {
            val changed = mutableSetOf<String>()
            val items = state.items.mapValues { (id, a) ->
                val t = trackingFor(a.anchor, cmd.liveSessionId)
                if (t != a.tracking) { changed += id; a.copy(tracking = t, updatedAtMs = cmd.atMs, revision = a.revision + 1) } else a
            }
            Outcome.Applied(state.copy(items = items, liveSessionId = cmd.liveSessionId), changed = changed)
        }
        is AnnotationCommand.Tick -> {
            val gone = state.items.values.filter { expired(it, cmd.atMs) }.map { it.id }.toSet()
            Outcome.Applied(state.copy(items = state.items - gone), removed = gone)
        }
    }

    fun expired(a: SceneAnnotation, nowMs: Long): Boolean = when (val l = a.lifetime) {
        is Lifetime.Ephemeral -> nowMs >= a.createdAtMs + l.ttlMs
        is Lifetime.TimerBound -> nowMs >= l.endsAtMs + l.lingerMs
        Lifetime.UntilDismissed, is Lifetime.Persistent -> false
    }

    private fun create(state: SceneState, c: AnnotationCommand.Create): Outcome {
        if (c.id.isBlank()) return Outcome.Rejected(state, "blank id")
        if (c.id in state.items) return Outcome.Rejected(state, "id ${c.id} already used")
        badColor(c.colorHex)?.let { return Outcome.Rejected(state, it) }
        val k = c.kind
        if (k is AnnotationKind.Path && k.waypoints.size < 2) return Outcome.Rejected(state, "a path needs two waypoints")
        if (k is AnnotationKind.Circle && k.radiusDeg <= 0f) return Outcome.Rejected(state, "circle radius must be positive")
        when (val l = c.lifetime) {
            is Lifetime.Ephemeral -> if (l.ttlMs <= 0) return Outcome.Rejected(state, "ttl must be positive")
            is Lifetime.TimerBound -> if (l.lingerMs < 0) return Outcome.Rejected(state, "linger must not be negative")
            is Lifetime.Persistent -> if (l.key.isBlank()) return Outcome.Rejected(state, "persistent needs a key")
            Lifetime.UntilDismissed -> {}
        }
        var items = state.items
        var removed = emptySet<String>()
        if (items.size >= state.maxItems) {
            // Make room by dropping the oldest quick annotation, whoever made it; never a timer or a kept one.
            val oldest = items.values.filter { it.lifetime is Lifetime.Ephemeral }.minByOrNull { it.createdAtMs }
                ?: return Outcome.Rejected(state, "scene full (${state.maxItems}) and nothing quick to drop")
            items = items - oldest.id
            removed = setOf(oldest.id)
        }
        val a = SceneAnnotation(
            id = c.id, kind = k, anchor = c.anchor, lifetime = c.lifetime,
            createdBy = c.actor, lastEditedBy = c.actor, createdAtMs = c.atMs, updatedAtMs = c.atMs,
            label = c.label, note = c.note, scale = c.scale.coerceIn(MIN_SCALE, MAX_SCALE),
            colorHex = c.colorHex?.lowercase(), objectId = c.objectId,
            tracking = trackingFor(c.anchor, state.liveSessionId),
        )
        return Outcome.Applied(state.copy(items = items + (a.id to a)), changed = setOf(a.id), removed = removed)
    }

    private inline fun edit(
        state: SceneState, id: String, atMs: Long, actor: Actor?, expectedRevision: Long? = null, colorHex: String? = null,
        change: (SceneAnnotation) -> SceneAnnotation,
    ): Outcome {
        val cur = state.items[id] ?: return Outcome.Rejected(state, "no annotation $id")
        if (expectedRevision != null && expectedRevision != cur.revision)
            return Outcome.Rejected(state, "$id changed first (revision ${cur.revision}, expected $expectedRevision)")
        badColor(colorHex)?.let { return Outcome.Rejected(state, it) }
        val next = change(cur).copy(lastEditedBy = actor ?: cur.lastEditedBy, updatedAtMs = atMs, revision = cur.revision + 1)
        return Outcome.Applied(state.copy(items = state.items + (id to next)), changed = setOf(id))
    }

    private fun badColor(hex: String?): String? = when {
        hex == null -> null
        !HEX.matches(hex.lowercase()) -> "colour must be #rrggbb"
        hex.lowercase() == "#000000" -> "black is invisible on the glasses"
        else -> null
    }

    // --- Explicit persistence -------------------------------------------------------------

    /** What survives a restart: only annotations marked Persistent, and only what they say, not where. */
    fun kept(state: SceneState): List<SceneAnnotation> =
        state.items.values.filter { it.lifetime is Lifetime.Persistent }
            .map { it.copy(anchor = null, tracking = Tracking.UNANCHORED) }

    /** Bring kept annotations back, unplaced, alongside whatever is in the scene. */
    fun restore(state: SceneState, kept: List<SceneAnnotation>): SceneState =
        state.copy(items = state.items + kept.filter { it.lifetime is Lifetime.Persistent && it.id !in state.items }
            .associate { it.id to it.copy(anchor = null, tracking = Tracking.UNANCHORED) })
}
