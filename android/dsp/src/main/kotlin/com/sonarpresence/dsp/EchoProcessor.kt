package com.sonarpresence.dsp

import kotlin.math.hypot

/**
 * Streaming echo-profile computation. Mirrors python/sonar/processing.py.
 *
 * Feed microphone samples with [push]. Every [period] samples it computes the circular
 * cross-correlation with the transmitted period (analytic, band-limited to the chirp),
 * finds the direct speaker-to-mic path, rolls it to lag 0 and normalises it to 1+0j.
 * The first [calibFrames] frames only locate the direct path and produce no output.
 */
class EchoProcessor(
    txPeriod: FloatArray,
    val fs: Int,
    f0: Double,
    f1: Double,
    private val search: Int = 8,
    private val calibFrames: Int = 8,
    marginHz: Double = 500.0,
) {
    val period = txPeriod.size
    private val fft = Fft(period)
    private val hRe = DoubleArray(period)
    private val hIm = DoubleArray(period)
    private val buf = DoubleArray(period)
    private var fill = 0
    private val wRe = DoubleArray(period)
    private val wIm = DoubleArray(period)
    private val calibSum = DoubleArray(period)
    private var framesSeen = 0

    /** Current direct-path lag, or -1 while calibrating. */
    var lag = -1
        private set

    /** Aligned profile of the last frame (valid inside the [push] callback). */
    val re = DoubleArray(period)
    val im = DoubleArray(period)

    init {
        val r = DoubleArray(period) { txPeriod[it].toDouble() }
        val i = DoubleArray(period)
        var energy = 0.0
        for (v in r) energy += v * v
        fft.forward(r, i)
        val lo = minOf(f0, f1) - marginHz
        val hi = maxOf(f0, f1) + marginHz
        for (k in 0 until period) {
            // numpy.fft.fftfreq convention: bins >= ceil(n/2) are negative
            val freq = (if (k < (period + 1) / 2) k else k - period).toDouble() * fs / period
            val m = if (freq > 0 && freq >= lo && freq <= hi) 2.0 else 0.0
            hRe[k] = r[k] * m / energy
            hIm[k] = -i[k] * m / energy
        }
    }

    fun reset() {
        fill = 0; framesSeen = 0; lag = -1
        calibSum.fill(0.0)
    }

    /** Push samples; [onFrame] gets (frameIndex) each time a new aligned profile is in [re]/[im]. */
    fun push(x: FloatArray, offset: Int = 0, count: Int = x.size, onFrame: (Int) -> Unit) {
        var i = offset
        val end = offset + count
        while (i < end) {
            val n = minOf(period - fill, end - i)
            for (j in 0 until n) buf[fill + j] = x[i + j].toDouble()
            fill += n
            i += n
            if (fill == period) {
                fill = 0
                if (processFrame()) onFrame(framesSeen - 1)
            }
        }
    }

    /** Raw (unaligned) complex profile of one frame into wRe/wIm. */
    private fun correlate() {
        for (k in 0 until period) {
            wRe[k] = buf[k]; wIm[k] = 0.0
        }
        fft.forward(wRe, wIm)
        for (k in 0 until period) {
            val a = wRe[k]; val b = wIm[k]
            wRe[k] = a * hRe[k] - b * hIm[k]
            wIm[k] = a * hIm[k] + b * hRe[k]
        }
        fft.inverse(wRe, wIm)
    }

    private fun processFrame(): Boolean {
        correlate()
        framesSeen++
        if (lag < 0) {
            for (k in 0 until period) calibSum[k] += hypot(wRe[k], wIm[k])
            if (framesSeen >= calibFrames) {
                var best = 0
                for (k in 1 until period) if (calibSum[k] > calibSum[best]) best = k
                lag = best
            }
            return false
        }
        var bestL = lag
        var bestM = -1.0
        for (d in -search..search) {
            val k = Math.floorMod(lag + d, period)
            val m = hypot(wRe[k], wIm[k])
            if (m > bestM) {
                bestM = m; bestL = k
            }
        }
        lag = bestL
        val c = wRe[lag]
        val d = wIm[lag]
        val den = c * c + d * d
        for (k in 0 until period) {
            val src = (k + lag) % period
            val a = wRe[src]; val b = wIm[src]
            if (den > 1e-24) {
                re[k] = (a * c + b * d) / den
                im[k] = (b * c - a * d) / den
            } else {
                re[k] = a; im[k] = b
            }
        }
        return true
    }
}
