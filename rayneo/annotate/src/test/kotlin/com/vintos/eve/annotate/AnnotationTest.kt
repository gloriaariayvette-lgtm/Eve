package com.vintos.eve.annotate

import org.json.JSONObject
import kotlin.math.PI
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ReducerTest {
    private val here = Anchor.Direction(0f, 0f)

    private fun applied(o: Outcome): SceneState { assertIs<Outcome.Applied>(o, (o as? Outcome.Rejected)?.reason); return o.state }
    private fun run(vararg cmds: AnnotationCommand, start: SceneState = SceneState()) =
        cmds.fold(start) { s, c -> applied(AnnotationReducer.reduce(s, c)) }

    @Test fun eveDrawsAndVintosAttachesInfo() {
        val s = run(
            AnnotationCommand.Create("a1", Actor.EVE, AnnotationKind.Circle(), here, Lifetime.UntilDismissed, atMs = 0),
            AnnotationCommand.Patch("a1", Actor.VINTOS, atMs = 10, label = "your blue mug", note = "it's empty"),
        )
        val a = s.items.getValue("a1")
        assertEquals(Actor.EVE, a.createdBy); assertEquals(Actor.VINTOS, a.lastEditedBy)
        assertEquals("your blue mug", a.label); assertEquals("it's empty", a.note); assertEquals(2L, a.revision)
    }

    @Test fun eachCanMoveResizeAndRemoveTheOthers() {
        var s = run(
            AnnotationCommand.Create("his", Actor.VINTOS, AnnotationKind.Arrow(), here, Lifetime.UntilDismissed, atMs = 0),
            AnnotationCommand.Create("hers", Actor.EVE, AnnotationKind.Point, here, Lifetime.UntilDismissed, atMs = 0),
            AnnotationCommand.Move("his", Actor.EVE, Anchor.Direction(0.2f, 0f), atMs = 1),
            AnnotationCommand.Resize("hers", Actor.VINTOS, 2f, atMs = 2),
        )
        assertEquals(Anchor.Direction(0.2f, 0f), s.items.getValue("his").anchor)
        assertEquals(2f, s.items.getValue("hers").scale)
        s = run(AnnotationCommand.Remove("his", Actor.EVE, 3), AnnotationCommand.Remove("hers", Actor.VINTOS, 3), start = s)
        assertTrue(s.items.isEmpty())
    }

    @Test fun ephemeralExpiresTimerLingersOthersStay() {
        val s0 = run(
            AnnotationCommand.Create("quick", Actor.EVE, AnnotationKind.Point, here, Lifetime.Ephemeral(1_000), atMs = 0),
            AnnotationCommand.Create("tea", Actor.VINTOS, AnnotationKind.Marker(), here, Lifetime.TimerBound(endsAtMs = 5_000, lingerMs = 2_000), atMs = 0, label = "tea"),
            AnnotationCommand.Create("stay", Actor.EVE, AnnotationKind.Point, here, Lifetime.UntilDismissed, atMs = 0),
            AnnotationCommand.Create("kept", Actor.EVE, AnnotationKind.Point, here, Lifetime.Persistent("k"), atMs = 0),
        )
        assertEquals(setOf("tea", "stay", "kept"), run(AnnotationCommand.Tick(1_000), start = s0).items.keys)
        assertEquals(setOf("tea", "stay", "kept"), run(AnnotationCommand.Tick(6_999), start = s0).items.keys)
        assertEquals(setOf("stay", "kept"), run(AnnotationCommand.Tick(7_000), start = s0).items.keys)
    }

    @Test fun timerCanBeExtendedByEither() {
        val s = run(
            AnnotationCommand.Create("t", Actor.EVE, AnnotationKind.Marker(), here, Lifetime.TimerBound(10_000), atMs = 0),
            AnnotationCommand.Patch("t", Actor.VINTOS, atMs = 1, timerEndsAtMs = 70_000, status = MarkerStatus.WARN),
        )
        val a = s.items.getValue("t")
        assertEquals(70_000L, (a.lifetime as Lifetime.TimerBound).endsAtMs)
        assertEquals(MarkerStatus.WARN, (a.kind as AnnotationKind.Marker).status)
    }

    @Test fun rejectsBadInput() {
        val s = run(AnnotationCommand.Create("a", Actor.EVE, AnnotationKind.Point, here, Lifetime.UntilDismissed, atMs = 0))
        fun rejected(c: AnnotationCommand) = assertIs<Outcome.Rejected>(AnnotationReducer.reduce(s, c))
        rejected(AnnotationCommand.Create("a", Actor.VINTOS, AnnotationKind.Point, here, Lifetime.UntilDismissed, atMs = 1))
        rejected(AnnotationCommand.Create("b", Actor.VINTOS, AnnotationKind.Point, here, Lifetime.UntilDismissed, atMs = 1, colorHex = "#000000"))
        rejected(AnnotationCommand.Create("c", Actor.VINTOS, AnnotationKind.Path(listOf(here)), null, Lifetime.UntilDismissed, atMs = 1))
        rejected(AnnotationCommand.Patch("nope", Actor.VINTOS, atMs = 1, label = "x"))
        rejected(AnnotationCommand.Patch("a", Actor.VINTOS, atMs = 1, label = "x", expectedRevision = 7))
    }

    @Test fun fullSceneDropsOldestQuickOneNotTimers() {
        var s = SceneState(maxItems = 3)
        s = run(
            AnnotationCommand.Create("timer", Actor.VINTOS, AnnotationKind.Marker(), here, Lifetime.TimerBound(99_000), atMs = 0),
            AnnotationCommand.Create("q1", Actor.EVE, AnnotationKind.Point, here, Lifetime.Ephemeral(), atMs = 1),
            AnnotationCommand.Create("q2", Actor.VINTOS, AnnotationKind.Point, here, Lifetime.Ephemeral(), atMs = 2),
            AnnotationCommand.Create("q3", Actor.EVE, AnnotationKind.Point, here, Lifetime.Ephemeral(), atMs = 3),
            start = s,
        )
        assertEquals(setOf("timer", "q2", "q3"), s.items.keys)
    }

    @Test fun clearMineOnlyTakesMine() {
        val s = run(
            AnnotationCommand.Create("e", Actor.EVE, AnnotationKind.Point, here, Lifetime.UntilDismissed, atMs = 0),
            AnnotationCommand.Create("v", Actor.VINTOS, AnnotationKind.Point, here, Lifetime.UntilDismissed, atMs = 0),
            AnnotationCommand.Clear(Actor.VINTOS, ClearScope.MINE, 1),
        )
        assertEquals(setOf("e"), s.items.keys)
    }

    @Test fun roomPointsFromAnOldSessionStopBeingDrawn() {
        val room = Anchor.RoomPoint(Vec3(0f, 1f, -2f), "s1", DepthSource.ASSUMED_DISTANCE)
        var s = run(
            AnnotationCommand.SessionChanged("s1", 0),
            AnnotationCommand.Create("r", Actor.EVE, AnnotationKind.Point, room, Lifetime.UntilDismissed, atMs = 0),
            AnnotationCommand.Create("d", Actor.EVE, AnnotationKind.Point, here, Lifetime.UntilDismissed, atMs = 0),
        )
        assertEquals(Tracking.LOCKED_6DOF, s.items.getValue("r").tracking)
        s = run(AnnotationCommand.SessionChanged("s2", 1), start = s)
        assertEquals(Tracking.UNANCHORED, s.items.getValue("r").tracking)
        assertEquals(Tracking.ORIENTATION_3DOF, s.items.getValue("d").tracking)
        assertTrue("r" in s.items, "kept, not silently deleted")
    }

    @Test fun onlyPersistentSurvivesAndComesBackUnplaced() {
        val s = run(
            AnnotationCommand.Create("keep", Actor.EVE, AnnotationKind.Point, here, Lifetime.Persistent("keys-spot"), atMs = 0, label = "keys"),
            AnnotationCommand.Create("tmp", Actor.VINTOS, AnnotationKind.Point, here, Lifetime.UntilDismissed, atMs = 0),
        )
        val kept = AnnotationReducer.kept(s)
        assertEquals(listOf("keep"), kept.map { it.id })
        val back = AnnotationReducer.restore(SceneState(), kept).items.getValue("keep")
        assertNull(back.anchor); assertEquals(Tracking.UNANCHORED, back.tracking); assertEquals("keys", back.label)
    }

    @Test fun reanchorIsNotAnEditByAnyone() {
        val s = run(
            AnnotationCommand.Create("m", Actor.EVE, AnnotationKind.Circle(), Anchor.CameraPoint(1.0, .5f, .5f), Lifetime.UntilDismissed, atMs = 0),
            AnnotationCommand.Reanchor("m", here, 5, objectId = "mug-1"),
        )
        val a = s.items.getValue("m")
        assertEquals(Actor.EVE, a.lastEditedBy); assertEquals("mug-1", a.objectId); assertEquals(Tracking.ORIENTATION_3DOF, a.tracking)
    }
}

class ProjectionTest {
    private val fov = DisplayFov(24f, 18f)
    private fun near(a: Float, b: Float, tol: Float = 1e-3f) = assertTrue(abs(a - b) < tol, "$a vs $b")

    @Test fun lookingPoseFacesItsDirection() {
        for ((y, p) in listOf(0f to 0f, 0.7f to 0.2f, -2.5f to -0.4f, PI.toFloat() to 0.1f)) {
            val f = HeadPose.looking(y, p).forward(); val d = directionVector(y, p)
            near(f.x, d.x); near(f.y, d.y); near(f.z, d.z)
            val (yy, pp) = yawPitchOf(d); near(directionVector(yy, pp).x, d.x); near(pp, p)
        }
    }

    @Test fun straightAheadIsTheCentreAndLeftIsLeft() {
        val head = HeadPose.looking(0f, 0f)
        val eye = Projection.eyeFor(head, fov)
        val c = Projection.screenPoint(Anchor.Direction(0f, 0f), head, eye)!!
        near(c.x, .5f); near(c.y, .5f)
        val left = Projection.screenPoint(Anchor.Direction(0.05f, 0f), head, eye)!!
        assertTrue(left.x < .5f); near(left.y, .5f)
        val up = Projection.screenPoint(Anchor.Direction(0f, 0.05f), head, eye)!!
        assertTrue(up.y < .5f)
        // Half the horizontal FOV to the right lands on the right edge.
        near(Projection.screenPoint(Anchor.Direction(-Math.toRadians(12.0).toFloat(), 0f), head, eye)!!.x, 1f)
        assertNull(Projection.screenPoint(Anchor.Direction(PI.toFloat(), 0f), head, eye), "behind")
    }

    @Test fun directionHoldsStillWhenSheTurns() {
        val target = Anchor.Direction(0.1f, 0f)
        val turned = HeadPose.looking(0.1f, 0f)
        val p = Projection.screenPoint(target, turned, Projection.eyeFor(turned, fov))!!
        near(p.x, .5f); near(p.y, .5f)
    }

    @Test fun roomPointOnlyInItsSession() {
        val room = Anchor.RoomPoint(Vec3(0f, 1.6f, -2f), "s1", DepthSource.ASSUMED_DISTANCE)
        val inS1 = HeadPose.looking(0f, 0f, Vec3(0f, 1.6f, 0f), "s1")
        val p = Projection.screenPoint(room, inS1, Projection.eyeFor(inS1, fov))!!
        near(p.x, .5f); near(p.y, .5f)
        // Walk one metre right: the point moves left on screen (real parallax under 6DoF).
        val walked = inS1.copy(position = Vec3(1f, 1.6f, 0f))
        assertTrue(Projection.screenPoint(room, walked, Projection.eyeFor(walked, fov))!!.x < .5f)
        val inS2 = inS1.copy(sessionId = "s2")
        assertNull(Projection.screenPoint(room, inS2, Projection.eyeFor(inS2, fov)))
    }

    @Test fun cameraPointResolvesWithThePoseFromThatFrame() {
        val h = PoseHistory()
        h.add(HeadPose.looking(0f, 0f, atS = 1.0))
        h.add(HeadPose.looking(0.5f, 0f, atS = 2.0))
        val cam = CameraModel(60f, 45f)
        val centre = CameraPoints.resolve(Anchor.CameraPoint(2.0, .5f, .5f), h, cam) as Anchor.Direction
        near(centre.yawRad, 0.5f); near(centre.pitchRad, 0f)
        val right = CameraPoints.resolve(Anchor.CameraPoint(1.0, 1f, .5f), h, cam) as Anchor.Direction
        near(right.yawRad, -Math.toRadians(30.0).toFloat())
        assertNull(CameraPoints.resolve(Anchor.CameraPoint(9.0, .5f, .5f), h, cam), "no pose near that frame")
        val h6 = PoseHistory().apply { add(HeadPose.looking(0f, 0f, Vec3(0f, 1.6f, 0f), "s1", atS = 3.0)) }
        val room = CameraPoints.resolve(Anchor.CameraPoint(3.0, .5f, .5f), h6, cam, distanceM = 2f) as Anchor.RoomPoint
        near(room.position.z, -2f); near(room.position.y, 1.6f); assertEquals("s1", room.sessionId)
    }
}

class LayoutAndInputTest {
    private val fov = DisplayFov(24f, 18f)
    private val head = HeadPose.looking(0f, 0f)
    private val eye = Projection.eyeFor(head, fov)

    @Test fun sameDrawingPathForBothAuthorsOnlyColourDiffers() {
        var s = SceneState()
        for ((id, who) in listOf("e" to Actor.EVE, "v" to Actor.VINTOS))
            s = (AnnotationReducer.reduce(s, AnnotationCommand.Create(id, who, AnnotationKind.Circle(), Anchor.Direction(0f, 0f), Lifetime.UntilDismissed, atMs = 0)) as Outcome.Applied).state
        val shapes = AnnotationLayout.shapes(s, head, eye, 0, LayoutStyle(eveColor = "#00ffff", vintosColor = "#ff8800"))
        val rings = shapes.filterIsInstance<Shape.Ring>()
        assertEquals(2, rings.size)
        assertEquals(rings[0].copy(id = "x", colorHex = "c"), rings[1].copy(id = "x", colorHex = "c"))
        assertEquals(setOf("#00ffff", "#ff8800"), rings.map { it.colorHex }.toSet())
        assertTrue(rings.all { it.dashed }, "direction-only is drawn dashed")
    }

    @Test fun dimsUnderCaptionsSkipsUnplacedAndOffscreen() {
        val cmds = listOf(
            AnnotationCommand.Create("centre", Actor.VINTOS, AnnotationKind.Point, Anchor.Direction(0f, 0f), Lifetime.UntilDismissed, atMs = 0),
            AnnotationCommand.Create("behind", Actor.VINTOS, AnnotationKind.Point, Anchor.Direction(3f, 0f), Lifetime.UntilDismissed, atMs = 0),
            AnnotationCommand.Create("unplaced", Actor.VINTOS, AnnotationKind.Point, null, Lifetime.Persistent("k"), atMs = 0),
            AnnotationCommand.Create("timer", Actor.EVE, AnnotationKind.Marker(), Anchor.Screen(.1f, .1f), Lifetime.TimerBound(endsAtMs = 65_000), atMs = 0, label = "pasta"),
        )
        val s = cmds.fold(SceneState()) { st, c -> (AnnotationReducer.reduce(st, c) as Outcome.Applied).state }
        val shapes = AnnotationLayout.shapes(s, head, eye, nowMs = 0, style = LayoutStyle(captionBox = Box(.2f, .4f, .8f, .6f)))
        assertEquals(setOf("centre", "timer"), shapes.map { it.id }.toSet())
        assertEquals(.35f, shapes.first { it.id == "centre" }.alpha)
        assertEquals("pasta · 1:05", shapes.filterIsInstance<Shape.Label>().single { it.id == "timer" }.text)
    }

    @Test fun eveGazeAndAimUseHonestAnchors() {
        assertIs<Anchor.Direction>(EvePointer.gazeAnchor(head))
        val h6 = HeadPose.looking(0f, -0.6f, Vec3(0f, 1.6f, 0f), "s1")
        assertIs<Anchor.RoomPoint>(EvePointer.gazeAnchor(h6))
        val floor = EvePointer.floorAnchor(h6, 1.6f) as Anchor.RoomPoint
        assertTrue(abs(floor.position.y) < 1e-3f); assertEquals(DepthSource.FLOOR_PLANE, floor.depth)
        assertNull(EvePointer.floorAnchor(head, 1.6f), "no floor under 3DoF")

        val s = listOf(
            AnnotationCommand.Create("near", Actor.VINTOS, AnnotationKind.Point, Anchor.Direction(0.03f, 0f), Lifetime.UntilDismissed, atMs = 0),
            AnnotationCommand.Create("far", Actor.EVE, AnnotationKind.Point, Anchor.Direction(0.5f, 0f), Lifetime.UntilDismissed, atMs = 0),
        ).fold(SceneState()) { st, c -> (AnnotationReducer.reduce(st, c) as Outcome.Applied).state }
        assertEquals("near", EvePointer.aimedAt(s, head)?.id, "she can select his annotation")
        assertNull(EvePointer.aimedAt(s, HeadPose.looking(-1f, 0f)))
    }

    @Test fun digestNamesIdsForHim() {
        val s = (AnnotationReducer.reduce(SceneState(), AnnotationCommand.Create("ann_1", Actor.EVE, AnnotationKind.Point, Anchor.Direction(0f, 0f), Lifetime.UntilDismissed, atMs = 0)) as Outcome.Applied).state
        val d = SceneDigest.describe(s, head, eye, 0)
        assertTrue(d.contains("ann_1 point by eve, in view at 0.50,0.50"), d)
    }
}

class CodecTest {
    private val samples: List<AnnotationCommand> = listOf(
        AnnotationCommand.Create("a", Actor.VINTOS, AnnotationKind.Circle(5f), Anchor.CameraPoint(42.6, .54f, .48f), Lifetime.Ephemeral(20_000), atMs = 1, label = "that mug", colorHex = "#ff8800", objectId = "mug-1"),
        AnnotationCommand.Create("b", Actor.EVE, AnnotationKind.Path(listOf(Anchor.RoomPoint(Vec3(1f, 0f, -2f), "s1", DepthSource.FLOOR_PLANE), Anchor.Direction(.1f, -.2f, 3f))), null, Lifetime.Persistent("hall"), atMs = 2),
        AnnotationCommand.Create("c", Actor.VINTOS, AnnotationKind.Arrow(Anchor.Screen(.2f, .3f)), Anchor.Direction(0f, 0f), Lifetime.TimerBound(9_000, 1_000), atMs = 3),
        AnnotationCommand.Create("d", Actor.EVE, AnnotationKind.Marker(MarkerStatus.ALERT), Anchor.Screen(.5f, .5f), Lifetime.UntilDismissed, atMs = 4, note = "hot"),
        AnnotationCommand.Patch("a", Actor.EVE, atMs = 5, note = "chipped", status = MarkerStatus.OK, timerEndsAtMs = 99, expectedRevision = 3),
        AnnotationCommand.Move("a", Actor.EVE, Anchor.Direction(.3f, .1f), 6),
        AnnotationCommand.Resize("a", Actor.VINTOS, 1.5f, 7),
        AnnotationCommand.Reanchor("a", Anchor.RoomPoint(Vec3(0f, 1f, -1f), "s1", DepthSource.ASSUMED_DISTANCE), 8, "mug-1"),
        AnnotationCommand.Remove("a", Actor.VINTOS, 9),
        AnnotationCommand.Clear(Actor.EVE, ClearScope.EPHEMERAL, 10),
    )

    @Test fun everyCommandRoundTrips() {
        for (c in samples) {
            val wire = AnnotationCodec.envelope(c).toString()
            val back = JSONObject(wire)
            assertEquals(c, AnnotationCodec.decodeEvent(back.getString("event_type"), back.getJSONObject("data")))
        }
    }

    @Test fun malformedOrOtherEventsAreIgnoredNotThrown() {
        assertNull(AnnotationCodec.decodeEvent("kiss", JSONObject()))
        assertNull(AnnotationCodec.decodeEvent("annotation.command", JSONObject("""{"op":"create","at_ms":1}""")))
        assertNull(AnnotationCodec.decodeEvent("annotation.command", JSONObject("""{"op":"move","at_ms":1,"id":"a","actor":"vintos","anchor":{"type":"screen","x":7,"y":0}}""")))
        assertNull(AnnotationCodec.decodeEvent("annotation.command", JSONObject("""{"op":"launch","at_ms":1}""")))
        assertNotNull(AnnotationCodec.decodeEvent("annotation.command", JSONObject("""{"op":"remove","at_ms":1,"id":"a","actor":"vintos"}""")))
    }
}
