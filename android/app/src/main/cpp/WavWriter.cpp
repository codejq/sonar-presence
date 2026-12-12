#include "WavWriter.h"

#include <cstring>

namespace {
void putU32(uint8_t *p, uint32_t v) {
    p[0] = v & 0xff; p[1] = (v >> 8) & 0xff; p[2] = (v >> 16) & 0xff; p[3] = (v >> 24) & 0xff;
}
void putU16(uint8_t *p, uint16_t v) {
    p[0] = v & 0xff; p[1] = (v >> 8) & 0xff;
}
}  // namespace

bool WavWriter::open(const std::string &path, int32_t sampleRate) {
    close();
    mFile = std::fopen(path.c_str(), "wb");
    if (!mFile) return false;
    mRate = sampleRate;
    mFrames = 0;
    writeHeader(0);
    return true;
}

void WavWriter::writeHeader(uint32_t dataBytes) {
    uint8_t h[44];
    std::memcpy(h, "RIFF", 4);
    putU32(h + 4, 36 + dataBytes);
    std::memcpy(h + 8, "WAVE", 4);
    std::memcpy(h + 12, "fmt ", 4);
    putU32(h + 16, 16);
    putU16(h + 20, 3);  // WAVE_FORMAT_IEEE_FLOAT
    putU16(h + 22, 1);  // mono
    putU32(h + 24, static_cast<uint32_t>(mRate));
    putU32(h + 28, static_cast<uint32_t>(mRate) * 4);
    putU16(h + 32, 4);
    putU16(h + 34, 32);
    std::memcpy(h + 36, "data", 4);
    putU32(h + 40, dataBytes);
    std::fwrite(h, 1, sizeof(h), mFile);
}

bool WavWriter::write(const float *data, size_t frames) {
    if (!mFile) return false;
    // Android and x86 are little-endian, matching the WAV byte order.
    size_t n = std::fwrite(data, sizeof(float), frames, mFile);
    mFrames += n;
    return n == frames;
}

void WavWriter::close() {
    if (!mFile) return;
    uint64_t bytes = mFrames * 4;
    if (bytes > 0xFFFFFFF0ull) bytes = 0xFFFFFFF0ull;  // WAV size limit (about 6 h at 48 kHz)
    std::fflush(mFile);
    std::fseek(mFile, 0, SEEK_SET);
    writeHeader(static_cast<uint32_t>(bytes));
    std::fclose(mFile);
    mFile = nullptr;
}
