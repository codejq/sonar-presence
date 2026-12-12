#include "SonarEngine.h"

#include <android/log.h>
#include <chrono>
#include <cmath>
#include <ctime>
#include <sstream>

#define LOG_TAG "SonarEngine"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {
int64_t nowNanos(clockid_t clock) {
    timespec ts{};
    clock_gettime(clock, &ts);
    return static_cast<int64_t>(ts.tv_sec) * 1000000000LL + ts.tv_nsec;
}
}  // namespace

int32_t SonarEngine::open(int32_t requestedRate, int32_t inputPreset) {
    std::lock_guard<std::mutex> lock(mControl);
    if (mOut || mIn) return mSampleRate;
    for (auto &s : mStats) s.store(0);

    oboe::AudioStreamBuilder out;
    out.setDirection(oboe::Direction::Output)
        ->setPerformanceMode(oboe::PerformanceMode::LowLatency)
        ->setSharingMode(oboe::SharingMode::Exclusive)
        ->setFormat(oboe::AudioFormat::Float)
        ->setChannelCount(oboe::ChannelCount::Mono)
        ->setUsage(oboe::Usage::Media)
        ->setContentType(oboe::ContentType::Music)
        ->setFormatConversionAllowed(true)
        ->setChannelConversionAllowed(true)
        ->setDataCallback(this)
        ->setErrorCallback(this);
    if (requestedRate > 0) {
        out.setSampleRate(requestedRate)
            ->setSampleRateConversionQuality(oboe::SampleRateConversionQuality::Best);
    }
    oboe::Result r = out.openStream(mOut);
    if (r != oboe::Result::OK) {
        LOGE("output open failed: %s", oboe::convertToText(r));
        mOut.reset();
        return -static_cast<int32_t>(r) - 1;
    }
    mSampleRate = mOut->getSampleRate();

    oboe::AudioStreamBuilder in;
    in.setDirection(oboe::Direction::Input)
        ->setPerformanceMode(oboe::PerformanceMode::LowLatency)
        ->setSharingMode(oboe::SharingMode::Exclusive)
        ->setFormat(oboe::AudioFormat::Float)
        ->setChannelCount(oboe::ChannelCount::Mono)
        ->setSampleRate(mSampleRate)
        ->setInputPreset(static_cast<oboe::InputPreset>(inputPreset))
        ->setFormatConversionAllowed(true)
        ->setChannelConversionAllowed(true)
        ->setSampleRateConversionQuality(oboe::SampleRateConversionQuality::Best)
        ->setDataCallback(this)
        ->setErrorCallback(this);
    r = in.openStream(mIn);
    if (r != oboe::Result::OK) {
        LOGE("input open failed: %s", oboe::convertToText(r));
        mOut->close();
        mOut.reset();
        mIn.reset();
        return -static_cast<int32_t>(r) - 1;
    }
    LOGI("opened: rate %d, out burst %d, in burst %d", mSampleRate, mOut->getFramesPerBurst(),
         mIn->getFramesPerBurst());
    return mSampleRate;
}

int32_t SonarEngine::start(const float *tx, int32_t n, bool loop, float amplitude,
                           int32_t fadeFrames, const std::string &rxPath,
                           const std::string &timingPath) {
    std::lock_guard<std::mutex> lock(mControl);
    if (!mOut || !mIn || n <= 0) return -1;
    if (mRunning.load()) return -2;
    for (auto &s : mStats) s.store(0);
    mTx.assign(tx, tx + n);
    mTxPos = 0;
    mLoop = loop;
    mAmp = amplitude;
    mGain = 0.0f;
    mGainStep = fadeFrames > 0 ? 1.0f / static_cast<float>(fadeFrames) : 1.0f;
    mStopping.store(false);
    mFadedOut.store(false);
    mCapture.reset(static_cast<size_t>(mSampleRate) * 4);
    mTap.reset(static_cast<size_t>(mSampleRate) * 4);

    if (!rxPath.empty() && !mWav.open(rxPath, mSampleRate)) {
        LOGE("cannot open %s", rxPath.c_str());
        return -3;
    }
    if (!timingPath.empty()) {
        mTiming = std::fopen(timingPath.c_str(), "w");
        if (mTiming) std::fputs("wall_ns,out_frame,out_time_ns,in_frame,in_time_ns\n", mTiming);
    }
    mRunning.store(true);
    mWriter = std::thread(&SonarEngine::writerLoop, this);

    // Start capture first so the first chirp is recorded.
    oboe::Result r = mIn->requestStart();
    if (r == oboe::Result::OK) r = mOut->requestStart();
    if (r != oboe::Result::OK) {
        LOGE("start failed: %s", oboe::convertToText(r));
        mRunning.store(false);
        if (mWriter.joinable()) mWriter.join();
        mWav.close();
        if (mTiming) { std::fclose(mTiming); mTiming = nullptr; }
        return -static_cast<int32_t>(r) - 1;
    }
    return 0;
}

oboe::DataCallbackResult SonarEngine::onAudioReady(oboe::AudioStream *stream, void *audioData,
                                                   int32_t numFrames) {
    const int32_t ch = stream->getChannelCount();
    if (stream->getDirection() == oboe::Direction::Output) {
        auto *out = static_cast<float *>(audioData);
        const int64_t n = static_cast<int64_t>(mTx.size());
        const bool stopping = mStopping.load(std::memory_order_relaxed);
        for (int32_t i = 0; i < numFrames; ++i) {
            if (stopping) {
                mGain -= mGainStep;
                if (mGain < 0.0f) mGain = 0.0f;
            } else if (mGain < 1.0f) {
                mGain += mGainStep;
                if (mGain > 1.0f) mGain = 1.0f;
            }
            float s = 0.0f;
            if (n > 0 && (mLoop || mTxPos < n)) s = mTx[static_cast<size_t>(mTxPos % n)];
            ++mTxPos;
            const float v = s * mAmp * mGain;
            for (int32_t c = 0; c < ch; ++c) out[i * ch + c] = v;
        }
        if (!mLoop && mTxPos >= n) mStats[kTxDone].store(1, std::memory_order_relaxed);
        if (stopping && mGain <= 0.0f) mFadedOut.store(true, std::memory_order_release);
        mStats[kOutFrames].fetch_add(numFrames, std::memory_order_relaxed);
    } else {
        const auto *in = static_cast<const float *>(audioData);
        size_t pushed = mCapture.push(in, static_cast<size_t>(numFrames), static_cast<size_t>(ch));
        if (pushed < static_cast<size_t>(numFrames)) {
            mStats[kCaptureOverflow].fetch_add(numFrames - static_cast<int64_t>(pushed),
                                               std::memory_order_relaxed);
        }
        mStats[kInFrames].fetch_add(numFrames, std::memory_order_relaxed);
    }
    return oboe::DataCallbackResult::Continue;
}

void SonarEngine::onErrorAfterClose(oboe::AudioStream *, oboe::Result error) {
    LOGE("stream closed after error: %s", oboe::convertToText(error));
    mStats[kDisconnected].store(1);
}

void SonarEngine::writeTimingRow() {
    if (!mTiming || !mOut || !mIn) return;
    int64_t of = -1, ot = -1, inf = -1, it = -1;
    auto o = mOut->getTimestamp(CLOCK_MONOTONIC);
    if (o) { of = o.value().position; ot = o.value().timestamp; }
    auto i = mIn->getTimestamp(CLOCK_MONOTONIC);
    if (i) { inf = i.value().position; it = i.value().timestamp; }
    std::fprintf(mTiming, "%lld,%lld,%lld,%lld,%lld\n",
                 static_cast<long long>(nowNanos(CLOCK_REALTIME)), static_cast<long long>(of),
                 static_cast<long long>(ot), static_cast<long long>(inf),
                 static_cast<long long>(it));
}

void SonarEngine::writerLoop() {
    std::vector<float> buf(4096);
    auto lastTiming = std::chrono::steady_clock::now();
    while (true) {
        const bool running = mRunning.load(std::memory_order_acquire);
        size_t n = mCapture.pop(buf.data(), buf.size());
        if (n > 0) {
            if (mWav.isOpen()) mWav.write(buf.data(), n);
            size_t t = mTap.push(buf.data(), n);
            if (t < n) mStats[kTapOverflow].fetch_add(static_cast<int64_t>(n - t));
            mStats[kWavFrames].store(static_cast<int64_t>(mWav.framesWritten()));
        } else if (!running) {
            break;  // stopped and drained
        } else {
            std::this_thread::sleep_for(std::chrono::milliseconds(5));
        }
        auto now = std::chrono::steady_clock::now();
        if (running && now - lastTiming > std::chrono::milliseconds(500)) {
            writeTimingRow();
            lastTiming = now;
        }
    }
}

void SonarEngine::stop() {
    std::lock_guard<std::mutex> lock(mControl);
    if (!mRunning.load()) return;
    mStopping.store(true);
    // wait for the fade-out (at most ~0.5 s) so the speaker does not click
    for (int i = 0; i < 100 && !mFadedOut.load(std::memory_order_acquire) &&
                    !mStats[kDisconnected].load(); ++i) {
        std::this_thread::sleep_for(std::chrono::milliseconds(5));
    }
    if (mOut) {
        mOut->stop();
        auto x = mOut->getXRunCount();
        if (x) mStats[kOutXruns].store(x.value());
    }
    if (mIn) {
        mIn->stop();
        auto x = mIn->getXRunCount();
        if (x) mStats[kInXruns].store(x.value());
    }
    mRunning.store(false, std::memory_order_release);
    if (mWriter.joinable()) mWriter.join();
    mStats[kWavFrames].store(static_cast<int64_t>(mWav.framesWritten()));
    mWav.close();
    if (mTiming) {
        std::fclose(mTiming);
        mTiming = nullptr;
    }
}

void SonarEngine::close() {
    stop();
    std::lock_guard<std::mutex> lock(mControl);
    if (mOut) { mOut->close(); mOut.reset(); }
    if (mIn) { mIn->close(); mIn.reset(); }
}

int32_t SonarEngine::readTap(float *dst, int32_t max) {
    return static_cast<int32_t>(mTap.pop(dst, static_cast<size_t>(max)));
}

void SonarEngine::stats(int64_t *out, int32_t n) {
    for (int32_t i = 0; i < n && i < kStatCount; ++i) out[i] = mStats[i].load();
}

std::string SonarEngine::streamInfo(oboe::AudioStream *s, bool input) {
    std::ostringstream o;
    o << "{\"api\":\"" << oboe::convertToText(s->getAudioApi()) << "\""
      << ",\"sample_rate\":" << s->getSampleRate()
      << ",\"channels\":" << s->getChannelCount()
      << ",\"format\":\"" << oboe::convertToText(s->getFormat()) << "\""
      << ",\"frames_per_burst\":" << s->getFramesPerBurst()
      << ",\"buffer_capacity\":" << s->getBufferCapacityInFrames()
      << ",\"buffer_size\":" << s->getBufferSizeInFrames()
      << ",\"sharing_mode\":\"" << oboe::convertToText(s->getSharingMode()) << "\""
      << ",\"performance_mode\":\"" << oboe::convertToText(s->getPerformanceMode()) << "\""
      << ",\"device_id\":" << s->getDeviceId();
    if (input) o << ",\"input_preset\":\"" << oboe::convertToText(s->getInputPreset()) << "\"";
    auto lat = s->calculateLatencyMillis();
    if (lat) o << ",\"latency_ms\":" << lat.value();
    o << "}";
    return o.str();
}

std::string SonarEngine::info() {
    std::lock_guard<std::mutex> lock(mControl);
    std::ostringstream o;
    o << "{\"output\":" << (mOut ? streamInfo(mOut.get(), false) : "null")
      << ",\"input\":" << (mIn ? streamInfo(mIn.get(), true) : "null") << "}";
    return o.str();
}
