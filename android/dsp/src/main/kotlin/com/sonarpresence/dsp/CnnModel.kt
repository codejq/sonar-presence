package com.sonarpresence.dsp

import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.exp

/**
 * Pure-Kotlin inference for the small presence CNN, read from an SPNN file written by
 * python/sonar/model.py export_spnn(). Supports exactly the layers that file uses:
 * 'same' stride-1 conv2d (+ReLU), square max pooling, global max pooling, dense.
 */
class CnnModel private constructor(val meta: Map<String, String>, private val layers: List<Layer>) {

    private sealed class Layer {
        class Conv(val kh: Int, val kw: Int, val ci: Int, val co: Int, val relu: Boolean,
                   val w: FloatArray, val b: FloatArray) : Layer()
        class MaxPool(val p: Int) : Layer()
        object GlobalMax : Layer()
        class Dense(val ni: Int, val no: Int, val act: Int, val w: FloatArray, val b: FloatArray) : Layer()
    }

    val classes: List<String> = meta["classes"]?.split(",") ?: listOf("empty", "still", "moving")
    val featureConfig = FeatureConfig.fromMeta(meta)

    /** Run one input of shape (h, w, 1) stored row-major. Returns class probabilities. */
    fun predict(input: FloatArray, h: Int, w: Int): FloatArray {
        require(input.size == h * w) { "input size ${input.size} != $h x $w" }
        var a = input
        var H = h
        var W = w
        var C = 1
        for (layer in layers) {
            when (layer) {
                is Layer.Conv -> {
                    require(layer.ci == C) { "channel mismatch" }
                    val co = layer.co
                    val out = FloatArray(H * W * co)
                    val ph = layer.kh / 2
                    val pw = layer.kw / 2
                    for (y in 0 until H) for (x in 0 until W) {
                        val ob = (y * W + x) * co
                        System.arraycopy(layer.b, 0, out, ob, co)
                        for (i in 0 until layer.kh) {
                            val yy = y + i - ph
                            if (yy < 0 || yy >= H) continue
                            for (j in 0 until layer.kw) {
                                val xx = x + j - pw
                                if (xx < 0 || xx >= W) continue
                                val ib = (yy * W + xx) * C
                                val wb0 = (i * layer.kw + j) * C
                                for (c in 0 until C) {
                                    val v = a[ib + c]
                                    if (v == 0f) continue
                                    val wb = (wb0 + c) * co
                                    for (o in 0 until co) out[ob + o] += v * layer.w[wb + o]
                                }
                            }
                        }
                        if (layer.relu) for (o in 0 until co) if (out[ob + o] < 0f) out[ob + o] = 0f
                    }
                    a = out; C = co
                }
                is Layer.MaxPool -> {
                    val p = layer.p
                    val ho = H / p
                    val wo = W / p
                    val out = FloatArray(ho * wo * C) { Float.NEGATIVE_INFINITY }
                    for (y in 0 until ho * p) for (x in 0 until wo * p) {
                        val ib = (y * W + x) * C
                        val ob = ((y / p) * wo + x / p) * C
                        for (c in 0 until C) if (a[ib + c] > out[ob + c]) out[ob + c] = a[ib + c]
                    }
                    a = out; H = ho; W = wo
                }
                is Layer.GlobalMax -> {
                    val out = FloatArray(C) { Float.NEGATIVE_INFINITY }
                    for (p in 0 until H * W) for (c in 0 until C) if (a[p * C + c] > out[c]) out[c] = a[p * C + c]
                    a = out; H = 1; W = 1
                }
                is Layer.Dense -> {
                    require(layer.ni == a.size) { "dense input ${a.size} != ${layer.ni}" }
                    val out = layer.b.copyOf()
                    for (i in 0 until layer.ni) {
                        val v = a[i]
                        val base = i * layer.no
                        for (o in 0 until layer.no) out[o] += v * layer.w[base + o]
                    }
                    when (layer.act) {
                        1 -> for (o in out.indices) if (out[o] < 0f) out[o] = 0f
                        2 -> {
                            val m = out.max()
                            var s = 0.0
                            for (o in out.indices) {
                                out[o] = exp((out[o] - m).toDouble()).toFloat(); s += out[o]
                            }
                            for (o in out.indices) out[o] = (out[o] / s).toFloat()
                        }
                    }
                    a = out; H = 1; W = 1; C = out.size
                }
            }
        }
        return a
    }

    companion object {
        fun load(stream: InputStream): CnnModel = load(stream.readBytes())

        fun load(bytes: ByteArray): CnnModel {
            val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            val magic = ByteArray(4).also { bb.get(it) }
            require(String(magic, Charsets.US_ASCII) == "SPNN") { "not an SPNN model file" }
            val version = bb.int
            require(version == 1) { "unsupported SPNN version $version" }
            val metaBytes = ByteArray(bb.int).also { bb.get(it) }
            val meta = String(metaBytes, Charsets.UTF_8).lineSequence()
                .filter { '=' in it }
                .associate { it.substringBefore('=') to it.substringAfter('=') }
            fun floats(n: Int) = FloatArray(n).also { arr -> for (i in 0 until n) arr[i] = bb.float }
            val n = bb.int
            val layers = ArrayList<Layer>(n)
            repeat(n) {
                when (val t = bb.int) {
                    1 -> {
                        val kh = bb.int; val kw = bb.int; val ci = bb.int; val co = bb.int; val relu = bb.int
                        layers += Layer.Conv(kh, kw, ci, co, relu == 1, floats(kh * kw * ci * co), floats(co))
                    }
                    2 -> layers += Layer.MaxPool(bb.int)
                    3 -> layers += Layer.GlobalMax
                    4 -> {
                        val ni = bb.int; val no = bb.int; val act = bb.int
                        layers += Layer.Dense(ni, no, act, floats(ni * no), floats(no))
                    }
                    else -> throw IllegalArgumentException("unknown layer type $t")
                }
            }
            return CnnModel(meta, layers)
        }
    }
}
