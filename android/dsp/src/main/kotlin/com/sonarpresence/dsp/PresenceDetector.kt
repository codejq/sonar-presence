package com.sonarpresence.dsp

/**
 * Turns aligned echo profiles into a live person / no-person decision.
 * Runs the CNN every [FeatureConfig.hop] frames, smooths the probabilities and applies
 * hysteresis so the answer does not flicker.
 */
class PresenceDetector(
    val model: CnnModel,
    private val smoothing: Double = 0.6,
    private val onThreshold: Double = 0.65,
    private val offThreshold: Double = 0.35,
) {
    data class Result(
        val frame: Int,
        val raw: FloatArray,
        val smoothed: DoubleArray,
        val presenceProbability: Double,
        val personPresent: Boolean,
        val topClass: String,
    )

    val cfg = model.featureConfig
    private val extractor = FeatureExtractor(cfg)
    private val input = FloatArray(cfg.window * cfg.bins)
    private var sinceLast = 0
    private var smooth: DoubleArray? = null
    private var present = false
    private val emptyIndex = model.classes.indexOf("empty").coerceAtLeast(0)

    fun reset() {
        extractor.reset(); sinceLast = 0; smooth = null; present = false
    }

    /** Feed one aligned profile. Returns a new result when the model ran, otherwise null. */
    fun onProfile(frame: Int, re: DoubleArray, im: DoubleArray): Result? {
        extractor.add(re, im)
        sinceLast++
        if (!extractor.ready || sinceLast < cfg.hop) return null
        sinceLast = 0
        extractor.compute(input)
        val p = model.predict(input, cfg.window, cfg.bins)
        val s = smooth?.let { old -> DoubleArray(p.size) { smoothing * old[it] + (1 - smoothing) * p[it] } }
            ?: DoubleArray(p.size) { p[it].toDouble() }
        smooth = s
        val presence = 1.0 - s[emptyIndex]
        present = if (present) presence > offThreshold else presence > onThreshold
        var top = 0
        for (i in s.indices) if (s[i] > s[top]) top = i
        return Result(frame, p, s, presence, present, model.classes.getOrElse(top) { "?" })
    }
}
