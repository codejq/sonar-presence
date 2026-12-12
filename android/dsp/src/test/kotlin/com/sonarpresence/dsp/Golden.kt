package com.sonarpresence.dsp

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Properties

/** Loads the golden vectors written by python/scripts/export_golden.py. */
object Golden {
    private fun bytes(name: String): ByteArray =
        (Golden::class.java.getResourceAsStream("/golden/$name")
            ?: error("missing test resource golden/$name (run python/scripts/export_golden.py)")).use { it.readBytes() }

    fun floats(name: String): FloatArray {
        val b = ByteBuffer.wrap(bytes(name)).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
        return FloatArray(b.remaining()).also { b.get(it) }
    }

    fun raw(name: String) = bytes(name)

    val params: Properties by lazy { Properties().apply { load(bytes("params.properties").inputStream()) } }
    fun int(k: String) = params.getProperty(k).toDouble().toInt()
    fun dbl(k: String) = params.getProperty(k).toDouble()
}
