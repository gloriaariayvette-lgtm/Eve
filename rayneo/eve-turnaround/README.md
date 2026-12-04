# Eve Turnaround (RayNeo X3 Pro)

His AR figure built from the 24-angle turnaround stills (`~/duet/turnaround-images26-20261203`
on Aegis, 19 clean frames). No rig, no splat, no training.

- Look at the floor and tap: he stands there, anchored to the room.
- Walk around him: the app picks the two stills nearest your angle and cross-fades them,
  so he reads as solid from every side. Each still is scaled to 1.8 m and stood on the same
  floor point, so he doesn't grow, shrink or slide as you move.
- Swipe changes your eye height if he floats or sinks.
- The glasses only draw; the stills ship inside the app.

## Build

The module sits next to `eve-standing` in the RayNeo spatial-sdk tree (it needs `:xrspatial`
and `vendor/rayneo-sdk-1.1.2`). Copy this folder there, add `include(":eve-turnaround")`
to `settings.gradle.kts`, then build with JDK 17.

## Remaking the assets

```
python3 rayneo/tools/prep_turnaround.py CUTOUT_DIR rayneo/eve-turnaround/src/main/assets/turnaround
python3 rayneo/tools/render_turnaround_test.py rayneo/eve-turnaround/src/main/assets/turnaround OUT_DIR --angles 0,90,180,270 --strip
```

`CUTOUT_DIR` holds `frame_NN_DDDdeg.png` cut-outs with transparent backgrounds (BiRefNet-general).
The second command renders him the same way the app does, so you can look before installing.

## Known gap

Frames 16, 17 and 19 (240°, 255°, 285°) were rejected, so the back-left and front-left
gaps are 45° wide and show a faint double image halfway through. Re-making those three
stills closes it.
