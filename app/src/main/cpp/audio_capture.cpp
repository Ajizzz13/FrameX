#include "audio_capture.h"

#include <android/log.h>
#include <dlfcn.h>
#include <time.h>

#include <algorithm>
#include <cstring>
#include <mutex>
#include <vector>

namespace {

constexpr char kLogTag[] = "FrameXAudio";
// 16,384 stereo frames = 65,536 bytes (>340 ms at 48 kHz), plenty for Oboe bursts.
constexpr int32_t kDirectScratchFrames = 16384;

int64_t monotonicUs() {
    struct timespec ts {};
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return static_cast<int64_t>(ts.tv_sec) * 1000000LL +
           static_cast<int64_t>(ts.tv_nsec) / 1000LL;
}

void logError(const char* message, oboe::Result result) {
    __android_log_print(ANDROID_LOG_ERROR, kLogTag, "%s: %s", message,
                        oboe::convertToText(result));
}

MicCapture& captureInstance() {
    static MicCapture instance;
    return instance;
}

}  // namespace

MicCapture::~MicCapture() {
    running_.store(false);
    std::lock_guard<std::mutex> lock(mutex_);
    if (stream_) {
        stream_->stop();
        stream_->close();
        stream_.reset();
    }
}

bool MicCapture::openStreamLocked(int sampleRate, int channels) {
    const int32_t targetFramesPerCallback = std::max<int32_t>(256, sampleRate / 50);
    auto openWithBurstHint = [&](bool useFramesPerCallback,
                                 std::shared_ptr<oboe::AudioStream>& outStream) -> oboe::Result {
        oboe::AudioStreamBuilder builder;
        builder.setDirection(oboe::Direction::Input)
            ->setPerformanceMode(oboe::PerformanceMode::None)
            ->setSharingMode(oboe::SharingMode::Shared)
            ->setFormat(oboe::AudioFormat::I16)
            ->setSampleRate(sampleRate)
            ->setChannelCount(channels)
            ->setChannelConversionAllowed(true)
            ->setFormatConversionAllowed(true)
            ->setSampleRateConversionQuality(oboe::SampleRateConversionQuality::Medium)
            ->setDataCallback(this)
            ->setErrorCallback(this);
        if (useFramesPerCallback) {
            builder.setFramesPerDataCallback(targetFramesPerCallback);
        }
        return builder.openStream(outStream);
    };

    std::shared_ptr<oboe::AudioStream> stream;
    oboe::Result result = openWithBurstHint(true, stream);
    if (result != oboe::Result::OK || !stream) {
        stream.reset();
        result = openWithBurstHint(false, stream);
    }
    if (result != oboe::Result::OK || !stream) {
        logError("open input stream failed", result);
        return false;
    }
    int actualRate = stream->getSampleRate();
    int actualChannels = stream->getChannelCount();
    if (actualRate > 0) sampleRate_ = actualRate;
    if (actualChannels > 0) channels_ = actualChannels;
    stream_ = stream;
    return true;
}

bool MicCapture::start(JNIEnv* env, int sampleRate, int channels, jobject sink,
                       int64_t sessionHandle) {
    if (running_.load()) {
        return true;
    }
    if (!env || !sink || sampleRate <= 0 || channels <= 0) {
        return false;
    }

    std::unique_lock<std::mutex> lock(mutex_);
    if (vm_ == nullptr && env->GetJavaVM(&vm_) != JNI_OK) {
        return false;
    }

    sessionHandle_ = sessionHandle;
    if (sessionHandle_ != 0 && directRustPush_ == nullptr) {
        if (coreLib_ == nullptr) {
            coreLib_ = dlopen("libframex_core.so", RTLD_NOLOAD);
        }
        if (coreLib_ != nullptr) {
            directRustPush_ = reinterpret_cast<PushAudioPcmFn>(
                dlsym(coreLib_, "framex_core_push_audio_pcm"));
        }
    }

    jclass sinkClass = env->GetObjectClass(sink);
    if (sinkClass == nullptr) {
        return false;
    }
    onPcm_ = env->GetMethodID(sinkClass, "onMicPcm", "([BIJ)V");
    onPcmDirect_ = env->GetMethodID(sinkClass, "onMicPcmDirect", "(Ljava/nio/ByteBuffer;IJ)V");
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
    }
    env->DeleteLocalRef(sinkClass);
    if (onPcm_ == nullptr && onPcmDirect_ == nullptr) {
        return false;
    }

    if (sink_ != nullptr) {
        env->DeleteGlobalRef(sink_);
        sink_ = nullptr;
    }
    sink_ = env->NewGlobalRef(sink);
    if (sink_ == nullptr) {
        return false;
    }

    if (directBuffer_ != nullptr) {
        env->DeleteGlobalRef(directBuffer_);
        directBuffer_ = nullptr;
        directBufferBytes_ = 0;
    }
    if (onPcmDirect_ != nullptr || directRustPush_ != nullptr) {
        directScratch_.resize(static_cast<size_t>(kDirectScratchFrames) * 2);
    }
    if (onPcmDirect_ != nullptr) {
        const int32_t capacityBytes =
            static_cast<int32_t>(directScratch_.size() * sizeof(int16_t));
        jobject localDirect = env->NewDirectByteBuffer(directScratch_.data(), capacityBytes);
        if (localDirect != nullptr) {
            directBuffer_ = env->NewGlobalRef(localDirect);
            env->DeleteLocalRef(localDirect);
            if (directBuffer_ != nullptr) {
                directBufferBytes_ = capacityBytes;
            }
        }
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
        }
    }

    if (!openStreamLocked(sampleRate, channels)) {
        if (directBuffer_ != nullptr) {
            env->DeleteGlobalRef(directBuffer_);
            directBuffer_ = nullptr;
            directBufferBytes_ = 0;
        }
        env->DeleteGlobalRef(sink_);
        sink_ = nullptr;
        sessionHandle_ = 0;
        return false;
    }

    // requestStart can synchronously report an error and trigger the error
    // callback, so release the mutex to keep the callback path deadlock-free.
    std::shared_ptr<oboe::AudioStream> stream = stream_;
    running_.store(true);
    lock.unlock();
    oboe::Result result = stream->requestStart();
    if (result != oboe::Result::OK) {
        logError("requestStart failed", result);
        running_.store(false);
        stream->close();
        lock.lock();
        if (stream_ == stream) {
            stream_.reset();
        }
        if (directBuffer_ != nullptr) {
            env->DeleteGlobalRef(directBuffer_);
            directBuffer_ = nullptr;
            directBufferBytes_ = 0;
        }
        if (sink_ != nullptr) {
            env->DeleteGlobalRef(sink_);
            sink_ = nullptr;
        }
        sessionHandle_ = 0;
        return false;
    }
    return true;
}

void MicCapture::stop(JNIEnv* env) {
    running_.store(false);
    std::lock_guard<std::mutex> lock(mutex_);
    if (stream_) {
        stream_->stop();
        stream_->close();
        stream_.reset();
    }
    if (env != nullptr) {
        if (directBuffer_ != nullptr) {
            env->DeleteGlobalRef(directBuffer_);
            directBuffer_ = nullptr;
            directBufferBytes_ = 0;
        }
        if (sink_ != nullptr) {
            env->DeleteGlobalRef(sink_);
            sink_ = nullptr;
        }
    }
    sessionHandle_ = 0;
}

void MicCapture::emitPcm(void* audioData, int32_t numFrames) {
    if (sampleRate_ <= 0) {
        return;
    }

    // Timestamp the start of this captured burst against CLOCK_MONOTONIC so it
    // shares the exact clock domain as MediaCodec Surface video frames.
    const int64_t frameDurationUs =
        static_cast<int64_t>(numFrames) * 1000000LL / sampleRate_;
    const int64_t ptsUs = std::max<int64_t>(1LL, monotonicUs() - frameDurationUs);
    const int32_t stereoBytes = numFrames * 2 * static_cast<int32_t>(sizeof(int16_t));
    const auto* samples = static_cast<const int16_t*>(audioData);

    // Direct C++ -> Rust fast path: skips JVM thread attach, Kotlin trampoline,
    // and second JNI crossing on the realtime Oboe capture thread.
    if (directRustPush_ != nullptr && sessionHandle_ != 0) {
        const uint8_t* rustSrc = nullptr;
        const int32_t scratchBytes =
            static_cast<int32_t>(directScratch_.size() * sizeof(int16_t));
        if (channels_ == 2) {
            rustSrc = reinterpret_cast<const uint8_t*>(samples);
        } else if (channels_ == 1 && stereoBytes <= scratchBytes) {
            int16_t* dst = directScratch_.data();
            for (int32_t i = 0; i < numFrames; ++i) {
                const int16_t sample = samples[i];
                dst[static_cast<size_t>(i) * 2] = sample;
                dst[static_cast<size_t>(i) * 2 + 1] = sample;
            }
            rustSrc = reinterpret_cast<const uint8_t*>(dst);
        } else if (channels_ > 2 && stereoBytes <= scratchBytes) {
            int16_t* dst = directScratch_.data();
            for (int32_t i = 0; i < numFrames; ++i) {
                dst[static_cast<size_t>(i) * 2] = samples[static_cast<size_t>(i) * channels_];
                dst[static_cast<size_t>(i) * 2 + 1] =
                    samples[static_cast<size_t>(i) * channels_ + 1];
            }
            rustSrc = reinterpret_cast<const uint8_t*>(dst);
        }
        if (rustSrc != nullptr) {
            directRustPush_(sessionHandle_, rustSrc, stereoBytes, ptsUs, 1u);
            return;
        }
    }

    if (!vm_ || !sink_) {
        return;
    }
    JNIEnv* env = nullptr;
    jint status = vm_->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6);
    if (status == JNI_EDETACHED) {
        if (vm_->AttachCurrentThread(&env, nullptr) != JNI_OK) {
            return;
        }
    } else if (status != JNI_OK || env == nullptr) {
        return;
    }

    // Zero-allocation fast path using the preallocated DirectByteBuffer.
    if (directBuffer_ != nullptr && onPcmDirect_ != nullptr && stereoBytes <= directBufferBytes_) {
        int16_t* dst = directScratch_.data();
        if (channels_ == 2) {
            std::memcpy(dst, samples, static_cast<size_t>(stereoBytes));
        } else if (channels_ == 1) {
            for (int32_t i = 0; i < numFrames; ++i) {
                const int16_t sample = samples[i];
                dst[static_cast<size_t>(i) * 2] = sample;
                dst[static_cast<size_t>(i) * 2 + 1] = sample;
            }
        } else if (channels_ > 2) {
            for (int32_t i = 0; i < numFrames; ++i) {
                dst[static_cast<size_t>(i) * 2] = samples[static_cast<size_t>(i) * channels_];
                dst[static_cast<size_t>(i) * 2 + 1] =
                    samples[static_cast<size_t>(i) * channels_ + 1];
            }
        }
        env->CallVoidMethod(sink_, onPcmDirect_, directBuffer_, stereoBytes,
                            static_cast<jlong>(ptsUs));
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
        }
        return;
    }

    if (onPcm_ == nullptr) {
        return;
    }
    jbyteArray payload = nullptr;
    if (channels_ == 2) {
        payload = env->NewByteArray(stereoBytes);
        if (payload != nullptr) {
            env->SetByteArrayRegion(payload, 0, stereoBytes,
                                    reinterpret_cast<const jbyte*>(samples));
        }
    } else if (channels_ == 1) {
        std::vector<int16_t> stereo(static_cast<size_t>(numFrames) * 2);
        for (int32_t i = 0; i < numFrames; ++i) {
            stereo[static_cast<size_t>(i) * 2] = samples[i];
            stereo[static_cast<size_t>(i) * 2 + 1] = samples[i];
        }
        payload = env->NewByteArray(stereoBytes);
        if (payload != nullptr) {
            env->SetByteArrayRegion(payload, 0, stereoBytes,
                                    reinterpret_cast<const jbyte*>(stereo.data()));
        }
    } else if (channels_ > 2) {
        std::vector<int16_t> stereo(static_cast<size_t>(numFrames) * 2);
        for (int32_t i = 0; i < numFrames; ++i) {
            stereo[static_cast<size_t>(i) * 2] = samples[static_cast<size_t>(i) * channels_];
            stereo[static_cast<size_t>(i) * 2 + 1] =
                samples[static_cast<size_t>(i) * channels_ + 1];
        }
        payload = env->NewByteArray(stereoBytes);
        if (payload != nullptr) {
            env->SetByteArrayRegion(payload, 0, stereoBytes,
                                    reinterpret_cast<const jbyte*>(stereo.data()));
        }
    }
    if (payload != nullptr) {
        env->CallVoidMethod(sink_, onPcm_, payload, stereoBytes, static_cast<jlong>(ptsUs));
        env->DeleteLocalRef(payload);
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
        }
    }
}

oboe::DataCallbackResult MicCapture::onAudioReady(oboe::AudioStream* /*stream*/, void* audioData,
                                                  int32_t numFrames) {
    if (!running_.load() || audioData == nullptr || numFrames <= 0) {
        return oboe::DataCallbackResult::Stop;
    }
    emitPcm(audioData, numFrames);
    return oboe::DataCallbackResult::Continue;
}

void MicCapture::onErrorAfterClose(oboe::AudioStream* /*stream*/, oboe::Result error) {
    logError("microphone stream closed with error", error);
    if (!running_.load()) {
        return;
    }
    std::shared_ptr<oboe::AudioStream> replacement;
    {
        std::lock_guard<std::mutex> lock(mutex_);
        if (!running_.load()) {
            return;
        }
        stream_.reset();
        if (!openStreamLocked(sampleRate_, channels_)) {
            running_.store(false);
            return;
        }
        replacement = stream_;
    }
    // requestStart can synchronously report an error and call back into this
    // object, so it must run without holding mutex_.
    oboe::Result result = replacement->requestStart();
    if (result != oboe::Result::OK) {
        logError("restart after error failed", result);
        running_.store(false);
        std::lock_guard<std::mutex> lock(mutex_);
        if (stream_ == replacement) {
            stream_.reset();
        }
    }
}

extern "C" JNIEXPORT jboolean JNICALL
Java_io_framex_app_audio_OboeMicCapture_nativeStart(JNIEnv* env, jobject /*thiz*/,
                                                       jint sampleRate, jint channels,
                                                       jobject sink, jlong sessionHandle) {
    if (!captureInstance().start(env, sampleRate, channels, sink,
                                 static_cast<int64_t>(sessionHandle))) {
        return JNI_FALSE;
    }
    return JNI_TRUE;
}

extern "C" JNIEXPORT void JNICALL
Java_io_framex_app_audio_OboeMicCapture_nativeStop(JNIEnv* env, jobject /*thiz*/) {
    captureInstance().stop(env);
}

extern "C" JNIEXPORT jboolean JNICALL
Java_io_framex_app_audio_OboeMicCapture_nativeIsRunning(JNIEnv* /*env*/, jobject /*thiz*/) {
    return captureInstance().isRunning() ? JNI_TRUE : JNI_FALSE;
}
