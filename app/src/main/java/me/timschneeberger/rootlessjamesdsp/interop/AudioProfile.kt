package me.timschneeberger.rootlessjamesdsp.interop

import androidx.annotation.StringRes
import me.timschneeberger.rootlessjamesdsp.R

/**
 * One window of per-stage timing from the native profiler (AudioProfiler.h).
 * [Stage] mirrors the native ProfStage enum: same entries, same order, which is
 * also the real processing order of the chain.
 */
data class AudioProfile(
    val blocks: Long,
    val frames: Long,
    val sampleRate: Float,
    /** False while the core chain runs uninstrumented (e.g. benchmark warm-up). */
    val coreTimed: Boolean,
    val graphicEqDelaySamples: Double,
    val stages: List<StageTiming>,
    val voiceIsolation: VoiceIsolation?,
) {
    enum class Stage(@StringRes val title: Int, val group: Group) {
        TUBE(R.string.audio_path_stage_tube, Group.CORE),
        NOS_R2R(R.string.audio_path_stage_nos_r2r, Group.CORE),
        HARMONIC(R.string.audio_path_stage_harmonic, Group.CORE),
        SUBHARMONIC(R.string.audio_path_stage_subharmonic, Group.CORE),
        COMPANDER(R.string.audio_path_stage_compander, Group.CORE),
        BASS_BOOST(R.string.audio_path_stage_bass_boost, Group.CORE),
        MULTI_EQ(R.string.audio_path_stage_multi_eq, Group.CORE),
        GRAPHIC_EQ(R.string.audio_path_stage_graphic_eq, Group.CORE),
        CONVOLVER(R.string.audio_path_stage_convolver, Group.CORE),
        DDC(R.string.audio_path_stage_ddc, Group.CORE),
        LIVEPROG(R.string.audio_path_stage_liveprog, Group.CORE),
        CROSSFEED(R.string.audio_path_stage_crossfeed, Group.CORE),
        STEREO_WIDE(R.string.audio_path_stage_stereo_wide, Group.CORE),
        REVERB(R.string.audio_path_stage_reverb, Group.CORE),
        OUTPUT_GAIN(R.string.audio_path_stage_output, Group.CORE),
        PEQ(R.string.audio_path_stage_peq, Group.POST),
        DYNAMIC_EQ(R.string.audio_path_stage_dynamic_eq, Group.POST),
        FET_COMP(R.string.audio_path_stage_fet_comp, Group.POST),
        CURE(R.string.audio_path_stage_cure, Group.POST),
        FIELD_SURROUND(R.string.audio_path_stage_field_surround, Group.POST),
        CLARITY(R.string.audio_path_stage_clarity, Group.POST),
        AGC(R.string.audio_path_stage_agc, Group.POST),
        TAPE(R.string.audio_path_stage_tape, Group.POST),
        LOUDNESS(R.string.audio_path_stage_loudness, Group.POST),
        LUFS(R.string.audio_path_stage_lufs, Group.POST),
        LIMITER(R.string.audio_path_stage_limiter, Group.POST),
        CORE_TOTAL(R.string.audio_path_stage_core_total, Group.TOTAL),
        NATIVE_TOTAL(R.string.audio_path_stage_native_total, Group.TOTAL),
    }

    enum class Group { CORE, POST, TOTAL }

    data class StageTiming(
        val stage: Stage,
        val enabled: Boolean,
        /** Mean time per processed block, in microseconds. */
        val avgUs: Double,
        val maxUs: Double,
    )

    data class VoiceIsolation(
        val model: String?,
        val inferenceMs: Float,
        val budgetMs: Float,
        val latencyMs: Float,
    )

    /** Real-time length of one block, in microseconds. */
    val blockUs: Double
        get() = if (blocks > 0 && sampleRate > 0f) frames.toDouble() / blocks / sampleRate * 1e6 else 0.0

    fun timing(stage: Stage) = stages[stage.ordinal]

    /** Share of the real-time budget a stage uses: 100 % means it alone would starve the output. */
    fun cpuPercent(us: Double) = if (blockUs > 0.0) us / blockUs * 100.0 else 0.0

    val graphicEqDelayMs: Double
        get() = if (sampleRate > 0f) graphicEqDelaySamples / sampleRate * 1000.0 else 0.0

    companion object {
        private const val HEADER = 5

        fun parse(raw: DoubleArray, voiceIsolation: VoiceIsolation?): AudioProfile? {
            val stages = Stage.entries
            if (raw.size < HEADER + stages.size * 3) return null
            val blocks = raw[0].toLong()
            return AudioProfile(
                blocks = blocks,
                frames = raw[1].toLong(),
                sampleRate = raw[2].toFloat(),
                graphicEqDelaySamples = raw[3],
                coreTimed = raw[4] != 0.0,
                stages = stages.map { stage ->
                    val base = HEADER + stage.ordinal * 3
                    StageTiming(
                        stage = stage,
                        enabled = raw[base + 2] != 0.0,
                        avgUs = if (blocks > 0) raw[base] / blocks / 1000.0 else 0.0,
                        maxUs = raw[base + 1] / 1000.0,
                    )
                },
                voiceIsolation = voiceIsolation,
            )
        }
    }
}
