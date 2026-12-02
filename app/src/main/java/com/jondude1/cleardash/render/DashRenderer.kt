package com.jondude1.cleardash.render

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import com.jondude1.cleardash.car.FaceRenderer
import com.jondude1.cleardash.car.OrbRenderer
import com.jondude1.cleardash.companion.CardKind
import com.jondude1.cleardash.companion.CompCard
import com.jondude1.cleardash.companion.Companion
import com.jondude1.cleardash.companion.CompanionState
import com.jondude1.cleardash.companion.FaceEngine
import com.jondude1.cleardash.companion.OrbState
import com.jondude1.cleardash.data.FullSight
import com.jondude1.cleardash.data.MediaInfo
import com.jondude1.cleardash.data.Prefs
import com.jondude1.cleardash.data.Severity
import com.jondude1.cleardash.data.TireReading
import com.jondude1.cleardash.data.VehicleState
import com.jondude1.cleardash.data.Wheel
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

enum class DashMode(val title: String) { COMPANION("COMPANION"), DASH("DRIVE"), GAUGES("GAUGES"), EVERYTHING("EVERYTHING"), TIRES("TIRES") }

/**
 * Draws every ClearDash view onto a plain Canvas — the Android Auto surface and the
 * phone preview use this same code, so they look identical.
 *
 * Tuned for the 2018 CX-5's 7" 800×480 Mazda Connect screen. Sporty black + Soul Red:
 * a near-black stage (no blue tint), thick segmented gauge arcs, big high-contrast
 * white type — nothing that must be read while driving is dimmer than #9BA1A8, because
 * the old blue-grey palette photographed washed-out and muddy in daylight.
 */
class DashRenderer {

    object Pal {
        val BG_TOP = Color.parseColor("#0A0A0B")
        val BG_BOTTOM = Color.parseColor("#060607")  // near-black stage
        val PANEL_TOP = Color.parseColor("#121317")
        val PANEL_BOTTOM = Color.parseColor("#101114")
        val CELL = Color.parseColor("#17181B")       // chunky stat blocks on a panel
        val HAIRLINE = Color.parseColor("#232529")   // panel edge
        val TRACK = Color.parseColor("#222428")      // unlit arc / progress track
        val TEXT = Color.parseColor("#FFFFFF")
        val TEXT2 = Color.parseColor("#C9CDD2")
        val SILVER = Color.parseColor("#9BA1A8")     // dimmest anything readable gets
        val DIM = Color.parseColor("#9BA1A8")
        val RED = Color.parseColor("#E4002B")        // Soul Red Crystal, primary accent
        val RED_DEEP = Color.parseColor("#9E1B32")   // Soul Red, shadow / gradient tail
        val AMBER = Color.parseColor("#FFB02E")
        val ALARM = Color.parseColor("#FF3B30")      // bright red: faults, over the limit
        val GREEN = Color.parseColor("#2FD574")
        val OK = Color.parseColor("#2FD574")
    }

    private val thin = Typeface.create("sans-serif-thin", Typeface.NORMAL)
    private val light = Typeface.create("sans-serif-light", Typeface.NORMAL)
    private val regular = Typeface.create("sans-serif", Typeface.NORMAL)
    private val medium = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    private val bold = Typeface.create("sans-serif", Typeface.BOLD)
    private val condensed = Typeface.create("sans-serif-condensed", Typeface.BOLD)

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { fontFeatureSettings = "tnum" }
    private val bmpPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val r = RectF()
    private val r2 = RectF()
    private val path = Path()
    private val clock = SimpleDateFormat("h:mm", Locale.US)
    private val ampm = SimpleDateFormat("a", Locale.US)
    private val dateFmt = SimpleDateFormat("EEEE, MMMM d", Locale.US)

    private val orb = OrbRenderer()
    private val face = FaceRenderer()

    // Face card-reaction bookkeeping (spec H): a new card pulls a glance; a
    // card that ages out unanswered earns at most one shrug per drive.
    private var lastSeenCard: CompCard? = null

    private var shownSpeed = 0f
    private var lastMode: DashMode? = null
    private var modeChangedAt = 0L
    private var u = 1f // one layout unit ≈ 1% of drawing height

    /** Cut-out photo of a blue 2018 CX-5 (set by whoever owns a Context). */
    var carPhoto: Bitmap? = null

    /** When set, the startup sequence plays from this moment (ms, System.currentTimeMillis). */
    var introStart = 0L

    fun startIntro() {
        introStart = System.currentTimeMillis()
    }

    val introRunning: Boolean get() = introStart > 0 && System.currentTimeMillis() - introStart < INTRO_MS

    fun draw(c: Canvas, area: RectF, fullW: Int, fullH: Int, s: VehicleState, mode: DashMode, knobHint: Boolean = false) {
        // background over the whole surface (also behind Android Auto's own chrome)
        fill.shader = LinearGradient(0f, 0f, 0f, fullH.toFloat(), Pal.BG_TOP, Pal.BG_BOTTOM, Shader.TileMode.CLAMP)
        c.drawRect(0f, 0f, fullW.toFloat(), fullH.toFloat(), fill)
        fill.shader = null

        val target = s.bestSpeed ?: 0f
        shownSpeed += (target - shownSpeed) * 0.22f
        if (area.width() < 10 || area.height() < 10) return
        u = min(area.height() / 100f, area.width() / 172f)

        val ie = if (introStart > 0) System.currentTimeMillis() - introStart else Long.MAX_VALUE
        if (ie < INTRO_HOLD_MS) {
            drawIntro(c, fullW.toFloat(), fullH.toFloat(), ie)
            return
        }
        shownSpeed = if (ie < INTRO_MS) target else shownSpeed

        val now = System.currentTimeMillis()
        if (mode != lastMode) {
            if (lastMode != null) modeChangedAt = now
            lastMode = mode
        }

        // The Companion view draws its own header (clock · nav · Atlas pill), so it
        // gets the whole area; the other views share the tab strip.
        val stripH = if (mode == DashMode.COMPANION) 0f else 9f * u
        if (mode != DashMode.COMPANION) {
            drawTopStrip(c, RectF(area.left, area.top, area.right, area.top + stripH), s, mode, knobHint)
        }
        val body = RectF(area.left, area.top + stripH, area.right, area.bottom)

        // gentle cross-fade when switching views
        val t = ((now - modeChangedAt) / 220f).coerceIn(0f, 1f)
        val save = if (t < 1f) c.saveLayerAlpha(body, (255 * t).toInt()) else -1
        when (mode) {
            DashMode.COMPANION -> drawCompanion(c, body, s)
            DashMode.DASH -> drawDash(c, body, s)
            DashMode.GAUGES -> drawGauges(c, body, s)
            DashMode.EVERYTHING -> drawEverything(c, body, s)
            DashMode.TIRES -> drawTires(c, body, s)
        }
        if (save >= 0) c.restoreToCount(save)

        // The alert banner rides on top of every view except DRIVE (which draws it
        // inside its own panel already).
        if (mode != DashMode.DASH) {
            val alert = s.activeAlerts.maxByOrNull { it.severity.ordinal }
            if (alert != null) {
                val ay = if (mode == DashMode.COMPANION) body.top + 13.6f * u else body.top + 1f * u
                drawAlert(
                    c, RectF(body.left + 4.5f * u, ay, body.right - 4.5f * u, ay + 8.5f * u),
                    alert.title, alert.message, alert.severity,
                )
            }
        }

        // the intro dissolves into the dashboard
        if (ie < INTRO_MS) {
            val a = 1f - (ie - INTRO_HOLD_MS) / (INTRO_MS - INTRO_HOLD_MS).toFloat()
            val l = c.saveLayerAlpha(0f, 0f, fullW.toFloat(), fullH.toFloat(), (255 * a.coerceIn(0f, 1f)).toInt())
            drawIntro(c, fullW.toFloat(), fullH.toFloat(), INTRO_HOLD_MS.toLong())
            c.restoreToCount(l)
        }
    }

    // ───────────────────────── STARTUP ─────────────────────────

    private fun easeOut(x: Float): Float { val t = x.coerceIn(0f, 1f); return 1f - (1f - t) * (1f - t) * (1f - t) }
    private fun phase(e: Long, start: Int, end: Int) = easeOut((e - start) / (end - start).toFloat())

    /**
     * Black stage → the blue CX-5 fades up under a soft spotlight → the name appears →
     * a Soul Red line draws outward. Works at any size (car screen or phone).
     */
    fun drawIntro(c: Canvas, w: Float, h: Float, e: Long) {
        c.drawColor(Color.BLACK)
        val unit = min(h / 100f, w / 100f)
        val carIn = phase(e, 0, 1100)
        val nameIn = phase(e, 700, 1500)
        val lineIn = phase(e, 1050, 1850)

        val photo = carPhoto
        val ar = if (photo != null) photo.width.toFloat() / photo.height else 1.95f
        val carW = min(w * 0.64f, h * 0.50f * ar)
        val carH = carW / ar
        val cx = w / 2
        val cy = h * 0.43f

        // spotlight — a deep red-black pool of light on the black stage
        fill.shader = RadialGradient(cx, cy, max(carW * 0.8f, 1f),
            withAlpha(Color.parseColor("#2E050B"), (170 * carIn).toInt()), withAlpha(Color.BLACK, 0), Shader.TileMode.CLAMP)
        c.drawCircle(cx, cy, carW * 0.8f, fill)
        fill.shader = null

        // ground shadow
        val gy = cy + carH * 0.47f
        c.save()
        c.scale(1f, 0.16f, cx, gy)
        fill.shader = RadialGradient(cx, gy, max(carW * 0.52f, 1f), withAlpha(Color.BLACK, (230 * carIn).toInt()), withAlpha(Color.BLACK, 0), Shader.TileMode.CLAMP)
        c.drawCircle(cx, gy, carW * 0.52f, fill)
        fill.shader = null
        c.restore()

        if (photo != null) {
            val scale = 1.06f - 0.06f * carIn
            val dw = carW * scale; val dh = carH * scale
            r2.set(cx - dw / 2, cy - dh / 2 + (1f - carIn) * 2f * unit, cx + dw / 2, cy + dh / 2 + (1f - carIn) * 2f * unit)
            bmpPaint.colorFilter = null
            bmpPaint.alpha = (255 * carIn).toInt()
            c.drawBitmap(photo, null, r2, bmpPaint)
            bmpPaint.alpha = 255
        }

        // name
        val name = Prefs.carName.uppercase()
        text.textAlign = Paint.Align.CENTER
        text.typeface = light
        text.textSize = min(5.6f * unit, w * 0.05f)
        text.letterSpacing = 0.55f
        text.color = withAlpha(Pal.TEXT, (255 * nameIn).toInt())
        val ty = cy + carH * 0.5f + text.textSize * 2.2f
        // letterSpacing adds trailing space; nudge to optical center
        c.drawText(name, cx + text.letterSpacing * text.textSize / 2, ty, text)
        val nameW = text.measureText(name)
        text.letterSpacing = 0f
        text.textAlign = Paint.Align.LEFT

        // Soul Red line
        val lw = nameW * 1.1f * lineIn
        if (lw > 1f) {
            val ly = ty + text.textSize * 0.9f
            fill.shader = LinearGradient(cx - lw / 2, 0f, cx + lw / 2, 0f,
                intArrayOf(withAlpha(Pal.RED, 0), Pal.RED, withAlpha(Pal.RED, 0)), null, Shader.TileMode.CLAMP)
            c.drawRect(cx - lw / 2, ly, cx + lw / 2, ly + max(1.5f, unit * 0.35f), fill)
            fill.shader = null
        }
    }

    // ───────────────────────── top strip ─────────────────────────

    private fun drawTopStrip(c: Canvas, b: RectF, s: VehicleState, mode: DashMode, knobHint: Boolean) {
        val pad = 4.5f * u
        val y = b.centerY() + 1.6f * u
        text.textSize = 3.4f * u
        text.letterSpacing = 0.22f
        var x = b.left + pad
        if (knobHint) {
            text.typeface = bold
            text.color = Pal.TEXT
            c.drawText("TURN THE KNOB TO SWITCH VIEWS", x, y, text)
        } else {
            for (m in DashMode.entries) {
                val active = m == mode
                text.typeface = if (active) bold else medium
                text.color = if (active) Pal.TEXT else Pal.TEXT2
                c.drawText(m.title, x, y, text)
                val w = text.measureText(m.title)
                if (active) {
                    fill.color = Pal.RED
                    r.set(x, y + 1.5f * u, x + w - text.letterSpacing * text.textSize, y + 2.5f * u)
                    c.drawRoundRect(r, 0.5f * u, 0.5f * u, fill)
                }
                x += w + 4.5f * u
            }
        }

        if (mode == DashMode.GAUGES || mode == DashMode.TIRES) {
            // Atlas rides along on the data views too: the state pill carries a
            // mini orb inside it, at its left edge (Gemini final-gauges target).
            drawStatePill(c, b.right - pad, b.centerY(), withOrb = true)
            text.letterSpacing = 0f
            return
        }

        // status, right aligned: green dot = that source is live, grey = it isn't
        val items = listOf(
            "GPS" to s.gpsOk,
            "OBD" to s.obd.connected,
            "TIRES" to s.tires.values.any { System.currentTimeMillis() - it.seenAt < 120_000 },
        )
        text.typeface = medium
        text.textSize = 2.9f * u
        text.letterSpacing = 0.18f
        var rx = b.right - pad
        for ((label, ok) in items.reversed()) {
            val w = text.measureText(label)
            text.color = if (ok) Pal.TEXT2 else Pal.SILVER
            c.drawText(label, rx - w, y, text)
            fill.color = if (ok) Pal.GREEN else Pal.SILVER
            c.drawCircle(rx - w - 2.0f * u, y - 1.0f * u, 0.85f * u, fill)
            rx -= w + 5.6f * u
        }
        text.letterSpacing = 0f
    }

    /** Accent color for the Atlas state pill / mini orb, by companion state. */
    private fun stateColor(): Int = when {
        CompanionState.quietDrive && CompanionState.orbState == OrbState.IDLE -> Color.parseColor("#5E84B8")
        else -> orb.baseColor(CompanionState.orbState)
    }

    /**
     * The "ATLAS · AT REST" pill: dark chip, thin border and text in the state color.
     * Right edge at [right], vertically centered on [cy]. Returns the pill's width.
     * With [withOrb], a mini orb rides INSIDE the pill at its left edge and the
     * label shifts right to make room (the data-view treatment).
     */
    private fun drawStatePill(c: Canvas, right: Float, cy: Float, withOrb: Boolean = false): Float {
        val label = CompanionState.pillLabel()
        val col = stateColor()
        text.typeface = medium
        text.textSize = 2.7f * u
        text.letterSpacing = 0.16f
        val tw = text.measureText(label)
        val orbSlot = if (withOrb) 6.8f * u else 0f // orb diameter 4.6u + gap
        val w = tw + 5.5f * u + orbSlot
        val h = 5.6f * u
        r.set(right - w, cy - h / 2, right, cy + h / 2)
        fill.color = Color.parseColor("#0D0E10")
        c.drawRoundRect(r, h / 2, h / 2, fill)
        stroke.shader = null
        stroke.strokeWidth = 0.28f * u
        stroke.color = withAlpha(col, 170)
        c.drawRoundRect(r, h / 2, h / 2, stroke)
        if (withOrb) {
            val dim = if (CompanionState.quietDrive) 0.6f else 1f
            orb.draw(c, right - w + 2.8f * u + 2.3f * u, cy, 2.3f * u,
                CompanionState.orbState, System.currentTimeMillis(), dim)
        }
        text.color = col
        c.drawText(label, right - w + 2.8f * u + orbSlot, cy + text.textSize * 0.36f, text)
        text.letterSpacing = 0f
        return w
    }

    // ───────────────────────── DRIVE ─────────────────────────

    private fun drawDash(c: Canvas, a: RectF, s: VehicleState) {
        val p = 4.5f * u
        val inner = RectF(a.left + p, a.top + 1f * u, a.right - p, a.bottom - p)
        val ringSize = min(inner.height(), inner.width() * 0.43f)
        val ringBox = RectF(inner.left, inner.centerY() - ringSize / 2, inner.left + ringSize, inner.centerY() + ringSize / 2)
        drawSpeedDial(c, ringBox, s)

        val right = RectF(ringBox.right + p, inner.top, inner.right, inner.bottom)
        if (right.width() < 30 * u) return
        panel(c, right)

        val ip = 4f * u
        val content = RectF(right.left + ip, right.top + ip * 0.8f, right.right - ip, right.bottom - ip * 0.6f)

        // alert takes the top of the panel
        val alert = s.activeAlerts.maxByOrNull { it.severity.ordinal }
        var top = content.top
        if (alert != null) {
            val h = 9.5f * u
            drawAlert(c, RectF(content.left, top, content.right, top + h), alert.title, alert.message, alert.severity)
            top += h + 2.4f * u
        }

        val statsH = 17f * u
        val statsBox = RectF(content.left, content.bottom - statsH, content.right, content.bottom)
        val media = s.media
        val avail = statsBox.top - top - 2 * 2.4f * u
        val mediaH = if (media != null) min(avail * 0.44f, 22f * u) else 0f
        val navBox = RectF(content.left, top, content.right, top + avail - mediaH - (if (media != null) 2.4f * u else 0f))
        drawNav(c, navBox, s)

        if (media != null) {
            hairline(c, content.left, navBox.bottom + 1.2f * u, content.right)
            drawMedia(c, RectF(content.left, navBox.bottom + 2.4f * u, content.right, navBox.bottom + 2.4f * u + mediaH), media)
        }
        hairline(c, content.left, statsBox.top - 2.4f * u, content.right)
        drawStats(c, statsBox, s)
    }

    private fun drawSpeedDial(c: Canvas, box: RectF, s: VehicleState) {
        val cx = box.centerX()
        val cy = box.centerY() + box.height() * 0.03f
        val rad = box.width() / 2 - 3.5f * u
        val limit = s.speedLimitMph
        val speed = shownSpeed
        val maxSpeed = if (speed > 95) 140f else 100f
        val over = limit != null && speed > limit + 2
        val wayOver = limit != null && speed > limit + 9
        val hot = if (over) Pal.ALARM else Pal.RED

        // ambient glow behind the dial
        val glowA = (24 + min(speed, 80f) * 0.5f).toInt()
        fill.shader = RadialGradient(cx, cy, rad * 1.1f, withAlpha(hot, glowA), withAlpha(hot, 0), Shader.TileMode.CLAMP)
        c.drawCircle(cx, cy, rad * 1.1f, fill)
        fill.shader = null

        // inner disc
        fill.shader = RadialGradient(cx, cy - rad * 0.3f, rad, Color.parseColor("#141417"), Color.parseColor("#060607"), Shader.TileMode.CLAMP)
        c.drawCircle(cx, cy, rad * 0.80f, fill)
        fill.shader = null
        stroke.strokeWidth = 0.3f * u
        stroke.color = Pal.HAIRLINE
        c.drawCircle(cx, cy, rad * 0.80f, stroke)

        r.set(cx - rad, cy - rad, cx + rad, cy + rad)
        stroke.strokeWidth = 2.6f * u
        stroke.color = Pal.TRACK
        c.drawArc(r, 150f, 240f, false, stroke)

        // ticks + numerals
        text.typeface = medium
        text.textSize = 3.1f * u
        text.textAlign = Paint.Align.CENTER
        val steps = (maxSpeed / 10).toInt()
        for (i in 0..steps) {
            val v = i * 10
            val ang = Math.toRadians(150.0 + 240.0 * v / maxSpeed)
            val major = (v % 20 == 0)
            val ro = rad - 3.0f * u
            val ri = rad - (if (major) 5.6f else 4.2f) * u
            stroke.strokeWidth = (if (major) 0.7f else 0.4f) * u
            stroke.color = if (major) Pal.TEXT2 else Pal.SILVER
            c.drawLine(cx + (ro * cos(ang)).toFloat(), cy + (ro * sin(ang)).toFloat(),
                cx + (ri * cos(ang)).toFloat(), cy + (ri * sin(ang)).toFloat(), stroke)
            if (major && v > 0 && v < maxSpeed) {
                val rn = rad - 9.2f * u
                text.color = Pal.TEXT2
                c.drawText(v.toString(), cx + (rn * cos(ang)).toFloat(), cy + (rn * sin(ang)).toFloat() + 1.1f * u, text)
            }
        }

        // speed-limit notch on the bezel
        if (limit != null && limit <= maxSpeed) {
            val ang = Math.toRadians(150.0 + 240.0 * limit / maxSpeed)
            stroke.strokeWidth = 0.6f * u
            stroke.color = Pal.TEXT
            val ro = rad + 1.8f * u
            val ri = rad - 1.8f * u
            c.drawLine(cx + (ro * cos(ang)).toFloat(), cy + (ro * sin(ang)).toFloat(),
                cx + (ri * cos(ang)).toFloat(), cy + (ri * sin(ang)).toFloat(), stroke)
        }

        // value arc: thick, with a soft bloom underneath and a bright tip. The sweep is
        // measured against the speed limit when it's known (the ring reads as "how much
        // of the limit am I using"), else against 100 mph; the tick scale stays 0–100.
        // Over the limit the whole arc goes solid bright red.
        val frac = if (limit != null && limit > 0) (speed / limit).coerceIn(0f, 1f)
        else (speed / maxSpeed).coerceIn(0f, 1f)
        val sweep = 240f * frac
        if (sweep > 0.3f) {
            stroke.color = withAlpha(hot, 50)
            stroke.strokeWidth = 6.4f * u
            c.drawArc(r, 150f, sweep, false, stroke)
            if (over) {
                stroke.shader = null
                stroke.color = Pal.ALARM
            } else {
                stroke.shader = LinearGradient(r.left, r.bottom, r.right, r.top,
                    intArrayOf(Pal.RED_DEEP, Pal.RED, Pal.ALARM), null, Shader.TileMode.CLAMP)
            }
            stroke.strokeWidth = 3.2f * u
            c.drawArc(r, 150f, sweep, false, stroke)
            stroke.shader = null
            val ang = Math.toRadians(150.0 + sweep)
            val tx = cx + (rad * cos(ang)).toFloat()
            val ty = cy + (rad * sin(ang)).toFloat()
            fill.color = withAlpha(hot, 90)
            c.drawCircle(tx, ty, 3.0f * u, fill)
            fill.color = Color.WHITE
            c.drawCircle(tx, ty, 1.3f * u, fill)
        }

        // the number — big, bold condensed, shrunk only if it would crowd the disc
        val shown = if (s.bestSpeed == null) "––" else speed.roundToInt().toString()
        text.typeface = condensed
        text.textSize = fitTextSize(shown, rad * 1.58f, rad * 1.06f, rad * 0.55f)
        text.color = if (wayOver) Pal.ALARM else Pal.TEXT
        c.drawText(shown, cx, cy + text.textSize * 0.32f, text)
        text.typeface = medium
        text.textSize = 3.2f * u
        text.letterSpacing = 0.35f
        text.color = Pal.TEXT2
        c.drawText("MPH", cx + text.letterSpacing * text.textSize / 2, cy + rad * 0.38f, text)
        text.letterSpacing = 0f

        // speed limit sign, nested in the dial's open bottom
        if (limit != null) {
            // road-sign badge: white rounded square, Soul Red border, black number
            val w = 11.5f * u
            val h = 14f * u
            r2.set(cx - w / 2, cy + rad * 0.60f, cx + w / 2, cy + rad * 0.60f + h)
            if (r2.bottom > box.bottom + 3f * u) r2.offset(0f, box.bottom + 3f * u - r2.bottom)
            fill.color = Color.WHITE
            c.drawRoundRect(r2, 1.6f * u, 1.6f * u, fill)
            stroke.strokeWidth = 0.6f * u
            stroke.color = Pal.RED
            c.drawRoundRect(r2, 1.6f * u, 1.6f * u, stroke)
            text.color = Color.BLACK
            text.typeface = condensed
            text.textSize = 2.2f * u
            c.drawText("SPEED", r2.centerX(), r2.top + 3.6f * u, text)
            c.drawText("LIMIT", r2.centerX(), r2.top + 5.9f * u, text)
            text.textSize = 6.8f * u
            c.drawText(limit.toString(), r2.centerX(), r2.bottom - 1.8f * u, text)
        } else if (!s.gpsOk) {
            text.typeface = medium
            text.textSize = 2.8f * u
            text.letterSpacing = 0.2f
            text.color = Pal.TEXT2
            c.drawText("ACQUIRING GPS", cx, cy + rad * 0.66f, text)
            text.letterSpacing = 0f
        }
        text.textAlign = Paint.Align.LEFT
    }

    private fun drawNav(c: Canvas, b: RectF, s: VehicleState) {
        val nav = s.nav?.takeIf { System.currentTimeMillis() - it.updatedAt < 5 * 60_000 }
        val h = b.height()
        if (nav != null) {
            // the maneuver icon sits in a filled dark rounded square with a red border —
            // the old bare ring read as an empty red circle on the Mazda screen
            val d = min(h * 0.82f, 22f * u)
            val icx = b.left + d / 2
            val icy = b.top + min(d / 2 + 0.6f * u, h / 2)
            r.set(icx - d / 2, icy - d / 2, icx + d / 2, icy + d / 2)
            val icon = nav.icon
            if (icon != null) {
                fill.color = Pal.CELL
                c.drawRoundRect(r, 2.2f * u, 2.2f * u, fill)
                stroke.strokeWidth = 0.55f * u
                stroke.color = Pal.RED
                c.drawRoundRect(r, 2.2f * u, 2.2f * u, stroke)
                drawTinted(c, icon, r, 0.15f)
            } else {
                // no bitmap from the nav app: a bold white arrow on Soul Red
                fill.shader = LinearGradient(r.left, r.top, r.right, r.bottom, Pal.RED, Pal.RED_DEEP, Shader.TileMode.CLAMP)
                c.drawRoundRect(r, 2.2f * u, 2.2f * u, fill)
                fill.shader = null
                path.reset()
                path.moveTo(icx - d * 0.09f, icy + d * 0.30f)
                path.lineTo(icx - d * 0.09f, icy - d * 0.03f)
                path.lineTo(icx - d * 0.28f, icy - d * 0.03f)
                path.lineTo(icx, icy - d * 0.32f)
                path.lineTo(icx + d * 0.28f, icy - d * 0.03f)
                path.lineTo(icx + d * 0.09f, icy - d * 0.03f)
                path.lineTo(icx + d * 0.09f, icy + d * 0.30f)
                path.close()
                fill.color = Color.WHITE
                c.drawPath(path, fill)
            }

            val tx = b.left + d + 4f * u
            val tw = b.right - tx
            val distSize = min(11.5f * u, h * 0.46f)
            text.typeface = bold
            text.textSize = distSize
            text.color = Pal.TEXT
            val distBase = b.top + distSize * 0.86f
            c.drawText(fit(nav.distance.ifEmpty { "Next" }, tw), tx, distBase, text)
            text.typeface = medium
            text.textSize = 4.9f * u
            text.color = Pal.TEXT
            val lines = if (h > 26f * u) 2 else 1
            wrap(c, nav.instruction, tx, distBase + 6.4f * u, tw, lines, 6.2f * u)
            if (nav.eta.isNotEmpty() && h > 22f * u) {
                caps(c, nav.eta.uppercase(), tx, b.bottom - 0.4f * u, tw, Pal.TEXT2)
            }
        } else {
            val now = Date()
            val hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
            val greet = when (hour) { in 5..11 -> "GOOD MORNING"; in 12..16 -> "GOOD AFTERNOON"; else -> "GOOD EVENING" }
            caps(c, greet, b.left, b.top + 3.2f * u, b.width(), Pal.TEXT2)
            val clockSize = min(15f * u, h * 0.54f)
            text.typeface = light
            text.textSize = clockSize
            text.color = Pal.TEXT
            val base = b.top + 4.8f * u + clockSize * 0.84f
            val t = clock.format(now)
            c.drawText(t, b.left - 0.4f * u, base, text)
            val tw = text.measureText(t)
            text.typeface = medium
            text.textSize = 3.6f * u
            text.color = Pal.TEXT2
            c.drawText(ampm.format(now), b.left + tw + 1.4f * u, base, text)
            if (h > 26f * u) {
                text.typeface = regular
                text.textSize = 3.8f * u
                text.color = Pal.TEXT2
                c.drawText(dateFmt.format(now), b.left, base + 6.0f * u, text)
            }
        }
    }

    private fun drawMedia(c: Canvas, b: RectF, m: MediaInfo) {
        val artSize = b.height()
        val art = RectF(b.left, b.top, b.left + artSize, b.top + artSize)
        val radius = 1.8f * u
        if (m.art != null) {
            c.save()
            path.reset()
            path.addRoundRect(art, radius, radius, Path.Direction.CW)
            c.clipPath(path)
            drawCover(c, m.art, art)
            c.restore()
        } else {
            fill.shader = LinearGradient(art.left, art.top, art.right, art.bottom, Pal.RED_DEEP, Color.parseColor("#2A0A0E"), Shader.TileMode.CLAMP)
            c.drawRoundRect(art, radius, radius, fill)
            fill.shader = null
            text.typeface = light
            text.textAlign = Paint.Align.CENTER
            text.textSize = artSize * 0.46f
            text.color = Pal.TEXT
            c.drawText(m.appName.take(1).uppercase(), art.centerX(), art.centerY() + text.textSize * 0.36f, text)
            text.textAlign = Paint.Align.LEFT
        }

        val tx = art.right + 3.2f * u
        val tw = b.right - tx - 6f * u
        caps(c, m.appName.uppercase(), tx, b.top + 2.6f * u, tw, Pal.TEXT2)
        text.typeface = medium
        text.textSize = 4.8f * u
        text.color = Pal.TEXT
        c.drawText(fit(m.title.ifEmpty { m.appName }, tw), tx, b.top + 8.4f * u, text)
        if (b.height() > 15f * u && m.artist.isNotBlank()) {
            text.typeface = regular
            text.textSize = 3.6f * u
            text.color = Pal.TEXT2
            c.drawText(fit(m.artist, tw), tx, b.top + 13.2f * u, text)
        }

        // play state glyph
        val gx = b.right - 2.2f * u
        val gy = b.top + 7f * u
        fill.color = if (m.playing) Pal.TEXT else Pal.TEXT2
        if (m.playing) {
            r2.set(gx - 1.5f * u, gy - 2.1f * u, gx - 0.55f * u, gy + 2.1f * u); c.drawRoundRect(r2, 0.3f * u, 0.3f * u, fill)
            r2.set(gx + 0.55f * u, gy - 2.1f * u, gx + 1.5f * u, gy + 2.1f * u); c.drawRoundRect(r2, 0.3f * u, 0.3f * u, fill)
        } else {
            path.reset()
            path.moveTo(gx - 1.4f * u, gy - 2.3f * u); path.lineTo(gx + 2.0f * u, gy); path.lineTo(gx - 1.4f * u, gy + 2.3f * u); path.close()
            c.drawPath(path, fill)
        }

        if (m.durationMs > 0) {
            val pos = m.livePosition()
            val by = b.bottom - 0.6f * u
            val timeTxt = if (m.longForm) "−" + fmtTime(m.durationMs - pos) else fmtTime(pos)
            text.typeface = medium
            text.textSize = 2.8f * u
            text.color = Pal.TEXT2
            val timeW = text.measureText(timeTxt)
            val barRight = b.right - timeW - 2.4f * u
            c.drawText(timeTxt, b.right - timeW, by + 1.0f * u, text)
            stroke.shader = null
            stroke.strokeWidth = 1.2f * u
            stroke.color = Pal.TRACK
            c.drawLine(tx, by, barRight, by, stroke)
            val frac = (pos.toFloat() / m.durationMs).coerceIn(0f, 1f)
            if (frac > 0f) {
                stroke.color = Pal.RED
                c.drawLine(tx, by, tx + (barRight - tx) * frac, by, stroke)
            }
        }
    }

    private class Stat(val label: String, val value: String, val sub: String, val valueColor: Int, val subColor: Int)

    private fun drawStats(c: Canvas, b: RectF, s: VehicleState) {
        val o = s.obd
        val now = System.currentTimeMillis()

        // tires: show the lowest one
        val paired = Wheel.entries.filter { Prefs.tireId(it) != null }
        val fresh = paired.mapNotNull { w -> s.tires[w]?.takeIf { now - it.seenAt < 10 * 60_000 }?.let { w to it } }
        val tire = when {
            paired.isEmpty() -> Stat("TIRES", "—", "NOT PAIRED", Pal.TEXT2, Pal.TEXT2)
            fresh.isEmpty() -> Stat("TIRES", "—", "WAITING", Pal.TEXT2, Pal.TEXT2)
            else -> {
                val (w, low) = fresh.minBy { it.second.psi }
                val col = tireColor(low)
                if (col == Pal.TEXT) {
                    if (fresh.size == paired.size) Stat("TIRES", low.psi.roundToInt().toString(), "ALL ${paired.size} OK", Pal.TEXT, Pal.GREEN)
                    else Stat("TIRES", low.psi.roundToInt().toString(), "${fresh.size} OF ${paired.size}", Pal.TEXT, Pal.TEXT2)
                } else Stat("TIRES", low.psi.roundToInt().toString(), "${w.short} LOW", col, col)
            }
        }
        val live = o.connected
        val coolant = o.coolantF
        val volts = o.voltage
        val rpm = o.rpm ?: 0
        val fuel = o.fuelPct
        val coolantSub = when { !live -> "OBD OFF"; coolant == null -> ""; coolant < 160 -> "WARMING"; coolant >= 230 -> "HOT"; else -> "NORMAL" }
        val batterySub = when { !live || volts == null -> if (!live) "OBD OFF" else ""; rpm > 600 && volts < 13f -> "LOW CHARGE"; rpm > 600 -> "CHARGING"; volts < 11.9f -> "LOW"; else -> "RESTING" }
        val stats = listOf(
            tire,
            Stat("COOLANT", if (live && coolant != null) "${coolant.roundToInt()}°" else "—", coolantSub,
                if (live && coolant != null && coolant >= 230) Pal.ALARM else Pal.TEXT,
                when (coolantSub) { "WARMING" -> Pal.AMBER; "HOT" -> Pal.ALARM; "NORMAL" -> Pal.GREEN; else -> Pal.TEXT2 }),
            Stat("BATTERY", if (live && volts != null) "%.1f".format(volts) else "—", batterySub,
                if (live && volts != null && ((rpm > 600 && volts < 13f) || volts < 11.9f)) Pal.AMBER else Pal.TEXT,
                when (batterySub) { "CHARGING" -> Pal.GREEN; "LOW CHARGE" -> Pal.AMBER; "LOW" -> Pal.ALARM; else -> Pal.TEXT2 }),
            Stat("FUEL", if (live && fuel != null) "$fuel%" else "—",
                if (live && fuel != null) "≈ %.1f GAL".format(Prefs.tankGal * fuel / 100f) else if (!live) "OBD OFF" else "",
                if (live && fuel != null && fuel <= 8) Pal.ALARM else if (live && fuel != null && fuel < 15) Pal.AMBER else Pal.TEXT,
                Pal.TEXT2),
        )
        // four chunky blocks across the strip
        val cw = b.width() / stats.size
        stats.forEachIndexed { i, st ->
            val cell = RectF(b.left + cw * i + (if (i == 0) 0f else 1.1f * u), b.top,
                b.left + cw * (i + 1) - (if (i == stats.lastIndex) 0f else 1.1f * u), b.bottom)
            fill.color = Pal.CELL
            c.drawRoundRect(cell, 1.8f * u, 1.8f * u, fill)
            stroke.shader = null
            stroke.strokeWidth = 0.22f * u
            stroke.color = Pal.HAIRLINE
            c.drawRoundRect(cell, 1.8f * u, 1.8f * u, stroke)
            val x = cell.left + 2.8f * u
            val w = cell.width() - 5.2f * u
            caps(c, st.label, x, cell.top + 3.6f * u, w, Pal.TEXT2, 3.0f)
            text.typeface = condensed
            text.textSize = fitTextSize(st.value, w, 10.2f * u, 6f * u)
            text.color = st.valueColor
            c.drawText(st.value, x - 0.3f * u, cell.top + 13.2f * u, text)
            if (st.sub.isNotEmpty()) caps(c, st.sub, x, cell.bottom - 0.7f * u, w, st.subColor, 2.6f)
        }
    }

    private fun drawAlert(c: Canvas, b: RectF, title: String, message: String, sev: Severity) {
        // solid bar, one bold line, sized to fit: red with white text for faults,
        // amber with black text for warnings (a critical bar breathes between the two reds)
        val warn = sev == Severity.WARN
        val pulse = if (sev == Severity.CRITICAL) (0.5f + 0.5f * sin(System.currentTimeMillis() / 260.0).toFloat()) else 0f
        fill.color = when {
            warn -> Pal.AMBER
            sev == Severity.CRITICAL && pulse > 0.6f -> Pal.ALARM
            else -> Pal.RED
        }
        c.drawRoundRect(b, 2f * u, 2f * u, fill)
        val line = if (message.isNotBlank() && message != title) "$title — $message" else title
        text.typeface = bold
        text.color = if (warn) Color.BLACK else Color.WHITE
        text.textSize = fitTextSize(line, b.width() - 6f * u, 4.6f * u, 3.1f * u)
        c.drawText(fit(line, b.width() - 6f * u), b.left + 3f * u, b.centerY() + text.textSize * 0.36f, text)
    }

    // ───────────────────────── COMPANION ─────────────────────────

    private val GOLD = Color.parseColor("#F2C14E")
    private val dateShort = SimpleDateFormat("EEE, MMM d", Locale.US)

    /**
     * v4 — THE GHOST STAGE (Jon, 2026-12-02): the car version of the Desk /
     * Home Ghost stage. Pure black; the RoboEyes BARE at center-left (no pod,
     * no ring, no pill strip); permanent furniture — clock top-left with the
     * date under it, weather (glyph + temp) top-right, speed SMALL at the
     * lower-left with its limit chip; ONE ghost card at a time in the side
     * zone right of the face; the weather render floats above the eyes while
     * a weather card is up (the ghosts' Above-Eyes zone); the Atlas state
     * pill retires to the bottom-right corner.
     */
    private fun drawCompanion(c: Canvas, a: RectF, s: VehicleState) {
        val now = System.currentTimeMillis()
        val pad = 4.5f * u
        // The ghost stage is a void: pure black, no gradient.
        fill.color = Color.BLACK
        c.drawRect(a, fill)

        val header = RectF(a.left + pad, a.top + 0.6f * u, a.right - pad, a.top + 12.6f * u)
        drawCompanionHeader(c, header, s)

        // The face, bare — left of center so the side card zone has its room.
        val cx = a.left + a.width() * 0.30f
        val cy = a.top + a.height() * 0.55f
        val orbR = min(a.height() * 0.30f, a.width() * 0.155f)
        val state = CompanionState.orbState
        face.draw(c, cx, cy, orbR, now)

        // Above-Eyes render zone: while a weather card is up, the glyph and
        // the big temperature float above the face (Desk/Bedside grammar).
        val card = CompanionState.currentCard
        if (card != null && card.kind == CardKind.WEATHER && CompanionState.weatherTempF != null) {
            val glyph = CompanionState.weatherGlyph
            val temp = CompanionState.weatherTempF!!
            val ry = cy - orbR * 1.85f
            drawWeatherGlyph(c, cx - 9.5f * u, ry, 4.6f * u, glyph)
            text.typeface = thin
            text.textSize = 10.5f * u
            text.color = Pal.TEXT
            c.drawText("$temp°", cx - 3.5f * u, ry + 3.6f * u, text)
        }

        // Speed: SMALL, lower-left, with the little road-sign limit chip.
        val speed = shownSpeed
        val limit = s.speedLimitMph
        val shown = if (s.bestSpeed == null) "––" else speed.roundToInt().toString()
        val speedBase = a.bottom - 3.2f * u
        text.typeface = condensed
        text.textSize = 6.6f * u
        text.color = if (limit != null && speed > limit + 9) Pal.ALARM else Pal.TEXT
        c.drawText(shown, a.left + pad, speedBase, text)
        val numW = text.measureText(shown)
        text.typeface = medium
        text.textSize = 2.2f * u
        text.letterSpacing = 0.28f
        text.color = Pal.TEXT2
        val mphW = text.measureText("MPH")
        c.drawText("MPH", a.left + pad + numW + 1.4f * u, speedBase, text)
        text.letterSpacing = 0f
        if (limit != null) {
            drawLimitChip(c, a.left + pad + numW + 1.4f * u + mphW + 2.4f * u, speedBase, limit, scale = 0.72f)
        }

        // The state pill, retired to the bottom-right corner.
        drawStatePill(c, a.right - pad, a.bottom - 4.4f * u)

        // Side card zone: ONE ghost card at a time, right of the face.
        val cardX = cx + orbR * 1.52f + 3f * u
        if (a.right - pad - cardX > 34f * u) {
            val zone = RectF(cardX, a.top + a.height() * 0.19f, a.right - pad, a.top + a.height() * 0.81f)
            drawGhostCard(c, zone, now)
            // Listening: everything but the face and the card dims down.
            if (state == OrbState.LISTENING) {
                fill.color = withAlpha(Color.BLACK, 135)
                c.drawRect(header, fill)
                c.drawRect(RectF(a.left, a.bottom - 12f * u, a.left + 34f * u, a.bottom), fill)
            }
        }
    }

    private fun drawCompanionHeader(c: Canvas, b: RectF, s: VehicleState) {
        val now = Date()
        text.textAlign = Paint.Align.LEFT
        // Clock top-left, date under it (mockup furniture).
        text.typeface = bold
        text.textSize = 5.8f * u
        text.color = Pal.TEXT
        val t = clock.format(now)
        c.drawText(t, b.left, b.top + 6.4f * u, text)
        val hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        val daypart = when (hour) { in 5..11 -> "MORNING"; in 12..16 -> "AFTERNOON"; else -> "EVENING" }
        caps(c, "${dateShort.format(now)} · $daypart", b.left + 0.2f * u, b.top + 10.8f * u, 44f * u, Pal.TEXT2, 2.4f)

        // center: the next turn, or the road we're on
        val nav = s.nav?.takeIf { System.currentTimeMillis() - it.updatedAt < 5 * 60_000 }
        text.textAlign = Paint.Align.CENTER
        when {
            nav != null && nav.instruction.isNotBlank() -> {
                text.typeface = medium
                text.textSize = 3.4f * u
                text.color = Pal.TEXT
                val line = if (nav.distance.isNotEmpty()) "Next · ${nav.instruction} · ${nav.distance}" else "Next · ${nav.instruction}"
                c.drawText(fit(line, b.width() * 0.40f), b.centerX(), b.top + 6.6f * u, text)
            }
            s.roadName != null -> caps(c, s.roadName!!.uppercase(), b.centerX(), b.top + 6.8f * u, b.width() * 0.4f, Pal.TEXT2, 2.8f)
        }
        text.textAlign = Paint.Align.LEFT

        // Weather furniture, top-right: glyph + temperature, condition under.
        // Honest blank: no snapshot, no furniture.
        val temp = CompanionState.weatherTempF
        if (temp != null) {
            text.typeface = bold
            text.textSize = 5.8f * u
            text.color = Pal.TEXT
            val tempText = "$temp°"
            val tw = text.measureText(tempText)
            c.drawText(tempText, b.right - tw, b.top + 6.4f * u, text)
            drawWeatherGlyph(c, b.right - tw - 5.6f * u, b.top + 4.2f * u, 3.1f * u, CompanionState.weatherGlyph)
            val cond = CompanionState.weatherCondition
            if (cond.isNotBlank()) {
                text.textAlign = Paint.Align.RIGHT
                caps(c, cond.uppercase(), b.right, b.top + 10.8f * u, 30f * u, Pal.TEXT2, 2.4f)
                text.textAlign = Paint.Align.LEFT
            }
        }
    }

    private val SKY = Color.parseColor("#78DCFF")

    /** Small weather glyphs for the stage furniture and the above-eyes render:
     *  sun, cloud, rain, storm bolt, snow — drawn, never emoji. */
    private fun drawWeatherGlyph(c: Canvas, cx: Float, cy: Float, r: Float, glyph: String) {
        fun cloud(top: Float, scale: Float, color: Int) {
            fill.color = color
            val rr = r * scale
            c.drawCircle(cx - rr * 0.42f, top + rr * 0.18f, rr * 0.52f, fill)
            c.drawCircle(cx + rr * 0.05f, top - rr * 0.16f, rr * 0.66f, fill)
            c.drawCircle(cx + rr * 0.52f, top + rr * 0.20f, rr * 0.46f, fill)
            r2.set(cx - rr * 0.94f, top + rr * 0.05f, cx + rr * 0.98f, top + rr * 0.52f)
            c.drawRoundRect(r2, rr * 0.4f, rr * 0.4f, fill)
        }
        when (glyph) {
            "SUNNY" -> {
                stroke.shader = null
                stroke.color = GOLD
                stroke.strokeWidth = 0.42f * u
                for (i in 0 until 8) {
                    val ang = Math.toRadians(i * 45.0)
                    c.drawLine(
                        cx + (cos(ang) * r * 0.78f).toFloat(), cy + (sin(ang) * r * 0.78f).toFloat(),
                        cx + (cos(ang) * r * 1.12f).toFloat(), cy + (sin(ang) * r * 1.12f).toFloat(), stroke,
                    )
                }
                fill.color = GOLD
                c.drawCircle(cx, cy, r * 0.55f, fill)
            }
            "RAIN" -> {
                cloud(cy - r * 0.35f, 0.9f, SKY)
                stroke.shader = null
                stroke.color = SKY
                stroke.strokeWidth = 0.4f * u
                for (dx in listOf(-0.55f, 0f, 0.55f)) {
                    c.drawLine(cx + dx * r, cy + r * 0.45f, cx + dx * r - r * 0.18f, cy + r * 0.95f, stroke)
                }
            }
            "STORM" -> {
                cloud(cy - r * 0.4f, 0.9f, SKY)
                fill.color = Pal.AMBER
                path.reset()
                path.moveTo(cx + r * 0.12f, cy + r * 0.30f)
                path.lineTo(cx - r * 0.30f, cy + r * 0.78f)
                path.lineTo(cx + r * 0.02f, cy + r * 0.78f)
                path.lineTo(cx - r * 0.12f, cy + r * 1.18f)
                path.lineTo(cx + r * 0.38f, cy + r * 0.62f)
                path.lineTo(cx + r * 0.08f, cy + r * 0.62f)
                path.close()
                c.drawPath(path, fill)
            }
            "SNOW" -> {
                cloud(cy - r * 0.35f, 0.9f, Pal.TEXT)
                stroke.shader = null
                stroke.color = Pal.TEXT
                stroke.strokeWidth = 0.34f * u
                for (dx in listOf(-0.55f, 0f, 0.55f)) {
                    val fx = cx + dx * r
                    val fy = cy + r * 0.72f
                    val fr = r * 0.20f
                    for (a in listOf(0.0, 60.0, 120.0)) {
                        val ang = Math.toRadians(a)
                        c.drawLine(
                            fx - (cos(ang) * fr).toFloat(), fy - (sin(ang) * fr).toFloat(),
                            fx + (cos(ang) * fr).toFloat(), fy + (sin(ang) * fr).toFloat(), stroke,
                        )
                    }
                }
            }
            else -> cloud(cy, 1f, SKY) // CLOUDY and anything unknown
        }
    }

    /** A card that aged out in the renderer but still sits in state: never
     *  re-glance at it, never draw it again (a v3 renderer bug made the face
     *  glance at an invisible card every cooldown cycle). */
    private var agedOutCard: CompCard? = null

    /**
     * The ghost card (v4): ONE card in the side zone, Desk/Bedside grammar —
     * crown, lead headline, body lines or key–value rows, and the Soul Red
     * accent line along the bottom whose length is the card's remaining
     * reading-hold (the mockup's red line, made honest). Timed cards fade
     * in over 520 ms and out over 320 ms (the ghosts' cross-fade numbers)
     * and age out at their reading-hold (CarCards), not a fixed timeout.
     * With no card up, the zone shows the live conversation, or the resting
     * hint at rest.
     */
    private fun drawGhostCard(c: Canvas, b: RectF, now: Long) {
        var card = CompanionState.currentCard
        if (card != null && card === agedOutCard) card = null
        if (card != null && card !== lastSeenCard) {
            // NAV→NAV swaps are the live guidance surface updating in place
            // (distance counting down) — not a new card landing, so the face
            // doesn't re-glance at every update.
            val navUpdate = card.kind == CardKind.NAV && lastSeenCard?.kind == CardKind.NAV
            lastSeenCard = card
            agedOutCard = null
            if (!navUpdate) FaceEngine.react(FaceEngine.Reaction.CARD_GLANCE)
        }
        var alpha = 1f
        var holdFrac = 1f
        if (card != null && !card.sticky) {
            val age = now - card.at
            if (age > card.holdMs) {
                if (lastSeenCard === card) {
                    lastSeenCard = null
                    FaceEngine.react(FaceEngine.Reaction.SHRUG)
                }
                agedOutCard = card
                card = null
            } else {
                alpha = minOf(1f, age / 520f) * minOf(1f, (card.holdMs - age) / 320f)
                holdFrac = 1f - age.toFloat() / card.holdMs
            }
        }

        val listening = CompanionState.orbState == OrbState.LISTENING
        val user = CompanionState.lastUserLine
        val atlas = CompanionState.lastAtlasLine
        val showConversation = card == null && (user.isNotBlank() || atlas.isNotBlank() || listening)

        val border = when {
            card?.kind == CardKind.ALERT -> Pal.ALARM
            card?.kind == CardKind.WEATHER -> SKY
            card?.kind == CardKind.NAV -> SKY
            else -> GOLD
        }
        val layer = if (alpha < 1f) c.saveLayerAlpha(b, (255 * alpha).toInt().coerceIn(0, 255)) else -1
        fill.color = Color.argb(235, 10, 10, 12)
        c.drawRoundRect(b, 2.2f * u, 2.2f * u, fill)
        stroke.shader = null
        stroke.strokeWidth = 0.30f * u
        stroke.color = withAlpha(if (card == null && !showConversation) Pal.HAIRLINE else border, 200)
        c.drawRoundRect(b, 2.2f * u, 2.2f * u, stroke)

        val x = b.left + 4.5f * u
        val w = b.width() - 9f * u
        when {
            card != null -> {
                caps(c, card.category, x, b.top + 5.8f * u, w, border, 2.5f)
                text.typeface = bold
                text.textSize = 5.0f * u
                text.color = Pal.TEXT
                wrap(c, card.headline, x, b.top + 13.4f * u, w, 2, 6.0f * u)
                var ty = b.top + 27.5f * u
                if (card.rows.isNotEmpty()) {
                    for ((label, value) in card.rows.take(5)) {
                        text.typeface = medium
                        text.textSize = 3.3f * u
                        text.color = Pal.TEXT2
                        c.drawText(fit(label, w * 0.52f), x, ty, text)
                        text.typeface = bold
                        text.textSize = 3.7f * u
                        text.color = Pal.TEXT
                        text.textAlign = Paint.Align.RIGHT
                        c.drawText(fit(value, w * 0.55f), x + w, ty, text)
                        text.textAlign = Paint.Align.LEFT
                        ty += 6.4f * u
                    }
                }
                for (line in card.lines.take(3)) {
                    text.typeface = regular
                    text.textSize = 3.5f * u
                    text.color = Pal.TEXT2
                    c.drawText(fit(line, w), x, ty, text)
                    ty += 5.4f * u
                }
                if (card.sub.isNotBlank()) {
                    text.typeface = regular
                    text.textSize = 3.3f * u
                    text.color = Pal.TEXT2
                    wrap(c, card.sub, x, ty + 1.2f * u, w, 2, 4.8f * u)
                }
            }
            showConversation -> {
                caps(c, if (listening) "LISTENING" else "ATLAS", x, b.top + 5.8f * u, w, GOLD, 2.5f)
                var ty = b.top + 13.4f * u
                if (user.isNotBlank() || listening) {
                    text.typeface = medium
                    text.textSize = 3.8f * u
                    text.color = Pal.TEXT2
                    wrap(c, "Jon: ${user.ifBlank { "…" }}", x, ty, w, 2, 5.4f * u)
                    ty += 13.5f * u
                }
                if (atlas.isNotBlank()) {
                    text.typeface = medium
                    text.textSize = 3.8f * u
                    text.color = Pal.TEXT
                    wrap(c, "Atlas: $atlas", x, ty, w, 3, 5.4f * u)
                }
            }
            else -> {
                caps(c, "ATLAS", x, b.top + 5.8f * u, w, GOLD, 2.5f)
                text.typeface = bold
                text.textSize = 4.6f * u
                text.color = Pal.TEXT2
                wrap(c, "Say “Atlas”, or press the knob to talk.", x, b.top + 13.4f * u, w, 2, 5.8f * u)
                text.typeface = regular
                text.textSize = 3.3f * u
                text.color = Pal.SILVER
                wrap(c, "Gauges, tires, weather, home — just ask, and it comes up here.", x, b.top + 27.5f * u, w, 2, 4.8f * u)
            }
        }

        // The Soul Red accent: for a timed card it's the remaining hold,
        // draining; for anything else it rests at full width, quieter.
        fill.color = withAlpha(Pal.RED, if (card != null && !card.sticky) 235 else 110)
        val accentW = w * if (card != null && !card.sticky) holdFrac.coerceIn(0f, 1f) else 1f
        if (accentW > 0.5f) {
            r.set(x, b.bottom - 3.4f * u, x + accentW, b.bottom - 2.8f * u)
            c.drawRoundRect(r, 0.3f * u, 0.3f * u, fill)
        }
        if (layer >= 0) c.restoreToCount(layer)
    }

    /** (text, color) for the tires pill, shared by the Companion strip and GAUGES. */
    private fun tiresPillInfo(s: VehicleState): Pair<String, Int> {
        val now = System.currentTimeMillis()
        val paired = Wheel.entries.filter { Prefs.tireId(it) != null }
        if (paired.isEmpty()) return "TIRES —" to Pal.SILVER
        val fresh = paired.mapNotNull { w -> s.tires[w]?.takeIf { now - it.seenAt < 10 * 60_000 }?.let { w to it } }
        if (fresh.isEmpty()) return "TIRES WAITING" to Pal.SILVER
        val (w, low) = fresh.minBy { it.second.psi }
        val col = tireColor(low)
        return if (col != Pal.TEXT) {
            "TIRE ${w.short} LOW · ${low.psi.roundToInt()} PSI" to col
        } else {
            "TIRES OK · ${low.psi.roundToInt()} PSI" to Pal.TEXT
        }
    }

    private fun measureTiresPill(s: VehicleState): Float {
        val (label, _) = tiresPillInfo(s)
        text.typeface = medium
        text.textSize = 3.0f * u
        text.letterSpacing = 0.12f
        val w = text.measureText(label) + 5.5f * u
        text.letterSpacing = 0f
        return w
    }

    /** Dark pill with the tire summary; right edge at [right]. Returns its width. */
    private fun drawTiresPill(c: Canvas, right: Float, cy: Float, s: VehicleState): Float {
        val (label, col) = tiresPillInfo(s)
        val w = measureTiresPill(s)
        val h = 6.6f * u
        r.set(right - w, cy - h / 2, right, cy + h / 2)
        fill.color = Color.parseColor("#141518")
        c.drawRoundRect(r, h / 2, h / 2, fill)
        stroke.shader = null
        stroke.strokeWidth = 0.24f * u
        stroke.color = if (col == Pal.TEXT) Pal.HAIRLINE else col
        c.drawRoundRect(r, h / 2, h / 2, stroke)
        text.typeface = medium
        text.textSize = 3.0f * u
        text.letterSpacing = 0.12f
        text.color = col
        text.textAlign = Paint.Align.CENTER
        c.drawText(label, right - w / 2 + text.letterSpacing * text.textSize / 2, cy + text.textSize * 0.36f, text)
        text.textAlign = Paint.Align.LEFT
        text.letterSpacing = 0f
        return w
    }

    /** Round road-sign badge: white disc, Soul Red ring, black number. */
    /**
     * The speed limit as a little road sign (G-2): white rounded rect, LIMIT
     * caption, black numerals — reads as a sign, not a gauge. [x] is the left
     * edge; [baseY] is the baseline of the speed digits it sits beside.
     * Returns the chip's width so callers can advance past it.
     */
    private fun drawLimitChip(c: Canvas, x: Float, baseY: Float, limit: Int, scale: Float = 1f): Float {
        val w = 8.8f * u * scale
        val h = 10.6f * u * scale
        val top = baseY - h + 1.4f * u * scale
        r.set(x, top, x + w, top + h)
        fill.color = Color.WHITE
        c.drawRoundRect(r, 1.5f * u * scale, 1.5f * u * scale, fill)
        stroke.shader = null
        stroke.strokeWidth = 0.5f * u * scale
        stroke.color = Color.BLACK
        c.drawRoundRect(r, 1.5f * u * scale, 1.5f * u * scale, stroke)
        text.textAlign = Paint.Align.CENTER
        text.color = Color.BLACK
        text.typeface = bold
        text.textSize = 2.1f * u * scale
        text.letterSpacing = 0.18f
        c.drawText("LIMIT", x + w / 2f, top + 3.4f * u * scale, text)
        text.letterSpacing = 0f
        text.typeface = condensed
        text.textSize = 5.8f * u * scale
        c.drawText(limit.toString(), x + w / 2f, top + h - 1.5f * u * scale, text)
        text.textAlign = Paint.Align.LEFT
        return w
    }

    // ───────────────────────── GAUGES ─────────────────────────

    private class Gauge(
        val label: String, val value: Float?, val min: Float, val max: Float,
        val unit: String, val sub: String?, val format: (Float) -> String,
        /** Fraction of the sweep where a deep-red zone starts (RPM's top end), if any. */
        val redFrom: Float? = null,
        // warn stays last so call sites can use a trailing lambda
        val warn: (Float) -> Int?,
    )

    // Cached census-page lines (recomputed at most every 2 s — the readiness
    // summary parses stored JSON, too heavy for every frame).
    private var everythingLines: List<String> = emptyList()
    private var everythingLinesAt = 0L

    /**
     * The "Everything" page (F-2): a parked inspection view of every verified
     * extended stream the census promoted, plus the inspection verdict and
     * readiness summary. Nothing here is driving-critical — it's the car's
     * full chart, for reading while parked.
     */
    private fun drawEverything(c: Canvas, a: RectF, s: VehicleState) {
        val p = 5.5f * u
        val box = RectF(a.left + p, a.top + 1f * u, a.right - p, a.bottom - p)
        panel(c, box)
        val x = box.left + 4.5f * u
        var y = box.top + 6.5f * u

        caps(c, "FULL-SIGHT CENSUS", x, y, box.width() - 9f * u, GOLD, 3.0f)
        y += 5.5f * u
        text.typeface = bold
        text.textSize = 4.6f * u
        text.color = Pal.TEXT
        val verdict = FullSight.inspectionVerdict(
            s.obd.dtcs.count { !it.pending },
            s.obd.dtcs.count { it.pending },
        )
        c.drawText(
            fit("This CX-5 offers ${s.censusCount} data points · PA inspection today: ${verdict.uppercase()} (estimate)", box.width() - 9f * u),
            x, y, text,
        )
        y += 6.5f * u

        val now = System.currentTimeMillis()
        if (now - everythingLinesAt > 2_000) {
            everythingLinesAt = now
            val lines = mutableListOf<String>()
            FullSight.readinessSummary()?.let { (ready, total) ->
                lines += "Emissions monitors ready: $ready of $total"
            }
            FullSight.lastFreezeFrame()?.let { (code, summary) ->
                lines += "Last freeze frame: $code — $summary"
            }
            everythingLines = lines
        }
        text.typeface = regular
        text.textSize = 3.4f * u
        text.color = Pal.TEXT2
        for (line in everythingLines) {
            c.drawText(fit(line, box.width() - 9f * u), x, y, text)
            y += 5f * u
        }
        y += 2f * u

        // two-column label/value grid of the verified extended streams
        val entries = s.extended.entries.sortedBy { it.key }
        if (entries.isEmpty()) {
            text.color = Pal.SILVER
            c.drawText("No extended streams verified yet — the census runs on the next OBD connection.", x, y, text)
            return
        }
        val colW = (box.width() - 9f * u) / 2f
        val rowH = 6.4f * u
        entries.take(16).forEachIndexed { i, (label, value) ->
            val colX = x + (i % 2) * colW
            val rowY = y + (i / 2) * rowH
            if (rowY > box.bottom - 3f * u) return@forEachIndexed
            text.typeface = medium
            text.textSize = 3.1f * u
            text.color = Pal.TEXT2
            c.drawText(fit(label.uppercase(), colW * 0.58f), colX, rowY, text)
            text.typeface = bold
            text.textSize = 3.6f * u
            text.color = Pal.TEXT
            c.drawText(fit(value, colW * 0.4f), colX + colW * 0.6f, rowY, text)
        }
    }

    private fun drawGauges(c: Canvas, a: RectF, s: VehicleState) {
        val o = s.obd
        val gauges = listOf(
            // 2.5L Skyactiv-G: redline ≈ 6,500 rpm; the top ~15% of the sweep is the red zone
            Gauge("ENGINE SPEED", o.rpm?.toFloat(), 0f, 7000f, "RPM", null, { "%,d".format(it.roundToInt()) },
                redFrom = 0.85f) { if (it > 6200) Pal.ALARM else null },
            Gauge("COOLANT", o.coolantF, 100f, 260f, "°F", null, { it.roundToInt().toString() }) { if (it >= 230) Pal.ALARM else if (it >= 215) Pal.AMBER else null },
            Gauge("BATTERY", o.voltage, 10f, 16f, "VOLTS", null, { "%.1f".format(it) }) {
                if ((o.rpm ?: 0) > 600 && (it < 12.4f || it > 14.6f)) Pal.AMBER else null
            },
            Gauge("ENGINE LOAD", o.load?.toFloat(), 0f, 100f, "%", null, { it.roundToInt().toString() }) { null },
            Gauge("INTAKE AIR", o.intakeF, 0f, 160f, "°F", null, { it.roundToInt().toString() }) { if (it > 130) Pal.AMBER else null },
            Gauge("FUEL", o.fuelPct?.toFloat(), 0f, 100f, "%",
                o.fuelPct?.let { "≈ %.1f GAL".format(Prefs.tankGal * it / 100f) }, { it.roundToInt().toString() }) { if (it <= 8) Pal.ALARM else if (it <= 15) Pal.AMBER else null },
        )
        val p = 5.5f * u
        val box = RectF(a.left + p, a.top + 1f * u, a.right - p, a.bottom - p - 10.5f * u)
        panel(c, box)
        val cols = 3
        val rows = 2
        val cw = box.width() / cols
        val ch = box.height() / rows
        stroke.strokeWidth = 0.22f * u
        stroke.color = Pal.HAIRLINE
        for (i in 1 until cols) c.drawLine(box.left + cw * i, box.top + 3f * u, box.left + cw * i, box.bottom - 3f * u, stroke)
        c.drawLine(box.left + 3f * u, box.top + ch, box.right - 3f * u, box.top + ch, stroke)
        gauges.forEachIndexed { i, g ->
            val x = box.left + (i % cols) * cw
            val y = box.top + (i / cols) * ch
            // each cell breathes: a consistent inset on every gauge in the grid
            drawGauge(c, RectF(x + 1.6f * u, y + 0.8f * u, x + cw - 1.6f * u, y + ch - 0.8f * u), g, o.connected, o.status)
        }

        // bottom row: limit road-sign chip + speed on the left, tires pill right
        val rowCy = box.bottom + 5.8f * u
        var sx = a.left + p
        s.speedLimitMph?.let { lim ->
            sx += drawLimitChip(c, sx, rowCy + 2.4f * u, lim) + 2.2f * u
        }
        val spd = if (s.bestSpeed == null) "––" else shownSpeed.roundToInt().toString()
        text.typeface = condensed
        text.textSize = 6.8f * u
        text.color = Pal.TEXT
        c.drawText(spd, sx, rowCy + text.textSize * 0.34f, text)
        val spdW = text.measureText(spd)
        text.typeface = medium
        text.textSize = 2.8f * u
        text.letterSpacing = 0.25f
        text.color = Pal.TEXT2
        c.drawText("MPH", sx + spdW + 1.4f * u, rowCy + 2.2f * u, text)
        text.letterSpacing = 0f
        drawTiresPill(c, a.right - p, rowCy, s)
    }

    private fun drawGauge(c: Canvas, b: RectF, g: Gauge, live: Boolean, status: String) {
        val cx = b.centerX()
        val rad = min(b.width() * 0.36f, b.height() * 0.38f)
        val cy = b.top + b.height() * 0.615f
        // quiet label: smaller, greyer, centered over the arc — the number is the hero
        text.textAlign = Paint.Align.CENTER
        caps(c, g.label, cx, cy - rad - 4.6f * u, b.width() - 4f * u, Pal.SILVER, 2.6f)
        text.textAlign = Paint.Align.LEFT
        val gaugeStroke = 2.6f * u // one arc weight for track, red zone and value alike
        r.set(cx - rad, cy - rad, cx + rad, cy + rad)
        stroke.shader = null
        stroke.strokeWidth = gaugeStroke
        stroke.color = Pal.TRACK
        c.drawArc(r, 135f, 270f, false, stroke)
        // notched tick ring just outside the arc; notches inside a red zone run deep red
        stroke.strokeWidth = 0.55f * u
        for (i in 0..20) {
            val a = Math.toRadians(135.0 + 270.0 * i / 20)
            val r1 = rad + 2.1f * u
            val r2v = rad + (if (i % 5 == 0) 3.8f else 3.1f) * u
            stroke.color = if (g.redFrom != null && i / 20f >= g.redFrom) Pal.RED_DEEP else Pal.SILVER
            c.drawLine(cx + (r1 * cos(a)).toFloat(), cy + (r1 * sin(a)).toFloat(),
                cx + (r2v * cos(a)).toFloat(), cy + (r2v * sin(a)).toFloat(), stroke)
        }
        val v = g.value
        val warn = if (v != null) g.warn(v) else null
        if (live && v != null) {
            val frac = ((v - g.min) / (g.max - g.min)).coerceIn(0f, 1f)
            stroke.strokeWidth = gaugeStroke
            // the red zone sits under the value segments
            if (g.redFrom != null) {
                stroke.color = Pal.RED_DEEP
                c.drawArc(r, 135f + 270f * g.redFrom, 270f * (1f - g.redFrom), false, stroke)
            }
            // the value itself: bold butt-cut segments sweeping deep red → red → bright red
            val segs = 36
            val lit = (frac * segs).roundToInt()
            stroke.strokeCap = Paint.Cap.BUTT
            for (i in 0 until lit) {
                val f0 = i / segs.toFloat()
                stroke.color = when {
                    warn != null -> warn
                    g.redFrom != null && f0 >= g.redFrom -> Pal.ALARM
                    else -> arcColor(f0)
                }
                c.drawArc(r, 135f + 270f * f0 + 1.2f, 270f / segs - 2.4f, false, stroke)
            }
            stroke.strokeCap = Paint.Cap.ROUND
        }
        text.textAlign = Paint.Align.CENTER
        val valueTxt = if (live && v != null) g.format(v) else "—"
        text.typeface = condensed
        text.textSize = fitTextSize(valueTxt, rad * 1.66f, rad * 1.02f, rad * 0.5f)
        text.color = if (live && v != null) (warn ?: Pal.TEXT) else Pal.SILVER
        c.drawText(valueTxt, cx, cy + text.textSize * 0.34f, text)
        val unitTxt = if (live) g.unit else status.uppercase()
        text.typeface = medium
        text.textSize = 3.0f * u
        text.letterSpacing = 0.2f
        text.color = Pal.TEXT2
        c.drawText(fit(unitTxt, b.width() - 6f * u), cx, cy + rad * 0.68f, text)
        if (live && g.sub != null) {
            text.color = Pal.TEXT2
            c.drawText(g.sub, cx, cy + rad * 0.68f + 4.4f * u, text)
        }
        text.letterSpacing = 0f
        text.textAlign = Paint.Align.LEFT
    }

    /** Soul Red sweep for arcs: deep at the root, bright at the tip. */
    private fun arcColor(f: Float): Int {
        val from: Int; val to: Int; val t: Float
        if (f < 0.55f) { from = Pal.RED_DEEP; to = Pal.RED; t = f / 0.55f }
        else { from = Pal.RED; to = Pal.ALARM; t = (f - 0.55f) / 0.45f }
        return Color.rgb(
            (Color.red(from) + (Color.red(to) - Color.red(from)) * t).roundToInt(),
            (Color.green(from) + (Color.green(to) - Color.green(from)) * t).roundToInt(),
            (Color.blue(from) + (Color.blue(to) - Color.blue(from)) * t).roundToInt(),
        )
    }

    // ───────────────────────── TIRES ─────────────────────────

    private fun drawTires(c: Canvas, a: RectF, s: VehicleState) {
        val p = 4.5f * u
        val box = RectF(a.left + p, a.top + 1f * u, a.right - p, a.bottom - p)
        panel(c, box)
        // Top-down schematic (nose up) — positions are unambiguous here, which the old
        // side-photo layout never managed. The CX-5 photo lives on in the startup intro.
        val cx = box.centerX()
        val cy = box.centerY() - 1.5f * u

        // CX-5 silhouette, top-down, nose up
        val bodyH = box.height() - 17f * u
        val bodyW = bodyH * 0.45f
        val L = cx - bodyW / 2
        val R = cx + bodyW / 2
        val T = cy - bodyH / 2
        val B = cy + bodyH / 2
        path.reset()
        path.moveTo(cx, T)
        path.cubicTo(R - bodyW * 0.08f, T, R, T + bodyH * 0.04f, R, T + bodyH * 0.14f)
        path.lineTo(R, B - bodyH * 0.10f)
        path.cubicTo(R, B - bodyH * 0.02f, R - bodyW * 0.10f, B, cx, B)
        path.cubicTo(L + bodyW * 0.10f, B, L, B - bodyH * 0.02f, L, B - bodyH * 0.10f)
        path.lineTo(L, T + bodyH * 0.14f)
        path.cubicTo(L, T + bodyH * 0.04f, L + bodyW * 0.08f, T, cx, T)
        path.close()
        fill.shader = LinearGradient(L, 0f, R, 0f,
            intArrayOf(Color.parseColor("#101114"), Color.parseColor("#1B1C20"), Color.parseColor("#101114")), null, Shader.TileMode.CLAMP)
        c.drawPath(path, fill)
        fill.shader = null
        // Soul Red pinstripe around the body
        stroke.strokeWidth = 0.45f * u
        stroke.color = Pal.RED_DEEP
        c.drawPath(path, stroke)
        // hood creases (Kodo lines)
        stroke.strokeWidth = 0.3f * u
        stroke.color = Color.parseColor("#26282C")
        c.drawLine(cx - bodyW * 0.22f, T + bodyH * 0.05f, cx - bodyW * 0.26f, T + bodyH * 0.22f, stroke)
        c.drawLine(cx + bodyW * 0.22f, T + bodyH * 0.05f, cx + bodyW * 0.26f, T + bodyH * 0.22f, stroke)
        // glass — darker than the body
        fill.color = Color.parseColor("#060607")
        path.reset()
        path.moveTo(L + bodyW * 0.14f, T + bodyH * 0.30f)
        path.lineTo(R - bodyW * 0.14f, T + bodyH * 0.30f)
        path.lineTo(R - bodyW * 0.20f, T + bodyH * 0.24f)
        path.lineTo(L + bodyW * 0.20f, T + bodyH * 0.24f)
        path.close()
        c.drawPath(path, fill)
        r2.set(L + bodyW * 0.16f, T + bodyH * 0.34f, R - bodyW * 0.16f, B - bodyH * 0.24f)
        fill.color = Color.parseColor("#0B0B0D")
        c.drawRoundRect(r2, 2f * u, 2f * u, fill)
        r2.set(L + bodyW * 0.18f, B - bodyH * 0.18f, R - bodyW * 0.18f, B - bodyH * 0.10f)
        fill.color = Color.parseColor("#060607")
        c.drawRoundRect(r2, 1.4f * u, 1.4f * u, fill)
        // mirrors
        fill.color = Color.parseColor("#1B1C20")
        r2.set(L - 2.2f * u, T + bodyH * 0.27f, L + 0.4f * u, T + bodyH * 0.31f); c.drawRoundRect(r2, 1f * u, 1f * u, fill)
        r2.set(R - 0.4f * u, T + bodyH * 0.27f, R + 2.2f * u, T + bodyH * 0.31f); c.drawRoundRect(r2, 1f * u, 1f * u, fill)

        val now = System.currentTimeMillis()
        for (w in Wheel.entries) {
            val left = w == Wheel.FL || w == Wheel.RL
            val front = w == Wheel.FL || w == Wheel.FR
            val wx = if (left) L - 0.6f * u else R + 0.6f * u
            val wy = if (front) T + bodyH * 0.19f else B - bodyH * 0.19f
            val t = s.tires[w]
            val paired = Prefs.tireId(w) != null
            val stale = t == null || now - t.seenAt > 10 * 60_000
            val col = when {
                !paired -> Pal.SILVER
                stale -> Pal.SILVER
                else -> t?.let { tireColor(it) } ?: Pal.SILVER
            }
            // tire: dark rubber with a lighter edge; the edge goes semantic on a warning
            r2.set(wx - 1.9f * u, wy - 6.4f * u, wx + 1.9f * u, wy + 6.4f * u)
            val warning = paired && !stale && col != Pal.TEXT
            if (warning) {
                fill.color = withAlpha(col, 70)
                r.set(r2.left - 1.2f * u, r2.top - 1.2f * u, r2.right + 1.2f * u, r2.bottom + 1.2f * u)
                c.drawRoundRect(r, 2.4f * u, 2.4f * u, fill)
            }
            fill.color = Color.parseColor("#141518")
            c.drawRoundRect(r2, 1.6f * u, 1.6f * u, fill)
            stroke.strokeWidth = 0.4f * u
            stroke.color = if (warning) col else Color.parseColor("#3F4249")
            c.drawRoundRect(r2, 1.6f * u, 1.6f * u, stroke)

            // leader + reading: the callout chip sits in a fixed-width column, its
            // center offset a touch toward the car's middle (front chips above
            // their wheel, rear chips below), so the thin Soul Red leader can run
            // horizontally out of the chip and elbow once into the wheel — the
            // final-tires treatment.
            val gapX = 7f * u
            val lineEnd = if (left) wx - gapX else wx + gapX
            val align = if (left) Paint.Align.RIGHT else Paint.Align.LEFT
            val tx = if (left) lineEnd - 1.6f * u else lineEnd + 1.6f * u
            val maxW = if (left) tx - box.left - 4f * u else box.right - 4f * u - tx
            val chipCy = wy + if (front) -3f * u else 3f * u
            val chipW = 33f * u
            val chipEdge = if (left) tx + 2.5f * u else tx - 2.5f * u
            r.set(
                if (left) chipEdge - chipW else chipEdge,
                chipCy - 12.2f * u,
                if (left) chipEdge else chipEdge + chipW,
                chipCy + 12.2f * u,
            )
            val wheelEdgeX = if (left) wx - 2.6f * u else wx + 2.6f * u
            val elbowX = chipEdge + (wheelEdgeX - chipEdge) * 0.45f
            stroke.shader = null
            stroke.strokeWidth = 0.3f * u
            stroke.color = if (warning) col else Pal.RED_DEEP
            path.reset()
            path.moveTo(chipEdge, chipCy)
            path.lineTo(elbowX, chipCy)
            path.lineTo(wheelEdgeX, wy)
            c.drawPath(path, stroke)
            path.reset()
            fill.color = Pal.CELL
            c.drawRoundRect(r, 2f * u, 2f * u, fill)
            stroke.strokeWidth = 0.24f * u
            stroke.color = if (warning) col else Pal.HAIRLINE
            c.drawRoundRect(r, 2f * u, 2f * u, stroke)
            text.textAlign = align
            caps(c, w.label.uppercase(), tx, chipCy - 8.6f * u, maxW, Pal.TEXT2)
            val psi = when {
                !paired -> "—"
                stale -> "––"
                else -> t?.psi?.roundToInt()?.toString() ?: "––"
            }
            text.textAlign = align
            text.typeface = condensed
            text.textSize = 13.5f * u
            text.color = when { !paired -> Pal.SILVER; stale -> Pal.SILVER; else -> col }
            val psiW = text.measureText(psi)
            c.drawText(psi, tx, chipCy + 3.6f * u, text)
            text.typeface = medium
            text.textSize = 2.8f * u
            text.letterSpacing = 0.2f
            text.color = Pal.TEXT2
            text.textAlign = Paint.Align.LEFT
            val unitX = if (left) tx - psiW - text.measureText("PSI") - 1.2f * u else tx + psiW + 1.2f * u
            if (paired) c.drawText("PSI", unitX, chipCy + 3.6f * u, text)
            text.letterSpacing = 0f
            val detail = when {
                !paired -> "PAIR ON PHONE"
                t == null -> "WAITING"
                else -> buildList {
                    t.tempF?.let { add("${it.roundToInt()}°F") }
                    t.battery?.let { add("BATT $it%") }
                    val age = (now - t.seenAt) / 60_000
                    if (age >= 2) add("${age}M AGO")
                }.joinToString("  ·  ")
            }
            text.textAlign = align
            caps(c, detail, tx, chipCy + 9.4f * u, maxW, Pal.TEXT2, 2.6f)
            text.textAlign = Paint.Align.LEFT
        }

        // bottom strip: gold dot + Atlas' line on the tires (his last word if he has
        // spoken, else a summary generated from the readings)
        val lineY = box.bottom - 3.2f * u
        fill.color = GOLD
        c.drawCircle(box.left + 4.5f * u, lineY - 1.1f * u, 0.95f * u, fill)
        val atlasLine = CompanionState.lastAtlasLine.ifBlank { com.jondude1.cleardash.companion.Companion.tireLine(s) }
        text.typeface = regular
        text.textSize = 3.3f * u
        text.color = Pal.TEXT2
        c.drawText(fit("Atlas: “$atlasLine”", box.width() - 32f * u), box.left + 7.5f * u, lineY, text)
        text.textAlign = Paint.Align.RIGHT
        caps(c, "TARGET ${Prefs.targetPsi} PSI", box.right - 4f * u, lineY, 24f * u, Pal.SILVER, 2.6f)
        text.textAlign = Paint.Align.LEFT
    }

    private fun tireColor(t: TireReading): Int = when {
        t.alarm -> Pal.ALARM                                    // the cap itself is crying leak
        t.psi <= Prefs.tireLowPsi -> Pal.ALARM                  // at/below the low threshold
        t.psi < Prefs.targetPsi - 4 || t.psi > Prefs.tireHighPsi -> Pal.AMBER
        else -> Pal.TEXT
    }

    // ───────────────────────── helpers ─────────────────────────

    private fun panel(c: Canvas, b: RectF) {
        val rad = 3.4f * u
        fill.shader = LinearGradient(0f, b.top, 0f, b.bottom, Pal.PANEL_TOP, Pal.PANEL_BOTTOM, Shader.TileMode.CLAMP)
        c.drawRoundRect(b, rad, rad, fill)
        fill.shader = null
        stroke.shader = null
        stroke.strokeWidth = 0.22f * u
        stroke.color = Pal.HAIRLINE
        c.drawRoundRect(b, rad, rad, stroke)
        // top highlight, like light catching a bezel
        stroke.color = withAlpha(Color.WHITE, 18)
        c.drawLine(b.left + rad, b.top + 0.3f * u, b.right - rad, b.top + 0.3f * u, stroke)
    }

    private fun hairline(c: Canvas, x1: Float, y: Float, x2: Float) {
        stroke.shader = null
        stroke.strokeWidth = 0.22f * u
        stroke.color = Pal.HAIRLINE
        c.drawLine(x1, y, x2, y, stroke)
    }

    /** Small-caps label with wide tracking, the Mazda Connect way. Respects the current text alignment. */
    private fun caps(c: Canvas, s: String, x: Float, y: Float, maxW: Float, color: Int, sizeU: Float = 2.8f) {
        text.typeface = medium
        text.textSize = sizeU * u
        text.letterSpacing = 0.2f
        text.color = color
        c.drawText(fit(s, maxW), x, y, text)
        text.letterSpacing = 0f
    }

    private fun drawTinted(c: Canvas, b: Bitmap, box: RectF, inset: Float) {
        val i = box.width() * inset
        r2.set(box.left + i, box.top + i, box.right - i, box.bottom - i)
        val ar = b.width.toFloat() / max(1, b.height)
        if (ar > 1) { val h = r2.width() / ar; val d = (r2.height() - h) / 2; r2.top += d; r2.bottom -= d }
        else { val w = r2.height() * ar; val d = (r2.width() - w) / 2; r2.left += d; r2.right -= d }
        bmpPaint.colorFilter = PorterDuffColorFilter(Pal.TEXT, PorterDuff.Mode.SRC_IN)
        c.drawBitmap(b, null, r2, bmpPaint)
        bmpPaint.colorFilter = null
    }

    private fun drawCover(c: Canvas, b: Bitmap, box: RectF) {
        val bw = b.width.toFloat(); val bh = b.height.toFloat()
        val scale = max(box.width() / bw, box.height() / bh)
        val w = bw * scale; val h = bh * scale
        r2.set(box.centerX() - w / 2, box.centerY() - h / 2, box.centerX() + w / 2, box.centerY() + h / 2)
        bmpPaint.colorFilter = null
        c.drawBitmap(b, null, r2, bmpPaint)
    }

    private fun fmtTime(ms: Long): String {
        val t = (ms / 1000).coerceAtLeast(0)
        val h = t / 3600; val m = (t % 3600) / 60; val sec = t % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, sec) else "%d:%02d".format(m, sec)
    }

    private fun fit(s: String, maxW: Float): String {
        if (maxW <= 0f) return ""
        if (text.measureText(s) <= maxW) return s
        var end = s.length
        while (end > 1 && text.measureText(s, 0, end) + text.measureText("…") > maxW) end--
        return s.substring(0, end).trimEnd() + "…"
    }

    private fun wrap(c: Canvas, s: String, x: Float, y: Float, maxW: Float, maxLines: Int, lineH: Float) {
        val words = s.split(' ').filter { it.isNotEmpty() }
        var line = ""
        var n = 0
        var i = 0
        while (i < words.size && n < maxLines) {
            val trial = if (line.isEmpty()) words[i] else "$line ${words[i]}"
            if (text.measureText(trial) <= maxW || line.isEmpty()) {
                line = trial; i++
            } else {
                val last = n == maxLines - 1
                c.drawText(if (last) fit("$line ${words.drop(i).joinToString(" ")}", maxW) else line, x, y + n * lineH, text)
                n++; line = ""
                if (last) return
            }
        }
        if (line.isNotEmpty() && n < maxLines) c.drawText(fit(line, maxW), x, y + n * lineH, text)
    }

    private fun withAlpha(color: Int, a: Int) = (color and 0x00FFFFFF) or (a.coerceIn(0, 255) shl 24)

    /**
     * Sets the text paint to the largest size ≤ [start] (and ≥ [min]) at which [s] fits
     * [maxW], and returns that size. For big numerals, which must shrink to fit rather
     * than ellipsize.
     */
    private fun fitTextSize(s: String, maxW: Float, start: Float, min: Float): Float {
        var size = start
        text.textSize = size
        while (size > min && text.measureText(s) > maxW) {
            size = max(min, size * 0.92f)
            text.textSize = size
        }
        return size
    }

    companion object {
        const val INTRO_HOLD_MS = 2200
        const val INTRO_MS = 2800
    }
}
