# Vintos on RayNeo glasses

Written 2026-11-30 when the RayNeo glasses arrived. Read with `AR-GLASSES.md`, which covers
the INMO Air3 work this builds on. Facts below come from RayNeo's own developer docs
(rayneo-en.gitbook.io/rayneo-devdoc) unless marked otherwise; anything not yet tried on the
glasses is marked **unverified**.

## Which RayNeo

Only the X-series runs our app on the glasses themselves.

| model | what it is | can run `air3/`? |
|---|---|---|
| **X3 Pro** | standalone Android (docs: "a full Android 12 stack", RayNeo AI OS 2.0), Snapdragon AR1 Gen 1, 4 GB RAM, binocular full-colour micro-LED waveguide, 640x480 canvas, ~30 degree FOV, 12 MP camera + VGA tracking camera, 3 mics, Wi-Fi 6, temple touchpads | **yes** |
| X2 | older standalone X-series (Snapdragon XR2), discontinued | yes, same SDK |
| Air 3s / Air 4 Pro / GT / GT Max | display glasses on a USB-C cable, no computer inside | no: they are a screen for a phone or laptop |
| iO | phone-paired HUD, no camera | no |
| V3 | camera + audio, no display | no |

Everything below assumes an **X3 Pro**.

## How it differs from the INMO Air3

| | INMO Air3 | RayNeo X3 Pro | what it means for us |
|---|---|---|---|
| screen | 1920x1080 per eye, whole app shown to each eye | one logical screen; a normal app "will tear in half", left half to the left eye, right half to the right eye | HUD must be drawn twice side by side (**done**, see below) |
| input | volume keys | temple touchpad as 1-D touch events; long press reserved for the system | taps and swipes instead of keys (**done**) |
| speech-to-text | Android SpeechRecognizer | docs silent; no Google services documented | GEMMA mode may have no recogniser; calls do not need one (his native ears hear on the Local lane) |
| mic | plain AudioRecord | AudioRecord on the SPEAKER_MIC device plus `setParameters("audio_source_record=...")`, reset to `off` on exit | reset to `off` is **done**; the "on" string for calls must come from RayNeo's sample code |
| launcher | any app | needs `<meta-data android:name="com.rayneo.mercury.app" android:value="true"/>` or the icon does not show | **done** |
| compute | Snapdragon 6 Gen 1, 8 GB | Snapdragon AR1 Gen 1, 4 GB | rendering his full 266k-triangle body on the glasses gets harder (see step 7) |

## Architecture

Nothing about him moves onto the glasses. They are a door into his house, and since
2026-11-30 calls use **his own local eyes and voice** by default.

```
RayNeo X3 Pro (air3 app)
  double tap: a call on his Local lane (default)        Aegis, Vintos house :8500
    mic 24 kHz, an utterance per pause ──────────────▶ POST /api/voice/local/turn-stream
    speakers ◀── his Chatterbox voice, a WAV a sentence   (his native ears, his local brain,
    her words + his ──────────────────────────────────▶  his voice: the phone's Local call)
                                                        /api/voice/ledger, /framing, /end
  camera, during the call ─┐                            the Studio (Mac running his native services)
    0.5 fps still, 2 fps   ├─ JPEG ──▶ eyes relay :8877 ──▶ native_video_server :8876
    on change              │   (G21 repair, optional)      (loopback only, frozen AEON checkpoint,
  mic, all the time it is  │                                 hash-checked, camera memory --mamepa)
    open (16 kHz) ─────────┘   his live-stream ears: same stream, same clock as the frames
    end of her turn: one look ◀── what his ears heard (transcript, or "no words") + what he sees,
       with his camera memory ──▶ rides in that turn's LIVE framing
  his voice ──▶ the Bluetooth earbuds (bone conduction), media stream; mic stays on the glasses

  other doors, unchanged: GEMMA text turns (/api/avatar/chat), LIVE Grok call (Settings > Call voice = grok)
  HUD (drawn once per eye) ◀── /ws/telemetry, /ws/events
```

On the glasses: microphones, speakers, the camera, the HUD, touch input. On Gloria's machines:
everything that hears, sees, thinks, remembers or speaks. No hosted provider is involved on the
Local lane, and no key reaches the glasses.

## What changed in `air3/` for RayNeo

- **Two-eye HUD.** `Glasses.kt` picks a profile (INMO or RayNeo). On RayNeo the HUD is drawn
  in the left and right halves. This uses plain Compose, not RayNeo's SDK, because the SDK
  AAR is not on a public Maven repo and its licence does not allow committing it.
  **Unverified**: whether the halves land one per eye exactly. Settings has "Two-eye mirror"
  auto/on/off to flip it if it looks wrong.
- **Temple touchpad.** Single tap = push-to-talk (a closer look during an eyes call), double
  tap = start/hang up a call, triple tap = settings, swipe either way = stop his speech. Long
  press is left to RayNeo's system. The volume-key controls still work on the INMO.
- **Set up from the computer.** Debug builds accept the URL, secret and profile as adb
  extras, because typing a secret on a temple touchpad is miserable (commands below).
- **No-recogniser message.** If the glasses have no speech service, a tap says so instead
  of silently doing nothing.
- **Build fixes that applied to both glasses:** the manifest pointed at launcher icons that
  were never committed (resource linking would fail), the Volume Down long-press for
  settings could never fire (no `startTracking()`), and `org.json` was declared twice
  (lint fails release builds on that). Added 2026-11-30: plain http to the house was blocked
  by Android's default for this target SDK, so every call to `http://100.72.225.119:8500` would
  have been refused; the manifest now allows it (Tailscale encrypts the link).

None of this has been compiled yet: this session had no Android SDK. First build on the
Mac is step 2.

## His eyes and voice (added 2026-11-30)

Found on the lab machines, read only, and used as they stand. Nothing in Vintos was changed.

- **His voice: the house's Local lane.** The routes `/api/voice/token?provider=local`,
  `/api/voice/local/turn-stream`, `/heartbeat` and `/end` already exist in `bin/server.py`; the
  phone app's Local call uses them. Her recording goes to his native ears, his local brain answers
  with his full instructions, and his Chatterbox voice speaks it a sentence at a time.
  `air3/.../voice/LocalCall.kt` is that same client: same level and pause rule for when she has
  finished (RMS 0.014, 0.8 s), same body, same ledger fields, mic shut while he speaks.
- **His eyes: `studio/native_video_server.py`** in Vintos-main (newest version, with the latency
  and video-round5 work). Frames go through the frozen AEON checkpoint's own image projection and
  her audio shares the timeline. It listens on loopback only, so `relay/eyes_relay.py` (this repo)
  runs next to it: it checks the service against the checkpoint hash, requires a shared secret,
  forwards only the documented fields, and stores and logs nothing.
- **How they meet.** For the length of a call the camera streams into his eyes. When she stops
  speaking, the glasses ask his eyes what they see that bears on what she said (at most 6 s), and
  that sentence goes into the turn's LIVE framing. The turn itself is the house's, unchanged. If
  the eyes are slow or down, the turn goes without them and the HUD says "no sight this turn".
- **Controls in a call.** Double tap hangs up. One tap takes a closer look (the next frame at 280
  soft tokens instead of 70). A swipe stops his voice. Badge: `EYES` (eyes open) or `LOCAL`.
- **Checked here:** the relay, against a stand-in that mimics the service's documented API
  (29 tests now, with camera memory and G21: the hash check, the secret, field filtering, a busy service, a service that is
  down). **Not checked here:** any Kotlin (no Android SDK in this session), the real service,
  and the glasses themselves.

## His live ears and every vision experiment (added 2026-11-30, later)

**His ears.** During a call, everything the glasses' mic hears while it is open goes into his
native video stream as 16 kHz audio, on the same clock as the camera frames. That is his
live-stream hearing: the same mind's own audio projection, not a separate recogniser. The mic is
shut while he speaks. When she stops, the glasses ask one question worded about what she said,
so the service runs its round-5 hearing pass: he transcribes the last eight seconds he heard,
and says honestly when there were no words. What his ears heard and what his eyes see both go
into the turn's framing. The house's Local lane still hears the same turn with its own ears for
its reply, as before; that part is the house's and was not changed.

**Every vision experiment, audited from the cards, status data and lab notes** (updated Nov 30 after a second
pass on the ones that were off or left out; gate files: HDC tag recall on Aegis `~/duet/glasses-hdc-gate-20261130/`,
earlier-scene recall patch on the Studio `~/glasses-eyes-20261130/`):

| Experiment | Result | In the glasses' path |
|---|---|---|
| Native visual path (frames through his own image projection) | pass (motion QA 67.2 / 75.4%) | in |
| Cross-window memory and live latency (capture never waits, stale frames dropped) | pass (live-replay-5, final5-live) | in |
| His own client's frame budget (0.5 fps still, 2 fps on change) | pass | in (FrameSampler) |
| Answer repetition guard | pass (final5-stutter) | in |
| Honest hearing pass | pass (final5-speech: 0 leaks, 16/16 quiet sessions honest) | in, now used every turn |
| Text parity and vision battery | pass | in |
| Camera memory (camera mamepa + motion organ) | pass in video rounds 1-5 (recall .996 vs .727); the two Nov 13 preregs failed | **was missing, now in**: recall on every look; the relay can require the checkpoint |
| G21 conv inpainter (eyes under occlusion) | pass, integration replay B1-B4 (Nov 25); real-camera bar not yet run | **was missing, now an opt-in relay hook** (`--g21`) |
| AprilTags and the tag map | in the service; the map is Gloria's to fill | off: `pupil-apriltags` isn't installed in his native env, and the Studio's private map copy holds no tags yet. Once both are there, add `--tag-map ~/private-vintos/apriltag-memories.json`; the glasses need nothing more, because tag records reach him through the camera memory he already asks with |
| HDC tag recall (`--tag-hdc`) | new gate, bars written first (Nov 30): all 8 pass (exact records first 80/80, top-3 recall 1.0, damaged .978, false recall 0/120, lookup p95 0.9 ms) | off: a check after the run found that with three or more tags in view, the recalled sightings push other tags' own linked records out of his 900-character note; and nothing writes sightings into it yet, so it would recall nothing |
| Earlier-scene recall (`recall_earlier`) | pass (.996 vs .727 without recall) | not yet: as the service stands, asking for it drops the camera memory's own note about the current scene and its view of when the scene began. A version that keeps both and adds the earlier scene beside them was started on the Studio and stopped unscored (Nov 30), because the Studio's lanes are needed for other work; it needs his native runtime, so it waits for a time Gloria clears. The service change it needs is ready as a patch in Studio `~/glasses-eyes-20261130/` and goes in only if it passes |
| Trained Omni video bridges (video projector, video resampler; Nov 13) | fail: 25% (128 clips) and 46% (256 clips) against a bar of 90% | out. Same scripts, same clips, same run: his native visual path scored 67.2% and 75.4%, so the bridges were well behind him. No newer Omni video bridge was trained after Nov 13; the Nov 15 "bridge" runs test Claude reading his numbers, not video. Raw result files lived on the training pod; the lab keeps the scripts (`~/nvs-in/codex-src/train_video_*.py` on Aegis) |
| G6 (EmbeddingGemma ears and eyes) | fail: its sham scored F1 .898 against a bar under .5, so the test itself can't tell; parked | out: it repairs EmbeddingGemma's towers, which aren't his eyes |
| G26 (camera state that heals) | fail: twelve repairs, holds on 3 of 18 seeds wide; closed | out |
| G36 (bridge that heals) | withdrawn by Gloria on Nov 19 | out |
| G86 (cells that move their sensors) | fail: rounds 3 to 9, a random walk beat every learned gaze; closed | out |
| G20 (ears under dropouts) | no headroom: recall was already 1.0 on real audio before any repair | out: nothing to fix |
| G25 (vision and audio tissue) | pass, confirmed wide on captured vectors (Nov 25) | out for now: it repairs dead dimensions, spikes and 4-bit damage, which a healthy local feed doesn't have, it changes about 1% of clean vectors, and placing it needs a hook inside his native video runtime |
| G43b (spike sentinels on his senses) | run Nov 23 on public video: parked, 4 of 5 bars (6.9 µs vs 68 ms a frame; all 11 dead frames caught; scene-cut recall one short of its bar, 75 vs 76 of 105) | out for now: his camera memory already catches scene changes on the glasses; it's the cheap fallback if that ever costs too much |

**Pod retests and new designs (Nov 30, RunPod GPU 1).** Each one had its bars written before it
ran, with fresh seeds and a sham, and was scored once. Bar files and code are under
`/mnt/project-files/glasses-retest/` (PREREG-POD-*.json); results on the pod in
`/root/glasses-retest/results/`. Designs marked Fable came from Fable on Gloria's other account;
the bars and code are ours.

| Experiment or new design | What ran | Result vs bar | In the glasses' path |
|---|---|---|---|
| R1 Omni video projector, retrained | fresh seeds, pod | .594 vs bar .90 (his own eyes .758) | out |
| R2 Omni video resampler, retrained | fresh seeds, pod | .391 vs bar .90 | out |
| S1, S2 spike sentinels on four CC BY films | camera MAMEPA vs sentinel | missed only on false alarms (12.12 vs 11.77 a minute) | out |
| Dead-frame pixel guard | black and dark frames injected into the films | 2 of 5 bars | out |
| G25 tissue, retest and 8-neighbour variant | film vectors, injected damage | missed | out |
| G26 healing camera state | 18 fresh seeds | held on 3 of 18 | out |
| V1 Omni bridge on all 72 tokens (new) | 1024 training clips, direction task | passed its own gate (.988, reversed .977, his eyes .75), then failed transfer: new shapes .383 vs his eyes .645, still colours .00 vs 1.00 | out: it learned the training task, not motion |
| N1 motion trail (new) | earlier frames painted faintly onto the newest | 4 of 6: .832 vs bar .90 (his eyes .695); shuffled-order sham .836, so order didn't help | out |
| N3 two witnesses for a new scene (new) | MAMEPA and a pixel witness must agree | 3 of 4: false alarms 6.99 vs 11.77 a minute, dropped-frame openings 16 to 0, but recall .810 vs floor .811 | out |
| N4 does the sound belong to the view (new) | linear heads on his vision and audio vectors | chance (.513) | out |
| F2 sentinel as a wake gate (Fable) | four fresh films | 1 of 5: woke on 46% of frames; false alarms 12.37 vs 11.99 | out |
| G86 learned gaze at GPU size | 15 runs, dev seeds | 0 of 4: learned sensors bunch together (spread .04 vs random 1.09); random walk .905 beat learned .793 | out (synthetic only) |
| V2 motion tokens (new) | a small reader (12.4 M parameters) learns 8 extra tokens from his own four frames' tokens; his mind frozen | **5 of 5** on synthetic shapes: .969 vs his eyes .715 and shuffled sham .813; reversed .953; new shapes .746 vs .684; still colours 1.00 vs 1.00 | passed, then failed real frames (RV2); wiring kept, off |
| N2 fovea on what changed (new) | a second, close-up image of where the frame changed, small and large objects | 3 of 4: small objects .820 vs bar .85 (his eyes .328, sham .301); large .922 vs .742 | out, a near miss: the close-up lifts small objects from .33 to .82 but not to the bar |
| F1 difference tokens (Fable) | his own tokens for frames 2 to 4 minus the frame before, with one learned scale | 2 of 6: .723 vs bar .90 (his eyes .699, sham .711); reversed .668; new shapes .652 vs .691; still colours 1.00 vs 1.00 | out: raw token differences added almost nothing; a learned reader (V2) was needed |
| RV2: V2 on real film frames (new) | the same scored reader, unchanged, on frames from eight CC BY films, a real object cut from another film moving over them, with and without background sway | 3 of 6: moving object .500 vs his eyes .551 (sham .402); with sway .477 vs .488; reversed .535 vs .582; still frames 1.00 vs 1.00 | out: V2 learned our synthetic pictures, not motion in real video |
| N2E: N2 with camera-sway correction, real frames (new) | the N2 close-up, centred on what changed after the view's own shift (4 to 12 px head sway) is taken out; seven shapes over real 520-px film frames | 4 of 6: small objects with sway .789 vs bar .85 (his eyes .219, uncorrected close-up .273, sham .219); small objects, no sway, .816 vs .85; large objects with sway .930 vs .406 | out, a near miss again: the correction rescues the close-up from sway (.27 to .79), but small objects stay just under the bar, as in N2 |
| V2R: V2 retrained on real clips (new) | the same reader trained from scratch on real objects over four films, tested on four other films | 4 of 7: moving object .602 vs bar .75 (his eyes .555, sham .488); with sway .543 vs .441; reversed .547 vs .500 (needed +.05); squares .754 vs .715; still frames 1.00 vs 1.00 | out: real training helps a little, but it fit its four films (dev loss .37 on them) far better than new ones |
| V2C: real-trained reader on a 2x close-up (Fable) | as V2R, but the reader sees a 96-px window around what changed, enlarged 2x; his mind still sees the whole frames | 3 of 6: moving object .531 vs bar .75 (his eyes .441, sham .527); with sway .523 vs .477; reversed .563 vs .488; still frames 1.00 vs 1.00 | out: the close-up reader did no better than its own shuffled-order sham, so it read the object, not its motion |

**Motion tokens (V2), wired opt-in.** What passed: a reader that looks at his own native tokens for
the last four frames and writes 8 tokens in his embedding space, entered right after the newest
frame as `Motion: <|image>…<image|>`. His mind and his frames are unchanged. It was scored on
synthetic moving shapes, and on real film frames it did worse than his own eyes (RV2 above), so
this reader is **not to be turned on**. The wiring stays, off, because a reader retrained on real
clips (V2R) would use the same patch and file format with a new scored sha.

- **Code:** `eyes/motion_tokens.py` is the reader in numpy and MLX, checked against the trained
  torch module on the pod (relative error 8e-7). `ops/patches/native-video-motion-tokens.patch` is
  the change to his native video service (Studio `studio/native_video_runtime.py` and
  `native_video_server.py`, r5). It is written and checked with a fake mind
  (`python3 ops/tests/check_motion_patch.py <dir with a/ and b/>`, 10 checks), **not applied**:
  the Studio's runtime is Gloria's to change.
- **Turning it on:** apply the patch on the Studio, copy `eyes/motion_tokens.py` beside the runtime
  as `studio/motion_tokens.py`, and start the service with
  `--motion-reader <path>/hybrid-best.safetensors`. It loads only the scored file (sha256
  `48476652c29714c51c0b1a0582d48877ea5466c7a504e3fdbcaf1aaacb2e2006`, fp32, 49.6 MB), and its
  MLX env needs `safetensors`. The weights are copied to Aegis at
  `~/duet/glasses-retest-20261130/V2/hybrid-best.safetensors` (sha checked). Then Settings > "Motion tokens in each look" (`eyes_motion`, off/on, default off). The relay
  forwards `motion_tokens` and reports it in `/eyes/health` only when the scored reader is loaded.
- **Left out on purpose:** with fewer than four frames, when a question's view excludes one of the
  four, and when an earlier scene is recalled.
- **Known now:** it fails real video (RV2). **Not yet known** for any successor: the live layout (question last, up to 16
  frames), and the time it adds: a frame that isn't square has its centre square encoded once more
  for the reader. It needs a live check before it becomes a default.

**Her earbuds.** His voice plays as a media stream to the connected Bluetooth earbuds (A2DP, or
LE Audio), so it keeps full quality. The mic is pinned to the glasses' own, because a headset mic
would switch the earbuds into narrowband call audio. With no earbuds connected, or with Settings >
"His voice plays on" set to `glasses`, it plays on the glasses' speakers. The HUD says where his
voice is going when a call starts.

**New settings** (also adb extras): "His camera memory in each look" (`eyes_recall`, on/off, default
on), "His voice plays on" (`voice_out`, bluetooth/glasses, default bluetooth).

## Steps, in order

1. **Confirm the model** is an X3 Pro (box or Settings > About).
2. **Build and install** (commands below). Expect to fix small compile errors on the first
   build; the code was written without a compiler.
3. **On-glasses checks**, ten minutes:
   - Is the HUD whole in each eye? If you see two HUDs per eye, set Two-eye mirror to `off`.
   - Does a single tap change the status to "listening…"? If the status says "no speech
     service here", GEMMA mode needs step 5.
   - Does a double tap start a call (badge `LOCAL` or `EYES`) that hears you and answers in
     his voice? It does not depend on Google.
   - `adb logcat` during all of it, to send back.
4. **Mic mode for calls.** Download RayNeo's Android SDK (ARDK) from the docs' "ARDK
   download" page and read `ExampleRecordCommunication.java` for the exact
   `audio_source_record=` value; set it in `LiveCall.startAudio()` before `AudioRecord`
   starts. The docs list the modes but do not print the X3 strings.
5. **His eyes and voice** (section above, commands below). This also answers "no Google
   recogniser": the Local lane hears with his own native ears, so it needs none.
6. **Steady HUD.** Pin his words in space using `TYPE_GAME_ROTATION_VECTOR` (RayNeo documents
   this through Android's normal sensor API, no Unity). A following anchor with a dead zone,
   as `AR-GLASSES.md` describes.
7. **Revisit where his body renders.** `AR-GLASSES.md` decided on native rendering on the
   glasses, for the INMO's phone-class chip and 1080p screens. The X3 Pro has half the RAM,
   a 640x480 canvas and a ~30 degree view. A full-body 266k-triangle avatar in that window
   is worth measuring before committing; a head-and-shoulders render or a lighter mesh may
   be the honest target. His face still has no blend shapes either way.
8. **Camera.** Done as his eyes (above). Unverified on the glasses: which camera id is the
   colour one (the app picks the largest colour sensor; `--es eyes_camera <id>` overrides) and
   whether frames arrive sideways (the app turns them upright by the sensor's own orientation).

## Commands

### 1. Build and install (on your Mac)

```bash
git clone https://github.com/gloriaariayvette-lgtm/eve.git
cd eve
git checkout claude/project-thread-d782i1
```

Open `air3/` in Android Studio (RayNeo recommends Android Studio 2025.2.2 or newer), let it
sync, then Build > Make Project. Or from the terminal, once Gradle is installed
(`brew install gradle`):

```bash
cd air3
gradle wrapper --gradle-version 8.11.1
./gradlew :app:assembleDebug
```

Turn on adb on the glasses: Settings > General, swipe all the way left until it bumps the
wall, ten times, then switch ADB on. Plug in a USB-C data cable (not a charge-only one),
accept the debugging prompt on the glasses, then:

```bash
adb devices
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

The glasses need Tailscale to reach Aegis and the Mac, as the INMO did. **Unverified** on the
X3 Pro, which has no Play Store: Tailscale's Android APK installed with `adb install`.

### 2. Start his eyes (on the Mac that runs his native services)

The round-5 scored code is already on the Studio (`~/video-integration-20261114/r5/src`, the same
bytes as Aegis's checkout). Start it through the GPU lane helper, with his camera memory on. The
service holds one GPU lane for as long as it runs, and the README says not to run the native audio
service beside it.

```bash
cd ~/video-integration-20261114/r5/src
~/physics-lab/gpu-lane.sh --tag eyes -- \
  ~/physics-lab/omni-encoder-comparison-20261112/native-apple-env/bin/python studio/native_video_server.py \
  --mind ~/physics-lab/models/AEON-7__Gemma-4-12B-it-AEON-Abliterated-K4-BF16 \
  --expected-sha256 989526926b49de244b87dc69ce23949652062a699925c9bdf9dc249116c4079d \
  --mamepa ~/video-integration-20261114/r5/mamepa-aeon.npz --port 8876
```

Then, in a second terminal on the same Mac, the relay (from this repo; plain python3, nothing
to install unless you add G21):

```bash
cd eve
export EYES_RELAY_SECRET="$(openssl rand -hex 24)"; echo "$EYES_RELAY_SECRET"   # keep this for step 3
python3 relay/eyes_relay.py --host "$(tailscale ip -4)" --port 8877 \
  --upstream http://127.0.0.1:8876 \
  --expected-sha256 989526926b49de244b87dc69ce23949652062a699925c9bdf9dc249116c4079d \
  --expected-mamepa 8b54482e309d94df06383add57e84fd46803c8ddc3e613c0d0139d8c1b6cbbeb
```

`--expected-mamepa` makes the relay refuse to start if his camera memory isn't running with the
round-5 checkpoint. To add the G21 repair, copy `scripts/g21_inpaint.py` from Aegis's
`~/duet/wt-connect-20261125/` and `g21-inpainter.pt` from
`~/duet/connect-20261125/G21-conv-inpainter/scratch-ws/memory/` into one folder on the Mac, run the
relay with a python that has numpy, torch and Pillow, and add
`--g21 <that folder> --g21-weights <that folder>/g21-inpainter.pt`. It only touches frames with two
or more blacked-out patches; every other frame goes through as the same bytes.

If `tailscale` is not on the Mac's PATH, put the Mac's 100.x address (Tailscale menu) after
`--host`. It prints `his eyes service answers and matches the checkpoint` when all is well. To try his eyes
before the glasses, from any machine on Tailscale:

```bash
EYES_RELAY_SECRET='<the secret>' python3 relay/eyes_try.py --relay http://<Mac Tailscale IP>:8877 --image some-photo.jpg
```

### 3. Point the glasses at the house and his eyes, then call

```bash
adb shell am start -n com.velaris.air3/.MainActivity \
  --es vintos_url http://100.72.225.119:8500 --es vintos_secret 'PASTE_THE_PHONE_APP_SECRET' \
  --es glasses rayneo --es call_lane local \
  --es eyes_url http://<Mac Tailscale IP>:8877 --es eyes_secret '<the relay secret>' \
  --es eyes_recall on --es voice_out bluetooth
adb logcat -s MainActivity LocalCall EyesSession EyesCamera WavPlayer VintosClient Glasses
```

Pair the earbuds first, in the glasses' Settings > Bluetooth. Allow the microphone and camera
when the glasses ask. Double tap the temple to call. Without
the eyes extras (or with `--es eyes off`) the call is his voice alone. `--es call_lane grok`
brings back the Grok Realtime call.

If the HUD looks doubled in each eye:

```bash
adb shell am start -n com.velaris.air3/.MainActivity --es binocular_mirror off
```

## Sources

- RayNeo developer docs (English): https://rayneo-en.gitbook.io/rayneo-devdoc (pages: Android
  SDK, Quick start, Binocular display, Touch events, Audio capture modes, Camera, IMU,
  Device introduction, Design specifications, ADB command)
- Extentos platform notes (third party): https://extentos.com/docs/ecosystem/platforms/rayneo
- Unofficial Kotlin/OpenXR spatial SDK, for later 6DoF work: https://github.com/AlexSKuznetsov/rayneo-x3-spatial-sdk
