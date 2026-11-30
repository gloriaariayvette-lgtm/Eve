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
| speech-to-text | Android SpeechRecognizer | docs silent; no Google services documented | GEMMA mode may have no recogniser; LIVE mode does not need one |
| mic | plain AudioRecord | AudioRecord on the SPEAKER_MIC device plus `setParameters("audio_source_record=...")`, reset to `off` on exit | reset to `off` is **done**; the "on" string for calls must come from RayNeo's sample code |
| launcher | any app | needs `<meta-data android:name="com.rayneo.mercury.app" android:value="true"/>` or the icon does not show | **done** |
| compute | Snapdragon 6 Gen 1, 8 GB | Snapdragon AR1 Gen 1, 4 GB | rendering his full 266k-triangle body on the glasses gets harder (see step 7) |

## Architecture

Nothing about him moves onto the glasses. They are a door into the house on Aegis.

```
RayNeo X3 Pro (air3 app)                    Aegis, Vintos house :8500
  mics ─┬─ GEMMA: speech → text ───────────▶ POST /api/avatar/chat
        │                       ◀── reply ─  (his whole avatar-chat structure)
        └─ LIVE:  POST /api/voice/token ───▶ mints Grok Realtime token + his instructions
                  wss://api.x.ai  ◀════════▶ x.ai (audio both ways, direct)
                  turns → /api/voice/ledger, hang-up → /api/voice/session-end
  HUD (drawn once per eye) ◀── /ws/telemetry, /ws/events
  speakers ◀── MiniMax TTS (GEMMA) or Grok audio (LIVE)
```

On the glasses: microphones, speakers, the HUD, touch input, later the camera and head
pose. On Aegis: everything that thinks, remembers or holds a key (the x.ai key never
touches the glasses; they get a short-lived token).

## What changed in `air3/` for RayNeo

- **Two-eye HUD.** `Glasses.kt` picks a profile (INMO or RayNeo). On RayNeo the HUD is drawn
  in the left and right halves. This uses plain Compose, not RayNeo's SDK, because the SDK
  AAR is not on a public Maven repo and its licence does not allow committing it.
  **Unverified**: whether the halves land one per eye exactly. Settings has "Two-eye mirror"
  auto/on/off to flip it if it looks wrong.
- **Temple touchpad.** Single tap = push-to-talk, double tap = start/hang up a live call,
  triple tap = settings, swipe either way = stop speech. Long press is left to RayNeo's
  system. The volume-key controls still work on the INMO.
- **Set up from the computer.** Debug builds accept the URL, secret and profile as adb
  extras, because typing a secret on a temple touchpad is miserable (commands below).
- **No-recogniser message.** If the glasses have no speech service, a tap says so instead
  of silently doing nothing.
- **Build fixes that applied to both glasses:** the manifest pointed at launcher icons that
  were never committed (resource linking would fail), the Volume Down long-press for
  settings could never fire (no `startTracking()`), and `org.json` was declared twice
  (lint fails release builds on that).

None of this has been compiled yet: this session had no Android SDK. First build on the
Mac is step 2.

## Steps, in order

1. **Confirm the model** is an X3 Pro (box or Settings > About).
2. **Build and install** (commands below). Expect to fix small compile errors on the first
   build; the code was written without a compiler.
3. **On-glasses checks**, ten minutes:
   - Is the HUD whole in each eye? If you see two HUDs per eye, set Two-eye mirror to `off`.
   - Does a single tap change the status to "listening…"? If the status says "no speech
     service here", GEMMA mode needs step 5.
   - Does a double tap start a LIVE call that hears you and answers? This is the path most
     likely to work first, since it does not depend on Google.
   - `adb logcat` during all of it, to send back.
4. **Mic mode for calls.** Download RayNeo's Android SDK (ARDK) from the docs' "ARDK
   download" page and read `ExampleRecordCommunication.java` for the exact
   `audio_source_record=` value; set it in `LiveCall.startAudio()` before `AudioRecord`
   starts. The docs list the modes but do not print the X3 strings.
5. **GEMMA mode without Google.** If there is no recogniser: stream 16 kHz mic audio to a
   new transcription endpoint on the house, or use x.ai transcription. This touches the
   house on :8500, so it is a decision for you, not something to slip in.
6. **Steady HUD.** Pin his words in space using `TYPE_GAME_ROTATION_VECTOR` (RayNeo documents
   this through Android's normal sensor API, no Unity). A following anchor with a dead zone,
   as `AR-GLASSES.md` describes.
7. **Revisit where his body renders.** `AR-GLASSES.md` decided on native rendering on the
   glasses, for the INMO's phone-class chip and 1080p screens. The X3 Pro has half the RAM,
   a 640x480 canvas and a ~30 degree view. A full-body 266k-triangle avatar in that window
   is worth measuring before committing; a head-and-shoulders render or a lighter mesh may
   be the honest target. His face still has no blend shapes either way.
8. **Camera (new door).** Camera2 works as on any Android phone per RayNeo. A "what am I
   looking at" turn that sends one frame to the house is a natural next feature.

## Commands (on the Mac)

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
adb shell am start -n com.velaris.air3/.MainActivity --es vintos_url http://100.72.225.119:8500 --es vintos_secret 'PASTE_THE_PHONE_APP_SECRET' --es glasses rayneo
adb logcat -s MainActivity SpeechInput LiveCall VintosClient TtsPlayer Glasses
```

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
