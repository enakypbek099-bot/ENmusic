// Native AAudio output driver for ENmusic.
//
// Kotlin side: package com.enmusic.app.player, `internal object NativeAAudioSink`
// (System.loadLibrary("enmaaudio")), every method is @JvmStatic external:
//
//   external fun nativeOpen(deviceId: Int, sampleRate: Int, channelCount: Int, encoding: Int,
//                           exclusive: Boolean, bufferFrames: Int): Long
//   external fun nativeWrite(handle: Long, buffer: ByteBuffer, offsetBytes: Int, sizeBytes: Int,
//                            timeoutMs: Int): Int
//   external fun nativeFlush(handle: Long): Int
//   external fun nativePause(handle: Long): Int
//   external fun nativeStart(handle: Long): Int
//   external fun nativeClose(handle: Long)
//   external fun nativeGetTelemetry(handle: Long): LongArray?
//
// nativeOpen
//   deviceId     AudioDeviceInfo.id of the output device, 0 = system default.
//   sampleRate   44100..768000 Hz.
//   channelCount 1..8.
//   encoding     android.media.AudioFormat / androidx.media3.common.C encoding:
//                ENCODING_PCM_16BIT = 2, ENCODING_PCM_FLOAT = 4,
//                ENCODING_PCM_24BIT_PACKED = 21, ENCODING_PCM_32BIT = 22.
//   exclusive    true: try EXCLUSIVE first, then fall back to SHARED.
//   bufferFrames requested buffer size in frames, 0 = automatic (about 40 ms, burst aligned).
//   Returns a handle > 0 on success. On failure returns 0 (bad arguments) or a negative
//   AAudio error code. The stream that is opened is verified to have exactly the requested
//   sample rate, channel count and format; anything else counts as a failed attempt, so the
//   PCM the caller writes is always interpreted correctly.
//
// nativeWrite
//   buffer must be a direct ByteBuffer. Writes whole frames only (sizeBytes is truncated to a
//   frame multiple). timeoutMs is clamped to 0..1000 (0 = non-blocking).
//   Returns the number of FRAMES accepted (0 on timeout) or a negative AAudio error code
//   (-899 = disconnected, -1 = invalid argument / not a direct buffer).
//
// nativeFlush / nativePause / nativeStart return AAUDIO_OK (0) or a negative AAudio error code.
//   After nativeFlush the stream is left paused/flushed: call nativeStart to resume.
//
// nativeGetTelemetry returns a LongArray of kTelemetrySize entries (indices below) or null.
//
// Handle lifetime: do not call any method with a handle after nativeClose(handle) returned.

#include <aaudio/AAudio.h>
#include <android/log.h>
#include <dlfcn.h>
#include <jni.h>
#include <time.h>

#include <algorithm>
#include <atomic>
#include <cstdint>
#include <cstdio>
#include <mutex>
#include <new>

#define LOG_TAG "ENMAAudio"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

// ---------------------------------------------------------------------------------------------
// Constants
// ---------------------------------------------------------------------------------------------

constexpr int kMinRate = 44100;
constexpr int kMaxRate = 768000;
constexpr int kMaxChannels = 8;

// Android encodings (AudioFormat.ENCODING_*).
constexpr int kEncPcm16 = 2;
constexpr int kEncPcmFloat = 4;
constexpr int kEncPcm24Packed = 21;
constexpr int kEncPcm32 = 22;

// AAudio format values. I24_PACKED and I32 are API 31+, so they are defined here by value and
// never taken from the header (the library is built for minSdk 26).
constexpr int32_t kFmtI16 = 1;
constexpr int32_t kFmtFloat = 2;
constexpr int32_t kFmtI24Packed = 3;
constexpr int32_t kFmtI32 = 4;

// AAUDIO_USAGE_MEDIA / AAUDIO_CONTENT_TYPE_MUSIC (API 28+, resolved dynamically).
constexpr int32_t kUsageMedia = 1;
constexpr int32_t kContentTypeMusic = 2;

constexpr int64_t kNanosPerMilli = 1000000LL;
constexpr int kMaxWriteTimeoutMs = 1000;
constexpr int64_t kStateWaitNs = 200 * kNanosPerMilli;
constexpr int kCloseWaitMs = 3000;

// Telemetry layout.
enum Telemetry : int {
    kTSampleRate = 0,        // AAudioStream_getSampleRate
    kTFormat = 1,            // AAudioStream_getFormat mapped to an Android encoding (0 = unknown)
    kTBufferSize = 2,        // AAudioStream_getBufferSizeInFrames
    kTFramesPerBurst = 3,    // AAudioStream_getFramesPerBurst
    kTXRunCount = 4,         // AAudioStream_getXRunCount
    kTSharingMode = 5,       // AAudioStream_getSharingMode: 0 = EXCLUSIVE, 1 = SHARED
    kTHwSampleRate = 6,      // AAudioStream_getHardwareSampleRate (API 34+), 0 = unavailable
    kTChannelCount = 7,      // AAudioStream_getChannelCount
    kTBufferCapacity = 8,    // AAudioStream_getBufferCapacityInFrames
    kTPerformanceMode = 9,   // AAudioStream_getPerformanceMode (10 = NONE, 11 = POWER_SAVING, 12 = LOW_LATENCY)
    kTFramesWritten = 10,    // AAudioStream_getFramesWritten
    kTFramesRead = 11,       // AAudioStream_getFramesRead
    kTState = 12,            // AAudioStream_getState (aaudio_stream_state_t)
    kTDeviceId = 13,         // AAudioStream_getDeviceId
    kTHwFormat = 14,         // AAudioStream_getHardwareFormat (API 34+) as Android encoding, 0 = unavailable
    kTHwChannelCount = 15,   // AAudioStream_getHardwareChannelCount (API 34+), 0 = unavailable
    kTLastError = 16,        // last negative result returned by a write, 0 = none
    kTPresentedFrames = 17,  // frame position from AAudioStream_getTimestamp, -1 = unavailable
    kTPresentedTimeNs = 18,  // CLOCK_MONOTONIC time of that frame position, -1 = unavailable
    kTRequestedExclusive = 19,  // 1 if exclusive was requested by the caller
    kTelemetrySize = 20
};

// ---------------------------------------------------------------------------------------------
// Optional symbols (API 28+ / API 34+), resolved at runtime so the library loads on API 26.
// ---------------------------------------------------------------------------------------------

using SetUsageFn = void (*)(AAudioStreamBuilder*, int32_t);
using SetContentTypeFn = void (*)(AAudioStreamBuilder*, int32_t);
using SetSpatialFn = void (*)(AAudioStreamBuilder*, int32_t);
using GetIntFn = int32_t (*)(AAudioStream*);

struct Ext {
    SetUsageFn setUsage = nullptr;
    SetContentTypeFn setContentType = nullptr;
    SetSpatialFn setSpatial = nullptr;
    GetIntFn getHwSampleRate = nullptr;
    GetIntFn getHwFormat = nullptr;
    GetIntFn getHwChannelCount = nullptr;
};

Ext loadExt() {
    Ext e;
    void* h = dlopen("libaaudio.so", RTLD_NOW | RTLD_LOCAL);
    void* scope = h ? h : RTLD_DEFAULT;
    e.setUsage = reinterpret_cast<SetUsageFn>(dlsym(scope, "AAudioStreamBuilder_setUsage"));
    e.setContentType =
        reinterpret_cast<SetContentTypeFn>(dlsym(scope, "AAudioStreamBuilder_setContentType"));
    e.setSpatial = reinterpret_cast<SetSpatialFn>(
        dlsym(scope, "AAudioStreamBuilder_setSpatializationBehavior"));
    e.getHwSampleRate =
        reinterpret_cast<GetIntFn>(dlsym(scope, "AAudioStream_getHardwareSampleRate"));
    e.getHwFormat = reinterpret_cast<GetIntFn>(dlsym(scope, "AAudioStream_getHardwareFormat"));
    e.getHwChannelCount =
        reinterpret_cast<GetIntFn>(dlsym(scope, "AAudioStream_getHardwareChannelCount"));
    return e;
}

const Ext& ext() {
    static const Ext e = loadExt();  // thread-safe one-time init
    return e;
}

// ---------------------------------------------------------------------------------------------
// Helpers
// ---------------------------------------------------------------------------------------------

struct Sink {
    AAudioStream* stream = nullptr;
    int32_t channels = 0;
    int32_t frameBytes = 0;
    int32_t aaudioFormat = 0;
    int32_t androidEncoding = 0;
    bool requestedExclusive = false;
    std::atomic<bool> closing{false};
    std::atomic<int> busy{0};
    std::atomic<int32_t> lastError{0};
};

// Keeps a Sink alive against a concurrent nativeClose for the duration of one call.
class Guard {
public:
    explicit Guard(jlong handle) {
        if (handle <= 0) return;
        Sink* s = reinterpret_cast<Sink*>(static_cast<uintptr_t>(handle));
        s->busy.fetch_add(1, std::memory_order_seq_cst);
        if (s->closing.load(std::memory_order_seq_cst)) {
            s->busy.fetch_sub(1, std::memory_order_seq_cst);
            return;
        }
        sink_ = s;
    }
    ~Guard() {
        if (sink_) sink_->busy.fetch_sub(1, std::memory_order_seq_cst);
    }
    Guard(const Guard&) = delete;
    Guard& operator=(const Guard&) = delete;
    Sink* get() const { return sink_; }

private:
    Sink* sink_ = nullptr;
};

inline jlong toHandle(Sink* s) {
    return static_cast<jlong>(reinterpret_cast<uintptr_t>(s));
}

int64_t nowNs() {
    timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return static_cast<int64_t>(ts.tv_sec) * 1000000000LL + ts.tv_nsec;
}

bool encodingToAAudio(int encoding, int32_t* aaudioFormat, int32_t* bytesPerSample) {
    switch (encoding) {
        case kEncPcmFloat:
            *aaudioFormat = kFmtFloat;
            *bytesPerSample = 4;
            return true;
        case kEncPcm32:
            *aaudioFormat = kFmtI32;
            *bytesPerSample = 4;
            return true;
        case kEncPcm24Packed:
            *aaudioFormat = kFmtI24Packed;
            *bytesPerSample = 3;
            return true;
        case kEncPcm16:
            *aaudioFormat = kFmtI16;
            *bytesPerSample = 2;
            return true;
        default:
            return false;
    }
}

int32_t aaudioToEncoding(int32_t aaudioFormat) {
    switch (aaudioFormat) {
        case kFmtFloat:
            return kEncPcmFloat;
        case kFmtI32:
            return kEncPcm32;
        case kFmtI24Packed:
            return kEncPcm24Packed;
        case kFmtI16:
            return kEncPcm16;
        default:
            return 0;
    }
}

// Waits until the stream reaches `target`, a disconnect happens, or the timeout expires.
aaudio_result_t waitForState(AAudioStream* stream, aaudio_stream_state_t target, int64_t timeoutNs) {
    const int64_t deadline = nowNs() + timeoutNs;
    aaudio_stream_state_t cur = AAudioStream_getState(stream);
    while (cur != target) {
        if (cur == AAUDIO_STREAM_STATE_DISCONNECTED) return AAUDIO_ERROR_DISCONNECTED;
        const int64_t remaining = deadline - nowNs();
        if (remaining <= 0) return AAUDIO_ERROR_TIMEOUT;
        aaudio_stream_state_t next = AAUDIO_STREAM_STATE_UNINITIALIZED;
        const aaudio_result_t r = AAudioStream_waitForStateChange(stream, cur, &next, remaining);
        if (r != AAUDIO_OK && r != AAUDIO_ERROR_TIMEOUT) return r;
        cur = AAudioStream_getState(stream);
    }
    return AAUDIO_OK;
}

struct Attempt {
    bool exclusive;
    aaudio_performance_mode_t perf;
};

// Builds and opens one stream. Returns AAUDIO_OK and the stream, or an error.
aaudio_result_t openOnce(const Attempt& a, int32_t deviceId, int32_t rate, int32_t channels,
                         int32_t aaudioFormat, AAudioStream** out) {
    AAudioStreamBuilder* b = nullptr;
    aaudio_result_t r = AAudio_createStreamBuilder(&b);
    if (r != AAUDIO_OK || b == nullptr) return r != AAUDIO_OK ? r : AAUDIO_ERROR_NO_MEMORY;

    AAudioStreamBuilder_setDeviceId(b, deviceId > 0 ? deviceId : AAUDIO_UNSPECIFIED);
    AAudioStreamBuilder_setDirection(b, AAUDIO_DIRECTION_OUTPUT);
    AAudioStreamBuilder_setSharingMode(
        b, a.exclusive ? AAUDIO_SHARING_MODE_EXCLUSIVE : AAUDIO_SHARING_MODE_SHARED);
    AAudioStreamBuilder_setPerformanceMode(b, a.perf);
    AAudioStreamBuilder_setSampleRate(b, rate);
    AAudioStreamBuilder_setChannelCount(b, channels);
    AAudioStreamBuilder_setFormat(b, static_cast<aaudio_format_t>(aaudioFormat));
    const Ext& e = ext();
    if (e.setUsage) e.setUsage(b, kUsageMedia);
    if (e.setContentType) e.setContentType(b, kContentTypeMusic);
    if (e.setSpatial) e.setSpatial(b, 2);  // AAUDIO_SPATIALIZATION_BEHAVIOR_NEVER
    // No data callback: the stream runs in blocking-write mode.

    AAudioStream* s = nullptr;
    r = AAudioStreamBuilder_openStream(b, &s);
    AAudioStreamBuilder_delete(b);
    if (r != AAUDIO_OK || s == nullptr) return r != AAUDIO_OK ? r : AAUDIO_ERROR_NO_MEMORY;
    *out = s;
    return AAUDIO_OK;
}

}  // namespace

// ---------------------------------------------------------------------------------------------
// Last open failure (diagnostics). One process-wide snapshot, guarded by a mutex.
// Written by nativeOpen on every failed attempt, cleared on success.
// ---------------------------------------------------------------------------------------------
namespace {

constexpr size_t kOpenFailTextSize = 640;
std::mutex gOpenFailMutex;
char gOpenFailText[kOpenFailTextSize] = {0};
int32_t gOpenFailCode = 0;
bool gOpenFailValid = false;

void clearOpenFailure() {
    std::lock_guard<std::mutex> lock(gOpenFailMutex);
    gOpenFailText[0] = '\0';
    gOpenFailCode = 0;
    gOpenFailValid = false;
}

void storeOpenFailure(int32_t code, const char* text) {
    std::lock_guard<std::mutex> lock(gOpenFailMutex);
    std::snprintf(gOpenFailText, kOpenFailTextSize, "%s", text);
    gOpenFailCode = code;
    gOpenFailValid = true;
}

}  // namespace

// ---------------------------------------------------------------------------------------------
// JNI
// ---------------------------------------------------------------------------------------------

extern "C" {

JNIEXPORT jlong JNICALL Java_com_enmusic_app_player_NativeAAudioSink_nativeOpen(
    JNIEnv*, jclass, jint deviceId, jint sampleRate, jint channelCount, jint encoding,
    jboolean exclusive, jint bufferFrames) {
    if (sampleRate < kMinRate || sampleRate > kMaxRate || channelCount < 1 ||
        channelCount > kMaxChannels) {
        LOGW("open: bad args rate=%d ch=%d", sampleRate, channelCount);
        char msg[512];
        std::snprintf(msg, sizeof(msg),
                      "precheck: bad args (%s) | req rate=%d ch=%d enc=%d deviceId=%d exclusive=%d",
                      AAudio_convertResultToText(AAUDIO_ERROR_ILLEGAL_ARGUMENT),
                      static_cast<int>(sampleRate), static_cast<int>(channelCount),
                      static_cast<int>(encoding), static_cast<int>(deviceId),
                      exclusive == JNI_TRUE ? 1 : 0);
        storeOpenFailure(AAUDIO_ERROR_ILLEGAL_ARGUMENT, msg);
        return 0;
    }
    int32_t aaudioFormat = 0;
    int32_t bytesPerSample = 0;
    if (!encodingToAAudio(encoding, &aaudioFormat, &bytesPerSample)) {
        LOGW("open: unsupported encoding %d", encoding);
        char msg[512];
        std::snprintf(msg, sizeof(msg),
                      "precheck: unsupported encoding (%s) | req rate=%d ch=%d enc=%d deviceId=%d exclusive=%d",
                      AAudio_convertResultToText(AAUDIO_ERROR_ILLEGAL_ARGUMENT),
                      static_cast<int>(sampleRate), static_cast<int>(channelCount),
                      static_cast<int>(encoding), static_cast<int>(deviceId),
                      exclusive == JNI_TRUE ? 1 : 0);
        storeOpenFailure(AAUDIO_ERROR_ILLEGAL_ARGUMENT, msg);
        return 0;
    }

    Attempt attempts[4];
    int n = 0;
    if (exclusive) {
        attempts[n++] = {true, AAUDIO_PERFORMANCE_MODE_NONE};
        attempts[n++] = {true, AAUDIO_PERFORMANCE_MODE_LOW_LATENCY};
        attempts[n++] = {false, AAUDIO_PERFORMANCE_MODE_POWER_SAVING};
        attempts[n++] = {false, AAUDIO_PERFORMANCE_MODE_NONE};
    } else {
        attempts[n++] = {false, AAUDIO_PERFORMANCE_MODE_POWER_SAVING};
        attempts[n++] = {false, AAUDIO_PERFORMANCE_MODE_NONE};
        attempts[n++] = {false, AAUDIO_PERFORMANCE_MODE_LOW_LATENCY};
    }

    AAudioStream* stream = nullptr;
    aaudio_result_t lastResult = AAUDIO_ERROR_INVALID_FORMAT;
    int attemptNo = 0;

    // The most informative mismatch seen across all attempts (rate-only wins): later plain open errors must not
    // overwrite it, otherwise the diagnostics lose the rate / format the system actually offered.
    char bestMsg[kOpenFailTextSize] = {0};
    int32_t bestCode = 0;
    int bestRank = 0;  // 0 = none, 1 = any mismatch, 2 = rate-only mismatch

    // One attempt; keeps the stream only if rate, channels and format match exactly.
    auto tryOpen = [&](const Attempt& a, int32_t device) -> bool {
        ++attemptNo;
        LOGI("open requested: rate=%d ch=%d fmt=%d deviceId=%d exclusive=%d perf=%d",
             sampleRate, channelCount, aaudioFormat, static_cast<int>(device),
             a.exclusive ? 1 : 0, static_cast<int>(a.perf));
        AAudioStream* s = nullptr;
        const aaudio_result_t r =
            openOnce(a, device, sampleRate, channelCount, aaudioFormat, &s);
        if (r != AAUDIO_OK) {
            lastResult = r;
            LOGW("open failed: %s (requested rate=%d ch=%d fmt=%d deviceId=%d exclusive=%d perf=%d)",
                 AAudio_convertResultToText(r), sampleRate, channelCount, aaudioFormat,
                 static_cast<int>(device), a.exclusive ? 1 : 0, static_cast<int>(a.perf));
            char msg[512];
            std::snprintf(msg, sizeof(msg),
                          "openStream failed: %s | req rate=%d ch=%d fmt=%d reqDeviceId=%d "
                          "reqExclusive=%d | attempt #%d deviceId=%d exclusive=%d perf=%d",
                          AAudio_convertResultToText(r), static_cast<int>(sampleRate),
                          static_cast<int>(channelCount), static_cast<int>(aaudioFormat),
                          static_cast<int>(deviceId), exclusive == JNI_TRUE ? 1 : 0, attemptNo,
                          static_cast<int>(device), a.exclusive ? 1 : 0,
                          static_cast<int>(a.perf));
            storeOpenFailure(r, msg);
            return false;
        }
        const int32_t gotRate = AAudioStream_getSampleRate(s);
        const int32_t gotChannels = AAudioStream_getChannelCount(s);
        const int32_t gotFormat = static_cast<int32_t>(AAudioStream_getFormat(s));
        const Ext& e = ext();
        const int32_t hwRate = e.getHwSampleRate ? e.getHwSampleRate(s) : 0;  // 0 = unknown
        const int32_t hwFormat = e.getHwFormat ? e.getHwFormat(s) : 0;       // 0 = unknown
        const int32_t gotDevice = static_cast<int32_t>(AAudioStream_getDeviceId(s));
        const int32_t gotPerf = static_cast<int32_t>(AAudioStream_getPerformanceMode(s));
        const char* gotSharing =
            AAudioStream_getSharingMode(s) == AAUDIO_SHARING_MODE_EXCLUSIVE ? "EXCLUSIVE"
                                                                            : "SHARED";
        // The caller's PCM layout and speed must match exactly.
        const bool match = gotRate == sampleRate && gotChannels == channelCount &&
                           gotFormat == aaudioFormat;
        __android_log_print(
            match ? ANDROID_LOG_INFO : ANDROID_LOG_WARN, LOG_TAG,
            "open %s: requested rate=%d ch=%d fmt=%d deviceId=%d | got rate=%d ch=%d fmt=%d "
            "sharing=%s perf=%d hwRate=%d hwFmt=%d deviceId=%d",
            match ? "accepted" : "rejected", sampleRate, channelCount, aaudioFormat,
            static_cast<int>(device), gotRate, gotChannels, gotFormat, gotSharing, gotPerf,
            hwRate, hwFormat, gotDevice);
        if (!match) {
            AAudioStream_close(s);
            lastResult = AAUDIO_ERROR_INVALID_FORMAT;
            // PCM of another rate must never be written into this stream (slow-motion / chipmunk playback):
            // the stream is dropped and the exact numbers go to the diagnostics (parsed by NativeAudioSinks.kt).
            const bool rateOnly = gotChannels == channelCount && gotFormat == aaudioFormat &&
                                  gotRate != sampleRate;
            char why[96];
            std::snprintf(why, sizeof(why), "%s%s%s", gotRate != sampleRate ? "RATE " : "",
                          gotChannels != channelCount ? "CHANNELS " : "",
                          gotFormat != aaudioFormat ? "FORMAT" : "");
            char msg[kOpenFailTextSize];
            std::snprintf(msg, sizeof(msg),
                          "format mismatch (%s) | reason=%s%s | requestedRate=%d openedRate=%d hwRate=%d "
                          "openedDeviceId=%d | req ch=%d fmt=%d reqDeviceId=%d reqExclusive=%d | "
                          "got ch=%d fmt=%d hwFmt=%d sharing=%s perf=%d | attempt #%d attemptDeviceId=%d",
                          AAudio_convertResultToText(AAUDIO_ERROR_INVALID_FORMAT),
                          rateOnly ? "RATE_ONLY " : "", why, static_cast<int>(sampleRate),
                          static_cast<int>(gotRate), static_cast<int>(hwRate),
                          static_cast<int>(gotDevice), static_cast<int>(channelCount),
                          static_cast<int>(aaudioFormat), static_cast<int>(deviceId),
                          exclusive == JNI_TRUE ? 1 : 0, static_cast<int>(gotChannels),
                          static_cast<int>(gotFormat), static_cast<int>(hwFormat), gotSharing,
                          static_cast<int>(gotPerf), attemptNo, static_cast<int>(device));
            storeOpenFailure(AAUDIO_ERROR_INVALID_FORMAT, msg);
            const int rank = rateOnly ? 2 : 1;
            if (rank > bestRank) {
                bestRank = rank;
                bestCode = AAUDIO_ERROR_INVALID_FORMAT;
                std::snprintf(bestMsg, sizeof(bestMsg), "%s", msg);
            }
            return false;
        }
        stream = s;
        return true;
    };

    for (int i = 0; i < n && stream == nullptr; ++i) {
        tryOpen(attempts[i], deviceId);
    }
    // The explicit device refused everything: let the system pick the route.
    if (stream == nullptr && deviceId > 0) {
        LOGW("open: deviceId=%d refused all attempts, retrying with AAUDIO_UNSPECIFIED",
             static_cast<int>(deviceId));
        const Attempt fallback[] = {
            {false, AAUDIO_PERFORMANCE_MODE_POWER_SAVING},
            {false, AAUDIO_PERFORMANCE_MODE_NONE},
            {false, AAUDIO_PERFORMANCE_MODE_LOW_LATENCY},
        };
        for (const Attempt& a : fallback) {
            if (tryOpen(a, AAUDIO_UNSPECIFIED)) break;
        }
    }
    if (stream == nullptr) {
        // Keep the rate / format the system offered instead of the text of the very last (often unrelated) failure.
        if (bestRank > 0) storeOpenFailure(bestCode, bestMsg);
        return static_cast<jlong>(lastResult < 0 ? lastResult : -1);
    }

    // Buffer size: requested, or about 40 ms rounded up to a whole number of bursts.
    int32_t burst = AAudioStream_getFramesPerBurst(stream);
    if (burst <= 0) burst = 1;
    const int32_t capacity = AAudioStream_getBufferCapacityInFrames(stream);
    int32_t want = bufferFrames;
    if (want <= 0) {
        const int32_t ms40 = static_cast<int32_t>((static_cast<int64_t>(sampleRate) * 40) / 1000);
        want = std::max(burst * 4, ms40);
        want = ((want + burst - 1) / burst) * burst;
    }
    if (capacity > 0) want = std::min(want, capacity);
    want = std::max(want, burst);
    AAudioStream_setBufferSizeInFrames(stream, want);

    Sink* sink = new (std::nothrow) Sink();
    if (!sink) {
        AAudioStream_close(stream);
        char msg[256];
        std::snprintf(msg, sizeof(msg),
                      "Sink allocation failed (%s) | req rate=%d ch=%d fmt=%d deviceId=%d",
                      AAudio_convertResultToText(AAUDIO_ERROR_NO_MEMORY),
                      static_cast<int>(sampleRate), static_cast<int>(channelCount),
                      static_cast<int>(aaudioFormat), static_cast<int>(deviceId));
        storeOpenFailure(AAUDIO_ERROR_NO_MEMORY, msg);
        return AAUDIO_ERROR_NO_MEMORY;
    }
    sink->stream = stream;
    sink->channels = channelCount;
    sink->frameBytes = channelCount * bytesPerSample;
    sink->aaudioFormat = aaudioFormat;
    sink->androidEncoding = encoding;
    sink->requestedExclusive = exclusive == JNI_TRUE;

    clearOpenFailure();

    LOGI("opened: rate=%d hwRate=%d hwFmt=%d ch=%d fmt=%d sharing=%s burst=%d buffer=%d capacity=%d perf=%d",
         AAudioStream_getSampleRate(stream),
         ext().getHwSampleRate ? ext().getHwSampleRate(stream) : 0,
         ext().getHwFormat ? ext().getHwFormat(stream) : 0, AAudioStream_getChannelCount(stream),
         static_cast<int>(AAudioStream_getFormat(stream)),
         AAudioStream_getSharingMode(stream) == AAUDIO_SHARING_MODE_EXCLUSIVE ? "EXCLUSIVE"
                                                                               : "SHARED",
         burst, AAudioStream_getBufferSizeInFrames(stream), capacity,
         static_cast<int>(AAudioStream_getPerformanceMode(stream)));
    return toHandle(sink);
}

JNIEXPORT jstring JNICALL Java_com_enmusic_app_player_NativeAAudioSink_nativeGetLastOpenFailure(
    JNIEnv* env, jclass) {
    char out[kOpenFailTextSize + 16];
    {
        std::lock_guard<std::mutex> lock(gOpenFailMutex);
        if (!gOpenFailValid) {
            out[0] = '\0';
        } else {
            std::snprintf(out, sizeof(out), "%d\t%s", static_cast<int>(gOpenFailCode),
                          gOpenFailText);
        }
    }
    return env->NewStringUTF(out);
}

JNIEXPORT jint JNICALL Java_com_enmusic_app_player_NativeAAudioSink_nativeWrite(
    JNIEnv* env, jclass, jlong handle, jobject buffer, jint offsetBytes, jint sizeBytes,
    jint timeoutMs) {
    Guard g(handle);
    Sink* s = g.get();
    if (!s || buffer == nullptr || offsetBytes < 0 || sizeBytes < 0) return -1;
    uint8_t* base = static_cast<uint8_t*>(env->GetDirectBufferAddress(buffer));
    const jlong cap = env->GetDirectBufferCapacity(buffer);
    if (base == nullptr || cap < 0) return -1;
    if (static_cast<int64_t>(offsetBytes) + sizeBytes > cap) return -1;

    const int32_t frames = sizeBytes / s->frameBytes;
    if (frames <= 0) return 0;
    const int t = std::clamp<int>(timeoutMs, 0, kMaxWriteTimeoutMs);
    const aaudio_result_t r = AAudioStream_write(s->stream, base + offsetBytes, frames,
                                                 static_cast<int64_t>(t) * kNanosPerMilli);
    if (r < 0) s->lastError.store(r, std::memory_order_relaxed);
    return r;
}

JNIEXPORT jint JNICALL Java_com_enmusic_app_player_NativeAAudioSink_nativeFlush(JNIEnv*, jclass,
                                                                                jlong handle) {
    Guard g(handle);
    Sink* s = g.get();
    if (!s) return -1;
    AAudioStream* st = s->stream;

    aaudio_stream_state_t state = AAudioStream_getState(st);
    if (state == AAUDIO_STREAM_STATE_STARTING || state == AAUDIO_STREAM_STATE_STARTED) {
        aaudio_result_t r = AAudioStream_requestPause(st);
        if (r != AAUDIO_OK) return r;
        r = waitForState(st, AAUDIO_STREAM_STATE_PAUSED, kStateWaitNs);
        if (r != AAUDIO_OK) return r;
    } else if (state == AAUDIO_STREAM_STATE_PAUSING) {
        const aaudio_result_t r = waitForState(st, AAUDIO_STREAM_STATE_PAUSED, kStateWaitNs);
        if (r != AAUDIO_OK) return r;
    } else if (state == AAUDIO_STREAM_STATE_STOPPING) {
        const aaudio_result_t r = waitForState(st, AAUDIO_STREAM_STATE_STOPPED, kStateWaitNs);
        if (r != AAUDIO_OK) return r;
    } else if (state == AAUDIO_STREAM_STATE_FLUSHING) {
        return waitForState(st, AAUDIO_STREAM_STATE_FLUSHED, kStateWaitNs);
    } else if (state == AAUDIO_STREAM_STATE_FLUSHED) {
        return AAUDIO_OK;
    }

    state = AAudioStream_getState(st);
    aaudio_result_t r = AAudioStream_requestFlush(st);
    if (r != AAUDIO_OK) return r;
    if (state == AAUDIO_STREAM_STATE_OPEN) return AAUDIO_OK;  // nothing queued yet
    return waitForState(st, AAUDIO_STREAM_STATE_FLUSHED, kStateWaitNs);
}

JNIEXPORT jint JNICALL Java_com_enmusic_app_player_NativeAAudioSink_nativePause(JNIEnv*, jclass,
                                                                                jlong handle) {
    Guard g(handle);
    Sink* s = g.get();
    if (!s) return -1;
    const aaudio_stream_state_t state = AAudioStream_getState(s->stream);
    if (state == AAUDIO_STREAM_STATE_PAUSED || state == AAUDIO_STREAM_STATE_PAUSING ||
        state == AAUDIO_STREAM_STATE_FLUSHED || state == AAUDIO_STREAM_STATE_OPEN ||
        state == AAUDIO_STREAM_STATE_STOPPED) {
        return AAUDIO_OK;
    }
    aaudio_result_t r = AAudioStream_requestPause(s->stream);
    if (r != AAUDIO_OK) return r;
    r = waitForState(s->stream, AAUDIO_STREAM_STATE_PAUSED, kStateWaitNs);
    return r == AAUDIO_ERROR_TIMEOUT ? AAUDIO_OK : r;  // pause is asynchronous; still in progress
}

JNIEXPORT jint JNICALL Java_com_enmusic_app_player_NativeAAudioSink_nativeStart(JNIEnv*, jclass,
                                                                                jlong handle) {
    Guard g(handle);
    Sink* s = g.get();
    if (!s) return -1;
    const aaudio_stream_state_t state = AAudioStream_getState(s->stream);
    if (state == AAUDIO_STREAM_STATE_STARTED || state == AAUDIO_STREAM_STATE_STARTING) {
        return AAUDIO_OK;
    }
    if (state == AAUDIO_STREAM_STATE_PAUSING) {
        waitForState(s->stream, AAUDIO_STREAM_STATE_PAUSED, kStateWaitNs);
    } else if (state == AAUDIO_STREAM_STATE_FLUSHING) {
        waitForState(s->stream, AAUDIO_STREAM_STATE_FLUSHED, kStateWaitNs);
    } else if (state == AAUDIO_STREAM_STATE_STOPPING) {
        waitForState(s->stream, AAUDIO_STREAM_STATE_STOPPED, kStateWaitNs);
    }
    return AAudioStream_requestStart(s->stream);
}

JNIEXPORT void JNICALL Java_com_enmusic_app_player_NativeAAudioSink_nativeClose(JNIEnv*, jclass,
                                                                                jlong handle) {
    if (handle <= 0) return;
    Sink* s = reinterpret_cast<Sink*>(static_cast<uintptr_t>(handle));
    if (s->closing.exchange(true, std::memory_order_seq_cst)) return;  // already closing

    // Let in-flight calls (bounded by the write timeout) finish before the stream goes away.
    const int64_t deadline = nowNs() + static_cast<int64_t>(kCloseWaitMs) * kNanosPerMilli;
    while (s->busy.load(std::memory_order_seq_cst) > 0 && nowNs() < deadline) {
        timespec ts{0, 2 * 1000 * 1000};  // 2 ms
        nanosleep(&ts, nullptr);
    }
    if (s->busy.load(std::memory_order_seq_cst) > 0) {
        // Never free memory a running call may still touch; leaking one small object is safer.
        LOGE("close: calls still in flight, leaking sink");
        return;
    }
    if (s->stream) {
        AAudioStream_requestStop(s->stream);
        AAudioStream_close(s->stream);
        s->stream = nullptr;
    }
    delete s;
}

JNIEXPORT jlongArray JNICALL Java_com_enmusic_app_player_NativeAAudioSink_nativeGetTelemetry(
    JNIEnv* env, jclass, jlong handle) {
    Guard g(handle);
    Sink* s = g.get();
    if (!s) return nullptr;
    AAudioStream* st = s->stream;
    const Ext& e = ext();

    jlong t[kTelemetrySize];
    for (int i = 0; i < kTelemetrySize; ++i) t[i] = 0;

    t[kTSampleRate] = AAudioStream_getSampleRate(st);
    t[kTFormat] = aaudioToEncoding(static_cast<int32_t>(AAudioStream_getFormat(st)));
    t[kTBufferSize] = AAudioStream_getBufferSizeInFrames(st);
    t[kTFramesPerBurst] = AAudioStream_getFramesPerBurst(st);
    t[kTXRunCount] = std::max<int32_t>(0, AAudioStream_getXRunCount(st));
    t[kTSharingMode] = static_cast<int>(AAudioStream_getSharingMode(st));
    t[kTHwSampleRate] = e.getHwSampleRate ? std::max<int32_t>(0, e.getHwSampleRate(st)) : 0;
    t[kTChannelCount] = AAudioStream_getChannelCount(st);
    t[kTBufferCapacity] = AAudioStream_getBufferCapacityInFrames(st);
    t[kTPerformanceMode] = static_cast<int>(AAudioStream_getPerformanceMode(st));
    t[kTFramesWritten] = AAudioStream_getFramesWritten(st);
    t[kTFramesRead] = AAudioStream_getFramesRead(st);
    t[kTState] = static_cast<int>(AAudioStream_getState(st));
    t[kTDeviceId] = AAudioStream_getDeviceId(st);
    t[kTHwFormat] =
        e.getHwFormat ? aaudioToEncoding(static_cast<int32_t>(e.getHwFormat(st))) : 0;
    t[kTHwChannelCount] = e.getHwChannelCount ? std::max<int32_t>(0, e.getHwChannelCount(st)) : 0;
    t[kTLastError] = s->lastError.load(std::memory_order_relaxed);

    int64_t framePos = 0;
    int64_t timeNs = 0;
    if (AAudioStream_getTimestamp(st, CLOCK_MONOTONIC, &framePos, &timeNs) == AAUDIO_OK) {
        t[kTPresentedFrames] = framePos;
        t[kTPresentedTimeNs] = timeNs;
    } else {
        t[kTPresentedFrames] = -1;
        t[kTPresentedTimeNs] = -1;
    }
    t[kTRequestedExclusive] = s->requestedExclusive ? 1 : 0;

    jlongArray arr = env->NewLongArray(kTelemetrySize);
    if (arr == nullptr) return nullptr;
    env->SetLongArrayRegion(arr, 0, kTelemetrySize, t);
    return arr;
}

}  // extern "C"
