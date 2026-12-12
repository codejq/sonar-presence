package com.sonarpresence.dsp

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/** Transmit signal generation. Must stay identical to python/sonar/signal.py. */
object SignalGen {
    fun tukey(n: Int, alpha: Double): DoubleArray {
        if (n <= 1 || alpha <= 0.0) return DoubleArray(n) { 1.0 }
        val a = minOf(alpha, 1.0)
        val edge = a * (n - 1) / 2.0
        return DoubleArray(n) { i ->
            when {
                i < edge -> 0.5 * (1 - cos(PI * i / edge))
                i > (n - 1) - edge -> 0.5 * (1 - cos(PI * ((n - 1) - i) / edge))
                else -> 1.0
            }
        }
    }

    /** One period: linear up-chirp f0 -> f1 of [chirpSamples], then silence up to [periodSamples]. */
    fun chirpPeriod(
        fs: Int, f0: Double, f1: Double, chirpSamples: Int, periodSamples: Int, taper: Double = 0.2,
    ): FloatArray {
        require(chirpSamples <= periodSamples) { "chirp longer than period" }
        require(f1 < fs / 2.0) { "f1 must be below Nyquist" }
        val w = tukey(chirpSamples, taper)
        val t = chirpSamples.toDouble() / fs
        val out = FloatArray(periodSamples)
        for (i in 0 until chirpSamples) {
            val ts = i.toDouble() / fs
            val phase = 2 * PI * (f0 * ts + (f1 - f0) * ts * ts / (2 * t))
            out[i] = (sin(phase) * w[i]).toFloat()
        }
        return out
    }

    fun maxRangeMeters(fs: Int, periodSamples: Int, c: Double = SPEED_OF_SOUND) = c * periodSamples / fs / 2

    fun metersPerLag(fs: Int, c: Double = SPEED_OF_SOUND) = c / (2.0 * fs)

    const val SPEED_OF_SOUND = 343.0
}
