package com.sonarpresence.recorder

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.util.AttributeSet
import android.util.TypedValue
import android.view.View

/**
 * Scrolling range-time map of "what changed" energy: time runs left to right (newest on
 * the right), range runs bottom (near) to top (far). Columns can be added from any thread.
 */
class RangeTimeView @JvmOverloads constructor(ctx: Context, attrs: AttributeSet? = null) : View(ctx, attrs) {
    private val cols = 240
    private var rows = 128
    private var pixels = IntArray(cols * rows) { Color.BLACK }
    private var bitmap = Bitmap.createBitmap(cols, rows, Bitmap.Config.ARGB_8888)
    private val lock = Any()
    private val bmpPaint = Paint().apply { isFilterBitmap = false }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 11f, resources.displayMetrics)
        setShadowLayer(3f, 0f, 0f, Color.BLACK)
    }
    private val dst = Rect()
    private var nearM = 0.23
    private var farM = 3.9

    /** dB span mapped to the full colour scale. */
    var spanDb = 30f

    fun setRange(nearMeters: Double, farMeters: Double, bins: Int) {
        synchronized(lock) {
            nearM = nearMeters; farM = farMeters
            if (bins != rows) {
                rows = bins
                pixels = IntArray(cols * rows) { Color.BLACK }
                bitmap = Bitmap.createBitmap(cols, rows, Bitmap.Config.ARGB_8888)
            }
        }
        postInvalidate()
    }

    fun clear() {
        synchronized(lock) { pixels.fill(Color.BLACK) }
        postInvalidate()
    }

    fun addColumn(col: FloatArray) {
        synchronized(lock) {
            val n = minOf(rows, col.size)
            for (r in 0 until rows) System.arraycopy(pixels, r * cols + 1, pixels, r * cols, cols - 1)
            for (i in 0 until rows) {
                val v = if (i < n) col[i] / spanDb else 0f
                pixels[(rows - 1 - i) * cols + cols - 1] = Palette.colour(v)
            }
        }
        postInvalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        synchronized(lock) {
            bitmap.setPixels(pixels, 0, cols, 0, 0, cols, rows)
            dst.set(0, 0, width, height)
            canvas.drawBitmap(bitmap, null, dst, bmpPaint)
        }
        val pad = 6f * resources.displayMetrics.density
        canvas.drawText(String.format("%.1f m", farM), pad, pad + textPaint.textSize, textPaint)
        canvas.drawText(String.format("%.1f m", (nearM + farM) / 2), pad, height / 2f, textPaint)
        canvas.drawText(String.format("%.1f m", nearM), pad, height - pad, textPaint)
        val label = "now"
        canvas.drawText(label, width - pad - textPaint.measureText(label), height - pad, textPaint)
    }

}

/** Dark blue -> teal -> green -> yellow colour scale shared by the live map and saved-recording maps. */
object Palette {
    private val stops = intArrayOf(0x0B0B2B, 0x1F5F8B, 0x21A38A, 0x8FD744, 0xFDE725)

    fun colour(t0: Float): Int {
        val t = if (t0.isNaN()) 0f else t0.coerceIn(0f, 1f)
        val x = t * (stops.size - 1)
        val i = minOf(x.toInt(), stops.size - 2)
        val f = x - i
        val a = stops[i]
        val b = stops[i + 1]
        fun ch(shift: Int) = (((a shr shift) and 0xFF) * (1 - f) + ((b shr shift) and 0xFF) * f).toInt()
        return Color.rgb(ch(16), ch(8), ch(0))
    }
}
