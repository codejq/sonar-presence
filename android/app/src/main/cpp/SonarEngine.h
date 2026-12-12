#pragma once
// Full-duplex sonar audio engine on Oboe.
// The output stream plays a transmit buffer (looped chirp period, or a one-shot sweep).
// The input stream captures the microphone. Both run on their own low-latency callbacks;
// the offset between them is fixed by the hardware, so the processing side aligns frames
// on the direct speaker-to-mic echo rather than trusting callback timing.
// Captured audio goes through a lock-free ring to a writer thread, which saves it to WAV
// and copies it to a "tap" ring that Kotlin drains for the live view and detection.
#include <oboe/Oboe.h>

#include <atomic>
#include <cstdint>
#include <cstdio>
#include <memory>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

#include "SpscRing.h"
#include "WavWriter.h"

class SonarEngine : public oboe::AudioStreamDataCallback, public oboe::AudioStreamErrorCallback {
public:
    enum Stat {
        kOutFrames = 0, kInFrames, kOutXruns, kInXruns, kCaptureOverflow, kTapOverflow,
        kDisconnected, kTxDone, kWavFrames, kStatCount
    };

    ~SonarEngine() override { close(); }

    // Opens both streams. requestedRate 0 = device native rate. Returns the sample rate or
    // a negative oboe::Result code.
    int32_t open(int32_t requestedRate, int32_t inputPreset);

    // Starts playback and capture. rxPath / timingPath may be empty (no file).
    int32_t start(const float *tx, int32_t n, bool loop, float amplitude, int32_t fadeFrames,
                  const std::string &rxPath, const std::string &timingPath);

    // Fades out, stops both streams, flushes and closes the files.
    void stop();
    void close();

    int32_t readTap(float *dst, int32_t max);
    void stats(int64_t *out, int32_t n);
    std::string info();
    int32_t sampleRate() const { return mSampleRate; }

    oboe::DataCallbackResult onAudioReady(oboe::AudioStream *stream, void *audioData,
                                          int32_t numFrames) override;
    void onErrorAfterClose(oboe::AudioStream *stream, oboe::Result error) override;

private:
    void writerLoop();
    void writeTimingRow();
    static std::string streamInfo(oboe::AudioStream *s, bool input);

    std::mutex mControl;
    std::shared_ptr<oboe::AudioStream> mOut;
    std::shared_ptr<oboe::AudioStream> mIn;
    int32_t mSampleRate = 0;

    // transmit state (owned by the output callback while running)
    std::vector<float> mTx;
    int64_t mTxPos = 0;
    bool mLoop = true;
    float mAmp = 0.5f;
    float mGain = 0.0f;
    float mGainStep = 1.0f;
    std::atomic<bool> mStopping{false};
    std::atomic<bool> mFadedOut{false};

    SpscRing mCapture{1 << 18};
    SpscRing mTap{1 << 18};
    std::thread mWriter;
    std::atomic<bool> mRunning{false};
    WavWriter mWav;
    FILE *mTiming = nullptr;

    std::atomic<int64_t> mStats[kStatCount] = {};
};
