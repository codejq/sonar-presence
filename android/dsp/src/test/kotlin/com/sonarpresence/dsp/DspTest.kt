package com.sonarpresence.dsp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.random.Random

class DspTest {
    @Test
    fun fftMatchesNaiveDft() {
        val n = 64
        val rnd = Random(1)
        val xr = DoubleArray(n) { rnd.nextDouble() - 0.5 }
        val xi = DoubleArray(n) { rnd.nextDouble() - 0.5 }
        val re = xr.copyOf(); val im = xi.copyOf()
        Fft(n).forward(re, im)
        for (k in 0 until n) {
            var sr = 0.0; var si = 0.0
            for (t in 0 until n) {
                val a = -2 * PI * k * t / n
                sr += xr[t] * cos(a) - xi[t] * sin(a)
                si += xr[t] * sin(a) + xi[t] * cos(a)
            }
            assertEquals(sr, re[k], 1e-9); assertEquals(si, im[k], 1e-9)
        }
        Fft(n).inverse(re, im)
        for (t in 0 until n) {
            assertEquals(xr[t], re[t], 1e-12); assertEquals(xi[t], im[t], 1e-12)
        }
    }

    @Test
    fun chirpMatchesPython() {
        val tx = SignalGen.chirpPeriod(Golden.int("fs"), Golden.dbl("f0"), Golden.dbl("f1"),
            Golden.int("chirp"), Golden.int("period"), Golden.dbl("taper"))
        val ref = Golden.floats("tx.f32")
        assertEquals(ref.size.toLong(), tx.size.toLong())
        for (i in ref.indices) assertEquals(ref[i].toDouble(), tx[i].toDouble(), 1e-6)
    }

    @Test
    fun wavReadsPythonFileAndRoundTrips() {
        val (fs, x) = WavIO.read(Golden.raw("tx.wav"))
        assertEquals(Golden.int("fs").toLong(), fs.toLong())
        val ref = Golden.floats("tx.f32")
        for (i in ref.indices) assertEquals(ref[i].toDouble(), x[i].toDouble(), 0.0)
        val bos = java.io.ByteArrayOutputStream()
        WavIO.writeFloat32(bos, x, fs)
        val (fs2, y) = WavIO.read(bos.toByteArray())
        assertEquals(fs.toLong(), fs2.toLong())
        assertTrue(x.contentEquals(y))
    }

    @Test
    fun echoProfilesMatchPython() {
        val tx = Golden.floats("tx.f32")
        val rx = Golden.floats("rx.f32")
        val crop = Golden.int("crop")
        val refRe = Golden.floats("aligned_re.f32")
        val refIm = Golden.floats("aligned_im.f32")
        val ep = EchoProcessor(tx, Golden.int("fs"), Golden.dbl("f0"), Golden.dbl("f1"),
            calibFrames = Golden.int("calib"))
        var row = 0
        var maxErr = 0.0
        // push in odd-sized chunks, like audio callbacks
        var pos = 0
        while (pos < rx.size) {
            val n = minOf(777, rx.size - pos)
            ep.push(rx, pos, n) {
                for (k in 0 until crop) {
                    val e = hypot(ep.re[k] - refRe[row * crop + k], ep.im[k] - refIm[row * crop + k])
                    if (e > maxErr) maxErr = e
                }
                row++
            }
            pos += n
        }
        assertEquals((Golden.int("frames") - Golden.int("calib")).toLong(), row.toLong())
        assertEquals(Golden.int("lag").toLong(), ep.lag.toLong())
        assertTrue("max profile error $maxErr", maxErr < 1e-4)
    }

    @Test
    fun featuresAndModelMatchPython() {
        val model = CnnModel.load(Golden.raw("test_model.spnn"))
        val cfg = model.featureConfig
        val tx = Golden.floats("tx.f32")
        val rx = Golden.floats("rx.f32")
        val ep = EchoProcessor(tx, Golden.int("fs"), Golden.dbl("f0"), Golden.dbl("f1"),
            calibFrames = Golden.int("calib"))
        val fe = FeatureExtractor(cfg)
        ep.push(rx) { fe.add(ep.re, ep.im) }
        val feats = FloatArray(cfg.window * cfg.bins)
        fe.compute(feats)
        val ref = Golden.floats("features.f32")
        var maxErr = 0.0
        for (i in ref.indices) maxErr = maxOf(maxErr, abs((ref[i] - feats[i]).toDouble()))
        assertTrue("max feature error $maxErr", maxErr < 1e-3)

        val probs = model.predict(ref, cfg.window, cfg.bins)
        val refP = Golden.floats("probs.f32")
        for (i in refP.indices) assertEquals(refP[i].toDouble(), probs[i].toDouble(), 1e-4)
        assertEquals(1.0, probs.sum().toDouble(), 1e-5)
    }

    @Test
    fun presenceDetectorRunsEveryHop() {
        val model = CnnModel.load(Golden.raw("test_model.spnn"))
        val det = PresenceDetector(model)
        val tx = Golden.floats("tx.f32")
        val rx = Golden.floats("rx.f32")
        val ep = EchoProcessor(tx, Golden.int("fs"), Golden.dbl("f0"), Golden.dbl("f1"))
        val results = ArrayList<PresenceDetector.Result>()
        ep.push(rx) { f -> det.onProfile(f, ep.re, ep.im)?.let { results += it } }
        // 72 aligned frames: first result at 64 frames, then one per hop of 8
        assertEquals(2L, results.size.toLong())
        for (r in results) assertTrue(r.presenceProbability in 0.0..1.0)
    }

    @Test
    fun deviceCheckFindsTheWorkingBand() {
        val fs = 48000
        val freqs = DeviceCheck.frequencies(fs)
        val sig = DeviceCheck.buildSignal(fs, freqs, 0.5)
        // fake phone: 3000 samples latency, response falls off a cliff above 21 kHz
        val rnd = Random(3)
        val rec = FloatArray(sig.size + 6000)
        val g = DoubleArray(sig.size)
        var pos = (DeviceCheck.LEAD_S * fs).toInt()
        val tone = (DeviceCheck.TONE_S * fs).toInt(); val gap = (DeviceCheck.GAP_S * fs).toInt()
        for (f in freqs) {
            val gain = if (f <= 21000) 0.2 else 0.00001
            for (i in 0 until tone) g[pos + i] = gain
            pos += tone + gap
        }
        for (i in sig.indices) rec[i + 3000] = (sig[i] * g[i]).toFloat()
        for (i in rec.indices) rec[i] += ((rnd.nextDouble() - 0.5) * 0.002).toFloat()
        val bands = DeviceCheck.analyze(rec, fs, freqs)
        val b20 = bands.first { it.freqHz == 20000.0 }
        val b23 = bands.first { it.freqHz == 22500.0 }
        assertTrue("20 kHz snr ${b20.snrDb}", b20.snrDb > 30)
        assertTrue("22.5 kHz snr ${b23.snrDb}", b23.snrDb < 15) // pure noise reads about 10 dB (max vs median)
        val rec2 = DeviceCheck.recommend(bands, fs)
        assertEquals(17500.0, rec2!!.first, 0.0)
        assertEquals(21000.0, rec2.second, 0.0)
    }
}
