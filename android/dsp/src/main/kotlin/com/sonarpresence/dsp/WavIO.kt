package com.sonarpresence.dsp

import java.io.File
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Mono float32 WAV, same 44-byte layout as the C++ WavWriter and python session_io. */
object WavIO {
    fun header(sampleRate: Int, dataBytes: Int): ByteArray {
        val b = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        b.put("RIFF".toByteArray()); b.putInt(36 + dataBytes); b.put("WAVE".toByteArray())
        b.put("fmt ".toByteArray()); b.putInt(16); b.putShort(3); b.putShort(1)
        b.putInt(sampleRate); b.putInt(sampleRate * 4); b.putShort(4); b.putShort(32)
        b.put("data".toByteArray()); b.putInt(dataBytes)
        return b.array()
    }

    fun writeFloat32(out: OutputStream, data: FloatArray, sampleRate: Int) {
        out.write(header(sampleRate, data.size * 4))
        val b = ByteBuffer.allocate(data.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        b.asFloatBuffer().put(data)
        out.write(b.array())
    }

    fun writeFloat32(file: File, data: FloatArray, sampleRate: Int) =
        file.outputStream().buffered().use { writeFloat32(it, data, sampleRate) }

    /** Reads mono float32 or int16 WAV. Returns (sampleRate, samples). */
    fun read(bytes: ByteArray): Pair<Int, FloatArray> {
        val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        require(String(bytes, 0, 4) == "RIFF" && String(bytes, 8, 4) == "WAVE") { "not a WAV file" }
        b.position(12)
        var fs = 0
        var format = 0
        var bits = 0
        var channels = 1
        while (b.remaining() >= 8) {
            val id = String(ByteArray(4).also { b.get(it) })
            val size = b.int
            val start = b.position()
            when (id) {
                "fmt " -> {
                    format = b.short.toInt(); channels = b.short.toInt(); fs = b.int
                    b.int; b.short; bits = b.short.toInt()
                }
                "data" -> {
                    val frames = size / (bits / 8) / channels
                    val out = FloatArray(frames)
                    for (i in 0 until frames) {
                        b.position(start + i * channels * (bits / 8))
                        out[i] = when {
                            format == 3 && bits == 32 -> b.float
                            format == 1 && bits == 16 -> b.short / 32768f
                            else -> throw IllegalArgumentException("unsupported WAV format $format/$bits")
                        }
                    }
                    return fs to out
                }
            }
            b.position(start + size + (size and 1))
        }
        throw IllegalArgumentException("no data chunk")
    }
}
