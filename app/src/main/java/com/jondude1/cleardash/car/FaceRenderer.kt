package com.jondude1.cleardash.car

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import com.jondude1.cleardash.companion.FaceEngine

/**
 * Draws the companion's face (spec H): two glowing rounded-rectangle eyes,
 * RoboEyes-style, animated by [FaceEngine]. Pure shape — height, width,
 * rotation, spacing, gaze, whole-face tilt and lean carry every expression.
 * No lids, no brows, no pupils (Jon's rulings, 2026-11-30).
 *
 * Prototype space is the 640×300 stage of face-prototype-v5.html; [draw]
 * scales it so the face spans roughly the old orb's footprint.
 */
class FaceRenderer {
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val r = RectF()

    fun draw(c: Canvas, cx: Float, cy: Float, orbR: Float, timeMs: Long) {
        val f = FaceEngine.frame(timeMs)
        val scale = orbR / 72f
        val color = Color.rgb(f.colorR, f.colorG, f.colorB)

        // soft halo in the face's current color
        fill.shader = RadialGradient(
            cx, cy, orbR * 1.5f,
            withAlpha(color, (40 * f.alpha).toInt()), withAlpha(color, 0), Shader.TileMode.CLAMP
        )
        c.drawCircle(cx, cy, orbR * 1.5f, fill)
        fill.shader = null

        c.save()
        c.translate(cx, cy)
        c.rotate(f.tiltDeg)
        c.scale(f.lean, f.lean)
        c.translate(-cx, -cy)

        drawEye(c, cx - f.gap * scale + f.oxL * scale, cy + f.oy * scale, f.eyeW * scale, f.eyeHL * scale, -f.rotDeg, color, f.alpha)
        drawEye(c, cx + f.gap * scale + f.oxR * scale, cy + f.oy * scale, f.eyeW * scale, f.eyeHR * scale, f.rotDeg, color, f.alpha)

        c.restore()
    }

    private fun drawEye(
        c: Canvas, ex: Float, ey: Float, w: Float, h: Float,
        rotDeg: Float, color: Int, alpha: Float,
    ) {
        c.save()
        c.translate(ex, ey)
        c.rotate(rotDeg)
        val rad = minOf(30f * (w / 64f), w / 2f, h / 2f)
        // glow pass: a larger, faint copy behind the bar
        fill.color = withAlpha(color, (46 * alpha).toInt())
        r.set(-w * 0.62f, -h * 0.62f, w * 0.62f, h * 0.62f)
        c.drawRoundRect(r, rad * 1.2f, rad * 1.2f, fill)
        // the bar itself
        fill.color = withAlpha(color, (255 * alpha).toInt().coerceIn(0, 255))
        r.set(-w / 2f, -h / 2f, w / 2f, h / 2f)
        c.drawRoundRect(r, rad, rad, fill)
        c.restore()
    }

    private fun withAlpha(color: Int, a: Int) =
        (color and 0x00FFFFFF) or (a.coerceIn(0, 255) shl 24)
}
