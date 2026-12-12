#pragma once
// Streaming mono float32 WAV writer. Same 44-byte layout as python/sonar/session_io.py.
#include <cstdint>
#include <cstdio>
#include <string>

class WavWriter {
public:
    ~WavWriter() { close(); }
    bool open(const std::string &path, int32_t sampleRate);
    bool write(const float *data, size_t frames);
    void close();  // patches the RIFF and data sizes
    bool isOpen() const { return mFile != nullptr; }
    uint64_t framesWritten() const { return mFrames; }

private:
    void writeHeader(uint32_t dataBytes);
    FILE *mFile = nullptr;
    int32_t mRate = 0;
    uint64_t mFrames = 0;
};
