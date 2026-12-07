#include <android/log.h>

#define TAG "JamesDspWrapper_JNI"
#include <Log.h>

#include <string>
#include <jni.h>
#include <vector>

#include "JamesDspWrapper.h"
#include "JArrayList.h"
#include "EelVmVariable.h"
#include "biquad/ParametricEqProcessor.h"
#include "loudness/LoudnessCorrectionProcessor.h"
#include "AudioProfiler.h"

extern "C" {
#include "../EELStdOutExtension.h"
#include <jdsp_header.h>
}

static_assert((int)PROF_OUTPUT_GAIN == (int)JDSP_STAGE_OUTPUT_GAIN,
              "ProfStage core ids must match the library's JdspStage ids");

/* profileHook target: the core chain reports its stages here. */
static void coreStageTimed(void*, int stage, uint64_t ns)
{
    if (stage == JDSP_STAGE_LIMITER)
        audioProfiler().add(PROF_LIMITER, ns);
    else if (stage >= 0 && stage <= JDSP_STAGE_OUTPUT_GAIN)
        audioProfiler().add(stage, ns);
}

// C interop
inline JamesDSPLib* cast(void* raw){
    if(raw == nullptr)
    {
        LOGE("JamesDspWrapper::cast: JamesDSPLib pointer is NULL")
    }
    return static_cast<JamesDSPLib*>(raw);
}

inline JamesDspWrapper* castWrapper(jlong raw){
    if(raw == 0)
    {
        LOGE("JamesDspWrapper::castWrapper: JamesDspWrapper pointer is NULL")
    }
    return reinterpret_cast<JamesDspWrapper*>(raw);
}

#define RETURN_IF_NULL(name, retval) \
    if(name == nullptr)      \
        return retval;

#define DECLARE_WRAPPER(retval) \
     if(self == 0L) \
        return retval; \
     auto* wrapper = castWrapper(self); \
     RETURN_IF_NULL(wrapper, retval)

#define DECLARE_DSP(retval) \
    DECLARE_WRAPPER(retval) \
    auto* dsp = cast(wrapper->dsp); \
    RETURN_IF_NULL(dsp, retval)

#define DECLARE_WRAPPER_V DECLARE_WRAPPER()
#define DECLARE_DSP_V DECLARE_DSP()
#define DECLARE_WRAPPER_B DECLARE_WRAPPER(false)
#define DECLARE_DSP_B DECLARE_DSP(false)

inline int32_t arySearch(int32_t *array, int32_t N, int32_t x)
{
    for (int32_t i = 0; i < N; i++)
    {
        if (array[i] == x)
            return i;
    }
    return -1;
}

#define FLOIDX 20000
/*inline void* GetStringForIndex(eel_string_context_state *st, float val, int32_t write)
{
    auto castedValue = (int32_t)(val + 0.5f);
    if (castedValue < FLOIDX)
        return nullptr;
    int32_t idx = arySearch(st->map, st->slot, castedValue);
    if (idx < 0)
        return nullptr;
    if (!write)
    {
        s_str *tmp = &st->m_literal_strings[idx];
        const char *s = s_str_c_str(tmp);
        return (void*)s;
    }
    else
        return (void*)&st->m_literal_strings[idx];
}*/

extern "C" JNIEXPORT jlong JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_alloc(JNIEnv *env, jobject obj, jobject callback)
{
    auto* self = new JamesDspWrapper();
    self->callbackInterface = env->NewGlobalRef(callback);
    /* BUG-07: store the JavaVM, not this thread's JNIEnv*. The stdout
     * callback fires on whatever thread executes the EEL code (often the
     * audio thread), where no JNIEnv exists; it must attach on demand. */
    env->GetJavaVM(&self->vm);
    self->parametricEq = new ParametricEqProcessor();
    self->loudnessCorrection = new LoudnessCorrectionProcessor();
    self->dynamicEq = new dynamicEq_t();
    dynamicEq_init(self->dynamicEq);
    self->lufsNormalizer = new lufs_normalizer_t();
    lufs_normalizer_init(self->lufsNormalizer);
    self->fetCompressor = new fet_compressor_t();
    fet_compressor_init(self->fetCompressor);
    self->viperClarity = new viper_clarity_t();
    viper_clarity_init(self->viperClarity);
    self->fieldSurround = new field_surround_t();
    field_surround_init(self->fieldSurround);
    self->viperAgc = new viper_agc_t();
    viper_agc_init(self->viperAgc);
    self->cure = new cure_t();
    cure_init(self->cure);
    self->tape = new tape_t();
    tape_init(self->tape);

    jclass callbackClass = env->GetObjectClass(callback);
    if (callbackClass == nullptr)
    {
        LOGE("JamesDspWrapper::ctor: Cannot find callback class");
        delete self;
        return 0;
    }
    else
    {
        self->callbackOnLiveprogOutput = env->GetMethodID(callbackClass, "onLiveprogOutput",
                                                      "(Ljava/lang/String;)V");
        self->callbackOnLiveprogExec = env->GetMethodID(callbackClass, "onLiveprogExec",
                                                    "(Ljava/lang/String;)V");
        self->callbackOnLiveprogResult = env->GetMethodID(callbackClass, "onLiveprogResult",
                                                          "(ILjava/lang/String;Ljava/lang/String;)V");
        self->callbackOnVdcParseError = env->GetMethodID(callbackClass, "onVdcParseError",
                                                          "()V");
        if (self->callbackOnLiveprogOutput == nullptr || self->callbackOnLiveprogExec == nullptr ||
            self->callbackOnLiveprogResult == nullptr || self->callbackOnVdcParseError == nullptr)
        {
            LOGE("JamesDspWrapper::ctor: Cannot find callback method");
            delete self;
            return 0;
        }
    }


    auto* _dsp = (JamesDSPLib*)malloc(sizeof(JamesDSPLib));
    memset(_dsp, 0, sizeof(JamesDSPLib));

    if(!_dsp)
    {
        LOGE("JamesDspWrapper::ctor: Failed to allocate memory for libjamesdsp class object");
        delete self;
        return 1;
    }

    JamesDSPGlobalMemoryAllocation();
    JamesDSPInit(_dsp, 128, 48000);

    if(!JamesDSPGetMutexStatus(_dsp))
    {
        LOGE("JamesDspWrapper::ctor: JamesDSPGetMutexStatus returned false. "
                    "Cannot run safely in multi-threaded environment.");
        JamesDSPFree(_dsp);
        JamesDSPGlobalMemoryDeallocation();
        delete self;
        return 2;
    }

    // Post gain + limiter run after the wrapper's post chain (processChainFloat),
    // so they are the last stage of the whole chain
    _dsp->deferOutputControl = 1;
    self->dsp = _dsp;

    LOGD("JamesDspWrapper::ctor: memory allocated at %lx", (long)self);
    return (long)self;
}

extern "C" JNIEXPORT void JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_free(JNIEnv *env, jobject obj, jlong self)
{
    DECLARE_DSP_V

    LOGD("JamesDspWrapper::dtor: freeing memory allocated at %lx", (long)self);

    setStdOutHandler(nullptr, nullptr);

    JamesDSPFree(dsp);
    free(dsp);
    wrapper->dsp = nullptr;

    delete wrapper->parametricEq;
    wrapper->parametricEq = nullptr;

    delete wrapper->loudnessCorrection;
    wrapper->loudnessCorrection = nullptr;

    dynamicEq_destroy(wrapper->dynamicEq);
    delete wrapper->dynamicEq;
    wrapper->dynamicEq = nullptr;

    delete wrapper->lufsNormalizer;
    wrapper->lufsNormalizer = nullptr;

    delete wrapper->fetCompressor;
    wrapper->fetCompressor = nullptr;

    delete wrapper->viperClarity;
    wrapper->viperClarity = nullptr;

    delete wrapper->fieldSurround;
    wrapper->fieldSurround = nullptr;

    delete wrapper->viperAgc;
    wrapper->viperAgc = nullptr;

    delete wrapper->cure;
    wrapper->cure = nullptr;

    delete wrapper->tape;
    wrapper->tape = nullptr;

    JamesDSPGlobalMemoryDeallocation();

    env->DeleteGlobalRef(wrapper->callbackInterface);
    delete wrapper;

    LOGD("JamesDspWrapper::dtor: memory freed");
}

extern "C" JNIEXPORT jint JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_getBenchmarkSize(JNIEnv *env, jobject obj) {
    return MAX_BENCHMARK;
}

extern "C" JNIEXPORT void JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_runBenchmark(JNIEnv *env, jobject obj, jdoubleArray jc0, jdoubleArray jc1)
{
    LOGD("JamesDspWrapper::runBenchmark: started");

    auto c0 = env->GetDoubleArrayElements(jc0, nullptr);
    auto c1 = env->GetDoubleArrayElements(jc1, nullptr);

    JamesDSP_Start_benchmark();
    JamesDSP_Save_benchmark(c0, c1);

    env->ReleaseDoubleArrayElements(jc0, c0, 0);
    env->ReleaseDoubleArrayElements(jc1, c1, 0);
}

extern "C" JNIEXPORT void JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_loadBenchmark(JNIEnv *env, jobject obj, jdoubleArray jc0, jdoubleArray jc1)
{
    LOGD("JamesDspWrapper::loadBenchmark: loading data");

    auto c0 = env->GetDoubleArrayElements(jc0, nullptr);
    auto c1 = env->GetDoubleArrayElements(jc1, nullptr);

    JamesDSP_Load_benchmark(c0, c1);

    env->ReleaseDoubleArrayElements(jc0, c0, JNI_ABORT);
    env->ReleaseDoubleArrayElements(jc1, c1, JNI_ABORT);
}

extern "C"
JNIEXPORT void JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setSamplingRate(JNIEnv *env,
                                                                                 jobject obj,
                                                                                 jlong self,
                                                                                 jfloat sample_rate,
                                                                                 jboolean force_refresh)
{
    DECLARE_DSP_V
    JamesDSPSetSampleRate(dsp, sample_rate, force_refresh);
}


extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_isHandleValid(JNIEnv *env, jobject obj, jlong self)
{
    DECLARE_DSP_B // This macro returns false if the DSP object can't be accessed
    return true;
}

/* ViPER extras post-chain in the ViPER4Android relative order (FET comp ->
 * Cure -> Field Surround -> Clarity -> AGC), before loudness/LUFS. Each
 * stage bypasses itself when disabled. */
static bool extrasActive(const JamesDspWrapper* wrapper)
{
    return (wrapper->fetCompressor && wrapper->fetCompressor->enabled) ||
           (wrapper->cure && wrapper->cure->enabled) ||
           (wrapper->fieldSurround && wrapper->fieldSurround->enabled) ||
           (wrapper->viperClarity && wrapper->viperClarity->enabled) ||
           (wrapper->viperAgc && wrapper->viperAgc->enabled);
}

static void extrasProcess(const JamesDspWrapper* wrapper, float* data, size_t frames)
{
    if (wrapper->fetCompressor && wrapper->fetCompressor->enabled)
        PROF_TIMED(PROF_FET_COMP, fet_compressor_process_interleaved(wrapper->fetCompressor, data, frames));
    if (wrapper->cure && wrapper->cure->enabled)
        PROF_TIMED(PROF_CURE, cure_process_interleaved(wrapper->cure, data, frames));
    if (wrapper->fieldSurround && wrapper->fieldSurround->enabled)
        PROF_TIMED(PROF_FIELD_SURROUND, field_surround_process_interleaved(wrapper->fieldSurround, data, frames));
    if (wrapper->viperClarity && wrapper->viperClarity->enabled)
        PROF_TIMED(PROF_CLARITY, viper_clarity_process_interleaved(wrapper->viperClarity, data, frames));
    if (wrapper->viperAgc && wrapper->viperAgc->enabled)
        PROF_TIMED(PROF_AGC, viper_agc_process_interleaved(wrapper->viperAgc, data, frames));
}

/* Time-domain post chain after the JamesDSP core, in this order: PEQ ->
 * Dynamic EQ -> ViPER extras -> Tape -> Loudness (must see the corrected
 * signal) -> LUFS targeting on the final program. Dynamic EQ and Tape are
 * also called while disabled until their fade-out has drained. */
static bool postChainActive(const JamesDspWrapper* wrapper)
{
    return (wrapper->parametricEq && wrapper->parametricEq->isEnabled()) ||
           (wrapper->dynamicEq && dynamicEq_is_active(wrapper->dynamicEq)) ||
           extrasActive(wrapper) ||
           (wrapper->tape && tape_is_active(wrapper->tape)) ||
           (wrapper->loudnessCorrection && wrapper->loudnessCorrection->isEnabled()) ||
           (wrapper->lufsNormalizer && wrapper->lufsNormalizer->enabled);
}

static void postChainProcess(const JamesDspWrapper* wrapper, float* data, size_t frames)
{
    if (wrapper->parametricEq && wrapper->parametricEq->isEnabled())
        PROF_TIMED(PROF_PEQ, wrapper->parametricEq->processInterleaved(data, frames));
    if (wrapper->dynamicEq && dynamicEq_is_active(wrapper->dynamicEq))
        PROF_TIMED(PROF_DYNAMIC_EQ, dynamicEq_process_interleaved(wrapper->dynamicEq, data, frames));
    if (extrasActive(wrapper))
        extrasProcess(wrapper, data, frames);
    if (wrapper->tape && tape_is_active(wrapper->tape))
        PROF_TIMED(PROF_TAPE, tape_process_interleaved(wrapper->tape, data, frames));
    if (wrapper->loudnessCorrection && wrapper->loudnessCorrection->isEnabled())
        PROF_TIMED(PROF_LOUDNESS, wrapper->loudnessCorrection->processInterleaved(data, frames));
    if (wrapper->lufsNormalizer && wrapper->lufsNormalizer->enabled)
        PROF_TIMED(PROF_LUFS, lufs_normalizer_process_interleaved(wrapper->lufsNormalizer, data, frames));
}

/*
 * Full chain on float: core -> post chain -> post gain + limiter. The limiter
 * runs last (deferOutputControl), so nothing after it can push a peak over
 * full scale.
 */
static void processChainFloat(JamesDspWrapper* wrapper, JamesDSPLib* dsp, float* in, float* out, size_t frames)
{
    PROF_TIMED(PROF_CORE_TOTAL, dsp->processFloatMultiplexd(dsp, in, out, frames));
    postChainProcess(wrapper, out, frames);
    JamesDSPOutputControl(dsp, out, frames);
}

/*
 * PCM16: the whole chain runs in float on a retained scratch buffer and is
 * converted back once. Letting the core convert to 16-bit itself would clamp
 * any peak the deferred limiter has not seen yet.
 */
static void processChainInt16(JamesDspWrapper* wrapper, JamesDSPLib* dsp, const short* in, short* out, size_t frames)
{
    if (wrapper->pcm16Scratch.size() < frames * 2)
        wrapper->pcm16Scratch.resize(frames * 2);
    float* tmp = wrapper->pcm16Scratch.data();
    for (size_t i = 0; i < frames * 2; ++i)
        tmp[i] = (float)(in[i]) / 32768.0f;
    processChainFloat(wrapper, dsp, tmp, tmp, frames);
    for (size_t i = 0; i < frames * 2; ++i)
    {
        float v = tmp[i] * 32768.0f;
        if (v > 32767.0f) v = 32767.0f;
        if (v < -32768.0f) v = -32768.0f;
        out[i] = (short)v;
    }
}

/* Counts one processed block and its whole-call time. */
static void profileBlock(uint64_t startNs, size_t frames)
{
    auto& p = audioProfiler();
    if (!p.enabled.load(std::memory_order_relaxed))
        return;
    p.add(PROF_NATIVE_TOTAL, AudioProfiler::now() - startNs);
    p.blocks.fetch_add(1, std::memory_order_relaxed);
    p.frames.fetch_add(frames, std::memory_order_relaxed);
}

extern "C"
JNIEXPORT void JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_processInt16(JNIEnv *env, jobject obj, jlong self, jshortArray inputObj, jshortArray outputObj, jint offset, jint size)
{
    DECLARE_DSP_V

    if(inputObj == nullptr || outputObj == nullptr)
        return;
    if(offset < 0)
        offset = 0;
    const jsize inputArrayLength = env->GetArrayLength(inputObj);
    const jsize outputArrayLength = env->GetArrayLength(outputObj);
    const jsize inputLength = size < 0 ? inputArrayLength - offset : size;
    if(offset > inputArrayLength || inputLength < 2 || (inputLength & 1) != 0 ||
       inputLength > inputArrayLength - offset || outputArrayLength < inputLength)
        return;

    const uint64_t start = AudioProfiler::now();
    const size_t frames = inputLength / 2;
    if (env->IsSameObject(inputObj, outputObj))
    {
        auto input = env->GetShortArrayElements(inputObj, nullptr);
        if(input == nullptr)
            return;
        // In-place path: the output lives at input[offset..]
        processChainInt16(wrapper, dsp, input + offset, input + offset, frames);
        env->ReleaseShortArrayElements(inputObj, input, 0);
        profileBlock(start, frames);
        return;
    }

    auto input = env->GetShortArrayElements(inputObj, nullptr);
    auto output = env->GetShortArrayElements(outputObj, nullptr);
    if(input == nullptr || output == nullptr)
    {
        if(input != nullptr) env->ReleaseShortArrayElements(inputObj, input, JNI_ABORT);
        if(output != nullptr) env->ReleaseShortArrayElements(outputObj, output, JNI_ABORT);
        return;
    }
    // DSP пишет в output[0..], поэтому PEQ и loudness тоже должны
    // читать/писать с начала буфера. Раньше использовался offsetIdx * 2,
    // что при offset > 0 приводило к обработке мусора и пропуску начала.
    processChainInt16(wrapper, dsp, input + offset, output, frames);

    env->ReleaseShortArrayElements(inputObj, input, JNI_ABORT);
    env->ReleaseShortArrayElements(outputObj, output, 0);
    profileBlock(start, frames);
}

/*
 * The integer entry points (unused by the rootless service) skip the wrapper's
 * post chain, so the core keeps its own limiter for the duration of the call.
 */
struct CoreLimiterScope
{
    JamesDSPLib* dsp;
    explicit CoreLimiterScope(JamesDSPLib* d) : dsp(d) { dsp->deferOutputControl = 0; }
    ~CoreLimiterScope() { dsp->deferOutputControl = 1; }
};

extern "C"
JNIEXPORT void JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_processInt32(JNIEnv *env, jobject obj, jlong self, jintArray inputObj, jintArray outputObj, jint offset, jint size)
{
    DECLARE_DSP_V
    CoreLimiterScope coreLimiter(dsp);

    if(inputObj == nullptr || outputObj == nullptr)
        return;
    if(offset < 0)
        offset = 0;
    const jsize inputArrayLength = env->GetArrayLength(inputObj);
    const jsize outputArrayLength = env->GetArrayLength(outputObj);
    const jsize inputLength = size < 0 ? inputArrayLength - offset : size;
    if(offset > inputArrayLength || inputLength < 2 || (inputLength & 1) != 0 ||
       inputLength > inputArrayLength - offset || outputArrayLength < inputLength)
        return;

    if (env->IsSameObject(inputObj, outputObj))
    {
        auto input = env->GetIntArrayElements(inputObj, nullptr);
        if(input == nullptr)
            return;
        dsp->processInt32Multiplexd(dsp, input + offset, input + offset, inputLength / 2);
        env->ReleaseIntArrayElements(inputObj, input, 0);
        return;
    }

    auto input = env->GetIntArrayElements(inputObj, nullptr);
    auto output = env->GetIntArrayElements(outputObj, nullptr);
    if(input == nullptr || output == nullptr)
    {
        if(input != nullptr) env->ReleaseIntArrayElements(inputObj, input, JNI_ABORT);
        if(output != nullptr) env->ReleaseIntArrayElements(outputObj, output, JNI_ABORT);
        return;
    }
    dsp->processInt32Multiplexd(dsp, input + offset, output, inputLength / 2);
    env->ReleaseIntArrayElements(inputObj, input, JNI_ABORT);
    env->ReleaseIntArrayElements(outputObj, output, 0);
}

extern "C"
JNIEXPORT jbooleanArray JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_processInt24Packed(JNIEnv *env, jobject obj, jlong self, jbooleanArray inputObj)
{
    /* We need to use jbooleanArray (= unsigned 8-bit) instead of jbyteArray (= signed 8-bit) here! */

    // Return inputObj if DECLARE failed
    DECLARE_DSP(inputObj)
    CoreLimiterScope coreLimiter(dsp);

    auto inputLength = env->GetArrayLength(inputObj);
    /* BUG-12: the multiplexed PCM24 entry point takes a FRAME count.
     * Interleaved stereo packed PCM24 = 3 bytes per sample x 2 channels
     * = 6 bytes per frame; the previous inputLength/2 tripled it. */
    if (inputLength < 6 || (inputLength % 6) != 0)
    {
        LOGE("JamesDspWrapper::processInt24Packed: length %d is not a whole number of stereo frames", (int)inputLength);
        return inputObj;
    }
    auto outputObj = env->NewBooleanArray(inputLength);
    if (outputObj == nullptr)
        return nullptr;

    auto input = env->GetBooleanArrayElements(inputObj, nullptr);
    if (input == nullptr)
        return outputObj;
    auto output = env->GetBooleanArrayElements(outputObj, nullptr);
    if (output == nullptr)
    {
        env->ReleaseBooleanArrayElements(inputObj, input, JNI_ABORT);
        return outputObj;
    }
    dsp->processInt24PackedMultiplexd(dsp, input, output, inputLength / 6);
    env->ReleaseBooleanArrayElements(inputObj, input, JNI_ABORT);
    env->ReleaseBooleanArrayElements(outputObj, output, 0);
    return outputObj;
}

extern "C"
JNIEXPORT jintArray JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_processInt8U24(JNIEnv *env, jobject obj, jlong self, jintArray inputObj)
{
    // Return inputObj if DECLARE failed
    DECLARE_DSP(inputObj)
    CoreLimiterScope coreLimiter(dsp);

    auto inputLength = env->GetArrayLength(inputObj);
    auto outputObj = env->NewIntArray(inputLength);

    auto input = env->GetIntArrayElements(inputObj, nullptr);
    auto output = env->GetIntArrayElements(outputObj, nullptr);
    dsp->processInt8_24Multiplexd(dsp, input, output, inputLength / 2);
    env->ReleaseIntArrayElements(inputObj, input, JNI_ABORT);
    env->ReleaseIntArrayElements(outputObj, output, 0);
    return outputObj;
}

extern "C"
JNIEXPORT void JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_processFloat(JNIEnv *env, jobject obj, jlong self, jfloatArray inputObj, jfloatArray outputObj, jint offset, jint size)
{
    DECLARE_DSP_V

    if(inputObj == nullptr || outputObj == nullptr)
        return;
    if(offset < 0)
        offset = 0;
    const jsize inputArrayLength = env->GetArrayLength(inputObj);
    const jsize outputArrayLength = env->GetArrayLength(outputObj);
    const jsize inputLength = size < 0 ? inputArrayLength - offset : size;
    if(offset > inputArrayLength || inputLength < 2 || (inputLength & 1) != 0 ||
       inputLength > inputArrayLength - offset || outputArrayLength < inputLength)
        return;

    const uint64_t start = AudioProfiler::now();
    const size_t frames = inputLength / 2;
    if (env->IsSameObject(inputObj, outputObj))
    {
        auto input = env->GetFloatArrayElements(inputObj, nullptr);
        if(input == nullptr)
            return;
        // In-place path: the output lives at input[offset..]
        processChainFloat(wrapper, dsp, input + offset, input + offset, frames);
        env->ReleaseFloatArrayElements(inputObj, input, 0);
        profileBlock(start, frames);
        return;
    }

    auto input = env->GetFloatArrayElements(inputObj, nullptr);
    auto output = env->GetFloatArrayElements(outputObj, nullptr);
    if(input == nullptr || output == nullptr)
    {
        if(input != nullptr) env->ReleaseFloatArrayElements(inputObj, input, JNI_ABORT);
        if(output != nullptr) env->ReleaseFloatArrayElements(outputObj, output, JNI_ABORT);
        return;
    }

    // DSP пишет в output[0..], поэтому PEQ и loudness тоже должны
    // читать/писать с начала буфера. Раньше использовался offset * 2,
    // что при offset > 0 приводило к обработке мусора и пропуску начала.
    processChainFloat(wrapper, dsp, input + offset, output, frames);

    env->ReleaseFloatArrayElements(inputObj, input, JNI_ABORT);
    env->ReleaseFloatArrayElements(outputObj, output, 0);
    profileBlock(start, frames);
}

extern "C"
JNIEXPORT void JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setProfiling(JNIEnv *env, jobject obj, jlong self, jboolean enable)
{
    DECLARE_DSP_V
    auto& p = audioProfiler();
    if (enable)
    {
        for (int i = 0; i < PROF_STAGE_COUNT; ++i)
        {
            p.sumNs[i].store(0, std::memory_order_relaxed);
            p.maxNs[i].store(0, std::memory_order_relaxed);
        }
        p.blocks.store(0, std::memory_order_relaxed);
        p.frames.store(0, std::memory_order_relaxed);
        p.enabled.store(true, std::memory_order_relaxed);
        dsp->profileCtx = nullptr;
        __atomic_store_n(&dsp->profileHook, coreStageTimed, __ATOMIC_RELEASE);
    }
    else
    {
        p.enabled.store(false, std::memory_order_relaxed);
        __atomic_store_n(&dsp->profileHook, (void (*)(void*, int, uint64_t))nullptr, __ATOMIC_RELEASE);
    }
}

/*
 * Drains the profiling window. Layout:
 *   [0] blocks, [1] frames, [2] engine sample rate,
 *   [3] graphic EQ added delay in samples (linear phase only), [4] core chain timed (0/1),
 *   then per stage (ProfStage order): sumNs, maxNs, enabled (0/1).
 */
extern "C"
JNIEXPORT jdoubleArray JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_takeProfile(JNIEnv *env, jobject obj, jlong self)
{
    DECLARE_DSP(nullptr)
    auto& p = audioProfiler();

    const int header = 5;
    std::vector<double> out(header + PROF_STAGE_COUNT * 3, 0.0);
    out[0] = (double)p.blocks.exchange(0);
    out[1] = (double)p.frames.exchange(0);
    out[2] = dsp->fs;
    out[3] = dsp->arbMag.linearPhase ? dsp->arbMag.instance.filterLen / 2.0 : 0.0;
    out[4] = dsp->profileHook != nullptr ? 1.0 : 0.0;

    const bool enabled[PROF_STAGE_COUNT] = {
        dsp->tubeEnabled != 0,
        dsp->nosR2REnabled != 0,
        dsp->harmonicExpanderEnabled != 0,
        dsp->subHarmonicExpanderEnabled != 0,
        dsp->compEnabled != 0,
        dsp->bassBoostEnabled != 0,
        dsp->equalizerEnabled != 0,
        dsp->arbitraryMagEnabled != 0,
        dsp->convolverEnabled != 0 && dsp->conv.process != nullptr,
        dsp->ddcEnabled != 0,
        dsp->liveprogEnabled != 0,
        dsp->crossfeedEnabled != 0,
        dsp->sterEnhEnabled != 0,
        dsp->reverbEnabled != 0,
        true, // smooth volume gain always runs
        wrapper->parametricEq && wrapper->parametricEq->isEnabled(),
        wrapper->dynamicEq && dynamicEq_is_active(wrapper->dynamicEq),
        wrapper->fetCompressor && wrapper->fetCompressor->enabled,
        wrapper->cure && wrapper->cure->enabled,
        wrapper->fieldSurround && wrapper->fieldSurround->enabled,
        wrapper->viperClarity && wrapper->viperClarity->enabled,
        wrapper->viperAgc && wrapper->viperAgc->enabled,
        wrapper->tape && tape_is_active(wrapper->tape),
        wrapper->loudnessCorrection && wrapper->loudnessCorrection->isEnabled(),
        wrapper->lufsNormalizer && wrapper->lufsNormalizer->enabled,
        dsp->outputControlEnabled != 0,
        true,
        true,
    };
    for (int i = 0; i < PROF_STAGE_COUNT; ++i)
    {
        out[header + i * 3] = (double)p.sumNs[i].exchange(0);
        out[header + i * 3 + 1] = (double)p.maxNs[i].exchange(0);
        out[header + i * 3 + 2] = enabled[i] ? 1.0 : 0.0;
    }

    auto result = env->NewDoubleArray((jsize)out.size());
    if (result != nullptr)
        env->SetDoubleArrayRegion(result, 0, (jsize)out.size(), out.data());
    return result;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setLimiter(JNIEnv *env, jobject obj, jlong self, jboolean enable, jfloat threshold, jfloat release)
{
    DECLARE_DSP_B
    JamesDSPSetOutputControlEnabled(dsp, enable ? 1 : 0);
    JLimiterSetCoefficients(dsp, threshold, release);
    return true;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setSmoothVolumeGain(JNIEnv *env, jobject obj, jlong self, jdouble gainDb)
{
    DECLARE_DSP_B
    JamesDSPSetSmoothVolumeGain(dsp, gainDb);
    return true;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setPostGain(JNIEnv *env, jobject obj, jlong self, jfloat gain)
{
    DECLARE_DSP_B
    JamesDSPSetPostGain(dsp, gain);
    return true;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setMultiEqualizer(JNIEnv *env, jobject obj, jlong self,
                                                                                   jboolean enable, jint filterType, jint interpolationMode,
                                                                                   jdoubleArray bands)
{
    DECLARE_DSP_B

    if(env->GetArrayLength(bands) != 30)
    {
        LOGE("JamesDspWrapper::setMultiEqualizer: Invalid EQ data. 30 semicolon-separated fields expected, "
                      "found %d fields instead.", env->GetArrayLength(bands));
        return false;
    }

    if(bands == nullptr)
    {
        LOGW("JamesDspWrapper::setMultiEqualizer: EQ band pointer is NULL. Disabling EQ");
        MultimodalEqualizerDisable(dsp);
        return true;
    }

    if(enable)
    {
        auto* nativeBands = (env->GetDoubleArrayElements(bands, nullptr));
        MultimodalEqualizerAxisInterpolation(dsp, interpolationMode, filterType, nativeBands, nativeBands + 15);
        env->ReleaseDoubleArrayElements(bands, nativeBands, JNI_ABORT);
        MultimodalEqualizerEnable(dsp, 1);
    }
    else
    {
        MultimodalEqualizerDisable(dsp);
    }
    return true;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setVdc(JNIEnv *env, jobject obj, jlong self,
                                                                       jboolean enable, jstring vdcContents)
{
    DECLARE_DSP_B
    if(enable)
    {
        const char *nativeString = env->GetStringUTFChars(vdcContents, nullptr);
        DDCStringParser(dsp, (char*)nativeString);
        env->ReleaseStringUTFChars(vdcContents, nativeString);

        int ret = DDCEnable(dsp, 1);
        if (ret <= 0)
        {
            LOGE("JamesDspWrapper::setVdc: Call to DDCEnable(wrapper->dsp) failed. Invalid DDC parameter?");
            LOGE("JamesDspWrapper::setVdc: Disabling DDC engine");
            env->CallVoidMethod(wrapper->callbackInterface, wrapper->callbackOnVdcParseError);

            DDCDisable(dsp);
            return false;
        }
    }
    else
    {
        DDCDisable(dsp);
    }
    return true;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setCompander(JNIEnv *env, jobject obj, jlong self,
                                                                              jboolean enable, jfloat timeConstant, jint granularity, jint tfresolution, jdoubleArray bands)
{
    DECLARE_DSP_B

    if(bands == nullptr)
    {
        LOGW("JamesDspWrapper::setCompander: Compander band pointer is NULL. Disabling compander");
        CompressorDisable(dsp);
        return true;
    }

    if(env->GetArrayLength(bands) != 14)
    {
        LOGE("JamesDspWrapper::setCompander: Invalid compander data. 14 semicolon-separated fields expected, "
             "found %d fields instead.", env->GetArrayLength(bands));
        return false;
    }

    if(enable)
    {
        // Disable before re-configuring so the realtime thread never touches a
        // half-updated state (fixes stuck/garbled compander state on preset switch)
        CompressorDisable(dsp);
        CompressorSetParam(dsp, timeConstant, granularity, tfresolution, 0);
        auto* nativeBands = (env->GetDoubleArrayElements(bands, nullptr));
        CompressorSetGain(dsp, nativeBands, nativeBands + 7, 1);
        env->ReleaseDoubleArrayElements(bands, nativeBands, JNI_ABORT);
        CompressorEnable(dsp, 1);
    }
    else
    {
        CompressorDisable(dsp);
    }
    return true;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setReverb(JNIEnv *env, jobject obj, jlong self,
                                                                          jboolean enable, jint preset)
{
    DECLARE_DSP_B
    if(enable)
    {
        // Disable before re-configuring: Reverb_SetParam rewrites the reverb
        // state that the realtime thread is reading (stuck/garbled reverb)
        ReverbDisable(dsp);
        Reverb_SetParam(dsp, preset);
        ReverbEnable(dsp);
    }
    else
    {
        ReverbDisable(dsp);
    }
    return true;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setConvolver(JNIEnv *env, jobject obj, jlong self,
                                                                             jboolean enable, jfloatArray impulseResponse,
                                                                             jint irChannels, jint irFrames)
{
    DECLARE_DSP_B

    int success = 1;
    if(env->GetArrayLength(impulseResponse) <= 0)
    {
        LOGW("JamesDspWrapper::setConvolver: Impulse response array is empty. Disabling convolver");
        enable = false;
    }

    if(enable)
    {
        if(irFrames <= 0)
        {
            LOGW("JamesDspWrapper::setConvolver: Impulse response has zero frames");
        }

        LOGD("JamesDspWrapper::setConvolver: Impulse response loaded: channels=%d, frames=%d", irChannels, irFrames);

        Convolver1DDisable(dsp);

        auto* nativeImpulse = (env->GetFloatArrayElements(impulseResponse, nullptr));
        success = Convolver1DLoadImpulseResponse(dsp, nativeImpulse, irChannels, irFrames, 1);
        env->ReleaseFloatArrayElements(impulseResponse, nativeImpulse, JNI_ABORT);
    }

    if(enable)
        Convolver1DEnable(dsp);
    else
        Convolver1DDisable(dsp);

    if(success <= 0)
    {
        LOGD("JamesDspWrapper::setConvolver: Failed to update convolver. Convolver1DLoadImpulseResponse returned an error.");
        return false;
    }

    return true;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setEqPhaseMode(JNIEnv *env, jobject obj, jlong self, jboolean linearPhase)
{
    DECLARE_DSP_B
    ArbitraryResponseEqualizerSetPhaseMode(dsp, linearPhase ? 1 : 0);
    return true;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setGraphicEq(JNIEnv *env, jobject obj, jlong self,
                                                                             jboolean enable, jstring graphicEq)
{
    DECLARE_DSP_B
    if(graphicEq == nullptr || env->GetStringUTFLength(graphicEq) <= 0)
    {
        LOGE("JamesDspWrapper::setGraphicEq: graphicEq is empty or NULL. Disabling graphic eq.");
        enable = false;
    }

    if(enable)
    {
        const char *nativeString = env->GetStringUTFChars(graphicEq, nullptr);
        ArbitraryResponseEqualizerStringParser(dsp, (char*)nativeString);
        env->ReleaseStringUTFChars(graphicEq, nativeString);

        ArbitraryResponseEqualizerEnable(dsp, 1);
    }
    else
        ArbitraryResponseEqualizerDisable(dsp);

    return true;
}

/* The same, with a curve per ear. Sent only when the parametric EQ has a band
   assigned to one channel, which most people will never do, so the ordinary
   single-curve call above is left exactly as it was. */
extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setGraphicEqStereo(JNIEnv *env, jobject obj, jlong self,
                                                                             jboolean enable, jstring eqLeft, jstring eqRight)
{
    DECLARE_DSP_B
    if(eqLeft == nullptr || eqRight == nullptr ||
       env->GetStringUTFLength(eqLeft) <= 0 || env->GetStringUTFLength(eqRight) <= 0)
    {
        LOGE("JamesDspWrapper::setGraphicEqStereo: a curve is empty or NULL. Disabling graphic eq.");
        enable = false;
    }

    if(enable)
    {
        const char *nativeLeft = env->GetStringUTFChars(eqLeft, nullptr);
        const char *nativeRight = env->GetStringUTFChars(eqRight, nullptr);
        ArbitraryResponseEqualizerStringParserStereo(dsp, (char*)nativeLeft, (char*)nativeRight);
        env->ReleaseStringUTFChars(eqLeft, nativeLeft);
        env->ReleaseStringUTFChars(eqRight, nativeRight);
        ArbitraryResponseEqualizerEnable(dsp, 1);
    }
    else
        ArbitraryResponseEqualizerDisable(dsp);

    return true;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setCrossfeed(JNIEnv *env, jobject obj, jlong self,
                                                                             jboolean enable, jint mode, jint customFcut, jint customFeed)
{
    DECLARE_DSP_B
    // Disable before re-configuring: CrossfeedChangeMode/BS2BInit rewrite state
    // that the realtime thread is reading (stuck crossfeed on mode switch)
    CrossfeedDisable(dsp);
    if(mode == 99)
    {
        memset(&dsp->advXF.bs2b, 0, sizeof(dsp->advXF.bs2b));
        BS2BInit(&dsp->advXF.bs2b[1], (unsigned int)dsp->fs, ((unsigned int)customFcut | ((unsigned int)customFeed << 16)));
        dsp->advXF.mode = 1;
    }
    else
    {
       CrossfeedChangeMode(dsp, mode);
    }

    if(enable)
        CrossfeedEnable(dsp, 1);
    else
        CrossfeedDisable(dsp);

    return true;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setBassBoost(JNIEnv *env, jobject obj, jlong self,
                                                                             jboolean enable, jfloat maxGain)
{
    DECLARE_DSP_B
    if(enable)
    {
        BassBoostSetParam(dsp, maxGain);
        BassBoostEnable(dsp);
    }
    else
    {
        BassBoostDisable(dsp);
    }
    return true;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setStereoEnhancement(JNIEnv *env, jobject obj, jlong self,
                                                                                     jboolean enable, jfloat level)
{
    DECLARE_DSP_B
    StereoEnhancementDisable(dsp);
    StereoEnhancementSetParam(dsp, level / 100.0f);
    if(enable)
    {
        StereoEnhancementEnable(dsp);
    }
    return true;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setVacuumTube(JNIEnv *env, jobject obj, jlong self,
                                                                              jboolean enable, jfloat level)
{
    DECLARE_DSP_B
    if(enable)
    {
        VacuumTubeSetGain(dsp, level / 100.0f);
        VacuumTubeEnable(dsp);
    }
    else
    {
        VacuumTubeDisable(dsp);
    }
    return true;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setHarmonicExpander(JNIEnv *env, jobject obj, jlong self,
    jboolean enable, jfloatArray harmonicGains, jfloat crossoverFreq, jfloat mix)
{
    DECLARE_DSP_B
    jfloat gains[9] = {0};
    if (harmonicGains != nullptr)
    {
        jsize len = env->GetArrayLength(harmonicGains);
        if (len > 9) len = 9;
        env->GetFloatArrayRegion(harmonicGains, 0, len, gains);
    }
    if (enable)
    {
        HarmonicExpanderSetParam(dsp, gains, crossoverFreq, mix / 100.0f);
        HarmonicExpanderEnable(dsp);
    }
    else
    {
        HarmonicExpanderDisable(dsp);
    }
    return true;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setSubHarmonicExpander(JNIEnv *env, jobject obj, jlong self,
    jboolean enable, jfloatArray subHarmonicGains, jfloat crossoverFreq, jfloat mix)
{
    DECLARE_DSP_B
    jfloat gains[9] = {0};
    if (subHarmonicGains != nullptr)
    {
        jsize len = env->GetArrayLength(subHarmonicGains);
        if (len > 9) len = 9;
        env->GetFloatArrayRegion(subHarmonicGains, 0, len, gains);
    }
    if (enable)
    {
        SubHarmonicExpanderSetParam(dsp, gains, crossoverFreq, mix / 100.0f);
        SubHarmonicExpanderEnable(dsp);
    }
    else
    {
        SubHarmonicExpanderDisable(dsp);
    }
    return true;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setNosR2R(JNIEnv *env, jobject obj, jlong self,
                                                                            jboolean enable, jdouble targetRate, jint bitDepth,
                                                                            jdouble resistorTolerance, jint deviationGrowth,
                                                                            jint harmony, jlong serialNumber,
                                                                            jdouble jitterAmount, jdouble harmonicsAmount, jboolean invertPhase)
{
    DECLARE_DSP_B
    if(enable)
    {
        NosR2RSetParam(dsp, targetRate, bitDepth, resistorTolerance, deviationGrowth,
                       harmony, (long)serialNumber, jitterAmount, harmonicsAmount, invertPhase ? 1 : 0);
        NosR2REnable(dsp);
    }
    else
    {
        NosR2RDisable(dsp);
    }
    return true;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setLiveprog(JNIEnv *env, jobject obj, jlong self,
                                                                            jboolean enable, jstring id, jstring liveprogContent)
{
    DECLARE_DSP_B

    // Attach log listener
    setStdOutHandler(receiveLiveprogStdOut, wrapper);

    LiveProgDisable(dsp);

    const char *nativeString = env->GetStringUTFChars(liveprogContent, nullptr);
    if(nativeString == nullptr)
        return false;
    if(strlen(nativeString) < 1) {
        LOGD("JamesDspWrapper::setLiveprog: empty file")
        env->ReleaseStringUTFChars(liveprogContent, nativeString);
        return true;
    }

    env->CallVoidMethod(wrapper->callbackInterface, wrapper->callbackOnLiveprogExec, id);

    int ret = LiveProgStringParser(dsp, (char*)nativeString); // Ignore constness, libjamesdsp does not modify it
    env->ReleaseStringUTFChars(liveprogContent, nativeString);

    // NSEEL_code_getcodeerror may return NULL; route it through std::string so
    // NewStringUTF never receives a dangling or null pointer
    const char *compileError = NSEEL_code_getcodeerror(dsp->eel.vm);
    const std::string errorString = compileError != nullptr ? compileError : "";
    if(!errorString.empty())
    {
        LOGW("JamesDspWrapper::setLiveprog: NSEEL_code_getcodeerror: Syntax error in script file, cannot load. Reason: %s", errorString.c_str());
    }
    if(ret <= 0)
    {
        LOGW("JamesDspWrapper::setLiveprog: %s", checkErrorCode(ret));
    }

    jstring errorStringJni = env->NewStringUTF(errorString.c_str());
    env->CallVoidMethod(wrapper->callbackInterface, wrapper->callbackOnLiveprogResult, ret, id, errorStringJni);
    env->DeleteLocalRef(errorStringJni);

    // Only enable the engine when the script actually compiled; a broken
    // script must never enter the audio path
    if(enable && ret > 0)
        LiveProgEnable(dsp);
    else
        LiveProgDisable(dsp);
    return ret > 0;
}


extern "C" JNIEXPORT jobject JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_enumerateEelVariables(JNIEnv *env, jobject obj, jlong self)
{
    auto array = JArrayList(env);

    // Return empty array if DECLARE failed
    DECLARE_DSP(array.getJavaReference())

    // The VM table is rebuilt by LiveProgStringParser (under jdsp_lock) when a
    // script is (re)loaded; enumerate under the same lock and bail out when no
    // VM exists, otherwise this races with the parser and can read freed memory
    jdsp_lock(dsp);
    if(dsp->eel.vm == nullptr)
    {
        jdsp_unlock(dsp);
        return array.getJavaReference();
    }

    auto *ctx = (compileContext*)dsp->eel.vm;
    for (int i = 0; i < ctx->varTable_numBlocks; i++)
    {
        for (int j = 0; j < NSEEL_VARS_PER_BLOCK; j++)
        {
            // TODO fix string handling (broke after last libjamesdsp update)
            const char *valid = nullptr;//(char*)GetStringForIndex(ctx->region_context, ctx->varTable_Values[i][j], 1);
            bool isString = valid;

            if (ctx->varTable_Names[i][j])
            {
                const char* name = ctx->varTable_Names[i][j];
                // Keep the string in a named local: std::to_string(...).c_str()
                // returns a pointer into a temporary that dies at the end of
                // the full expression (dangling pointer / use-after-free)
                const std::string numericValue = isString
                    ? std::string()
                    : std::to_string(ctx->varTable_Values[i][j]);
                const char* value = isString ? valid : numericValue.c_str();

                auto var = EelVmVariable(env, name, value, isString);
                array.add(var.getJavaReference());
            }
        }
    }

    jdsp_unlock(dsp);
    return array.getJavaReference();
}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_manipulateEelVariable(JNIEnv *env, jobject obj, jlong self,
                                                                                      jstring name, jfloat value)
{
    DECLARE_DSP_B
    const char *nativeName = env->GetStringUTFChars(name, nullptr);
    if(nativeName == nullptr)
        return false;

    // Writing varTable_Values races with script execution on the audio thread;
    // do it under jdsp_lock, and bail out when no VM is loaded
    jdsp_lock(dsp);
    if(dsp->eel.vm == nullptr)
    {
        jdsp_unlock(dsp);
        env->ReleaseStringUTFChars(name, nativeName);
        return false;
    }

    auto* ctx = (compileContext*)dsp->eel.vm;
    for (int i = 0; i < ctx->varTable_numBlocks; i++)
    {
        for (int j = 0; j < NSEEL_VARS_PER_BLOCK; j++)
        {
            if(!ctx->varTable_Names[i][j] || std::strcmp(ctx->varTable_Names[i][j], nativeName) != 0)
                continue;

            const char *valid = nullptr;//(char*)GetStringForIndex(ctx->region_context, ctx->varTable_Values[i][j], 1);
            if(valid)
            {
                LOGE("JamesDspWrapper::manipulateEelVariable: variable '%s' is a string; currently only numerical variables can be manipulated", nativeName);
                jdsp_unlock(dsp);
                env->ReleaseStringUTFChars(name, nativeName);
                return false;
            }

            ctx->varTable_Values[i][j] = value;

            jdsp_unlock(dsp);
            env->ReleaseStringUTFChars(name, nativeName);
            return true;
        }
    }

    LOGE("JamesDspWrapper::manipulateEelVariable: variable '%s' not found", nativeName);
    jdsp_unlock(dsp);
    env->ReleaseStringUTFChars(name, nativeName);
    return false;
}

extern "C" JNIEXPORT void JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_freezeLiveprogExecution(JNIEnv *env, jobject obj, jlong self,
                                                                                        jboolean freeze)
{
    DECLARE_DSP_V
    jdsp_lock(dsp);
    if(dsp->eel.vm != nullptr)
        dsp->eel.active = !freeze;
    jdsp_unlock(dsp);
}

extern "C" JNIEXPORT jstring JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_eelErrorCodeToString(JNIEnv *env,
                                                                                     jobject obj,
                                                                                     jint error_code)
{
    return env->NewStringUTF(checkErrorCode(error_code));
}

void receiveLiveprogStdOut(const char *buffer, void* userData)
{
    // Логирование в logcat (аналог fwrite(stdout) в Linux-версии)
    __android_log_print(ANDROID_LOG_INFO, "LiveProg", "%s", buffer);

    auto* self = static_cast<JamesDspWrapper*>(userData);
    if(self == nullptr || self->vm == nullptr || self->callbackInterface == nullptr)
    {
        LOGE("JamesDspWrapper::receiveLiveprogStdOut: Self reference is NULL");
        return;
    }

    /* BUG-07: obtain a JNIEnv for the CURRENT thread. The callback can fire
     * on the audio thread, which is not attached to the VM; using a JNIEnv
     * captured at alloc() time is a JNI error and crashed or leaked on some
     * devices. */
    JNIEnv* env = nullptr;
    bool attached = false;
    jint res = self->vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6);
    if (res == JNI_EDETACHED)
    {
        if (self->vm->AttachCurrentThread(&env, nullptr) != JNI_OK)
        {
            LOGE("JamesDspWrapper::receiveLiveprogStdOut: AttachCurrentThread failed");
            return;
        }
        attached = true;
    }
    else if (res != JNI_OK || env == nullptr)
    {
        LOGE("JamesDspWrapper::receiveLiveprogStdOut: GetEnv failed (%d)", res);
        return;
    }

    jstring msg = env->NewStringUTF(buffer);
    if (msg != nullptr)
    {
        env->CallVoidMethod(self->callbackInterface, self->callbackOnLiveprogOutput, msg);
        env->DeleteLocalRef(msg);
        if (env->ExceptionCheck())
        {
            LOGE("JamesDspWrapper::receiveLiveprogStdOut: exception in onLiveprogOutput");
            env->ExceptionDescribe();
            env->ExceptionClear();
        }
    }

    if (attached)
        self->vm->DetachCurrentThread();
}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setParametricEq(JNIEnv *env, jobject obj,
    jlong self, jboolean enable, jdouble sampleRate, jdouble preampDb,
    jdoubleArray freqArr, jdoubleArray gainArr, jdoubleArray qArr,
    jintArray typeArr, jintArray chanArr)
{
    DECLARE_WRAPPER_B
    if (wrapper->parametricEq == nullptr)
        return false;

    if (!enable)
    {
        wrapper->parametricEq->setEnabled(false);
        return true;
    }

    jsize count = env->GetArrayLength(freqArr);
    if (count <= 0 || count != env->GetArrayLength(gainArr) ||
        count != env->GetArrayLength(qArr) ||
        count != env->GetArrayLength(typeArr) ||
        count != env->GetArrayLength(chanArr))
    {
        LOGE("JamesDspWrapper::setParametricEq: array length mismatch or empty. count=%d", count);
        wrapper->parametricEq->setEnabled(false);
        return false;
    }

    auto* freqs  = env->GetDoubleArrayElements(freqArr, nullptr);
    auto* gains  = env->GetDoubleArrayElements(gainArr, nullptr);
    auto* qs     = env->GetDoubleArrayElements(qArr, nullptr);
    auto* types  = env->GetIntArrayElements(typeArr, nullptr);
    auto* chans  = env->GetIntArrayElements(chanArr, nullptr);

    std::vector<ParametricEqBandConfig> bands(count);
    for (jsize i = 0; i < count; ++i)
    {
        bands[i].filterType   = types[i];
        bands[i].frequency    = freqs[i];
        bands[i].gain         = gains[i];
        bands[i].q            = qs[i];
        bands[i].channelMode  = chans[i];
        bands[i].enabled      = true;
    }

    env->ReleaseDoubleArrayElements(freqArr, freqs, JNI_ABORT);
    env->ReleaseDoubleArrayElements(gainArr, gains, JNI_ABORT);
    env->ReleaseDoubleArrayElements(qArr, qs, JNI_ABORT);
    env->ReleaseIntArrayElements(typeArr, types, JNI_ABORT);
    env->ReleaseIntArrayElements(chanArr, chans, JNI_ABORT);

    wrapper->parametricEq->configure(sampleRate, bands.data(), bands.size(), preampDb);
    wrapper->parametricEq->setEnabled(true);

    LOGD("JamesDspWrapper::setParametricEq: configured %d bands, preamp=%.1f dB, sr=%.0f",
         count, preampDb, sampleRate);
    return true;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setDynamicEq(JNIEnv *env, jobject obj,
    jlong self, jboolean enable, jdouble sampleRate, jfloatArray configArr,
    jfloat mix, jint msMode)
{
    DECLARE_WRAPPER_B
    if (wrapper->dynamicEq == nullptr)
        return false;

    jsize length = configArr != nullptr ? env->GetArrayLength(configArr) : 0;
    if (length % DYNEQ_VALUES_PER_BAND != 0)
    {
        LOGE("JamesDspWrapper::setDynamicEq: config length %d is not a multiple of %d",
             length, DYNEQ_VALUES_PER_BAND);
        return false;
    }

    jsize count = length / DYNEQ_VALUES_PER_BAND;
    if (count > DYNEQ_MAX_BANDS)
        count = DYNEQ_MAX_BANDS;

    if (!enable || count == 0 || sampleRate <= 0.0)
    {
        dynamicEq_set_enabled(wrapper->dynamicEq, false);
        return true;
    }

    auto* config = env->GetFloatArrayElements(configArr, nullptr);
    if (config == nullptr)
        return false;

    dynamicEq_configure(wrapper->dynamicEq, sampleRate, config, (int)count);
    dynamicEq_set_mix_ms(wrapper->dynamicEq, (double)mix, (int)msMode);
    dynamicEq_set_enabled(wrapper->dynamicEq, true);

    env->ReleaseFloatArrayElements(configArr, config, JNI_ABORT);

    LOGD("JamesDspWrapper::setDynamicEq: configured %d bands, mix=%.0f%%, ms=%d, sr=%.0f",
         count, mix, msMode, sampleRate);
    return true;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setLoudnessCorrection(JNIEnv *env, jobject obj,
    jlong self, jboolean enable, jdouble sampleRate, jdouble referenceLevel,
    jdouble referenceOffset, jdouble attenuation, jdouble currentVolumeDb,
    jint mode)
{
    DECLARE_WRAPPER_B
    if (wrapper->loudnessCorrection == nullptr)
        return false;

    if (!enable)
    {
        wrapper->loudnessCorrection->setEnabled(false);
        return true;
    }

    // Biquad coefficients depend on sample rate; applying with sr=0 produces
    // invalid coefficients (division by zero). Skip until valid.
    if (sampleRate <= 0.0)
    {
        LOGW("JamesDspWrapper::setLoudnessCorrection: skipping, sample rate not yet known (%.0f)", sampleRate);
        return false;
    }

    wrapper->loudnessCorrection->configure(sampleRate, referenceLevel,
                                           referenceOffset, attenuation,
                                           (int)mode);
    wrapper->loudnessCorrection->setVolume(currentVolumeDb);
    wrapper->loudnessCorrection->setEnabled(true);

    LOGD("JamesDspWrapper::setLoudnessCorrection: refLevel=%.1f dB, refOffset=%.1f dB, att=%.2f, vol=%.1f dB, sr=%.0f, mode=%d",
         referenceLevel, referenceOffset, attenuation, currentVolumeDb, sampleRate, (int)mode);
    return true;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setLoudnessTuning(
    JNIEnv *env, jobject obj,
    jlong self,
    jdouble lsFreq, jdouble lsSlope, jdouble lsRatio,
    jdouble hsFreq, jdouble hsSlope, jdouble hsRatio,
    jdouble isoBasePhon, jdouble isoQ)
{
    DECLARE_WRAPPER_B
    if (wrapper->loudnessCorrection == nullptr)
        return false;

    wrapper->loudnessCorrection->setTuningParams(
        lsFreq, lsSlope, lsRatio,
        hsFreq, hsSlope, hsRatio,
        isoBasePhon, isoQ);

    LOGD("JamesDspWrapper::setLoudnessTuning: lsFreq=%.0f, lsSlope=%.2f, lsRatio=%.2f, "
         "hsFreq=%.0f, hsSlope=%.2f, hsRatio=%.3f, isoBasePhon=%.0f, isoQ=%.2f",
         lsFreq, lsSlope, lsRatio, hsFreq, hsSlope, hsRatio, isoBasePhon, isoQ);
    return true;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setLoudnessSubsonic(
    JNIEnv *env, jobject obj,
    jlong self, jboolean enable, jdouble freq, jint order, jdouble qFactor)
{
    DECLARE_WRAPPER_B
    if (wrapper->loudnessCorrection == nullptr)
        return false;

    wrapper->loudnessCorrection->setSubsonicFilter(
        enable, freq, (int)order, qFactor);

    LOGD("JamesDspWrapper::setLoudnessSubsonic: enable=%d, freq=%.1f Hz, order=%d, Q=%.3f",
         enable, freq, (int)order, qFactor);
    return true;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setLoudnessCorrectionVolume(JNIEnv *env, jobject obj,
    jlong self, jdouble currentVolumeDb)
{
    DECLARE_WRAPPER_B
    if (wrapper->loudnessCorrection == nullptr)
        return false;

    wrapper->loudnessCorrection->setVolume(currentVolumeDb);
    return true;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setLufsNormalizer(JNIEnv *env, jobject obj,
    jlong self, jboolean enable, jdouble sampleRate, jdouble targetLufs,
    jdouble maxGainDb, jint mode)
{
    DECLARE_WRAPPER_B
    if (wrapper->lufsNormalizer == nullptr)
        return false;

    if (!enable)
    {
        lufs_normalizer_set_enabled(wrapper->lufsNormalizer, false);
        return true;
    }

    // K-weighting coefficients and window sizes depend on the sample rate;
    // applying with sr=0 would produce invalid filters. Re-applied when the
    // rate becomes known.
    if (sampleRate <= 0.0)
    {
        LOGW("JamesDspWrapper::setLufsNormalizer: skipping, sample rate not yet known (%.0f)", sampleRate);
        return false;
    }

    lufs_normalizer_configure(wrapper->lufsNormalizer, sampleRate,
                              targetLufs, maxGainDb, (int)mode);
    lufs_normalizer_set_enabled(wrapper->lufsNormalizer, true);

    LOGD("JamesDspWrapper::setLufsNormalizer: target=%.1f LUFS, maxGain=%.1f dB, mode=%d, sr=%.0f",
         targetLufs, maxGainDb, (int)mode, sampleRate);
    return true;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setFetCompressor(JNIEnv *env, jobject obj,
    jlong self, jboolean enable, jdouble sampleRate, jdouble thresholdDb,
    jdouble ratio, jdouble attackMs, jdouble releaseMs, jdouble makeupDb)
{
    DECLARE_WRAPPER_B
    if (wrapper->fetCompressor == nullptr)
        return false;

    if (!enable)
    {
        fet_compressor_set_enabled(wrapper->fetCompressor, false);
        return true;
    }

    // Attack/release coefficients depend on the sample rate; re-applied when
    // the rate becomes known.
    if (sampleRate <= 0.0)
    {
        LOGW("JamesDspWrapper::setFetCompressor: skipping, sample rate not yet known (%.0f)", sampleRate);
        return false;
    }

    fet_compressor_configure(wrapper->fetCompressor, sampleRate,
                             thresholdDb, ratio, attackMs, releaseMs, makeupDb);
    fet_compressor_set_enabled(wrapper->fetCompressor, true);

    LOGD("JamesDspWrapper::setFetCompressor: thr=%.1f dB, ratio=%.1f, att=%.1f ms, rel=%.1f ms, makeup=%.1f dB, sr=%.0f",
         thresholdDb, ratio, attackMs, releaseMs, makeupDb, sampleRate);
    return true;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setViperClarity(JNIEnv *env, jobject obj,
    jlong self, jboolean enable, jdouble sampleRate, jint mode, jdouble gainDb)
{
    DECLARE_WRAPPER_B
    if (wrapper->viperClarity == nullptr)
        return false;

    if (!enable)
    {
        viper_clarity_set_enabled(wrapper->viperClarity, false);
        return true;
    }

    if (sampleRate <= 0.0)
    {
        LOGW("JamesDspWrapper::setViperClarity: skipping, sample rate not yet known (%.0f)", sampleRate);
        return false;
    }

    viper_clarity_configure(wrapper->viperClarity, sampleRate, mode, gainDb);
    viper_clarity_set_enabled(wrapper->viperClarity, true);

    LOGD("JamesDspWrapper::setViperClarity: mode=%d, gain=%.1f dB, sr=%.0f",
         (int)mode, gainDb, sampleRate);
    return true;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setFieldSurround(JNIEnv *env, jobject obj,
    jlong self, jboolean enable, jdouble strengthPct, jdouble midImagePct)
{
    DECLARE_WRAPPER_B
    if (wrapper->fieldSurround == nullptr)
        return false;

    // No sample-rate-dependent state: configure always applies.
    field_surround_configure(wrapper->fieldSurround, strengthPct, midImagePct);
    field_surround_set_enabled(wrapper->fieldSurround, enable ? true : false);

    LOGD("JamesDspWrapper::setFieldSurround: strength=%.0f%%, mid=%.0f%%",
         strengthPct, midImagePct);
    return true;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setViperAgc(JNIEnv *env, jobject obj,
    jlong self, jboolean enable, jdouble sampleRate, jdouble targetPct,
    jdouble maxBoostDb)
{
    DECLARE_WRAPPER_B
    if (wrapper->viperAgc == nullptr)
        return false;

    if (!enable)
    {
        viper_agc_set_enabled(wrapper->viperAgc, false);
        return true;
    }

    if (sampleRate <= 0.0)
    {
        LOGW("JamesDspWrapper::setViperAgc: skipping, sample rate not yet known (%.0f)", sampleRate);
        return false;
    }

    viper_agc_configure(wrapper->viperAgc, sampleRate, targetPct, maxBoostDb);
    viper_agc_set_enabled(wrapper->viperAgc, true);

    LOGD("JamesDspWrapper::setViperAgc: target=%.0f%%, maxBoost=%.1f dB, sr=%.0f",
         targetPct, maxBoostDb, sampleRate);
    return true;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setCure(JNIEnv *env, jobject obj,
    jlong self, jboolean enable, jdouble sampleRate, jint level)
{
    DECLARE_WRAPPER_B
    if (wrapper->cure == nullptr)
        return false;

    if (!enable)
    {
        cure_set_enabled(wrapper->cure, false);
        return true;
    }

    if (sampleRate <= 0.0)
    {
        LOGW("JamesDspWrapper::setCure: skipping, sample rate not yet known (%.0f)", sampleRate);
        return false;
    }

    cure_configure(wrapper->cure, sampleRate, level);
    cure_set_enabled(wrapper->cure, true);

    LOGD("JamesDspWrapper::setCure: level=%d, sr=%.0f", (int)level, sampleRate);
    return true;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setTape(JNIEnv *env, jobject obj,
    jlong self, jboolean enable, jdouble sampleRate, jdouble wowPct, jdouble flutterPct,
    jdouble saturationPct, jdouble biasPct, jdouble headBumpDb, jdouble mixPct)
{
    DECLARE_WRAPPER_B
    if (wrapper->tape == nullptr)
        return false;

    if (!enable)
    {
        // The fade-out is drained by processInt16/processFloat: the module
        // stays active until the wet signal has faded to nothing.
        tape_set_enabled(wrapper->tape, false);
        return true;
    }

    // Depths, base offset and fade length depend on the sample rate;
    // re-applied when the rate becomes known.
    if (sampleRate <= 0.0)
    {
        LOGW("JamesDspWrapper::setTape: skipping, sample rate not yet known (%.0f)", sampleRate);
        return false;
    }

    tape_configure(wrapper->tape, sampleRate,
                   (float)wowPct, (float)flutterPct, (float)saturationPct,
                   (float)biasPct, (float)headBumpDb, (float)mixPct);
    tape_set_enabled(wrapper->tape, true);

    LOGD("JamesDspWrapper::setTape: wow=%.0f%%, flutter=%.0f%%, sat=%.0f%%, bias=%.0f, bump=%.1f dB, mix=%.0f%%, sr=%.0f",
         wowPct, flutterPct, saturationPct, biasPct, headBumpDb, mixPct, sampleRate);
    return true;
}

extern "C" JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *, void *)
{
#ifndef NO_CRASHLYTICS
    firebase::crashlytics::Initialize();
#endif
    LOGD("JNI_OnLoad called")
    return JNI_VERSION_1_6;
}
