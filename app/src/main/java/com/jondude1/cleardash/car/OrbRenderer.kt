package com.jondude1.cleardash.car

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import com.jondude1.cleardash.companion.OrbState
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * The Atlas orb, drawn as a particle sphere on a plain Canvas: ~900 points spread over
 * a Fibonacci sphere, slowly rotating, shaded by depth. This is the car surface's take
 * on the canonical golden-particle orb — same creature, car colors (Jon, 2026-11-29):
 * steel BLUE at rest, contracted GOLD while listening, purple thinking, white/silver
 * expanded and pulsing while speaking, dim blue-grey when Hermes is out of reach.
 *
 * Stateless apart from the precomputed sphere: the caller passes the frame time and the
 * DashScreen render loop (25 fps) drives the animation.
 */
class OrbRenderer {

    private data class Pt(val x: Float, val y: Float, val z: Float, val shade: Float)

    private val points: List<Pt> = run {
        val n = 900
        val golden = Math.PI * (3.0 - sqrt(5.0))
        List(n) { i ->
            val y = 1.0 - (i.toDouble() / (n - 1)) * 2.0
            val rad = sqrt((1.0 - y * y).coerceAtLeast(0.0))
            val theta = golden * i
            // deterministic per-point brightness jitter, so the sphere sparkles unevenly
            val shade = 0.72f + 0.28f * ((i * 2654435761L % 1000) / 1000f)
            Pt((cos(theta) * rad).toFloat(), y.toFloat(), (sin(theta) * rad).toFloat(), shade)
        }
    }

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }

    /** Base (fully-lit, front) color per state; depth and shade darken from here. */
    fun baseColor(state: OrbState): Int = when (state) {
        OrbState.IDLE -> Color.parseColor("#8FB8E8")     // steel blue
        OrbState.LISTENING -> Color.parseColor("#F2C14E") // gold
        OrbState.THINKING -> Color.parseColor("#A678F0")  // purple
        OrbState.SPEAKING -> Color.parseColor("#E8ECF2")  // white / silver
        OrbState.OFFLINE -> Color.parseColor("#5E7186")   // dim blue-grey
    }

    /** Radius multiplier for the state, animated by [timeMs]. */
    fun radiusScale(state: OrbState, timeMs: Long): Float {
        val t = timeMs / 1000.0
        return when (state) {
            OrbState.IDLE -> 1f + 0.02f * sin(t * 2 * Math.PI / 4.0).toFloat() // slow breath, 4 s
            OrbState.LISTENING -> 0.82f + 0.015f * sin(t * 2 * Math.PI * 2.0).toFloat()
            OrbState.THINKING -> 0.95f
            OrbState.SPEAKING -> 1.07f + 0.04f * sin(t * 2 * Math.PI * 3.0).toFloat() // voice pulse ~3 Hz
            OrbState.OFFLINE -> 0.95f
        }
    }

    /**
     * Draws the sphere centered at (cx, cy) with rest radius [baseR].
     * [dim] multiplies overall alpha (Quiet dims the idle orb to 60%).
     */
    fun draw(c: Canvas, cx: Float, cy: Float, baseR: Float, state: OrbState, timeMs: Long, dim: Float = 1f) {
        val r = baseR * radiusScale(state, timeMs)
        val base = baseColor(state)
        val alphaScale = (if (state == OrbState.OFFLINE) 0.4f else 1f) * dim

        // soft halo behind the sphere
        fill.shader = RadialGradient(
            cx, cy, r * 1.35f,
            withAlpha(base, (46 * alphaScale).toInt()), withAlpha(base, 0), Shader.TileMode.CLAMP
        )
        c.drawCircle(cx, cy, r * 1.35f, fill)
        fill.shader = null

        val spinSpeed = when (state) {
            OrbState.THINKING -> 3.0
            OrbState.LISTENING -> 1.4
            OrbState.OFFLINE -> 0.25
            else -> 1.0
        }
        val angY = timeMs / 1000.0 * 0.12 * spinSpeed
        val tiltX = 0.42
        val cosY = cos(angY).toFloat(); val sinY = sin(angY).toFloat()
        val cosX = cos(tiltX).toFloat(); val sinX = sin(tiltX).toFloat()

        for (p in points) {
            // rotate around Y, then tilt around X
            val x1 = p.x * cosY + p.z * sinY
            val z1 = -p.x * sinY + p.z * cosY
            val y2 = p.y * cosX - z1 * sinX
            val z2 = p.y * sinX + z1 * cosX
            val depth = (z2 + 1f) / 2f // 0 = back, 1 = front
            val a = ((40f + 215f * depth) * p.shade * alphaScale).toInt().coerceIn(0, 255)
            fill.color = shadeColor(base, 0.45f + 0.55f * depth * p.shade, a)
            val pr = (baseR / 60f) * (0.55f + 1.05f * depth)
            c.drawCircle(cx + x1 * r, cy + y2 * r, pr.coerceAtLeast(0.6f), fill)
        }
    }

    /**
     * Two thin orbit rings (tilted ellipses) around the orb at (cx, cy), radius ~1.3 R.
     * Drawn under the satellites; the caller places satellite dots via [satelliteXY].
     */
    fun drawRings(c: Canvas, cx: Float, cy: Float, baseR: Float, color: Int, strokeW: Float) {
        ringPaint.strokeWidth = strokeW
        ringPaint.color = withAlpha(color, 90)
        for ((deg, squash) in listOf(-18f to 0.34f, 22f to 0.26f)) {
            c.save()
            c.translate(cx, cy)
            c.rotate(deg)
            c.scale(1f, squash)
            c.drawCircle(0f, 0f, baseR * 1.30f, ringPaint)
            c.restore()
        }
    }

    /**
     * Position of satellite [index] (0..3) on the main orbit ring — a tilted ellipse
     * matching ring 1 of [drawRings]. Satellites drift a few degrees slowly so the ring
     * feels alive without the labels wandering off.
     */
    fun satelliteXY(index: Int, cx: Float, cy: Float, baseR: Float, timeMs: Long): Pair<Float, Float> {
        val baseAngles = doubleArrayOf(225.0, 315.0, 135.0, 45.0) // NAV, HOME, MUSIC, PHONE spots
        val drift = 5.0 * sin(timeMs / 9000.0 + index * 1.7)
        val a = Math.toRadians(baseAngles[index] + drift)
        val rx = baseR * 1.30f
        val ry = rx * 0.34f
        val ex = (rx * cos(a)).toFloat()
        val ey = (ry * sin(a)).toFloat()
        // rotate the ellipse point by ring 1's tilt (-18°)
        val rot = Math.toRadians(-18.0)
        val x = ex * cos(rot) - ey * sin(rot)
        val y = ex * sin(rot) + ey * cos(rot)
        return (cx + x.toFloat()) to (cy + y.toFloat())
    }

    private fun shadeColor(base: Int, f: Float, alpha: Int): Int = Color.argb(
        alpha,
        (Color.red(base) * f).toInt().coerceIn(0, 255),
        (Color.green(base) * f).toInt().coerceIn(0, 255),
        (Color.blue(base) * f).toInt().coerceIn(0, 255),
    )

    private fun withAlpha(color: Int, a: Int) = (color and 0x00FFFFFF) or (a.coerceIn(0, 255) shl 24)
}
