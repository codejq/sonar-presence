#pragma once
// Lock-free single-producer / single-consumer ring buffer of floats.
// Safe to push from the real-time audio callback (no locks, no allocation).
#include <atomic>
#include <cstdint>
#include <vector>

class SpscRing {
public:
    explicit SpscRing(size_t minCapacity = 1) { reset(minCapacity); }

    // Not thread safe: call only while neither side is running.
    void reset(size_t minCapacity) {
        size_t cap = 1;
        while (cap < minCapacity) cap <<= 1;
        mBuf.assign(cap, 0.0f);
        mMask = cap - 1;
        mHead.store(0);
        mTail.store(0);
    }

    size_t capacity() const { return mBuf.size(); }

    size_t available() const {
        return mHead.load(std::memory_order_acquire) - mTail.load(std::memory_order_acquire);
    }

    // Returns how many samples were stored (fewer than n when full).
    size_t push(const float *src, size_t n, size_t stride = 1) {
        const size_t head = mHead.load(std::memory_order_relaxed);
        const size_t tail = mTail.load(std::memory_order_acquire);
        const size_t space = mBuf.size() - (head - tail);
        const size_t count = n < space ? n : space;
        for (size_t i = 0; i < count; ++i) mBuf[(head + i) & mMask] = src[i * stride];
        mHead.store(head + count, std::memory_order_release);
        return count;
    }

    size_t pop(float *dst, size_t max) {
        const size_t tail = mTail.load(std::memory_order_relaxed);
        const size_t head = mHead.load(std::memory_order_acquire);
        const size_t avail = head - tail;
        const size_t count = max < avail ? max : avail;
        for (size_t i = 0; i < count; ++i) dst[i] = mBuf[(tail + i) & mMask];
        mTail.store(tail + count, std::memory_order_release);
        return count;
    }

private:
    std::vector<float> mBuf;
    size_t mMask = 0;
    std::atomic<size_t> mHead{0};
    std::atomic<size_t> mTail{0};
};
