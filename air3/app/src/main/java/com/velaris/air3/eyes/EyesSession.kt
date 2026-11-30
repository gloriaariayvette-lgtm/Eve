package com.velaris.air3.eyes

import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.velaris.air3.voice.CallEyes
import com.velaris.air3.voice.Senses
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean

/**
 * One live stream into his native senses for the length of a call: his eyes and his ears on one
 * timeline, in one native video stream (studio/native_video_server.py, the round-5 code).
 *
 *   camera -> FrameSampler (his own client's budget: 0.5 fps still, 2 fps on change) -> /eyes/frame
 *   mic    -> everything the call's mic hears while it is open (24 kHz) -> 16 kHz packets of about
 *             a second -> /eyes/audio. These are his live-stream ears: the same mind's own audio
 *             projection, on the same clock as the frames. The mic is shut while he speaks.
 *   end of her turn -> /eyes/ask with a speech question, so the service runs its round-5 hearing
 *             pass (he transcribes the last eight seconds he heard, honestly: no words is said as
 *             no words), and with recall on, so his camera memory (camera mamepa + motion organ)
 *             adds what changed in the scene and since when. -> [Senses] for the call's framing.
 *
 * A frame is dropped rather than queued while the previous one is still being sent, so a slow
 * link never turns into a backlog of stale frames. A single tap asks for one detailed look
 * (280 soft tokens instead of 70) on the next frame.
 */
class EyesSession(
    context: Context,
    private val scope: CoroutineScope,
    relayUrl: String,
    relaySecret: String,
    cameraSetting: String,
    /** Ask with his camera memory (the round-5 scored recall path). Needs the service's --mamepa. */
    private val recall: Boolean,
    /** Ask with motion tokens. V2 passed synthetic shapes but failed real film frames (RV2, Nov 30), so leave this off; it needs the service's --motion-reader patch and a reader that passes real frames. */
    private val motion: Boolean = false,
    private val onStatus: (String) -> Unit,
) : CallEyes {

    companion object {
        private const val TAG = "EyesSession"
        private const val FEED = "rayneo-x3-pro"
        private const val AUDIO_PACKET = 16000          // one second at 16 kHz
        private const val MAX_PACKET = 8 * 16000         // the service's per-packet limit
        private const val ANSWER_TOKENS = 32              // the service caps live answers at 32 tokens
        /** Worded as a speech question ("speaking", "said"), so the service's hearing pass runs. */
        const val SIGHT_QUESTION =
            "Gloria has just finished speaking to you. In one or two short sentences, say plainly what you can " +
                "see right now that matters for what she said. If nothing she said concerns what you see, say " +
                "what is in front of you."
        /** The service's own openers when a speech question found no words (round 5). */
        private val NO_WORDS_OPENERS = listOf("I couldn't make out any words.", "I didn't hear anyone speaking.")
    }

    private val client = EyesClient(relayUrl, relaySecret)
    private val sampler = FrameSampler()
    private val camera = EyesCamera(context, cameraSetting, ::decide, ::sendFrame) { msg -> onStatus("eyes: $msg") }
    private val frameInFlight = AtomicBoolean(false)
    private val lookRequested = AtomicBoolean(false)
    @Volatile private var frameFailures = 0
    // Her audio goes out in order through one sender; a Barrier lets a question wait for it.
    private sealed class AudioItem {
        class Packet(val samples: ShortArray, val at: Double) : AudioItem()
        class Barrier(val done: CompletableDeferred<Unit>) : AudioItem()
    }
    private val audioQueue = Channel<AudioItem>(Channel.UNLIMITED)
    private var audioJob: Job? = null
    private val resampler = Resampler24to16()
    private val pending = ArrayList<Short>()
    private var pendingAt: Double? = null
    private var utteranceStart: Double? = null
    private var startedAtMs = 0L
    @Volatile var live = false; private set
    /** True when the service runs his camera memory and the setting asks for it. */
    @Volatile var memory = false; private set
    /** True when the service runs the scored motion reader and the setting asks for it. */
    @Volatile var motionTokens = false; private set

    /** Verify the relay and the checkpoint, open the stream, start the camera. False if anything refused. */
    suspend fun start(): Boolean = withContext(Dispatchers.IO) {
        try {
            val h = client.health()
            if (!h.optBoolean("checkpoint_verified")) { status("eyes: checkpoint not verified"); return@withContext false }
            memory = recall && !h.isNull("camera_mamepa") && h.optString("camera_mamepa").isNotBlank()
            if (recall && !memory) Log.w(TAG, "camera memory is not running on the service; asking without recall")
            motionTokens = motion && h.optBoolean("motion_tokens", false)
            if (motion && !motionTokens) Log.w(TAG, "the motion reader is not running on the service; asking without it")
            client.start(FEED)
            startedAtMs = SystemClock.elapsedRealtime()
            live = true
            audioJob = scope.launch(Dispatchers.IO) {
                for (item in audioQueue) when (item) {
                    is AudioItem.Packet -> postAudio(item.samples, item.at)
                    is AudioItem.Barrier -> item.done.complete(Unit)
                }
            }
            withContext(Dispatchers.Main) { camera.start() }
            true
        } catch (e: EyesError) {
            status(when (e.status) {
                401 -> "eyes: relay refused the secret"
                409 -> "eyes: busy with another stream; it frees itself within 30 s"
                else -> "eyes: ${e.message?.take(60)}"
            })
            false
        } catch (e: Exception) {
            Log.w(TAG, "eyes start: ${e.message}")
            status("eyes: relay unreachable")
            false
        }
    }

    fun stop() {
        live = false
        camera.stop()
        audioQueue.close()
        scope.launch(Dispatchers.IO) { audioJob?.join(); client.finish() }
    }

    private suspend fun reopen() {
        frameFailures = 0
        try {
            client.start(FEED)
            startedAtMs = SystemClock.elapsedRealtime()
            status("eyes reopened")
        } catch (e: Exception) {
            live = false
            status("eyes closed: ${e.message?.take(50)}")
        }
    }

    /** One detailed look on the next frame (a single temple tap during a call). */
    fun look() { lookRequested.set(true) }

    private fun at(ms: Long): Double = ((ms - startedAtMs).coerceAtLeast(0L)) / 1000.0

    private fun decide(small: FloatArray, nowS: Double): Int? {
        if (!live || frameInFlight.get()) return null
        if (lookRequested.getAndSet(false)) { sampler.charge(small, nowS, 280); return 280 }
        return if (sampler.offer(small, nowS) != null) 70 else null
    }

    private fun sendFrame(jpeg: ByteArray, capturedAtMs: Long, softTokens: Int) {
        if (!frameInFlight.compareAndSet(false, true)) return
        scope.launch(Dispatchers.IO) {
            try { client.frame(jpeg, at(capturedAtMs), softTokens); frameFailures = 0 }
            catch (e: EyesError) {
                Log.w(TAG, "frame: ${e.status} ${e.message}")
                // The service ends a stream that went quiet for 30 s (a dropped link, say) and then
                // refuses its frames. After three refusals in a row, open a fresh stream once.
                if (e.status == 400 && ++frameFailures >= 3) reopen()
            } catch (e: Exception) { Log.w(TAG, "frame: ${e.message}") }
            finally { frameInFlight.set(false) }
        }
    }

    override fun onSound(pcm24: ShortArray, capturedAtMs: Long, speaking: Boolean) {
        if (!live) return
        val out = resampler.push(pcm24)
        val ready: AudioItem.Packet? = synchronized(pending) {
            val startAt = pendingAt ?: at(capturedAtMs)
            pendingAt = startAt
            if (speaking && utteranceStart == null) utteranceStart = at(capturedAtMs)
            out.forEach { pending.add(it) }
            if (pending.size >= AUDIO_PACKET) {
                val p = AudioItem.Packet(pending.toShortArray(), startAt)
                pending.clear(); pendingAt = null
                p
            } else null
        }
        if (ready != null) audioQueue.trySend(ready)
    }

    override fun micClosed() {
        // His turn: the mic stops, so the resampler must not join the next sound onto this one.
        resampler.reset()
    }

    override suspend fun senseFor(timeoutMs: Long): Senses? {
        if (!live) return null
        val (rest, restAt, began) = synchronized(pending) {
            val r = Triple(pending.toShortArray(), pendingAt, utteranceStart)
            pending.clear(); pendingAt = null; utteranceStart = null
            r
        }
        return withTimeoutOrNull(timeoutMs) {
            withContext(Dispatchers.IO) {
                if (rest.isNotEmpty() && restAt != null) audioQueue.trySend(AudioItem.Packet(rest, restAt))
                val barrier = CompletableDeferred<Unit>()
                audioQueue.trySend(AudioItem.Barrier(barrier))
                barrier.await()          // every packet of her turn is in before the question
                // With his camera memory on, the memory picks the view (from the current scene's onset), as
                // in the scored recall path; a fixed recent-seconds view would cut that short. Without it,
                // the view is her turn plus a few seconds.
                val now = at(SystemClock.elapsedRealtime())
                val window = if (memory) null else ((now - (began ?: now)) + 4.0).coerceIn(6.0, 40.0)
                try {
                    toSenses(client.ask(SIGHT_QUESTION, ANSWER_TOKENS, window, recall = memory, motion = motionTokens))
                } catch (e: EyesError) {
                    Log.w(TAG, "ask: ${e.status} ${e.message}"); null
                }
            }
        }
    }

    /** The answer split into what he sees and what his ears heard, as the service reports them. */
    private fun toSenses(a: org.json.JSONObject): Senses? {
        var sight = a.optString("text").trim()
        val noWords = a.optBoolean("no_speech_captured", false)
        for (opener in NO_WORDS_OPENERS) if (sight.startsWith(opener)) sight = sight.removePrefix(opener).trim()
        val heard = if (a.isNull("transcript")) "" else a.optString("transcript").trim()
        if (sight.isBlank() && heard.isBlank() && !noWords) return null
        return Senses(sight.ifBlank { null }, heard.ifBlank { null }, noWords, memory)
    }

    private fun postAudio(samples: ShortArray, startAt: Double) {
        var offset = 0
        while (offset < samples.size) {
            val n = minOf(MAX_PACKET, samples.size - offset)
            val bytes = ByteBuffer.allocate(n * 2).order(ByteOrder.LITTLE_ENDIAN)
            for (i in offset until offset + n) bytes.putShort(samples[i])
            try { client.audio(bytes.array(), startAt + offset / 16000.0) }
            catch (e: Exception) { Log.w(TAG, "audio: ${e.message}") }
            offset += n
        }
    }

    private suspend fun status(s: String) = withContext(Dispatchers.Main) { onStatus(s) }
}
