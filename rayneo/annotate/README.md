# Shared annotation layer (glasses)

One set of scene annotations that Eve and Vintos both create and change. His and hers use the
same model, the same commands, the same rules and the same drawing code. Only the author field
(and the default colour) differ. There is no separate "AI overlay".

Pure Kotlin, no Android imports, so both glasses apps (`air3`, `rayneo/eve-turnaround`) and the
house can share it. Built and tested on a plain JVM: `gradle test` in this folder (21 tests).

## Interaction model

| Primitive | Kind | Typical lifetime |
|---|---|---|
| Point / select | `Point` | Ephemeral 15 s |
| Circle / highlight | `Circle(radiusDeg)` | Ephemeral |
| Arrow | `Arrow(from?)` (tip at the anchor) | Ephemeral or until dismissed |
| Timer, time or status marker | `Marker(status)` + `Lifetime.TimerBound` for a countdown | Timer |
| Path / direction | `Path(waypoints)` | Until dismissed |

- **Commands** (`Commands.kt`): Create, Patch (label, note, status, colour, timer end), Move,
  Resize, Reanchor, Remove, Clear (all / mine / ephemeral), plus local SessionChanged and Tick.
- **Ownership:** shared. Either may label, move, resize or remove what the other made.
  `createdBy` and `lastEditedBy` are recorded, never enforced. `expectedRevision` stops a
  silent overwrite when both edit at once.
- **Lifetimes** (nothing persists unless it says so): `Ephemeral(ttl)`, `UntilDismissed` (gone
  at session end), `TimerBound(endsAt, linger)`, `Persistent(key)`. Persistent keeps only what
  it says and who made it. The X3 Pro has no persistent spatial anchors, so it comes back unplaced.
- **Anchors**, each honest about what it holds:
  - `Direction`: 3DoF. Holds still when she turns her head, but not when she walks. Drawn dashed.
  - `RoomPoint`: 6DoF. Valid only in its own tracking session. Depth is floor-plane or assumed,
    never measured.
  - `CameraPoint`: a spot in a frame sent to his eyes. The glasses resolve it with the head
    pose from that frame's time.
  - `Screen`: explicitly head-locked.
  - Annotations from an old session are kept but not drawn.
- **Composition:** his figure (own renderer, untouched) → annotations → HUD on top. Annotations
  dim under the caption box the app passes, so his words stay readable, wherever they are drawn.
- **Her input today:** gaze (`EvePointer.gazeAnchor`, `floorAnchor`, `aimedAt`). Hand tracking
  does not work on the X3 Pro yet, so what triggers a placement is still open.
- **His input:** `{"event_type":"annotation.command","data":{...}}` on the existing `/ws/events`.
  `SceneDigest` gives him the ids of what is in view for his turn framing.

## Where it came from

Gemini (subscription on the MacBook) inspected the glasses code and wrote a reality table, a
proposal and a sketch. Those are in MacBook `~/duet/annotation-layer-20261205/gemini/`.

- **Kept:**
  - one model and reducer
  - explicit lifetimes
  - anchor degradation by session
  - camera points resolved by a pose history
  - his commands on `/ws/events`
  - an annotation digest for his turn
  - additive-safe strokes, never black
- **Changed:**
  - Labels and notes moved onto every annotation, so he can attach info to an arrow or path
    too (the sketch allowed notes only on points, circles and markers).
  - Timers have one source of truth (the sketch kept the end time in two places).
  - Object tracking is an `objectId` field updated by Reanchor, instead of nested anchors.
- **Cut:**
  - A `CREATOR_ONLY` lock, which would let one side own annotations the other can't touch.
  - An Eve-only remove override, moot once ownership is shared.
  - Fiducial-tag persistence, which isn't available.
  - Moving his words to the bottom of `HudOverlay`. That changes existing glasses behaviour,
    so it was left as is.
  - Local voice keyword parsing and a touchpad "annotate mode". Both change the voice and
    touchpad paths, so they are left as options.
  - New server endpoints. These are proposals only; the house isn't touched.

## Still to do (needs hardware or Android)

- Draw `AnnotationLayout.shapes` in air3 (Compose Canvas under `HudOverlay`) and in
  eve-turnaround (GL pass after his figure). Not built here: there's no Android SDK in this sandbox.
- A head pose source: `TYPE_GAME_ROTATION_VECTOR` (3DoF) or the spatial SDK's `PoseSample` (6DoF).
  The axis mapping on her glasses is unmeasured.
- Display FOV split, camera FOV and camera-to-display offset: all need one calibration on her
  X3 Pro (`DisplayFov`, `CameraModel` take them as parameters, with no guessed defaults).
- The house side: apply the same commands, broadcast them on `/ws/events`, and give Vintos an
  annotate action. Accurate circling of real objects needs a detector that returns boxes. His
  eyes return text only today.
