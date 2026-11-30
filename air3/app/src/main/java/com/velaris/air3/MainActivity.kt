package com.velaris.air3

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.util.Log
import android.view.KeyEvent
import android.view.MotionEvent
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.velaris.air3.eyes.EyesSession
import com.velaris.air3.glasses.GlassesProfile
import com.velaris.air3.glasses.TempleGestures
import com.velaris.air3.glasses.releaseRayNeoMic
import com.velaris.air3.glasses.resolveMirror
import com.velaris.air3.settings.SettingsActivity
import com.velaris.air3.settings.SettingsStore
import com.velaris.air3.ui.HudOverlay
import com.velaris.air3.ui.theme.VelarisAir3Theme
import com.velaris.air3.velaris.EmotionalState
import com.velaris.air3.vintos.VintosClient
import com.velaris.air3.voice.LiveCall
import com.velaris.air3.voice.LocalCall
import com.velaris.air3.voice.SpeechInput
import com.velaris.air3.voice.TtsPlayer
import com.velaris.air3.voice.AudioRoutes
import com.velaris.air3.voice.WavPlayer
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Vintos Air3 — Main activity. Doors into the same house:
 *
 *   GEMMA (default)  Voice In → SpeechRecognizer → text
 *                    → POST /api/avatar/chat (his full avatar-chat structure, answered by
 *                      the shim = Gemma by Gloria's cost rule) → reply on HUD → MiniMax TTS
 *   LOCAL / EYES     a call on his Local voice lane (LocalCall.kt): his local brain and
 *                    Chatterbox voice, the phone app's Local call door for door. With the eyes
 *                    relay set up (EYES), the camera and everything the mic hears stream into his
 *                    native video service for the whole call (his live-stream eyes and ears on one
 *                    timeline), and each turn carries what he saw and heard. His voice plays in the
 *                    Bluetooth earbuds when they are connected.
 *   LIVE             a Grok Realtime call (LiveCall.kt), when Settings > Call voice = grok.
 *
 * Controls, volume keys (INMO Air3):
 *   Volume Up tap          toggle push-to-talk (GEMMA); in an eyes call, take a closer look
 *   Volume Up long-press   start / hang up a call
 *   Volume Down tap        stop his speech
 *   Volume Down long-press settings
 *
 * Controls, temple touchpad (RayNeo X3 Pro / X2, and any pad that sends touch events):
 *   single tap             toggle push-to-talk (GEMMA); in an eyes call, take a closer look
 *   double tap             start / hang up a call
 *   triple tap             settings
 *   swipe either way       stop his speech
 *   (long press is reserved by RayNeo's system, so it is not used)
 */
class MainActivity : ComponentActivity() {

    companion object { private const val TAG = "MainActivity" }

    private lateinit var house: VintosClient
    private lateinit var speechInput: SpeechInput
    private lateinit var ttsPlayer: TtsPlayer
    private lateinit var settingsStore: SettingsStore
    private lateinit var liveCall: LiveCall
    private lateinit var localCall: LocalCall
    private lateinit var voicePlayer: WavPlayer
    private var eyesSession: EyesSession? = null
    private var current = SettingsStore.Settings()

    private val statusText = mutableStateOf("initializing…")
    private val conversationText = mutableStateOf("")
    private val partialSpeech = mutableStateOf("")
    private val emotionalState = mutableStateOf(EmotionalState())
    private val eventText = mutableStateOf("")
    private val isListening = mutableStateOf(false)
    private val isConnected = mutableStateOf(false)
    private val mode = mutableStateOf("GEMMA")
    private val profile = mutableStateOf(GlassesProfile.detect())
    private val mirror = mutableStateOf(GlassesProfile.detect().needsBinocularMirror)

    private val temple = TempleGestures(
        onTap = { count -> onTempleTap(count) },
        onSwipe = { stopSpeech() },
    )

    private var isProcessing = false
    private var continuousMode = false

    private val micPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) speechInput.initialize()
        else Toast.makeText(this, "Microphone permission required for voice", Toast.LENGTH_LONG).show()
    }

    private val cameraPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (!granted) Toast.makeText(this, "Camera permission is needed for his eyes; calling without them", Toast.LENGTH_LONG).show()
        beginLocalCall(withEyes = granted)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        settingsStore = SettingsStore(this)
        house = VintosClient(lifecycleScope)
        speechInput = SpeechInput(this)
        ttsPlayer = TtsPlayer()
        liveCall = LiveCall(
            scope = lifecycleScope, house = house,
            onStatus = { s ->
                statusText.value = s
                if (s == "call ended" || s == "call dropped" || s.startsWith("no token")) {
                    mode.value = "GEMMA"
                    releaseRayNeoMic(this, profile.value)
                }
            },
            onHisWords = { t -> conversationText.value = t },
            onHerWords = { t -> partialSpeech.value = t },
        )

        voicePlayer = WavPlayer(this, lifecycleScope)
        localCall = LocalCall(
            scope = lifecycleScope, house = house, player = voicePlayer,
            onStatus = { s -> statusText.value = s },
            onHisWords = { t -> conversationText.value = t },
            onHerWords = { t -> partialSpeech.value = t },
            onEnded = {
                eyesSession?.stop(); eyesSession = null; localCall.eyes = null
                mode.value = "GEMMA"
                releaseRayNeoMic(this, profile.value)
            },
        )

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED)
            speechInput.initialize()
        else micPermission.launch(Manifest.permission.RECORD_AUDIO)

        applyConfigIntent(intent)

        speechInput.onSpeechResult { text -> lifecycleScope.launch { handleUserSpeech(text) } }

        lifecycleScope.launch {
            settingsStore.settings.collectLatest { settings ->
                current = settings
                voicePlayer.voiceOut = settings.voiceOut
                profile.value = GlassesProfile.resolve(settings.glasses)
                mirror.value = resolveMirror(settings.binocularMirror, profile.value)
                if (settings.isConfigured) {
                    house.connect(settings.vintosUrl, settings.vintosSecret)
                    continuousMode = settings.continuousListen
                    if (settings.minimaxApiKey.isNotBlank())
                        ttsPlayer.configure(apiKey = settings.minimaxApiKey, voiceId = settings.minimaxVoice)
                    statusText.value = "ready"
                } else statusText.value = "configure in settings (URL + secret)"
            }
        }
        lifecycleScope.launch { house.connected.collectLatest { c -> isConnected.value = c; if (!c && statusText.value == "ready") statusText.value = "disconnected" } }
        lifecycleScope.launch { house.emotionalState.collectLatest { emotionalState.value = it } }
        lifecycleScope.launch {
            speechInput.state.collectLatest { st ->
                isListening.value = st == SpeechInput.ListenState.LISTENING
                if (st == SpeechInput.ListenState.LISTENING) statusText.value = "listening…"
            }
        }
        lifecycleScope.launch { speechInput.partialText.collectLatest { if (mode.value == "GEMMA") partialSpeech.value = it } }
        lifecycleScope.launch {
            house.events.collectLatest { ev ->
                eventText.value = ev.type
                launch { kotlinx.coroutines.delay(3000); if (eventText.value == ev.type) eventText.value = "" }
            }
        }

        setContent {
            VelarisAir3Theme {
                val hud: @Composable (Modifier) -> Unit = { m ->
                    HudOverlay(
                        status = statusText.value,
                        conversationText = conversationText.value,
                        partialSpeech = partialSpeech.value,
                        emotionalState = emotionalState.value,
                        eventText = eventText.value,
                        isListening = isListening.value,
                        isConnected = isConnected.value,
                        mode = mode.value,
                        modifier = m,
                    )
                }
                if (mirror.value) {
                    // One logical screen, left half to the left eye, right half to the right:
                    // draw the same HUD in each half so both eyes see all of it.
                    Row(Modifier.fillMaxSize()) {
                        Box(Modifier.weight(1f).fillMaxSize()) { hud(Modifier) }
                        Box(Modifier.weight(1f).fillMaxSize()) { hud(Modifier) }
                    }
                } else {
                    hud(Modifier)
                }
            }
        }
    }

    /** GEMMA path: one recognized utterance → one avatar-chat turn. */
    private suspend fun handleUserSpeech(text: String) {
        if (isProcessing || mode.value != "GEMMA") return
        isProcessing = true
        statusText.value = "thinking…"; partialSpeech.value = ""
        try {
            val response = house.chat(text)
            conversationText.value = response.text
            if (ttsPlayer.isConfigured && response.text.isNotBlank()) { statusText.value = "speaking…"; ttsPlayer.speak(response.text) }
            statusText.value = "ready"
            val displayMs = maxOf(3000L, response.text.split(" ").size * 400L)
            lifecycleScope.launch { kotlinx.coroutines.delay(displayMs); if (conversationText.value == response.text) conversationText.value = "" }
        } catch (e: Exception) {
            Log.e(TAG, "turn error: ${e.message}", e); statusText.value = "error"; conversationText.value = "[error: ${e.message}]"
        } finally {
            isProcessing = false
            if (continuousMode) speechInput.startListening(continuous = true)
        }
    }

    /** Temple touchpad: watch every touch for taps and swipes, then let Compose see it too. */
    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        temple.onTouchEvent(ev)
        return super.dispatchTouchEvent(ev)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean = when (keyCode) {
        // startTracking() is what makes onKeyLongPress fire; without it isLongPress is never set
        // and the Volume Down long-press for settings could not work.
        KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_VOLUME_DOWN -> {
            if (event?.repeatCount == 0) event.startTracking()
            true
        }
        else -> super.onKeyDown(keyCode, event)
    }

    override fun onKeyLongPress(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE) { toggleCall(); return true }
        if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) { openSettings(); return true }
        return super.onKeyLongPress(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent?): Boolean {
        val shortPress = event?.isCanceled == false && (event.flags and KeyEvent.FLAG_LONG_PRESS) == 0
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE) {
            if (shortPress) singleTap()
            return true
        }
        if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            if (shortPress) stopSpeech()
            return true
        }
        return super.onKeyUp(keyCode, event)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        applyConfigIntent(intent)
    }

    /**
     * Debug builds only: set up the glasses from the computer instead of typing on them.
     *   adb shell am start -n com.velaris.air3/.MainActivity \
     *     --es vintos_url http://100.72.225.119:8500 --es vintos_secret '<secret>' \
     *     --es glasses rayneo --es binocular_mirror auto \
     *     --es eyes_url http://<Mac Tailscale IP>:8877 --es eyes_secret '<relay secret>' \
     *     --es eyes_recall on --es eyes_motion off --es voice_out bluetooth
     * Any extra left out keeps its saved value. Release builds ignore these extras, so no
     * other app on the glasses can repoint the house URL.
     */
    private fun applyConfigIntent(intent: Intent?) {
        if (!BuildConfig.DEBUG || intent == null) return
        val keys = listOf("vintos_url", "vintos_secret", "minimax_api_key", "minimax_voice", "glasses", "binocular_mirror",
            "call_lane", "eyes", "eyes_url", "eyes_secret", "eyes_camera", "eyes_recall", "eyes_motion", "voice_out")
        if (keys.none { intent.hasExtra(it) }) return
        lifecycleScope.launch {
            val cur = settingsStore.settings.first()
            settingsStore.saveAll(
                cur.copy(
                    vintosUrl = intent.getStringExtra("vintos_url")?.trim() ?: cur.vintosUrl,
                    vintosSecret = intent.getStringExtra("vintos_secret")?.trim() ?: cur.vintosSecret,
                    minimaxApiKey = intent.getStringExtra("minimax_api_key")?.trim() ?: cur.minimaxApiKey,
                    minimaxVoice = intent.getStringExtra("minimax_voice")?.trim() ?: cur.minimaxVoice,
                    glasses = intent.getStringExtra("glasses")?.trim() ?: cur.glasses,
                    binocularMirror = intent.getStringExtra("binocular_mirror")?.trim() ?: cur.binocularMirror,
                    callLane = intent.getStringExtra("call_lane")?.trim() ?: cur.callLane,
                    eyes = intent.getStringExtra("eyes")?.trim() ?: cur.eyes,
                    eyesUrl = intent.getStringExtra("eyes_url")?.trim() ?: cur.eyesUrl,
                    eyesSecret = intent.getStringExtra("eyes_secret")?.trim() ?: cur.eyesSecret,
                    eyesCamera = intent.getStringExtra("eyes_camera")?.trim() ?: cur.eyesCamera,
                    eyesRecall = intent.getStringExtra("eyes_recall")?.trim() ?: cur.eyesRecall,
                    eyesMotion = intent.getStringExtra("eyes_motion")?.trim() ?: cur.eyesMotion,
                    voiceOut = intent.getStringExtra("voice_out")?.trim() ?: cur.voiceOut,
                )
            )
            Log.i(TAG, "settings updated from launch intent")
        }
    }

    private fun onTempleTap(count: Int) {
        when (count) {
            1 -> singleTap()
            2 -> toggleCall()
            else -> openSettings()
        }
    }

    /** One tap: push-to-talk outside a call; a closer look while his eyes are open. */
    private fun singleTap() {
        val eyes = eyesSession
        when {
            mode.value == "GEMMA" -> toggleListening()
            eyes != null && eyes.live -> { eyes.look(); statusText.value = "taking a closer look" }
        }
    }

    private fun stopSpeech() {
        ttsPlayer.stop()
        if (localCall.active) localCall.stopVoice()
    }

    /** Start or hang up a call on the lane Settings names: his local voice (default) or Grok. */
    private fun toggleCall() {
        if (localCall.active) { localCall.stop(); return }
        if (liveCall.active) { liveCall.stop(); return }
        if (!current.isConfigured) { statusText.value = "configure in settings (URL + secret)"; return }
        if (current.callLane == "grok") { toggleLiveCall(); return }
        if (isListening.value) speechInput.stopListening()
        ttsPlayer.stop(); isProcessing = false
        conversationText.value = ""; partialSpeech.value = ""
        mode.value = "LOCAL"
        if (!current.eyesReady) { beginLocalCall(withEyes = false); return }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
            beginLocalCall(withEyes = true)
        else cameraPermission.launch(Manifest.permission.CAMERA)
    }

    private fun beginLocalCall(withEyes: Boolean) {
        lifecycleScope.launch {
            if (withEyes) {
                statusText.value = "opening his eyes…"
                val eyes = EyesSession(this@MainActivity, lifecycleScope, current.eyesUrl, current.eyesSecret,
                    current.eyesCamera, recall = current.eyesRecall == "on",
                    motion = current.eyesMotion == "on") { s -> runOnUiThread { statusText.value = s } }
                if (eyes.start()) {
                    eyesSession = eyes; localCall.eyes = eyes; mode.value = "EYES"
                } else {
                    localCall.eyes = null   // the call goes ahead on his voice alone; the status says why
                    kotlinx.coroutines.delay(1500)
                }
            }
            val out = AudioRoutes.describe(AudioRoutes.voiceOut(this@MainActivity, current.voiceOut))
            Log.i(TAG, "his voice goes to: $out")
            statusText.value = "his voice: $out"
            localCall.start()
        }
    }

    private fun toggleLiveCall() {
        if (liveCall.active) { liveCall.stop(); return }
        if (isListening.value) speechInput.stopListening()
        ttsPlayer.stop(); isProcessing = false
        mode.value = "LIVE"; conversationText.value = ""; partialSpeech.value = ""
        liveCall.start()
    }

    private fun toggleListening() {
        if (!speechInput.isAvailable && !isListening.value) {
            // No speech service on these glasses (expected without Google services).
            statusText.value = "no speech service here, start a live call instead"
            return
        }
        if (isListening.value) { speechInput.stopListening(); statusText.value = "ready" }
        else { if (isProcessing) { ttsPlayer.stop(); isProcessing = false }; speechInput.startListening(continuous = continuousMode) }
    }

    private fun openSettings() = startActivity(Intent(this, SettingsActivity::class.java))

    override fun onDestroy() {
        super.onDestroy()
        temple.cancel()
        liveCall.stop(); localCall.stop(); eyesSession?.stop(); voicePlayer.stop()
        speechInput.destroy(); ttsPlayer.stop(); house.disconnect()
        releaseRayNeoMic(this, profile.value)
    }
}
