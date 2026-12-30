#include "audio_capture.h"

#include <android/log.h>

#include <mutex>
#include <vector>

namespace {

constexpr char kLogTag[] = "FrameXAudio";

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
    oboe::AudioStreamBuilder builder;
    builder.setDirection(oboe::Direction::Input)
        ->setPerformanceMode(oboe::PerformanceMode::LowLatency)
        ->setSharingMode(oboe::SharingMode::Exclusive)
        ->setFormat(oboe::AudioFormat::I16)
        ->setSampleRate(sampleRate)
        ->setChannelCount(channels)
        ->setChannelConversionAllowed(true)
        ->setFormatConversionAllowed(true)
        ->setSampleRateConversionQuality(oboe::SampleRateConversionQuality::Medium)
        ->setDataCallback(this)
        ->setErrorCallback(this);

    std::shared_ptr<oboe::AudioStream> stream;
    oboe::Result result = builder.openStream(stream);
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

bool MicCapture::start(JNIEnv* env, int sampleRate, int channels, jobject sink) {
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

    jclass sinkClass = env->GetObjectClass(sink);
    if (sinkClass == nullptr) {
        return false;
    }
    onPcm_ = env->GetMethodID(sinkClass, "onMicPcm", "([BIJ)V");
    env->DeleteLocalRef(sinkClass);
    if (onPcm_ == nullptr) {
        env->ExceptionClear();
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

    framesEmitted_ = 0;
    if (!openStreamLocked(sampleRate, channels)) {
        env->DeleteGlobalRef(sink_);
        sink_ = nullptr;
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
        if (sink_ != nullptr) {
            env->DeleteGlobalRef(sink_);
            sink_ = nullptr;
        }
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
    if (sink_ != nullptr && env != nullptr) {
        env->DeleteGlobalRef(sink_);
        sink_ = nullptr;
    }
}

void MicCapture::emitPcm(void* audioData, int32_t numFrames) {
    if (!vm_ || !sink_ || onPcm_ == nullptr || sampleRate_ <= 0) {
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

    // The Rust mixer always consumes interleaved stereo. Some devices cannot
    // provide a stereo microphone stream even with conversion enabled, so mono
    // input is duplicated into both channels here.
    const int32_t stereoBytes = numFrames * 2 * static_cast<int32_t>(sizeof(int16_t));
    const int64_t ptsUs = framesEmitted_ * 1000000LL / sampleRate_;
    const auto* samples = static_cast<const int16_t*>(audioData);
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
        framesEmitted_ += numFrames;
    }
    // The callback thread stays attached for the life of the stream; Oboe
    // detaches it when the stream closes.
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
                                                       jobject sink) {
    if (!captureInstance().start(env, sampleRate, channels, sink)) {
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
