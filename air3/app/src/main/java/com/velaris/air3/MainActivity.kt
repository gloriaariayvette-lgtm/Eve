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
import com.velaris.air3.voice.SpeechInput
import com.velaris.air3.voice.TtsPlayer
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Vintos Air3 — Main activity. Two doors into the same house:
 *
 *   GEMMA (default)  Voice In (4 mics) → SpeechRecognizer → text
 *                    → POST /api/avatar/chat (his full avatar-chat structure, answered by
 *                      the shim = Gemma by Gloria's cost rule) → reply on HUD → MiniMax TTS
 *   LIVE (on demand) POST /api/voice/token → Grok Realtime (voice lux, server VAD) —
 *                    the exact call the phone app makes; the house assembles his
 *                    instructions (subconscious, pressure, felt, device, WAL, ledger).
 *
 * Controls, volume keys (INMO Air3):
 *   Volume Up tap          toggle push-to-talk (GEMMA)
 *   Volume Up long-press   start / hang up a LIVE call
 *   Volume Down tap        stop current speech
 *   Volume Down long-press settings
 *
 * Controls, temple touchpad (RayNeo X3 Pro / X2, and any pad that sends touch events):
 *   single tap             toggle push-to-talk (GEMMA)
 *   double tap             start / hang up a LIVE call
 *   triple tap             settings
 *   swipe either way       stop current speech
 *   (long press is reserved by RayNeo's system, so it is not used)
 */
class MainActivity : ComponentActivity() {

    companion object { private const val TAG = "MainActivity" }

    private lateinit var house: VintosClient
    private lateinit var speechInput: SpeechInput
    private lateinit var ttsPlayer: TtsPlayer
    private lateinit var settingsStore: SettingsStore
    private lateinit var liveCall: LiveCall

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
        onSwipe = { ttsPlayer.stop() },
    )

    private var isProcessing = false
    private var continuousMode = false

    private val micPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) speechInput.initialize()
        else Toast.makeText(this, "Microphone permission required for voice", Toast.LENGTH_LONG).show()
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

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED)
            speechInput.initialize()
        else micPermission.launch(Manifest.permission.RECORD_AUDIO)

        applyConfigIntent(intent)

        speechInput.onSpeechResult { text -> lifecycleScope.launch { handleUserSpeech(text) } }

        lifecycleScope.launch {
            settingsStore.settings.collectLatest { settings ->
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
        if (isProcessing || mode.value == "LIVE") return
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
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE) { toggleLiveCall(); return true }
        if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) { openSettings(); return true }
        return super.onKeyLongPress(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent?): Boolean {
        val shortPress = event?.isCanceled == false && (event.flags and KeyEvent.FLAG_LONG_PRESS) == 0
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE) {
            if (shortPress && mode.value == "GEMMA") toggleListening()
            return true
        }
        if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            if (shortPress) ttsPlayer.stop()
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
     *     --es glasses rayneo --es binocular_mirror auto
     * Any extra left out keeps its saved value. Release builds ignore these extras, so no
     * other app on the glasses can repoint the house URL.
     */
    private fun applyConfigIntent(intent: Intent?) {
        if (!BuildConfig.DEBUG || intent == null) return
        val keys = listOf("vintos_url", "vintos_secret", "minimax_api_key", "minimax_voice", "glasses", "binocular_mirror")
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
                )
            )
            Log.i(TAG, "settings updated from launch intent")
        }
    }

    private fun onTempleTap(count: Int) {
        when (count) {
            1 -> { if (mode.value == "GEMMA") toggleListening() }
            2 -> toggleLiveCall()
            else -> openSettings()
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
        liveCall.stop(); speechInput.destroy(); ttsPlayer.stop(); house.disconnect()
        releaseRayNeoMic(this, profile.value)
    }
}
