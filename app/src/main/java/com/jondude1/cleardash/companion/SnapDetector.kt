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
 *  • ATTACK — the envelope jumps to its peak within one 16 ms frame
 *    (previous frame's peak < 35% of this one). Speech syllables and music
 *    swells ramp slower; a snap is a step function.
 *  • CREST — peak/RMS > 5 inside the frame. Voiced speech sits ~3; a snap's
 *    energy is one spike in near-silence.
 *  • BROADBAND — zero-crossing rate > 0.20. A snap is wideband noise;
 *    voiced speech is low-ZCR and periodic.
 *  • DECAY — within 2–4 frames the RMS must fall below half the spike's.
 *    A snap is ~30–60 ms of energy and gone; anything sustained is not one.
 *  • LEVEL — peak above an adaptive floor (9–10× the slow noise RMS, with
 *    an absolute minimum), stricter while TTS is playing, because the
 *    speaker output raises the floor and only a real snap near the phone
 *    should clear it.
 *
 * Mic discipline (the F3 lesson): the detector holds its own AudioRecord
 * ONLY while the orb is IDLE / SPEAKING / OFFLINE. While a conversation
 * owns the mic (LISTENING / THINKING) the record is released entirely, and
 * every acquire/release is stamped into MicArbiter so LocalAsr's settle
 * wait covers this record too. Detections and rejected candidates are
 * counted into CompanionState diagnostics so false positives on real
 * drives are measurable, not guessed at.
 */
object SnapDetector {
    private const val TAG = "SnapDetector"
    private const val RATE = 16000
    private const val FRAME = 256 // 16 ms

    @Volatile private var running = false
    private var thread: Thread? = null
    @Volatile var onSnap: ((Int) -> Unit)? = null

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
        thread?.interrupt()
        thread = null
    }

    /** Setup toggle: live start/stop without a service restart. */
    fun setEnabled(context: Context, enabled: Boolean) {
        if (enabled) start(context) else stop()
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
        // candidate awaiting its decay verdict: (frameRms, framesLeft, atMs)
        var pendingRms = -1f
        var pendingFrames = 0
        var pendingAt = 0L
        var lastEventAt = 0L
        var clusterCount = 0
        var clusterLastAt = 0L

        fun releaseRec() {
            try { rec?.stop() } catch (_: Exception) {}
            rec?.release()
            rec = null
            MicArbiter.snapReleased()
            pendingRms = -1f
        }

        while (running) {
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

            var peak = 0f
            var sumSq = 0.0
            var crossings = 0
            var prev = 0
            for (i in 0 until n) {
                val v = buf[i].toInt()
                val a = abs(v) / 32768f
                if (a > peak) peak = a
                sumSq += (v / 32768.0) * (v / 32768.0)
                if (i > 0 && (prev < 0) != (v < 0)) crossings++
                prev = v
            }
            val rms = sqrt(sumSq / n).toFloat()
            val zcr = crossings.toFloat() / n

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

            // Decay verdict for a pending candidate.
            if (pendingRms >= 0f) {
                pendingFrames--
                if (pendingFrames in 0..2 && rms > pendingRms * 0.5f) {
                    // Sustained energy — not a snap. Counted as evidence.
                    CompanionState.snapCandidatesThisDrive++
                    CompanionState.bump()
                    pendingRms = -1f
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
                    pendingRms = -1f
                }
            }

            // New candidate?
            val speaking = state == OrbState.SPEAKING
            val levelBar = maxOf(if (speaking) 0.30f else 0.20f, floorRms * if (speaking) 10f else 9f)
            if (pendingRms < 0f && peak > levelBar) {
                val attack = prevPeak < peak * 0.35f
                val crest = rms > 0f && peak / rms > 5f
                val broadband = zcr > 0.20f
                if (attack && crest && broadband) {
                    pendingRms = rms
                    pendingFrames = 4
                    pendingAt = now
                } else {
                    CompanionState.snapCandidatesThisDrive++
                    CompanionState.bump()
                }
            }

            // Noise floor: slow EMA over quiet frames only, so speech and
            // snaps don't teach the floor to hide real snaps.
            if (pendingRms < 0f && peak < levelBar * 0.6f) {
                floorRms = floorRms * 0.995f + rms * 0.005f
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
