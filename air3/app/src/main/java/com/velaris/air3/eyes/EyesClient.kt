package com.velaris.air3.eyes

import android.util.Base64
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.TimeUnit

class EyesError(val status: Int, message: String) : Exception(message)

/**
 * The eyes relay on the Mac (relay/eyes_relay.py), which stands in front of his native video
 * service. Every call carries X-Eyes-Secret. All calls block: use them off the main thread.
 *
 *   GET  /eyes/health   the relay checks the service against the frozen checkpoint
 *   POST /eyes/start    {feed}                            -> {session_id}
 *   POST /eyes/frame    {session_id, at, image, soft_tokens}
 *   POST /eyes/audio    {session_id, at, audio}           (16 kHz mono PCM16, at most 8 s)
 *   POST /eyes/ask      {session_id, question, max_tokens, recent_seconds, recall}
 *                       -> {text, transcript, no_speech_captured, ...}
 *   POST /eyes/finish | /eyes/abort {session_id}
 *
 * `at` is seconds since the stream started, on the glasses' own clock.
 */
class EyesClient(baseUrl: String, private val secret: String) {

    private val base = baseUrl.trimEnd('/')
    private val json = "application/json".toMediaType()
    private val http = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .build()

    var sessionId: String? = null; private set

    private fun call(path: String, body: JSONObject?): JSONObject {
        val b = Request.Builder().url(base + path).header("X-Eyes-Secret", secret)
        if (body == null) b.get() else b.post(body.toString().toRequestBody(json))
        http.newCall(b.build()).execute().use { resp ->
            val text = resp.body?.string() ?: ""
            val parsed = try { JSONObject(text) } catch (_: Exception) { JSONObject() }
            if (!resp.isSuccessful) throw EyesError(resp.code, parsed.optString("error").ifBlank { "relay said ${resp.code}" })
            return parsed
        }
    }

    fun health(): JSONObject = call("/eyes/health", null)

    fun start(feed: String): String {
        val id = call("/eyes/start", JSONObject().put("feed", feed)).getString("session_id")
        sessionId = id
        return id
    }

    private fun sid(): String = sessionId ?: throw EyesError(0, "no stream")

    fun frame(jpeg: ByteArray, at: Double, softTokens: Int): JSONObject =
        call("/eyes/frame", JSONObject().put("session_id", sid()).put("at", at)
            .put("image", Base64.encodeToString(jpeg, Base64.NO_WRAP)).put("soft_tokens", softTokens))

    fun audio(pcm16k: ByteArray, at: Double): JSONObject =
        call("/eyes/audio", JSONObject().put("session_id", sid()).put("at", at)
            .put("audio", Base64.encodeToString(pcm16k, Base64.NO_WRAP)))

    fun ask(question: String, maxTokens: Int, recentSeconds: Double?, recall: Boolean = false,
            motion: Boolean = false): JSONObject {
        val body = JSONObject().put("session_id", sid()).put("question", question).put("max_tokens", maxTokens)
        if (recentSeconds != null) body.put("recent_seconds", recentSeconds)
        if (recall) body.put("recall", true)
        if (motion) body.put("motion_tokens", true)
        return call("/eyes/ask", body)
    }

    fun finish() {
        val id = sessionId ?: return
        sessionId = null
        try { call("/eyes/finish", JSONObject().put("session_id", id)) }
        catch (_: Exception) { try { call("/eyes/abort", JSONObject().put("session_id", id)) } catch (_: Exception) {} }
    }
}
