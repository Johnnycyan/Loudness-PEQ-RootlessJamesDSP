#ifndef AUDIO_PROFILER_H
#define AUDIO_PROFILER_H

#include <atomic>
#include <cstdint>
#include <time.h>

/*
 * Per-stage CPU timing of the processing chain, for the audio path dialog.
 *
 * Stage ids follow the real processing order: the JamesDSP core chain (ids
 * 0..PROF_OUTPUT_GAIN equal the library's JdspStage ids, reported through
 * its profileHook), the wrapper's time-domain post chain, then the limiter.
 * The Kotlin side (AudioProfile.kt) mirrors this enum; keep both in sync.
 *
 * Only the audio thread writes; the UI thread drains totals with exchange().
 * A sample racing a drain may land in the next window, which is harmless.
 */
enum ProfStage : int {
    PROF_TUBE = 0,
    PROF_NOS_R2R,
    PROF_HARMONIC,
    PROF_SUBHARMONIC,
    PROF_COMPANDER,
    PROF_BASS_BOOST,
    PROF_MULTI_EQ,
    PROF_GRAPHIC_EQ,
    PROF_CONVOLVER,
    PROF_DDC,
    PROF_LIVEPROG,
    PROF_CROSSFEED,
    PROF_STEREO_WIDE,
    PROF_REVERB,
    PROF_OUTPUT_GAIN,
    PROF_PEQ,
    PROF_DYNAMIC_EQ,
    PROF_FET_COMP,
    PROF_CURE,
    PROF_FIELD_SURROUND,
    PROF_CLARITY,
    PROF_AGC,
    PROF_TAPE,
    PROF_LOUDNESS,
    PROF_LUFS,
    PROF_LIMITER,       // post gain + limiter, last stage of the chain
    PROF_CORE_TOTAL,    // core chain incl. I/O conversion and resampling
    PROF_NATIVE_TOTAL,  // whole JNI process call
    PROF_STAGE_COUNT
};

struct AudioProfiler {
    std::atomic<bool> enabled{false};
    std::atomic<uint64_t> sumNs[PROF_STAGE_COUNT]{};
    std::atomic<uint64_t> maxNs[PROF_STAGE_COUNT]{};
    std::atomic<uint64_t> blocks{0};
    std::atomic<uint64_t> frames{0};

    static uint64_t now()
    {
        timespec ts{};
        clock_gettime(CLOCK_MONOTONIC, &ts);
        return (uint64_t)ts.tv_sec * 1000000000ull + (uint64_t)ts.tv_nsec;
    }

    void add(int stage, uint64_t ns)
    {
        sumNs[stage].fetch_add(ns, std::memory_order_relaxed);
        if (ns > maxNs[stage].load(std::memory_order_relaxed))
            maxNs[stage].store(ns, std::memory_order_relaxed);
    }
};

/* One profiler per process: the rootless service runs a single engine. */
inline AudioProfiler& audioProfiler()
{
    static AudioProfiler instance;
    return instance;
}

/* Times one statement while profiling is on; runs it untimed otherwise. */
#define PROF_TIMED(stage, stmt)                                         \
    do {                                                                \
        if (audioProfiler().enabled.load(std::memory_order_relaxed)) {  \
            const uint64_t _t0 = AudioProfiler::now();                  \
            stmt;                                                       \
            audioProfiler().add((stage), AudioProfiler::now() - _t0);   \
        } else {                                                        \
            stmt;                                                       \
        }                                                               \
    } while (0)

#endif // AUDIO_PROFILER_H
