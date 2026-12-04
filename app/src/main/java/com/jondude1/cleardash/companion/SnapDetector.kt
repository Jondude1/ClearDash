package com.jondude1.cleardash.companion

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Log
import androidx.core.content.ContextCompat
import com.jondude1.cleardash.data.Prefs
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Finger-snap controls for the car, in the Desk Ghost vocabulary Jon defined
 * (2026-12-01): ONE snap is context — in the car its headline job is the
 * SHUSH (stop current speech mid-utterance); TWO snaps are "hey Atlas"
 * (start listening). Three or more are ignored in the car.
 *
 * Desk Ghost itself ships no detector (its snaps were a design definition),
 * so this one is new — and the car is a hostile room for it: road noise,
 * indicator clicks, and Atlas' own voice coming out of the car speakers.
 * The detector therefore demands the full snap SIGNATURE, not just volume:
 *
 *  • ATTACK — the envelope reaches its peak within ~0.5 ms (the samples
 *    just before the peak are still under 40% of it). Speech syllables and
 *    music swells ramp slower; a snap is a step function.
 *  • CREST — peak/RMS > 2.2 inside a ±24-sample sub-window around the peak.
 *    Voiced speech in a 3 ms window is quasi-sinusoidal (crest ≈1.5); a
 *    snap's energy is one spike standing over near-silence.
 *  • BROADBAND — zero-crossing rate > 0.22 in the sub-window. A snap is
 *    wideband noise; voiced speech is low-ZCR and periodic.
 *  • DECAY — the PEAK of the frames 2–4 after the candidate must fall
 *    below 70% of the candidate's peak. A snap is ~30–60 ms of energy and
 *    gone; anything sustained is not one.
 *  • LEVEL — peak above an adaptive floor (a multiplier × the slow noise
 *    RMS, with an absolute minimum), stricter while speaking, because the
 *    speaker output raises the floor and only a real snap near the phone
 *    should clear it. The exact numbers come from ONE sensitivity
 *    parameter — Jon's Setup choice (Prefs.snapSensitivity), read live
 *    every frame, so tuning never needs an app update:
 *
 *      Gentle    idle max(0.14, floor×8)   speaking max(0.22, floor×10)
 *      Standard  idle max(0.10, floor×6)   speaking max(0.16, floor×8)   ← v4.1's shipped bars
 *      Eager     idle max(0.07, floor×4.5) speaking max(0.11, floor×6)   ← default (one notch past v4.1)
 *
 * v4.1 (Fix 2) — why v4.0's snaps never fired: the decay test compared the
 * following frames' whole-frame RMS against the candidate's RMS, but a
 * 2–5 ms snap diluted in a 16 ms frame leaves ordinary cabin energy above
 * half the candidate's RMS for frames afterward, so nearly every real snap
 * was rejected as "sustained"; the bar (max(0.20, floor×9), 0.30/×10 while
 * speaking) and whole-frame crest > 5 compounded it. The tests above are
 * the rework: sub-window crest/attack, peak-based decay, lower bars — plus
 * near-miss counting (peaks reaching 50–100% of the bar) so a still-too-
 * high bar is VISIBLE in Setup instead of reading as featureless 0/0.
 *
 * Mic discipline (the F3 lesson, completed in v4.1 Fix 1): the detector
 * holds its own AudioRecord ONLY while the orb is IDLE / SPEAKING /
 * OFFLINE, stamps every acquire/release into MicArbiter — and the listen
 * path can COMMANDEER the mic: [stopNow] orders an immediate release and
 * the caller awaits it (bounded ~300 ms) before any recognizer opens;
 * [resume] re-arms detection when the listen ends.
 */
object SnapDetector {
    private const val TAG = "SnapDetector"
    private const val RATE = 16000
    private const val FRAME = 256 // 16 ms
    private const val SUB = 24 // ±24 samples ≈ ±1.5 ms around the peak

    @Volatile private var running = false
    private var thread: Thread? = null
    @Volatile var onSnap: ((Int) -> Unit)? = null

    /** Set by [stopNow]: the loop must be off the mic and stay off until [resume]. */
    @Volatile private var yieldRequested = false
    @Volatile private var yieldRequestedAt = 0L

    // ── v4.2 test readout ────────────────────────────────────────────────
    // Written every analysed frame (plain volatile writes, no state bump —
    // Setup polls them on its own timer while it's open). [livePeak] is the
    // current frame's peak, [liveBar] the bar it must cross, and
    // [livePeakMax] the loudest peak inside a rolling ~2 s window, so Jon
    // can snap at the Setup screen and watch his snap's number against the
    // bar without driving.
    @Volatile var livePeak: Float = 0f
        private set
    @Volatile var liveBar: Float = 0f
        private set
    @Volatile var livePeakMax: Float = 0f
        private set
    private var livePeakMaxAt = 0L

    /** The level bars for one sensitivity setting (see the class doc table). */
    private data class Bars(val idleAbs: Float, val idleMult: Float, val speakAbs: Float, val speakMult: Float)

    private fun barsFor(sensitivity: String): Bars = when (sensitivity) {
        "Gentle" -> Bars(0.14f, 8f, 0.22f, 10f)
        "Standard" -> Bars(0.10f, 6f, 0.16f, 8f)
        else -> Bars(0.07f, 4.5f, 0.11f, 6f) // "Eager" (default) + any unknown value
    }

    fun start(context: Context) {
        if (running) return
        if (!Prefs.snapsEnabled) return
        running = true
        val app = context.applicationContext
        thread = Thread({ loop(app) }, "cleardash-snaps").also { it.isDaemon = true; it.start() }
        Log.i(TAG, "Snap detector started")
    }

    fun stop() {
        running = false
        yieldRequested = false
        thread?.interrupt()
        thread = null
    }

    /** Setup toggle: live start/stop without a service restart. */
    fun setEnabled(context: Context, enabled: Boolean) {
        if (enabled) start(context) else stop()
    }

    /**
     * Fix 1 (arbiter completeness): Voice calls this before ANY listen
     * starts. Orders the detector off the mic NOW — not whenever its poll
     * loop next notices a state change — and waits for the release stamp,
     * bounded at ~300 ms so a wedged detector can never stall a listen.
     * Detection stays parked until [resume].
     */
    fun stopNow() {
        if (!running) return
        yieldRequested = true
        yieldRequestedAt = System.currentTimeMillis()
        val deadline = yieldRequestedAt + 300
        while (MicArbiter.snapHolding && System.currentTimeMillis() < deadline) {
            try {
                Thread.sleep(5)
            } catch (_: InterruptedException) {
                break
            }
        }
        if (MicArbiter.snapHolding) {
            Log.w(TAG, "stopNow: detector still holding the mic after 300 ms — listen proceeds anyway")
        }
    }

    /** Re-arms snap detection after a listen ends. */
    fun resume() {
        yieldRequested = false
    }

    private fun micAllowed(ctx: Context): Boolean =
        ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    @SuppressLint("MissingPermission")
    private fun loop(ctx: Context) {
        var rec: AudioRecord? = null
        val buf = ShortArray(FRAME)
        var floorRms = 0.01f
        var prevPeak = 0f
        // candidate awaiting its decay verdict: (peak, framesLeft, atMs)
        var pendingPeak = -1f
        var pendingFrames = 0
        var pendingAt = 0L
        var lastEventAt = 0L
        var clusterCount = 0
        var clusterLastAt = 0L
        var lastNearMissAt = 0L

        fun releaseRec() {
            try { rec?.stop() } catch (_: Exception) {}
            rec?.release()
            rec = null
            MicArbiter.snapReleased()
            pendingPeak = -1f
        }

        while (running) {
            // Fix 1: a listen has commandeered the mic — be off it and stay
            // off until resumed. The 35 s auto-clear is a backstop so a
            // missed resume() can never mute snap controls for a whole drive
            // (the longest listen is ~30 s).
            if (yieldRequested) {
                if (rec != null) releaseRec()
                if (System.currentTimeMillis() - yieldRequestedAt > 35_000) {
                    Log.w(TAG, "Snap yield auto-cleared after 35 s (resume never arrived)")
                    yieldRequested = false
                }
                sleep(40)
                continue
            }
            if (!Prefs.snapsEnabled || !micAllowed(ctx)) {
                if (rec != null) releaseRec()
                sleep(600)
                continue
            }
            val state = CompanionState.orbState
            val micFree = state == OrbState.IDLE || state == OrbState.SPEAKING || state == OrbState.OFFLINE
            if (!micFree) {
                if (rec != null) releaseRec()
                sleep(150)
                continue
            }
            if (rec == null) {
                rec = try {
                    val min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
                    AudioRecord(
                        MediaRecorder.AudioSource.VOICE_RECOGNITION, RATE,
                        AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                        maxOf(min, FRAME * 4),
                    ).also { if (it.state != AudioRecord.STATE_INITIALIZED) it.release() }
                        .takeIf { it.state == AudioRecord.STATE_INITIALIZED }
                } catch (_: Exception) {
                    null
                }
                if (rec == null) {
                    sleep(2_000)
                    continue
                }
                try { rec!!.startRecording() } catch (_: Exception) { releaseRec(); sleep(2_000); continue }
                MicArbiter.snapAcquired()
                floorRms = 0.01f
                prevPeak = 0f
            }

            val n = try { rec!!.read(buf, 0, FRAME) } catch (_: Exception) { -1 }
            if (n <= 0) {
                sleep(30)
                continue
            }
            val now = System.currentTimeMillis()

            // Frame peak + its position (the sub-window analysis hangs off it).
            var peak = 0f
            var peakIdx = 0
            for (i in 0 until n) {
                val a = abs(buf[i].toInt()) / 32768f
                if (a > peak) {
                    peak = a
                    peakIdx = i
                }
            }
            // Frame RMS still feeds the noise floor.
            var frameSumSq = 0.0
            for (i in 0 until n) {
                val v = buf[i] / 32768.0
                frameSumSq += v * v
            }
            val frameRms = sqrt(frameSumSq / n).toFloat()

            // Cluster decision: 600 ms of quiet after the last confirmed
            // snap closes the cluster and fires (or ignores) it.
            if (clusterCount > 0 && now - clusterLastAt > 600) {
                val count = clusterCount
                clusterCount = 0
                when (count) {
                    1, 2 -> {
                        CompanionState.snapsThisDrive++
                        CompanionState.lastSnapNote =
                            "snap ×$count · " + SimpleDateFormat("h:mm a", Locale.US).format(Date())
                        CompanionState.bump()
                        Log.i(TAG, "Snap ×$count accepted")
                        onSnap?.invoke(count)
                    }
                    else -> {
                        CompanionState.lastSnapNote =
                            "ignored ×$count · " + SimpleDateFormat("h:mm a", Locale.US).format(Date())
                        CompanionState.bump()
                        Log.i(TAG, "Snap cluster ×$count ignored (car rule: 3+ is nothing)")
                    }
                }
            }

            // Decay verdict for a pending candidate — PEAK-based (Fix 2):
            // a snap's peak collapses within a frame or two even when cabin
            // RMS lingers, so following frames are judged by their peak
            // against the candidate's peak at a forgiving 0.70 ratio. The
            // first following frame is exempt (it can hold the snap's tail).
            if (pendingPeak >= 0f) {
                pendingFrames--
                if (pendingFrames in 0..2 && peak > pendingPeak * 0.70f) {
                    // Sustained peak — not a snap. Counted as evidence.
                    CompanionState.snapCandidatesThisDrive++
                    CompanionState.bump()
                    pendingPeak = -1f
                } else if (pendingFrames <= 0) {
                    // Confirmed snap event.
                    if (pendingAt - lastEventAt > 130) {
                        lastEventAt = pendingAt
                        if (clusterCount == 0 || pendingAt - clusterLastAt <= 550) {
                            clusterCount++
                            clusterLastAt = pendingAt
                        } else {
                            clusterCount = 1
                            clusterLastAt = pendingAt
                        }
                    }
                    pendingPeak = -1f
                }
            }

            val speaking = state == OrbState.SPEAKING
            // v4.2: bars come from Jon's one sensitivity setting, read live
            // (a Setup change lands on the very next frame — no restart).
            val bars = barsFor(Prefs.snapSensitivity)
            val levelBar = maxOf(
                if (speaking) bars.speakAbs else bars.idleAbs,
                floorRms * if (speaking) bars.speakMult else bars.idleMult,
            )
            // v4.2 test readout for Setup: current peak, the bar, and the
            // loudest peak in a rolling ~2 s window.
            livePeak = peak
            liveBar = levelBar
            if (peak >= livePeakMax || now - livePeakMaxAt > 2_000) {
                livePeakMax = peak
                livePeakMaxAt = now
            }

            // Sub-window signature around the peak sample (Fix 2): crest,
            // attack and broadband-ness are judged on ±1.5 ms around the
            // spike, not diluted across the whole 16 ms frame.
            fun signature(): Triple<Boolean, Boolean, Boolean> {
                val lo = maxOf(0, peakIdx - SUB)
                val hi = minOf(n - 1, peakIdx + SUB)
                var sumSq = 0.0
                var crossings = 0
                var prev = 0
                var preMax = 0f
                for (i in lo..hi) {
                    val v = buf[i].toInt()
                    val a = abs(v) / 32768f
                    sumSq += (v / 32768.0) * (v / 32768.0)
                    if (i > lo && (prev < 0) != (v < 0)) crossings++
                    prev = v
                    if (i < peakIdx && a > preMax) preMax = a
                }
                val count = hi - lo + 1
                val winRms = sqrt(sumSq / count).toFloat()
                val crest = winRms > 0f && peak / winRms > 2.2f
                // Attack: the ~0.5 ms before the peak is still quiet. When
                // the peak sits at the very start of the frame, the previous
                // frame's peak stands in for the pre-window.
                val attack = if (peakIdx - lo >= 8) preMax < peak * 0.40f else prevPeak < peak * 0.35f
                val broadband = crossings.toFloat() / count > 0.22f
                return Triple(attack, crest, broadband)
            }

            // New candidate?
            if (pendingPeak < 0f && peak > levelBar) {
                val (attack, crest, broadband) = signature()
                if (attack && crest && broadband) {
                    pendingPeak = peak
                    pendingFrames = 4
                    pendingAt = now
                } else {
                    CompanionState.snapCandidatesThisDrive++
                    CompanionState.bump()
                }
            } else if (pendingPeak < 0f && peak >= levelBar * 0.5f && prevPeak < peak * 0.5f) {
                // Fix 2 near-miss: a transient-looking peak that reached
                // 50–100% of the bar. Counted (throttled) with the peak vs
                // bar recorded, so a too-high bar is diagnosable.
                if (now - lastNearMissAt > 300) {
                    lastNearMissAt = now
                    CompanionState.snapNearMissesThisDrive++
                    CompanionState.lastSnapNearMiss =
                        "peak %.2f vs bar %.2f · %s".format(
                            peak, levelBar,
                            SimpleDateFormat("h:mm a", Locale.US).format(Date()),
                        )
                    CompanionState.bump()
                }
            }

            // Noise floor: slow EMA over quiet frames only, so speech and
            // snaps don't teach the floor to hide real snaps.
            if (pendingPeak < 0f && peak < levelBar * 0.6f) {
                floorRms = floorRms * 0.995f + frameRms * 0.005f
                if (floorRms < 0.004f) floorRms = 0.004f
            }
            prevPeak = peak
        }
        if (rec != null) {
            try { rec?.stop() } catch (_: Exception) {}
            rec?.release()
            MicArbiter.snapReleased()
        }
    }

    private fun sleep(ms: Long) {
        try {
            Thread.sleep(ms)
        } catch (_: InterruptedException) {
        }
    }
}
