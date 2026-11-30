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
 * RoboEyes-style, animated by [FaceEngine]. Shape — height, width, rotation,
 * spacing, gaze, whole-face tilt and lean — plus the RoboEyes DEFAULT eyelid
 * overlays (flat stage-colored rects over the bars, the library's way) carry
 * every expression. No brows, no pupils. (Jon approved the library's default
 * lids, 2026-11-30; what he rejected earlier was a different custom brow/lid
 * treatment from an old prototype.)
 *
 * Prototype space is the 640×300 stage of face-prototype-v5.html; [draw]
 * scales it so the face spans roughly the old orb's footprint. The engine's
 * 64×118 prototype bars are remapped here to the FluxGarage RoboEyes DEFAULT
 * eye geometry (Jon's ruling, 2026-11-30): square 1:1 eyes — 64 wide × 64
 * tall — corner radius 22% of width, plain glowing bars, no bezel. (Numeric
 * proportions only; no library code.)
 */
class FaceRenderer {
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val r = RectF()

    private companion object {
        // prototype bar 64×118 → RoboEyes default square 64×64
        const val W_F = 64f / 64f
        const val H_F = 64f / 118f
        // Eyelid color: the stage the face sits on (DashRenderer's Pal
        // gradient #0A0A0B → #060607; the face lives mid-stage).
        val LID_BG: Int = Color.parseColor("#080809")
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

        drawEye(c, cx - f.gap * scale + f.oxL * scale, cy + f.oy * scale, f.eyeW * scale * W_F, f.eyeHL * scale * H_F, -f.rotDeg, color, f.alpha, f.lidTopL, f.lidBotL)
        drawEye(c, cx + f.gap * scale + f.oxR * scale, cy + f.oy * scale, f.eyeW * scale * W_F, f.eyeHR * scale * H_F, f.rotDeg, color, f.alpha, f.lidTopR, f.lidBotR)

        c.restore()
    }

    private fun drawEye(
        c: Canvas, ex: Float, ey: Float, w: Float, h: Float,
        rotDeg: Float, color: Int, alpha: Float,
        lidTop: Float, lidBot: Float,
    ) {
        c.save()
        c.translate(ex, ey)
        c.rotate(rotDeg)
        // RoboEyes default corner radius: 22% of the eye's width
        val rad = minOf(w * 0.22f, h / 2f)
        // glow pass: a larger, faint copy behind the bar
        fill.color = withAlpha(color, (46 * alpha).toInt())
        r.set(-w * 0.62f, -h * 0.62f, w * 0.62f, h * 0.62f)
        c.drawRoundRect(r, rad * 1.2f, rad * 1.2f, fill)
        // the bar itself — plain glowing bar, no bezel (RoboEyes default)
        fill.color = withAlpha(color, (255 * alpha).toInt().coerceIn(0, 255))
        r.set(-w / 2f, -h / 2f, w / 2f, h / 2f)
        c.drawRoundRect(r, rad, rad, fill)
        // RoboEyes default eyelids: flat stage-colored rects over the bar,
        // square corners exactly like the library's. Heights are fractions
        // of the CURRENT eye height, so a lid rides the blink collapse and
        // a blinking eye shows no lid line.
        fill.color = withAlpha(LID_BG, (255 * alpha).toInt().coerceIn(0, 255))
        if (lidTop > 0.003f) {
            r.set(-w / 2f, -h / 2f, w / 2f, -h / 2f + h * lidTop)
            c.drawRect(r, fill)
        }
        if (lidBot > 0.003f) {
            r.set(-w / 2f, h / 2f - h * lidBot, w / 2f, h / 2f)
            c.drawRect(r, fill)
        }
        c.restore()
    }

    private fun withAlpha(color: Int, a: Int) =
        (color and 0x00FFFFFF) or (a.coerceIn(0, 255) shl 24)
}
