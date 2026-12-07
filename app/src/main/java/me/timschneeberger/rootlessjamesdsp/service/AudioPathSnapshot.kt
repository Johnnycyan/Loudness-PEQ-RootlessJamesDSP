package me.timschneeberger.rootlessjamesdsp.service

import me.timschneeberger.rootlessjamesdsp.interop.AudioProfile

/** Live view of the rootless processing pipeline, for the audio path dialog. */
data class AudioPathSnapshot(
    val processingMode: String,
    val privilegedCapture: Boolean,
    val sources: List<Source>,
    val input: Format,
    val dsp: Format,
    val output: Format,
    val outputDevice: String?,
    val outputPerformanceMode: String,
    val blockFrames: Int,
    val trackBufferFrames: Int,
    val trackUnderruns: Int,
    val latency: Latency,
    val profile: AudioProfile?,
) {
    data class Source(val label: String, val packageName: String, val sampleRate: Int, val usage: String)

    data class Format(val sampleRate: Int, val encoding: String, val channels: Int)

    /** Every value in milliseconds; null where it cannot be measured. */
    data class Latency(
        val captureBlockMs: Double,
        val inputQueueMs: Double?,
        val processingMs: Double?,
        val outputQueueMs: Double?,
        val outputQueueTargetMs: Double?,
        val mixerDeviceMs: Double?,
        val effectsMs: Double,
    ) {
        val totalMs: Double
            get() = captureBlockMs + (inputQueueMs ?: 0.0) + (processingMs ?: 0.0) +
                (outputQueueMs ?: 0.0) + (mixerDeviceMs ?: 0.0) + effectsMs
    }
}
