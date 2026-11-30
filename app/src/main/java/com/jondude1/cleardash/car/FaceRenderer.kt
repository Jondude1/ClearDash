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
 * scales it so the face spans roughly the old orb's footprint. The engine's
 * 64×118 prototype bars are remapped here to the machined RoboEyes look Jon
 * asked for on the real screen (2026-11-30): 60 wide × 92 tall, corner radius
 * ≈22% of width (crisp, not pill), each bar ringed by a darker bezel so it
 * reads as a lit unit set in a housing.
 */
class FaceRenderer {
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rim = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val r = RectF()

    private companion object {
        // prototype bar 64×118 → robot bar 60×92
        const val W_F = 60f / 64f
        const val H_F = 92f / 118f
    }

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

        drawEye(c, cx - f.gap * scale + f.oxL * scale, cy + f.oy * scale, f.eyeW * scale * W_F, f.eyeHL * scale * H_F, -f.rotDeg, color, f.alpha)
        drawEye(c, cx + f.gap * scale + f.oxR * scale, cy + f.oy * scale, f.eyeW * scale * W_F, f.eyeHR * scale * H_F, f.rotDeg, color, f.alpha)

        c.restore()
    }

    private fun drawEye(
        c: Canvas, ex: Float, ey: Float, w: Float, h: Float,
        rotDeg: Float, color: Int, alpha: Float,
    ) {
        c.save()
        c.translate(ex, ey)
        c.rotate(rotDeg)
        // machined corners: ≈22% of the eye's width, never a pill
        val rad = minOf(w * 0.22f, h / 2f)
        // glow pass: a larger, faint copy behind the bar
        fill.color = withAlpha(color, (46 * alpha).toInt())
        r.set(-w * 0.62f, -h * 0.62f, w * 0.62f, h * 0.62f)
        c.drawRoundRect(r, rad * 1.2f, rad * 1.2f, fill)
        // the bar itself
        fill.color = withAlpha(color, (255 * alpha).toInt().coerceIn(0, 255))
        r.set(-w / 2f, -h / 2f, w / 2f, h / 2f)
        c.drawRoundRect(r, rad, rad, fill)
        // bezel: a ~3-prototype-unit rim in the eye color at ~45% brightness,
        // so the bar reads as a lit unit set in a housing. Scales/rotates
        // with the eye because it's drawn in the same transformed frame.
        rim.color = withAlpha(darker(color), (255 * alpha).toInt().coerceIn(0, 255))
        rim.strokeWidth = w / 20f
        c.drawRoundRect(r, rad, rad, rim)
        c.restore()
    }

    private fun withAlpha(color: Int, a: Int) =
        (color and 0x00FFFFFF) or (a.coerceIn(0, 255) shl 24)

    /** The same hue at ~45% brightness — the bezel shade. */
    private fun darker(color: Int) = Color.rgb(
        (Color.red(color) * 0.45f).toInt(),
        (Color.green(color) * 0.45f).toInt(),
        (Color.blue(color) * 0.45f).toInt(),
    )
}
