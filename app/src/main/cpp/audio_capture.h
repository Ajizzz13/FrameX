#pragma once

#include <jni.h>
#include <oboe/Oboe.h>

#include <atomic>
#include <cstdint>
#include <memory>
#include <mutex>
#include <vector>

// Low-latency microphone capture backed by Oboe (AAudio on API 29+).
// AudioPlaybackCaptureConfiguration is a platform Java API, so internal audio
// is captured on the Kotlin side and both PCM streams meet in the Rust mixer.
class MicCapture : public oboe::AudioStreamDataCallback,
                   public oboe::AudioStreamErrorCallback {
public:
    MicCapture() = default;
    ~MicCapture() override;

    bool start(JNIEnv* env, int sampleRate, int channels, jobject sink, int64_t sessionHandle);
    void stop(JNIEnv* env);
    bool isRunning() const { return running_.load(); }

    oboe::DataCallbackResult onAudioReady(oboe::AudioStream* stream, void* audioData,
                                          int32_t numFrames) override;
    void onErrorAfterClose(oboe::AudioStream* stream, oboe::Result error) override;

private:
    using PushAudioPcmFn = void (*)(int64_t handle, const uint8_t* data, int32_t length,
                                    int64_t ptsUs, uint8_t isMic);

    bool openStreamLocked(int sampleRate, int channels);
    void emitPcm(void* audioData, int32_t numFrames);

    std::mutex mutex_;
    std::shared_ptr<oboe::AudioStream> stream_;
    jobject sink_ = nullptr;
    jmethodID onPcm_ = nullptr;
    jmethodID onPcmDirect_ = nullptr;
    jobject directBuffer_ = nullptr;
    std::vector<int16_t> directScratch_;
    int32_t directBufferBytes_ = 0;
    void* coreLib_ = nullptr;
    PushAudioPcmFn directRustPush_ = nullptr;
    int64_t sessionHandle_ = 0;
    JavaVM* vm_ = nullptr;
    std::atomic<bool> running_{false};
    int sampleRate_ = 48000;
    int channels_ = 2;
};
