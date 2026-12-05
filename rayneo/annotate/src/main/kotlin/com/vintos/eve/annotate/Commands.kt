package com.vintos.eve.annotate

/**
 * Every change to the scene, from Eve's input or from Vintos's perception, is one of these.
 * The same set for both: his commands arrive over /ws/events, hers are made on the glasses.
 */
sealed interface AnnotationCommand {
    val atMs: Long

    data class Create(
        val id: String,
        val actor: Actor,
        val kind: AnnotationKind,
        val anchor: Anchor?,
        val lifetime: Lifetime,
        override val atMs: Long,
        val label: String? = null,
        val note: String? = null,
        val scale: Float = 1f,
        val colorHex: String? = null,
        val objectId: String? = null,
    ) : AnnotationCommand

    /** Attach or change info. Only the fields given change. */
    data class Patch(
        val id: String,
        val actor: Actor,
        override val atMs: Long,
        val label: String? = null,
        val note: String? = null,
        val status: MarkerStatus? = null,
        val colorHex: String? = null,
        /** New end time for a countdown (extend or shorten). */
        val timerEndsAtMs: Long? = null,
        /** If set, refuse when someone else changed it first. */
        val expectedRevision: Long? = null,
    ) : AnnotationCommand

    data class Move(val id: String, val actor: Actor, val anchor: Anchor, override val atMs: Long) : AnnotationCommand

    data class Resize(val id: String, val actor: Actor, val scale: Float, override val atMs: Long) : AnnotationCommand

    /** Perception re-sighted the object, or the glasses resolved a camera point. Not an edit by anyone. */
    data class Reanchor(
        val id: String,
        val anchor: Anchor,
        override val atMs: Long,
        val objectId: String? = null,
    ) : AnnotationCommand

    data class Remove(val id: String, val actor: Actor, override val atMs: Long) : AnnotationCommand

    data class Clear(val actor: Actor, val scope: ClearScope, override val atMs: Long) : AnnotationCommand

    /** The 6DoF session restarted: room points from it no longer mean anything. */
    data class SessionChanged(val liveSessionId: String?, override val atMs: Long) : AnnotationCommand

    /** Time passing: expires Ephemeral and finished TimerBound annotations. */
    data class Tick(override val atMs: Long) : AnnotationCommand
}

enum class ClearScope { ALL, MINE, EPHEMERAL }
