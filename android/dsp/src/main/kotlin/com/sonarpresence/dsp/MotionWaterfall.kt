package com.sonarpresence.dsp

import kotlin.math.log10

/**
 * Live view helper: per aligned profile, returns one column of "what changed" energy per
 * range bin (dB above the column median), using an exponential moving average as the
 * static background. Same range crop and pooling as the model features.
 */
class MotionWaterfall(val cfg: FeatureConfig = FeatureConfig(), private val alpha: Double = 0.1) {
    private val n = cfg.lags
    private val bgRe = DoubleArray(n)
    private val bgIm = DoubleArray(n)
    private var started = false
    private val col = FloatArray(cfg.bins)
    private val sorted = FloatArray(cfg.bins)

    fun reset() {
        started = false
    }

    /** Returns a reused array of [FeatureConfig.bins] values, near range first. */
    fun add(re: DoubleArray, im: DoubleArray): FloatArray {
        val k0 = cfg.k0
        if (!started) {
            System.arraycopy(re, k0, bgRe, 0, n)
            System.arraycopy(im, k0, bgIm, 0, n)
            started = true
        }
        for (r in 0 until cfg.bins) {
            var e = 0.0
            for (j in 0 until cfg.pool) {
                val k = r * cfg.pool + j
                val dr = re[k0 + k] - bgRe[k]
                val di = im[k0 + k] - bgIm[k]
                e += dr * dr + di * di
                bgRe[k] += alpha * dr
                bgIm[k] += alpha * di
            }
            col[r] = (10 * log10(e / cfg.pool + 1e-12)).toFloat()
        }
        System.arraycopy(col, 0, sorted, 0, col.size)
        sorted.sort()
        val median = sorted[sorted.size / 2]
        for (r in col.indices) col[r] -= median
        return col
    }
}
