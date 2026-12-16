#include <jni.h>

#include <cmath>
#include <cstdint>
#include <memory>
#include <new>

#include "MultiChannelResampler.h"

// If the Oboe header does not use RESAMPLER_OUTER_NAMESPACE, remove the define in CMakeLists.txt
// and replace the alias below with: resampler::MultiChannelResampler
using RS = RESAMPLER_OUTER_NAMESPACE::resampler::MultiChannelResampler;

namespace {

constexpr int kMaxCh = 8;
constexpr float kKnee = 0.985f;
constexpr float kInvInt16 = 1.0f / 32768.0f;

struct Ctx {
    int ch = 0;
    std::unique_ptr<RS> rs;
};

inline float sanitizeIn(float v) {
    if (!std::isfinite(v)) return 0.0f;
    if (v > 8.0f) return 8.0f;
    if (v < -8.0f) return -8.0f;
    return v;
}

// Output guard: NaN -> 0, below the knee untouched, above it a smooth curve that never reaches 1.0.
inline float guardOut(float v) {
    if (!(v == v)) return 0.0f;
    float a = std::fabs(v);
    if (a <= kKnee) return v;
    if (a > 64.0f) a = 64.0f;
    const float t = (a - kKnee) / (1.0f - kKnee);
    const float y = kKnee + (1.0f - kKnee) * (t / (1.0f + t));
    return v < 0.0f ? -y : y;
}

}  // namespace

extern "C" {

JNIEXPORT jlong JNICALL
Java_com_enmusic_app_player_NativeResampler_nativeCreate(JNIEnv*, jclass, jint channels, jint inRate, jint outRate, jint quality) {
    if (channels < 1 || channels > kMaxCh || inRate <= 0 || outRate <= 0) return 0;
    // 0 = Fast/Medium, 1 = High, 2 = Best (anything else falls back to Best).
    RS::Quality q;
    switch (quality) {
        case 0:
            q = RS::Quality::Medium;
            break;
        case 1:
            q = RS::Quality::High;
            break;
        default:
            q = RS::Quality::Best;
            break;
    }
    Ctx* c = new (std::nothrow) Ctx();
    if (!c) return 0;
    c->ch = channels;
    c->rs.reset(RS::make(channels, inRate, outRate, q));
    if (!c->rs) {
        delete c;
        return 0;
    }
    return reinterpret_cast<jlong>(c);
}

JNIEXPORT void JNICALL
Java_com_enmusic_app_player_NativeResampler_nativeDestroy(JNIEnv*, jclass, jlong handle) {
    delete reinterpret_cast<Ctx*>(handle);
}

/**
 * Returns the number of output frames written to `out` (float, interleaved), or -1 on bad arguments.
 * `in` is a direct buffer: int16 or float samples starting at byte offset `inOff`.
 */
JNIEXPORT jint JNICALL
Java_com_enmusic_app_player_NativeResampler_nativeProcess(JNIEnv* env, jclass, jlong handle,
                                                          jobject in, jint inOff, jint inFrames,
                                                          jboolean isInt16, jobject out, jint outCap) {
    Ctx* c = reinterpret_cast<Ctx*>(handle);
    if (!c || !in || !out || inOff < 0 || inFrames <= 0 || outCap <= 0) return -1;

    uint8_t* inBase = static_cast<uint8_t*>(env->GetDirectBufferAddress(in));
    float* outP = static_cast<float*>(env->GetDirectBufferAddress(out));
    if (!inBase || !outP) return -1;

    const int ch = c->ch;
    const jlong inBytes = static_cast<jlong>(inFrames) * ch * (isInt16 ? 2 : 4);
    if (env->GetDirectBufferCapacity(in) < static_cast<jlong>(inOff) + inBytes) return -1;
    if (env->GetDirectBufferCapacity(out) < static_cast<jlong>(outCap) * ch * 4) return -1;

    const uint8_t* src = inBase + inOff;
    const int16_t* s16 = reinterpret_cast<const int16_t*>(src);
    const float* s32 = reinterpret_cast<const float*>(src);

    RS* rs = c->rs.get();
    float frame[kMaxCh];
    int i = 0;
    int produced = 0;

    for (;;) {
        if (rs->isWriteNeeded()) {
            if (i >= inFrames) break;
            const size_t base = static_cast<size_t>(i) * ch;
            if (isInt16) {
                for (int k = 0; k < ch; k++) frame[k] = s16[base + k] * kInvInt16;
            } else {
                for (int k = 0; k < ch; k++) frame[k] = sanitizeIn(s32[base + k]);
            }
            rs->writeNextFrame(frame);
            i++;
        } else {
            if (produced >= outCap) break;
            float* dst = outP + static_cast<size_t>(produced) * ch;
            rs->readNextFrame(dst);
            for (int k = 0; k < ch; k++) dst[k] = guardOut(dst[k]);
            produced++;
        }
    }
    return produced;
}

}  // extern "C"
