package com.jondude1.cleardash.companion

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.sin
import kotlin.random.Random

/**
 * The car face's brain (spec H): a RoboEyes-style character whose expression is
 * carried by the two eye bars — height, width, rotation, spacing, gaze — plus
 * the whole-face tilt and lean, and the RoboEyes DEFAULT eyelid overlays
 * (flat background-colored rects; Jon approved the library defaults,
 * 2026-11-30 — his earlier rejection was a different custom brow treatment,
 * and brows remain banned). Poses come from the reference prototype
 * (cleardash-mockups/face-prototype-v5.html); movement follows the FluxGarage
 * RoboEyes DEFAULTS (Jon's ruling, 2026-11-30): autoblink every 1–5 s, idle
 * gaze wandering to a new random target every 1–4 s, curiosity (the outer eye
 * grows when looking sideways), confused = rapid side-to-side shake, laugh =
 * rapid vertical bounce, and snappy near-critically-damped target chases
 * instead of long spring overshoots (numeric behavior only; no library code).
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
        CONFUSED,      // rapid side-to-side shake (RoboEyes anim_confused)
        DELIGHTED,     // rare and earned: rotation + laugh bounce (anim_laugh)
        SHRUG,         // card timed out unanswered: one soft dip, once per drive
        NOD,           // acknowledging nod-blink when Jon answers
        ACCEL_LIFT,    // strong acceleration: brief eager lift
        CONTENT,       // after a debrief or a "thanks": soft warm settle
        GLANCE_DOWN,   // warning: glance down toward the cluster below
        // ── v4: the immersive face + quirks layer ──
        GLANCE_SPEED,  // rapid Δspeed / limit crossing: glance down-left at the speed cluster
        GLANCE_UP,     // weather render updated: glance up at the above-eyes zone
        CURIOUS,       // a silent data read completed (OBD at start): brief curious look
        ALERT_FLASH,   // tire event: one wide-alert beat (held alert is separate)
        WINCE,         // rough-road hit: quick squint flinch, smaller than a startle
        STRETCH,       // drive start: one eye-widen stretch, once per drive
        SHIVER,        // cold engine at start: tiny high-frequency shiver
        REFUEL_BOUNCE, // fuel jumped while parked: small happy bounce
        PRIDE,         // smooth-drive debrief: content + a little lift
        SIGH,          // idle micro-behavior: a slow eye "sigh" (engine-scheduled)
    }

    /** Live weather as a face mood (Desk Ghost pattern: sunny content,
     *  rain droop, storm wide). Set by Companion from the stage weather. */
    enum class WeatherMood { NONE, SUNNY, CLOUDY, RAIN, STORM, SNOW }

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
    // gold, thinking violet, speaking white — the canonical car swap), except
    // gap: rescaled ×0.82 (baseline 50→41) so the drawn inner-edge spacing
    // matches the RoboEyes default ≈0.28 × eye width for the square eyes.
    private val POSES = mapOf(
        "idle" to pose(.84f, 1f, 0f, 0f, 0f, 1f, 0f, 41f, 121, 201, 242, 1f),
        "listening" to pose(1.0f, 1.05f, -.2f, 0f, -2.5f, 1.04f, 0f, 41f, 255, 215, 106, .3f),
        "thinking" to pose(.66f, 1.05f, .8f, -.6f, 4f, .99f, 0f, 41f, 183, 140, 255, .5f),
        "speaking" to pose(.92f, 1f, 0f, .04f, 0f, 1.01f, 0f, 41f, 238, 244, 255, .3f),
        "card" to pose(.86f, 1f, .85f, .5f, 5f, 1.05f, 0f, 41f, 168, 220, 255, .25f),
        "expectant" to pose(.97f, 1f, 0f, -.06f, -3f, 1.06f, 0f, 41f, 207, 232, 255, .18f),
        "startled" to pose(1.2f, 1.12f, 0f, -.22f, 0f, .93f, 0f, 49f, 255, 255, 255, .6f),
        "confused" to pose(.82f, 1f, .1f, 0f, 0f, 1f, 0f, 41f, 168, 220, 255, .5f),
        "delighted" to pose(.78f, 1f, 0f, -.05f, 0f, 1.05f, 13f, 41f, 255, 226, 150, .3f),
        "turn" to pose(.86f, 1f, -1f, 0f, -4f, 1.02f, 0f, 41f, 255, 215, 106, .3f),
        "alert" to pose(1.14f, 1.09f, 0f, 0f, 0f, 1.03f, -4f, 42f, 255, 81, 71, .1f),
        "tired" to pose(.34f, 1f, 0f, .28f, 3f, .97f, 0f, 41f, 95, 135, 168, .45f),
        // v3.2 additions in the same grammar:
        "offline" to pose(.7f, 1f, 0f, .18f, 2f, .98f, 0f, 41f, 94, 113, 134, .4f),
        "shrug" to pose(.6f, 1f, 0f, .26f, -2f, .98f, 0f, 41f, 121, 201, 242, .3f),
        "lift" to pose(1.0f, 1.04f, 0f, -.08f, 0f, 1.05f, 0f, 43f, 150, 214, 255, .35f),
        "content" to pose(.88f, 1f, 0f, .02f, 2f, 1.02f, 4f, 41f, 255, 214, 170, .3f),
        "glancedown" to pose(.8f, 1f, .1f, .8f, 2f, 1f, 0f, 41f, 255, 183, 92, .25f),
        // v4 immersive + quirks poses, same grammar:
        "glancespeed" to pose(.84f, 1f, -.85f, .75f, -3f, 1f, 0f, 41f, 168, 220, 255, .25f),
        "glanceup" to pose(.9f, 1f, 0f, -.85f, 0f, 1.01f, 0f, 41f, 168, 220, 255, .25f),
        "curious" to pose(.92f, 1f, .55f, -.15f, 4f, 1.03f, 0f, 41f, 168, 220, 255, .3f),
        "wince" to pose(.5f, 1.07f, 0f, .1f, 0f, .98f, 0f, 41f, 200, 225, 255, .15f),
        "stretch" to pose(1.14f, 1.08f, 0f, -.1f, 0f, 1.03f, 0f, 45f, 150, 214, 255, .2f),
        "bounce" to pose(.95f, 1f, 0f, -.04f, 0f, 1.05f, 0f, 41f, 255, 226, 150, .3f),
        "pride" to pose(.9f, 1f, 0f, 0f, 2f, 1.05f, 6f, 41f, 255, 214, 170, .25f),
        "sigh" to pose(.6f, 1f, 0f, .3f, 1f, .99f, 0f, 41f, 110, 185, 225, .2f),
    )

    private class Spring(var x: Float) {
        var v: Float = 0f
        fun step(target: Float, dt: Float, k: Float, d: Float) {
            val f = (target - x) * k - v * d
            v += f * dt
            x += v * dt
            // Belt-and-braces: a non-finite state snaps to the target instead
            // of poisoning every future frame (NaN is absorbing).
            if (!x.isFinite() || !v.isFinite()) {
                x = target
                v = 0f
            }
        }

        fun snap(to: Float) {
            x = to
            v = 0f
        }
    }

    private val sH = Spring(.84f)
    private val sW = Spring(1f)
    private val sGx = Spring(0f)
    private val sGy = Spring(0f)
    private val sTilt = Spring(0f)
    private val sLean = Spring(1f)
    private val sRot = Spring(0f)
    private val sGap = Spring(41f)
    // Eyelid overlays (RoboEyes default lids, approved by Jon 2026-11-30):
    // fractions of eye height, eased like every other eye parameter.
    private val sLidTopL = Spring(0f)
    private val sLidTopR = Spring(0f)
    private val sLidBotL = Spring(0f)
    private val sLidBotR = Spring(0f)

    private val col = floatArrayOf(121f, 201f, 242f)
    private var lastFrameAt = 0L
    private var poseName = "idle"
    private var poseSince = 0L

    // idle gaze wander (RoboEyes default): a new random gaze target every
    // 1 s + random(0–3 s), chased by the gaze springs; poses and reactions
    // own the gaze in every other state.
    private var wanderGx = 0f
    private var wanderGy = 0f
    private var nextWanderAt = 0L

    // autoblink (RoboEyes default cadence): next blink 1 s + random(0–4 s)
    private var blinkPhase = -1f
    private var blinkNext = 1600L
    private var blinkDepth = 1f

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

    // ── v4 held data inputs, refreshed by Companion's slow tick ──
    @Volatile var weatherMood: WeatherMood = WeatherMood.NONE
    /** Cold engine (coolant still low): groggy — the tired grammar, shallower. */
    @Volatile var groggyHeld: Boolean = false
    /** Fuel at/below the low line: a slight droop rides the idle pose. */
    @Volatile var lowFuelHeld: Boolean = false
    /** Steady cruise: a whisper of content (bottom lids) on idle. */
    @Volatile var cruiseContentHeld: Boolean = false
    /** Sustained high speed: a soft squint on idle. */
    @Volatile var highSpeedHeld: Boolean = false
    /** Nav maneuver very near: −1 gaze left, +1 gaze right, 0 none (focused). */
    @Volatile var navFocusDir: Int = 0

    // Body-feel (v4): the face leans with the car. pitch + = accelerating
    // (lean in, gaze lifts a touch), − = braking (dip); roll = cornering sway.
    // Companion sets the targets; the engine smooths toward them per frame.
    @Volatile private var feelPitchT = 0f
    @Volatile private var feelRollT = 0f
    private var feelPitch = 0f
    private var feelRoll = 0f

    fun setBodyFeel(pitch: Float, roll: Float) {
        feelPitchT = pitch.coerceIn(-1f, 1f)
        feelRollT = roll.coerceIn(-1f, 1f)
    }

    private var stretchUsedThisDrive = false
    private var nextSighAt = 0L
    private var doubleBlinkArmed = false

    fun resetDrive() {
        lastReactionAt.clear()
        shrugUsedThisDrive = false
        stretchUsedThisDrive = false
        reaction = null
        alertHeld = false
        expectantHeld = false
        tiredHeld = false
        weatherMood = WeatherMood.NONE
        groggyHeld = false
        lowFuelHeld = false
        cruiseContentHeld = false
        highSpeedHeld = false
        navFocusDir = 0
        feelPitchT = 0f
        feelRollT = 0f
        feelPitch = 0f
        feelRoll = 0f
        nextSighAt = 0L
        doubleBlinkArmed = false
        resetState()
    }

    /**
     * Hard-reset every piece of animated state to the calm idle pose, so the
     * first visible frame of a drive (or the frame after a corruption) is
     * already the resting face — zero startup transient.
     */
    private fun resetState() {
        sH.snap(.84f)
        sW.snap(1f)
        sGx.snap(0f)
        sGy.snap(0f)
        sTilt.snap(0f)
        sLean.snap(1f)
        sRot.snap(0f)
        sGap.snap(41f)
        sLidTopL.snap(0f)
        sLidTopR.snap(0f)
        sLidBotL.snap(0f)
        sLidBotR.snap(0f)
        col[0] = 121f
        col[1] = 201f
        col[2] = 242f
        poseName = "idle"
        poseSince = System.currentTimeMillis()
        wanderGx = 0f
        wanderGy = 0f
        nextWanderAt = 0L
        blinkPhase = -1f
        blinkNext = System.currentTimeMillis() + 1600
        emph = 0f
        reaction = null
        nodUntil = 0L
    }

    /**
     * Self-healing watchdog check: true when any animated value is NaN/Inf or
     * wildly outside anything a pose could produce. Such a state can never
     * recover by itself (a NaN spring stays NaN forever), so [frame] answers
     * it with [resetState] on the spot.
     */
    private fun stateCorrupt(): Boolean {
        fun bad(s: Spring) =
            !s.x.isFinite() || !s.v.isFinite() || abs(s.x) > 1000f || abs(s.v) > 100_000f
        return bad(sH) || bad(sW) || bad(sGx) || bad(sGy) || bad(sTilt) ||
            bad(sLean) || bad(sRot) || bad(sGap) || bad(sLidTopL) ||
            bad(sLidTopR) || bad(sLidBotL) || bad(sLidBotR) ||
            col.any { !it.isFinite() }
    }

    private fun cooldownMs(kind: Reaction): Long = when (kind) {
        Reaction.STARTLE -> 8_000L
        Reaction.SHRUG -> Long.MAX_VALUE / 2 // once per drive, handled by flag too
        Reaction.STRETCH -> Long.MAX_VALUE / 2 // once per drive, handled by flag too
        Reaction.GLANCE_SPEED -> 6_000L
        Reaction.WINCE -> 6_000L
        Reaction.ALERT_FLASH -> 8_000L
        Reaction.GLANCE_UP -> 10_000L
        Reaction.SHIVER -> 60_000L
        Reaction.PRIDE -> 60_000L
        else -> 20_000L
    }

    fun react(kind: Reaction) {
        val now = System.currentTimeMillis()
        if (kind == Reaction.SHRUG && shrugUsedThisDrive) return
        if (kind == Reaction.STRETCH && stretchUsedThisDrive) return
        val last = lastReactionAt[kind] ?: 0L
        if (now - last < cooldownMs(kind)) return
        lastReactionAt[kind] = now
        if (kind == Reaction.SHRUG) shrugUsedThisDrive = true
        if (kind == Reaction.STRETCH) stretchUsedThisDrive = true
        if (kind == Reaction.NOD) {
            // a nod is a blink + a tiny lean pulse, not a pose
            nodUntil = now + 450
            if (blinkPhase < 0) blinkPhase = 0f
            return
        }
        reaction = kind
        reactionAt = now
    }

    /** A spoken sentence just started: emphasis pulse. (Blinks run on the
     *  RoboEyes autoblink cadence only — no boundary forcing.) */
    fun onSentenceBoundary() {
        emph = 1f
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
            Reaction.GLANCE_SPEED -> "glancespeed" to 850L
            Reaction.GLANCE_UP -> "glanceup" to 900L
            Reaction.CURIOUS -> "curious" to 950L
            Reaction.ALERT_FLASH -> "alert" to 900L
            Reaction.WINCE -> "wince" to 550L
            Reaction.STRETCH -> "stretch" to 1_400L
            Reaction.SHIVER -> "idle" to 900L // geometry stays idle; frame() adds the shiver
            Reaction.REFUEL_BOUNCE -> "bounce" to 1_300L
            Reaction.PRIDE -> "pride" to 2_400L
            Reaction.SIGH -> "sigh" to 1_100L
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
                // v4: a maneuver is very near — the gaze commits to its side
                // (the "turn" pose, mirrored for right) and stays focused.
                navFocusDir < 0 -> "turn" to POSES.getValue("turn")
                navFocusDir > 0 -> "turn" to POSES.getValue("turn").let {
                    it.copy(gx = -it.gx, tilt = -it.tilt)
                }
                else -> "idle" to POSES.getValue("idle")
            }
        }
    }

    /** Draw parameters in prototype space (640×300 stage): the renderer scales.
     *  Lid fields are fractions of the drawn eye height covered by the
     *  RoboEyes-style eyelid overlay (0 = no lid showing). */
    data class Frame(
        val colorR: Int, val colorG: Int, val colorB: Int, val alpha: Float,
        val eyeW: Float, val eyeHL: Float, val eyeHR: Float,
        val gap: Float, val oxL: Float, val oxR: Float, val oy: Float,
        val tiltDeg: Float, val lean: Float, val rotDeg: Float,
        val lidTopL: Float, val lidTopR: Float, val lidBotL: Float, val lidBotR: Float,
    )

    fun frame(now: Long): Frame {
        val dt = if (lastFrameAt == 0L) 0.016f
            else ((now - lastFrameAt) / 1000f).coerceIn(0f, 0.05f)
        lastFrameAt = now
        val t = now / 1000.0

        // Self-healing watchdog: if any animated value has gone non-finite or
        // absurd (an integration accident can do that — see below), snap back
        // to the calm idle face THIS frame. A corrupted state left alone
        // stays corrupted for the whole session.
        if (stateCorrupt()) resetState()

        // The springs are integrated in substeps of at most 1/240 s. This is
        // load-bearing, not decorative: semi-implicit Euler on the stiffest
        // springs (gaze k=420/d=40) goes numerically unstable — oscillating
        // with exponentially growing amplitude, through ±Inf to NaN — at
        // step sizes above ~41 ms, and the car render loop runs at a 40 ms
        // post delay PLUS draw time, i.e. routinely 42–55 ms frames. The old
        // single-step integration at a 50 ms dt clamp sat squarely in that
        // divergent band: at startup in the car the gaze/height springs blew
        // up within seconds and, NaN being absorbing, the face never
        // recovered. Substepping keeps the identical spring feel with a wide
        // stability margin at any frame rate.
        val subSteps = maxOf(1, ceil(dt / (1f / 240f)).toInt())
        val h = dt / subSteps

        val (name, s) = reactionPose(now) ?: basePose()
        if (name != poseName) {
            poseName = name
            poseSince = now
        }
        val age = now - poseSince

        var hT = s.h * (1f + sin(t * 1.4).toFloat() * .012f)
        var wT = s.w
        var tiltT = s.tilt
        var leanT = s.lean
        var gxT = s.gx
        var gyT = s.gy
        if (name == "idle") {
            // RoboEyes default idle: wander the full face area, re-aiming
            // every 1 s + random(0–3 s). Any pose or reaction overrides this.
            if (now >= nextWanderAt) {
                nextWanderAt = now + 1000 + Random.nextLong(3000)
                wanderGx = (Random.nextFloat() * 2 - 1) * 1.0f
                wanderGy = (Random.nextFloat() * 2 - 1) * 0.8f
            }
            gxT = wanderGx
            gyT = wanderGy

            // ── v4: the idle face is fed by live data (subtle, always) ──
            // Weather mood (Desk Ghost grammar): rain droops, storm widens.
            when (weatherMood) {
                WeatherMood.RAIN -> { hT *= .84f; gyT += .22f }
                WeatherMood.STORM -> { hT *= 1.08f; wT *= 1.07f }
                else -> {}
            }
            // Cold engine: groggy — the tired struggle cycle at half depth.
            if (groggyHeld) {
                hT *= .74f
                val cyc = (now % 3400) / 3400f
                if (cyc > .55f && cyc < .8f) hT *= 1f + (1f - abs(cyc - .675f) / .125f) * .18f
                gyT += .16f
            }
            if (lowFuelHeld) { hT *= .88f; gyT += .10f } // low-fuel droop
            if (highSpeedHeld) hT *= .93f // soft squint at sustained speed

            // Idle micro-behavior: a rare, slow eye "sigh" (quirks layer) —
            // self-scheduled, ~45–95 s apart, idle only.
            if (reaction == null && now >= nextSighAt) {
                if (nextSighAt == 0L) {
                    nextSighAt = now + 30_000 + Random.nextLong(40_000)
                } else {
                    nextSighAt = now + 45_000 + Random.nextLong(50_000)
                    reaction = Reaction.SIGH
                    reactionAt = now
                    return frame(now) // re-enter so the sigh pose applies this frame
                }
            }
        }
        // Body-feel: smoothed lean/sway from the car's own motion, applied
        // under every pose (scaled down so reactions still read clearly).
        feelPitch += (feelPitchT - feelPitch) * minOf(1f, dt * 3f)
        feelRoll += (feelRollT - feelRoll) * minOf(1f, dt * 3f)
        leanT *= 1f + feelPitch * .035f
        gyT += feelPitch * .05f
        tiltT += feelRoll * 2.2f
        // Cold-start shiver: a tiny high-frequency tremor over the idle pose.
        val reactionAge = if (reaction != null) now - reactionAt else Long.MAX_VALUE
        if (name == "idle" && reaction == Reaction.SHIVER && reactionAge < 900) {
            val decay = 1f - reactionAge / 900f
            gxT += sin(t * 150.0).toFloat() * .045f * decay
            gyT += sin(t * 171.0).toFloat() * .03f * decay
        }
        if (name == "bounce" && age < 1200) {
            // refuel bounce: two small hops, gentler than the laugh
            gyT -= abs(sin(age / 1200.0 * Math.PI * 4)).toFloat() * 0.18f
        }
        if (name == "speaking") {
            hT *= 1f + sin(t * 7.3).toFloat() * .012f + sin(t * 2.1).toFloat() * .014f
            tiltT += sin(t * 1.1).toFloat() * 1.3f
            if (now > nextEmph) {
                nextEmph = now + 1100 + Random.nextLong(1500)
                emph = 1f
            }
        }
        emph = maxOf(0f, emph - dt * 5)
        hT *= 1f + emph * .05f
        if (name == "listening") hT *= 1f + maxOf(0f, sin(t * 2.6).toFloat()) * .012f
        if (name == "confused" && age < 2300) {
            // RoboEyes anim_confused: rapid side-to-side sweep, slight decay
            gxT = (sin(age / 2300.0 * Math.PI * 6) * 0.85 * (1 - age / 2600.0)).toFloat()
        }
        if (name == "startled" && age < 650) {
            gxT += (Random.nextFloat() * 2 - 1) * .14f * (1 - age / 650f)
            gyT += (Random.nextFloat() * 2 - 1) * .08f * (1 - age / 650f)
        }
        if (name == "delighted" && age < 1500) {
            // RoboEyes anim_laugh: rapid small vertical bounce (two hops)
            gyT -= abs(sin(age / 1500.0 * Math.PI * 4)).toFloat() * 0.30f
        }
        if (name == "tired") {
            val cyc = (age % 3400) / 3400f
            if (cyc > .55f && cyc < .8f) hT = s.h * 1.7f * (1f - abs(cyc - .675f) / .125f * .4f)
        }
        if (now < nodUntil) leanT *= 1.02f

        // autoblink (RoboEyes default cadence): full-collapse blink; the next
        // one is scheduled 1 s + random(0–4 s) out. No per-state rates, no
        // double blinks, no per-eye trail — default means default.
        if (blinkPhase < 0 && now > blinkNext) {
            blinkPhase = 0f
            blinkDepth = .8f + Random.nextFloat() * .2f
            // Quirks layer (Jon, 2026-12-02 — supersedes the strict-default
            // blink): in idle, ~1 blink in 9 is a double blink. Rare, small.
            if (name == "idle" && Random.nextFloat() < 0.11f) doubleBlinkArmed = true
        }
        var bl = 1f
        if (blinkPhase >= 0) {
            blinkPhase += dt * 7
            val p = blinkPhase
            bl = when {
                p < .35f -> 1f - (p / .35f) * blinkDepth
                p < 1f -> 1f - (1f - (p - .35f) / .65f) * blinkDepth
                else -> 1f
            }
            if (p >= 1f) {
                blinkPhase = -1f
                blinkNext = if (doubleBlinkArmed) {
                    doubleBlinkArmed = false
                    now + 260 // the second half of a double blink
                } else {
                    now + 1000 + Random.nextLong(4000)
                }
            }
        }

        // RoboEyes default eyelids, mapped to our poses (fractions of the
        // drawn eye height): tired = top lids lowered; the happy family
        // (content/delighted) = bottom lids raised; listening = a whisper of
        // bottom lid (attentive, distinct from happy); thinking = uneven top
        // lids, the deeper one on the side the gaze favors — it swaps when
        // the gaze flips; speaking = a calm breath of bottom lid pulsing
        // with the voice bob (subtle, per Jon's standing ruling).
        var lidTopLT = 0f
        var lidTopRT = 0f
        var lidBotLT = 0f
        var lidBotRT = 0f
        when (name) {
            "tired" -> { lidTopLT = .45f; lidTopRT = .45f }
            "content", "delighted", "pride", "bounce" -> { lidBotLT = .35f; lidBotRT = .35f }
            "idle" -> when {
                // v4 attunement: sunny weather or a steady cruise reads as
                // a whisper of content on the idle face — bottom lids only.
                weatherMood == WeatherMood.SUNNY -> { lidBotLT = .28f; lidBotRT = .28f }
                cruiseContentHeld -> { lidBotLT = .18f; lidBotRT = .18f }
            }
            "listening" -> { lidBotLT = .20f; lidBotRT = .20f }
            "thinking" -> if (sGx.x >= 0f) {
                lidTopLT = .15f; lidTopRT = .30f
            } else {
                lidTopLT = .30f; lidTopRT = .15f
            }
            "speaking" -> {
                val pulse = .15f + sin(t * 7.3).toFloat() * .03f
                lidBotLT = pulse; lidBotRT = pulse
            }
        }

        // RoboEyes motion model: snappy, near-critically-damped chases for
        // gaze/size/gap/lids — a short settle, no long spring overshoot. The
        // startle keeps a loose spring: its recoil is the one called-for
        // overshoot in the reaction matrix.
        val (kH, dH) = if (name == "startled") 150f to 11f else 340f to 35f
        repeat(subSteps) {
            sH.step(hT * bl, h, kH, dH)
            sW.step(wT, h, 340f, 35f)
            sGx.step(gxT, h, 420f, 40f)
            sGy.step(gyT, h, 420f, 40f)
            sTilt.step(tiltT, h, 70f, 11f)
            sLean.step(leanT, h, 80f, 12f)
            sRot.step(s.rot, h, 90f, 13f)
            sGap.step(s.gap, h, 340f, 35f)
            sLidTopL.step(lidTopLT, h, 340f, 35f)
            sLidTopR.step(lidTopRT, h, 340f, 35f)
            sLidBotL.step(lidBotLT, h, 340f, 35f)
            sLidBotR.step(lidBotRT, h, 340f, 35f)
        }

        for (i in 0..2) col[i] += (s.col[i] - col[i]) * .07f
        val shimmer = .94f + sin(t * 13.7).toFloat() * .02f + sin(t * 3.1).toFloat() * .02f

        // Output clamps: whatever the springs hold, the renderer only ever
        // receives values inside the face's sane physical range (positions
        // within the face box, heights a small multiple of the base bar at
        // most, lids 0–60%). A finite-but-wrong state degrades to a slightly
        // odd face for one frame, never to eyes off the screen.
        fun Float.sane(lo: Float, hi: Float, fallback: Float) =
            if (isFinite()) coerceIn(lo, hi) else fallback

        // Curiosity (RoboEyes): looking sideways, the OUTER eye — the one
        // nearer the edge being looked toward — grows taller, up to +20%
        // at full gaze.
        val gxNow = sGx.x.sane(-1.5f, 1.5f, 0f)
        val gyNow = sGy.x.sane(-1.2f, 1.2f, 0f)
        val boostL = if (gxNow < 0f) 1f + 0.2f * minOf(1f, -gxNow) else 1f
        val boostR = if (gxNow > 0f) 1f + 0.2f * minOf(1f, gxNow) else 1f

        return Frame(
            colorR = col[0].toInt().coerceIn(0, 255),
            colorG = col[1].toInt().coerceIn(0, 255),
            colorB = col[2].toInt().coerceIn(0, 255),
            alpha = shimmer,
            eyeW = 64f * sW.x.sane(0.6f, 1.4f, 1f),
            eyeHL = (118f * sH.x * boostL).sane(4f, 175f, 99f),
            eyeHR = (118f * sH.x * boostR).sane(4f, 175f, 99f),
            gap = sGap.x.sane(24f, 70f, 41f),
            oxL = gxNow * 26f,
            oxR = gxNow * 26f,
            oy = gyNow * 18f + if (gyNow > 0) gyNow * 6f else 0f,
            tiltDeg = sTilt.x.sane(-25f, 25f, 0f),
            lean = sLean.x.sane(0.8f, 1.25f, 1f),
            rotDeg = sRot.x.sane(-35f, 35f, 0f),
            lidTopL = sLidTopL.x.sane(0f, 0.6f, 0f),
            lidTopR = sLidTopR.x.sane(0f, 0.6f, 0f),
            lidBotL = sLidBotL.x.sane(0f, 0.6f, 0f),
            lidBotR = sLidBotR.x.sane(0f, 0.6f, 0f),
        )
    }
}
