package com.sonarpresence.recorder

import android.graphics.Bitmap
import android.graphics.Color
import com.sonarpresence.dsp.EchoProcessor
import com.sonarpresence.dsp.FeatureConfig
import com.sonarpresence.dsp.MotionWaterfall
import com.sonarpresence.dsp.WavIO
import org.json.JSONObject
import java.io.DataInputStream
import java.io.File
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Reads a mono float32 WAV in blocks, so long recordings never sit in memory at once. */
class WavStream(file: File) : AutoCloseable {
    private val input: InputStream = file.inputStream().buffered(256 * 1024)
    val sampleRate: Int
    private var left: Long

    init {
        val d = DataInputStream(input)
        val riff = ByteArray(12).also { d.readFully(it) }
        require(String(riff, 0, 4) == "RIFF" && String(riff, 8, 4) == "WAVE") { "not a WAV file" }
        var fs = 0
        var dataLen = -1L
        while (dataLen < 0) {
            val hdr = ByteArray(8).also { d.readFully(it) }
            val id = String(hdr, 0, 4)
            val size = ByteBuffer.wrap(hdr, 4, 4).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xFFFFFFFFL
            if (id == "fmt ") {
                val fmt = ByteArray(size.toInt()).also { d.readFully(it) }
                val b = ByteBuffer.wrap(fmt).order(ByteOrder.LITTLE_ENDIAN)
                val format = b.short.toInt(); val channels = b.short.toInt(); fs = b.int
                b.int; b.short; val bits = b.short.toInt()
                require(format == 3 && bits == 32 && channels == 1) { "expected mono float32 WAV" }
            } else if (id == "data") {
                // A recording cut short (app killed) has size 0 in the header: read to the end of the file.
                dataLen = if (size == 0L) Long.MAX_VALUE else size
            } else {
                d.skipBytes((size + (size and 1)).toInt())
            }
        }
        sampleRate = fs
        left = dataLen
    }

    private val bytes = ByteArray(4096 * 4)

    /** Fills [dst]; returns the number of samples read, 0 at the end. */
    fun read(dst: FloatArray): Int {
        val want = minOf(dst.size.toLong() * 4, left, bytes.size.toLong()).toInt() and 3.inv()
        if (want <= 0) return 0
        var got = 0
        while (got < want) {
            val n = input.read(bytes, got, want - got)
            if (n < 0) break
            got += n
        }
        got = got and 3.inv()
        left -= got
        val fb = ByteBuffer.wrap(bytes, 0, got).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
        val n = got / 4
        fb.get(dst, 0, n)
        return n
    }

    override fun close() = input.close()
}

/** Pictures for one saved recording: the echo motion map and the detection strip. */
object EchoMap {
    class Result(val map: Bitmap?, val strip: Bitmap?, val personShare: Double?, val error: String?)

    private const val MAX_SECONDS = 300
    private const val MAX_COLUMNS = 900

    fun render(r: Recording): Result {
        var err: String? = null
        val map = try {
            renderMap(r)
        } catch (e: Exception) {
            err = e.message ?: e.toString()
            null
        }
        val (strip, share) = runCatching { renderStrip(r) }.getOrDefault(null to null)
        return Result(map, strip, share, err)
    }

    private fun renderMap(r: Recording): Bitmap? {
        if (!r.hasAudio) return null
        val meta = JSONObject(File(r.dir, "metadata.json").readText())
        val sig = meta.getJSONObject("signal")
        val (txFs, tx) = WavIO.read(File(r.dir, "tx_reference.wav").readBytes())
        val cfg = FeatureConfig()
        WavStream(r.rx).use { wav ->
            require(wav.sampleRate == txFs) { "sample rate mismatch" }
            val proc = EchoProcessor(tx, txFs, sig.getDouble("f0_hz"), sig.getDouble("f1_hz"))
            val water = MotionWaterfall(cfg)
            val columns = ArrayList<FloatArray>()
            val buf = FloatArray(4096)
            val maxSamples = MAX_SECONDS.toLong() * txFs
            var total = 0L
            while (total < maxSamples) {
                val n = wav.read(buf)
                if (n <= 0) break
                total += n
                proc.push(buf, 0, n) { columns += water.add(proc.re, proc.im).copyOf() }
            }
            if (columns.isEmpty()) return null
            // Shrink in time by keeping the strongest value of each group of columns.
            val group = (columns.size + MAX_COLUMNS - 1) / MAX_COLUMNS
            val w = (columns.size + group - 1) / group
            val h = cfg.bins
            val px = IntArray(w * h)
            val spanDb = 30f
            for (x in 0 until w) {
                for (bin in 0 until h) {
                    var v = Float.NEGATIVE_INFINITY
                    for (j in x * group until minOf((x + 1) * group, columns.size)) v = maxOf(v, columns[j][bin])
                    px[(h - 1 - bin) * w + x] = Palette.colour(v / spanDb)
                }
            }
            return Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888)
        }
    }

    /** One pixel per model result: blue = no one, green = person still, orange = person moving. */
    private fun renderStrip(r: Recording): Pair<Bitmap?, Double?> {
        val f = File(r.dir, "detections.csv")
        if (!f.isFile) return null to null
        val lines = f.readLines()
        if (lines.size < 2) return null to null
        val head = lines[0].split(',')
        val iPresent = head.indexOf("person_present")
        val iStill = head.indexOf("p_still")
        val iMoving = head.indexOf("p_moving")
        if (iPresent < 0) return null to null
        val colours = ArrayList<Int>()
        var person = 0
        for (line in lines.drop(1)) {
            val c = line.split(',')
            if (c.size <= iPresent) continue
            val present = c[iPresent].trim() == "1"
            if (present) person++
            val moving = present && iMoving >= 0 && iStill >= 0 &&
                (c.getOrNull(iMoving)?.toDoubleOrNull() ?: 0.0) > (c.getOrNull(iStill)?.toDoubleOrNull() ?: 0.0)
            colours += when {
                !present -> Color.rgb(0x90, 0xCA, 0xF9)
                moving -> Color.rgb(0xFB, 0x8C, 0x00)
                else -> Color.rgb(0x43, 0xA0, 0x47)
            }
        }
        if (colours.isEmpty()) return null to null
        val bmp = Bitmap.createBitmap(colours.toIntArray(), colours.size, 1, Bitmap.Config.ARGB_8888)
        return bmp to person.toDouble() / colours.size
    }
}
