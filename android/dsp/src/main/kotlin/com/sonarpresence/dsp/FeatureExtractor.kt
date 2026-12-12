package com.sonarpresence.dsp

import kotlin.math.log10

/** Feature parameters. Must match python/sonar/features.py (FeatureConfig). */
data class FeatureConfig(
    val window: Int = 64,
    val k0: Int = 64,
    val pool: Int = 8,
    val bins: Int = 128,
    val dbOffset: Double = 0.0,
    val dbScale: Double = 20.0,
    val clip: Double = 5.0,
    val hop: Int = 8,
) {
    val lags get() = pool * bins

    companion object {
        fun fromMeta(m: Map<String, String>) = FeatureConfig(
            window = m["window"]?.toInt() ?: 64,
            k0 = m["k0"]?.toInt() ?: 64,
            pool = m["pool"]?.toInt() ?: 8,
            bins = m["bins"]?.toInt() ?: 128,
            dbOffset = m["db_offset"]?.toDouble() ?: 0.0,
            dbScale = m["db_scale"]?.toDouble() ?: 20.0,
            clip = m["clip"]?.toDouble() ?: 5.0,
            hop = m["hop"]?.toInt() ?: 8,
        )
    }
}

/**
 * Keeps the last [FeatureConfig.window] aligned profiles (cropped) and turns them into the
 * (window x bins) network input. Mirrors python/sonar/features.py window_features():
 * window-mean removal, range pooling, dB, window-median removal, scale and clip.
 */
class FeatureExtractor(val cfg: FeatureConfig) {
    private val n = cfg.lags
    private val ringRe = Array(cfg.window) { DoubleArray(n) }
    private val ringIm = Array(cfg.window) { DoubleArray(n) }
    private var head = 0
    var count = 0
        private set
    private val meanRe = DoubleArray(n)
    private val meanIm = DoubleArray(n)
    private val db = DoubleArray(cfg.window * cfg.bins)
    private val sortBuf = DoubleArray(cfg.window * cfg.bins)

    fun reset() {
        head = 0; count = 0
    }

    val ready get() = count >= cfg.window

    /** Add one aligned profile (full length, lag 0 = direct path). */
    fun add(re: DoubleArray, im: DoubleArray) {
        require(re.size >= cfg.k0 + n) { "profile too short (${re.size}) for features (${cfg.k0 + n})" }
        System.arraycopy(re, cfg.k0, ringRe[head], 0, n)
        System.arraycopy(im, cfg.k0, ringIm[head], 0, n)
        head = (head + 1) % cfg.window
        if (count < cfg.window) count++
    }

    /** Fill [out] (size window*bins, row-major [time][bin], oldest row first). */
    fun compute(out: FloatArray) {
        check(ready) { "not enough frames" }
        val w = cfg.window
        meanRe.fill(0.0); meanIm.fill(0.0)
        for (t in 0 until w) {
            val a = ringRe[t]; val b = ringIm[t]
            for (k in 0 until n) {
                meanRe[k] += a[k]; meanIm[k] += b[k]
            }
        }
        for (k in 0 until n) {
            meanRe[k] /= w; meanIm[k] /= w
        }
        for (t in 0 until w) {
            val slot = (head + t) % w // oldest first
            val a = ringRe[slot]; val b = ringIm[slot]
            for (r in 0 until cfg.bins) {
                var e = 0.0
                val base = r * cfg.pool
                for (j in 0 until cfg.pool) {
                    val dr = a[base + j] - meanRe[base + j]
                    val di = b[base + j] - meanIm[base + j]
                    e += dr * dr + di * di
                }
                e /= cfg.pool
                db[t * cfg.bins + r] = 10.0 * log10(e + 1e-12)
            }
        }
        // subtract the window median so the noise floor sits at 0 (numpy.median convention)
        System.arraycopy(db, 0, sortBuf, 0, db.size)
        sortBuf.sort()
        val m = sortBuf.size
        val median = if (m % 2 == 1) sortBuf[m / 2] else 0.5 * (sortBuf[m / 2 - 1] + sortBuf[m / 2])
        for (i in db.indices) {
            var x = (db[i] - median + cfg.dbOffset) / cfg.dbScale
            if (x > cfg.clip) x = cfg.clip
            if (x < -cfg.clip) x = -cfg.clip
            out[i] = x.toFloat()
        }
    }
}
