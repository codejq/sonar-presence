package com.sonarpresence.dsp

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Speaker-to-mic frequency check: plays short tones from 16 kHz upward and measures how
 * strongly each one comes back, so the user can pick a chirp band the phone supports.
 */
object DeviceCheck {
    data class Band(val freqHz: Double, val peakDbfs: Double, val noiseDbfs: Double, val snrDb: Double)

    const val LEAD_S = 0.4
    const val TONE_S = 0.2
    const val GAP_S = 0.05
    const val TAIL_S = 0.6

    fun frequencies(fs: Int): DoubleArray {
        val top = minOf(23000.0, 0.48 * fs)
        val list = ArrayList<Double>()
        var f = 16000.0
        while (f <= top + 1e-6) {
            list += f; f += 500.0
        }
        return list.toDoubleArray()
    }

    fun buildSignal(fs: Int, freqs: DoubleArray, amplitude: Double = 0.5): FloatArray {
        val lead = (LEAD_S * fs).toInt()
        val tone = (TONE_S * fs).toInt()
        val gap = (GAP_S * fs).toInt()
        val tail = (TAIL_S * fs).toInt()
        val ramp = (0.01 * fs).toInt()
        val out = FloatArray(lead + freqs.size * (tone + gap) + tail)
        var pos = lead
        for (f in freqs) {
            for (i in 0 until tone) {
                val env = when {
                    i < ramp -> 0.5 * (1 - cos(PI * i / ramp))
                    i >= tone - ramp -> 0.5 * (1 - cos(PI * (tone - 1 - i) / ramp))
                    else -> 1.0
                }
                out[pos + i] = (amplitude * env * sin(2 * PI * f * i / fs)).toFloat()
            }
            pos += tone + gap
        }
        return out
    }

    fun hann(n: Int) = DoubleArray(n) { 0.5 * (1 - cos(2 * PI * it / n)) }

    /**
     * Hann-windowed Goertzel amplitude estimate of [f] over x[start, start+n). The window
     * keeps strong neighbouring tones from leaking into this frequency.
     */
    fun goertzelAmplitude(x: FloatArray, start: Int, n: Int, f: Double, fs: Int,
                          window: DoubleArray = hann(n)): Double {
        val w = 2 * PI * f / fs
        val coeff = 2 * cos(w)
        var s1 = 0.0
        var s2 = 0.0
        var wsum = 0.0
        for (i in 0 until n) {
            val s0 = x[start + i] * window[i] + coeff * s1 - s2
            s2 = s1; s1 = s0
            wsum += window[i]
        }
        val power = s1 * s1 + s2 * s2 - coeff * s1 * s2
        return 2 * sqrt(maxOf(power, 0.0)) / wsum
    }

    fun analyze(rec: FloatArray, fs: Int, freqs: DoubleArray): List<Band> {
        val n = fs / 50
        val hop = n / 2
        val windows = if (rec.size < n) 0 else (rec.size - n) / hop + 1
        val win = hann(n)
        return freqs.map { f ->
            val amps = DoubleArray(windows) { goertzelAmplitude(rec, it * hop, n, f, fs, win) }
            if (amps.isEmpty()) return@map Band(f, -200.0, -200.0, 0.0)
            val peak = amps.max()
            val sorted = amps.sorted()
            val noise = maxOf(sorted[sorted.size / 2], 1e-10)
            Band(f, 20 * log10(maxOf(peak, 1e-10)), 20 * log10(noise), 20 * log10(maxOf(peak, 1e-10) / noise))
        }
    }

    /**
     * Widest contiguous run of tones at or above 17.5 kHz with SNR >= [minSnrDb].
     * Returns (f0, f1) or null when no run is at least 2 kHz wide.
     */
    fun recommend(bands: List<Band>, fs: Int, minSnrDb: Double = 20.0): Pair<Double, Double>? {
        val usable = bands.filter { it.freqHz >= 17500 && it.freqHz <= 0.46 * fs }
        var best: Pair<Double, Double>? = null
        var runStart = -1
        for (i in 0..usable.size) {
            val ok = i < usable.size && usable[i].snrDb >= minSnrDb
            if (ok && runStart < 0) runStart = i
            if (!ok && runStart >= 0) {
                val a = usable[runStart].freqHz
                val b = usable[i - 1].freqHz
                if (best == null || b - a > best.second - best.first ||
                    (b - a == best.second - best.first && a > best.first)) best = a to b
                runStart = -1
            }
        }
        return best?.takeIf { it.second - it.first >= 2000 }
    }
}
