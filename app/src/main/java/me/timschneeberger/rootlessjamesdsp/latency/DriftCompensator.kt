package me.timschneeberger.rootlessjamesdsp.latency

import kotlin.math.floor
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Jitter buffer for privileged capture, where the remote submix and the real output device run on
 * independent clocks and PCM crosses Binder in 20 ms blocks.
 *
 * The output queue is held at [targetFrames] instead of being capped from above only:
 * - The track is primed with silence up to the target when it starts, so it never runs near empty
 *   (a 2048-frame Bluetooth/Spatializer mixer pull against a near-empty queue underruns constantly).
 * - Clock drift is absorbed by resampling each block by at most [MAX_RATIO_DEVIATION] (≈5 cents),
 *   steered by the smoothed queue fill. No audio is dropped in steady state.
 * - Every underrun raises the target by one block (up to [maxTargetFrames]) and re-primes, so the
 *   latency settles just above what the device actually needs. Underruns in the first
 *   [GRACE_SECONDS] after a (re)start only re-prime: the output path is still settling then.
 * - After a stable stretch without underruns the target shrinks by one block, back toward the
 *   initial target. A shrink that is followed by an underrun doubles the stable stretch required
 *   next time, so a device that needs the larger buffer stops oscillating.
 * - Only a large overflow (a long stall upstream) falls back to a faded block drop. During the
 *   startup grace period a smaller excess is dropped too, so a startup backlog clears in ~1 s.
 *
 * Pure logic: the caller supplies queue depth and the track's underrun counter.
 */
class DriftCompensator(
    private val sampleRate: Int,
    private val blockFrames: Int,
    initialTargetFrames: Int,
    val maxTargetFrames: Int,
) {
    /** Lowest target the queue shrinks back to after it has grown. */
    private val floorTargetFrames = initialTargetFrames.coerceIn(blockFrames, maxTargetFrames)

    var targetFrames: Int = floorTargetFrames
        private set

    /** Current resampling ratio (input frames consumed per output frame). */
    var ratio = 1.0
        private set

    var underrunsSeen = 0
        private set

    /** Largest output a single block can produce, in interleaved stereo samples. */
    val maxOutputSamples = (blockFrames * (1 + MAX_RATIO_DEVIATION) + 4).toInt() * 2

    /** Frames the track must hold to absorb the overflow margin without blocking writes. */
    val trackCapacityFrames get() = maxTargetFrames + OVERFLOW_BLOCKS * blockFrames + 2 * blockFrames

    private val graceBlocks = blocksFor(GRACE_SECONDS)
    private val maxHoldBlocks = blocksFor(MAX_HOLD_SECONDS)
    private var holdBlocks = blocksFor(HOLD_SECONDS)
    private var blocksSinceReset = 0
    /** Blocks since the last underrun or shrink. */
    private var stableBlocks = 0
    /** A shrink happened and has not yet survived a full hold period. */
    private var shrinkOnProbation = false

    private var baselineUnderruns = -1
    private var needPrime = true
    private var fillEma = 0.0
    private var fadeInNext = false
    private var fadeOutThis = false
    private var dropNext = false

    // Resampler state: the last HISTORY frames of the previous block precede the current one
    private val work = FloatArray((HISTORY + blockFrames) * 2)
    private var position = 1.0
    private var primedHistory = false

    /** Call when the output track (re)starts: re-primes and forgets resampler history. */
    fun reset() {
        baselineUnderruns = -1
        blocksSinceReset = 0
        stableBlocks = 0
        needPrime = true
        fadeInNext = false
        fadeOutThis = false
        dropNext = false
        position = 1.0
        primedHistory = false
        ratio = 1.0
    }

    /**
     * Called before each block is written. [queuedFrames] is the audio already waiting ahead of
     * this block (output track queue plus pending input). Returns the frames of silence to write
     * first; non-zero only when priming.
     */
    fun beforeBlock(queuedFrames: Long, underrunCount: Int): Int {
        blocksSinceReset++
        stableBlocks++
        if (baselineUnderruns < 0) {
            baselineUnderruns = underrunCount
        } else if (underrunCount > baselineUnderruns) {
            underrunsSeen += underrunCount - baselineUnderruns
            baselineUnderruns = underrunCount
            if (blocksSinceReset > graceBlocks) {
                targetFrames = min(maxTargetFrames, targetFrames + blockFrames)
                if (shrinkOnProbation) holdBlocks = min(maxHoldBlocks, holdBlocks * 2)
                shrinkOnProbation = false
            }
            stableBlocks = 0
            needPrime = true
        } else if (stableBlocks >= holdBlocks) {
            stableBlocks = 0
            // A shrink that lasted a full hold period is trusted; shrink again if still above floor
            shrinkOnProbation = targetFrames > floorTargetFrames
            if (shrinkOnProbation) {
                // The resampler drains the extra block gradually; no audio is dropped
                targetFrames = maxOf(floorTargetFrames, targetFrames - blockFrames)
            }
        }

        if (needPrime) {
            needPrime = false
            dropNext = false
            fadeOutThis = false
            fillEma = targetFrames.toDouble()
            ratio = 1.0
            val pad = (targetFrames - queuedFrames).coerceAtLeast(0).toInt()
            if (pad > 0) fadeInNext = true
            return pad
        }

        statBlocks++
        if (queuedFrames < statMin) statMin = queuedFrames
        if (queuedFrames > statMax) statMax = queuedFrames
        fillEma += EMA_ALPHA * (queuedFrames - fillEma)
        val error = (fillEma - targetFrames) / (sampleRate * CORRECTION_SECONDS)
        ratio = 1.0 + error.coerceIn(-MAX_RATIO_DEVIATION, MAX_RATIO_DEVIATION)

        // A (re)start often arrives with a backlog; resampling alone would take ~40 s to drain it
        val overflowBlocks = if (blocksSinceReset <= graceBlocks) GRACE_OVERFLOW_BLOCKS else OVERFLOW_BLOCKS
        if (!dropNext && queuedFrames > targetFrames + overflowBlocks * blockFrames) {
            fadeOutThis = true
        }
        return 0
    }

    private var statBlocks = 0
    private var statMin = Long.MAX_VALUE
    private var statMax = Long.MIN_VALUE

    /** Queue statistics every [STATS_BLOCKS] steady-state blocks, else null. */
    fun takeStats(): String? {
        if (statBlocks < STATS_BLOCKS) return null
        val s = "target=$targetFrames queued[min=$statMin max=$statMax ema=${fillEma.toInt()}] " +
            "ratio=${"%.5f".format(ratio)} underruns=$underrunsSeen"
        statBlocks = 0
        statMin = Long.MAX_VALUE
        statMax = Long.MIN_VALUE
        return s
    }

    /**
     * Resamples one input block into [out]. Returns the interleaved samples to write, or 0 when
     * this block is dropped to recover from an overflow.
     */
    fun process(input: ShortArray, inSamples: Int, out: ShortArray): Int {
        val frames = inSamples / 2
        if (dropNext) {
            dropNext = false
            fadeInNext = true
            // Keep history continuous so the next block resamples from real neighbours
            appendHistoryOnly(input, frames)
            return 0
        }

        if (!primedHistory) {
            // Seed history with the first frame so the first block starts without a step
            for (h in 0 until HISTORY) {
                work[2 * h] = input[0].toFloat()
                work[2 * h + 1] = input[1].toFloat()
            }
            primedHistory = true
        }
        for (i in 0 until frames * 2) work[HISTORY * 2 + i] = input[i].toFloat()
        val workFrames = HISTORY + frames

        var n = 0
        val maxFrames = out.size / 2
        var pos = position
        while (pos + 2 < workFrames && n < maxFrames) {
            val i = floor(pos).toInt()
            val t = (pos - i).toFloat()
            out[2 * n] = clamp(hermite(work, i, 0, t))
            out[2 * n + 1] = clamp(hermite(work, i, 1, t))
            n++
            pos += ratio
        }
        position = pos - frames
        System.arraycopy(work, frames * 2, work, 0, HISTORY * 2)

        if (fadeInNext) {
            fadeInNext = false
            val f = min(FADE_FRAMES, n)
            for (k in 0 until f) {
                val g = k.toFloat() / f
                out[2 * k] = (out[2 * k] * g).roundToInt().toShort()
                out[2 * k + 1] = (out[2 * k + 1] * g).roundToInt().toShort()
            }
        }
        if (fadeOutThis) {
            fadeOutThis = false
            dropNext = true
            val f = min(FADE_FRAMES, n)
            for (k in 0 until f) {
                val idx = n - f + k
                val g = 1f - (k + 1).toFloat() / f
                out[2 * idx] = (out[2 * idx] * g).roundToInt().toShort()
                out[2 * idx + 1] = (out[2 * idx + 1] * g).roundToInt().toShort()
            }
        }
        return n * 2
    }

    private fun appendHistoryOnly(input: ShortArray, frames: Int) {
        val start = (frames - HISTORY).coerceAtLeast(0)
        for (h in 0 until HISTORY) {
            val src = (start + h).coerceAtMost(frames - 1)
            work[2 * h] = input[2 * src].toFloat()
            work[2 * h + 1] = input[2 * src + 1].toFloat()
        }
        primedHistory = true
        position = 1.0
    }

    private fun hermite(x: FloatArray, i: Int, ch: Int, t: Float): Float {
        val xm1 = x[2 * (i - 1) + ch]
        val x0 = x[2 * i + ch]
        val x1 = x[2 * (i + 1) + ch]
        val x2 = x[2 * (i + 2) + ch]
        val c1 = 0.5f * (x1 - xm1)
        val c2 = xm1 - 2.5f * x0 + 2f * x1 - 0.5f * x2
        val c3 = 0.5f * (x2 - xm1) + 1.5f * (x0 - x1)
        return ((c3 * t + c2) * t + c1) * t + x0
    }

    private fun blocksFor(seconds: Double) = (seconds * sampleRate / blockFrames).toInt().coerceAtLeast(1)

    private fun clamp(v: Float): Short =
        v.roundToInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()

    companion object {
        private const val HISTORY = 3
        private const val FADE_FRAMES = 96          // 2 ms at 48 kHz
        private const val EMA_ALPHA = 0.02          // ~1 s smoothing at 20 ms blocks
        private const val CORRECTION_SECONDS = 2.0  // fill error corrected over ~2 s
        const val MAX_RATIO_DEVIATION = 0.003
        private const val OVERFLOW_BLOCKS = 6
        private const val GRACE_OVERFLOW_BLOCKS = 2 // backlog dropped quickly while settling
        private const val STATS_BLOCKS = 500        // 10 s
        const val GRACE_SECONDS = 5.0               // startup underruns only re-prime
        const val HOLD_SECONDS = 30.0               // stable time before shrinking one block
        const val MAX_HOLD_SECONDS = 300.0          // hold cap after repeated failed shrinks
    }
}
