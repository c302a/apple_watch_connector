package dev.applewatchandroid.companion.apple_watch_companion

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import kotlin.math.roundToInt

/** Pure JVM-testable geometry and color policy for the battery gauge bitmap. */
internal object BatteryGaugeGeometry {
    /** Track is the widget card color blended this far toward the fill color. */
    internal const val TRACK_BLEND = 0.25f
    internal const val MID_THRESHOLD = 20
    internal const val HIGH_THRESHOLD = 60

    /** Fraction of the full circle drawn for [level], or null when unobservable. */
    fun fillFraction(level: Int?): Float? {
        val value = level ?: return null
        if (value < 0 || value > 100) return null
        return value / 100f
    }

    /** Charging readings always render green; otherwise thresholds apply. */
    fun colorFor(level: Int?, charging: Boolean?, high: Int, mid: Int, low: Int): Int {
        if (charging == true) return high
        val value = level ?: return mid
        return when {
            value >= HIGH_THRESHOLD -> high
            value >= MID_THRESHOLD -> mid
            else -> low
        }
    }

    fun blend(from: Int, to: Int, fraction: Float): Int {
        val f = fraction.coerceIn(0f, 1f)
        val inv = 1f - f
        // Pure packed-ARGB channel math (no android.graphics.Color) so the
        // geometry policy stays JVM-testable.
        fun channel(color: Int, shift: Int) = ((color shr shift) and 0xFF)
        val r = (channel(from, 16) * inv + channel(to, 16) * f).roundToInt()
        val g = (channel(from, 8) * inv + channel(to, 8) * f).roundToInt()
        val b = (channel(from, 0) * inv + channel(to, 0) * f).roundToInt()
        return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
    }
}

/** Draws the battery gauge (track + level arc) into a transparent ARGB_8888 bitmap. */
internal object WatchBatteryWidgetRenderer {
    const val STANDARD_SIZE_DP = 110
    const val MEDIUM_SIZE_DP = 84
    const val COMPACT_SIZE_DP = 74

    /// Compact gauge for the square 2×2 widget bucket.
    const val SQUARE_SIZE_DP = 66
    const val MAX_BITMAP_PX = 336
    private const val START_ANGLE = -90f
    private const val FULL_SWEEP = 360f

    fun bitmapPxFor(sizeDp: Int, density: Float): Int =
        RingGeometry.bitmapPxFor(sizeDp, density, MAX_BITMAP_PX)

    fun render(
        context: Context,
        snapshot: WatchBatterySnapshot?,
        sizeDp: Int,
        targetPx: Int = bitmapPxFor(sizeDp, context.resources.displayMetrics.density),
    ): Bitmap {
        val px = targetPx.coerceIn(1, MAX_BITMAP_PX)
        val bitmap = Bitmap.createBitmap(px, px, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val spec = RingGeometry.computeRingSpec(sizeDp, px)
        val center = spec.center
        val stroke = spec.stroke

        val cardColor = context.getColor(R.color.battery_widget_background)
        val fillColor = BatteryGaugeGeometry.colorFor(
            level = snapshot?.batteryLevel,
            charging = snapshot?.isCharging,
            high = context.getColor(R.color.battery_widget_high),
            mid = context.getColor(R.color.battery_widget_mid),
            low = context.getColor(R.color.battery_widget_low),
        )

        val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = stroke
            strokeCap = Paint.Cap.ROUND
            color = BatteryGaugeGeometry.blend(cardColor, fillColor, BatteryGaugeGeometry.TRACK_BLEND)
        }
        val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = stroke
            strokeCap = Paint.Cap.ROUND
            color = fillColor
        }

        val rect = RectF(center - spec.outerRadius, center - spec.outerRadius, center + spec.outerRadius, center + spec.outerRadius)
        canvas.drawArc(rect, START_ANGLE, FULL_SWEEP, false, trackPaint)
        val fraction = BatteryGaugeGeometry.fillFraction(snapshot?.batteryLevel)
        if (fraction != null && fraction > 0f) {
            canvas.drawArc(rect, START_ANGLE, FULL_SWEEP * fraction, false, fillPaint)
        }
        return bitmap
    }
}