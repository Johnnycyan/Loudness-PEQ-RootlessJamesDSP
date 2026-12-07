package me.timschneeberger.rootlessjamesdsp.latency

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

class DriftCompensatorTest {
    private val block = 960
    private fun compensator() = DriftCompensator(48000, block, block * 3, block * 12)

    private fun sineBlock(startFrame: Int): ShortArray {
        val out = ShortArray(block * 2)
        for (f in 0 until block) {
            val v = (10000 * sin(2 * PI * 440 * (startFrame + f) / 48000.0)).toInt().toShort()
            out[2 * f] = v
            out[2 * f + 1] = v
        }
        return out
    }

    @Test
    fun `first block primes the queue up to the target`() {
        val c = compensator()
        assertEquals(block * 3, c.beforeBlock(queuedFrames = 0, underrunCount = 0))
        assertEquals(0, c.beforeBlock(queuedFrames = block * 3L, underrunCount = 0))
    }

    @Test
    fun `underrun raises the target one block and re-primes`() {
        val c = compensator()
        c.beforeBlock(0, 0)
        val pad = c.beforeBlock(queuedFrames = 100, underrunCount = 1)
        assertEquals(block * 4, c.targetFrames)
        assertEquals(block * 4 - 100, pad)
        assertEquals(1, c.underrunsSeen)
    }

    @Test
    fun `target never exceeds the maximum`() {
        val c = compensator()
        c.beforeBlock(0, 0)
        for (u in 1..50) c.beforeBlock(0, u)
        assertEquals(block * 12, c.targetFrames)
    }

    @Test
    fun `overfull queue speeds playback up and underfull slows it down`() {
        val over = compensator()
        over.beforeBlock(0, 0)
        repeat(200) { over.beforeBlock(block * 3L + 2000, 0) }
        assertTrue(over.ratio > 1.0)
        assertTrue(over.ratio <= 1.0 + DriftCompensator.MAX_RATIO_DEVIATION)

        val under = compensator()
        under.beforeBlock(0, 0)
        repeat(200) { under.beforeBlock(block * 3L - 2000, 0) }
        assertTrue(under.ratio < 1.0)
    }

    @Test
    fun `unity ratio passes audio through continuously`() {
        val c = compensator()
        val out = ShortArray(c.maxOutputSamples)
        c.beforeBlock(0, 0)
        val collected = ArrayList<Short>()
        for (b in 0 until 4) {
            if (b > 0) c.beforeBlock(block * 3L, 0)
            val n = c.process(sineBlock(b * block), block * 2, out)
            assertEquals(block * 2, n)
            for (i in 0 until n step 2) collected.add(out[i])
        }
        // Skip the fade-in and the 2-frame resampler delay; compare with the source
        for (f in 200 until collected.size) {
            val expected = 10000 * sin(2 * PI * 440 * (f - 2) / 48000.0)
            assertTrue("frame $f", abs(collected[f] - expected) < 3)
        }
    }

    @Test
    fun `faster ratio yields fewer frames without discontinuity`() {
        val c = compensator()
        val out = ShortArray(c.maxOutputSamples)
        c.beforeBlock(0, 0)
        repeat(300) { c.beforeBlock(block * 3L + 5000, 0) }
        var total = 0
        var last: Short? = null
        var maxStep = 0
        for (b in 0 until 50) {
            val n = c.process(sineBlock(b * block), block * 2, out)
            total += n / 2
            for (i in 0 until n step 2) {
                last?.let { maxStep = maxOf(maxStep, abs(out[i] - it)) }
                last = out[i]
            }
        }
        assertTrue(total < 50 * block)
        // 440 Hz at amplitude 10000 changes by at most ~576 per frame
        assertTrue("max step $maxStep", maxStep < 650)
    }
}
