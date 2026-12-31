package me.timschneeberger.rootlessjamesdsp.measurement

import me.timschneeberger.rootlessjamesdsp.utils.BiquadUtils
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import kotlin.math.PI
import kotlin.math.sin

class NoiseCompensationTest {
    private val rate = NoiseCompensation.SAMPLE_RATE
    private val length = (rate * NoiseCompensation.RECORDING_SECONDS).toInt()
    private val flat = DoubleArray(NoiseCompensation.CENTERS.size)

    private fun hiss(amplitude: Double) = Random(1).let { random ->
        FloatArray(length) { (random.nextGaussian() * amplitude).toFloat() }
    }

    private fun bands(noisy: DoubleArray, maxBoost: Double) = NoiseCompensation.computeBands(
        NoiseCompensation.serialize(flat), NoiseCompensation.serialize(noisy), maxBoost
    )

    @Test
    fun `level change is measured in every band`() {
        val quiet = NoiseCompensation.analyze(hiss(0.001))!!
        val noisy = NoiseCompensation.analyze(hiss(0.01))!!
        for (i in quiet.indices) assertEquals(20.0, noisy[i] - quiet[i], 0.01)
    }

    @Test
    fun `tonal noise raises only its own band`() {
        val quiet = hiss(0.001)
        val noisy = FloatArray(length) { quiet[it] + (0.1 * sin(2 * PI * 250 * it / rate)).toFloat() }
        val a = NoiseCompensation.analyze(quiet)!!
        val b = NoiseCompensation.analyze(noisy)!!
        val difference = DoubleArray(a.size) { b[it] - a[it] }
        assertTrue(difference[2] > 20.0)
        for (i in difference.indices) if (i != 2) assertEquals(0.0, difference[i], 1.0)
    }

    @Test
    fun `short event is ignored`() {
        val quiet = hiss(0.001)
        val event = quiet.copyOf()
        for (i in 2 * rate until 3 * rate) event[i] = event[i] * 100
        val a = NoiseCompensation.analyze(quiet)!!
        val b = NoiseCompensation.analyze(event)!!
        for (i in a.indices) assertEquals(a[i], b[i], 3.0)
    }

    @Test
    fun `silent or truncated recordings are rejected`() {
        assertNull(NoiseCompensation.analyze(FloatArray(length)))
        assertNull(NoiseCompensation.analyze(hiss(0.01).copyOf(rate)))
        assertNotNull(NoiseCompensation.analyze(hiss(0.01)))
    }

    @Test
    fun `serialization round trips and rejects malformed values`() {
        val levels = DoubleArray(8) { it * -3.7 }
        assertArrayEquals(levels, NoiseCompensation.deserialize(NoiseCompensation.serialize(levels)), 0.0)
        assertNull(NoiseCompensation.deserialize(""))
        assertNull(NoiseCompensation.deserialize("1;2;3"))
        assertNull(NoiseCompensation.deserialize("1;2;3;4;5;6;7;NaN"))
    }

    @Test
    fun `missing recording or no added noise yields no bands`() {
        val levels = NoiseCompensation.serialize(flat)
        assertTrue(NoiseCompensation.computeBands("", levels, 6.0).isEmpty())
        assertTrue(NoiseCompensation.computeBands(levels, "", 6.0).isEmpty())
        assertTrue(bands(DoubleArray(8) { 2.0 }, 6.0).isEmpty())
        assertTrue(bands(DoubleArray(8) { -20.0 }, 6.0).isEmpty())
    }

    @Test
    fun `gains keep the noise shape when limited`() {
        val noisy = doubleArrayOf(40.0, 30.0, 20.0, 10.0, 0.0, 0.0, 0.0, 0.0)
        val gains = NoiseCompensation.computeGains(flat, noisy, 8.0)
        assertArrayEquals(doubleArrayOf(8.0, 6.0, 4.0, 2.0, 0.0, 0.0, 0.0, 0.0), gains, 1e-9)
    }

    @Test
    fun `combined response meets the target without exceeding the limit`() {
        val noisy = doubleArrayOf(40.0, 34.0, 28.0, 24.0, 20.0, 16.0, 12.0, 10.0)
        for (maxBoost in listOf(1.0, 6.0, 12.0)) {
            val targets = NoiseCompensation.computeGains(flat, noisy, maxBoost)
            val coefficients = bands(noisy, maxBoost).map {
                BiquadUtils.computeCoefficients(it.frequency, it.gain, it.q, it.filterType)
            }
            NoiseCompensation.CENTERS.forEachIndexed { i, center ->
                val response = coefficients.sumOf { BiquadUtils.magnitudeResponse(it, center) }
                assertEquals(targets[i], response, 0.1)
            }
            val peak = BiquadUtils.computeCombinedResponse(bands(noisy, maxBoost)).maxOf { it.second }
            assertTrue("peak $peak", peak <= maxBoost + 0.5)
        }
    }
}
