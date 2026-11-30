package com.velaris.air3.eyes

import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.velaris.air3.voice.CallEyes
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean

/**
 * One live stream into his eyes for the length of a call.
 *
 *   camera  -> FrameSampler (his own client's budget: 0.5 fps still, 2 fps on change) -> /eyes/frame
 *   her speech (24 kHz from the call's mic) -> 16 kHz packets of about a second -> /eyes/audio,
 *              so her words sit on the same timeline as what he sees
 *   end of her turn -> /eyes/ask: what he sees that bears on what she said -> the call's framing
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
    private val onStatus: (String) -> Unit,
) : CallEyes {

    companion object {
        private const val TAG = "EyesSession"
        private const val FEED = "rayneo-x3-pro"
        private const val AUDIO_PACKET = 16000          // one second at 16 kHz
        private const val MAX_PACKET = 8 * 16000         // the service's per-packet limit
        const val SIGHT_QUESTION =
            "Gloria has just finished speaking to you. In one or two short sentences, say plainly what you can " +
                "see right now that matters for what she said. If nothing she said concerns what you see, say " +
                "what is in front of you."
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

    /** Verify the relay and the checkpoint, open the stream, start the camera. False if anything refused. */
    suspend fun start(): Boolean = withContext(Dispatchers.IO) {
        try {
            val h = client.health()
            if (!h.optBoolean("checkpoint_verified")) { status("eyes: checkpoint not verified"); return@withContext false }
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

    override fun onSpeech(pcm24: ShortArray, capturedAtMs: Long) {
        if (!live) return
        val out = resampler.push(pcm24)
        val ready: AudioItem.Packet? = synchronized(pending) {
            val startAt = pendingAt ?: at(capturedAtMs)
            pendingAt = startAt
            if (utteranceStart == null) utteranceStart = startAt
            out.forEach { pending.add(it) }
            if (pending.size >= AUDIO_PACKET) {
                val p = AudioItem.Packet(pending.toShortArray(), startAt)
                pending.clear(); pendingAt = null
                p
            } else null
        }
        if (ready != null) audioQueue.trySend(ready)
    }

    override suspend fun sightFor(timeoutMs: Long): String? {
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
                val now = at(SystemClock.elapsedRealtime())
                val window = ((now - (began ?: now)) + 4.0).coerceIn(6.0, 40.0)
                try {
                    client.ask(SIGHT_QUESTION, 80, window).optString("text").trim().ifBlank { null }
                } catch (e: EyesError) {
                    Log.w(TAG, "ask: ${e.status} ${e.message}"); null
                }
            }
        }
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
