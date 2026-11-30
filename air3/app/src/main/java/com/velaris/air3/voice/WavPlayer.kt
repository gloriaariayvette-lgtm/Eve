package com.velaris.air3.voice

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Plays his voice as the house sends it on the Local lane: one WAV per sentence, back to back,
 * in order (the phone app's playWav queue). Each clip is played whole before the next starts.
 *
 * stop() drops what is queued and cuts the clip that is playing; clips enqueued after stop()
 * play normally.
 */
class WavPlayer(scope: CoroutineScope) {

    companion object { private const val TAG = "WavPlayer" }

    /** One parsed clip: 16-bit little-endian PCM, interleaved. */
    class Clip(val sampleRate: Int, val channels: Int, val pcm16: ByteArray)

    private class Item(val generation: Int, val clip: Clip, val done: (Boolean) -> Unit)

    private val queue = Channel<Item>(Channel.UNLIMITED)
    @Volatile private var generation = 0
    @Volatile private var current: AudioTrack? = null
    @Volatile private var pending = 0

    private val _playing = MutableStateFlow(false)
    /** True from the first queued clip until the queue is empty and the last clip has finished. */
    val playing: StateFlow<Boolean> = _playing

    init {
        scope.launch(Dispatchers.IO) {
            for (item in queue) {
                val played = if (item.generation == generation) playClip(item) else false
                item.done(played)
                synchronized(this@WavPlayer) {
                    pending -= 1
                    if (pending <= 0) { pending = 0; _playing.value = false }
                }
            }
        }
    }

    /** Queue one WAV. [done] gets true if it played to the end, false if it was cut or unreadable. */
    fun enqueue(wav: ByteArray, done: (Boolean) -> Unit = {}) {
        val clip = parse(wav)
        if (clip == null) { Log.w(TAG, "not a playable WAV (${wav.size} bytes)"); done(false); return }
        synchronized(this) { pending += 1; _playing.value = true }
        queue.trySend(Item(generation, clip, done))
    }

    fun stop() {
        generation += 1
        try { current?.pause(); current?.flush(); current?.stop() } catch (_: Exception) {}
    }

    private suspend fun playClip(item: Item): Boolean {
        val clip = item.clip
        val frames = clip.pcm16.size / (2 * clip.channels)
        if (frames == 0) return true
        val mask = if (clip.channels == 2) AudioFormat.CHANNEL_OUT_STEREO else AudioFormat.CHANNEL_OUT_MONO
        val track = try {
            AudioTrack.Builder()
                .setAudioAttributes(AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                .setAudioFormat(AudioFormat.Builder().setSampleRate(clip.sampleRate)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT).setChannelMask(mask).build())
                .setBufferSizeInBytes(clip.pcm16.size)
                .setTransferMode(AudioTrack.MODE_STATIC).build()
        } catch (e: Exception) { Log.e(TAG, "AudioTrack failed: ${e.message}"); return false }
        return try {
            track.write(clip.pcm16, 0, clip.pcm16.size)
            current = track
            track.play()
            // Wait until the whole clip has left the speaker, so the mic is not reopened on his voice.
            val limitMs = frames * 1000L / clip.sampleRate + 1500
            var waited = 0L
            while (track.playbackHeadPosition < frames && waited < limitMs) {
                if (item.generation != generation) return false
                delay(20); waited += 20
            }
            item.generation == generation
        } finally {
            current = null
            try { track.stop() } catch (_: Exception) {}
            track.release()
        }
    }

    /** RIFF/WAVE with PCM 16-bit, or 32-bit float (converted to 16-bit). Null for anything else. */
    fun parse(wav: ByteArray): Clip? {
        if (wav.size < 44 || String(wav, 0, 4, Charsets.US_ASCII) != "RIFF" ||
            String(wav, 8, 4, Charsets.US_ASCII) != "WAVE") return null
        val b = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN)
        var pos = 12
        var format = 0; var channels = 0; var rate = 0; var bits = 0
        while (pos + 8 <= wav.size) {
            val id = String(wav, pos, 4, Charsets.US_ASCII)
            val size = b.getInt(pos + 4)
            val body = pos + 8
            if (size < 0 || body > wav.size) return null
            if (id == "fmt " && size >= 16) {
                format = b.getShort(body).toInt() and 0xffff
                channels = b.getShort(body + 2).toInt()
                rate = b.getInt(body + 4)
                bits = b.getShort(body + 14).toInt()
                if (format == 0xFFFE && size >= 26) format = b.getShort(body + 24).toInt() and 0xffff  // extensible
            } else if (id == "data") {
                if (channels !in 1..2 || rate <= 0) return null
                val end = minOf(wav.size, body + size)   // some writers leave the size open
                return when {
                    format == 1 && bits == 16 -> Clip(rate, channels, wav.copyOfRange(body, end - ((end - body) % 2)))
                    format == 3 && bits == 32 -> {
                        val n = (end - body) / 4
                        val out = ByteBuffer.allocate(n * 2).order(ByteOrder.LITTLE_ENDIAN)
                        for (i in 0 until n) {
                            val v = b.getFloat(body + i * 4).coerceIn(-1f, 1f)
                            out.putShort((v * 32767f).toInt().toShort())
                        }
                        Clip(rate, channels, out.array())
                    }
                    else -> null
                }
            }
            pos = body + size + (size and 1)   // chunks are word-aligned
        }
        return null
    }
}
