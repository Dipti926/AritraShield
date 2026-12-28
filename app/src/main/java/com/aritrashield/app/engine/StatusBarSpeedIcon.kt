package com.aritrashield.app.engine

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import androidx.core.graphics.drawable.IconCompat
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Renders a crisp, battery-friendly monochrome speed badge for the Android status bar
 * notification small icon. Reuses the cached [IconCompat] whenever the displayed text
 * has not changed, avoiding unnecessary Bitmap allocations.
 */
object StatusBarSpeedIcon {
    private const val SIZE = 64

    private val numberPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }

    private val unitPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        textSize = 20f
    }

    @Volatile
    private var lastKey: String? = null

    @Volatile
    private var cachedIcon: IconCompat? = null

    /** Formats Mbps into a compact two-line status bar readout: (number, unit). */
    fun formatPair(mbps: Double): Pair<String, String> {
        val safe = mbps.coerceAtLeast(0.0)
        return when {
            safe >= 100.0 -> "${safe.roundToInt()}" to "Mb"
            safe >= 10.0 -> "${safe.roundToInt()}" to "Mb"
            safe >= 1.0 -> String.format(Locale.US, "%.1f", safe) to "Mb"
            safe >= 0.001 -> "${(safe * 1000.0).roundToInt().coerceAtLeast(1)}" to "Kb"
            else -> "0" to "Kb"
        }
    }

    @Synchronized
    fun getIcon(mbps: Double): IconCompat {
        val (num, unit) = formatPair(mbps)
        val key = "$num|$unit"
        cachedIcon?.let { if (lastKey == key) return it }

        val bmp = Bitmap.createBitmap(SIZE, SIZE, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)

        numberPaint.textSize = when {
            num.length >= 4 -> 26f
            num.length == 3 -> 30f
            else -> 36f
        }
        canvas.drawText(num, SIZE / 2f, 34f, numberPaint)
        canvas.drawText(unit, SIZE / 2f, 56f, unitPaint)

        return IconCompat.createWithBitmap(bmp).also {
            lastKey = key
            cachedIcon = it
        }
    }

    @Synchronized
    fun clearCache() {
        lastKey = null
        cachedIcon = null
    }
}
