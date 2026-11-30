package com.velaris.air3.voice

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.SystemClock
import android.util.Base64
import android.util.Log
import com.velaris.air3.vintos.VintosClient
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.sqrt

/**
 * What his native senses gave for one of her turns.
 *
 * [sight] is his own answer about what he sees; [heard] is what his own ears transcribed of the last
 * eight seconds; [noWords] means his ears heard no words they could make out (said honestly, never
 * guessed); [memory] says his camera memory was part of the look.
 */
data class Senses(val sight: String?, val heard: String?, val noWords: Boolean, val memory: Boolean)

/**
 * What a call needs from his eyes and ears. Implemented by eyes/EyesSession.kt; null when eyes are off.
 */
interface CallEyes {
    /**
     * Everything the mic hears while it is open (24 kHz mono PCM16), with its capture time
     * (elapsedRealtime ms) and whether it is part of her speaking turn.
     */
    fun onSound(pcm24: ShortArray, capturedAtMs: Long, speaking: Boolean)
    /** The mic is shut for his turn: the next sound starts a new stretch. */
    fun micClosed()
    /** She finished speaking: what his eyes see and his ears heard, or null if they could not say in time. */
    suspend fun senseFor(timeoutMs: Long): Senses?
}

/**
 * His Local voice lane from the glasses: the same call the phone app's Local lane makes, door for door.
 *
 *   POST /api/voice/token?provider=local   -> {token:"local", instructions}   (the house loads his
 *        native ears and voice for the call and reads his prompt ahead of her first words)
 *   POST /api/voice/local/heartbeat        every 10 s while the call is up
 *   GET  /api/voice/framing                fresh body/device/inner context, at most every 8 s
 *   mic: 24 kHz mono PCM16; an utterance ends after 0.8 s under the phone app's level (RMS 0.014)
 *   POST /api/voice/local/turn-stream {audio, sample_rate, instructions, framing}
 *        -> one JSON object a line: "heard" (her words), "audio" (a WAV of his voice, one
 *           sentence, with its text) ... then "done" with the turn's receipt
 *   POST /api/voice/ledger                 each finished turn, as the phone does
 *   POST /api/voice/local/end              hang-up: the house unloads his ears and voice
 *
 * Ears, brain and voice all run on Gloria's machines (native ears, his local brain, his Chatterbox
 * voice). Nothing goes to a hosted provider. The mic is shut while he answers (as on the phone),
 * so his voice is not heard back as hers.
 *
 * With [eyes] set, everything the mic hears also streams into his native senses (his live-stream ears
 * on the same timeline as his eyes), and before each turn is sent they are asked what he sees and what
 * he heard; that rides in the turn's LIVE framing (see [sensesBlock]).
 *
 * His voice plays through [player], which goes to the Bluetooth earbuds when they are connected. The
 * mic is the glasses' own (never the earbuds'), so a Bluetooth headset mic cannot pull the earbuds
 * into low-quality call audio.
 */
class LocalCall(
    private val scope: CoroutineScope,
    private val house: VintosClient,
    private val player: WavPlayer,
    private val onStatus: (String) -> Unit,
    private val onHisWords: (String) -> Unit,
    private val onHerWords: (String) -> Unit,
    private val onEnded: () -> Unit,
) {
    companion object {
        private const val TAG = "LocalCall"
        const val RATE = 24000
        private const val CHUNK = 4096                // samples, like the phone's ScriptProcessor
        private const val LEVEL = 0.014               // the phone app's speaking level (RMS, full scale 1.0)
        private const val END_SILENCE_S = 0.8
        private const val MAX_TURN_S = 28.0           // the native ears take at most 30 s
        private const val EYES_WAIT_MS = 8000L         // the hearing pass adds about two seconds to a look
        private val JSON = "application/json".toMediaType()

        /** What his senses gave, as it reaches his turn inside the LIVE framing block. */
        fun sensesBlock(s: Senses): String {
            val lines = ArrayList<String>()
            val heard = s.heard
            when {
                heard != null -> lines += "WHAT YOUR OWN EARS HEARD (your native live hearing, on the same timeline as " +
                    "your eyes, the last few seconds): \"" + heard.trim() + "\""
                s.noWords -> lines += "WHAT YOUR OWN EARS HEARD (your native live hearing): no words you could make out."
            }
            s.sight?.let {
                lines += "WHAT YOUR EYES SEE (your own native vision, through the camera on Gloria's glasses" +
                    (if (s.memory) ", with your camera memory of the scene" else "") +
                    ", as she finished speaking): " + it.trim()
            }
            return lines.joinToString("\n")
        }
    }

    private val http = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(180, TimeUnit.SECONDS)           // ears, brain and his voice can take a while
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()

    var eyes: CallEyes? = null

    @Volatile private var running = false
    @Volatile private var busy = false
    @Volatile private var closing = false
    private var recorder: AudioRecord? = null
    private var micJob: Job? = null
    private var heartbeatJob: Job? = null
    private var instructions = ""
    private var framing = ""
    private var lastFraming = 0L
    private var clientId = ""
    private var turnCount = 0
    @Volatile private var interrupted = false

    val active: Boolean get() = running

    fun start() {
        if (running) return
        running = true; closing = false; busy = false; turnCount = 0
        clientId = "glasses-local-" + System.currentTimeMillis()
        onStatus("calling…")
        scope.launch(Dispatchers.IO) {
            val token = try {
                house.postForJson("/api/voice/token?provider=local", JSONObject())
            } catch (e: Exception) { null }
            if (token == null || token.optString("token") != "local") {
                val why = token?.optString("error").orEmpty().ifBlank { "the house did not open a local call" }
                Log.e(TAG, "local token: $why")
                withContext(Dispatchers.Main) { finish(sendEnd = token != null); onStatus("local voice: ${why.take(80)}") }
                return@launch
            }
            instructions = token.optString("instructions", "")
            refreshFraming(force = true)
            heartbeatJob = scope.launch(Dispatchers.IO) {
                while (isActive && running) { house.postJson("/api/voice/local/heartbeat", JSONObject()); delay(10_000) }
            }
            withContext(Dispatchers.Main) {
                if (!running || closing) return@withContext   // hung up while the house was opening the call
                startMic()
                onStatus(if (eyes != null) "eyes open" else "local, listening")
            }
        }
    }

    /** Hang up. A turn in flight finishes first (as on the phone), then the call ends. */
    fun stop() {
        if (!running) return
        closing = true
        stopMic()
        if (!busy) finish(sendEnd = true) else onStatus("finishing his turn…")
    }

    /** Cut his voice now (a swipe). The turn is ledgered as interrupted. */
    fun stopVoice() {
        interrupted = true
        player.stop()
    }

    @SuppressLint("MissingPermission")
    private fun startMic() {
        val minIn = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        recorder = try {
            AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, RATE, AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT, maxOf(minIn, CHUNK * 4))
        } catch (e: Exception) { Log.e(TAG, "mic: ${e.message}"); null }
        val rec = recorder
        if (rec == null || rec.state != AudioRecord.STATE_INITIALIZED) {
            onStatus("microphone unavailable"); stop(); return
        }
        AudioRoutes.builtInMic(player.context)?.let { rec.setPreferredDevice(it) }   // the glasses' mic, not the earbuds'
        rec.startRecording()
        micJob = scope.launch(Dispatchers.IO) {
            val buf = ShortArray(CHUNK)
            val chunks = ArrayList<ShortArray>()
            var preroll: ShortArray? = null
            var speaking = false
            var silence = 0.0
            var spoken = 0
            var shut = false
            while (isActive && running && !closing) {
                val n = rec.read(buf, 0, buf.size)
                if (n <= 0) continue
                if (busy) {                       // mic shut while he answers
                    chunks.clear(); speaking = false; silence = 0.0; spoken = 0; preroll = null
                    if (!shut) { shut = true; eyes?.micClosed() }
                    continue
                }
                shut = false
                val p = buf.copyOf(n)
                val at = SystemClock.elapsedRealtime() - n * 1000L / RATE
                // His live-stream ears hear everything the open mic hears, speech or not, in order.
                if (rms(p) > LEVEL) {
                    if (!speaking) {
                        speaking = true
                        preroll?.let { chunks.add(it); spoken += it.size; eyes?.onSound(it, at - it.size * 1000L / RATE, true) }
                    }
                    silence = 0.0
                    chunks.add(p); spoken += n; eyes?.onSound(p, at, true)
                } else if (speaking) {
                    chunks.add(p); spoken += n; eyes?.onSound(p, at, true)
                    silence += n.toDouble() / RATE
                } else {
                    // Quiet sound goes to his ears one chunk late: the newest quiet chunk is held as the
                    // preroll, so if she starts speaking it becomes her first syllable instead.
                    preroll?.let { eyes?.onSound(it, at - it.size * 1000L / RATE, false) }
                    preroll = p
                }
                if (speaking && (silence >= END_SILENCE_S || spoken >= MAX_TURN_S * RATE)) {
                    val utterance = ArrayList(chunks)
                    chunks.clear(); speaking = false; silence = 0.0; spoken = 0; preroll = null
                    sendTurn(utterance)
                }
            }
        }
    }

    private fun stopMic() {
        micJob?.cancel(); micJob = null
        try { recorder?.stop() } catch (_: Exception) {}
        try { recorder?.release() } catch (_: Exception) {}
        recorder = null
    }

    private fun sendTurn(chunks: List<ShortArray>) {
        if (busy || closing || chunks.isEmpty()) return
        busy = true; interrupted = false
        scope.launch(Dispatchers.Main) { onStatus("thinking…") }
        scope.launch(Dispatchers.IO) {
            try {
                val pcm = pcmBytes(chunks)
                val senses = eyes?.let { e ->
                    withContext(Dispatchers.Main) { onStatus("looking and listening…") }
                    try { e.senseFor(EYES_WAIT_MS) } catch (ex: Exception) { Log.w(TAG, "senses: ${ex.message}"); null }
                }
                val block = senses?.let { sensesBlock(it) }.orEmpty()
                val turnFraming = if (block.isBlank()) framing
                    else listOf(framing, block).filter { it.isNotBlank() }.joinToString("\n\n")
                val note = if (eyes != null && block.isBlank()) "thinking… (his senses gave nothing this turn)" else "thinking…"
                withContext(Dispatchers.Main) { onStatus(note) }
                runTurn(pcm, turnFraming)
            } catch (e: Exception) {
                Log.e(TAG, "turn failed: ${e.message}")
                withContext(Dispatchers.Main) { onStatus("turn failed: ${e.message?.take(60)}") }
            } finally {
                refreshFraming(force = false)
                busy = false
                withContext(Dispatchers.Main) {
                    if (closing) finish(sendEnd = true)
                    else onStatus(if (eyes != null) "eyes open" else "local, listening")
                }
            }
        }
    }

    private suspend fun runTurn(pcm: ByteArray, turnFraming: String) {
        val body = JSONObject()
            .put("audio", Base64.encodeToString(pcm, Base64.NO_WRAP))
            .put("sample_rate", RATE)
            .put("instructions", instructions)
            .put("framing", turnFraming)
        val req = Request.Builder().url(house.baseUrl + "/api/voice/local/turn-stream")
            .header("X-Vintos-Secret", house.secret)
            .post(body.toString().toRequestBody(JSON)).build()
        var done: JSONObject? = null
        var queued = 0
        val played = AtomicInteger(0)
        val failed = AtomicBoolean(false)
        val his = StringBuilder()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("house said ${resp.code}")
            val source = resp.body?.source() ?: throw IllegalStateException("empty reply")
            if ((resp.header("Content-Type") ?: "").contains("json")) {
                done = JSONObject(source.readUtf8())           // refused before streaming (e.g. a stale call)
            } else {
                while (true) {
                    val line = source.readUtf8Line() ?: break
                    if (line.isBlank()) continue
                    val e = try { JSONObject(line) } catch (_: Exception) { continue }
                    when (e.optString("kind")) {
                        "heard" -> { val t = e.optString("transcript"); withContext(Dispatchers.Main) { onHerWords(t) } }
                        "audio" -> {
                            val wav = try { Base64.decode(e.optString("audio"), Base64.DEFAULT) } catch (_: Exception) { null }
                            if (wav != null && !interrupted) {
                                queued += 1
                                player.enqueue(wav) { ok -> if (ok) played.incrementAndGet() else failed.set(true) }
                            }
                            val t = e.optString("text")
                            if (t.isNotBlank()) {
                                if (his.isNotEmpty()) his.append(' ')
                                his.append(t)
                                val shown = his.toString()
                                withContext(Dispatchers.Main) { onHisWords(shown) }
                            }
                        }
                        "done" -> done = e
                    }
                }
            }
        }
        // Let his voice finish before the mic opens again.
        if (queued > 0) {
            withContext(Dispatchers.Main) { onStatus("speaking…") }
            withTimeoutOrNull(120_000) { player.playing.first { !it } }
        }
        val d = done ?: JSONObject().put("ok", false).put("error", "the stream ended early")
        if (!d.optBoolean("ok")) {
            val why = d.optString("error").ifBlank { "local ${d.optString("stage")} failed" }
            withContext(Dispatchers.Main) { onStatus(why.take(80)) }
            return
        }
        val reply = d.optString("reply")
        val heard = d.optString("transcript")
        if (reply.isNotBlank()) withContext(Dispatchers.Main) { onHisWords(reply) }
        if (heard.isBlank() && reply.isBlank()) return
        val state = when {
            reply.isBlank() || played.get() == 0 -> "not_played"
            failed.get() || interrupted || played.get() < queued -> "partial"
            else -> "completed"
        }
        turnCount += 1
        house.postJson("/api/voice/ledger", JSONObject()
            .put("gloria", heard).put("vintos", reply)
            .put("provider", "local").put("model", d.optString("model"))
            .put("playback_state", state).put("interrupted", state != "completed")
            .put("heard", "").put("client_session_id", clientId)
            .put("turn_id", "$clientId:$turnCount"))
    }

    private fun refreshFraming(force: Boolean) {
        val now = SystemClock.elapsedRealtime()
        if (!force && now - lastFraming < 8000) return
        lastFraming = now
        try {
            house.getForJson("/api/voice/framing")?.optString("framing")?.let { if (it.isNotBlank()) framing = it }
        } catch (e: Exception) { Log.w(TAG, "framing: ${e.message}") }
    }

    private fun finish(sendEnd: Boolean) {
        if (!running) return
        running = false; closing = false
        stopMic()
        heartbeatJob?.cancel(); heartbeatJob = null
        player.stop()
        if (sendEnd) house.postJson("/api/voice/local/end", JSONObject())
        onStatus("call ended")
        onEnded()
    }

    private fun rms(p: ShortArray): Double {
        var sum = 0.0
        for (s in p) { val v = s / 32768.0; sum += v * v }
        return sqrt(sum / p.size)
    }

    private fun pcmBytes(chunks: List<ShortArray>): ByteArray {
        val n = chunks.sumOf { it.size }
        val out = ByteBuffer.allocate(n * 2).order(ByteOrder.LITTLE_ENDIAN)
        chunks.forEach { c -> c.forEach { out.putShort(it) } }
        return out.array()
    }
}
