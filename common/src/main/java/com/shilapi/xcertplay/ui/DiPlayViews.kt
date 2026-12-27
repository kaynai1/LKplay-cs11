// SPDX-License-Identifier: AGPL-3.0-only
package com.shilapi.xcertplay.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import kotlin.math.min

/**
 * The two hand-drawn surfaces of the DiPlay page.
 *
 * Both are plain `View`s on purpose: the app has no vector-drawable pipeline on API 19 (`VectorDrawable`
 * is API 21), and shipping a bitmap per icon would mean a density bucket per icon. A dozen `drawArc` /
 * `drawCircle` calls cost nothing on the i.MX6Q as long as they are not redrawn every frame, which is why
 * both views only invalidate when a colour or a value actually changes.
 */

enum class Glyph { PHONE, WIFI, USB, HOME, SLIDERS, PULSE, CLOSE }

/** One 24-grid pictogram drawn with strokes, sized by the view and coloured by [color]. */
class GlyphView @JvmOverloads constructor(
    context: Context,
    private val glyph: Glyph,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    var color: Int = Color.WHITE
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }

    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val rect = RectF()
    private val pulse = android.graphics.Path()

    override fun onDraw(canvas: Canvas) {
        val s = min(width, height).toFloat()
        if (s <= 0f) return
        val cx = width / 2f
        val cy = height / 2f
        stroke.color = color
        fill.color = color
        stroke.strokeWidth = s * 0.075f
        when (glyph) {
            Glyph.PHONE -> {
                val w = s * 0.46f
                val h = s * 0.80f
                rect.set(cx - w / 2, cy - h / 2, cx + w / 2, cy + h / 2)
                canvas.drawRoundRect(rect, s * 0.10f, s * 0.10f, stroke)
                canvas.drawLine(cx - w * 0.13f, cy - h * 0.34f, cx + w * 0.13f, cy - h * 0.34f, stroke)
            }

            Glyph.WIFI -> {
                val r = s * 0.44f
                for (i in 0 until 3) {
                    val f = WIFI_SCALE[i]
                    rect.set(cx - r * f, cy + s * 0.06f - r * f, cx + r * f, cy + s * 0.06f + r * f)
                    canvas.drawArc(rect, 215f, 110f, false, stroke)
                }
                canvas.drawCircle(cx, cy + s * 0.29f, s * 0.045f, fill)
            }

            Glyph.USB -> {
                canvas.drawLine(cx, cy + s * 0.28f, cx, cy - s * 0.28f, stroke)
                canvas.drawLine(cx, cy - s * 0.46f, cx - s * 0.13f, cy - s * 0.24f, stroke)
                canvas.drawLine(cx, cy - s * 0.46f, cx + s * 0.13f, cy - s * 0.24f, stroke)
                canvas.drawLine(cx, cy - s * 0.06f, cx + s * 0.27f, cy - s * 0.24f, stroke)
                rect.set(cx + s * 0.23f, cy - s * 0.33f, cx + s * 0.37f, cy - s * 0.19f)
                canvas.drawRect(rect, fill)
                canvas.drawLine(cx, cy + s * 0.12f, cx - s * 0.26f, cy + s * 0.30f, stroke)
                canvas.drawCircle(cx - s * 0.30f, cy + s * 0.34f, s * 0.10f, stroke)
                canvas.drawCircle(cx, cy + s * 0.33f, s * 0.10f, fill)
            }

            Glyph.HOME -> {
                val w = s * 0.40f
                val h = s * 0.30f
                canvas.drawLine(cx - w, cy + s * 0.02f, cx, cy - h - s * 0.04f, stroke)
                canvas.drawLine(cx, cy - h - s * 0.04f, cx + w, cy + s * 0.02f, stroke)
                rect.set(cx - w * 0.78f, cy + s * 0.02f, cx + w * 0.78f, cy + s * 0.38f)
                canvas.drawRoundRect(rect, s * 0.04f, s * 0.04f, stroke)
            }

            Glyph.SLIDERS -> {
                for (i in 0 until 3) {
                    val y = cy - s * 0.26f + i * s * 0.26f
                    canvas.drawLine(cx - s * 0.34f, y, cx + s * 0.34f, y, stroke)
                    canvas.drawCircle(cx - s * 0.34f + KNOB[i] * s * 0.68f, y, s * 0.075f, fill)
                }
            }

            Glyph.PULSE -> {
                pulse.reset()
                pulse.moveTo(cx - s * 0.40f, cy)
                pulse.lineTo(cx - s * 0.18f, cy)
                pulse.lineTo(cx - s * 0.08f, cy - s * 0.30f)
                pulse.lineTo(cx + s * 0.05f, cy + s * 0.30f)
                pulse.lineTo(cx + s * 0.15f, cy)
                pulse.lineTo(cx + s * 0.40f, cy)
                canvas.drawPath(pulse, stroke)
            }

            Glyph.CLOSE -> {
                val d = s * 0.26f
                canvas.drawLine(cx - d, cy - d, cx + d, cy + d, stroke)
                canvas.drawLine(cx + d, cy - d, cx - d, cy + d, stroke)
            }
        }
    }

    private companion object {
        /** Ring radii for the Wi-Fi arcs and knob positions for the sliders, kept off the draw path. */
        val WIFI_SCALE = floatArrayOf(1f, 0.66f, 0.33f)
        val KNOB = floatArrayOf(0.32f, 0.70f, 0.48f)
    }
}
/**
 * The connection indicator: a glass orb ("极光玻璃" design's 玻璃光球).
 *
 * A soft accent halo, a translucent radial-gradient sphere with a top-left highlight arc and a thin
 * outline. The centre content (icon, state, phone model) is ordinary text views stacked on top by the
 * caller. Static apart from [filled] and the connecting spinner, so `onDraw` runs only when the value
 * changes.
 */
class GaugeView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    var filled: Int = 0
        set(value) {
            val clamped = value.coerceIn(0, SEGMENTS)
            if (field != clamped) {
                field = clamped
                invalidate()
            }
        }

    var accent: Int = Color.WHITE
        set(value) { if (field != value) { field = value; invalidate() } }
    var ring: Int = Color.DKGRAY
        set(value) { if (field != value) { field = value; invalidate() } }
    var bezel: Int = Color.DKGRAY
        set(value) { if (field != value) { field = value; invalidate() } }

    /** A highlight arc that circles the orb while a connection is being brought up. */
    private var spinning = false
    private var spinAngle = 0f
    private val spinTick = object : Runnable {
        override fun run() {
            if (!spinning) return
            spinAngle = (spinAngle + SPIN_STEP) % 360f
            invalidate()
            postDelayed(this, SPIN_PERIOD_MS)
        }
    }

    fun setSpinning(on: Boolean) {
        if (spinning == on) return
        spinning = on
        removeCallbacks(spinTick)
        if (on) postDelayed(spinTick, 0L)
        else {
            spinAngle = 0f
            invalidate()
        }
    }

    override fun onDetachedFromWindow() {
        spinning = false
        removeCallbacks(spinTick)
        super.onDetachedFromWindow()
    }

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val rect = RectF()

    override fun onDraw(canvas: Canvas) {
        val density = resources.displayMetrics.density
        val cx = width / 2f
        val cy = height / 2f
        val outer = min(width, height) / 2f - 14f * density
        if (outer <= 0f) return
        val ballRadius = outer * 0.88f

        // 1. Soft halo around the ball (fades out from ~half way).
        fill.shader = android.graphics.RadialGradient(
            cx, cy, outer,
            intArrayOf(withAlpha(accent, 0x33), withAlpha(accent, 0x00)),
            floatArrayOf(0.52f, 1f),
            android.graphics.Shader.TileMode.CLAMP,
        )
        canvas.drawCircle(cx, cy, outer, fill)
        fill.shader = null

        // 2. Glass sphere: highlight sits off-centre to the top-left, like a lit bubble.
        fill.shader = android.graphics.RadialGradient(
            cx - ballRadius * 0.38f, cy - ballRadius * 0.45f, ballRadius * 1.9f,
            intArrayOf(withAlpha(accent, 0x88), withAlpha(accent, 0x3d), withAlpha(accent, 0x16)),
            floatArrayOf(0f, 0.45f, 1f),
            android.graphics.Shader.TileMode.CLAMP,
        )
        canvas.drawCircle(cx, cy, ballRadius, fill)
        fill.shader = null

        // 3. Thin outline and the top-left glossy arc.
        stroke.shader = null
        stroke.color = ring
        stroke.strokeWidth = 1.4f * density
        canvas.drawCircle(cx, cy, ballRadius, stroke)

        val arcInset = ballRadius * 0.10f
        rect.set(cx - ballRadius + arcInset, cy - ballRadius + arcInset, cx + ballRadius - arcInset, cy + ballRadius - arcInset)
        stroke.color = withAlpha(Color.WHITE, 0x59)
        stroke.strokeWidth = 2f * density
        stroke.strokeCap = Paint.Cap.ROUND
        canvas.drawArc(rect, 198f, 44f, false, stroke)

        // 4. Two tiny sparkles on the sphere's axis.
        fill.color = withAlpha(Color.WHITE, 0xCC)
        canvas.drawCircle(cx, cy - ballRadius, 2.4f * density, fill)
        fill.color = withAlpha(Color.WHITE, 0x66)
        canvas.drawCircle(cx, cy + ballRadius, 2f * density, fill)

        // 5. Connecting: one accent arc chasing the sphere.
        if (spinning) {
            stroke.color = withAlpha(accent, 0xCC)
            stroke.strokeWidth = 3.5f * density
            stroke.strokeCap = Paint.Cap.ROUND
            val halo = ballRadius * 1.04f
            // API 19 只有 RectF 版 drawArc；浮点四角重载是 API 21 才有的（车机上直接 NoSuchMethodError）。
            rect.set(cx - halo, cy - halo, cx + halo, cy + halo)
            canvas.drawArc(rect, spinAngle - 90f, SPIN_SWEEP, false, stroke)
        }
    }

    private fun withAlpha(color: Int, alpha: Int): Int = (color and 0x00FFFFFF) or (alpha shl 24)

    private companion object {
        const val SEGMENTS = 5
        const val SPIN_PERIOD_MS = 33L
        const val SPIN_STEP = 9f
        const val SPIN_SWEEP = 68f
    }
}
