package com.velaris.air3.eyes

import java.nio.ByteBuffer
import kotlin.math.abs

/**
 * Which camera frames go to his eyes: a port of AdaptiveSampler in Vintos-main's
 * scripts/native_video.py, with the same defaults, so the glasses spend his visual budget the way
 * his own client does.
 *
 * A frame is sent when the idle interval has passed (a heartbeat at [idleFps]) or when it differs
 * from the last sent frame by [change] (the largest change of any 32x32 luminance block, 0..1) and
 * the burst interval has passed. Both need tokens in a bucket refilled at [tokensPerSecond]
 * (capacity two seconds' worth); each frame costs [frameTokens].
 */
class FrameSampler(
    idleFps: Double = 0.5,
    burstFps: Double = 2.0,
    private val change: Double = 0.04,
    tokensPerSecond: Double = 160.0,
    private val frameTokens: Int = 72,
) {
    init {
        require(idleFps > 0 && idleFps <= burstFps && burstFps <= 8) { "invalid frame rates" }
        require(frameTokens <= tokensPerSecond && tokensPerSecond <= 2000) { "invalid token budget" }
        require(change > 0 && change < 1) { "invalid change threshold" }
    }

    private val idle = 1.0 / idleFps
    private val burst = 1.0 / burstFps
    private val rate = tokensPerSecond
    private val capacity = 2.0 * tokensPerSecond
    private var tokens = capacity
    private var updated: Double? = null
    private var lastSent: Double? = null
    private var lastSmall: FloatArray? = null
    var sent = 0; private set
    var skipped = 0; private set

    /** [small] is 32x32 luminance (0..255), [now] seconds on any monotonic clock. Returns why it is sent, or null. */
    fun offer(small: FloatArray, now: Double): String? {
        updated?.let { tokens = minOf(capacity, tokens + (now - it) * rate) }
        updated = now
        val prev = lastSmall
        val sentAt = lastSent
        val reason = if (sentAt == null || prev == null) "first" else {
            val elapsed = now - sentAt
            var delta = 0f
            for (i in small.indices) delta = maxOf(delta, abs(small[i] - prev[i]))
            when {
                elapsed >= idle -> "idle"
                delta / 255.0 >= change && elapsed >= burst -> "change"
                else -> null
            }
        }
        if (reason == null || tokens < frameTokens) { skipped += 1; return null }
        tokens -= frameTokens
        lastSent = now; lastSmall = small
        sent += 1
        return reason
    }

    /** Charge a frame sent outside the sampler (a detailed look), so the budget stays honest. */
    fun charge(small: FloatArray, now: Double, frameTokens: Int) {
        updated?.let { tokens = minOf(capacity, tokens + (now - it) * rate) }
        updated = now
        tokens -= frameTokens
        lastSent = now; lastSmall = small
        sent += 1
    }
}

/**
 * 32x32 mean luminance of a camera Y plane (box average), for change detection only.
 * Respects the plane's row and pixel stride.
 */
fun lumaBlocks(y: ByteBuffer, width: Int, height: Int, rowStride: Int, pixelStride: Int, grid: Int = 32): FloatArray {
    val out = FloatArray(grid * grid)
    val counts = IntArray(grid * grid)
    // Every second pixel each way is plenty for 32x32 block means and halves the work.
    var row = 0
    while (row < height) {
        val by = row * grid / height
        val base = row * rowStride
        var col = 0
        while (col < width) {
            val bx = col * grid / width
            val v = y.get(base + col * pixelStride).toInt() and 0xff
            val k = by * grid + bx
            out[k] += v.toFloat(); counts[k] += 1
            col += 2
        }
        row += 2
    }
    for (k in out.indices) if (counts[k] > 0) out[k] /= counts[k]
    return out
}

/**
 * 24 kHz mono PCM16 to 16 kHz (his eyes' audio rate), three samples in, two out, with a light
 * [1 2 1]/4 smoothing first to keep the worst aliasing out. Keeps its state between calls, so a
 * stream of chunks resamples as one signal.
 */
class Resampler24to16 {
    private val carry = ArrayList<Short>(3)
    private var prev = 0

    /** Start a new signal (after a gap in the sound), so nothing of the last one is carried over. */
    fun reset() { carry.clear(); prev = 0 }

    fun push(input: ShortArray): ShortArray {
        val all = ShortArray(carry.size + input.size)
        for (i in carry.indices) all[i] = carry[i]
        System.arraycopy(input, 0, all, carry.size, input.size)
        val whole = all.size / 3 * 3
        val out = ShortArray(whole / 3 * 2)
        var o = 0
        var i = 0
        while (i < whole) {
            val a = all[i].toInt(); val b = all[i + 1].toInt(); val c = all[i + 2].toInt()
            val next = if (i + 3 < all.size) all[i + 3].toInt() else c
            val sa = (prev + 2 * a + b) / 4
            val sb = (a + 2 * b + c) / 4
            val sc = (b + 2 * c + next) / 4
            out[o++] = sa.toShort()
            out[o++] = ((sb + sc) / 2).toShort()      // the point halfway between b and c
            prev = c
            i += 3
        }
        carry.clear()
        for (k in whole until all.size) carry.add(all[k])
        return out
    }
}
