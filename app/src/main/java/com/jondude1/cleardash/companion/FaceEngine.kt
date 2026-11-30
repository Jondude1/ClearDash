package com.jondude1.cleardash.companion

import kotlin.math.abs
import kotlin.math.sin
import kotlin.random.Random

/**
 * The car face's brain (spec H): a RoboEyes-style character whose expression is
 * carried ONLY by the two eye bars — height, width, rotation, spacing, gaze —
 * plus the whole-face tilt and lean. NO lid/brow shapes of any kind (Jon's
 * ruling, 2026-11-30). This is a faithful port of the reference prototype
 * (cleardash-mockups/face-prototype-v5.html): same poses, same spring constants,
 * same blink engine, same acting specials.
 *
 * The renderer calls [frame] once per drawn frame; Companion fires [react]
 * one-shots and sets the held flags. All state lives here so the renderer stays
 * a dumb pair of hands.
 */
object FaceEngine {

    enum class Reaction {
        CARD_GLANCE,   // eyes flick toward the card that just appeared (~800 ms)
        STARTLE,       // hard brake / pothole jolt: snap tall, recoil, shaky settle
        TURN_LEFT, TURN_RIGHT,
        CONFUSED,      // WALL-E head tilt, left… then right (once per exchange)
        DELIGHTED,     // rare and earned: rotation + bounce
        SHRUG,         // card timed out unanswered: one soft dip, once per drive
        NOD,           // acknowledging nod-blink when Jon answers
        ACCEL_LIFT,    // strong acceleration: brief eager lift
        CONTENT,       // after a debrief or a "thanks": soft warm settle
        GLANCE_DOWN,   // warning: glance toward the pill strip below
    }

    private data class Pose(
        val h: Float, val w: Float, val gx: Float, val gy: Float,
        val tilt: Float, val lean: Float, val rot: Float, val gap: Float,
        val col: FloatArray, val sac: Float,
    )

    private fun pose(
        h: Float, w: Float, gx: Float, gy: Float, tilt: Float, lean: Float,
        rot: Float, gap: Float, r: Int, g: Int, b: Int, sac: Float,
    ) = Pose(h, w, gx, gy, tilt, lean, rot, gap, floatArrayOf(r.toFloat(), g.toFloat(), b.toFloat()), sac)

    // Poses verbatim from face-prototype-v5.html (colors: idle blue, listening
    // gold, thinking violet, speaking white — the canonical car swap).
    private val POSES = mapOf(
        "idle" to pose(.84f, 1f, 0f, 0f, 0f, 1f, 0f, 50f, 121, 201, 242, 1f),
        "listening" to pose(1.0f, 1.05f, -.2f, 0f, -2.5f, 1.04f, 0f, 50f, 255, 215, 106, .3f),
        "thinking" to pose(.66f, 1.05f, .8f, -.6f, 4f, .99f, 0f, 50f, 183, 140, 255, .5f),
        "speaking" to pose(.92f, 1f, 0f, .04f, 0f, 1.01f, 0f, 50f, 238, 244, 255, .3f),
        "card" to pose(.86f, 1f, .85f, .5f, 5f, 1.05f, 0f, 50f, 168, 220, 255, .25f),
        "expectant" to pose(.97f, 1f, 0f, -.06f, -3f, 1.06f, 0f, 50f, 207, 232, 255, .18f),
        "startled" to pose(1.2f, 1.12f, 0f, -.22f, 0f, .93f, 0f, 60f, 255, 255, 255, .6f),
        "confused" to pose(.82f, 1f, .1f, 0f, 0f, 1f, 0f, 50f, 168, 220, 255, .5f),
        "delighted" to pose(.78f, 1f, 0f, -.05f, 0f, 1.05f, 13f, 50f, 255, 226, 150, .3f),
        "turn" to pose(.86f, 1f, -1f, 0f, -4f, 1.02f, 0f, 50f, 255, 215, 106, .3f),
        "alert" to pose(1.14f, 1.09f, 0f, 0f, 0f, 1.03f, -4f, 51f, 255, 81, 71, .1f),
        "tired" to pose(.34f, 1f, 0f, .28f, 3f, .97f, 0f, 50f, 95, 135, 168, .45f),
        // v3.2 additions in the same grammar:
        "offline" to pose(.7f, 1f, 0f, .18f, 2f, .98f, 0f, 50f, 94, 113, 134, .4f),
        "shrug" to pose(.6f, 1f, 0f, .26f, -2f, .98f, 0f, 50f, 121, 201, 242, .3f),
        "lift" to pose(1.0f, 1.04f, 0f, -.08f, 0f, 1.05f, 0f, 52f, 150, 214, 255, .35f),
        "content" to pose(.88f, 1f, 0f, .02f, 2f, 1.02f, 4f, 50f, 255, 214, 170, .3f),
        "glancedown" to pose(.8f, 1f, .1f, .8f, 2f, 1f, 0f, 50f, 255, 183, 92, .25f),
    )

    private class Spring(var x: Float) {
        var v: Float = 0f
        fun step(target: Float, dt: Float, k: Float, d: Float) {
            val f = (target - x) * k - v * d
            v += f * dt
            x += v * dt
        }
    }

    private val sH = Spring(.84f)
    private val sW = Spring(1f)
    private val sGx = Spring(0f)
    private val sGy = Spring(0f)
    private val sTilt = Spring(0f)
    private val sLean = Spring(1f)
    private val sRot = Spring(0f)
    private val sGap = Spring(50f)
    // The right eye runs its own, slightly softer springs — the ~15 ms trail
    // that keeps the pair out of lockstep (spec: near-unison reads as alive).
    private val sHR = Spring(.84f)
    private val sGxR = Spring(0f)
    private val sGyR = Spring(0f)

    private val col = floatArrayOf(121f, 201f, 242f)
    private var lastFrameAt = 0L
    private var poseName = "idle"
    private var poseSince = 0L
    private var dipUntil = 0L

    // saccades + asymmetry drift
    private var mx = 0f
    private var my = 0f
    private var nextSac = 0L
    private var asym = 0f
    private var nextAsym = 0L

    // blink engine
    private var blinkPhase = -1f
    private var blinkNext = 1600L
    private var blinkDepth = 1f
    private var blinkSpeed = 1f

    // speech texture
    private var emph = 0f
    private var nextEmph = 0L

    // reactions
    private var reaction: Reaction? = null
    private var reactionAt = 0L
    private val lastReactionAt = HashMap<Reaction, Long>()
    private var shrugUsedThisDrive = false
    private var nodUntil = 0L

    /** Held states, set by Companion / the renderer. */
    @Volatile var alertHeld: Boolean = false
    @Volatile var expectantHeld: Boolean = false
    @Volatile var tiredHeld: Boolean = false

    fun resetDrive() {
        lastReactionAt.clear()
        shrugUsedThisDrive = false
        reaction = null
        alertHeld = false
        expectantHeld = false
        tiredHeld = false
    }

    private fun cooldownMs(kind: Reaction): Long = when (kind) {
        Reaction.STARTLE -> 8_000L
        Reaction.SHRUG -> Long.MAX_VALUE / 2 // once per drive, handled by flag too
        else -> 20_000L
    }

    fun react(kind: Reaction) {
        val now = System.currentTimeMillis()
        if (kind == Reaction.SHRUG && shrugUsedThisDrive) return
        val last = lastReactionAt[kind] ?: 0L
        if (now - last < cooldownMs(kind)) return
        lastReactionAt[kind] = now
        if (kind == Reaction.SHRUG) shrugUsedThisDrive = true
        if (kind == Reaction.NOD) {
            // a nod is a blink + a tiny lean pulse, not a pose
            nodUntil = now + 450
            if (blinkPhase < 0) blinkPhase = 0f
            return
        }
        reaction = kind
        reactionAt = now
    }

    /** A spoken sentence just started: emphasis pulse + a boundary blink (spec H). */
    fun onSentenceBoundary() {
        emph = 1f
        if (blinkPhase < 0) {
            val now = System.currentTimeMillis()
            if (blinkNext > now + 200) blinkNext = now + 200
        }
    }

    private fun reactionPose(now: Long): Pair<String, Pose>? {
        val kind = reaction ?: return null
        val age = now - reactionAt
        val (name, dur) = when (kind) {
            Reaction.CARD_GLANCE -> "card" to 900L
            Reaction.STARTLE -> "startled" to 950L
            Reaction.TURN_LEFT -> "turn" to 1_100L
            Reaction.TURN_RIGHT -> "turn" to 1_100L
            Reaction.CONFUSED -> "confused" to 2_300L
            Reaction.DELIGHTED -> "delighted" to 1_600L
            Reaction.SHRUG -> "shrug" to 750L
            Reaction.ACCEL_LIFT -> "lift" to 850L
            Reaction.CONTENT -> "content" to 2_200L
            Reaction.GLANCE_DOWN -> "glancedown" to 850L
            Reaction.NOD -> return null
        }
        if (age > dur) {
            reaction = null
            return null
        }
        val p = POSES[name] ?: return null
        // TURN_RIGHT mirrors the prototype's left-committed pose.
        return if (kind == Reaction.TURN_RIGHT) {
            name to p.copy(gx = -p.gx, tilt = -p.tilt)
        } else name to p
    }

    private fun basePose(): Pair<String, Pose> {
        if (alertHeld) return "alert" to POSES.getValue("alert")
        val orb = CompanionState.orbState
        return when (orb) {
            OrbState.LISTENING -> "listening" to POSES.getValue("listening")
            OrbState.THINKING -> "thinking" to POSES.getValue("thinking")
            OrbState.SPEAKING -> "speaking" to POSES.getValue("speaking")
            OrbState.OFFLINE -> "offline" to POSES.getValue("offline")
            OrbState.IDLE -> when {
                expectantHeld -> "expectant" to POSES.getValue("expectant")
                tiredHeld -> "tired" to POSES.getValue("tired")
                else -> "idle" to POSES.getValue("idle")
            }
        }
    }

    /** Draw parameters in prototype space (640×300 stage): the renderer scales. */
    data class Frame(
        val colorR: Int, val colorG: Int, val colorB: Int, val alpha: Float,
        val eyeW: Float, val eyeHL: Float, val eyeHR: Float,
        val gap: Float, val oxL: Float, val oxR: Float, val oy: Float,
        val tiltDeg: Float, val lean: Float, val rotDeg: Float,
    )

    fun frame(now: Long): Frame {
        val dt = if (lastFrameAt == 0L) 0.016f
            else ((now - lastFrameAt) / 1000f).coerceIn(0.001f, 0.05f)
        lastFrameAt = now
        val t = now / 1000.0

        val (name, s) = reactionPose(now) ?: basePose()
        if (name != poseName) {
            poseName = name
            poseSince = now
            dipUntil = now + 130 // anticipation beat (Pixar grammar)
        }
        val age = now - poseSince

        if (now > nextSac) {
            nextSac = now + 240 + Random.nextLong(900)
            mx = (Random.nextFloat() * 2 - 1) * .16f * s.sac
            my = (Random.nextFloat() * 2 - 1) * .10f * s.sac
        }
        if (now > nextAsym) {
            nextAsym = now + 2000 + Random.nextLong(3000)
            asym = (Random.nextFloat() * 2 - 1) * .05f
        }

        var hT = s.h * (1f + sin(t * 1.4).toFloat() * .012f)
        var tiltT = s.tilt
        var leanT = s.lean
        var gxT = s.gx + mx
        var gyT = s.gy + my
        if (name == "speaking") {
            hT *= 1f + sin(t * 7.3).toFloat() * .012f + sin(t * 2.1).toFloat() * .014f
            tiltT += sin(t * 1.1).toFloat() * 1.3f
            if (now > nextEmph) {
                nextEmph = now + 1100 + Random.nextLong(1500)
                emph = 1f
                if (Random.nextFloat() < .6f && blinkPhase < 0) blinkPhase = 0f
            }
        }
        emph = maxOf(0f, emph - dt * 5)
        hT *= 1f + emph * .05f
        if (name == "listening") hT *= 1f + maxOf(0f, sin(t * 2.6).toFloat()) * .012f
        if (name == "confused" && age < 2200) {
            tiltT = (sin(age / 2200.0 * Math.PI * 2.2) * 7 * (1 - age / 2600.0)).toFloat()
        }
        if (name == "startled" && age < 650) {
            gxT += (Random.nextFloat() * 2 - 1) * .14f * (1 - age / 650f)
            gyT += (Random.nextFloat() * 2 - 1) * .08f * (1 - age / 650f)
        }
        if (name == "delighted" && age < 1500) {
            leanT *= 1f + abs(sin(age / 1500.0 * Math.PI * 2)).toFloat() * .035f
        }
        if (name == "tired") {
            val cyc = (age % 3400) / 3400f
            if (cyc > .55f && cyc < .8f) hT = s.h * 1.7f * (1f - abs(cyc - .675f) / .125f * .4f)
        }
        if (now < nodUntil) leanT *= 1.02f
        if (now < dipUntil) {
            hT *= .93f
            leanT *= .99f
        }

        // blink engine: variable depth/speed, state-aware rates, double blinks
        if (blinkPhase < 0 && now > blinkNext) {
            blinkPhase = 0f
            blinkDepth = .8f + Random.nextFloat() * .2f
            blinkSpeed = when (name) {
                "tired" -> .55f
                "alert" -> 1.6f
                "offline" -> .7f
                else -> 1f
            }
        }
        var bl = 1f
        if (blinkPhase >= 0) {
            blinkPhase += dt * 7 * blinkSpeed
            val p = blinkPhase
            bl = when {
                p < .35f -> 1f - (p / .35f) * blinkDepth
                p < 1f -> 1f - (1f - (p - .35f) / .65f) * blinkDepth
                else -> 1f
            }
            if (p >= 1f) {
                blinkPhase = -1f
                val base = when (name) {
                    "tired" -> 2600L
                    "alert" -> 4200L
                    "expectant" -> 3400L
                    "offline" -> 2600L
                    else -> 1500L
                }
                blinkNext = now + base + Random.nextLong(2200)
                if (Random.nextFloat() < .14f) blinkNext = now + 260 // double blink
            }
        }

        sH.step(hT * bl, dt, 90f, 13f)
        sW.step(s.w, dt, 90f, 13f)
        sGx.step(gxT, dt, 120f, 14f)
        sGy.step(gyT, dt, 120f, 14f)
        sTilt.step(tiltT, dt, 70f, 11f)
        sLean.step(leanT, dt, 80f, 12f)
        sRot.step(s.rot, dt, 90f, 13f)
        sGap.step(s.gap, dt, 90f, 13f)
        sHR.step(hT * bl, dt, 76f, 13f)
        sGxR.step(gxT, dt, 100f, 14f)
        sGyR.step(gyT, dt, 100f, 14f)

        for (i in 0..2) col[i] += (s.col[i] - col[i]) * .07f
        val shimmer = .94f + sin(t * 13.7).toFloat() * .02f + sin(t * 3.1).toFloat() * .02f

        return Frame(
            colorR = col[0].toInt().coerceIn(0, 255),
            colorG = col[1].toInt().coerceIn(0, 255),
            colorB = col[2].toInt().coerceIn(0, 255),
            alpha = shimmer,
            eyeW = 64f * sW.x,
            eyeHL = maxOf(4f, 118f * sH.x * (1f - asym)),
            eyeHR = maxOf(4f, 118f * sHR.x * (1f + asym)),
            gap = sGap.x,
            oxL = sGx.x * 26f - mx * 6f,
            oxR = sGxR.x * 26f + mx * 6f,
            oy = sGy.x * 18f + if (sGy.x > 0) sGy.x * 6f else 0f,
            tiltDeg = sTilt.x,
            lean = sLean.x,
            rotDeg = sRot.x,
        )
    }
}
