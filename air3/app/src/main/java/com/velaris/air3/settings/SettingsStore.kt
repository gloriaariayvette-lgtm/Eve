package com.velaris.air3.settings

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/**
 * Persistent settings for the Vintos Air3 app.
 *
 * Stores: Vintos house URL, the app secret (X-Vintos-Secret), MiniMax TTS key
 * and voice for the Gemma (text) path, the call lane, the eyes relay, and preferences.
 */

private val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "vintos_settings")

class SettingsStore(private val context: Context) {

    companion object {
        const val DEFAULT_URL = "http://100.72.225.119:8500"   // Aegis over Tailscale
        val VINTOS_URL = stringPreferencesKey("vintos_url")
        val VINTOS_SECRET = stringPreferencesKey("vintos_secret")
        val MINIMAX_API_KEY = stringPreferencesKey("minimax_api_key")
        val MINIMAX_VOICE = stringPreferencesKey("minimax_voice")
        val CONTINUOUS_LISTEN = booleanPreferencesKey("continuous_listen")
        val GLASSES = stringPreferencesKey("glasses")              // auto | inmo | rayneo
        val MIRROR = stringPreferencesKey("binocular_mirror")      // auto | on | off
        val CALL_LANE = stringPreferencesKey("call_lane")          // local | grok
        val EYES = stringPreferencesKey("eyes")                    // on | off
        val EYES_URL = stringPreferencesKey("eyes_url")            // the eyes relay on the Mac
        val EYES_SECRET = stringPreferencesKey("eyes_secret")
        val EYES_CAMERA = stringPreferencesKey("eyes_camera")      // auto | a Camera2 id
        val EYES_RECALL = stringPreferencesKey("eyes_recall")      // on | off: his camera memory in each look
        val EYES_MOTION = stringPreferencesKey("eyes_motion")      // off | on: motion tokens in each look (opt-in)
        val VOICE_OUT = stringPreferencesKey("voice_out")          // bluetooth | glasses
    }

    data class Settings(
        val vintosUrl: String = DEFAULT_URL,
        val vintosSecret: String = "",
        val minimaxApiKey: String = "",
        val minimaxVoice: String = "Wise_Woman",
        val continuousListen: Boolean = false,
        val glasses: String = "auto",
        val binocularMirror: String = "auto",
        /** Which voice a call uses: his local lane (native ears, local brain, Chatterbox) or Grok Realtime. */
        val callLane: String = "local",
        val eyes: String = "on",
        val eyesUrl: String = "",
        val eyesSecret: String = "",
        val eyesCamera: String = "auto",
        /** Each look asks with his camera memory (round-5 recall); needs the service started with --mamepa. */
        val eyesRecall: String = "on",
        val eyesMotion: String = "off",
        /** Where his voice plays in a local call: Bluetooth earbuds when connected, or the glasses' speakers. */
        val voiceOut: String = "bluetooth",
    ) {
        /** The house refuses avatar chat and live calls without the secret. */
        val isConfigured: Boolean
            get() = vintosUrl.isNotBlank() && vintosSecret.isNotBlank()

        /** Eyes stream during local calls when switched on and the relay is set up. */
        val eyesReady: Boolean
            get() = eyes == "on" && eyesUrl.isNotBlank() && eyesSecret.isNotBlank()
    }

    val settings: Flow<Settings> = context.dataStore.data.map { prefs ->
        Settings(
            vintosUrl = prefs[VINTOS_URL] ?: DEFAULT_URL,
            vintosSecret = prefs[VINTOS_SECRET] ?: "",
            minimaxApiKey = prefs[MINIMAX_API_KEY] ?: "",
            minimaxVoice = prefs[MINIMAX_VOICE] ?: "Wise_Woman",
            continuousListen = prefs[CONTINUOUS_LISTEN] ?: false,
            glasses = prefs[GLASSES] ?: "auto",
            binocularMirror = prefs[MIRROR] ?: "auto",
            callLane = prefs[CALL_LANE] ?: "local",
            eyes = prefs[EYES] ?: "on",
            eyesUrl = prefs[EYES_URL] ?: "",
            eyesSecret = prefs[EYES_SECRET] ?: "",
            eyesCamera = prefs[EYES_CAMERA] ?: "auto",
            eyesRecall = prefs[EYES_RECALL] ?: "on",
            eyesMotion = prefs[EYES_MOTION] ?: "off",
            voiceOut = prefs[VOICE_OUT] ?: "bluetooth",
        )
    }

    suspend fun saveAll(settings: Settings) {
        context.dataStore.edit { prefs ->
            prefs[VINTOS_URL] = settings.vintosUrl
            prefs[VINTOS_SECRET] = settings.vintosSecret
            prefs[MINIMAX_API_KEY] = settings.minimaxApiKey
            prefs[MINIMAX_VOICE] = settings.minimaxVoice
            prefs[CONTINUOUS_LISTEN] = settings.continuousListen
            prefs[GLASSES] = settings.glasses
            prefs[MIRROR] = settings.binocularMirror
            prefs[CALL_LANE] = settings.callLane
            prefs[EYES] = settings.eyes
            prefs[EYES_URL] = settings.eyesUrl
            prefs[EYES_SECRET] = settings.eyesSecret
            prefs[EYES_CAMERA] = settings.eyesCamera
            prefs[EYES_RECALL] = settings.eyesRecall
            prefs[EYES_MOTION] = settings.eyesMotion
            prefs[VOICE_OUT] = settings.voiceOut
        }
    }
}
