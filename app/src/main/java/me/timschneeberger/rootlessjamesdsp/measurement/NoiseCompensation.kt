package me.timschneeberger.rootlessjamesdsp.measurement

import me.timschneeberger.rootlessjamesdsp.model.ParametricEqBand
import me.timschneeberger.rootlessjamesdsp.utils.BiquadUtils
import me.timschneeberger.rootlessjamesdsp.voiceisolation.Fft
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Derives an EQ that lifts the parts of the spectrum masked by background noise.
 *
 * Two microphone recordings are compared per octave: one made in a quiet place and one made in the
 * current surroundings. Only the difference is used, so the microphone's own frequency response and
 * sensitivity cancel out as long as both recordings use the same microphone.
 */
object NoiseCompensation {
    const val SAMPLE_RATE = 48000
    const val RECORDING_SECONDS = 5.5f
    const val DEFAULT_MAX_BOOST_DB = 6f

    /** Octave band centers in Hz. */
    val CENTERS = doubleArrayOf(63.0, 125.0, 250.0, 500.0, 1000.0, 2000.0, 4000.0, 8000.0)

    /** Start of the recording that is ignored: tap noise and microphone settling. */
    private const val SKIP_SECONDS = 0.5
    private const val MIN_ANALYZED_SECONDS = 2.0
    private const val FRAME_SIZE = 8192

    /** Differences below this are measurement scatter rather than noise. */
    private const val MIN_EXCESS_DB = 3.0

    /** Share of the noise increase that is compensated while [computeGains] is below its limit. */
    private const val COMPENSATION_RATIO = 0.5

    /** One octave of bandwidth, matching the spacing of [CENTERS]. */
    private const val BAND_Q = 1.414
    private const val FIT_ITERATIONS = 20

    /**
     * Octave band levels of a recording in dB (arbitrary reference), or null if the recording is too
     * short or silent, e.g. because the system blocks microphone access.
     *
     * The median over all frames is used so that short events such as a cough do not count as noise.
     */
    fun analyze(samples: FloatArray, sampleRate: Int = SAMPLE_RATE): DoubleArray? {
        val start = (SKIP_SECONDS * sampleRate).toInt()
        if (samples.size - start < MIN_ANALYZED_SECONDS * sampleRate) return null

        val fft = Fft(FRAME_SIZE)
        val window = FloatArray(FRAME_SIZE) { (0.5 - 0.5 * cos(2.0 * PI * it / FRAME_SIZE)).toFloat() }
        val real = FloatArray(FRAME_SIZE)
        val imaginary = FloatArray(FRAME_SIZE)
        val frameStarts = start..(samples.size - FRAME_SIZE) step FRAME_SIZE / 2
        val powers = Array(CENTERS.size) { ArrayList<Double>() }

        for (offset in frameStarts) {
            for (i in 0 until FRAME_SIZE) {
                real[i] = samples[offset + i] * window[i]
                imaginary[i] = 0f
            }
            fft.transform(real, imaginary, inverse = false)

            CENTERS.forEachIndexed { band, center ->
                val firstBin = (center / sqrt(2.0) * FRAME_SIZE / sampleRate).toInt() + 1
                val lastBin = min((center * sqrt(2.0) * FRAME_SIZE / sampleRate).toInt(), FRAME_SIZE / 2)
                var power = 0.0
                for (bin in firstBin..lastBin) {
                    power += real[bin].toDouble() * real[bin] + imaginary[bin].toDouble() * imaginary[bin]
                }
                powers[band].add(power)
            }
        }

        val medians = powers.map { it.sorted()[it.size / 2] }
        if (medians.any { it <= 0.0 || !it.isFinite() }) return null
        return DoubleArray(medians.size) { 10.0 * log10(medians[it]) }
    }

    fun serialize(levels: DoubleArray): String = levels.joinToString(";")

    /** Returns null if nothing was recorded yet or the stored value is malformed. */
    fun deserialize(value: String): DoubleArray? = value.split(";")
        .map { it.toDoubleOrNull()?.takeIf(Double::isFinite) ?: return null }
        .takeIf { it.size == CENTERS.size }
        ?.toDoubleArray()

    /**
     * Boost per octave in dB. If the strongest boost would exceed [maxBoostDb], all of them are scaled
     * down together, which keeps the shape of the noise instead of flattening it at the limit.
     */
    fun computeGains(quiet: DoubleArray, noisy: DoubleArray, maxBoostDb: Double): DoubleArray {
        val excess = DoubleArray(CENTERS.size) { (noisy[it] - quiet[it]).coerceAtLeast(0.0) }
        val maxExcess = excess.max()
        if (maxExcess < MIN_EXCESS_DB) return DoubleArray(CENTERS.size)

        val scale = min(COMPENSATION_RATIO, maxBoostDb / maxExcess)
        return DoubleArray(CENTERS.size) { excess[it] * scale }
    }

    /** EQ bands for two serialized recordings; empty if one is missing or there is nothing to do. */
    fun computeBands(quiet: String, noisy: String, maxBoostDb: Double): List<ParametricEqBand> {
        val targets = computeGains(
            deserialize(quiet) ?: return emptyList(),
            deserialize(noisy) ?: return emptyList(),
            maxBoostDb
        )
        if (targets.all { it == 0.0 }) return emptyList()

        // Neighboring filters overlap, so using the targets as filter gains would overshoot.
        // Correct the gains until the combined response meets the targets.
        val gains = targets.copyOf()
        repeat(FIT_ITERATIONS) {
            val coefficients = toBands(gains).map {
                BiquadUtils.computeCoefficients(it.frequency, it.gain, it.q, it.filterType)
            }
            for (i in gains.indices) {
                val response = coefficients.sumOf { BiquadUtils.magnitudeResponse(it, CENTERS[i]) }
                gains[i] = (gains[i] + targets[i] - response).coerceIn(0.0, maxBoostDb)
            }
        }
        return toBands(gains).filter { it.gain > 0.0 }
    }

    private fun toBands(gains: DoubleArray) =
        gains.mapIndexed { i, gain -> ParametricEqBand(CENTERS[i], gain, BAND_Q) }
}
