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
  camera, during the call ─┐
    0.5 fps still, 2 fps   │                            the Mac running his eyes
    on change (his own     └─ JPEG ──▶ eyes relay :8877 ──▶ native_video_server :8876
    client's budget)          + her words at 16 kHz        (loopback only, frozen AEON
    before each turn: "what do you see?" ◀── his answer ──  checkpoint, hash-checked)
       └─▶ rides in that turn's LIVE framing, so his whole self answers with his sight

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
  (21 tests: the hash check, the secret, field filtering, a busy service, a service that is
  down). **Not checked here:** any Kotlin (no Android SDK in this session), the real service,
  and the glasses themselves.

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

Use a Vintos-main checkout that has `studio/native_video_server.py` (Aegis's current checkout
does; the Studio has none). Start the service the README's way, through the GPU lane helper,
with the checkpoint you use for his native video and its sha256:

```bash
cd ~/Vintos-main
~/physics-lab/gpu-lane.sh --tag eyes -- /path/to/native-env/bin/python studio/native_video_server.py \
  --mind /path/to/the/checkpoint --expected-sha256 <its sha256> --port 8876
```

Add `--mamepa <camera mamepa .npz>` if you want his camera memory on. The service holds one GPU
lane for as long as it runs.

Then, in a second terminal on the same Mac, the relay (from this repo; plain python3, nothing
to install):

```bash
cd eve
export EYES_RELAY_SECRET="$(openssl rand -hex 24)"; echo "$EYES_RELAY_SECRET"   # keep this for step 3
python3 relay/eyes_relay.py --host "$(tailscale ip -4)" --port 8877 \
  --upstream http://127.0.0.1:8876 --expected-sha256 <the same sha256>
```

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
  --es eyes_url http://<Mac Tailscale IP>:8877 --es eyes_secret '<the relay secret>'
adb logcat -s MainActivity LocalCall EyesSession EyesCamera WavPlayer VintosClient Glasses
```

Allow the microphone and camera when the glasses ask. Double tap the temple to call. Without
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
